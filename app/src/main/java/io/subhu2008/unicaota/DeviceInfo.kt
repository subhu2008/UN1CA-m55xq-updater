package io.subhu2008.unicaota

import android.os.Build

data class DeviceInfo(
    val device: String,
    val variant: String,
    val model: String,
    val version: String,
    val timestamp: Long,
    val securityPatch: String
) {
    companion object {
        private fun getProp(key: String, default: String = ""): String {
            return try {
                val cls = Class.forName("android.os.SystemProperties")
                val method = cls.getMethod("get", String::class.java, String::class.java)
                (method.invoke(null, key, default) as? String).orEmpty()
            } catch (_: Throwable) {
                default
            }
        }

        fun read(): DeviceInfo {
            val device = getProp("ro.unica.device").ifBlank { Build.DEVICE }
            val model = getProp("ro.boot.em.model")
                .ifBlank { getProp("ro.product.vendor.model") }
                .ifBlank { Build.MODEL }
            val variant = getProp("ro.unica.variant").ifBlank {
                when {
                    model.startsWith("SM-E556", ignoreCase = true) -> "f55"
                    model.startsWith("SM-M558", ignoreCase = true) -> "m55s"
                    model.startsWith("SM-M556", ignoreCase = true) -> "m55"
                    else -> "m55"
                }
            }.lowercase()
            val version = getProp("ro.unica.version").ifBlank { Build.DISPLAY }
            val timestamp = getProp("ro.unica.timestamp").toLongOrNull() ?: 0L
            val patch = Build.VERSION.SECURITY_PATCH
            return DeviceInfo(
                device = device,
                variant = variant,
                model = model,
                version = version,
                timestamp = timestamp,
                securityPatch = patch
            )
        }
    }
}
