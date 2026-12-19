package com.smartess.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.util.SizeF
import java.util.Calendar
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Високочіткий Canvas-рендерер обох сторінок віджета (Сторінка 1: Інвертор, Сторінка 2: Відключення ЛОЕ)
 * точно під поточний розмір комірки віджета, щоб вертикальний свайп ListView перемикав сторінки 1-в-1.
 */
object WidgetPageRenderer {

    /** Поточний розмір віджета в dp з урахуванням орієнтації екрана. */
    fun resolveWidgetPortraitDp(context: Context, appWidgetId: Int): Pair<Float, Float> {
        val fallback = 264f to 188f
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return fallback
        return try {
            val isLandscape = context.resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(appWidgetId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                val sizes: ArrayList<SizeF>? =
                    options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                if (!sizes.isNullOrEmpty()) {
                    val cur = if (isLandscape) {
                        sizes.maxByOrNull { it.width }
                    } else {
                        sizes.minByOrNull { it.width }
                    } ?: sizes[0]
                    if (cur.width > 80f && cur.height > 70f) {
                        return cur.width to cur.height
                    }
                }
            }
            val w = options.getInt(
                if (isLandscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
                0
            ).toFloat()
            val h = options.getInt(
                if (isLandscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,
                0
            ).toFloat()
            if (w > 80f && h > 70f) w to h else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /** Якщо віджет достатньо високий — обидві сторінки вміщуються разом (без свайпу та точок). */
    /** 0 — пейджер, 1 — сторінки одна під одною (високий віджет), 2 — поруч зліва/справа (широкий). */
    fun combinedLayoutMode(context: Context, appWidgetId: Int): Int {
        val (wDp, hDp) = resolveWidgetPortraitDp(context, appWidgetId)
        return when {
            hDp >= 230f && hDp / wDp >= 1.2f -> 1
            wDp >= 290f && hDp >= 100f && wDp / hDp >= 1.7f -> 2
            else -> 0
        }
    }

    fun shouldUseCombinedLayout(context: Context, appWidgetId: Int): Boolean =
        combinedLayoutMode(context, appWidgetId) != 0

    fun renderCombinedBitmap(
        context: Context,
        appWidgetId: Int,
        data: InverterStatus,
        loeGroup: String,
        isRefreshing: Boolean = false
    ): Bitmap {
        val (wDp, hDp) = resolveWidgetPortraitDp(context, appWidgetId)
        val rawDensity = context.resources.displayMetrics.density
        val s = min(rawDensity, 540f / max(160f, wDp))
        val w = max(200, (wDp * s).toInt())
        val horizontal = combinedLayoutMode(context, appWidgetId) == 2
        val h = max(if (horizontal) 120 else 280, (hDp * s).toInt())

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val sep = Paint(Paint.ANTI_ALIAS_FLAG)
        sep.color = Color.argb(40, 255, 255, 255)

        if (horizontal) {
            val halfW = w / 2f
            canvas.save()
            canvas.clipRect(0f, 0f, halfW, h.toFloat())
            drawInverterPage(canvas, halfW, h.toFloat(), s, data, showDots = false, isRefreshing = isRefreshing)
            canvas.restore()

            canvas.save()
            canvas.translate(halfW, 0f)
            canvas.clipRect(0f, 0f, w - halfW, h.toFloat())
            drawOutagePage(canvas, w - halfW, h.toFloat(), s, data.outages, loeGroup, showDots = false)
            canvas.restore()

            canvas.drawRect(halfW - 0.5f * s, 16f * s, halfW + 0.5f * s, h - 16f * s, sep)
            return bmp
        }

        val half = h / 2f

        canvas.save()
        canvas.clipRect(0f, 0f, w.toFloat(), half)
        drawInverterPage(canvas, w.toFloat(), half, s, data, showDots = false, isRefreshing = isRefreshing)
        canvas.restore()

        canvas.save()
        canvas.translate(0f, half)
        canvas.clipRect(0f, 0f, w.toFloat(), h - half)
        drawOutagePage(canvas, w.toFloat(), h - half, s, data.outages, loeGroup, showDots = false)
        canvas.restore()

        canvas.drawRect(16f * s, half - 0.5f * s, w - 16f * s, half + 0.5f * s, sep)
        return bmp
    }

    fun renderPageBitmap(
        context: Context,
        appWidgetId: Int,
        pageIndex: Int,
        data: InverterStatus,
        loeGroup: String,
        isRefreshing: Boolean = false
    ): Bitmap {
        val (wDp, hDp) = resolveWidgetPortraitDp(context, appWidgetId)
        val rawDensity = context.resources.displayMetrics.density
        // Обмежуємо ширину до ~540px (~650 КБ на сторінку) для швидкого IPC і Retina-чіткості
        val s = min(rawDensity, 540f / max(160f, wDp))

        val w = max(200, (wDp * s).toInt())
        val h = max(140, (hDp * s).toInt())

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (pageIndex == 0) {
            drawInverterPage(canvas, w.toFloat(), h.toFloat(), s, data, showDots = true, isRefreshing = isRefreshing)
        } else {
            drawOutagePage(canvas, w.toFloat(), h.toFloat(), s, data.outages, loeGroup)
        }
        return bmp
    }

    private fun drawPageDots(canvas: Canvas, w: Float, h: Float, s: Float, activeIndex: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cx = w - 8f * s
        val cy = h / 2f
        val gap = 6.5f * s

        for (i in 0..1) {
            val dy = if (i == 0) cy - gap else cy + gap
            if (i == activeIndex) {
                // М'яке світіння активної точки
                paint.color = Color.argb(65, 249, 250, 251)
                canvas.drawCircle(cx, dy, 5.2f * s, paint)
                paint.color = Color.parseColor("#F9FAFB")
                canvas.drawCircle(cx, dy, 3.2f * s, paint)
            } else {
                paint.color = Color.argb(90, 156, 163, 175)
                canvas.drawCircle(cx, dy, 2.6f * s, paint)
            }
        }
    }

    private fun drawInverterPage(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: Float,
        data: InverterStatus,
        showDots: Boolean,
        isRefreshing: Boolean
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)

        val padL = 15f * s
        val padR = (if (showDots) 22f else 15f) * s
        val padT = 14f * s
        val padB = 14f * s

        // 1. Верхній рядок: неонова крапка + статус + час + шестерня
        val dotColor = try {
            Color.parseColor(data.colorHex)
        } catch (_: Exception) {
            Color.parseColor("#10B981")
        }
        val headerCy = padT + 11f * s
        paint.color = Color.argb(72, Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor))
        canvas.drawCircle(padL + 9f * s, headerCy, 9f * s, paint)
        paint.color = dotColor
        canvas.drawCircle(padL + 9f * s, headerCy, 5f * s, paint)

        // Час і шестерня справа
        tp.typeface = Typeface.DEFAULT
        tp.textSize = 11f * s
        tp.color = Color.parseColor("#6B7280")
        val timePart = if (data.updatedTimeShort != "--:--") "${data.updatedTimeShort}  ⚙" else "⚙"
        val rightMetaW = tp.measureText(timePart)
        val textBaseOffset = -(tp.ascent() + tp.descent()) / 2f
        canvas.drawText(timePart, w - padR - rightMetaW, headerCy + textBaseOffset, tp)

        // Заголовок статусу
        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = 16.5f * s
        tp.color = Color.parseColor("#F9FAFB")
        val statusStartX = padL + 24f * s
        val maxTitleW = max(40f, (w - padR - rightMetaW - 8f * s) - statusStartX)
        val rawTitle = if (isRefreshing) "Оновлення..." else data.label
        val titleFit = TextUtils.ellipsize(rawTitle, tp, maxTitleW, TextUtils.TruncateAt.END).toString()
        val titleOffset = -(tp.ascent() + tp.descent()) / 2f
        canvas.drawText(titleFit, statusStartX, headerCy + titleOffset, tp)

        // 2. Сітка 2x2 із 4 плиток
        val gridTop = padT + 31f * s
        val gap = 8f * s
        val tileW = (w - padL - padR - gap) / 2f
        val tileH = max(32f * s, (h - gridTop - padB - gap) / 2f)

        val loadText = "⚡ ${data.loadW} Вт"
        val batText = data.formatBatteryText()
        val gridText = "🔌 ${String.format(Locale.US, "%.1f", data.gridV)} В"
        val pvText = "☀️ ${data.pvW} Вт"

        drawMetricTile(canvas, paint, tp, padL, gridTop, tileW, tileH, s, "Споживання", loadText)
        drawMetricTile(canvas, paint, tp, padL + tileW + gap, gridTop, tileW, tileH, s, "Акумулятор", batText)
        drawMetricTile(canvas, paint, tp, padL, gridTop + tileH + gap, tileW, tileH, s, "Мережа", gridText)
        drawMetricTile(canvas, paint, tp, padL + tileW + gap, gridTop + tileH + gap, tileW, tileH, s, "Панелі", pvText)

        if (showDots) {
            drawPageDots(canvas, w, h, s, activeIndex = 0)
        }
    }

    private fun drawMetricTile(
        canvas: Canvas,
        paint: Paint,
        tp: TextPaint,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        s: Float,
        label: String,
        value: String
    ) {
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#1F2937")
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), 13f * s, 13f * s, paint)

        val innerPadX = 10f * s
        val maxTextW = max(20f, w - innerPadX * 1.8f)

        tp.typeface = Typeface.DEFAULT
        tp.textSize = 10.8f * s
        tp.color = Color.parseColor("#9CA3AF")
        val lblFit = TextUtils.ellipsize(label, tp, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(lblFit, x + innerPadX, y + h * 0.40f, tp)

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val valSize = if (w < 115f * s) 12.8f * s else 14.2f * s
        tp.textSize = valSize
        tp.color = Color.parseColor("#F9FAFB")
        val valFit = TextUtils.ellipsize(value, tp, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(valFit, x + innerPadX, y + h * 0.77f, tp)
    }

    private fun drawOutagePage(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: Float,
        schedule: OutageSchedule?,
        fallbackGroup: String,
        showDots: Boolean = true
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)

        val slots = schedule?.intervals ?: emptyList()
        val dense = slots.size > 2

        val padL = 16f * s
        val padR = (if (showDots) 23f else 16f) * s
        val padT = (if (dense) 12f else 15f) * s
        val padB = (if (dense) 13f else 19f) * s
        val contentW = w - padL - padR

        // 1. БЛОК ЗАГОЛОВКА: Бейдж Групи + Львівобленерго + час оновлення
        val hdrH = 21f * s
        val hdrCy = padT + hdrH / 2f
        val groupName = "Група ${(schedule?.group?.takeIf { it.isNotEmpty() }) ?: fallbackGroup}"

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = 11f * s
        val badgeTextW = tp.measureText(groupName)
        val badgeW = badgeTextW + 15f * s
        val badgeRect = RectF(padL, padT, padL + badgeW, padT + hdrH)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(52, 37, 99, 235)
        canvas.drawRoundRect(badgeRect, hdrH / 2f, hdrH / 2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * s
        paint.color = Color.argb(95, 59, 130, 246)
        canvas.drawRoundRect(badgeRect, hdrH / 2f, hdrH / 2f, paint)

        tp.color = Color.parseColor("#93C5FD")
        canvas.drawText(
            groupName,
            padL + 7.5f * s,
            hdrCy - (tp.ascent() + tp.descent()) / 2f,
            tp
        )

        // Час оновлення справа
        val updStr = schedule?.updatedTime ?: ""
        tp.typeface = Typeface.DEFAULT
        tp.textSize = 10.8f * s
        tp.color = Color.parseColor("#6B7280")
        val updW = if (updStr.isNotEmpty()) tp.measureText(updStr) else 0f
        if (updStr.isNotEmpty()) {
            canvas.drawText(updStr, w - padR - updW, hdrCy - (tp.ascent() + tp.descent()) / 2f, tp)
        }

        // Назва "Львівобленерго"
        val brandX = padL + badgeW + 6.5f * s
        val maxBrandW = (w - padR - updW - 6f * s) - brandX
        if (maxBrandW > 28f * s) {
            tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            tp.textSize = 12f * s
            tp.color = Color.parseColor("#D1D5DB")
            val brandFit = TextUtils.ellipsize("Львівобленерго", tp, maxBrandW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(brandFit, brandX, hdrCy - (tp.ascent() + tp.descent()) / 2f, tp)
        }

        // Якщо відключень немає (або дані ще завантажуються)
        if (schedule == null || !schedule.hasOutages || slots.isEmpty()) {
            val boxTop = padT + hdrH + 11f * s
            val boxRect = RectF(padL, boxTop, w - padR, h - padT)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(20, 16, 185, 129)
            canvas.drawRoundRect(boxRect, 15f * s, 15f * s, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * s
            paint.color = Color.argb(56, 16, 185, 129)
            canvas.drawRoundRect(boxRect, 15f * s, 15f * s, paint)

            val cx = boxRect.centerX()
            val cy = boxRect.centerY()

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(45, 16, 185, 129)
            canvas.drawCircle(cx, cy - 16f * s, 14f * s, paint)

            tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            tp.textSize = 14f * s
            tp.color = Color.parseColor("#34D399")
            val checkW = tp.measureText("✓")
            canvas.drawText("✓", cx - checkW / 2f, cy - 16f * s - (tp.ascent() + tp.descent()) / 2f, tp)

            val msg = if (schedule == null) "Оновлення графіка..." else "Сьогодні відключень немає"
            tp.textSize = 13.5f * s
            tp.color = Color.parseColor("#ECFDF5")
            val msgFit = TextUtils.ellipsize(msg, tp, contentW - 16f * s, TextUtils.TruncateAt.END).toString()
            val msgW = tp.measureText(msgFit)
            canvas.drawText(msgFit, cx - msgW / 2f, cy + 10f * s, tp)

            tp.typeface = Typeface.DEFAULT
            tp.textSize = 10.8f * s
            tp.color = Color.parseColor("#9CA3AF")
            val sub = "Електроенергія є весь день"
            val subFit = TextUtils.ellipsize(sub, tp, contentW - 16f * s, TextUtils.TruncateAt.END).toString()
            val subW = tp.measureText(subFit)
            canvas.drawText(subFit, cx - subW / 2f, cy + 27f * s, tp)

            if (showDots) drawPageDots(canvas, w, h, s, activeIndex = 1)
            return
        }

        // Розрахунок висот 4 блоків для ІДЕАЛЬНО РІВНОЇ відстані між кожним із них (space-between)
        val cols = if (contentW < 175f * s) 1 else 2
        val numChipRows = ceil(slots.size / cols.toDouble()).toInt().coerceAtLeast(1)
        val chipH = (if (dense) 18.5f else 22.5f) * s
        val chipGapY = (if (dense) 3.5f else 5f) * s
        val block4H = numChipRows * chipH + (numChipRows - 1) * chipGapY

        val block2H = (if (dense) 16f else 18f) * s
        val barH = (if (dense) 9.5f else 11.5f) * s
        val labelsGap = (if (dense) 4f else 5.5f) * s
        val labelsH = 11f * s
        val block3H = barH + labelsGap + labelsH

        val availInnerH = h - padT - padB
        val totalBlocksH = hdrH + block2H + block3H + block4H
        val evenGap = max(4f * s, (availInnerH - totalBlocksH) / 3f)

        val y2 = padT + hdrH + evenGap
        val y3 = y2 + block2H + evenGap
        val y4 = y3 + block3H + evenGap

        // 2. БЛОК: Без світла: X год
        val b2Cy = y2 + block2H / 2f
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(75, 239, 68, 68)
        canvas.drawCircle(padL + 4.5f * s, b2Cy, 6.5f * s, paint)
        paint.color = Color.parseColor("#EF4444")
        canvas.drawCircle(padL + 4.5f * s, b2Cy, 4f * s, paint)

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (dense) 13f else 14.5f) * s
        tp.color = Color.parseColor("#FCA5A5")
        val hoursTitle = "Без світла: ${schedule.totalHoursText}"
        val hoursFit = TextUtils.ellipsize(hoursTitle, tp, contentW - 16f * s, TextUtils.TruncateAt.END).toString()
        canvas.drawText(hoursFit, padL + 15f * s, b2Cy - (tp.ascent() + tp.descent()) / 2f, tp)

        // 3. БЛОК: Шкала доби 00 .. 06 .. 12 .. 18 .. 00
        val trackRect = RectF(padL, y3, padL + contentW, y3 + barH)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(42, 16, 185, 129)
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * s
        paint.color = Color.argb(72, 16, 185, 129)
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, paint)

        // Поділки кожні 6 годин
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(34, 255, 255, 255)
        for (frac in floatArrayOf(0.25f, 0.5f, 0.75f)) {
            val tx = padL + contentW * frac
            canvas.drawRect(tx, y3 + 2f * s, tx + 1f * s, y3 + barH - 2f * s, paint)
        }

        // Червоні відрізки відключень
        for (slot in slots) {
            val sh = slot.startH.coerceIn(0f, 24f)
            val eh = slot.todayEndH.coerceIn(sh, 24f)
            val segLeft = padL + (sh / 24f) * contentW

            if (slot.continuesTomorrow) {
                // Червона лінія НЕ закінчується на 00 — тягнеться з градієнтом до самого краю картки!
                val openRect = RectF(segLeft, y3 - 0.5f * s, w, y3 + barH + 0.5f * s)
                val r = (barH + 1f * s) / 2f
                val openPath = Path().apply {
                    addRoundRect(
                        openRect,
                        floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r),
                        Path.Direction.CW
                    )
                }
                val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    shader = LinearGradient(
                        segLeft,
                        y3,
                        w,
                        y3,
                        intArrayOf(
                            Color.parseColor("#EF4444"),
                            Color.parseColor("#EF4444"),
                            Color.argb(45, 239, 68, 68)
                        ),
                        floatArrayOf(0f, 0.72f, 1f),
                        Shader.TileMode.CLAMP
                    )
                }
                canvas.drawPath(openPath, gradPaint)
            } else {
                val segW = max(barH * 0.75f, ((eh - sh) / 24f) * contentW)
                val segRect = RectF(segLeft, y3 - 0.5f * s, min(padL + contentW, segLeft + segW), y3 + barH + 0.5f * s)
                paint.style = Paint.Style.FILL
                paint.color = Color.parseColor("#EF4444")
                canvas.drawRoundRect(segRect, (barH + 1f * s) / 2f, (barH + 1f * s) / 2f, paint)
            }
        }

        // Біла риска поточного часу ("зараз")
        val cal = Calendar.getInstance()
        val nowFrac = ((cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f) / 24f).coerceIn(0f, 1f)
        val nowX = padL + nowFrac * contentW
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#F9FAFB")
        canvas.drawRoundRect(
            RectF(nowX - 1f * s, y3 - 3.5f * s, nowX + 1f * s, y3 + barH + 3.5f * s),
            1.5f * s,
            1.5f * s,
            paint
        )

        // Підписи 00  06  12  18  00
        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (dense) 9.8f else 10.5f) * s
        tp.color = Color.parseColor("#6B7280")
        val ticks = arrayOf("00", "06", "12", "18", "00")
        val labelBaseY = y3 + barH + labelsGap - tp.ascent()
        for (i in ticks.indices) {
            val lbl = ticks[i]
            val lw = tp.measureText(lbl)
            val lx = when (i) {
                0 -> padL
                4 -> padL + contentW - lw
                else -> padL + contentW * (i * 0.25f) - lw / 2f
            }
            canvas.drawText(lbl, lx, labelBaseY, tp)
        }

