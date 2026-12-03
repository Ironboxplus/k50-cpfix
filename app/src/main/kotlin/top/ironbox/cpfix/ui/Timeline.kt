package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Value ranges of the three charts; they always contain the recorded data, so nothing is clipped. */
data class Ranges(
    val cMin: Float = -1000f,
    val cMax: Float = 4000f,
    val vMin: Float = 4150f,
    val vMax: Float = 4460f,
    val tMin: Float = 300f,
    val tMax: Float = 460f,
) {
    companion object {
        fun of(s: PageState): Ranges {
            val vis = s.samples.subList(s.firstVisible, s.visibleEnd.coerceAtLeast(s.firstVisible + 1).coerceAtMost(s.samples.size))
            val i = vis.mapNotNull { it.ibatMa }
            val v = vis.mapNotNull { it.vbatMv }
            val t = vis.mapNotNull { it.tempDc }
            return Ranges(
                cMin = min(-500f, floor(((i.minOrNull() ?: 0) - 50) / 500f) * 500f),
                cMax = max(4000f, ceil(((i.maxOrNull() ?: 0) + 50) / 500f) * 500f),
                vMin = min(4150f, floor(((v.minOrNull() ?: 4150) - 10) / 10f) * 10f),
                vMax = max(4460f, ceil(((v.maxOrNull() ?: 4460) + 10) / 10f) * 10f),
                tMin = min(300f, floor(((t.minOrNull() ?: 300) - 5) / 50f) * 50f),
                tMax = max(460f, ceil(((t.maxOrNull() ?: 460) + 5) / 50f) * 50f),
            )
        }
    }
}

