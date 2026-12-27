package io.unicaota.updater

import org.json.JSONArray
import org.json.JSONObject

data class UpdatePart(
    val url: String,
    val size: Long,
    val sha256: String
)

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
    val changelog: String,
    val parts: List<UpdatePart> = emptyList()
) {
    val isSplit: Boolean get() = parts.isNotEmpty()
    val primaryKeyUrl: String get() = parts.firstOrNull()?.url ?: urls.firstOrNull().orEmpty()
}

data class UpdateCandidates(
    val incremental: UpdateEntry?,
    val full: UpdateEntry?
) {
    val hasBoth: Boolean get() = incremental != null && full != null
    val hasAny: Boolean get() = incremental != null || full != null
}

object UpdateManifest {
    fun parsePartsJson(raw: String): List<UpdatePart> {
        if (raw.isBlank()) return emptyList()
        return try {
            parsePartsArray(JSONArray(raw))
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun encodePartsJson(parts: List<UpdatePart>): String {
        if (parts.isEmpty()) return ""
        val arr = JSONArray()
        for (p in parts) {
            arr.put(
                JSONObject()
                    .put("url", p.url)
                    .put("size", p.size)
                    .put("sha256", p.sha256)
            )
        }
        return arr.toString()
    }

    private fun parsePartsArray(partsJson: JSONArray?): List<UpdatePart> {
        if (partsJson == null) return emptyList()
        val parts = mutableListOf<UpdatePart>()
        for (j in 0 until partsJson.length()) {
            val partObj = partsJson.optJSONObject(j) ?: continue
            val u = partObj.optString("url")
            if (!u.startsWith("https://")) return emptyList()
            parts.add(
                UpdatePart(
                    url = u,
                    size = partObj.optLong("size", 0L),
                    sha256 = partObj.optString("sha256").lowercase()
                )
            )
        }
        return parts
    }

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
            val parts = parsePartsArray(obj.optJSONArray("parts"))
            if (urls.isEmpty() && parts.isEmpty()) continue
            val rawSize = obj.optLong("size", 0L)
            val totalSize = if (rawSize > 0L) rawSize else parts.sumOf { it.size.coerceAtLeast(0L) }
            entries.add(
                UpdateEntry(
                    id = obj.optString("id"),
                    device = obj.optString("device"),
                    variant = obj.optString("variant"),
                    version = obj.optString("version"),
                    filename = obj.optString("filename"),
                    patch = obj.optString("patch"),
                    size = totalSize,
                    datetime = obj.optLong("datetime", 0L),
                    incremental = obj.optBoolean("incremental", false),
                    sourceTimestamp = obj.optLong("source_timestamp", 0L),
                    sha256 = obj.optString("sha256").lowercase(),
                    urls = urls,
                    changelog = obj.optString("changelog"),
                    parts = parts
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
