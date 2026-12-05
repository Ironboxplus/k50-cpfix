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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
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

    /** The request bound tick: vbus + ibus x 0.35 ohm + headroom (passive; edited in the settings). */
    fun boundTick(op: OperatingPoint, headroom: Float): Pair<Offset, Offset> {
        val cx = x(op.ibusMa / 1000f)
        val y = y(boundMv(op, headroom) / 1000f)
        return Offset(cx - dp(13), y) to Offset(cx + dp(13), y)
    }

    companion object {
        const val I_MAX = 3.3f
        const val V_MIN = 3f
        const val V_MAX = 12.5f
    }
}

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
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("充电器给出的电压和电流", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.weight(1f))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = id.charger)) { append("●") }
                    append(" 实际  ")
                    withStyle(SpanStyle(color = id.charger)) { append("○") }
                    append(" 请求")
                },
                style = MaterialTheme.typography.labelMedium,
                color = cs.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(6.dp))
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
            Canvas(Modifier.fillMaxSize().testTag("vxi")) {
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
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), req)
                        drawCircle(id.charger, 6.dp.toPx(), req, style = Stroke(2.dp.toPx()))
                        drawCircle(cs.surfaceContainerLow, 7.5.dp.toPx(), act)
                        drawCircle(id.charger, 6.dp.toPx(), act)
                    } else {
                        val ghost = ink2.copy(alpha = 0.5f)
                        drawLine(ink2.copy(alpha = 0.25f), act, req, hair, pathEffect = dashed(3.dp.toPx(), 3.dp.toPx()))
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), req)
                        drawCircle(ghost, 6.dp.toPx(), req, style = ring)
                        drawCircle(cs.surfaceContainerLow, 6.dp.toPx(), act)
                        drawCircle(ink2.copy(alpha = 0.12f), 6.dp.toPx(), act)
                        drawCircle(ghost, 6.dp.toPx(), act, style = ring)
                    }

                    // request bound: the short tick above the actual point is clamp_headroom_mv (passive; ghosted while
                    // the pumps are off)
                    val (a, b) = g.boundTick(op, headroom)
                    val handleAlpha = if (!enabled) 0.38f else if (pumps) 1f else 0.4f
                    val c = ink.copy(alpha = handleAlpha)
                    drawLine(c, a, b, if (pumps) 2.dp.toPx() else 1.5.dp.toPx(), pathEffect = if (pumps) null else dashed(3.dp.toPx(), 2.dp.toPx()))
                    val l = tm.measure("请求上限 +" + f2(headroom / 1000f) + " V", small.copy(color = if (pumps) ink else ink2.copy(alpha = 0.6f)))
                    val onLeft = a.x - 4.dp.toPx() - l.size.width >= g.left
                    val lx = if (onLeft) a.x - 4.dp.toPx() - l.size.width else b.x + 4.dp.toPx()
                    drawText(l, topLeft = Offset(lx, a.y - l.size.height / 2f))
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

        }
    }
}

/** Charger ── soft resets of the last 2 minutes ── PD re-attaches ── phone: passive, the settings hold the switches. */
@Composable
private fun HealthRow(state: PageState) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val s = state.view[state.shownIndex]
    val reattaches = s.status["pdRecovery"]?.get("reattaches")?.toIntOrNull() ?: 0
    val used = s.status["softreset"]?.get("in_window")?.toIntOrNull() ?: 0
    val limit = state.eff("sreset_limit")
    val lineColor = cs.outlineVariant
    Row(
        Modifier
            .fillMaxWidth()
            .height(60.dp)
            .drawBehind {
                drawLine(lineColor, Offset(12.dp.toPx(), size.height / 2), Offset(size.width - 12.dp.toPx(), size.height / 2), 2.dp.toPx())
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(28.dp).background(cs.surfaceContainerLow, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Power, contentDescription = "充电器", tint = id.charger, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(6.dp))
        SoftResetDots(used, limit)
        Spacer(Modifier.weight(1f))
        Surface(shape = RoundedCornerShape(50), color = cs.surfaceContainerLow, modifier = Modifier.testTag("reattaches")) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (reattaches > 0) {
                    Icon(Icons.Filled.SyncProblem, contentDescription = null, tint = id.critical, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    "自动重连 $reattaches 次",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (reattaches > 0) cs.onSurface else cs.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(Modifier.size(28.dp).background(cs.surfaceContainerLow, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.PhoneAndroid, contentDescription = "手机", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** Soft resets of the last 2 minutes as dots (used ones filled) against the tolerated number; passive. */
@Composable
private fun SoftResetDots(used: Int, limit: Int) {
    val cs = MaterialTheme.colorScheme
    val ink = cs.onSurface
    Column(
        Modifier.background(cs.surfaceContainerLow, RoundedCornerShape(12.dp)).padding(horizontal = 8.dp, vertical = 4.dp).testTag("sreset"),
    ) {
        Text(
            if (limit == 0) "近 2 分钟软复位 $used 次" else "近 2 分钟软复位 $used / $limit",
            style = MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
        )
        if (limit > 0) {
            Canvas(Modifier.width((limit * 9 + 2).dp).height(12.dp)) {
                val cy = size.height / 2
                for (k in 0 until limit) {
                    val c = Offset(4.5.dp.toPx() + k * 9.dp.toPx(), cy)
                    if (k < used) drawCircle(ink, 3.5.dp.toPx(), c)
                    else drawCircle(ink, 3.dp.toPx(), c, style = Stroke(1.2.dp.toPx()))
                }
            }
        }
    }
}
