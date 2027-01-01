package io.unicaota.updater

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

data class AppUpdateInfo(
    val versionCode: Long,
    val versionName: String,
    val url: String,
    val sha256: String,
    val size: Long,
    val changelog: String
)

object SelfUpdater {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_JSON_BYTES = 256 * 1024
    private const val MAX_APK_BYTES = 100L * 1024L * 1024L
    private const val SUBDIR = "self_update"

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

    fun installedVersionCode(context: Context): Long =
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } catch (_: Throwable) {
            0L
        }

    fun fetchLatest(manifestUrl: String): AppUpdateInfo {
        require(manifestUrl.startsWith("https://")) { "Updater manifest must use HTTPS" }
        val conn = openConnection(manifestUrl)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code fetching updater manifest")
            }
            val body = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_JSON_BYTES) {
                        throw IllegalStateException("Updater manifest too large")
                    }
                    out.write(buf, 0, n)
                }
                out.toString(Charsets.UTF_8.name())
            }
            val obj = JSONObject(body)
            val versionCode = obj.optLong("versionCode", 0L)
            val versionName = obj.optString("versionName").trim()
            val url = obj.optString("url").trim()
            val sha256 = obj.optString("sha256").trim().lowercase(Locale.US)
            val size = obj.optLong("size", 0L)
            val changelog = obj.optString("changelog").trim()

            require(versionCode > 0L) { "Invalid versionCode in updater manifest" }
            require(versionName.isNotBlank()) { "Missing versionName in updater manifest" }
            require(url.startsWith("https://")) { "APK URL must use HTTPS" }
            require(SHA256_REGEX.matches(sha256)) { "Missing or invalid SHA-256 in updater manifest" }

            return AppUpdateInfo(
                versionCode = versionCode,
                versionName = versionName,
                url = url,
                sha256 = sha256,
                size = size,
                changelog = changelog
            )
        } finally {
            conn.disconnect()
        }
    }

    fun isNewer(context: Context, info: AppUpdateInfo): Boolean =
        info.versionCode > installedVersionCode(context)

    fun downloadAndVerify(
        context: Context,
        info: AppUpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ): File {
        val dir = File(context.cacheDir, SUBDIR)
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        } else {
            dir.mkdirs()
        }
        val safeVer = info.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val outFile = File(dir, "UnicaOTA-$safeVer.apk")
        val conn = openConnection(info.url)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading UnicaOTA APK")
            }
            val expectedTotal = conn.contentLengthLong.takeIf { it > 0L } ?: info.size
            if (expectedTotal > MAX_APK_BYTES) {
                throw IllegalStateException("APK exceeds size limit")
            }
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        downloaded += n
                        if (downloaded > MAX_APK_BYTES) {
                            throw IllegalStateException("APK exceeds size limit")
                        }
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                        onProgress(downloaded, expectedTotal)
                    }
                    output.flush()
                }
            }

            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualHash != info.sha256) {
                throw SecurityException("SHA-256 mismatch (expected ${info.sha256.take(12)}…, got ${actualHash.take(12)}…)")
            }

            verifyArchiveMatchesInstalled(context, outFile, info)
            return outFile
        } catch (t: Throwable) {
            outFile.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    private fun verifyArchiveMatchesInstalled(context: Context, apkFile: File, info: AppUpdateInfo) {
        val pm = context.packageManager
        val archiveInfo = pm.getPackageArchiveInfo(
            apkFile.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES
        ) ?: throw SecurityException("Downloaded file is not a valid APK")

        if (archiveInfo.packageName != context.packageName) {
            throw SecurityException("Package name mismatch: ${archiveInfo.packageName}")
        }

        val installedInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES
        )
        if (archiveInfo.longVersionCode <= installedInfo.longVersionCode) {
            throw SecurityException(
                "APK versionCode ${archiveInfo.longVersionCode} is not newer than installed ${installedInfo.longVersionCode}"
            )
        }

        val installedSigners = signerFingerprints(installedInfo)
        val archiveSigners = signerFingerprints(archiveInfo)
        if (installedSigners.isEmpty() || archiveSigners.isEmpty() || archiveSigners != installedSigners) {
            throw SecurityException(
                "Signing certificate does not match installed UnicaOTA (flash next ROM incremental to switch keys)"
            )
        }

        if (info.size > 0L && apkFile.length() != info.size) {
            throw SecurityException("APK size mismatch (${apkFile.length()} != ${info.size})")
        }
    }

    private fun signerFingerprints(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val certs = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory
        }
        if (certs.isNullOrEmpty()) return emptySet()
        return certs.map { sig ->
            MessageDigest.getInstance("SHA-256")
                .digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun canRequestInstall(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun buildInstallPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun openConnection(rawUrl: String): HttpURLConnection {
        var current = rawUrl
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "UnicaOTA-SelfUpdater")
            }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (!loc.startsWith("https://")) {
                    throw SecurityException("Refusing non-HTTPS redirect: $loc")
                }
                current = loc
                redirects++
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects")
    }
}
