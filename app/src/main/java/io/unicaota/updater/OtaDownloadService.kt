package io.unicaota.updater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.RecoverySystem
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.Future

class OtaDownloadService : Service() {
    companion object {
        const val ACTION_DOWNLOAD_OR_VERIFY = "io.unicaota.updater.action.DOWNLOAD_OR_VERIFY"
        const val ACTION_RESUME = "io.unicaota.updater.action.RESUME"
        const val ACTION_VERIFY_LOCAL = "io.unicaota.updater.action.VERIFY_LOCAL"
        const val ACTION_CANCEL = "io.unicaota.updater.action.CANCEL"
        const val ACTION_REMOVE = "io.unicaota.updater.action.REMOVE"
        const val ACTION_INSTALL = "io.unicaota.updater.action.INSTALL"

        const val EXTRA_CONFIRM_INSTALL = "confirm_install"

        private const val EXTRA_ID = "id"
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_VARIANT = "variant"
        private const val EXTRA_FILENAME = "filename"
        private const val EXTRA_URL = "url"
        private const val EXTRA_URLS = "urls"
        private const val EXTRA_PARTS_JSON = "parts_json"
        private const val EXTRA_VERSION = "version"
        private const val EXTRA_PATCH = "patch"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_DATETIME = "datetime"
        private const val EXTRA_SOURCE_TIMESTAMP = "source_timestamp"
        private const val EXTRA_SHA256 = "sha256"
        private const val EXTRA_INCREMENTAL = "incremental"
        private const val EXTRA_CHANGELOG = "changelog"
        private const val EXTRA_URI = "uri"
        private const val EXTRA_DISPLAY_NAME = "display_name"
        private const val EXTRA_PACKAGE_PATH = "package_path"

        private const val CHANNEL_PROGRESS = "ota_progress"
        private const val CHANNEL_READY = "ota_ready"
        private const val NOTIF_PROGRESS_ID = 1001
        private const val NOTIF_STATUS_ID = 1002

        fun startDownloadOrVerify(context: Context, entry: UpdateEntry) {
            val intent = Intent(context, OtaDownloadService::class.java).apply {
                action = ACTION_DOWNLOAD_OR_VERIFY
                putExtra(EXTRA_ID, entry.id)
                putExtra(EXTRA_DEVICE, entry.device)
                putExtra(EXTRA_VARIANT, entry.variant)
                putExtra(EXTRA_FILENAME, entry.filename)
                putExtra(EXTRA_URL, entry.urls.firstOrNull().orEmpty())
                putStringArrayListExtra(EXTRA_URLS, ArrayList(entry.urls))
                if (entry.parts.isNotEmpty()) {
                    putExtra(EXTRA_PARTS_JSON, UpdateManifest.encodePartsJson(entry.parts))
                }
                putExtra(EXTRA_VERSION, entry.version)
                putExtra(EXTRA_PATCH, entry.patch)
                putExtra(EXTRA_SIZE, entry.size)
                putExtra(EXTRA_DATETIME, entry.datetime)
                putExtra(EXTRA_SOURCE_TIMESTAMP, entry.sourceTimestamp)
                putExtra(EXTRA_SHA256, entry.sha256)
                putExtra(EXTRA_INCREMENTAL, entry.incremental)
                putExtra(EXTRA_CHANGELOG, entry.changelog)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startVerifyLocal(context: Context, uri: Uri, displayName: String, size: Long) {
            val intent = Intent(context, OtaDownloadService::class.java).apply {
                action = ACTION_VERIFY_LOCAL
                putExtra(EXTRA_URI, uri.toString())
                putExtra(EXTRA_DISPLAY_NAME, displayName)
                putExtra(EXTRA_SIZE, size)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancelActive(context: Context) {
            val intent = Intent(context, OtaDownloadService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        fun removePackage(context: Context, file: File?) {
            val intent = Intent(context, OtaDownloadService::class.java).apply {
                action = ACTION_REMOVE
                if (file != null) {
                    putExtra(EXTRA_PACKAGE_PATH, file.absolutePath)
                }
            }
            context.startService(intent)
        }

        fun installPackage(context: Context, file: File) {
            val intent = Intent(context, OtaDownloadService::class.java).apply {
                action = ACTION_INSTALL
                putExtra(EXTRA_PACKAGE_PATH, file.absolutePath)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var notifManager: NotificationManager

    @Volatile
    private var activeEntry: UpdateEntry? = null

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var activeTask: Future<*>? = null

    private fun abortActiveTransfer() {
        activeTask?.cancel(true)
        val conn = activeConnection
        activeConnection = null
        if (conn != null) {
            Thread {
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }.start()
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifManager = getSystemService(NotificationManager::class.java)
        ensureChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DOWNLOAD_OR_VERIFY -> {
                if (OtaController.snapshot.isBusy) return START_NOT_STICKY
                val filename = intent.getStringExtra(EXTRA_FILENAME) ?: return START_NOT_STICKY
                val urls = intent.getStringArrayListExtra(EXTRA_URLS)
                    ?.filter { it.startsWith("https://") }
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOfNotNull(intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith("https://") })
                val parts = UpdateManifest.parsePartsJson(intent.getStringExtra(EXTRA_PARTS_JSON).orEmpty())
                if (urls.isEmpty() && parts.isEmpty()) return START_NOT_STICKY
                val entry = UpdateEntry(
                    id = intent.getStringExtra(EXTRA_ID).orEmpty(),
                    device = intent.getStringExtra(EXTRA_DEVICE).orEmpty(),
                    variant = intent.getStringExtra(EXTRA_VARIANT).orEmpty(),
                    version = intent.getStringExtra(EXTRA_VERSION).orEmpty(),
                    filename = filename,
                    patch = intent.getStringExtra(EXTRA_PATCH).orEmpty(),
                    size = intent.getLongExtra(EXTRA_SIZE, 0L),
                    datetime = intent.getLongExtra(EXTRA_DATETIME, 0L),
                    incremental = intent.getBooleanExtra(EXTRA_INCREMENTAL, false),
                    sourceTimestamp = intent.getLongExtra(EXTRA_SOURCE_TIMESTAMP, 0L),
                    sha256 = intent.getStringExtra(EXTRA_SHA256).orEmpty(),
                    urls = urls,
                    changelog = intent.getStringExtra(EXTRA_CHANGELOG).orEmpty(),
                    parts = parts
                )
                activeEntry = entry
                OtaController.cancelFlag.set(false)
                notifManager.cancel(NOTIF_STATUS_ID)
                promoteToForeground(
                    title = getString(R.string.status_downloading),
                    detail = entry.filename,
                    progress = 0,
                    indeterminate = true,
                    cancellable = true
                )
                activeTask = executor.submit { handleDownloadOrVerify(entry) }
            }

            ACTION_RESUME -> {
                if (OtaController.snapshot.isBusy) return START_NOT_STICKY
                val entry = activeEntry ?: OtaController.snapshot.entry ?: OtaPrefs.loadPartEntry(this)
                    ?: run {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                activeEntry = entry
                OtaController.cancelFlag.set(false)
                notifManager.cancel(NOTIF_STATUS_ID)
                promoteToForeground(
                    title = getString(R.string.status_downloading),
                    detail = entry.filename,
                    progress = 0,
                    indeterminate = true,
                    cancellable = true
                )
                activeTask = executor.submit { handleDownloadOrVerify(entry) }
            }

            ACTION_VERIFY_LOCAL -> {
                if (OtaController.snapshot.isBusy) return START_NOT_STICKY
                val uriStr = intent.getStringExtra(EXTRA_URI) ?: return START_NOT_STICKY
                val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME) ?: "local_update.zip"
                val size = intent.getLongExtra(EXTRA_SIZE, 0L)
                activeEntry = null
                OtaController.cancelFlag.set(false)
                notifManager.cancel(NOTIF_STATUS_ID)
                promoteToForeground(
                    title = getString(R.string.status_verifying),
                    detail = displayName,
                    progress = 0,
                    indeterminate = true,
                    cancellable = true
                )
                activeTask = executor.submit { handleVerifyLocal(Uri.parse(uriStr), displayName, size) }
            }

            ACTION_CANCEL -> {
                OtaController.cancelFlag.set(true)
                val snap = OtaController.snapshot
                if (snap.isBusy) {
                    OtaController.update(snap.copy(title = "Pausing…"))
                    updateProgressNotification(
                        title = "Pausing…",
                        detail = snap.detail ?: snap.entry?.filename.orEmpty(),
                        progress = snap.progress.coerceAtLeast(0),
                        indeterminate = snap.progress < 0,
                        cancellable = false
                    )
                }
                abortActiveTransfer()
            }

            ACTION_REMOVE -> {
                OtaController.cancelFlag.set(true)
                abortActiveTransfer()
                val explicitPath = intent.getStringExtra(EXTRA_PACKAGE_PATH)
                val target = explicitPath?.let { File(it) } ?: OtaController.snapshot.packageFile
                notifManager.cancel(NOTIF_STATUS_ID)
                executor.execute {
                    OtaPrefs.clearPartMeta(this)
                    if (target != null) {
                        OtaPaths.deletePackageAndPart(target)
                    } else {
                        OtaPaths.clearOtherFiles(this, null)
                    }
                    activeEntry = null
                    OtaController.update(
                        OtaSnapshot(
                            phase = OtaPhase.IDLE,
                            title = getString(R.string.status_removed),
                            detail = getString(R.string.status_removed_sub)
                        )
                    )
                    if (!OtaController.snapshot.isBusy) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }

            ACTION_INSTALL -> {
                val path = intent.getStringExtra(EXTRA_PACKAGE_PATH)
                    ?: OtaController.snapshot.packageFile?.absolutePath
                if (path.isNullOrBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val file = File(path)
                notifManager.cancel(NOTIF_STATUS_ID)
                promoteToForeground(
                    title = getString(R.string.status_installing),
                    detail = file.name,
                    progress = 0,
                    indeterminate = true,
                    cancellable = false
                )
                executor.execute { handleInstall(file) }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        OtaController.cancelFlag.set(true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        postStatusNotification(
            title = getString(R.string.notif_error_title),
            text = getString(R.string.notif_timeout_text),
            readyFile = null
        )
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.ERROR,
                title = getString(R.string.notif_error_title),
                detail = getString(R.string.notif_timeout_text),
                entry = activeEntry
            )
        )
        stopSelf()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun handleDownloadOrVerify(entry: UpdateEntry) {
        val chip = getString(
            if (entry.incremental) R.string.update_type_incremental
            else R.string.update_type_full
        )
        val existing = OtaPaths.findExistingZip(this, entry)
        var target = existing ?: File(OtaPaths.PRIMARY_DIR, OtaPaths.safeName(entry.filename))
        var partFile = File(target.parentFile, "${target.name}.part")
        val url = entry.primaryKeyUrl
        var downloadComplete = false
        try {
            if (existing != null) {
                OtaPrefs.clearPartMeta(this)
                OtaPaths.clearOtherFiles(this, existing)
                target = existing
                publishVerifying(target.name, chip, entry, isLocal = false, reusing = true)
            } else {
                target = OtaPaths.resolveTargetFile(this, entry.filename)
                partFile = File(target.parentFile, "${target.name}.part")
                val canResume = partFile.isFile &&
                    partFile.length() > 0L &&
                    (entry.size <= 0L || partFile.length() < entry.size) &&
                    OtaPrefs.matchesPartMeta(this, partFile, url, entry.size)
                val resumeFrom = if (canResume) partFile.length() else 0L
                if (!canResume && partFile.exists()) {
                    partFile.delete()
                }
                OtaPaths.clearOtherFiles(this, null, if (canResume) partFile else null)
                val parent = target.parentFile
                val remainingBytes = if (entry.size > 0L) (entry.size - resumeFrom).coerceAtLeast(0L) else 0L
                if (remainingBytes > 0L && parent != null &&
                    parent.usableSpace < remainingBytes + (64L * 1024L * 1024L)
                ) {
                    throw IllegalStateException(
                        "Not enough free space (${OtaPaths.formatBytes(parent.usableSpace)} free, need ${OtaPaths.formatBytes(remainingBytes)})"
                    )
                }

                val initialPct = if (entry.size > 0L) ((resumeFrom * 100L) / entry.size).toInt().coerceIn(0, 100) else 0
                val initialText = if (entry.size > 0L) {
                    "$initialPct%  •  ${OtaPaths.formatBytes(resumeFrom)} / ${OtaPaths.formatBytes(entry.size)}"
                } else {
                    null
                }
                OtaController.update(
                    OtaSnapshot(
                        phase = OtaPhase.DOWNLOADING,
                        title = getString(R.string.status_downloading),
                        detail = entry.filename,
                        chipText = chip,
                        progress = if (entry.size > 0L) initialPct else -1,
                        progressText = initialText,
                        entry = entry,
                        packageFile = partFile
                    )
                )
                updateProgressNotification(
                    title = getString(R.string.status_downloading),
                    detail = initialText ?: entry.filename,
                    progress = initialPct,
                    indeterminate = entry.size <= 0L,
                    cancellable = true
                )

                if (OtaPrefs.isWifiOnly(this) && !isOnWifi()) {
                    throw IllegalStateException(getString(R.string.error_wifi_required))
                }

                OtaPrefs.savePartEntry(this, entry)
                OtaPrefs.recordPartMeta(this, partFile, url, entry.size)
                if (entry.isSplit) {
                    downloadSplitParts(entry.parts, partFile, entry.size, entry.filename, chip, entry)
                } else {
                    downloadWithMirrors(entry.urls, partFile, resumeFrom, entry.size, entry.filename, chip, entry)
                }
                if (OtaController.cancelFlag.get()) {
                    finishCancelled(entry, chip, partFile)
                    return
                }
                if (target.exists()) target.delete()
                if (!partFile.renameTo(target)) {
                    FileInputStream(partFile).use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output)
                            output.flush()
                            output.fd.sync()
                        }
                    }
                    partFile.delete()
                }
                downloadComplete = true
                OtaPrefs.clearPartMeta(this)
                target.setReadable(true, false)
                publishVerifying(target.name, chip, entry, isLocal = false, reusing = false)
            }

            if (entry.sha256.isNotBlank()) {
                val actual = OtaPaths.sha256(target, OtaController.cancelFlag) { pct ->
                    OtaController.update(
                        OtaSnapshot(
                            phase = OtaPhase.VERIFYING,
                            title = getString(R.string.status_hashing),
                            detail = target.name,
                            chipText = chip,
                            progress = pct,
                            progressText = "$pct%",
                            entry = entry,
                            packageFile = target
                        )
                    )
                    if (pct % 10 == 0 || pct == 100) {
                        updateProgressNotification(
                            title = getString(R.string.status_hashing),
                            detail = "$pct% • ${target.name}",
                            progress = pct,
                            indeterminate = false,
                            cancellable = true
                        )
                    }
                }
                if (!actual.equals(entry.sha256, ignoreCase = true)) {
                    target.delete()
                    throw SecurityException(
                        if (existing != null) {
                            "Existing download failed SHA-256 check and was removed. Tap Download to try again."
                        } else {
                            "SHA-256 mismatch"
                        }
                    )
                }
            }

            verifyOtaPackage(target, entry, chip, isLocal = false)
            val detail = buildString {
                if (entry.version.isNotBlank()) appendLine(entry.version)
                appendLine(target.name)
                append(
                    if (existing != null) getString(R.string.detail_reused_verified)
                    else getString(R.string.detail_verified)
                )
            }
            OtaController.update(
                OtaSnapshot(
                    phase = OtaPhase.READY,
                    title = getString(R.string.status_ready),
                    detail = detail,
                    chipText = chip,
                    entry = entry,
                    packageFile = target,
                    isLocal = false
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            val notifText = buildString {
                if (entry.version.isNotBlank()) append(entry.version) else append(target.name)
                val sz = target.length()
                if (sz > 0L) append(" • ${OtaPaths.formatBytes(sz)}")
            }
            postStatusNotification(
                title = getString(R.string.notif_ready_title),
                text = notifText,
                readyFile = target
            )
            stopSelf()
        } catch (_: InterruptedException) {
            if (downloadComplete) {
                finishCancelled(entry, chip, null)
            } else {
                finishCancelled(entry, chip, partFile)
            }
        } catch (t: Throwable) {
            if (OtaController.cancelFlag.get()) {
                finishCancelled(entry, chip, if (downloadComplete) null else partFile)
                return
            }
            if (existing != null) {
                existing.delete()
            } else if (downloadComplete) {
                target.delete()
            }
            val resumablePart = if (!downloadComplete && partFile.isFile && partFile.length() > 0L) partFile else null
            finishError(
                title = getString(R.string.notif_error_title),
                message = t.message ?: t.javaClass.simpleName,
                entry = entry,
                chip = chip,
                resumablePart = resumablePart
            )
        }
    }

    private fun handleVerifyLocal(uri: Uri, displayName: String, uriSize: Long) {
        var target: File? = null
        try {
            val resolved = OtaPaths.resolveTargetFile(this, displayName)
            target = resolved
            OtaPaths.clearOtherFiles(this, null)
            val parent = resolved.parentFile
            if (uriSize > 0L && parent != null &&
                parent.usableSpace < uriSize + (64L * 1024L * 1024L)
            ) {
                throw IllegalStateException(
                    "Not enough free space (${OtaPaths.formatBytes(parent.usableSpace)} free, need ${OtaPaths.formatBytes(uriSize)})"
                )
            }

            OtaController.update(
                OtaSnapshot(
                    phase = OtaPhase.VERIFYING,
                    title = getString(R.string.status_copying),
                    detail = displayName,
                    progress = if (uriSize > 0L) 0 else -1,
                    packageFile = resolved,
                    isLocal = true
                )
            )

            var copied = 0L
            var lastUiMs = 0L
            var lastNotifMs = 0L
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(resolved).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        if (OtaController.cancelFlag.get()) {
                            resolved.delete()
                            finishCancelled(null, null)
                            return
                        }
                        output.write(buf, 0, n)
                        copied += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs > 150L) {
                            lastUiMs = now
                            val pct = if (uriSize > 0L) ((copied * 100L) / uriSize).toInt().coerceIn(0, 100) else -1
                            val text = if (uriSize > 0L) {
                                "$pct%  •  ${OtaPaths.formatBytes(copied)} / ${OtaPaths.formatBytes(uriSize)}"
                            } else {
                                OtaPaths.formatBytes(copied)
                            }
                            OtaController.update(
                                OtaSnapshot(
                                    phase = OtaPhase.VERIFYING,
                                    title = getString(R.string.status_copying),
                                    detail = displayName,
                                    progress = pct,
                                    progressText = text,
                                    packageFile = resolved,
                                    isLocal = true
                                )
                            )
                        }
                        if (now - lastNotifMs > 500L) {
                            lastNotifMs = now
                            val pct = if (uriSize > 0L) ((copied * 100L) / uriSize).toInt().coerceIn(0, 100) else 0
                            updateProgressNotification(
                                title = getString(R.string.status_copying),
                                detail = if (uriSize > 0L) "$pct% • ${OtaPaths.formatBytes(copied)} / ${OtaPaths.formatBytes(uriSize)}" else displayName,
                                progress = pct,
                                indeterminate = uriSize <= 0L,
                                cancellable = true
                            )
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }
            } ?: throw IllegalStateException("Unable to open selected file")
            resolved.setReadable(true, false)

            publishVerifying(resolved.name, null, null, isLocal = true, reusing = false)
            verifyOtaPackage(resolved, null, null, isLocal = true)

            OtaController.update(
                OtaSnapshot(
                    phase = OtaPhase.READY,
                    title = getString(R.string.status_ready),
                    detail = "${getString(R.string.detail_verified)}\n${resolved.absolutePath}",
                    packageFile = resolved,
                    isLocal = true
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            postStatusNotification(
                title = getString(R.string.notif_ready_title),
                text = "${resolved.name} • ${OtaPaths.formatBytes(resolved.length())}",
                readyFile = resolved
            )
            stopSelf()
        } catch (_: InterruptedException) {
            target?.delete()
            finishCancelled(null, null)
        } catch (t: Throwable) {
            target?.delete()
            if (OtaController.cancelFlag.get()) {
                finishCancelled(null, null)
                return
            }
            finishError(
                title = getString(R.string.notif_verify_error_title),
                message = t.message ?: t.javaClass.simpleName,
                entry = null,
                chip = null
            )
        }
    }

    private fun handleInstall(file: File) {
        var wroteScript = false
        val orsFile = OtaPaths.ORS_FILE
        try {
            if (!file.exists() || file.length() <= 0L) {
                throw IllegalStateException("Update package missing: ${file.absolutePath}")
            }
            val recoveryDir = orsFile.parentFile
                ?: throw IllegalStateException("Invalid OpenRecoveryScript path")
            if (!recoveryDir.exists() && !recoveryDir.mkdirs()) {
                throw IllegalStateException("Unable to access ${recoveryDir.absolutePath}")
            }

            OtaController.update(
                OtaSnapshot(
                    phase = OtaPhase.INSTALLING,
                    title = getString(R.string.status_installing),
                    detail = file.name,
                    progress = -1,
                    packageFile = file
                )
            )

            // TWRP skips misc/uncrypt BCB args from Android, so hand off via OpenRecoveryScript.
            // Trailing newline is required because TWRP's parser truncates the final char otherwise.
            // Cleanup and log capture run only if `install` succeeds (a non-zero install halts ORS).
            val script = buildString {
                append("install ").append(file.absolutePath).append('\n')
                if (OtaPrefs.deleteAfterFlash(this@OtaDownloadService)) {
                    append("cmd rm -f ").append(file.absolutePath).append('\n')
                }
                append("cmd cp /tmp/recovery.log ").append(OtaPaths.LAST_FLASH_LOG.absolutePath).append('\n')
                append("cmd chmod 644 ").append(OtaPaths.LAST_FLASH_LOG.absolutePath).append('\n')
            }
            FileOutputStream(orsFile, false).use { output ->
                output.write(script.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            wroteScript = true
            orsFile.setReadable(true, false)

            val pm = getSystemService(PowerManager::class.java)
                ?: throw IllegalStateException("PowerManager unavailable")
            OtaPrefs.recordPendingInstall(this, file, activeEntry ?: OtaController.snapshot.entry)
            pm.reboot("recovery")
        } catch (t: Throwable) {
            if (wroteScript) {
                orsFile.delete()
            }
            val cause = t.cause ?: t
            finishError(
                title = getString(R.string.notif_install_error_title),
                message = cause.message ?: cause.javaClass.simpleName,
                entry = activeEntry,
                chip = null
            )
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun truncateFileTo(file: File, length: Long) {
        if (!file.exists()) return
        RandomAccessFile(file, "rw").use { raf ->
            if (raf.length() > length) {
                raf.setLength(length)
            }
        }
    }

    private fun downloadSplitParts(
        parts: List<UpdatePart>,
        dest: File,
        expectedTotalSize: Long,
        filename: String,
        chip: String?,
        entry: UpdateEntry
    ) {
        val total = if (expectedTotalSize > 0L) expectedTotalSize else parts.sumOf { it.size.coerceAtLeast(0L) }
        val totalParts = parts.size
        var partStart = 0L
        var lastSpeedBytes = if (dest.isFile) dest.length() else 0L
        var lastSpeedMs = System.currentTimeMillis()
        var speedText = ""
        var lastUiMs = 0L
        var lastNotifMs = 0L

        for ((index, part) in parts.withIndex()) {
            if (OtaController.cancelFlag.get()) return
            val partSize = part.size
            val existingLen = if (dest.isFile) dest.length() else 0L
            if (partSize > 0L && existingLen >= partStart + partSize) {
                partStart += partSize
                continue
            }

            var lastError: Throwable? = null
            var partDone = false
            for (attempt in 1..3) {
                if (OtaController.cancelFlag.get()) return
                val curLen = if (dest.isFile) dest.length() else 0L
                val inPartOffset = (curLen - partStart).coerceAtLeast(0L)
                try {
                    OtaPrefs.recordPartMeta(this, dest, entry.primaryKeyUrl, total)
                    val written = downloadSingleSplitPart(
                        partUrl = part.url,
                        partIndex = index + 1,
                        totalParts = totalParts,
                        partStart = partStart,
                        expectedPartSize = partSize,
                        inPartOffset = inPartOffset,
                        totalSize = total,
                        dest = dest,
                        filename = filename,
                        chip = chip,
                        entry = entry,
                        onProgressSample = { downloaded ->
                            val now = System.currentTimeMillis()
                            val elapsedSpeed = now - lastSpeedMs
                            if (elapsedSpeed >= 750L) {
                                val bps = ((downloaded - lastSpeedBytes) * 1000.0) / elapsedSpeed
                                speedText = " • ${OtaPaths.formatSpeed(bps)}"
                                lastSpeedBytes = downloaded
                                lastSpeedMs = now
                            }
                            if (now - lastUiMs > 150L) {
                                lastUiMs = now
                                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else -1
                                val text = if (total > 0L) {
                                    "$pct%  •  ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}$speedText"
                                } else {
                                    "${OtaPaths.formatBytes(downloaded)}$speedText"
                                }
                                OtaController.update(
                                    OtaSnapshot(
                                        phase = OtaPhase.DOWNLOADING,
                                        title = getString(R.string.status_downloading),
                                        detail = "$filename (Part ${index + 1}/$totalParts)",
                                        chipText = chip,
                                        progress = pct,
                                        progressText = text,
                                        entry = entry,
                                        packageFile = dest
                                    )
                                )
                            }
                            if (now - lastNotifMs > 500L) {
                                lastNotifMs = now
                                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                                val text = if (total > 0L) {
                                    "Part ${index + 1}/$totalParts • $pct% • ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}$speedText"
                                } else {
                                    "Part ${index + 1}/$totalParts • ${OtaPaths.formatBytes(downloaded)}$speedText"
                                }
                                updateProgressNotification(
                                    title = getString(R.string.status_downloading),
                                    detail = text,
                                    progress = pct,
                                    indeterminate = total <= 0L,
                                    cancellable = true
                                )
                            }
                        }
                    )
                    if (OtaController.cancelFlag.get()) return
                    if (partSize > 0L && written != partSize) {
                        throw IllegalStateException("Part ${index + 1}/$totalParts incomplete ($written/$partSize bytes)")
                    }
                    partStart += written
                    partDone = true
                    break
                } catch (t: Throwable) {
                    if (OtaController.cancelFlag.get()) return
                    lastError = t
                    if (attempt < 3) {
                        val backoffMs = 1000L * (1L shl (attempt - 1))
                        try {
                            Thread.sleep(backoffMs)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }
            if (!partDone) {
                throw lastError ?: IllegalStateException("Failed downloading part ${index + 1}/$totalParts")
            }
        }
        if (total > 0L && dest.length() != total) {
            throw IllegalStateException(
                "Merged package size mismatch (${OtaPaths.formatBytes(dest.length())} vs ${OtaPaths.formatBytes(total)})"
            )
        }
    }

    private fun downloadSingleSplitPart(
        partUrl: String,
        partIndex: Int,
        totalParts: Int,
        partStart: Long,
        expectedPartSize: Long,
        inPartOffset: Long,
        totalSize: Long,
        dest: File,
        filename: String,
        chip: String?,
        entry: UpdateEntry,
        onProgressSample: (Long) -> Unit,
        retried: Boolean = false
    ): Long {
        val conn = (URL(partUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (inPartOffset > 0L) {
                setRequestProperty("Range", "bytes=$inPartOffset-")
            }
        }
        activeConnection = conn
        try {
            if (OtaController.cancelFlag.get()) return 0L
            val code = conn.responseCode
            if (OtaController.cancelFlag.get()) return 0L
            if (code == 416 && inPartOffset > 0L && !retried) {
                if (activeConnection === conn) activeConnection = null
                conn.disconnect()
                truncateFileTo(dest, partStart)
                return downloadSingleSplitPart(
                    partUrl, partIndex, totalParts, partStart, expectedPartSize,
                    0L, totalSize, dest, filename, chip, entry, onProgressSample, retried = true
                )
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading part $partIndex/$totalParts")
            }

            val append = inPartOffset > 0L && code == HttpURLConnection.HTTP_PARTIAL
            val effectiveOffset = if (append) inPartOffset else 0L
            if (!append) {
                truncateFileTo(dest, partStart)
            }
            var downloaded = partStart + effectiveOffset
            var partBytes = effectiveOffset
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(dest, dest.exists() && partStart + effectiveOffset > 0L).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        if (OtaController.cancelFlag.get()) {
                            output.flush()
                            runCatching { conn.disconnect() }
                            return partBytes
                        }
                        output.write(buf, 0, read)
                        partBytes += read
                        downloaded += read
                        onProgressSample(downloaded)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (OtaController.cancelFlag.get()) return partBytes
            if (expectedPartSize > 0L && partBytes != expectedPartSize) {
                throw IllegalStateException("Part $partIndex/$totalParts truncated ($partBytes/$expectedPartSize bytes)")
            }
            return partBytes
        } finally {
            if (activeConnection === conn) activeConnection = null
            runCatching { conn.disconnect() }
        }
    }

    private fun downloadWithMirrors(
        urls: List<String>,
        dest: File,
        initialOffset: Long,
        expectedSize: Long,
        filename: String,
        chip: String?,
        entry: UpdateEntry
    ) {
        var lastError: Throwable? = null
        val primaryUrl = urls.first()
        for (mirrorUrl in urls) {
            for (attempt in 1..3) {
                if (OtaController.cancelFlag.get()) return
                val offset = if (dest.isFile) dest.length() else initialOffset
                try {
                    OtaPrefs.recordPartMeta(this, dest, primaryUrl, expectedSize)
                    downloadFile(mirrorUrl, dest, offset, expectedSize, filename, chip, entry, retried = false)
                    return
                } catch (t: Throwable) {
                    if (OtaController.cancelFlag.get()) return
                    lastError = t
                    if (attempt < 3) {
                        val backoffMs = 1000L * (1L shl (attempt - 1))
                        try {
                            Thread.sleep(backoffMs)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }
        }
        throw lastError ?: IllegalStateException("All download mirrors failed")
    }

    private fun downloadFile(
        url: String,
        dest: File,
        resumeFrom: Long,
        expectedSize: Long,
        filename: String,
        chip: String?,
        entry: UpdateEntry,
        retried: Boolean
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            if (resumeFrom > 0L) {
                setRequestProperty("Range", "bytes=$resumeFrom-")
            }
        }
        activeConnection = conn
        try {
            if (OtaController.cancelFlag.get()) return
            val code = conn.responseCode
            if (OtaController.cancelFlag.get()) return
            if (code == 416 && resumeFrom > 0L && !retried) {
                if (activeConnection === conn) activeConnection = null
                conn.disconnect()
                dest.delete()
                OtaPrefs.recordPartMeta(this, dest, entry.primaryKeyUrl, expectedSize)
                downloadFile(url, dest, 0L, expectedSize, filename, chip, entry, retried = true)
                return
            }
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading package")
            }

            val append = resumeFrom > 0L && code == HttpURLConnection.HTTP_PARTIAL
            val startOffset = if (append) resumeFrom else 0L
            val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: 0L
            val total = when {
                append && contentLen > 0L -> startOffset + contentLen
                contentLen > 0L -> contentLen
                else -> expectedSize
            }
            if (total > 0L) {
                OtaPrefs.recordPartMeta(this, dest, entry.primaryKeyUrl, total)
            }

            var downloaded = startOffset
            var lastSpeedBytes = startOffset
            var lastSpeedMs = System.currentTimeMillis()
            var speedText = ""
            var lastUiMs = 0L
            var lastNotifMs = 0L

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(dest, append).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        if (OtaController.cancelFlag.get()) {
                            output.flush()
                            runCatching { conn.disconnect() }
                            return
                        }
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        val elapsedSpeed = now - lastSpeedMs
                        if (elapsedSpeed >= 750L) {
                            val bps = ((downloaded - lastSpeedBytes) * 1000.0) / elapsedSpeed
                            speedText = " • ${OtaPaths.formatSpeed(bps)}"
                            lastSpeedBytes = downloaded
                            lastSpeedMs = now
                        }
                        if (now - lastUiMs > 150L) {
                            lastUiMs = now
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else -1
                            val text = if (total > 0L) {
                                "$pct%  •  ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}$speedText"
                            } else {
                                "${OtaPaths.formatBytes(downloaded)}$speedText"
                            }
                            OtaController.update(
                                OtaSnapshot(
                                    phase = OtaPhase.DOWNLOADING,
                                    title = getString(R.string.status_downloading),
                                    detail = filename,
                                    chipText = chip,
                                    progress = pct,
                                    progressText = text,
                                    entry = entry,
                                    packageFile = dest
                                )
                            )
                        }
                        if (now - lastNotifMs > 500L) {
                            lastNotifMs = now
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                            val text = if (total > 0L) {
                                "$pct% • ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}$speedText"
                            } else {
                                "${OtaPaths.formatBytes(downloaded)}$speedText"
                            }
                            updateProgressNotification(
                                title = getString(R.string.status_downloading),
                                detail = text,
                                progress = pct,
                                indeterminate = total <= 0L,
                                cancellable = true
                            )
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
        } finally {
            if (activeConnection === conn) activeConnection = null
            runCatching { conn.disconnect() }
        }
    }

    private fun publishVerifying(
        detail: String,
        chip: String?,
        entry: UpdateEntry?,
        isLocal: Boolean,
        reusing: Boolean
    ) {
        val title = getString(if (reusing) R.string.status_verifying_existing else R.string.status_verifying)
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.VERIFYING,
                title = title,
                detail = detail,
                chipText = chip,
                progress = -1,
                entry = entry,
                isLocal = isLocal
            )
        )
        updateProgressNotification(
            title = title,
            detail = detail,
            progress = 0,
            indeterminate = true,
            cancellable = true
        )
    }

    private fun verifyOtaPackage(
        file: File,
        entry: UpdateEntry?,
        chip: String?,
        isLocal: Boolean
    ) {
        var lastPct = -1
        var lastNotifMs = 0L
        RecoverySystem.verifyPackage(
            file,
            { progress ->
                if (OtaController.cancelFlag.get()) {
                    throw RuntimeException(InterruptedException("Cancelled"))
                }
                if (progress != lastPct) {
                    lastPct = progress
                    OtaController.update(
                        OtaSnapshot(
                            phase = OtaPhase.VERIFYING,
                            title = getString(R.string.status_verifying),
                            detail = file.name,
                            chipText = chip,
                            progress = progress,
                            progressText = "$progress%",
                            entry = entry,
                            packageFile = file,
                            isLocal = isLocal
                        )
                    )
                    val now = System.currentTimeMillis()
                    if (progress == 100 || now - lastNotifMs >= 500L) {
                        lastNotifMs = now
                        updateProgressNotification(
                            title = getString(R.string.status_verifying),
                            detail = "$progress% • ${file.name}",
                            progress = progress,
                            indeterminate = false,
                            cancellable = true
                        )
                    }
                }
            },
            null
        )
    }

    private fun finishCancelled(entry: UpdateEntry?, chip: String?, partFile: File? = null) {
        val bytes = partFile?.takeIf { it.isFile }?.length() ?: 0L
        val total = entry?.size ?: 0L
        val pct = if (bytes > 0L && total > 0L) ((bytes * 100L) / total).toInt().coerceIn(0, 100) else -1
        val progressText = if (bytes > 0L && total > 0L) {
            "$pct%  •  ${OtaPaths.formatBytes(bytes)} / ${OtaPaths.formatBytes(total)} • Paused"
        } else if (bytes > 0L) {
            "${OtaPaths.formatBytes(bytes)} downloaded • Paused"
        } else {
            null
        }
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.CANCELLED,
                title = getString(if (bytes > 0L) R.string.status_paused else R.string.status_cancelled),
                chipText = chip,
                progress = pct,
                progressText = progressText,
                entry = entry,
                packageFile = partFile?.takeIf { it.isFile && it.length() > 0L }
            )
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (bytes > 0L && partFile != null && partFile.isFile) {
            postPausedNotification(entry, partFile, pct)
        }
        stopSelf()
    }

    private fun postPausedNotification(entry: UpdateEntry?, partFile: File, pct: Int) {
        val total = entry?.size ?: 0L
        val detail = if (pct in 0..100 && total > 0L) {
            "$pct% • ${OtaPaths.formatBytes(partFile.length())} / ${OtaPaths.formatBytes(total)}"
        } else {
            "${OtaPaths.formatBytes(partFile.length())} downloaded"
        }
        val resumeIntent = PendingIntent.getService(
            this,
            302,
            Intent(this, OtaDownloadService::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val removeIntent = PendingIntent.getService(
            this,
            301,
            Intent(this, OtaDownloadService::class.java).apply {
                action = ACTION_REMOVE
                putExtra(EXTRA_PACKAGE_PATH, partFile.absolutePath)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_READY)
            .setSmallIcon(R.drawable.ic_status_update)
            .setContentTitle(getString(R.string.status_paused))
            .setContentText(detail)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setAutoCancel(false)
            .setOngoing(false)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.btn_resume), resumeIntent)
            .addAction(0, getString(R.string.btn_remove), removeIntent)
            .build()
        notifManager.notify(NOTIF_STATUS_ID, notif)
    }

    private fun finishError(
        title: String,
        message: String,
        entry: UpdateEntry?,
        chip: String?,
        resumablePart: File? = null
    ) {
        val bytes = resumablePart?.takeIf { it.isFile }?.length() ?: 0L
        val total = entry?.size ?: 0L
        val pct = if (bytes > 0L && total > 0L) ((bytes * 100L) / total).toInt().coerceIn(0, 100) else -1
        val progressText = if (bytes > 0L && total > 0L) {
            "$pct%  •  ${OtaPaths.formatBytes(bytes)} / ${OtaPaths.formatBytes(total)}"
        } else if (bytes > 0L) {
            "${OtaPaths.formatBytes(bytes)} downloaded"
        } else {
            null
        }
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.ERROR,
                title = title,
                detail = message,
                chipText = chip,
                progress = pct,
                progressText = progressText,
                entry = entry,
                packageFile = resumablePart
            )
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        postStatusNotification(title = title, text = message, readyFile = null)
        stopSelf()
    }

    private fun ensureChannels() {
        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS,
            getString(R.string.channel_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        val readyChannel = NotificationChannel(
            CHANNEL_READY,
            getString(R.string.channel_ready_name),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        notifManager.createNotificationChannel(progressChannel)
        notifManager.createNotificationChannel(readyChannel)
    }

    private fun openAppIntent(confirmInstall: Boolean = false): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (confirmInstall) {
                putExtra(EXTRA_CONFIRM_INSTALL, true)
            }
        }
        return PendingIntent.getActivity(
            this,
            if (confirmInstall) 201 else 200,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildProgressNotification(
        title: String,
        detail: String,
        progress: Int,
        indeterminate: Boolean,
        cancellable: Boolean
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_status_update)
            .setContentTitle(title)
            .setContentText(detail)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, indeterminate)
            .setContentIntent(openAppIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (cancellable) {
            val cancelIntent = PendingIntent.getService(
                this,
                300,
                Intent(this, OtaDownloadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.btn_pause), cancelIntent)
        }
        return builder.build()
    }

    private fun promoteToForeground(
        title: String,
        detail: String,
        progress: Int,
        indeterminate: Boolean,
        cancellable: Boolean
    ) {
        startForeground(
            NOTIF_PROGRESS_ID,
            buildProgressNotification(title, detail, progress, indeterminate, cancellable),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun updateProgressNotification(
        title: String,
        detail: String,
        progress: Int,
        indeterminate: Boolean,
        cancellable: Boolean
    ) {
        notifManager.notify(
            NOTIF_PROGRESS_ID,
            buildProgressNotification(title, detail, progress, indeterminate, cancellable)
        )
    }

    private fun postStatusNotification(title: String, text: String, readyFile: File?) {
        val builder = NotificationCompat.Builder(this, CHANNEL_READY)
            .setSmallIcon(if (readyFile != null) R.drawable.ic_status_ok else R.drawable.ic_status_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(readyFile == null)
            .setOngoing(false)
            .setContentIntent(openAppIntent(confirmInstall = readyFile != null))

        if (readyFile != null) {
            builder.addAction(0, getString(R.string.btn_install), openAppIntent(confirmInstall = true))
            val removeIntent = PendingIntent.getService(
                this,
                301,
                Intent(this, OtaDownloadService::class.java).apply {
                    action = ACTION_REMOVE
                    putExtra(EXTRA_PACKAGE_PATH, readyFile.absolutePath)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.btn_remove), removeIntent)
        }

        notifManager.notify(NOTIF_STATUS_ID, builder.build())
    }
}
