package io.subhu2008.unicaota

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

enum class OtaPhase {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    READY,
    INSTALLING,
    ERROR,
    CANCELLED
}

data class OtaSnapshot(
    val phase: OtaPhase = OtaPhase.IDLE,
    val title: String? = null,
    val detail: String? = null,
    val chipText: String? = null,
    val progress: Int = -1,
    val progressText: String? = null,
    val entry: UpdateEntry? = null,
    val packageFile: File? = null,
    val isLocal: Boolean = false
) {
    val isBusy: Boolean
        get() = phase == OtaPhase.DOWNLOADING ||
            phase == OtaPhase.VERIFYING ||
            phase == OtaPhase.INSTALLING
}

object OtaPaths {
    val PRIMARY_DIR = File("/data/cache/unica_ota")
    val LEGACY_CACHE_DIR = File("/cache/unica_ota")
    val ORS_FILE = File("/cache/recovery/openrecoveryscript")

    fun safeName(filename: String): String =
        filename.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun resolveStagingDir(context: Context): File {
        if (PRIMARY_DIR.exists() || PRIMARY_DIR.mkdirs()) {
            PRIMARY_DIR.setReadable(true, false)
            PRIMARY_DIR.setExecutable(true, false)
            if (PRIMARY_DIR.canWrite()) {
                return PRIMARY_DIR
            }
        }
        val fallbackDir = File(context.filesDir, "ota")
        fallbackDir.mkdirs()
        fallbackDir.setReadable(true, false)
        fallbackDir.setExecutable(true, false)
        return fallbackDir
    }

    fun resolveTargetFile(context: Context, filename: String): File =
        File(resolveStagingDir(context), safeName(filename))

    fun stagingDirs(context: Context): List<File> =
        listOf(PRIMARY_DIR, LEGACY_CACHE_DIR, File(context.filesDir, "ota"))

    fun findExistingZip(context: Context, entry: UpdateEntry): File? {
        val name = safeName(entry.filename)
        for (dir in listOf(PRIMARY_DIR, File(context.filesDir, "ota"))) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.length() > 0L) {
                if (entry.size <= 0L || candidate.length() == entry.size) {
                    return candidate
                }
            }
        }
        return null
    }

    fun clearOtherFiles(context: Context, keep: File?) {
        val keepPath = keep?.absolutePath
        stagingDirs(context).forEach { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { child ->
                    if (child.isFile && child.absolutePath != keepPath) {
                        child.delete()
                    }
                }
            }
        }
    }

    fun deletePackageAndPart(file: File?) {
        if (file == null) return
        if (file.exists()) file.delete()
        val part = File(file.parentFile, "${file.name}.part")
        if (part.exists()) part.delete()
    }

    fun sha256(file: File, cancelFlag: AtomicBoolean? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                if (cancelFlag?.get() == true) {
                    throw InterruptedException("Cancelled")
                }
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) {
            String.format(Locale.US, "%.2f GiB", mb / 1024.0)
        } else {
            String.format(Locale.US, "%.1f MiB", mb)
        }
    }
}

object OtaController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(OtaSnapshot) -> Unit>()

    val cancelFlag = AtomicBoolean(false)

    @Volatile
    var snapshot: OtaSnapshot = OtaSnapshot()
        private set

    fun update(newSnapshot: OtaSnapshot) {
        snapshot = newSnapshot
        mainHandler.post {
            for (listener in listeners) {
                listener(newSnapshot)
            }
        }
    }

    fun addListener(listener: (OtaSnapshot) -> Unit) {
        listeners.add(listener)
        val current = snapshot
        mainHandler.post { listener(current) }
    }

    fun removeListener(listener: (OtaSnapshot) -> Unit) {
        listeners.remove(listener)
    }
}
