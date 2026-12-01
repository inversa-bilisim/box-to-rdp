// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File
import java.util.Locale

/**
 * Finds plugged in USB sticks and reports whether this app may actually use them.
 *
 * A portable volume is mounted twice: /mnt/media_rw/<uuid> belongs to the media_rw group and is
 * off limits, the FUSE view /storage/<uuid> is the one apps see. Reading it needs no permission,
 * writing to it needs MANAGE_EXTERNAL_STORAGE, which is not grantable from the UI on a TV box:
 *
 *   adb shell appops set tr.inversa.boxtordp MANAGE_EXTERNAL_STORAGE allow
 */
object Storage {

    data class Volume(val id: String, val label: String, val path: String)

    /** True once the box has been given the one-off appops grant. */
    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /**
     * Which storage view this process was forked with. The zygote picks it once, from the
     * permissions the app had at that moment, so an appops grant given to a running app leaves
     * isExternalStorageManager() saying yes while the kernel still refuses every write:
     *
     *   /mnt/pass_through/... -> all files access really is in effect
     *   /mnt/user/...         -> the ordinary sandbox, writes to a stick will fail
     */
    fun mountMode(): String {
        val lines = try {
            File("/proc/self/mountinfo").readLines().filter { it.contains("/storage") }
        } catch (e: Exception) {
            return "mount mode: unreadable (${e.javaClass.simpleName})"
        }
        val mode = when {
            lines.any { it.contains("pass_through") } -> "pass_through (all files access active)"
            lines.any { it.contains("/mnt/user/") } -> "sandboxed (/mnt/user, writes will fail)"
            lines.isEmpty() -> "no /storage mount visible"
            else -> "unrecognised"
        }
        return "mount mode: $mode; " + lines.joinToString(" | ").take(900)
    }

    fun mountedRemovable(context: Context): List<Volume> {
        val manager = context.getSystemService(StorageManager::class.java) ?: return emptyList()
        return manager.storageVolumes.mapNotNull { volume ->
            if (!volume.isRemovable) return@mapNotNull null
            if (volume.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
            val dir = directoryOf(volume) ?: return@mapNotNull null
            val id = volume.uuid ?: dir.name
            Volume(id, shareName(volume, context, id), dir.absolutePath)
        }
    }

    private fun directoryOf(volume: StorageVolume): File? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return volume.directory
        // getPath() is hidden below API 30 but present since the beginning
        return try {
            val path = StorageVolume::class.java.getMethod("getPath").invoke(volume) as? String
            path?.let { File(it) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * What the share is called on the server (\\tsclient\<name>). Windows is unhappy with spaces
     * and non-ASCII here, and volume labels are full of both, so anything unusual falls back to
     * plain "USB".
     */
    private fun shareName(volume: StorageVolume, context: Context, id: String): String {
        val raw = try {
            volume.getDescription(context)
        } catch (e: Exception) {
            null
        }
        val clean = raw.orEmpty().uppercase(Locale.US).filter { it in 'A'..'Z' || it in '0'..'9' }
        return if (clean.length in 1..12) clean else "USB"
    }

    /**
     * Read, write and delete on the stick, so that one look at rdpperf.log answers "can the app
     * use it at all" without having to reach Windows first. Leaves nothing behind.
     */
    fun selfTest(volume: Volume): String = selfTest(volume.path, File(volume.path))

    /**
     * The same probe on internal storage. If this one passes while the stick fails, the refusal
     * belongs to the volume; if both fail, all files access never took effect for this process.
     */
    fun selfTestInternal(): String =
        selfTest("internal", Environment.getExternalStorageDirectory())

    private fun selfTest(label: String, dir: File): String {
        val report = StringBuilder("self test $label: ")

        val names = try {
            dir.list()
        } catch (e: Exception) {
            report.append("list FAILED (${e.javaClass.simpleName}: ${e.message})")
            return report.toString()
        }
        if (names == null) {
            report.append("list FAILED (null, no read access)")
            return report.toString()
        }
        report.append("list ok (${names.size} entries)")

        // narrow down where a refusal comes from: the volume root, the file name, or everything
        report.append(", canWrite=${safe { dir.canWrite() }}")
        val subdir = File(dir, "boxtordp-probe-dir")
        report.append(", mkdir=${safe { subdir.mkdir().also { subdir.delete() } }}")
        val plain = File(dir, "boxtordp-probe.txt")
        report.append(", plain name=${safe { plain.createNewFile().also { plain.delete() } }}")
        val existing = names.map { File(dir, it) }.firstOrNull { safe { it.isDirectory } == "true" }
        if (existing != null) {
            val inside = File(existing, "boxtordp-probe.txt")
            report.append(", in subfolder=${safe { inside.createNewFile().also { inside.delete() } }}")
        }

        val probe = File(dir, ".boxtordp-probe")
        val payload = ByteArray(1 shl 20) { (it and 0xff).toByte() }
        try {
            val started = System.nanoTime()
            probe.writeBytes(payload)
            val writeMs = (System.nanoTime() - started) / 1_000_000.0

            val readStarted = System.nanoTime()
            val back = probe.readBytes()
            val readMs = (System.nanoTime() - readStarted) / 1_000_000.0

            val intact = back.size == payload.size && back.contentEquals(payload)
            report.append(", write ok (1 MB in %.0f ms, %.1f MB/s)".format(writeMs, 1000.0 / writeMs))
            report.append(", read back %s (%.0f ms, %.1f MB/s)".format(
                if (intact) "ok" else "CORRUPT", readMs, 1000.0 / readMs))
        } catch (e: Exception) {
            report.append(", write FAILED (${e.javaClass.simpleName}: ${e.message})")
        } finally {
            try {
                if (probe.exists() && !probe.delete()) report.append(", delete FAILED")
            } catch (e: Exception) {
                report.append(", delete FAILED (${e.message})")
            }
        }
        return report.toString()
    }

    private fun <T> safe(block: () -> T): String = try {
        block().toString()
    } catch (e: Exception) {
        "${e.javaClass.simpleName}(${e.message?.substringAfterLast(": ") ?: ""})"
    }
}
