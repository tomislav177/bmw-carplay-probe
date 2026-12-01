package io.bimmergestalt.bmwcarplay.mirror

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.BatteryManager
import io.bimmergestalt.bmwcarplay.mirror.CarPlayDockLayout.DockAction
import io.bimmergestalt.bmwcarplay.mirror.CarPlayDockLayout.DockGeometry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Renders the sleek dark OEM BMW / Apple CarPlay vertical dock onto an offscreen [Bitmap]
 * for upload into [MirrorDockGlRenderer]'s `GL_TEXTURE_2D`.
 *
 * v1.0.0 OEM Production Design (preserves exact `122×480` Thin and `240×480` Wide proportions):
 * - Carbon-obsidian vertical gradient with `1 px` map-facing glass hairline.
 * - Clean tabular clock + crisp vector battery pill (live charging bolt + low-battery alert),
 *   showing zero diagnostic text during normal operation (error pill ONLY if Accessibility is off).
 * - Full-bleed Apple CarPlay squircle app icons (no double-frame padding), sleek BMW-blue active
 *   edge pill + subtle glass rim.
 * - Custom anti-aliased vector Back chevron and CarPlay rounded Home glyphs on glass buttons.
 */
class CarPlayDockRenderer(
    private val context: Context,
) {
    private data class BatterySnapshot(
        val percent: Int,
        val isCharging: Boolean,
    )

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cachedBgHeight = -1

    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(41, 255, 255, 255)
    }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(248, 250, 252)
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.02f
    }
    private val batteryPctPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        isFakeBoldText = true
    }
    private val batteryOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        color = Color.rgb(148, 163, 184)
    }
    private val batteryFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val batteryBoltPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(253, 224, 71)
    }
    private val warnPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 245, 158, 11)
    }
    private val warnPillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = Color.rgb(245, 158, 11)
    }
    private val warnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(251, 191, 36)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val tileBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(22, 29, 43)
    }
    private val tilePressedOverlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(56, 255, 255, 255)
    }
    private val tilePressedBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(46, 68, 102)
    }
    private val glassRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        color = Color.argb(38, 255, 255, 255)
    }
    private val navRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = Color.argb(31, 255, 255, 255)
    }
    private val activeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = Color.rgb(56, 189, 248)
    }
    private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = Color.rgb(96, 165, 250)
    }
    private val activePillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(56, 189, 248)
    }
    private val appLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(226, 232, 240)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val mediaCardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(19, 25, 38)
    }
    private val mediaTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(148, 163, 184)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(241, 245, 249)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val vectorIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(241, 245, 249)
    }
    private val navButtonBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var cachedBitmap: Bitmap? = null

    fun render(
        geometry: DockGeometry,
        dockSide: DockSide,
        slots: List<DockAppCatalog.DockSlotVisual>,
        activeForegroundPackage: String?,
        pressedAction: DockAction?,
        focusedSlotIndex: Int?,
        accessibilityActive: Boolean,
    ): Bitmap {
        val w = geometry.dockRect.width.coerceAtLeast(64)
        val h = geometry.dockRect.height.coerceAtLeast(240)
        val bmp = cachedBitmap?.takeIf { !it.isRecycled && it.width == w && it.height == h }
            ?: run {
                cachedBitmap?.recycle()
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { cachedBitmap = it }
            }

        val canvas = Canvas(bmp)
        val ox = geometry.dockRect.left
        val oy = geometry.dockRect.top
        val scaleY = h / 480f

        // Carbon-obsidian vertical gradient + 1px map-facing glass hairline
        if (cachedBgHeight != h) {
            cachedBgHeight = h
            bgPaint.shader = LinearGradient(
                0f,
                0f,
                0f,
                h.toFloat(),
                Color.rgb(14, 19, 29),
                Color.rgb(7, 10, 16),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)
        if (dockSide == DockSide.LEFT) {
            canvas.drawRect(w - 1f, 0f, w.toFloat(), h.toFloat(), dividerPaint)
        } else {
            canvas.drawRect(0f, 0f, 1f, h.toFloat(), dividerPaint)
        }

        // Top Clock + Clean OEM Battery Indicator (or error-only Accessibility warning)
        val clockCenterX = w / 2f
        val timeText = timeFormat.format(Date())
        clockPaint.textSize = (if (geometry.isWide) 31f else 29f) * scaleY
        canvas.drawText(timeText, clockCenterX, 35f * scaleY, clockPaint)

        if (accessibilityActive) {
            drawBatteryRow(
                canvas = canvas,
                centerX = clockCenterX,
                centerY = 53.5f * scaleY,
                battery = readBatterySnapshot(),
                isWide = geometry.isWide,
                scaleY = scaleY,
            )
        } else {
            drawTouchDisabledPill(
                canvas = canvas,
                centerX = clockCenterX,
                topY = 44f * scaleY,
                dockWidth = w,
                scaleY = scaleY,
            )
        }

        // Wide Dock Media Card Background
        geometry.mediaCardRect?.let { mr ->
            val local = toLocalRectF(mr, ox, oy)
            canvas.drawRoundRect(local, 16f * scaleY, 16f * scaleY, mediaCardPaint)
            canvas.drawRoundRect(local, 16f * scaleY, 16f * scaleY, navRimPaint)
            mediaTitlePaint.textSize = 14f * scaleY
            canvas.drawText("GLAZBA / MEDIJI", local.centerX(), local.top + 24f * scaleY, mediaTitlePaint)
        }

        // Buttons (4 App Slots, Media Buttons, Back/Home)
        for (btn in geometry.buttons) {
            val local = toLocalRectF(btn.visualRect, ox, oy)
            val isPressed = btn.action == pressedAction

            when (val act = btn.action) {
                is DockAction.LaunchApp -> {
                    val slot = slots.getOrNull(act.slotIndex)
                    val pkg = slot?.packageName
                    val isActive = !pkg.isNullOrBlank() && (
                        pkg == activeForegroundPackage ||
                            (pkg == DockAppCatalog.PACKAGE_SPOTIFY_WEB &&
                                io.bimmergestalt.bmwcarplay.spotifyweb.SpotifyWebPlayerActivity.isForeground.get())
                        )
                    val isFocused = focusedSlotIndex == act.slotIndex
                    drawAppTile(
                        canvas = canvas,
                        rect = local,
                        dockWidth = w,
                        dockSide = dockSide,
                        isWide = geometry.isWide,
                        slot = slot,
                        isActive = isActive,
                        isPressed = isPressed,
                        isFocused = isFocused,
                        scaleY = scaleY,
                    )
                }

                DockAction.NavBack -> {
                    drawNavButton(
                        canvas = canvas,
                        rect = local,
                        isWide = geometry.isWide,
                        isHome = false,
                        isPressed = isPressed,
                        scaleY = scaleY,
                    )
                }

                DockAction.NavHome -> {
                    drawNavButton(
                        canvas = canvas,
                        rect = local,
                        isWide = geometry.isWide,
                        isHome = true,
                        isPressed = isPressed,
                        scaleY = scaleY,
                    )
                }

                DockAction.MediaPrev -> {
                    drawMediaButton(canvas, local, "⏮", 22f * scaleY, isPressed)
                }

                DockAction.MediaPlayPause -> {
                    drawMediaButton(canvas, local, "⏯", 24f * scaleY, isPressed)
                }

                DockAction.MediaNext -> {
                    drawMediaButton(canvas, local, "⏭", 22f * scaleY, isPressed)
                }
            }
        }

        return bmp
    }

    fun release() {
        cachedBitmap?.recycle()
        cachedBitmap = null
        cachedBgHeight = -1
    }

    private fun drawBatteryRow(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        battery: BatterySnapshot,
        isWide: Boolean,
        scaleY: Float,
    ) {
        val pct = battery.percent
        if (pct !in 0..100) return

        val accentColor = when {
            battery.isCharging -> Color.rgb(74, 222, 128) // #4ADE80 green when charging
            pct <= 20 -> Color.rgb(248, 113, 113) // #F87171 low battery red
            else -> Color.rgb(203, 213, 225) // #CBD5E1 calm OEM silver-white
        }
        val outlineColor = when {
            battery.isCharging -> Color.rgb(74, 222, 128)
            pct <= 20 -> Color.rgb(248, 113, 113)
            else -> Color.rgb(148, 163, 184)
        }

        val text = "$pct%"
        batteryPctPaint.textSize = (if (isWide) 15.5f else 14f) * scaleY
        batteryPctPaint.color = accentColor

        val bodyW = 24f * scaleY
        val bodyH = 13f * scaleY
        val nubW = 2.5f * scaleY
        val nubH = 6f * scaleY
        val gap = 7f * scaleY
        val textW = batteryPctPaint.measureText(text)
        val totalW = bodyW + nubW + 1f * scaleY + gap + textW
        val startX = centerX - totalW / 2f

        val bodyTop = centerY - bodyH / 2f
        val bodyRect = RectF(startX, bodyTop, startX + bodyW, bodyTop + bodyH)
        batteryOutlinePaint.strokeWidth = 1.7f * scaleY
        batteryOutlinePaint.color = outlineColor
        canvas.drawRoundRect(bodyRect, 3.5f * scaleY, 3.5f * scaleY, batteryOutlinePaint)

        // Positive battery terminal nub
        val nubLeft = bodyRect.right + 1.2f * scaleY
        val nubTop = centerY - nubH / 2f
        batteryFillPaint.color = outlineColor
        canvas.drawRoundRect(
            RectF(nubLeft, nubTop, nubLeft + nubW, nubTop + nubH),
            1f * scaleY,
            1f * scaleY,
            batteryFillPaint,
        )

        // Proportional battery charge fill
        val inset = 2.5f * scaleY
        val maxFillW = (bodyW - inset * 2f).coerceAtLeast(2f)
        val fillW = (maxFillW * (pct / 100f)).coerceAtLeast(if (pct > 0) 2.5f * scaleY else 0f)
        if (fillW > 0f) {
            batteryFillPaint.color = accentColor
            canvas.drawRoundRect(
                RectF(bodyRect.left + inset, bodyRect.top + inset, bodyRect.left + inset + fillW, bodyRect.bottom - inset),
                1.6f * scaleY,
                1.6f * scaleY,
                batteryFillPaint,
            )
        }

        // Crisp charging bolt when plugged into the car charger
        if (battery.isCharging) {
            val bx = bodyRect.centerX()
            val by = bodyRect.centerY()
            val boltPath = Path().apply {
                moveTo(bx + 1.4f * scaleY, by - 7.5f * scaleY)
                lineTo(bx - 3.6f * scaleY, by + 0.5f * scaleY)
                lineTo(bx + 0.2f * scaleY, by + 0.5f * scaleY)
                lineTo(bx - 1.4f * scaleY, by + 7.5f * scaleY)
                lineTo(bx + 3.6f * scaleY, by - 0.5f * scaleY)
                lineTo(bx - 0.2f * scaleY, by - 0.5f * scaleY)
                close()
            }
            canvas.drawPath(boltPath, batteryBoltPaint)
        }

        val textX = nubLeft + nubW + gap
        val textBaseline = centerY - (batteryPctPaint.descent() + batteryPctPaint.ascent()) / 2f
        canvas.drawText(text, textX, textBaseline, batteryPctPaint)
    }

    private fun drawTouchDisabledPill(
        canvas: Canvas,
        centerX: Float,
        topY: Float,
        dockWidth: Int,
        scaleY: Float,
    ) {
        val pillW = (dockWidth - 24f * scaleY).coerceAtLeast(78f * scaleY)
        val pillH = 20f * scaleY
        val pillRect = RectF(centerX - pillW / 2f, topY, centerX + pillW / 2f, topY + pillH)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, warnPillBgPaint)
        canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, warnPillStrokePaint)
        warnTextPaint.textSize = 12f * scaleY
        val baseline = pillRect.centerY() - (warnTextPaint.descent() + warnTextPaint.ascent()) / 2f
        canvas.drawText("⚠ Dodir OFF", centerX, baseline, warnTextPaint)
    }

    private fun drawAppTile(
        canvas: Canvas,
        rect: RectF,
        dockWidth: Int,
        dockSide: DockSide,
        isWide: Boolean,
        slot: DockAppCatalog.DockSlotVisual?,
        isActive: Boolean,
        isPressed: Boolean,
        isFocused: Boolean,
        scaleY: Float,
    ) {
        val radius = (if (isWide) 16f else 15f) * scaleY

        // Active foreground app edge pill (classic BMW / CarPlay indicator on the driver-facing edge)
        if (isActive) {
            val pillW = 4f * scaleY
            val pillH = rect.height() * 0.50f
            val pillTop = rect.centerY() - pillH / 2f
            val pillLeft = if (dockSide == DockSide.LEFT) 5f * scaleY else dockWidth - 5f * scaleY - pillW
            canvas.drawRoundRect(
                RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH),
                pillW / 2f,
                pillW / 2f,
                activePillPaint,
            )
        }

        val icon = slot?.iconBitmap?.takeIf { !it.isRecycled }
        if (!isWide) {
            // Thin OEM Dock: full-bleed Apple CarPlay squircle (zero dark double-frame padding!)
            val clipPath = Path().apply {
                addRoundRect(rect, radius, radius, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)
            canvas.drawRect(rect, tileBgPaint)
            if (icon != null) {
                canvas.drawBitmap(icon, Rect(0, 0, icon.width, icon.height), rect, bitmapPaint)
            } else {
                val initial = slot?.label?.firstOrNull()?.uppercase() ?: "+"
                glyphPaint.textSize = 26f * scaleY
                val baseline = rect.centerY() - (glyphPaint.descent() + glyphPaint.ascent()) / 2f
                canvas.drawText(initial, rect.centerX(), baseline, glyphPaint)
            }
            if (isPressed) {
                canvas.drawRect(rect, tilePressedOverlayPaint)
            }
            canvas.restore()

            val stroke = when {
                isFocused -> focusRingPaint
                isActive -> activeStrokePaint
                else -> glassRimPaint
            }
            val inset = if (isFocused || isActive) 0f else 0.75f
            val strokeRect = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            canvas.drawRoundRect(strokeRect, radius, radius, stroke)
        } else {
            // Wide OEM Dock: sleek glass tile with squircle icon + label
            canvas.drawRoundRect(rect, radius, radius, if (isPressed) tilePressedBgPaint else tileBgPaint)
            if (icon != null) {
                val iconSz = (minOf(rect.width(), rect.height()) * 0.58f).coerceAtLeast(34f)
                val ix = rect.centerX() - iconSz / 2f
                val iy = rect.top + 8f * scaleY
                val dstRect = RectF(ix, iy, ix + iconSz, iy + iconSz)
                val clipPath = Path().apply {
                    addRoundRect(dstRect, 13f * scaleY, 13f * scaleY, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(clipPath)
                canvas.drawBitmap(icon, Rect(0, 0, icon.width, icon.height), dstRect, bitmapPaint)
                canvas.restore()
            } else {
                val initial = slot?.label?.firstOrNull()?.uppercase() ?: "+"
                glyphPaint.textSize = 28f * scaleY
                canvas.drawText(initial, rect.centerX(), rect.top + rect.height() * 0.48f, glyphPaint)
            }

            val label = ellipsize(slot?.label ?: "Dodaj", 10)
            appLabelPaint.textSize = 14f * scaleY
            canvas.drawText(label, rect.centerX(), rect.bottom - 10f * scaleY, appLabelPaint)

            val stroke = when {
                isFocused -> focusRingPaint
                isActive -> activeStrokePaint
                else -> glassRimPaint
            }
            canvas.drawRoundRect(rect, radius, radius, stroke)
        }
    }

    private fun drawNavButton(
        canvas: Canvas,
        rect: RectF,
        isWide: Boolean,
        isHome: Boolean,
        isPressed: Boolean,
        scaleY: Float,
    ) {
        val radius = 13f * scaleY
        navButtonBgPaint.shader = LinearGradient(
            rect.left,
            rect.top,
            rect.left,
            rect.bottom,
            if (isPressed) Color.rgb(46, 68, 102) else Color.rgb(29, 38, 56),
            if (isPressed) Color.rgb(33, 51, 79) else Color.rgb(19, 25, 38),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(rect, radius, radius, navButtonBgPaint)
        canvas.drawRoundRect(rect, radius, radius, navRimPaint)

        if (!isWide) {
            if (!isHome) {
                drawBackChevronVector(canvas, rect.centerX(), rect.centerY(), scaleY)
            } else {
                drawHomeHouseVector(canvas, rect.centerX(), rect.centerY(), scaleY)
            }
        } else {
            val label = if (!isHome) "Natrag" else "Početna"
            glyphPaint.textSize = 16f * scaleY
            val textW = glyphPaint.measureText(label)
            val iconW = 16f * scaleY
            val gap = 7f * scaleY
            val startX = rect.centerX() - (iconW + gap + textW) / 2f
            val iconCx = startX + iconW / 2f
            if (!isHome) {
                drawBackChevronVector(canvas, iconCx, rect.centerY(), scaleY * 0.78f)
            } else {
                drawHomeHouseVector(canvas, iconCx, rect.centerY(), scaleY * 0.78f)
            }
            val prevAlign = glyphPaint.textAlign
            glyphPaint.textAlign = Paint.Align.LEFT
            val baseline = rect.centerY() - (glyphPaint.descent() + glyphPaint.ascent()) / 2f
            canvas.drawText(label, startX + iconW + gap, baseline, glyphPaint)
            glyphPaint.textAlign = prevAlign
        }
    }

    private fun drawBackChevronVector(canvas: Canvas, cx: Float, cy: Float, scale: Float) {
        vectorIconPaint.strokeWidth = 3.0f * scale
        val path = Path().apply {
            moveTo(cx + 4.5f * scale, cy - 9.5f * scale)
            lineTo(cx - 5.5f * scale, cy)
            lineTo(cx + 4.5f * scale, cy + 9.5f * scale)
        }
        canvas.drawPath(path, vectorIconPaint)
    }

    private fun drawHomeHouseVector(canvas: Canvas, cx: Float, cy: Float, scale: Float) {
        vectorIconPaint.strokeWidth = 2.6f * scale
        val roof = Path().apply {
            moveTo(cx - 10.5f * scale, cy - 0.5f * scale)
            lineTo(cx, cy - 10.0f * scale)
            lineTo(cx + 10.5f * scale, cy - 0.5f * scale)
        }
        val body = Path().apply {
            moveTo(cx - 7.5f * scale, cy - 1.5f * scale)
            lineTo(cx - 7.5f * scale, cy + 8.0f * scale)
            quadTo(cx - 7.5f * scale, cy + 10.0f * scale, cx - 5.5f * scale, cy + 10.0f * scale)
            lineTo(cx + 5.5f * scale, cy + 10.0f * scale)
            quadTo(cx + 7.5f * scale, cy + 10.0f * scale, cx + 7.5f * scale, cy + 8.0f * scale)
            lineTo(cx + 7.5f * scale, cy - 1.5f * scale)
        }
        canvas.drawPath(roof, vectorIconPaint)
        canvas.drawPath(body, vectorIconPaint)
    }

    private fun drawMediaButton(
        canvas: Canvas,
        rect: RectF,
        glyph: String,
        textSize: Float,
        isPressed: Boolean,
    ) {
        if (isPressed) {
            val inset = RectF(rect.left + 4f, rect.top + 2f, rect.right - 4f, rect.bottom - 2f)
            canvas.drawRoundRect(inset, 10f, 10f, tilePressedBgPaint)
        }
        glyphPaint.textSize = textSize
        val baseline = rect.centerY() - (glyphPaint.descent() + glyphPaint.ascent()) / 2f
        canvas.drawText(glyph, rect.centerX(), baseline, glyphPaint)
    }

    private fun toLocalRectF(r: MirrorLayoutMath.RectInt, ox: Int, oy: Int): RectF =
        RectF(
            (r.left - ox).toFloat(),
            (r.top - oy).toFloat(),
            (r.right - ox).toFloat(),
            (r.bottom - oy).toFloat(),
        )

    private fun readBatterySnapshot(): BatterySnapshot = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        BatterySnapshot(percent = pct, isCharging = charging)
    }.getOrDefault(BatterySnapshot(percent = -1, isCharging = false))

    private fun ellipsize(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"
}
