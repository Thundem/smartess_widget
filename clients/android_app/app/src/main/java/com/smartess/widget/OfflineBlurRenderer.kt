package com.smartess.widget

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import java.util.Locale

/**
 * Генерує розмитий (Gaussian/Box blur) фон картки віджета з останніми відомими плитками,
 * щоб оверлей «Немає з'єднання» виглядав як матове розмите скло поверх інтерфейсу віджета.
 */
object OfflineBlurRenderer {

    private const val WIDTH = 280
    private const val HEIGHT = 186
    private const val CORNER_RADIUS = 28f
    private const val BLUR_RADIUS = 8

    fun renderBlurredCard(cached: InverterStatus?): Bitmap {
        val raw = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(raw)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1. Базовий фон віджета (#111827)
        paint.color = Color.parseColor("#111827")
        canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)

        // 2. Верхній індикатор і заголовок (силует)
        val dotColor = try {
            Color.parseColor(cached?.colorHex ?: "#10B981")
        } catch (_: Exception) {
            Color.parseColor("#10B981")
        }
        paint.color = dotColor
        canvas.drawCircle(24f, 26f, 7f, paint)

        paint.color = Color.parseColor("#F9FAFB")
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 16f
        canvas.drawText(cached?.label ?: "Мережа є", 40f, 32f, paint)

        // 3. Чотири плитки 2x2 (#1F2937) із текстом під розмиття
        val pad = 16f
        val gap = 10f
        val topY = 48f
        val tileW = (WIDTH - pad * 2 - gap) / 2f
        val tileH = (HEIGHT - topY - pad - gap) / 2f

        val loadText = if (cached != null) "⚡ ${cached.loadW} Вт" else "⚡ 380 Вт"
        val batText = cached?.formatBatteryText() ?: "🔋 54.5 В"
        val gridText = if (cached != null) {
            "🔌 ${String.format(Locale.US, "%.1f", cached.gridV)} В"
        } else {
            "🔌 220.0 В"
        }
        val pvText = if (cached != null) "☀️ ${cached.pvW} Вт" else "☀️ 0 Вт"

        drawTile(canvas, paint, pad, topY, tileW, tileH, "Споживання", loadText)
        drawTile(canvas, paint, pad + tileW + gap, topY, tileW, tileH, "Акумулятор", batText)
        drawTile(canvas, paint, pad, topY + tileH + gap, tileW, tileH, "Мережа", gridText)
        drawTile(canvas, paint, pad + tileW + gap, topY + tileH + gap, tileW, tileH, "Панелі", pvText)

        // 4. Трипрохідне розмиття (апроксимація Gaussian Blur)
        val blurred = boxBlur(raw, BLUR_RADIUS, passes = 3)
        if (blurred !== raw) {
            raw.recycle()
        }

        // 5. Матове затемнення поверх розмиття + заокруглення кутів картки
        val finalBmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(finalBmp)
        val rect = RectF(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat())

        val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(blurred, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        outCanvas.drawRoundRect(rect, CORNER_RADIUS, CORNER_RADIUS, shaderPaint)
        blurred.recycle()

        // Напівпрозора вуаль матового скла (#9E0B0F19) для високої контрастності тексту
        val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9E0B0F19")
        }
        outCanvas.drawRoundRect(rect, CORNER_RADIUS, CORNER_RADIUS, scrimPaint)

        // Тонка рамка картки
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.parseColor("#FF1F2937")
        }
        outCanvas.drawRoundRect(
            RectF(0.75f, 0.75f, WIDTH - 0.75f, HEIGHT - 0.75f),
            CORNER_RADIUS,
            CORNER_RADIUS,
            strokePaint
        )

        return finalBmp
    }

    private fun drawTile(
        canvas: Canvas,
        paint: Paint,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        title: String,
        value: String
    ) {
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#263244")
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), 14f, 14f, paint)

        paint.color = Color.parseColor("#9CA3AF")
        paint.typeface = Typeface.DEFAULT
        paint.textSize = 11f
        canvas.drawText(title, x + 10f, y + h * 0.42f, paint)

        paint.color = Color.parseColor("#F9FAFB")
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = 14f
        canvas.drawText(value, x + 10f, y + h * 0.78f, paint)
    }

    private fun boxBlur(src: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = src.width
        val h = src.height
        var current = IntArray(w * h)
        var temp = IntArray(w * h)
        src.getPixels(current, 0, w, 0, 0, w, h)

        val div = radius * 2 + 1

        repeat(passes) {
            // Горизонтальний прохід
            for (y in 0 until h) {
                val rowOffset = y * w
                for (x in 0 until w) {
                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    for (k in -radius..radius) {
                        val px = (x + k).coerceIn(0, w - 1)
                        val c = current[rowOffset + px]
                        rSum += (c shr 16) and 0xFF
                        gSum += (c shr 8) and 0xFF
                        bSum += c and 0xFF
                    }
                    temp[rowOffset + x] =
                        (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                }
            }

            // Вертикальний прохід
            for (x in 0 until w) {
                for (y in 0 until h) {
                    var rSum = 0
                    var gSum = 0
                    var bSum = 0
                    for (k in -radius..radius) {
                        val py = (y + k).coerceIn(0, h - 1)
                        val c = temp[py * w + x]
                        rSum += (c shr 16) and 0xFF
                        gSum += (c shr 8) and 0xFF
                        bSum += c and 0xFF
                    }
                    current[y * w + x] =
                        (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(current, 0, w, 0, 0, w, h)
        return out
    }
}
