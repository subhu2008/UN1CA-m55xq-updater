package io.subhu2008.unicaota

import org.json.JSONObject

data class UpdateEntry(
    val id: String,
    val device: String,
    val variant: String,
    val version: String,
    val filename: String,
    val patch: String,
    val size: Long,
    val datetime: Long,
    val incremental: Boolean,
    val sourceTimestamp: Long,
    val sha256: String,
    val urls: List<String>,
    val changelog: String
)

data class UpdateCandidates(
    val incremental: UpdateEntry?,
    val full: UpdateEntry?
) {
    val hasBoth: Boolean get() = incremental != null && full != null
    val hasAny: Boolean get() = incremental != null || full != null
}

object UpdateManifest {
    fun parse(json: String): List<UpdateEntry> {
        val root = JSONObject(json)
        val arr = root.optJSONArray("response") ?: return emptyList()
        val entries = mutableListOf<UpdateEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val urlsJson = obj.optJSONArray("urls")
            val urls = mutableListOf<String>()
            if (urlsJson != null) {
                for (j in 0 until urlsJson.length()) {
                    val u = urlsJson.optString(j)
                    if (u.startsWith("https://")) urls.add(u)
                }
            }
            if (urls.isEmpty()) continue
            entries.add(
                UpdateEntry(
                    id = obj.optString("id"),
                    device = obj.optString("device"),
                    variant = obj.optString("variant"),
                    version = obj.optString("version"),
                    filename = obj.optString("filename"),
                    patch = obj.optString("patch"),
                    size = obj.optLong("size", 0L),
                    datetime = obj.optLong("datetime", 0L),
                    incremental = obj.optBoolean("incremental", false),
                    sourceTimestamp = obj.optLong("source_timestamp", 0L),
                    sha256 = obj.optString("sha256").lowercase(),
                    urls = urls,
                    changelog = obj.optString("changelog")
                )
            )
        }
        return entries
    }

    /**
     * Finds the newest matching incremental OTA (whose source_timestamp matches the installed build)
     * and the newest full ROM zip so the UI can let the user choose when both are available.
     */
    fun findCandidates(entries: List<UpdateEntry>, info: DeviceInfo): UpdateCandidates {
        val compatible = entries.filter { entry ->
            (entry.device.isBlank() || entry.device == info.device) &&
                (entry.variant.isBlank() || entry.variant.equals(info.variant, ignoreCase = true)) &&
                entry.datetime > info.timestamp
        }
        val incremental = compatible
            .filter { it.incremental && it.sourceTimestamp > 0L && it.sourceTimestamp == info.timestamp }
            .maxByOrNull { it.datetime }
        val full = compatible
            .filter { !it.incremental }
            .maxByOrNull { it.datetime }
        return UpdateCandidates(incremental = incremental, full = full)
    }

    /**
     * Picks the best update for the current device/variant:
     * 1. Prefer an incremental whose source_timestamp matches the installed build.
     * 2. Otherwise fall back to the newest full ROM zip.
     */
    fun selectBest(entries: List<UpdateEntry>, info: DeviceInfo): UpdateEntry? {
        val candidates = findCandidates(entries, info)
        return candidates.incremental ?: candidates.full
    }
}
