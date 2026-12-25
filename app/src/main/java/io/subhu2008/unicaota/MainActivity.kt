package io.subhu2008.unicaota

import android.content.Context
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.RecoverySystem
import android.provider.OpenableColumns
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private enum class UiState {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        AVAILABLE,
        DOWNLOADING,
        VERIFYING,
        READY,
        INSTALLING,
        ERROR
    }

    private lateinit var statusIconBg: FrameLayout
    private lateinit var statusIcon: ImageView
    private lateinit var updateChip: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressText: TextView
    private lateinit var typeToggleGroup: MaterialButtonToggleGroup
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnLocalZip: MaterialButton

    private lateinit var deviceInfo: DeviceInfo
    private val executor = Executors.newSingleThreadExecutor()
    private val cancelFlag = AtomicBoolean(false)

    private var state = UiState.IDLE
    private var availableCandidates: UpdateCandidates? = null
    private var availableUpdate: UpdateEntry? = null
    private var verifiedPackage: File? = null
    private var updatingToggle = false

    private val pickLocalZip =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                verifyLocalZip(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.rootContainer)
        val bottomBar = findViewById<View>(R.id.bottomBar)
        val baseBottomPad = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            bottomBar.setPadding(
                bottomBar.paddingLeft,
                bottomBar.paddingTop,
                bottomBar.paddingRight,
                baseBottomPad + bars.bottom
            )
            insets
        }

        statusIconBg = findViewById(R.id.statusIconBg)
        statusIcon = findViewById(R.id.statusIcon)
        updateChip = findViewById(R.id.updateChip)
        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        typeToggleGroup = findViewById(R.id.typeToggleGroup)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnCancel = findViewById(R.id.btnCancel)
        btnLocalZip = findViewById(R.id.btnLocalZip)

        typeToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || updatingToggle || state != UiState.AVAILABLE) return@addOnButtonCheckedListener
            val candidates = availableCandidates ?: return@addOnButtonCheckedListener
            val chosen = when (checkedId) {
                R.id.btnTypeIncremental -> candidates.incremental
                R.id.btnTypeFull -> candidates.full
                else -> null
            } ?: return@addOnButtonCheckedListener
            renderAvailable(chosen)
        }

        deviceInfo = DeviceInfo.read()
        findViewById<TextView>(R.id.infoDevice).text = "${deviceInfo.device} • ${deviceInfo.model}"
        findViewById<TextView>(R.id.infoVariant).text = deviceInfo.variant.uppercase(Locale.US)
        findViewById<TextView>(R.id.infoVersion).text = deviceInfo.version
        findViewById<TextView>(R.id.infoSpl).text = deviceInfo.securityPatch
        findViewById<TextView>(R.id.infoBuilt).text = if (deviceInfo.timestamp > 0L) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(Date(deviceInfo.timestamp * 1000L))
        } else {
            "Unknown"
        }

        btnPrimary.setOnClickListener { onPrimaryClick() }
        btnCancel.setOnClickListener { cancelFlag.set(true) }
        btnLocalZip.setOnClickListener {
            pickLocalZip.launch(arrayOf("application/zip", "application/octet-stream"))
        }

        renderState(UiState.IDLE, getString(R.string.status_idle), getString(R.string.status_idle_sub))
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun onPrimaryClick() {
        when (state) {
            UiState.IDLE, UiState.UP_TO_DATE, UiState.ERROR -> checkForUpdates()
            UiState.AVAILABLE -> availableUpdate?.let { downloadAndVerify(it) }
            UiState.READY -> verifiedPackage?.let { installPackage(it) }
            else -> Unit
        }
    }

    private fun checkForUpdates() {
        cancelFlag.set(false)
        availableCandidates = null
        availableUpdate = null
        verifiedPackage = null
        val baseUrl = getString(R.string.manifest_base_url).trimEnd('/')
        val url = "$baseUrl/${deviceInfo.variant}.json"
        renderState(UiState.CHECKING, getString(R.string.status_checking), url)

        executor.execute {
            try {
                val body = httpGetString(url)
                val entries = UpdateManifest.parse(body)
                val candidates = UpdateManifest.findCandidates(entries, deviceInfo)
                runOnUiThread {
                    if (!candidates.hasAny) {
                        renderState(
                            UiState.UP_TO_DATE,
                            getString(R.string.status_up_to_date),
                            "No newer ${deviceInfo.variant.uppercase(Locale.US)} build available."
                        )
                    } else {
                        availableCandidates = candidates
                        val initial = candidates.incremental ?: candidates.full!!
                        updatingToggle = true
                        typeToggleGroup.check(
                            if (initial.incremental) R.id.btnTypeIncremental else R.id.btnTypeFull
                        )
                        updatingToggle = false
                        renderAvailable(initial)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    renderState(
                        UiState.ERROR,
                        "Update check failed",
                        t.message ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun renderAvailable(entry: UpdateEntry, title: String = getString(R.string.status_available)) {
        availableUpdate = entry
        val detail = buildString {
            appendLine(entry.version)
            if (entry.patch.isNotBlank()) appendLine("Security patch: ${entry.patch}")
            if (entry.size > 0L) appendLine("Size: ${formatBytes(entry.size)}")
            if (entry.changelog.isNotBlank()) {
                appendLine()
                append(entry.changelog)
            }
        }.trim()
        renderState(
            UiState.AVAILABLE,
            title,
            detail,
            chipText = getString(
                if (entry.incremental) R.string.update_type_incremental
                else R.string.update_type_full
            )
        )
    }

    private fun downloadAndVerify(entry: UpdateEntry) {
        cancelFlag.set(false)
        verifiedPackage = null
        val chip = getString(
            if (entry.incremental) R.string.update_type_incremental
            else R.string.update_type_full
        )
        renderState(UiState.DOWNLOADING, getString(R.string.status_downloading), entry.filename, chip)

        executor.execute {
            clearStagingDirs()
            val target = resolveDownloadFile(entry.filename)
            val partFile = File(target.parentFile, "${target.name}.part")
            try {
                val parent = target.parentFile
                if (entry.size > 0L && parent != null &&
                    parent.usableSpace < entry.size + (64L * 1024L * 1024L)
                ) {
                    throw IllegalStateException(
                        "Not enough free space (${formatBytes(parent.usableSpace)} free, need ${formatBytes(entry.size)})"
                    )
                }
                downloadFile(entry.urls.first(), partFile, entry.size)
                if (cancelFlag.get()) {
                    partFile.delete()
                    runOnUiThread {
                        renderAvailable(entry, getString(R.string.status_cancelled))
                    }
                    return@execute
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

                runOnUiThread {
                    renderState(UiState.VERIFYING, getString(R.string.status_verifying), target.name, chip)
                }

                if (entry.sha256.isNotBlank()) {
                    val actual = sha256(target)
                    if (!actual.equals(entry.sha256, ignoreCase = true)) {
                        target.delete()
                        throw SecurityException("SHA-256 mismatch")
                    }
                }

                verifyOtaPackage(target)
                verifiedPackage = target
                runOnUiThread {
                    renderState(
                        UiState.READY,
                        getString(R.string.status_ready),
                        "${target.name}\nVerified with otacerts.zip",
                        chip
                    )
                }
            } catch (t: Throwable) {
                partFile.delete()
                runOnUiThread {
                    renderState(
                        UiState.ERROR,
                        "Download / verification failed",
                        t.message ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun verifyLocalZip(uri: Uri) {
        cancelFlag.set(false)
        verifiedPackage = null
        val (displayName, uriSize) = queryUriMetadata(uri)
        renderState(UiState.VERIFYING, getString(R.string.status_verifying), displayName)

        executor.execute {
            clearStagingDirs()
            val target = resolveDownloadFile(displayName)
            try {
                val parent = target.parentFile
                if (uriSize > 0L && parent != null &&
                    parent.usableSpace < uriSize + (64L * 1024L * 1024L)
                ) {
                    throw IllegalStateException(
                        "Not enough free space (${formatBytes(parent.usableSpace)} free, need ${formatBytes(uriSize)})"
                    )
                }
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(target).use { output ->
                        val buf = ByteArray(64 * 1024)
                        var n: Int
                        while (input.read(buf).also { n = it } != -1) {
                            if (cancelFlag.get()) {
                                target.delete()
                                runOnUiThread {
                                    renderState(UiState.IDLE, getString(R.string.status_cancelled), null)
                                }
                                return@execute
                            }
                            output.write(buf, 0, n)
                        }
                        output.flush()
                        output.fd.sync()
                    }
                } ?: throw IllegalStateException("Unable to open selected file")
                target.setReadable(true, false)

                verifyOtaPackage(target)
                verifiedPackage = target
                runOnUiThread {
                    renderState(
                        UiState.READY,
                        getString(R.string.status_ready),
                        "Verified against /system/etc/security/otacerts.zip\n${target.absolutePath}"
                    )
                }
            } catch (t: Throwable) {
                target.delete()
                runOnUiThread {
                    renderState(
                        UiState.ERROR,
                        "Verification failed",
                        t.message ?: t.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun verifyOtaPackage(file: File) {
        RecoverySystem.verifyPackage(
            file,
            { progress ->
                runOnUiThread {
                    progressBar.isIndeterminate = false
                    progressBar.progress = progress
                    progressText.text = "$progress%"
                }
            },
            null
        )
    }

    private fun installPackage(file: File) {
        renderState(UiState.INSTALLING, getString(R.string.status_installing), file.name)
        executor.execute {
            var wroteScript = false
            val orsFile = File("/cache/recovery/openrecoveryscript")
            try {
                if (!file.exists() || file.length() <= 0L) {
                    throw IllegalStateException("Update package missing: ${file.absolutePath}")
                }
                val recoveryDir = orsFile.parentFile
                    ?: throw IllegalStateException("Invalid OpenRecoveryScript path")
                if (!recoveryDir.exists() && !recoveryDir.mkdirs()) {
                    throw IllegalStateException("Unable to access ${recoveryDir.absolutePath}")
                }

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
                runOnUiThread {
                    val cause = t.cause ?: t
                    renderState(
                        UiState.ERROR,
                        "Install failed",
                        cause.message ?: cause.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun queryUriMetadata(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "local_update.zip"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        cursor.getString(nameIdx).takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx).coerceAtLeast(0L)
                    }
                }
            }
        return name to size
    }

    private fun clearStagingDirs() {
        listOf(File("/data/cache/unica_ota"), File("/cache/unica_ota"), File(filesDir, "ota")).forEach { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { child ->
                    if (child.isFile) {
                        child.delete()
                    }
                }
            }
        }
    }

    private fun resolveDownloadFile(filename: String): File {
        val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val otaDir = File("/data/cache/unica_ota")
        if (otaDir.exists() || otaDir.mkdirs()) {
            otaDir.setReadable(true, false)
            otaDir.setExecutable(true, false)
            if (otaDir.canWrite()) {
                return File(otaDir, safeName)
            }
        }
        val fallbackDir = File(filesDir, "ota")
        fallbackDir.mkdirs()
        fallbackDir.setReadable(true, false)
        fallbackDir.setExecutable(true, false)
        return File(fallbackDir, safeName)
    }

    private fun httpGetString(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code from manifest URL")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(url: String, dest: File, expectedSize: Long) {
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

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(dest).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        if (cancelFlag.get()) return
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs > 120L) {
                            lastUiMs = now
                            runOnUiThread {
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    progressBar.isIndeterminate = false
                                    progressBar.progress = pct
                                    progressText.text = "$pct%  •  ${formatBytes(downloaded)} / ${formatBytes(total)}"
                                } else {
                                    progressBar.isIndeterminate = true
                                    progressText.text = formatBytes(downloaded)
                                }
                            }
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

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GiB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f MiB", mb)
        }
    }

    private fun setBadge(iconRes: Int, fgColorRes: Int, bgColorRes: Int) {
        statusIcon.setImageResource(iconRes)
        ImageViewCompat.setImageTintList(
            statusIcon,
            ColorStateList.valueOf(ContextCompat.getColor(this, fgColorRes))
        )
        ViewCompat.setBackgroundTintList(
            statusIconBg,
            ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
        )
    }

    private fun renderState(
        newState: UiState,
        title: String,
        detail: String?,
        chipText: String? = null
    ) {
        state = newState
        statusTitle.text = title
        if (detail.isNullOrBlank()) {
            statusDetail.visibility = View.GONE
        } else {
            statusDetail.text = detail
            statusDetail.visibility = View.VISIBLE
        }

        if (chipText.isNullOrBlank()) {
            updateChip.visibility = View.GONE
        } else {
            updateChip.text = chipText
            updateChip.visibility = View.VISIBLE
        }

        when (newState) {
            UiState.UP_TO_DATE, UiState.READY ->
                setBadge(R.drawable.ic_status_ok, R.color.oneui_green, R.color.oneui_badge_bg_green)
            UiState.ERROR ->
                setBadge(R.drawable.ic_status_error, R.color.oneui_red, R.color.oneui_badge_bg_red)
            else ->
                setBadge(R.drawable.ic_status_update, R.color.oneui_accent, R.color.oneui_badge_bg_blue)
        }

        val busy = newState == UiState.CHECKING ||
            newState == UiState.DOWNLOADING ||
            newState == UiState.VERIFYING ||
            newState == UiState.INSTALLING

        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        progressText.visibility = if (newState == UiState.DOWNLOADING || newState == UiState.VERIFYING) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (newState == UiState.CHECKING || newState == UiState.INSTALLING) {
            progressBar.isIndeterminate = true
        }

        typeToggleGroup.visibility = if (newState == UiState.AVAILABLE && availableCandidates?.hasBoth == true) {
            View.VISIBLE
        } else {
            View.GONE
        }

        btnCancel.visibility = if (newState == UiState.DOWNLOADING || newState == UiState.VERIFYING) {
            View.VISIBLE
        } else {
            View.GONE
        }
        btnLocalZip.isEnabled = !busy
        btnPrimary.isEnabled = !busy
        btnPrimary.text = when (newState) {
            UiState.AVAILABLE -> getString(R.string.btn_download)
            UiState.READY -> getString(R.string.btn_install)
            else -> getString(R.string.btn_check)
        }
    }
}
