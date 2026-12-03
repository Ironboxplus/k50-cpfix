package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Power
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.ironbox.cpfix.Pdo
import kotlin.math.abs
import kotlin.math.roundToInt

/** V×I plane: x current 0-3.3 A, y voltage 3-12.5 V. */
class PdGeom(val width: Float, d: Density) {
    private val density = d.density
    fun dp(v: Number): Float = v.toFloat() * density

    val height = dp(232)
    val left = dp(30)
    val right = width - dp(8)
    val top = dp(8)
    val bottom = dp(210)

    fun x(a: Float): Float = left + a / I_MAX * (right - left)
    fun y(v: Float): Float = top + (V_MAX - v) / (V_MAX - V_MIN) * (bottom - top)
    fun vAt(py: Float): Float = V_MAX - (py - top) / (bottom - top) * (V_MAX - V_MIN)

    /** The request bound tick (vbus + ibus x 0.35 ohm + headroom) and its knob at the right end. */
    fun boundTick(op: OperatingPoint, headroom: Float): Pair<Offset, Offset> {
        val cx = x(op.ibusMa / 1000f)
        val y = y(boundMv(op, headroom) / 1000f)
        return Offset(cx - dp(13), y) to Offset(cx + dp(13), y)
    }

    fun hit(s: PageState, p: Offset): String? {
        if (!s.enabled) return null
        val op = s.operatingPoint(s.shownIndex) ?: return null
        val (a, b) = boundTick(op, s.eff("clamp_headroom_mv").toFloat())
        if ((b - p).getDistance() < dp(18)) return "clamp_headroom_mv"
        if (p.x in a.x - dp(4)..b.x && abs(p.y - a.y) < dp(10)) return "clamp_headroom_mv"
        return null
    }

    fun headroomFor(s: PageState, py: Float): Int {
        val op = s.operatingPoint(s.shownIndex) ?: return s.raw("clamp_headroom_mv")
        return snapStep(vAt(py) * 1000f - op.vbusMv - op.ibusMa * Vendor.R_STOCK_MOHM / 1000f, 20)
    }

    companion object {
        const val I_MAX = 3.3f
        const val V_MIN = 3f
        const val V_MAX = 12.5f
    }
}

/** The source-limit switch sits in the free corner above the iso-power curve, with a leader to the request. */
private const val SOURCE_CHIP_V = 10.7f

class OperatingPoint(val idx: Int, val vbusMv: Int, val ibusMa: Int, val reqMv: Int, val reqMa: Int)

/** Pump-side operating point (master VBUS, total IBUS) and the PPS request, at the latest TUNE sample <= [i]. */
fun PageState.operatingPoint(i: Int): OperatingPoint? = tuneIndexAtOrBefore(i)?.let { j ->
    val s = view[j]
    OperatingPoint(j, s.cpmVbusMv ?: 0, (s.cpmIbusMa ?: 0) + (s.cpsIbusMa ?: 0), s.reqVbusMv ?: 0, s.reqIbusMa ?: 0)
}

fun boundMv(op: OperatingPoint, headroom: Float): Float =
    op.vbusMv + op.ibusMa * Vendor.R_STOCK_MOHM / 1000f + headroom

@Composable
fun PdLink(state: PageState, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        VxIPlane(state)
        HealthRow(state)
    }
}

