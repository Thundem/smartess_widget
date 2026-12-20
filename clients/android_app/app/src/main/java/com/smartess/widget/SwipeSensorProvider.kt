package com.smartess.widget

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream

/**
 * Легкий локальний ContentProvider для миттєвого перехоплення вертикального свайпу
 * із прозорого сенсора віджета та запуску анімованого перемикання сторінки у ViewFlipper.
 *
 * Формат URI: content://com.smartess.widget.swipe/flip/{appWidgetId}/{targetPage}/{token}
 */
class SwipeSensorProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.smartess.widget.swipe"
    }

    @Volatile
    private var cachedTransparentPng: File? = null

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/png"

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException("Context unavailable")
        val segments = uri.pathSegments
        // Очікуємо: ["flip", "{widgetId}", "{targetPage}", "{token}"]
        if (segments.size >= 4 && segments[0] == "flip") {
            val widgetId = segments[1].toIntOrNull()
            val targetPage = segments[2].toIntOrNull()
            val token = segments[3].toLongOrNull()
            if (widgetId != null && targetPage != null && token != null) {
                SmartEssWidgetProvider.onSwipeSensorTriggered(
                    context = ctx.applicationContext,
                    widgetId = widgetId,
                    targetPage = targetPage,
                    token = token
                )
            }
        }
        val png = ensureOnePixelPng(ctx.cacheDir)
        return ParcelFileDescriptor.open(png, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun ensureOnePixelPng(cacheDir: File): File {
        cachedTransparentPng?.takeIf { it.exists() && it.length() > 0L }?.let { return it }
        synchronized(this) {
            cachedTransparentPng?.takeIf { it.exists() && it.length() > 0L }?.let { return it }
            val out = File(cacheDir, "swipe_probe_1x1.png")
            val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.TRANSPARENT)
            FileOutputStream(out).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
                fos.flush()
            }
            bmp.recycle()
            cachedTransparentPng = out
            return out
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