/** Geometry of the timeline canvas in px; shared with the screenshot tests that drag its handles. */
class TimelineGeom(
    val width: Float,
    d: Density,
    val range: Ranges = Ranges(),
    /** Time at the left and right edge of the axis (s). */
    val t0: Double = 0.0,
    val t1: Double = 300.0,
) {
    private val density = d.density
    fun dp(v: Number): Float = v.toFloat() * density

    val left = dp(34)
    val right = width - dp(22)
    val stripTop = 0f
    val stripBottom = dp(18)
    val barTop = stripBottom + dp(2)
    val barBottom = barTop + dp(4)

    // each chart: a title row (name and current value), then the plot
    val cTitle = dp(40)
    val cTop = cTitle + dp(20)
    val cBottom = cTop + dp(104)
    val vTitle = cBottom + dp(10)
    val vTop = vTitle + dp(20)
    val vBottom = vTop + dp(100)
    val tTitle = vBottom + dp(10)
    val tTop = tTitle + dp(20)
    val tBottom = tTop + dp(84)
    val height = tBottom + dp(22)

    /** Linear time axis over the window [t0, t1]. */
    fun x(time: Double): Float {
        val f = (time - t0) / (t1 - t0)
        return left + (right - left) * f.coerceIn(0.0, 1.0).toFloat()
    }

    fun timeAt(px: Float): Double {
        val f = ((px - left) / (right - left)).toDouble().coerceIn(0.0, 1.0)
        return t0 + f * (t1 - t0)
    }

    /** Grid lines: whole steps back from the right edge of the window, as seconds. */
    fun ticks(): List<Int> {
        val span = t1 - t0
        val step = TICK_STEPS.first { span / it <= 6.0 || it == TICK_STEPS.last() }
        return generateSequence(0) { it + step }.takeWhile { it <= span }.toList()
    }

    fun cy(ma: Float) = cTop + (range.cMax - ma.coerceIn(range.cMin, range.cMax)) / (range.cMax - range.cMin) * (cBottom - cTop)
    fun cVal(y: Float) = range.cMax - (y - cTop) / (cBottom - cTop) * (range.cMax - range.cMin)
    fun vy(mv: Float) = vTop + (range.vMax - mv.coerceIn(range.vMin, range.vMax)) / (range.vMax - range.vMin) * (vBottom - vTop)
    fun vVal(y: Float) = range.vMax - (y - vTop) / (vBottom - vTop) * (range.vMax - range.vMin)
    fun ty(dc: Float) = tTop + (range.tMax - dc.coerceIn(range.tMin, range.tMax)) / (range.tMax - range.tMin) * (tBottom - tTop)
    fun tVal(y: Float) = range.tMax - (y - tTop) / (tBottom - tTop) * (range.tMax - range.tMin)

    /** Unclamped mappings for data paths (clipped to the chart instead of flattened on its edge). */
    fun cyRaw(ma: Float) = cTop + (range.cMax - ma) / (range.cMax - range.cMin) * (cBottom - cTop)
    fun vyRaw(mv: Float) = vTop + (range.vMax - mv) / (range.vMax - range.vMin) * (vBottom - vTop)
    fun tyRaw(dc: Float) = tTop + (range.tMax - dc) / (range.tMax - range.tMin) * (tBottom - tTop)

    /**
     * A handle: a knob on its threshold line (grabbed by long press) and a label with name and value next to
     * it, above the line or below it.
     */
    class Knob(
        val name: String,
        val label: String,
        val value: String,
        /** Where the threshold line is drawn. */
        val y: Float,
        val center: Offset,
        val lineVisible: Boolean,
        val labelAbove: Boolean,
        val dashedLine: Boolean = false,
    )

    private val knobR = dp(8)

    private fun clampY(y: Float, top: Float, bottom: Float) = y.coerceIn(top + knobR, bottom - knobR)

    private fun amps(ma: Float): String = f1(ma / 1000f) + " A" + if (ma > range.cMax) "↑" else ""

    /** The handles on the charts: manual current limit (only when set), voltage ceiling, the two temperatures. */
    fun knobs(s: PageState, v: (String) -> Float = { s.effShown(it).toFloat() }): List<Knob> = buildList {
        val kx = right - dp(4)
        val cap = v("fcc_cap_ma")
        if (cap >= 1f) {
            val cyv = clampY(cy(cap), cTop, cBottom)
            add(Knob("fcc_cap_ma", "手动电流上限", amps(cap), cy(cap), Offset(kx, cyv), cap <= range.cMax, labelAbove = cyv - cTop > dp(34)))
        }
        val ceil = v("fv_ceiling_mv")
        add(Knob("fv_ceiling_mv", "电压上限", f2(ceil / 1000f) + " V", vy(ceil), Offset(kx, clampY(vy(ceil), vTop, vBottom)), true, labelAbove = false))
        val hi = v("batt_temp_hi")
        val lo = v("batt_temp_lo")
        add(Knob("batt_temp_hi", "温控恢复", f1(hi / 10f) + " °C", ty(hi), Offset(kx, clampY(ty(hi), tTop, tBottom)), true, labelAbove = true))
        add(
            Knob(
                "batt_temp_lo", "温控放宽", f1(lo / 10f) + " °C", ty(lo),
                Offset(kx - dp(40), clampY(ty(lo), tTop, tBottom)), true, labelAbove = false, dashedLine = true,
            ),
        )
    }

    /** The knob under a finger (touch radius about 24 dp), the nearest one when several are in reach. */
    fun hit(s: PageState, p: Offset): KnobHit? {
        if (!s.enabled) return null
        return knobs(s)
            .map { it to (it.center - p).getDistance() }
            .filter { it.second < dp(24) }
            .minByOrNull { it.second }
            ?.let { KnobHit(it.first.name, it.first.center, Offset(it.first.center.x, it.first.y)) }
    }

    fun valueFor(s: PageState, name: String, y: Float): Int = when (name) {
        "fcc_cap_ma" -> snapStep(cVal(y), 100).coerceAtLeast(500)
        "fv_ceiling_mv" -> snapStep(vVal(y), 10)
        "batt_temp_hi" -> snapStep(tVal(y), 10)
        "batt_temp_lo" -> min(snapStep(tVal(y), 10), s.eff("batt_temp_hi") - Vendor.BAND_MIN_GAP)
        else -> s.raw(name)
    }

    companion object {
        val TICK_STEPS = listOf(10, 20, 30, 60, 120, 300)
        /** Column width of the data traces: denser columns become a min/max band with a median line. */
        const val COLUMN_DP = 6f

        fun of(width: Float, d: Density, s: PageState) = TimelineGeom(width, d, Ranges.of(s), s.winStart, s.winEnd)
        val PARAMS = listOf("fcc_cap_ma", "fv_ceiling_mv", "fv_drop_max_mv", "entry_vbat_margin_mv", "batt_temp_hi", "batt_temp_lo")
    }
}