@Composable
private fun VxIPlane(state: PageState) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer()
    val density = LocalDensity.current
    val headroom = state.animated("clamp_headroom_mv")
    val i = state.shownIndex
    val pumps = state.pumpsOn[i]
    val op = state.operatingPoint(i)
    val enabled = state.enabled
    val fixed = state.pdos.filterIsInstance<Pdo.Fixed>()
    val pps = state.pdos.filterIsInstance<Pdo.Pps>()
    val ratingW = fixed.maxOfOrNull { it.mv.toFloat() * it.maxMa / 1e6f } ?: 0f

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val g = remember(constraints.maxWidth, density) { PdGeom(constraints.maxWidth.toFloat(), density) }
        Box(Modifier.fillMaxWidth().height(with(density) { g.height.toDp() })) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .testTag("vxi")
                    .paramGestures(
                        key = g,
                        axis = DragAxis.Vertical,
                        hitTest = { p -> g.hit(state, p) },
                        onDrag = { name, p -> state.preview(name, g.headroomFor(state, p.y)) },
                        onDragEnd = { state.endDrag() },
                        onTap = { p ->
                            if (g.hit(state, p) != null) {
                                val o = state.operatingPoint(state.shownIndex)
                                if (o != null) {
                                    state.popover = Popover("clamp_headroom_mv", "vxi", g.boundTick(o, state.eff("clamp_headroom_mv").toFloat()).second)
                                }
                            }
                        },
                    ),
            ) {
                val hair = 1.dp.toPx()
                val ink = cs.onSurface
                val ink2 = cs.onSurfaceVariant
                val grid = cs.outlineVariant.copy(alpha = 0.6f)
                val small = TextStyle(fontSize = 10.sp, color = ink2)

                // axes: the voltage ticks are the fixed PDO levels
                for (v in listOf(5f, 9f, 12f)) {
                    drawLine(grid, Offset(g.left, g.y(v)), Offset(g.right, g.y(v)), hair / 2)
                    textAt(tm, if (v == 12f) "12 V" else v.roundToInt().toString(), g.left - 4.dp.toPx(), g.y(v), small, 1f, 0.5f)
                }
                for (a in listOf(0f, 1f, 2f, 3f)) {
                    drawLine(grid, Offset(g.x(a), g.top), Offset(g.x(a), g.bottom), hair / 2)
                    textAt(tm, if (a == 3f) "3 A" else a.roundToInt().toString(), g.x(a), g.bottom + 4.dp.toPx(), small, if (a == 0f) 0f else 0.5f, 0f)
                }

                // charger capability: PPS ranges as rectangles, fixed PDOs as dots, its power as an iso-power curve
                var tallest: Rect? = null
                for (p in pps) {
                    val r = Rect(g.x(0f), g.y(p.maxMv / 1000f), g.x(p.maxMa / 1000f), g.y(p.minMv / 1000f))
                    drawRect(id.charger.copy(alpha = 0.10f), r.topLeft, r.size)
                    drawRect(id.charger.copy(alpha = 0.55f), r.topLeft, r.size, style = Stroke(hair))
                    if (tallest == null || r.height > tallest.height) tallest = r
                }
                tallest?.let { textAt(tm, "PPS", it.left + 5.dp.toPx(), it.top + 3.dp.toPx(), small.copy(fontWeight = FontWeight.Medium)) }
                if (ratingW > 0f) {
                    val iso = Path()
                    var first = true
                    var a = ratingW * 1000f / (PdGeom.V_MAX * 1000f)
                    while (a <= PdGeom.I_MAX) {
                        val px = g.x(a)
                        val py = g.y(ratingW / a)
                        if (first) iso.moveTo(px, py) else iso.lineTo(px, py)
                        first = false
                        a += 0.02f
                    }
                    drawPath(iso, ink2, style = Stroke(1.2.dp.toPx(), pathEffect = dashed(4.dp.toPx(), 3.dp.toPx())))
                    val la = 2.75f
                    textAt(tm, "${ratingW.roundToInt()} W", g.x(la) + 4.dp.toPx(), g.y(ratingW / la) - 2.dp.toPx(), small, 0f, 1f)
                }
                for (f in fixed) {
                    drawCircle(id.charger, 4.5.dp.toPx(), Offset(g.x(f.maxMa / 1000f), g.y(f.mv / 1000f)))
                }

                // operating point: request (hollow) and actual (filled) with the recent trail. With the pumps off
                // they are the last pump-phase values: ghosted (dashed outlines, no trail), the live point is on 5 V.
                if (op != null) {
                    val act = Offset(g.x(op.ibusMa / 1000f), g.y(op.vbusMv / 1000f))
                    val req = Offset(g.x(op.reqMa / 1000f), g.y(op.reqMv / 1000f))
                    val leaderEnd = Offset(g.x(2.35f), g.y(SOURCE_CHIP_V))
                    val ring = Stroke(1.2.dp.toPx(), pathEffect = dashed(2.dp.toPx(), 2.dp.toPx()))
                    if (pumps) {
                        val trail = (op.idx downTo state.tuneStart.coerceAtLeast(0))
                            .filter { state.pumpsOn[it] }
                            .take(24)
                        for ((k, j) in trail.withIndex()) {
                            val s = state.view[j]
                            val c = Offset(g.x(((s.cpmIbusMa ?: 0) + (s.cpsIbusMa ?: 0)) / 1000f), g.y((s.cpmVbusMv ?: 0) / 1000f))
                            drawCircle(id.charger.copy(alpha = 0.6f - k * 0.02f), 2.5.dp.toPx(), c)
                        }
                        drawLine(ink2.copy(alpha = 0.6f), act, req, hair, pathEffect = dashed(3.dp.toPx(), 3.dp.toPx()))
                        // leader to the switch that decides the request current
                        drawLine(ink2, req, leaderEnd, hair, pathEffect = dashed(2.dp.toPx(), 2.dp.toPx()))
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), req)
                        drawCircle(id.charger, 6.dp.toPx(), req, style = Stroke(2.dp.toPx()))
                        drawCircle(cs.surfaceContainerLow, 7.5.dp.toPx(), act)
                        drawCircle(id.charger, 6.dp.toPx(), act)
                    } else {
                        val ghost = ink2.copy(alpha = 0.5f)
                        drawLine(ink2.copy(alpha = 0.25f), act, req, hair, pathEffect = dashed(3.dp.toPx(), 3.dp.toPx()))
                        drawLine(ink2.copy(alpha = 0.3f), req, leaderEnd, hair, pathEffect = dashed(2.dp.toPx(), 2.dp.toPx()))
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), req)
                        drawCircle(ghost, 6.dp.toPx(), req, style = ring)
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), act)
                        drawCircle(ink2.copy(alpha = 0.12f), 6.dp.toPx(), act)
                        drawCircle(ghost, 6.dp.toPx(), act, style = ring)
                    }

                    // request bound: the short tick above the actual point is clamp_headroom_mv (ghosted while the
                    // pumps are off; still draggable, it applies to the next pump phase)
                    val (a, b) = g.boundTick(op, headroom)
                    val dragging = state.isDragging("clamp_headroom_mv")
                    val live = pumps || dragging
                    val handleAlpha = if (!enabled) 0.38f else if (live) 1f else 0.4f
                    val c = ink.copy(alpha = handleAlpha)
                    drawLine(c, a, b, if (live) 2.dp.toPx() else 1.5.dp.toPx(), pathEffect = if (live) null else dashed(3.dp.toPx(), 2.dp.toPx()))
                    drawCircle((if (dragging) cs.primary else if (live) cs.surfaceContainerHighest else cs.surfaceContainerLow).copy(alpha = if (live) handleAlpha else 1f), 6.dp.toPx(), b)
                    drawCircle(c, 6.dp.toPx(), b, style = if (live) Stroke(1.5.dp.toPx()) else ring)
                    textAt(tm, "+" + f2(headroom / 1000f) + " V", a.x - 4.dp.toPx(), a.y, small.copy(color = if (live) ink else ink2.copy(alpha = 0.6f)), 1f, 0.5f)
                }
                if (!pumps) {
                    // pumps off: the live point is on the 5 V fixed contract (buck path); only its bus voltage is measured
                    fixed.minByOrNull { it.mv }?.let { f ->
                        val buck = ink2
                        val y5 = g.y(f.mv / 1000f)
                        val c = Offset(g.x(f.maxMa / 1000f), y5)
                        drawLine(buck.copy(alpha = 0.7f), Offset(g.x(0f), y5), c, 2.dp.toPx())
                        drawCircle(cs.surfaceContainerLow, 9.dp.toPx(), c)
                        drawCircle(buck, 9.dp.toPx(), c, style = Stroke(2.dp.toPx()))
                        drawCircle(buck, 5.dp.toPx(), c)
                        val bus = state.view[i].cpmVbusMv ?: 0
                        val l = tm.measure("5 V 直充 · " + f1(bus / 1000f) + " V", TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = cs.surface))
                        val w = l.size.width + 10.dp.toPx()
                        val h = l.size.height + 4.dp.toPx()
                        // above the line, clear of the FFC switch below it
                        val lx = c.x - 6.dp.toPx() - w
                        val ly = y5 - 4.dp.toPx() - h
                        drawRoundRect(buck, Offset(lx, ly), Size(w, h), CornerRadius(h / 2))
                        drawText(l, topLeft = Offset(lx + 5.dp.toPx(), ly + 2.dp.toPx()))
                    }
                }
            }

            // switches placed next to what they change
            if (op != null) {
                ToggleTag(
                    "跟随实际电流",
                    on = state.raw("source_limit") != 0,
                    enabled = enabled,
                    pendingLoad = state.pendingLoad("source_limit"),
                    onToggle = { state.commit("source_limit", 1 - state.raw("source_limit")) },
                    modifier = Modifier.placeAt(g.right, g.y(SOURCE_CHIP_V), ax = 1f, ay = 0.5f).testTag("tag_source_limit"),
                )
                val trailMinX = g.x(op.ibusMa / 1000f) - g.dp(14)
                ToggleTag(
                    "快速升压",
                    on = state.raw("fast_ramp") != 0,
                    enabled = enabled,
                    pendingLoad = state.pendingLoad("fast_ramp"),
                    onToggle = { state.commit("fast_ramp", 1 - state.raw("fast_ramp")) },
                    modifier = Modifier.placeAt(trailMinX, g.y(op.vbusMv / 1000f) + g.dp(12), ax = 1f).testTag("tag_fast_ramp"),
                )
            }
            ToggleTag(
                "任意 PPS 开 FFC",
                on = state.raw("ffc_any_pps") != 0,
                enabled = enabled,
                pendingLoad = state.pendingLoad("ffc_any_pps"),
                onToggle = { state.commit("ffc_any_pps", 1 - state.raw("ffc_any_pps")) },
                modifier = Modifier.placeAt(g.x(3.0f) - g.dp(4), g.y(4.15f), ax = 1f, ay = 0.5f).testTag("tag_ffc_any_pps"),
            )
            ParamPopover(state, "vxi")
        }
    }
}