        // 4. БЛОК: "Час:" + сітка слотів (2 в 1 рядок; при переносі — рівний відступ зліва!)
        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (dense) 10.5f else 11.2f) * s
        tp.color = Color.parseColor("#9CA3AF")
        val capStr = "Час:"
        val capW = tp.measureText(capStr)
        val firstRowCy = y4 + chipH / 2f
        canvas.drawText(capStr, padL, firstRowCy - (tp.ascent() + tp.descent()) / 2f, tp)

        val chipsStartX = padL + capW + 6f * s
        val chipsAvailW = max(60f * s, (padL + contentW) - chipsStartX)
        val chipGapX = 5f * s
        val singleChipMode = slots.size == 1 && cols == 2
        val chipColW = if (cols == 2) (chipsAvailW - chipGapX) / 2f else chipsAvailW

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (dense) 10.3f else 11.2f) * s

        for (idx in slots.indices) {
            val rIdx = idx / cols
            val cIdx = idx % cols
            val cxLeft = chipsStartX + cIdx * (chipColW + chipGapX)
            val cyTop = y4 + rIdx * (chipH + chipGapY)

            val txt = slots[idx].label
            val measuredTxt = tp.measureText(txt)
            val actualChipW = if (singleChipMode) min(chipsAvailW, measuredTxt + 16f * s) else chipColW
            val chipRect = RectF(cxLeft, cyTop, cxLeft + actualChipW, cyTop + chipH)

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(36, 239, 68, 68)
            val cr = (if (dense) 6f else 7.5f) * s
            canvas.drawRoundRect(chipRect, cr, cr, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * s
            paint.color = Color.argb(82, 239, 68, 68)
            canvas.drawRoundRect(chipRect, cr, cr, paint)

            tp.color = Color.parseColor("#FECACA")
            val fitTxt = TextUtils.ellipsize(txt, tp, actualChipW - 8f * s, TextUtils.TruncateAt.END).toString()
            val fw = tp.measureText(fitTxt)
            canvas.drawText(
                fitTxt,
                chipRect.centerX() - fw / 2f,
                chipRect.centerY() - (tp.ascent() + tp.descent()) / 2f,
                tp
            )
        }

        if (showDots) drawPageDots(canvas, w, h, s, activeIndex = 1)
    }
}
