package io.subhu2008.unicaota

import android.content.Context
import java.io.File

data class OtaHistory(
    val lastCheckedMs: Long,
    val lastInstalledMs: Long,
    val lastInstalledVersion: String,
    val lastInstalledPatch: String,
    val lastInstalledSize: Long,
    val lastChangelog: String
)

object OtaPrefs {
    private const val PREFS_NAME = "unica_ota_prefs"

    private const val KEY_LAST_CHECKED_MS = "last_checked_ms"
    private const val KEY_LAST_INSTALLED_MS = "last_installed_ms"
    private const val KEY_LAST_INSTALLED_VERSION = "last_installed_version"
    private const val KEY_LAST_INSTALLED_PATCH = "last_installed_patch"
    private const val KEY_LAST_INSTALLED_SIZE = "last_installed_size"
    private const val KEY_LAST_SEEN_BUILD_TS = "last_seen_build_ts"
    private const val KEY_LAST_CHANGELOG = "last_changelog"

    private const val KEY_PENDING_INSTALL_MS = "pending_install_ms"
    private const val KEY_PENDING_INSTALL_VERSION = "pending_install_version"
    private const val KEY_PENDING_INSTALL_TS = "pending_install_ts"
    private const val KEY_PENDING_INSTALL_PATCH = "pending_install_patch"
    private const val KEY_PENDING_INSTALL_SIZE = "pending_install_size"
    private const val KEY_PENDING_INSTALL_CHANGELOG = "pending_install_changelog"
    private const val KEY_PENDING_INSTALL_PATH = "pending_install_path"

    private const val KEY_PART_PATH = "part_path"
    private const val KEY_PART_URL = "part_url"
    private const val KEY_PART_SIZE = "part_size"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun read(context: Context): OtaHistory {
        val p = prefs(context)
        return OtaHistory(
            lastCheckedMs = p.getLong(KEY_LAST_CHECKED_MS, 0L),
            lastInstalledMs = p.getLong(KEY_LAST_INSTALLED_MS, 0L),
            lastInstalledVersion = p.getString(KEY_LAST_INSTALLED_VERSION, "").orEmpty(),
            lastInstalledPatch = p.getString(KEY_LAST_INSTALLED_PATCH, "").orEmpty(),
            lastInstalledSize = p.getLong(KEY_LAST_INSTALLED_SIZE, 0L),
            lastChangelog = p.getString(KEY_LAST_CHANGELOG, "").orEmpty()
        )
    }