@Composable
fun Timeline(state: PageState, modifier: Modifier = Modifier) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val limitPainters = rememberLimitPainters()
    val thermo = rememberVectorPainter(Icons.Filled.Thermostat)
    val anim: Map<String, Float> = TimelineGeom.PARAMS.associateWith { state.animated(it) }

    val relax = state.relaxStates()
    val fv = state.fvTarget()
    val pred = state.predictedExit()
    val changed = state.exitChanged(pred)
    val spans = state.limitSpans(relax, fv, pred)
    val predX by animateFloatAsState(
        targetValue = (pred ?: state.winEnd).toFloat(),
        animationSpec = if (state.drag != null) snap<Float>() else spring<Float>(),
        label = "pred",
    )
    val enabled = state.enabled
    val events = remember(state.samples) { counterEvents(state.samples) }
    val ranges = Ranges.of(state)
    val winStart = state.winStart
    val winEnd = state.winEnd

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val g = remember(constraints.maxWidth, density, ranges, winStart, winEnd) {
            TimelineGeom(constraints.maxWidth.toFloat(), density, ranges, winStart, winEnd)
        }
        // the gesture detector lives on across data updates (a restart would drop a handle in the hand)
        val geom = rememberUpdatedState(g)
        val heightDp = with(density) { g.height.toDp() }
        Box(Modifier.fillMaxWidth().height(heightDp)) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .testTag("timeline")
                    .knobGestures(
                        key = Unit,
                        haptic = haptic,
                        hitTest = { p -> geom.value.hit(state, p) },
                        onLift = { state.lifted = it },
                        onDrag = { name, p -> state.preview(name, geom.value.valueFor(state, name, p.y)) },
                        onDragEnd = { state.endDrag() },
                        onTap = { p -> geom.value.hit(state, p)?.let { state.popover = Popover(it.name, "timeline", it.center) } },
                    ),
            ) {
                val hair = 1.dp.toPx()
                val grid = cs.outlineVariant.copy(alpha = 0.6f)
                val ink = cs.onSurface
                val ink2 = cs.onSurfaceVariant
                val small = TextStyle(fontSize = 10.sp, color = ink2)
                val n = state.visibleEnd
                val v0 = state.firstVisible
                val ts = state.t
                val pumps = state.pumpsOn
                val buckFill = cs.surfaceVariant
                val handleAlpha = if (enabled) 1f else 0.38f
                val knobs = g.knobs(state) { anim.getValue(it) }
                val rec = state.recordedExitT
                val predBuck = if (changed && rec != null && predX < rec) predX.toDouble() to rec else null
                val behind = state.tEnd - winEnd

                // ---- grids: time (shared), then each chart's value axis
                for (ago in g.ticks()) {
                    val x = g.x(g.t1 - ago)
                    for ((top, bottom) in listOf(g.cTop to g.cBottom, g.vTop to g.vBottom, g.tTop to g.tBottom)) {
                        drawLine(grid, Offset(x, top), Offset(x, bottom), hair / 2)
                    }
                    val nearCursor = state.cursor?.let { abs(g.x(it) - x) < 24.dp.toPx() } == true
                    if (!nearCursor) {
                        // the right end of a live window is "now"; a frozen window counts back from now, like the slider
                        val label = if (behind < 1.0) tickText(ago) else agoText(ago + behind)
                        textAt(tm, label, x, g.tBottom + 4.dp.toPx(), small, if (ago == 0) 1f else 0.5f, 0f)
                    }
                }
                var a = ceil(g.range.cMin / 1000f).toInt() * 1000
                while (a <= 3000) {
                    val y = g.cy(a.toFloat())
                    drawLine(grid, Offset(g.left, y), Offset(g.right, y), if (a == 0) hair else hair / 2)
                    textAt(tm, if (a == 3000) "3 A" else f1(a / 1000f).removeSuffix(".0"), g.left - 4.dp.toPx(), y, small, 1f, 0.5f)
                    a += 1000
                }
                var mv = ceil(g.range.vMin / 100f).toInt() * 100
                while (mv <= 4400) {
                    val y = g.vy(mv.toFloat())
                    drawLine(grid, Offset(g.left, y), Offset(g.right, y), hair / 2)
                    textAt(tm, if (mv == 4400) "4.4 V" else f1(mv / 1000f), g.left - 4.dp.toPx(), y, small, 1f, 0.5f)
                    mv += 100
                }
                for (dc in listOf(300, 350, 400, 450)) {
                    val y = g.ty(dc.toFloat())
                    drawLine(grid, Offset(g.left, y), Offset(g.right, y), hair / 2)
                    textAt(tm, if (dc == 450) "45 °C" else "${dc / 10}", g.left - 4.dp.toPx(), y, small, 1f, 0.5f)
                }

                // ---- title rows: what each chart shows and its value at the viewed moment
                val si = state.shownIndex
                val ibat = state.recent(si) { it.ibatMa }
                val vbat = state.recent(si) { it.vbatMv }
                val temp = state.recent(si) { it.tempDc }
                val relaxedNow = relax.getOrElse(si) { false }
                titleRow(tm, g.cTitle, "电池电流", ibat?.let { currentText(it) } ?: "—", null, ink, ink2)
                titleRow(tm, g.vTitle, "电池电压", vbat?.let { f2(it / 1000f) + " V" } ?: "—", null, ink, ink2)
                titleRow(
                    tm, g.tTitle, "电池温度", temp?.let { f1(it / 10f) + " °C" } ?: "—",
                    if (state.eff("thermal_override") != 0 && relaxedNow) "温控已放宽" else "系统温控", ink, ink2,
                )

                // ---- state strip: which path carried the charge; hatched = where it would switch earlier
                val strip = Rect(g.left, g.stripTop, g.right, g.stripBottom)
                val stripText = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium)
                clipPath(Path().apply { addRoundRect(RoundRect(strip, CornerRadius(4.dp.toPx()))) }) {
                    var i0 = v0
                    while (i0 < n) {
                        var i1 = i0
                        while (i1 + 1 < n && pumps[i1 + 1] == pumps[i0]) i1++
                        val x0 = g.x(ts[i0])
                        val x1 = if (i1 + 1 < n) g.x(ts[i1 + 1]) else g.right
                        drawRect(if (pumps[i0]) id.pump else buckFill, Offset(x0, strip.top), Size(x1 - x0, strip.height))
                        i0 = i1 + 1
                    }
                    if (predBuck != null) {
                        val r = Rect(g.x(predBuck.first), strip.top, g.x(predBuck.second), strip.bottom)
                        drawRect(buckFill, r.topLeft, r.size)
                        hatch(r, id.pump.copy(alpha = 0.55f), 5.dp.toPx(), hair * 1.2f)
                    }
                    var j0 = v0
                    while (j0 < n) {
                        var j1 = j0
                        while (j1 + 1 < n && pumps[j1 + 1] == pumps[j0]) j1++
                        val x0 = g.x(ts[j0])
                        val x1 = if (j1 + 1 < n) g.x(ts[j1 + 1]) else g.right
                        val cx = (x0 + x1) / 2
                        val onPump = pumps[j0] && (predBuck == null || cx < g.x(predBuck.first))
                        val label = if (pumps[j0]) "双泵" else "5 V 直充"
                        val l = tm.measure(label, stripText.copy(color = if (onPump) Color.White else ink))
                        if (x1 - x0 > l.size.width + 8.dp.toPx()) {
                            drawText(l, topLeft = Offset(cx - l.size.width / 2, strip.center.y - l.size.height / 2))
                        }
                        j0 = j1 + 1
                    }
                }
                var lastIcon = -1e9f
                for (span in spans) {
                    if (span.from >= n) continue
                    val x0 = g.x(ts[span.from])
                    val x1 = if (span.to + 1 < n) g.x(ts[span.to + 1]) else g.right
                    val c = if (span.limit.critical) id.critical else id.warn
                    drawRect(c, Offset(x0, g.barTop), Size(x1 - x0, g.barBottom - g.barTop))
                    val r = 8.dp.toPx()
                    val cx = (x0 + r).coerceAtMost(x1)
                    if (cx - lastIcon > 2 * r + 4.dp.toPx()) {
                        drawCircle(cs.surfaceContainerLow, r + hair * 1.5f, Offset(cx, g.barTop + 5.dp.toPx()))
                        drawCircle(c, r, Offset(cx, g.barTop + 5.dp.toPx()))
                        iconAt(limitPainters.getValue(span.limit), cx, g.barTop + 5.dp.toPx(), 11.dp.toPx(), if (span.limit.critical) id.onCritical else id.onWarn)
                        lastIcon = cx
                    }
                }

                // ---- events from the cumulative counters: one mark per event, below the limit bar
                val markY = g.barBottom + 6.dp.toPx()
                for (ev in events) {
                    if (ev.index < v0 || ev.index >= n) continue
                    val x = g.x(ts[ev.index])
                    val r = 3.dp.toPx()
                    val c = Offset(x, markY)
                    when (ev.kind) {
                        EventKind.SOFT_RESET_TOLERATED -> drawCircle(ink2, r, c, style = Stroke(hair * 1.3f))
                        EventKind.SOFT_RESET_EXIT -> drawCircle(id.critical, r, c)
                        EventKind.HARD_RESET -> drawRect(id.critical, Offset(x - r, markY - r), Size(2 * r, 2 * r))
                        EventKind.SOURCE_HOLD -> drawCircle(id.warn, r, c)
                        EventKind.SOURCE_PROBE -> drawCircle(id.warn, r, c, style = Stroke(hair * 1.3f))
                    }
                }

                // ---- zones under the data: pump-exit zone of the cap, drop band, thermal state, band
                val cap = anim.getValue("fcc_cap_ma")
                if (cap >= 1f && cap < Vendor.PUMP_MIN_FCC_MA) {
                    hatch(Rect(g.left, g.cy(Vendor.PUMP_MIN_FCC_MA.toFloat()), g.right, g.cy(0f)), id.warn.copy(alpha = 0.55f), 6.dp.toPx(), hair)
                }
                val drop = anim.getValue("fv_drop_max_mv")
                if (drop > 1f) {
                    val band = Rect(g.left, g.vy(Vendor.DT_FV_MV.toFloat()), g.right, g.vy(Vendor.DT_FV_MV - drop))
                    hatch(band, ink2.copy(alpha = 0.5f), 5.dp.toPx(), hair)
                    textAt(tm, "循环次数降压", g.left + 4.dp.toPx(), band.bottom - 1.dp.toPx(), small, 0f, 1f)
                }
                var i0 = v0
                while (i0 < n) {
                    var i1 = i0
                    while (i1 + 1 < n && relax[i1 + 1] == relax[i0]) i1++
                    if (!relax[i0]) {
                        val x0 = g.x(ts[i0])
                        val x1 = if (i1 + 1 < n) g.x(ts[i1 + 1]) else g.right
                        drawRect(id.warn.copy(alpha = 0.2f), Offset(x0, g.tTop), Size(x1 - x0, g.tBottom - g.tTop))
                        if (x1 - x0 > 14.dp.toPx()) {
                            iconAt(thermo, x0 + 8.dp.toPx(), g.tBottom - 9.dp.toPx(), 13.dp.toPx(), cs.onSurface)
                        }
                    }
                    i0 = i1 + 1
                }
                val hi = anim.getValue("batt_temp_hi")
                val lo = anim.getValue("batt_temp_lo")
                val bandOn = state.eff("thermal_override") == 1
                drawRect(ink.copy(alpha = if (bandOn) 0.08f else 0.04f), Offset(g.left, g.ty(hi)), Size(g.right - g.left, g.ty(lo) - g.ty(hi)))

                // ---- passive: the line the battery must be below for the pumps to start (edited in the settings)
                run {
                    val ceilV = anim.getValue("fv_ceiling_mv")
                    val fvNow = min(ceilV, Vendor.DT_FV_MV - min(Vendor.CYCLE_DROP_MV.toFloat(), drop))
                    val entry = fvNow - anim.getValue("entry_vbat_margin_mv")
                    if (entry >= g.range.vMin) {
                        val y = g.vy(entry)
                        drawLine(ink2, Offset(g.left, y), Offset(g.right, y), hair, pathEffect = dashed(3.dp.toPx(), 3.dp.toPx()))
                        val l = tm.measure("进泵线 " + f2(entry / 1000f) + " V", small)
                        val ly = (y - l.size.height - 1.dp.toPx()).coerceAtLeast(g.vTop)
                        val lx = g.right - 118.dp.toPx() - l.size.width
                        drawRoundRect(cs.surfaceContainerLow.copy(alpha = 0.8f), Offset(lx - 3.dp.toPx(), ly), Size(l.size.width + 6.dp.toPx(), l.size.height.toFloat()), CornerRadius(3.dp.toPx()))
                        drawText(l, topLeft = Offset(lx, ly))
                    }
                }

                // ---- handle lines (under the data, so the recording stays readable)
                for (k in knobs) {
                    if (!k.lineVisible) continue
                    val effect = if (k.dashedLine) dashed(5.dp.toPx(), 3.dp.toPx()) else null
                    drawLine(ink.copy(alpha = handleAlpha), Offset(g.left, k.y), Offset(g.right, k.y), 1.5.dp.toPx(), pathEffect = effect)
                }

                // ---- data: battery current (area split at 0 A), FCC in force (thin step), vbat, temperature.
                // Where more than two samples share a column (the compressed part of the axis) the trace is a
                // min/max band with the median through it, so phone-load noise does not turn into a comb.
                val colW = TimelineGeom.COLUMN_DP.dp.toPx()
                val m = n - v0
                val xs = FloatArray(m) { g.x(ts[v0 + it]) }
                fun ys(value: (Sample) -> Int?, map: (Float) -> Float) =
                    FloatArray(m) { k -> value(state.samples[v0 + k])?.let { map(it.toFloat()) } ?: Float.NaN }
                val y0 = g.cy(0f)
                val curT = trace(xs, ys({ it.ibatMa }, g::cyRaw), colW)
                val curLine = Path().apply { through(curT.points) }
                val curArea = Path().apply {
                    if (curT.points.isNotEmpty()) {
                        moveTo(curT.points.first().x, y0)
                        for (p in curT.points) lineTo(p.x, p.y)
                        lineTo(curT.points.last().x, y0)
                        close()
                    }
                }
                clipRect(g.left, g.cTop, g.right, y0) {
                    drawPath(curArea, id.battery.copy(alpha = 0.22f))
                    drawPath(curT.band, id.battery.copy(alpha = 0.3f))
                    drawPath(curLine, id.battery, style = Stroke(1.5.dp.toPx()))
                }
                clipRect(g.left, y0, g.right, g.cBottom) {
                    drawPath(curArea, ink2.copy(alpha = 0.14f))
                    drawPath(curT.band, ink2.copy(alpha = 0.22f))
                    drawPath(curLine, ink2, style = Stroke(1.5.dp.toPx()))
                }
                val fcc = Path()
                var fccLast: Float? = null
                var fccFirst: Float? = null
                for (i in v0 until n) {
                    val f = state.samples[i].fccEffMa?.toFloat() ?: continue
                    val last = fccLast
                    if (last == null) {
                        fcc.moveTo(g.x(ts[i]), g.cy(f))
                        fccFirst = f
                    } else {
                        fcc.lineTo(g.x(ts[i]), g.cy(last))
                        fcc.lineTo(g.x(ts[i]), g.cy(f))
                    }
                    fccLast = f
                }
                if (fccLast != null) {
                    fcc.lineTo(g.right, g.cy(fccLast))
                    drawPath(fcc, ink2.copy(alpha = 0.8f), style = Stroke(hair, pathEffect = dashed(1.5.dp.toPx(), 2.dp.toPx())))
                    textAt(tm, "目标", g.left + 3.dp.toPx(), g.cy(fccFirst ?: fccLast) - 2.dp.toPx(), small, 0f, 1f)
                }
                clipRect(g.left, g.vTop, g.right, g.vBottom) {
                    val vt = trace(xs, ys({ it.vbatMv }, g::vyRaw), colW)
                    drawPath(vt.band, id.battery.copy(alpha = 0.3f))
                    drawPath(Path().apply { through(vt.points) }, id.battery, style = Stroke(1.5.dp.toPx()))
                }
                clipRect(g.left, g.tTop, g.right, g.tBottom) {
                    val tt = trace(xs, ys({ it.tempDc }, g::tyRaw), colW)
                    drawPath(tt.band, id.battery.copy(alpha = 0.3f))
                    drawPath(Path().apply { through(tt.points) }, id.battery, style = Stroke(1.5.dp.toPx()))
                }
                if (changed && pred != null && pred <= winEnd) {
                    val x = g.x(predX.toDouble())
                    drawLine(ink, Offset(x, g.stripTop), Offset(x, g.vBottom), 1.5.dp.toPx(), pathEffect = dashed(4.dp.toPx(), 3.dp.toPx()))
                }

                // ---- the viewed moment while looking back
                state.cursor?.let { cur ->
                    val x = g.x(cur)
                    val i = state.indexAt(cur)
                    for ((top, bottom) in listOf(g.stripTop to g.barBottom + 10.dp.toPx(), g.cTop to g.cBottom, g.vTop to g.vBottom, g.tTop to g.tBottom)) {
                        drawLine(ink, Offset(x, top), Offset(x, bottom), hair * 1.5f)
                    }
                    val s = state.samples[i]
                    val v = state.view[i]
                    val dots = listOfNotNull(
                        s.ibatMa?.let { g.cy(it.toFloat()) },
                        v.vbatMv?.let { g.vy(it.toFloat()) },
                        s.tempDc?.let { g.ty(it.toFloat()) },
                    )
                    for (y in dots) {
                        drawCircle(cs.surfaceContainerLow, 4.5.dp.toPx(), Offset(x, y))
                        drawCircle(id.battery, 3.dp.toPx(), Offset(x, y))
                    }
                    val label = agoText(state.agoS)
                    val l = tm.measure(label, TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = cs.inverseOnSurface))
                    val w = l.size.width + 10.dp.toPx()
                    val h = l.size.height + 4.dp.toPx()
                    val left = (x - w / 2).coerceIn(0f, size.width - w)
                    val top = g.tBottom + 2.dp.toPx()
                    drawRoundRect(cs.inverseSurface, Offset(left, top), Size(w, h), CornerRadius(h / 2))
                    drawText(l, topLeft = Offset(left + 5.dp.toPx(), top + 2.dp.toPx()))
                }

                // ---- handles: label with name and value, and the knob on the line
                val labelText = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = ink)
                for (k in knobs) {
                    val up = state.lifted == k.name || state.isDragging(k.name)
                    val fill = (if (up) cs.primary else cs.surfaceContainerHighest).copy(alpha = handleAlpha)
                    val textColor = (if (up) cs.onPrimary else ink).copy(alpha = handleAlpha)
                    // label: right edge at the knob, above or below the line
                    val l = tm.measure(k.label + " " + k.value, labelText.copy(color = textColor))
                    val w = l.size.width + 12.dp.toPx()
                    val h = 17.dp.toPx()
                    val lx = (k.center.x + 8.dp.toPx() - w).coerceAtLeast(g.left)
                    val ly = if (k.labelAbove) k.center.y - 8.dp.toPx() - h else k.center.y + 8.dp.toPx()
                    drawRoundRect(fill, Offset(lx, ly), Size(w, h), CornerRadius(h / 2))
                    drawRoundRect(ink2.copy(alpha = handleAlpha), Offset(lx, ly), Size(w, h), CornerRadius(h / 2), style = Stroke(hair))
                    drawText(l, topLeft = Offset(lx + 6.dp.toPx(), ly + (h - l.size.height) / 2))
                    // knob; picked up (long press): larger, with a halo
                    val r = if (up) 11.dp.toPx() else 7.dp.toPx()
                    if (up) drawCircle(cs.primary.copy(alpha = 0.25f), 19.dp.toPx(), k.center)
                    drawCircle(fill, r, k.center)
                    drawCircle(ink.copy(alpha = handleAlpha), r, k.center, style = Stroke(1.5.dp.toPx()))
                }
            }
            ParamPopover(state, "timeline")
        }
    }
}

