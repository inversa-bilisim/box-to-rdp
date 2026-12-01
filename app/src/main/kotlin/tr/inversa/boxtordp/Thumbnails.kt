// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Inversa

package tr.inversa.boxtordp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.view.PixelCopy
import android.view.SurfaceView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * The small picture of the remote desktop on each connection tile: how the screen looked the last
 * time it was in front of us.
 *
 * Taken with PixelCopy straight from the session's SurfaceView, scaled on the way. That copies
 * only what the native side drew into the surface - the cursor layer and the session bar are
 * separate views and never end up in the picture - and needs nothing from the native code.
 *
 * Stored as one small JPEG per connection in the app's private directory. It does show what was
 * on the remote screen, on the box's own connection screen: worth saying to anyone who sets up a
 * box in a shared space.
 */
object Thumbnails {

    private const val DIR = "thumbs"
    private const val WIDTH = 384
    private const val TAG = "Thumbnails"

    /** Encoding and the disk write stay off the main thread; one at a time is plenty. */
    private val io = Executors.newSingleThreadExecutor()

    fun file(context: Context, profileId: String) = File(File(context.filesDir, DIR), "$profileId.jpg")

    fun load(context: Context, profileId: String): Bitmap? {
        val f = file(context, profileId)
        return if (f.exists()) runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull() else null
    }

    fun delete(context: Context, profileId: String) {
        file(context, profileId).delete()
    }

    fun capture(context: Context, view: SurfaceView, profileId: String, handler: Handler) {
        val surface = view.holder.surface
        if (surface == null || !surface.isValid || view.width <= 0 || view.height <= 0) return
        val height = (WIDTH.toLong() * view.height / view.width).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val app = context.applicationContext
        try {
            PixelCopy.request(view, bitmap, { result ->
                if (result != PixelCopy.SUCCESS) {
                    Native.nativeLog(TAG, "copy failed ($result)")
                    bitmap.recycle()
                } else if (isBlank(bitmap)) {
                    // nothing drawn yet, or the surface was already cleared: keep the old picture
                    bitmap.recycle()
                } else {
                    io.execute { save(app, profileId, bitmap) }
                }
            }, handler)
        } catch (e: IllegalArgumentException) {
            // the surface went away between the check and the request
            bitmap.recycle()
        }
    }

    /** One colour everywhere (black before the first frame, usually) is not worth keeping. */
    private fun isBlank(b: Bitmap): Boolean {
        val first = b.getPixel(0, 0)
        for (y in 0 until 8) for (x in 0 until 8) {
            if (b.getPixel(x * (b.width - 1) / 7, y * (b.height - 1) / 7) != first) return false
        }
        return true
    }

    /** Temporary file, synced, renamed: the box may lose power at any moment (CLAUDE.md). */
    private fun save(context: Context, profileId: String, bitmap: Bitmap) {
        val target = file(context, profileId)
        val temp = File(target.parentFile, "$profileId.tmp")
        try {
            target.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) throw java.io.IOException("rename failed")
            }
        } catch (e: Exception) {
            Native.nativeLog(TAG, "could not save: ${e.javaClass.simpleName}: ${e.message}")
            temp.delete()
        } finally {
            bitmap.recycle()
        }
    }
}