    fun reconcileOnLaunch(context: Context, info: DeviceInfo): OtaHistory {
        val p = prefs(context)
        val pendingTs = p.getLong(KEY_PENDING_INSTALL_TS, 0L)
        val pendingVer = p.getString(KEY_PENDING_INSTALL_VERSION, "").orEmpty()
        val lastSeenTs = p.getLong(KEY_LAST_SEEN_BUILD_TS, 0L)

        val pendingMatched = (pendingTs > 0L && info.timestamp == pendingTs) ||
            (pendingVer.isNotBlank() && info.version == pendingVer) ||
            (p.getLong(KEY_PENDING_INSTALL_MS, 0L) > 0L && lastSeenTs > 0L && info.timestamp > lastSeenTs)

        if (pendingMatched) {
            val installMs = p.getLong(KEY_PENDING_INSTALL_MS, System.currentTimeMillis())
                .takeIf { it > 0L } ?: System.currentTimeMillis()
            val pendingPatch = p.getString(KEY_PENDING_INSTALL_PATCH, "").orEmpty()
            val pendingSize = p.getLong(KEY_PENDING_INSTALL_SIZE, 0L)
            val pendingLog = p.getString(KEY_PENDING_INSTALL_CHANGELOG, "").orEmpty()
            val pendingPath = p.getString(KEY_PENDING_INSTALL_PATH, "").orEmpty()
            if (pendingPath.isNotBlank()) {
                // Safety net in case recovery skipped the ORS cleanup line.
                OtaPaths.deletePackageAndPart(File(pendingPath))
            }
            p.edit()
                .putLong(KEY_LAST_INSTALLED_MS, installMs)
                .putString(KEY_LAST_INSTALLED_VERSION, pendingVer.ifBlank { info.version })
                .putString(KEY_LAST_INSTALLED_PATCH, pendingPatch.ifBlank { info.securityPatch })
                .putLong(KEY_LAST_INSTALLED_SIZE, pendingSize)
                .putLong(KEY_LAST_SEEN_BUILD_TS, info.timestamp)
                .apply {
                    if (pendingLog.isNotBlank()) putString(KEY_LAST_CHANGELOG, pendingLog)
                }
                .remove(KEY_PENDING_INSTALL_MS)
                .remove(KEY_PENDING_INSTALL_VERSION)
                .remove(KEY_PENDING_INSTALL_TS)
                .remove(KEY_PENDING_INSTALL_PATCH)
                .remove(KEY_PENDING_INSTALL_SIZE)
                .remove(KEY_PENDING_INSTALL_CHANGELOG)
                .remove(KEY_PENDING_INSTALL_PATH)
                .apply()
        } else if (lastSeenTs > 0L && info.timestamp > lastSeenTs) {
            // Build changed outside UnicaOTA (e.g. manual TWRP flash).
            p.edit()
                .putLong(KEY_LAST_INSTALLED_MS, System.currentTimeMillis())
                .putString(KEY_LAST_INSTALLED_VERSION, info.version)
                .putString(KEY_LAST_INSTALLED_PATCH, info.securityPatch)
                .putLong(KEY_LAST_INSTALLED_SIZE, 0L)
                .putLong(KEY_LAST_SEEN_BUILD_TS, info.timestamp)
                .apply()
        } else if (lastSeenTs == 0L && info.timestamp > 0L) {
            p.edit()
                .putLong(KEY_LAST_SEEN_BUILD_TS, info.timestamp)
                .apply()
        }

        return read(context)
    }

    fun recordChecked(context: Context) {
        prefs(context).edit()
            .putLong(KEY_LAST_CHECKED_MS, System.currentTimeMillis())
            .apply()
    }

    fun recordCurrentChangelog(context: Context, changelog: String) {
        if (changelog.isBlank()) return
        prefs(context).edit()
            .putString(KEY_LAST_CHANGELOG, changelog.trim())
            .apply()
    }

    /**
     * Flushed synchronously before rebooting into recovery so the next boot
     * records the install time, version, size, and changelog accurately.
     */
    fun recordPendingInstall(context: Context, file: File, entry: UpdateEntry?) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putLong(KEY_PENDING_INSTALL_MS, now)
            .putString(KEY_PENDING_INSTALL_VERSION, entry?.version.orEmpty())
            .putLong(KEY_PENDING_INSTALL_TS, entry?.datetime ?: 0L)
            .putString(KEY_PENDING_INSTALL_PATCH, entry?.patch.orEmpty())
            .putLong(KEY_PENDING_INSTALL_SIZE, if (file.isFile) file.length() else (entry?.size ?: 0L))
            .putString(KEY_PENDING_INSTALL_CHANGELOG, entry?.changelog.orEmpty())
            .putString(KEY_PENDING_INSTALL_PATH, file.absolutePath)
            .commit()
    }

    fun recordPartMeta(context: Context, partFile: File, url: String, totalSize: Long) {
        prefs(context).edit()
            .putString(KEY_PART_PATH, partFile.absolutePath)
            .putString(KEY_PART_URL, url)
            .putLong(KEY_PART_SIZE, totalSize)
            .apply()
    }

    fun matchesPartMeta(context: Context, partFile: File, url: String, totalSize: Long): Boolean {
        val p = prefs(context)
        val savedPath = p.getString(KEY_PART_PATH, "").orEmpty()
        val savedUrl = p.getString(KEY_PART_URL, "").orEmpty()
        val savedSize = p.getLong(KEY_PART_SIZE, -1L)
        if (savedPath != partFile.absolutePath || savedUrl != url) return false
        return totalSize <= 0L || savedSize <= 0L || savedSize == totalSize
    }

    fun clearPartMeta(context: Context) {
        prefs(context).edit()
            .remove(KEY_PART_PATH)
            .remove(KEY_PART_URL)
            .remove(KEY_PART_SIZE)
            .apply()
    }
}