/** "name  value  ·  note" on a chart's title row. */
private fun DrawScope.titleRow(
    tm: TextMeasurer,
    top: Float,
    name: String,
    value: String,
    note: String?,
    ink: Color,
    ink2: Color,
) {
    val text = buildAnnotatedString {
        withStyle(SpanStyle(fontSize = 12.sp, color = ink2)) { append("$name  ") }
        withStyle(SpanStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ink)) { append(value) }
        if (note != null) withStyle(SpanStyle(fontSize = 12.sp, color = ink2)) { append("  ·  $note") }
    }
    val l = tm.measure(text)
    drawText(l, topLeft = Offset(6.dp.toPx(), top + (18.dp.toPx() - l.size.height) / 2))
}

/** A data trace: the points of its line, and the min/max band of the dense columns. */
private class Trace(val points: List<Offset>, val band: Path)

/**
 * Samples (x, y in px) grouped by columns of [colW] px. A column holding more than two samples becomes
 * one median point plus a band from its min to its max; sparser columns keep every sample.
 */
private fun trace(allXs: FloatArray, allYs: FloatArray, colW: Float): Trace {
    // unknown readings (NaN) are skipped: the line goes on between the neighbouring known ones
    val keep = allYs.indices.filter { !allYs[it].isNaN() }
    val xs = FloatArray(keep.size) { allXs[keep[it]] }
    val ys = FloatArray(keep.size) { allYs[keep[it]] }
    val points = ArrayList<Offset>(xs.size)
    val band = Path()
    val top = ArrayList<Offset>()
    val bottom = ArrayList<Offset>()
    fun flush() {
        if (top.isNotEmpty()) {
            band.moveTo(top[0].x, top[0].y)
            for (k in 1 until top.size) band.lineTo(top[k].x, top[k].y)
            for (k in bottom.indices.reversed()) band.lineTo(bottom[k].x, bottom[k].y)
            band.close()
        }
        top.clear()
        bottom.clear()
    }
    val n = xs.size
    var i = 0
    while (i < n) {
        val col = floor(xs[i] / colW)
        var j = i
        while (j + 1 < n && floor(xs[j + 1] / colW) == col) j++
        if (j - i + 1 > 2) {
            val sorted = ys.copyOfRange(i, j + 1).sorted()
            val m = sorted.size
            val median = if (m % 2 == 1) sorted[m / 2] else (sorted[m / 2 - 1] + sorted[m / 2]) / 2
            val x0 = col * colW
            val x1 = x0 + colW
            points += Offset((x0 + x1) / 2, median)
            top += Offset(x0, sorted.first())
            top += Offset(x1, sorted.first())
            bottom += Offset(x0, sorted.last())
            bottom += Offset(x1, sorted.last())
        } else {
            flush()
            for (k in i..j) points += Offset(xs[k], ys[k])
        }
        i = j + 1
    }
    flush()
    return Trace(points, band)
}

private fun Path.through(points: List<Offset>) {
    points.forEachIndexed { k, p -> if (k == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
}
