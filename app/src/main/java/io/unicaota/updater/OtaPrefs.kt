package io.unicaota.updater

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
    private const val KEY_PART_ENTRY_ID = "part_entry_id"
    private const val KEY_PART_ENTRY_DEVICE = "part_entry_device"
    private const val KEY_PART_ENTRY_VARIANT = "part_entry_variant"
    private const val KEY_PART_ENTRY_VERSION = "part_entry_version"
    private const val KEY_PART_ENTRY_FILENAME = "part_entry_filename"
    private const val KEY_PART_ENTRY_PATCH = "part_entry_patch"
    private const val KEY_PART_ENTRY_DATETIME = "part_entry_datetime"
    private const val KEY_PART_ENTRY_INCREMENTAL = "part_entry_incremental"
    private const val KEY_PART_ENTRY_SOURCE_TS = "part_entry_source_ts"
    private const val KEY_PART_ENTRY_SHA256 = "part_entry_sha256"
    private const val KEY_PART_ENTRY_URLS = "part_entry_urls"
    private const val KEY_PART_ENTRY_PARTS = "part_entry_parts"
    private const val KEY_PART_ENTRY_CHANGELOG = "part_entry_changelog"

    private const val KEY_MANIFEST_BASE_URL = "manifest_base_url"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_DELETE_AFTER_FLASH = "delete_after_flash"
    private const val KEY_CHECK_INTERVAL = "check_interval"
    private const val KEY_LAST_NOTIFIED_ID = "last_notified_id"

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
            if (pendingPath.isNotBlank() && deleteAfterFlash(context)) {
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
            .remove(KEY_PART_ENTRY_ID)
            .remove(KEY_PART_ENTRY_DEVICE)
            .remove(KEY_PART_ENTRY_VARIANT)
            .remove(KEY_PART_ENTRY_VERSION)
            .remove(KEY_PART_ENTRY_FILENAME)
            .remove(KEY_PART_ENTRY_PATCH)
            .remove(KEY_PART_ENTRY_DATETIME)
            .remove(KEY_PART_ENTRY_INCREMENTAL)
            .remove(KEY_PART_ENTRY_SOURCE_TS)
            .remove(KEY_PART_ENTRY_SHA256)
            .remove(KEY_PART_ENTRY_URLS)
            .remove(KEY_PART_ENTRY_PARTS)
            .remove(KEY_PART_ENTRY_CHANGELOG)
            .apply()
    }

    fun savePartEntry(context: Context, entry: UpdateEntry) {
        prefs(context).edit()
            .putString(KEY_PART_ENTRY_ID, entry.id)
            .putString(KEY_PART_ENTRY_DEVICE, entry.device)
            .putString(KEY_PART_ENTRY_VARIANT, entry.variant)
            .putString(KEY_PART_ENTRY_VERSION, entry.version)
            .putString(KEY_PART_ENTRY_FILENAME, entry.filename)
            .putString(KEY_PART_ENTRY_PATCH, entry.patch)
            .putLong(KEY_PART_ENTRY_DATETIME, entry.datetime)
            .putBoolean(KEY_PART_ENTRY_INCREMENTAL, entry.incremental)
            .putLong(KEY_PART_ENTRY_SOURCE_TS, entry.sourceTimestamp)
            .putString(KEY_PART_ENTRY_SHA256, entry.sha256)
            .putString(KEY_PART_ENTRY_URLS, entry.urls.joinToString("\n"))
            .putString(KEY_PART_ENTRY_PARTS, UpdateManifest.encodePartsJson(entry.parts))
            .putString(KEY_PART_ENTRY_CHANGELOG, entry.changelog)
            .apply()
    }

    fun loadPartEntry(context: Context): UpdateEntry? {
        val p = prefs(context)
        val filename = p.getString(KEY_PART_ENTRY_FILENAME, "").orEmpty()
        val urls = p.getString(KEY_PART_ENTRY_URLS, "").orEmpty()
            .lines()
            .map { it.trim() }
            .filter { it.startsWith("https://") }
        val parts = UpdateManifest.parsePartsJson(p.getString(KEY_PART_ENTRY_PARTS, "").orEmpty())
        if (filename.isBlank() || (urls.isEmpty() && parts.isEmpty())) return null
        return UpdateEntry(
            id = p.getString(KEY_PART_ENTRY_ID, "").orEmpty(),
            device = p.getString(KEY_PART_ENTRY_DEVICE, "").orEmpty(),
            variant = p.getString(KEY_PART_ENTRY_VARIANT, "").orEmpty(),
            version = p.getString(KEY_PART_ENTRY_VERSION, "").orEmpty(),
            filename = filename,
            patch = p.getString(KEY_PART_ENTRY_PATCH, "").orEmpty(),
            size = p.getLong(KEY_PART_SIZE, 0L),
            datetime = p.getLong(KEY_PART_ENTRY_DATETIME, 0L),
            incremental = p.getBoolean(KEY_PART_ENTRY_INCREMENTAL, false),
            sourceTimestamp = p.getLong(KEY_PART_ENTRY_SOURCE_TS, 0L),
            sha256 = p.getString(KEY_PART_ENTRY_SHA256, "").orEmpty(),
            urls = urls,
            changelog = p.getString(KEY_PART_ENTRY_CHANGELOG, "").orEmpty(),
            parts = parts
        )
    }

    fun customManifestBaseUrl(context: Context): String =
        prefs(context).getString(KEY_MANIFEST_BASE_URL, "").orEmpty().trim().trimEnd('/')

    fun effectiveManifestBaseUrl(context: Context): String {
        val custom = customManifestBaseUrl(context)
        return custom.ifBlank { context.getString(R.string.manifest_base_url).trimEnd('/') }
    }

    fun setCustomManifestBaseUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_MANIFEST_BASE_URL, url.trim().trimEnd('/')).apply()
    }

    fun isWifiOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
    }

    fun deleteAfterFlash(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DELETE_AFTER_FLASH, true)

    fun setDeleteAfterFlash(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DELETE_AFTER_FLASH, enabled).apply()
    }

    fun checkInterval(context: Context): Int =
        prefs(context).getInt(KEY_CHECK_INTERVAL, UpdateCheckJobService.INTERVAL_OFF)

    fun setCheckInterval(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_CHECK_INTERVAL, mode).apply()
        UpdateCheckJobService.schedule(context, mode)
    }

    fun lastNotifiedId(context: Context): String =
        prefs(context).getString(KEY_LAST_NOTIFIED_ID, "").orEmpty()

    fun recordNotifiedId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_LAST_NOTIFIED_ID, id).apply()
    }
}