/** Charger ── soft-reset budget ── fast receive ── drop-out recovery ── phone, on one line. */
@Composable
private fun HealthRow(state: PageState) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val s = state.view[state.shownIndex]
    val hardResets = s.status["pdRecovery"]?.get("hard_resets")?.toIntOrNull() ?: 0
    val enabled = state.enabled
    val lineColor = cs.outlineVariant
    Row(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .drawBehind {
                drawLine(lineColor, Offset(12.dp.toPx(), size.height / 2 + 6.dp.toPx()), Offset(size.width - 12.dp.toPx(), size.height / 2 + 6.dp.toPx()), 2.dp.toPx())
            }
            .padding(top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(26.dp).background(cs.surfaceContainerLow, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Power, contentDescription = "充电器", tint = id.charger, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(4.dp))
        SoftResetDots(state)
        Spacer(Modifier.weight(1f))
        ToggleTag(
            "快速接收",
            on = state.raw("tcpc_rx_fast") != 0,
            enabled = enabled,
            pendingLoad = state.pendingLoad("tcpc_rx_fast"),
            onToggle = { state.commit("tcpc_rx_fast", 1 - state.raw("tcpc_rx_fast")) },
            modifier = Modifier.testTag("tag_tcpc_rx_fast"),
        )
        Spacer(Modifier.width(6.dp))
        ToggleTag(
            "掉线恢复",
            on = state.raw("pd_recovery") != 0,
            enabled = enabled,
            pendingLoad = state.pendingLoad("pd_recovery"),
            onToggle = { state.commit("pd_recovery", 1 - state.raw("pd_recovery")) },
            modifier = Modifier.testTag("tag_pd_recovery"),
        )
        if (hardResets > 0) {
            // hard resets seen so far: on the link line next to the switch, clear of its label
            Spacer(Modifier.width(4.dp))
            CountBadge("$hardResets", Modifier.testTag("hard_resets"))
            Spacer(Modifier.width(4.dp))
        } else {
            Spacer(Modifier.width(8.dp))
        }
        Box(Modifier.size(26.dp).background(cs.surfaceContainerLow, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.PhoneAndroid, contentDescription = "手机", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** sreset_limit as a row of dots (used ones filled); drag the end handle to change it, to the start = stock. */
@Composable
private fun SoftResetDots(state: PageState) {
    val cs = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer()
    val density = LocalDensity.current
    val limit = state.raw("sreset_limit")
    val shownLimit = state.eff("sreset_limit")
    val used = state.view[state.shownIndex].status["softreset"]?.get("in_window")?.toIntOrNull() ?: 0
    val spacing = with(density) { 9.dp.toPx() }
    val x0 = with(density) { 6.dp.toPx() }
    fun handleX(n: Int): Float = if (n == 0) x0 else x0 + (n - 1) * spacing + with(density) { 9.dp.toPx() }
    fun limitAt(px: Float): Int {
        val k = ((px - x0) / spacing).roundToInt() + 1
        return if (k < 2) 0 else k.coerceAtMost(10)
    }
    Box(Modifier.width(100.dp).height(44.dp)) {
        Canvas(
            Modifier
                .fillMaxSize()
                .testTag("sreset")
                .paramGestures(
                    key = spacing,
                    axis = DragAxis.Horizontal,
                    hitTest = { if (state.enabled) "sreset_limit" else null },
                    onDrag = { name, p -> state.preview(name, limitAt(p.x)) },
                    onDragEnd = { state.endDrag() },
                    onTap = {
                        if (state.enabled) {
                            state.popover = Popover("sreset_limit", "sreset", Offset(handleX(state.raw("sreset_limit")), with(density) { 22.dp.toPx() }))
                        }
                    },
                ),
        ) {
            val ink = cs.onSurface
            val ink2 = cs.onSurfaceVariant
            val cy = size.height / 2 + 6.dp.toPx()
            textAt(tm, "软复位", x0 - 2.dp.toPx(), cy - 9.dp.toPx(), TextStyle(fontSize = 9.sp, color = ink2), 0f, 1f)
            val a = if (state.enabled) 1f else 0.38f
            if (shownLimit == 0) {
                textAt(tm, "原厂", x0 + 12.dp.toPx(), cy, TextStyle(fontSize = 11.sp, color = ink.copy(alpha = a)), 0f, 0.5f)
            } else {
                for (k in 0 until shownLimit) {
                    val c = Offset(x0 + k * spacing, cy)
                    drawCircle(cs.surfaceContainerLow, 4.5.dp.toPx(), c)
                    if (k < used) drawCircle(ink.copy(alpha = a), 3.5.dp.toPx(), c)
                    else drawCircle(ink.copy(alpha = a), 3.dp.toPx(), c, style = Stroke(1.2.dp.toPx()))
                }
            }
            val hx = handleX(if (state.enabled) limit else shownLimit)
            val dragging = state.isDragging("sreset_limit")
            drawRoundRect(
                (if (dragging) cs.primary else ink2).copy(alpha = a),
                Offset(hx - 2.dp.toPx(), cy - 8.dp.toPx()),
                Size(4.dp.toPx(), 16.dp.toPx()),
                CornerRadius(2.dp.toPx()),
            )
        }
        ParamPopover(state, "sreset")
    }
}
