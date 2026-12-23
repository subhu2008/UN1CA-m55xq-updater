package io.subhu2008.unicaota

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.RecoverySystem
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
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

    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var progressBar: LinearProgressIndicator
    private lateinit var progressText: TextView
    private lateinit var btnPrimary: MaterialButton
    private lateinit var btnCancel: MaterialButton
    private lateinit var btnLocalZip: MaterialButton
    private lateinit var currentBuildText: TextView

    private lateinit var deviceInfo: DeviceInfo
    private val executor = Executors.newSingleThreadExecutor()
    private val cancelFlag = AtomicBoolean(false)

    private var state = UiState.IDLE
    private var availableUpdate: UpdateEntry? = null
    private var verifiedPackage: File? = null

    private val pickLocalZip =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                verifyLocalZip(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnCancel = findViewById(R.id.btnCancel)
        btnLocalZip = findViewById(R.id.btnLocalZip)
        currentBuildText = findViewById(R.id.currentBuildText)

        deviceInfo = DeviceInfo.read()
        currentBuildText.text = buildString {
            appendLine("Device:   ${deviceInfo.device} (${deviceInfo.variant})")
            appendLine("Model:    ${deviceInfo.model}")
            appendLine("Version:  ${deviceInfo.version}")
            appendLine("SPL:      ${deviceInfo.securityPatch}")
            if (deviceInfo.timestamp > 0L) {
                val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(Date(deviceInfo.timestamp * 1000L))
                append("Built:    $date")
            } else {
                append("Built:    unknown")
            }
        }

        btnPrimary.setOnClickListener { onPrimaryClick() }
        btnCancel.setOnClickListener { cancelFlag.set(true) }
        btnLocalZip.setOnClickListener {
            pickLocalZip.launch(arrayOf("application/zip", "application/octet-stream"))
        }

        renderState(UiState.IDLE, getString(R.string.status_idle), null)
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
        availableUpdate = null
        verifiedPackage = null
        val baseUrl = getString(R.string.manifest_base_url).trimEnd('/')
        val url = "$baseUrl/${deviceInfo.variant}.json"
        renderState(UiState.CHECKING, getString(R.string.status_checking), url)

        executor.execute {
            try {
                val body = httpGetString(url)
                val entries = UpdateManifest.parse(body)
                val best = UpdateManifest.selectBest(entries, deviceInfo)
                runOnUiThread {
                    if (best == null) {
                        renderState(
                            UiState.UP_TO_DATE,
                            getString(R.string.status_up_to_date),
                            "No newer ${deviceInfo.variant.uppercase(Locale.US)} build found."
                        )
                    } else {
                        availableUpdate = best
                        val kind = getString(
                            if (best.incremental) R.string.update_type_incremental
                            else R.string.update_type_full
                        )
                        val detail = buildString {
                            appendLine("$kind • ${best.version}")
                            if (best.patch.isNotBlank()) appendLine("Security patch: ${best.patch}")
                            if (best.size > 0L) appendLine("Size: ${formatBytes(best.size)}")
                            if (best.changelog.isNotBlank()) {
                                appendLine()
                                append(best.changelog)
                            }
                        }.trim()
                        renderState(UiState.AVAILABLE, getString(R.string.status_available), detail)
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

    private fun downloadAndVerify(entry: UpdateEntry) {
        cancelFlag.set(false)
        verifiedPackage = null
        val target = resolveDownloadFile(entry.filename, entry.size)
        val partFile = File(target.parentFile, "${target.name}.part")
        renderState(UiState.DOWNLOADING, getString(R.string.status_downloading), entry.filename)

        executor.execute {
            try {
                downloadFile(entry.urls.first(), partFile, entry.size)
                if (cancelFlag.get()) {
                    partFile.delete()
                    runOnUiThread {
                        renderState(UiState.AVAILABLE, getString(R.string.status_cancelled), entry.filename)
                    }
                    return@execute
                }
                if (target.exists()) target.delete()
                if (!partFile.renameTo(target)) {
                    partFile.copyTo(target, overwrite = true)
                    partFile.delete()
                }

                runOnUiThread {
                    renderState(UiState.VERIFYING, getString(R.string.status_verifying), target.absolutePath)
                }

                if (entry.sha256.isNotBlank()) {
                    val actual = sha256(target)
                    if (!actual.equals(entry.sha256, ignoreCase = true)) {
                        target.delete()
                        throw SecurityException("SHA-256 mismatch (got $actual)")
                    }
                }

                verifyOtaPackage(target)
                verifiedPackage = target
                runOnUiThread {
                    renderState(
                        UiState.READY,
                        getString(R.string.status_ready),
                        "${target.name}\nSaved at ${target.absolutePath}"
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
        renderState(UiState.VERIFYING, getString(R.string.status_verifying), uri.toString())

        executor.execute {
            val target = resolveDownloadFile("local_update.zip", 0L)
            try {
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
                    }
                } ?: throw IllegalStateException("Unable to open selected file")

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
        renderState(UiState.INSTALLING, getString(R.string.status_installing), file.absolutePath)
        executor.execute {
            try {
                val method = RecoverySystem::class.java.getMethod(
                    "installPackage",
                    Context::class.java,
                    File::class.java
                )
                method.invoke(null, this@MainActivity, file)
            } catch (t: Throwable) {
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

    private fun resolveDownloadFile(filename: String, expectedSize: Long): File {
        val safeName = filename.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val cacheMax = getString(R.string.cache_max_bytes).toLongOrNull() ?: (650L * 1024L * 1024L)
        if (expectedSize in 1L..cacheMax) {
            val cacheDir = File("/cache/unica_ota")
            if ((cacheDir.exists() || cacheDir.mkdirs()) && cacheDir.canWrite() &&
                cacheDir.usableSpace > expectedSize + (32L * 1024L * 1024L)
            ) {
                return File(cacheDir, safeName)
            }
        }
        val fallbackDir = File(filesDir, "ota")
        fallbackDir.mkdirs()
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
                                    progressText.text = "$pct% (${formatBytes(downloaded)} / ${formatBytes(total)})"
                                } else {
                                    progressBar.isIndeterminate = true
                                    progressText.text = formatBytes(downloaded)
                                }
                            }
                        }
                    }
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

    private fun renderState(newState: UiState, title: String, detail: String?) {
        state = newState
        statusTitle.text = title
        if (detail.isNullOrBlank()) {
            statusDetail.visibility = View.GONE
        } else {
            statusDetail.text = detail
            statusDetail.visibility = View.VISIBLE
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
