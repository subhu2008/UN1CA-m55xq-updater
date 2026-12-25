package io.subhu2008.unicaota

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class OtaDownloadService : Service() {
    companion object {
        const val ACTION_DOWNLOAD_OR_VERIFY = "io.subhu2008.unicaota.action.DOWNLOAD_OR_VERIFY"
        const val ACTION_VERIFY_LOCAL = "io.subhu2008.unicaota.action.VERIFY_LOCAL"
        const val ACTION_CANCEL = "io.subhu2008.unicaota.action.CANCEL"
        const val ACTION_REMOVE = "io.subhu2008.unicaota.action.REMOVE"
        const val ACTION_INSTALL = "io.subhu2008.unicaota.action.INSTALL"

        const val EXTRA_CONFIRM_INSTALL = "confirm_install"

        private const val EXTRA_ID = "id"
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_VARIANT = "variant"
        private const val EXTRA_FILENAME = "filename"
        private const val EXTRA_URL = "url"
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
                putExtra(EXTRA_URL, entry.urls.first())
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
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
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
                    urls = listOf(url),
                    changelog = intent.getStringExtra(EXTRA_CHANGELOG).orEmpty()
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
                executor.execute { handleDownloadOrVerify(entry) }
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
                executor.execute { handleVerifyLocal(Uri.parse(uriStr), displayName, size) }
            }

            ACTION_CANCEL -> {
                OtaController.cancelFlag.set(true)
            }

            ACTION_REMOVE -> {
                OtaController.cancelFlag.set(true)
                val explicitPath = intent.getStringExtra(EXTRA_PACKAGE_PATH)
                val target = explicitPath?.let { File(it) } ?: OtaController.snapshot.packageFile
                notifManager.cancel(NOTIF_STATUS_ID)
                executor.execute {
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
        var target = existing ?: OtaPaths.resolveTargetFile(this, entry.filename)
        val partFile = File(target.parentFile, "${target.name}.part")
        try {
            if (existing != null) {
                OtaPaths.clearOtherFiles(this, existing)
                target = existing
                publishVerifying(target.name, chip, entry, isLocal = false, reusing = true)
            } else {
                OtaPaths.clearOtherFiles(this, null)
                val parent = target.parentFile
                if (entry.size > 0L && parent != null &&
                    parent.usableSpace < entry.size + (64L * 1024L * 1024L)
                ) {
                    throw IllegalStateException(
                        "Not enough free space (${OtaPaths.formatBytes(parent.usableSpace)} free, need ${OtaPaths.formatBytes(entry.size)})"
                    )
                }

                OtaController.update(
                    OtaSnapshot(
                        phase = OtaPhase.DOWNLOADING,
                        title = getString(R.string.status_downloading),
                        detail = entry.filename,
                        chipText = chip,
                        progress = if (entry.size > 0L) 0 else -1,
                        progressText = if (entry.size > 0L) "0%  •  0.0 MiB / ${OtaPaths.formatBytes(entry.size)}" else null,
                        entry = entry,
                        packageFile = target
                    )
                )

                downloadFile(entry.urls.first(), partFile, entry.size, entry.filename, chip, entry)
                if (OtaController.cancelFlag.get()) {
                    partFile.delete()
                    finishCancelled(entry, chip)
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
                target.setReadable(true, false)
                publishVerifying(target.name, chip, entry, isLocal = false, reusing = false)
            }

            if (entry.sha256.isNotBlank()) {
                val actual = OtaPaths.sha256(target, OtaController.cancelFlag)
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
            partFile.delete()
            finishCancelled(entry, chip)
        } catch (t: Throwable) {
            partFile.delete()
            if (OtaController.cancelFlag.get()) {
                finishCancelled(entry, chip)
                return
            }
            if (existing != null) {
                existing.delete()
            }
            finishError(
                title = getString(R.string.notif_error_title),
                message = t.message ?: t.javaClass.simpleName,
                entry = entry,
                chip = chip
            )
        }
    }

    private fun handleVerifyLocal(uri: Uri, displayName: String, uriSize: Long) {
        val target = OtaPaths.resolveTargetFile(this, displayName)
        try {
            OtaPaths.clearOtherFiles(this, null)
            val parent = target.parentFile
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
                    packageFile = target,
                    isLocal = true
                )
            )

            var copied = 0L
            var lastUiMs = 0L
            var lastNotifMs = 0L
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        if (OtaController.cancelFlag.get()) {
                            target.delete()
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
                                    packageFile = target,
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
            target.setReadable(true, false)

            publishVerifying(target.name, null, null, isLocal = true, reusing = false)
            verifyOtaPackage(target, null, null, isLocal = true)

            OtaController.update(
                OtaSnapshot(
                    phase = OtaPhase.READY,
                    title = getString(R.string.status_ready),
                    detail = "${getString(R.string.detail_verified)}\n${target.absolutePath}",
                    packageFile = target,
                    isLocal = true
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            postStatusNotification(
                title = getString(R.string.notif_ready_title),
                text = "${target.name} • ${OtaPaths.formatBytes(target.length())}",
                readyFile = target
            )
            stopSelf()
        } catch (_: InterruptedException) {
            target.delete()
            finishCancelled(null, null)
        } catch (t: Throwable) {
            target.delete()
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
            val script = "install ${file.absolutePath}\n"
            FileOutputStream(orsFile, false).use { output ->
                output.write(script.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            wroteScript = true
            orsFile.setReadable(true, false)

            val pm = getSystemService(PowerManager::class.java)
                ?: throw IllegalStateException("PowerManager unavailable")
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

    private fun downloadFile(
        url: String,
        dest: File,
        expectedSize: Long,
        filename: String,
        chip: String?,
        entry: UpdateEntry
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading package")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
            var downloaded = 0L
            var lastUiMs = 0L
            var lastNotifMs = 0L

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        if (OtaController.cancelFlag.get()) return
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs > 150L) {
                            lastUiMs = now
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else -1
                            val text = if (total > 0L) {
                                "$pct%  •  ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}"
                            } else {
                                OtaPaths.formatBytes(downloaded)
                            }
                            OtaController.update(
                                OtaSnapshot(
                                    phase = OtaPhase.DOWNLOADING,
                                    title = getString(R.string.status_downloading),
                                    detail = filename,
                                    chipText = chip,
                                    progress = pct,
                                    progressText = text,
                                    entry = entry
                                )
                            )
                        }
                        if (now - lastNotifMs > 500L) {
                            lastNotifMs = now
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                            val text = if (total > 0L) {
                                "$pct% • ${OtaPaths.formatBytes(downloaded)} / ${OtaPaths.formatBytes(total)}"
                            } else {
                                OtaPaths.formatBytes(downloaded)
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
            conn.disconnect()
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
                    if (progress % 5 == 0 || progress == 100) {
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

    private fun finishCancelled(entry: UpdateEntry?, chip: String?) {
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.CANCELLED,
                title = getString(R.string.status_cancelled),
                chipText = chip,
                entry = entry
            )
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finishError(title: String, message: String, entry: UpdateEntry?, chip: String?) {
        OtaController.update(
            OtaSnapshot(
                phase = OtaPhase.ERROR,
                title = title,
                detail = message,
                chipText = chip,
                entry = entry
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
            builder.addAction(0, getString(R.string.btn_cancel), cancelIntent)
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
