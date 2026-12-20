package com.smartess.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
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
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Високочіткий Canvas-рендерер сторінок віджета (Сторінка 1: Інвертор, Сторінка 2: Відключення ЛОЕ)
 * із точною адаптацією під реальний розмір віджета (пейджер або 2 сторінки разом: зверху/знизу чи зліва/справа).
 */
object WidgetPageRenderer {

    /**
     * Точний поточний розмір віджета в dp з урахуванням орієнтації екрана та особливості Xiaomi MIUI/HyperOS,
     * де OPTION_APPWIDGET_SIZES інколи містить (minW, minH) і (maxW, maxH) замість портрет/альбом пар.
     */
    fun resolveWidgetCurrentDp(context: Context, appWidgetId: Int): Pair<Float, Float> {
        val fallback = 264f to 188f
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return fallback
        return try {
            val isLandscape = context.resources.configuration.orientation ==
                Configuration.ORIENTATION_LANDSCAPE
            val options = AppWidgetManager.getInstance(context).getAppWidgetOptions(appWidgetId)

            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).toFloat()
            val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0).toFloat()
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0).toFloat()
            val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).toFloat()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                val sizes: ArrayList<SizeF>? =
                    options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                if (!sizes.isNullOrEmpty()) {
                    if (sizes.size == 1) {
                        val only = sizes[0]
                        if (only.width > 70f && only.height > 60f) {
                            return only.width to only.height
                        }
                    } else {
                        val narrow = sizes.minByOrNull { it.width } ?: sizes[0]
                        val wide = sizes.maxByOrNull { it.width } ?: sizes[sizes.lastIndex]
                        // У справжній парі (portrait, landscape) портретна ширина менша, а висота більша.
                        // Якщо ж у narrow і ширина, і висота менші за wide — лаунчер передав (min, max) межі.
                        val isTrueOrientationPair = narrow.height >= wide.height
                        val resolvedW: Float
                        val resolvedH: Float
                        if (isTrueOrientationPair) {
                            val chosen = if (isLandscape) wide else narrow
                            resolvedW = chosen.width
                            resolvedH = chosen.height
                        } else {
                            resolvedW = if (isLandscape) wide.width else narrow.width
                            resolvedH = if (isLandscape) narrow.height else wide.height
                        }
                        if (resolvedW > 70f && resolvedH > 60f) {
                            return resolvedW to resolvedH
                        }
                    }
                }
            }

            val w = if (isLandscape) maxW else minW
            val h = if (isLandscape) minH else maxH
            if (w > 70f && h > 60f) w to h else fallback
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * 0 — односторінковий пейджер зі свайпом та точками (2x1, 2x2, 3x1, 3x2);
     * 1 — дві сторінки зверху і знизу (висота >= 3 рядків: 2x3, 3x3, 4x3+);
     * 2 — дві сторінки зліва і справа (ширина > 3 колонок, тобто 4x1, 4x2+).
     */
    fun combinedLayoutMode(context: Context, appWidgetId: Int): Int {
        val (wDp, hDp) = resolveWidgetCurrentDp(context, appWidgetId)
        val screenW = context.resources.configuration.screenWidthDp
            .takeIf { it > 200 }?.toFloat() ?: 392f

        // Більше 3 колонок (4+ колонок на стандартній 4- або 5-колонковій сітці)
        val isMoreThanThreeCols = wDp >= max(298f, screenW * 0.76f)
        // Висота від 3 рядків робочого столу (2 рядки *x2 мають ~185..240 dp, 3 рядки *x3 — ~285..360 dp)
        val isThreeOrMoreRows = hDp >= 275f

        return when {
            isThreeOrMoreRows && (!isMoreThanThreeCols || hDp >= wDp * 0.82f) -> 1
            isMoreThanThreeCols -> 2
            else -> 0
        }
    }

    fun shouldUseCombinedLayout(context: Context, appWidgetId: Int): Boolean =
        combinedLayoutMode(context, appWidgetId) != 0

    /**
     * Обчислює повний нативний масштаб екрана (1:1 у фізичних пікселях дисплея, rawDensity),
     * із безпечним захистом від ліміту Android AppWidgetServiceImpl (mMaxWidgetBitmapMemory = 1.5x екрана),
     * щоб при будь-якому розмірі віджета (від 2x1 до 4x4+) текст та іконки були максимально чіткими без розмиття.
     */
    private fun resolveCrispRenderScale(
        context: Context,
        wDp: Float,
        hDp: Float,
        bitmapCountInUpdate: Int
    ): Float {
        val dm = context.resources.displayMetrics
        val rawDensity = dm.density.coerceAtLeast(1f)
        val screenPixels = max(320L * 480L, dm.widthPixels.toLong() * dm.heightPixels.toLong())
        // Виділяємо до ~1.05 площі екрана сумарно на всі сторінки у RemoteViews (ліміт системи = 1.50 площі екрана)
        val maxPixelsPerBitmap = (screenPixels * 1.05 / max(1, bitmapCountInUpdate)).toLong()
        val areaDp = max(1f, wDp * hDp)
        val maxSafeScale = sqrt(maxPixelsPerBitmap.toDouble() / areaDp.toDouble()).toFloat()
        return min(rawDensity, maxSafeScale).coerceAtLeast(1f)
    }

    private fun createCrispTextPaint(): TextPaint {
        return TextPaint(
            Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG
        )
    }

    fun renderCombinedBitmap(
        context: Context,
        appWidgetId: Int,
        data: InverterStatus,
        loeGroup: String,
        isRefreshing: Boolean = false
    ): Bitmap {
        val (wDp, hDp) = resolveWidgetCurrentDp(context, appWidgetId)
        val s = resolveCrispRenderScale(context, wDp, hDp, bitmapCountInUpdate = 1)
        val horizontal = combinedLayoutMode(context, appWidgetId) == 2
        val w = max(200, (wDp * s).roundToInt())
        val h = max(if (horizontal) 96 else 260, (hDp * s).roundToInt())

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Суцільний непрозорий заокруглений фон картки, щоб при ресайзі ніколи не було накладань
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cardRect = RectF(0f, 0f, w.toFloat(), h.toFloat())
        bgPaint.style = Paint.Style.FILL
        bgPaint.color = Color.parseColor("#111827")
        canvas.drawRoundRect(cardRect, 24f * s, 24f * s, bgPaint)
        bgPaint.style = Paint.Style.STROKE
        bgPaint.strokeWidth = 1f * s
        bgPaint.color = Color.parseColor("#1F2937")
        canvas.drawRoundRect(
            RectF(0.5f * s, 0.5f * s, w - 0.5f * s, h - 0.5f * s),
            24f * s,
            24f * s,
            bgPaint
        )

        val sep = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(42, 255, 255, 255)
        }

        if (horizontal) {
            val halfW = w / 2f
            canvas.save()
            canvas.clipRect(0f, 0f, halfW, h.toFloat())
            drawInverterPage(
                canvas = canvas,
                w = halfW,
                h = h.toFloat(),
                s = s,
                data = data,
                showDots = false,
                showGear = false,
                isRefreshing = isRefreshing
            )
            canvas.restore()

            canvas.save()
            canvas.translate(halfW, 0f)
            canvas.clipRect(0f, 0f, w - halfW, h.toFloat())
            drawOutagePage(
                canvas = canvas,
                w = w - halfW,
                h = h.toFloat(),
                s = s,
                schedule = data.outages,
                fallbackGroup = loeGroup,
                fallbackSyncTime = data.updatedTimeShort,
                showDots = false,
                showGear = true,
                isRefreshing = isRefreshing
            )
            canvas.restore()

            canvas.drawRect(halfW - 0.5f * s, 14f * s, halfW + 0.5f * s, h - 14f * s, sep)
            return bmp
        }

        val halfH = h / 2f
        canvas.save()
        canvas.clipRect(0f, 0f, w.toFloat(), halfH)
        drawInverterPage(
            canvas = canvas,
            w = w.toFloat(),
            h = halfH,
            s = s,
            data = data,
            showDots = false,
            showGear = true,
            isRefreshing = isRefreshing
        )
        canvas.restore()

        canvas.save()
        canvas.translate(0f, halfH)
        canvas.clipRect(0f, 0f, w.toFloat(), h - halfH)
        drawOutagePage(
            canvas = canvas,
            w = w.toFloat(),
            h = h - halfH,
            s = s,
            schedule = data.outages,
            fallbackGroup = loeGroup,
            fallbackSyncTime = data.updatedTimeShort,
            showDots = false,
            showGear = false,
            isRefreshing = isRefreshing
        )
        canvas.restore()

        canvas.drawRect(16f * s, halfH - 0.5f * s, w - 16f * s, halfH + 0.5f * s, sep)
        return bmp
    }

    fun renderPageBitmap(
        context: Context,
        appWidgetId: Int,
        pageIndex: Int,
        data: InverterStatus,
        loeGroup: String,
        isRefreshing: Boolean = false,
        drawEmbeddedDots: Boolean = false,
        reserveRightDotsSpace: Boolean = true
    ): Bitmap {
        val (wDp, hDp) = resolveWidgetCurrentDp(context, appWidgetId)
        val s = resolveCrispRenderScale(context, wDp, hDp, bitmapCountInUpdate = 2)

        val w = max(160, (wDp * s).roundToInt())
        val h = max(92, (hDp * s).roundToInt())

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        if (pageIndex == 0) {
            drawInverterPage(
                canvas = canvas,
                w = w.toFloat(),
                h = h.toFloat(),
                s = s,
                data = data,
                showDots = drawEmbeddedDots,
                reserveDotsSpace = reserveRightDotsSpace,
                showGear = true,
                isRefreshing = isRefreshing
            )
        } else {
            drawOutagePage(
                canvas = canvas,
                w = w.toFloat(),
                h = h.toFloat(),
                s = s,
                schedule = data.outages,
                fallbackGroup = loeGroup,
                fallbackSyncTime = data.updatedTimeShort,
                showDots = drawEmbeddedDots,
                reserveDotsSpace = reserveRightDotsSpace,
                showGear = true,
                isRefreshing = isRefreshing
            )
        }
        return bmp
    }

    /**
     * Прозорий спейсер у форматі ALPHA_8 (1 байт/піксель — у 4 рази легший за ARGB_8888),
     * щоб залишити весь бюджет пам'яті під максимальну Retina/FullHD-чіткість видимих сторінок.
     */
    fun renderSensorRestSpacerBitmap(context: Context, appWidgetId: Int): Bitmap {
        val (wDp, hDp) = resolveWidgetCurrentDp(context, appWidgetId)
        val density = context.resources.displayMetrics.density.coerceIn(1f, 3.5f)
        val sensorWidthDp = max(80f, wDp - 24f)
        val sensorBodyDp = max(60f, (hDp - 38f) + 22f)
        val sensorWidthPx = max(140, (sensorWidthDp * density).roundToInt())
        val sensorHeightPx = max(110, (sensorBodyDp * density).roundToInt())
        return Bitmap.createBitmap(sensorWidthPx, sensorHeightPx, Bitmap.Config.ALPHA_8)
    }

    /** Короткий прозорий елемент-тригер за межами екрана (ALPHA_8). */
    fun renderSensorTriggerSpacerBitmap(): Bitmap {
        return Bitmap.createBitmap(240, 64, Bitmap.Config.ALPHA_8)
    }

    private fun drawPageDots(canvas: Canvas, w: Float, h: Float, s: Float, activeIndex: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val cx = w - 8f * s
        val cy = h / 2f
        val gap = 6.5f * s

        for (i in 0..1) {
            val dy = if (i == 0) cy - gap else cy + gap
            if (i == activeIndex) {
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
        reserveDotsSpace: Boolean = showDots,
        showGear: Boolean,
        isRefreshing: Boolean
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val tp = createCrispTextPaint()

        val compactH = h < 138f * s
        val padL = (if (w < 195f * s) 11f else 15f) * s
        val padR = (if (showDots || reserveDotsSpace) 22f else if (w < 195f * s) 11f else 15f) * s
        val padT = (if (compactH) 8f else 14f) * s
        val padB = (if (compactH) 8f else 14f) * s

        // 1. Верхній рядок: неонова крапка + статус + час + шестерня
        val dotColor = try {
            Color.parseColor(data.colorHex)
        } catch (_: Exception) {
            Color.parseColor("#10B981")
        }
        val headerCy = padT + (if (compactH) 8.5f else 11f) * s
        val glowR = (if (compactH) 7f else 9f) * s
        val coreR = (if (compactH) 4f else 5f) * s
        paint.color = Color.argb(72, Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor))
        canvas.drawCircle(padL + glowR, headerCy, glowR, paint)
        paint.color = dotColor
        canvas.drawCircle(padL + glowR, headerCy, coreR, paint)

        // Час і (за потреби) шестерня справа
        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (compactH || w < 195f * s) 9.8f else 11f) * s
        tp.color = Color.parseColor("#6B7280")
        val hasValidTime = data.updatedTimeShort.isNotEmpty() && data.updatedTimeShort != "--:--"
        val timePart = when {
            hasValidTime && showGear -> "${data.updatedTimeShort}  ⚙"
            hasValidTime -> data.updatedTimeShort
            showGear -> "⚙"
            else -> ""
        }
        val rightMetaW = if (timePart.isNotEmpty()) tp.measureText(timePart) else 0f
        if (timePart.isNotEmpty()) {
            val textBaseOffset = -(tp.ascent() + tp.descent()) / 2f
            canvas.drawText(timePart, w - padR - rightMetaW, headerCy + textBaseOffset, tp)
        }

        // Заголовок статусу
        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (compactH || w < 195f * s) 13.5f else 16.5f) * s
        tp.color = Color.parseColor("#F9FAFB")
        val statusStartX = padL + glowR * 2f + 5f * s
        val maxTitleW = max(32f, (w - padR - rightMetaW - 6f * s) - statusStartX)
        val rawTitle = if (isRefreshing) "Оновлення..." else data.label
        val titleFit = TextUtils.ellipsize(rawTitle, tp, maxTitleW, TextUtils.TruncateAt.END).toString()
        val titleOffset = -(tp.ascent() + tp.descent()) / 2f
        canvas.drawText(titleFit, statusStartX, headerCy + titleOffset, tp)

        // 2. Сітка 2x2 із 4 плиток
        val gridTop = padT + (if (compactH) 21f else 31f) * s
        val gap = (if (compactH) 5.5f else 8f) * s
        val tileW = max(40f, (w - padL - padR - gap) / 2f)
        val tileH = max(22f * s, (h - gridTop - padB - gap) / 2f)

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
        val compactTile = h < 42f * s || w < 95f * s
        val cornerR = (if (compactTile) 9.5f else 13f) * s
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#1F2937")
        canvas.drawRoundRect(RectF(x, y, x + w, y + h), cornerR, cornerR, paint)

        val innerPadX = (if (compactTile) 7.5f else 10f) * s
        val maxTextW = max(18f, w - innerPadX * 1.7f)

        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (compactTile) 9.0f else 10.8f) * s
        tp.color = Color.parseColor("#9CA3AF")
        val lblFit = TextUtils.ellipsize(label, tp, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(lblFit, x + innerPadX, y + h * 0.40f, tp)

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val valSize = when {
            compactTile -> 10.8f * s
            w < 115f * s -> 12.8f * s
            else -> 14.2f * s
        }
        tp.textSize = valSize
        tp.color = Color.parseColor("#F9FAFB")
        val valFit = TextUtils.ellipsize(value, tp, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(valFit, x + innerPadX, y + h * 0.78f, tp)
    }

    private fun drawOutagePage(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: Float,
        schedule: OutageSchedule?,
        fallbackGroup: String,
        fallbackSyncTime: String,
        showDots: Boolean = true,
        reserveDotsSpace: Boolean = showDots,
        showGear: Boolean = true,
        isRefreshing: Boolean = false
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val tp = createCrispTextPaint()

        val slots = schedule?.intervals ?: emptyList()
        val compactH = h < 140f * s
        val dense = slots.size > 2 || compactH

        val narrowPane = w < 185f * s
        val padL = (if (narrowPane) 9.5f else if (w < 195f * s) 11f else 16f) * s
        val padR = (if (showDots || reserveDotsSpace) 23f else if (narrowPane) 9.5f else if (w < 195f * s) 11f else 16f) * s
        val padT = (if (compactH) 8f else if (dense) 12f else 15f) * s
        val padB = (if (compactH) 9f else if (dense) 13f else 19f) * s
        val contentW = max(60f, w - padL - padR)

        // 1. БЛОК ЗАГОЛОВКА: Бейдж Групи + Львівобленерго + час перевірки/оновлення
        val hdrH = (if (compactH) 18f else 21f) * s
        val hdrCy = padT + hdrH / 2f
        val groupName = "Група ${(schedule?.group?.takeIf { it.isNotEmpty() }) ?: fallbackGroup}"

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (compactH || w < 195f * s) 9.8f else 11f) * s
        val badgeTextW = tp.measureText(groupName)
        val badgeW = badgeTextW + (if (compactH) 12f else 15f) * s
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
            padL + (badgeW - badgeTextW) / 2f,
            hdrCy - (tp.ascent() + tp.descent()) / 2f,
            tp
        )

        // Час останнього оновлення віджета справа (+ іконка налаштувань, якщо у цьому куті hotspot)
        val rawTime = schedule?.updatedTime?.takeIf { it.isNotEmpty() }
            ?: fallbackSyncTime.takeIf { it.isNotEmpty() && it != "--:--" }
            ?: ""
        val updStr = when {
            rawTime.isNotEmpty() && showGear -> "$rawTime  ⚙"
            rawTime.isNotEmpty() -> rawTime
            showGear -> "⚙"
            else -> ""
        }
        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (compactH || w < 195f * s) 9.6f else 10.8f) * s
        tp.color = Color.parseColor("#6B7280")
        val updW = if (updStr.isNotEmpty()) tp.measureText(updStr) else 0f
        if (updStr.isNotEmpty()) {
            canvas.drawText(updStr, w - padR - updW, hdrCy - (tp.ascent() + tp.descent()) / 2f, tp)
        }

        // Назва "Львівобленерго" (або "Оновлення..." під час ручного тапу на 2-й сторінці)
        val brandX = padL + badgeW + 6f * s
        val maxBrandW = (w - padR - updW - 5f * s) - brandX
        if (maxBrandW > 24f * s) {
            tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            tp.textSize = (if (compactH || w < 195f * s) 10.5f else 12f) * s
            tp.color = if (isRefreshing) Color.parseColor("#93C5FD") else Color.parseColor("#D1D5DB")
            val brandLabel = if (isRefreshing) "Оновлення..." else "Львівобленерго"
            val brandFit = TextUtils.ellipsize(brandLabel, tp, maxBrandW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(brandFit, brandX, hdrCy - (tp.ascent() + tp.descent()) / 2f, tp)
        }

        // Якщо відключень немає (або дані ще завантажуються)
        if (schedule == null || !schedule.hasOutages || slots.isEmpty()) {
            val boxTop = padT + hdrH + (if (compactH) 6f else 11f) * s
            val boxRect = RectF(padL, boxTop, w - padR, max(boxTop + 32f * s, h - padT))
            val boxR = (if (compactH) 11f else 15f) * s
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(20, 16, 185, 129)
            canvas.drawRoundRect(boxRect, boxR, boxR, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * s
            paint.color = Color.argb(56, 16, 185, 129)
            canvas.drawRoundRect(boxRect, boxR, boxR, paint)

            val cx = boxRect.centerX()
            val cy = boxRect.centerY()

            if (boxRect.height() >= 68f * s) {
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(45, 16, 185, 129)
                canvas.drawCircle(cx, cy - 15f * s, 13f * s, paint)

                tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                tp.textSize = 13.5f * s
                tp.color = Color.parseColor("#34D399")
                val checkW = tp.measureText("✓")
                canvas.drawText("✓", cx - checkW / 2f, cy - 15f * s - (tp.ascent() + tp.descent()) / 2f, tp)

                val msg = when {
                    isRefreshing || schedule == null -> "Оновлення графіка..."
                    else -> "Сьогодні відключень немає"
                }
                tp.textSize = (if (narrowPane) 10.2f else if (w < 195f * s) 11.5f else 13.5f) * s
                tp.color = Color.parseColor("#ECFDF5")
                val msgFit = TextUtils.ellipsize(msg, tp, contentW - 10f * s, TextUtils.TruncateAt.END).toString()
                val msgW = tp.measureText(msgFit)
                canvas.drawText(msgFit, cx - msgW / 2f, cy + 9f * s, tp)

                tp.typeface = Typeface.DEFAULT
                tp.textSize = (if (narrowPane) 9.0f else if (w < 195f * s) 9.8f else 10.8f) * s
                tp.color = Color.parseColor("#9CA3AF")
                val sub = "Електроенергія є весь день"
                val subFit = TextUtils.ellipsize(sub, tp, contentW - 10f * s, TextUtils.TruncateAt.END).toString()
                val subW = tp.measureText(subFit)
                canvas.drawText(subFit, cx - subW / 2f, cy + 25f * s, tp)
            } else {
                // Компактна 1-рядкова висота (напр. 4x1)
                tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                tp.textSize = 11.2f * s
                tp.color = Color.parseColor("#6EE7B7")
                val msg = if (isRefreshing || schedule == null) "✓ Оновлення графіка..." else "✓ Сьогодні відключень немає"
                val msgFit = TextUtils.ellipsize(msg, tp, contentW - 12f * s, TextUtils.TruncateAt.END).toString()
                val msgW = tp.measureText(msgFit)
                canvas.drawText(msgFit, cx - msgW / 2f, cy - (tp.ascent() + tp.descent()) / 2f, tp)
            }

            if (showDots) drawPageDots(canvas, w, h, s, activeIndex = 1)
            return
        }

        // Розрахунок висот 4 блоків для рівномірної відстані між ними
        val cols = if (contentW < 150f * s) 1 else 2
        val numChipRows = ceil(slots.size / cols.toDouble()).toInt().coerceAtLeast(1)
        val chipH = (if (compactH) 15.5f else if (dense) 18.5f else 22.5f) * s
        val chipGapY = (if (compactH) 2.5f else if (dense) 3.5f else 5f) * s
        val block4H = numChipRows * chipH + (numChipRows - 1) * chipGapY

        val block2H = (if (compactH) 13.5f else if (dense) 16f else 18f) * s
        val barH = (if (compactH) 7.5f else if (dense) 9.5f else 11.5f) * s
        val labelsGap = (if (compactH) 2.5f else if (dense) 4f else 5.5f) * s
        val labelsH = (if (compactH) 9f else 11f) * s
        val block3H = barH + labelsGap + labelsH

        val availInnerH = h - padT - padB
        val totalBlocksH = hdrH + block2H + block3H + block4H
        val evenGap = max(2f * s, (availInnerH - totalBlocksH) / 3f)

        val y2 = padT + hdrH + evenGap
        val y3 = y2 + block2H + evenGap
        val y4 = y3 + block3H + evenGap

        // 2. БЛОК: Без світла: X год
        val b2Cy = y2 + block2H / 2f
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(75, 239, 68, 68)
        canvas.drawCircle(padL + 4.5f * s, b2Cy, 6f * s, paint)
        paint.color = Color.parseColor("#EF4444")
        canvas.drawCircle(padL + 4.5f * s, b2Cy, 3.8f * s, paint)

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (compactH) 11.2f else if (dense) 13f else 14.5f) * s
        tp.color = Color.parseColor("#FCA5A5")
        val hoursTitle = "Без світла: ${schedule.totalHoursText}"
        val hoursFit = TextUtils.ellipsize(hoursTitle, tp, contentW - 14f * s, TextUtils.TruncateAt.END).toString()
        canvas.drawText(hoursFit, padL + 14f * s, b2Cy - (tp.ascent() + tp.descent()) / 2f, tp)

        // 3. БЛОК: Шкала доби 00 .. 06 .. 12 .. 18 .. 00
        val trackRect = RectF(padL, y3, padL + contentW, y3 + barH)
        paint.style = Paint.Style.FILL
        paint.color = Color.argb(42, 16, 185, 129)
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f * s
        paint.color = Color.argb(72, 16, 185, 129)
        canvas.drawRoundRect(trackRect, barH / 2f, barH / 2f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.argb(34, 255, 255, 255)
        for (frac in floatArrayOf(0.25f, 0.5f, 0.75f)) {
            val tx = padL + contentW * frac
            canvas.drawRect(tx, y3 + 1.5f * s, tx + 1f * s, y3 + barH - 1.5f * s, paint)
        }

        for (slot in slots) {
            val sh = slot.startH.coerceIn(0f, 24f)
            val eh = slot.todayEndH.coerceIn(sh, 24f)
            val segLeft = padL + (sh / 24f) * contentW

            if (slot.continuesTomorrow) {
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

        val cal = Calendar.getInstance()
        val nowFrac = ((cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60f) / 24f).coerceIn(0f, 1f)
        val nowX = padL + nowFrac * contentW
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#F9FAFB")
        canvas.drawRoundRect(
            RectF(nowX - 1f * s, y3 - 3f * s, nowX + 1f * s, y3 + barH + 3f * s),
            1.5f * s,
            1.5f * s,
            paint
        )

        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (compactH) 8.6f else if (dense) 9.8f else 10.5f) * s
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

        // 4. БЛОК: "Час:" + сітка слотів
        tp.typeface = Typeface.DEFAULT
        tp.textSize = (if (compactH) 9.4f else if (dense) 10.5f else 11.2f) * s
        tp.color = Color.parseColor("#9CA3AF")
        val capStr = "Час:"
        val capW = tp.measureText(capStr)
        val firstRowCy = y4 + chipH / 2f
        canvas.drawText(capStr, padL, firstRowCy - (tp.ascent() + tp.descent()) / 2f, tp)

        val chipsStartX = padL + capW + 5.5f * s
        val chipsAvailW = max(50f * s, (padL + contentW) - chipsStartX)
        val chipGapX = 4.5f * s
        val singleChipMode = slots.size == 1 && cols == 2
        val chipColW = if (cols == 2) (chipsAvailW - chipGapX) / 2f else chipsAvailW

        tp.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        tp.textSize = (if (compactH) 9.2f else if (dense) 10.3f else 11.2f) * s

        for (idx in slots.indices) {
            val rIdx = idx / cols
            val cIdx = idx % cols
            val cxLeft = chipsStartX + cIdx * (chipColW + chipGapX)
            val cyTop = y4 + rIdx * (chipH + chipGapY)

            val txt = slots[idx].label
            val measuredTxt = tp.measureText(txt)
            val actualChipW = if (singleChipMode) min(chipsAvailW, measuredTxt + 14f * s) else chipColW
            val chipRect = RectF(cxLeft, cyTop, cxLeft + actualChipW, cyTop + chipH)

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(36, 239, 68, 68)
            val cr = (if (compactH || dense) 5.5f else 7.5f) * s
            canvas.drawRoundRect(chipRect, cr, cr, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * s
            paint.color = Color.argb(82, 239, 68, 68)
            canvas.drawRoundRect(chipRect, cr, cr, paint)

            tp.color = Color.parseColor("#FECACA")
            val fitTxt = TextUtils.ellipsize(txt, tp, max(16f, actualChipW - 6f * s), TextUtils.TruncateAt.END).toString()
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
