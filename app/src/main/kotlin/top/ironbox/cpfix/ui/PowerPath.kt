package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Power
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** Geometry of the power path: charger node, three parallel lanes (main pump, slave pump, 5 V buck), battery node. */
class PathGeom(val width: Float, d: Density) {
    private val density = d.density
    fun dp(v: Number): Float = v.toFloat() * density

    val height = dp(216)
    val cy = dp(112)
    val c1 = Offset(dp(52), cy)
    val r1 = dp(44)
    val c2 = Offset(width - dp(70), cy)
    val r2 = dp(40)
    val ringR = dp(49)
    val ringW = dp(7)
    val lanes = floatArrayOf(cy - dp(56), cy + dp(2), cy + dp(64))
    val xA = c1.x + r1 + dp(34)
    val xB = c2.x - ringR - dp(34)
    val xMid = (xA + xB) / 2

    fun lanePath(k: Int): Path {
        val lane = lanes[k]
        val a1 = atan2((lane - cy).toDouble(), dp(70).toDouble())
        val s = Offset(c1.x + r1 * cos(a1).toFloat(), cy + r1 * sin(a1).toFloat())
        val a2 = atan2((lane - cy).toDouble(), -dp(70).toDouble())
        val re = ringR + ringW / 2 + dp(3)
        val e = Offset(c2.x + re * cos(a2).toFloat(), cy + re * sin(a2).toFloat())
        val k1 = dp(18)
        return Path().apply {
            moveTo(s.x, s.y)
            cubicTo(s.x + k1 * cos(a1).toFloat(), s.y + k1 * sin(a1).toFloat(), xA - dp(20), lane, xA, lane)
            lineTo(xB, lane)
            cubicTo(xB + dp(20), lane, e.x + k1 * cos(a2).toFloat(), e.y + k1 * sin(a2).toFloat(), e.x, e.y)
        }
    }

    /** SOC gauge: 270° clockwise from the lower left; 0 % at 135°. */
    fun gaugeDeg(soc: Float): Float = 135f + 270f * soc / 100f

    fun onRing(soc: Float, r: Float): Offset {
        val a = Math.toRadians(gaugeDeg(soc).toDouble())
        return Offset(c2.x + r * cos(a).toFloat(), c2.y + r * sin(a).toFloat())
    }

    fun socAt(p: Offset): Float {
        val deg = Math.toDegrees(atan2((p.y - c2.y).toDouble(), (p.x - c2.x).toDouble())).toFloat()
        var rel = deg - 135f
        while (rel < 0f) rel += 360f
        if (rel > 270f) rel = if (rel > 315f) 0f else 270f
        return rel / 270f * 100f
    }

    fun tickKnob(soc: Float): Offset = onRing(soc, ringR + dp(12))

    fun limitX(phoneSide: Boolean): Float = if (phoneSide) xB + dp(10) else xA - dp(10)

    fun hit(s: PageState, p: Offset): String? {
        if (!s.enabled) return null
        if ((tickKnob(s.highSoc().toFloat()) - p).getDistance() < dp(18)) return "entry_high_soc"
        return null
    }
}

@Composable
fun PowerPath(state: PageState, modifier: Modifier = Modifier) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val tm = rememberTextMeasurer()
    val density = LocalDensity.current
    val limitPainters = rememberLimitPainters()
    val plug = rememberVectorPainter(Icons.Filled.Power)
    val battCharging = rememberVectorPainter(Icons.Filled.BatteryChargingFull)
    val battIdle = rememberVectorPainter(Icons.Filled.BatteryStd)

    val i = state.shownIndex
    val s = state.view[i]
    val pumps = state.pumpsOn[i]
    val mI = s.cpmIbusMa ?: 0
    val sI = s.cpsIbusMa ?: 0
    val mW = (s.cpmVbusMv ?: 0) * mI / 1e6f
    val sW = (s.cpsVbusMv ?: 0) * sI / 1e6f
    val battW = (s.vbatMv ?: 0) * (s.ibatMa ?: 0) / 1e6f
    val soc = s.soc ?: 0
    val relax = state.relaxStates()
    val limit = state.limitAt(i, relax, state.fvTarget(), state.predictedExit())
    val highSoc = state.animated("entry_high_soc").let { if (it < 1f) Vendor.DT_HIGH_SOC.toFloat() else it }

    val active = booleanArrayOf(pumps && mI > 50, pumps && sI > 50, !pumps)
    val laneW = floatArrayOf(mW, sW, max(battW, 0.5f))
    val laneI = floatArrayOf(mI / 1000f, sI / 1000f, max((s.ibatMa ?: 0) / 1000f, 0.2f))
    val spec = if (state.scrubbing) snap<Float>() else spring<Float>()
    val widths = (0..2).map { k ->
        val target = if (active[k]) (2.5f + 1.1f * laneW[k]).coerceIn(2.5f, 13f) else 0f
        animateFloatAsState(target, spec, label = "lane$k").value
    }
    val flow = rememberInfiniteTransition(label = "flow")
    val phase by flow.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1000, easing = LinearEasing)),
        label = "phase",
    )

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val g = remember(constraints.maxWidth, density) { PathGeom(constraints.maxWidth.toFloat(), density) }
        val paths = remember(g) { (0..2).map { g.lanePath(it) } }
        val measures = remember(paths) { paths.map { p -> PathMeasure().apply { setPath(p, false) } } }
        Box(Modifier.fillMaxWidth().height(with(density) { g.height.toDp() })) {
            Canvas(
                Modifier
                    .fillMaxSize()
                    .testTag("path_canvas")
                    .paramGestures(
                        key = g,
                        axis = DragAxis.Any,
                        hitTest = { p -> g.hit(state, p) },
                        onDrag = { name, p -> state.preview(name, g.socAt(p).roundToInt().coerceIn(50, 95)) },
                        onDragEnd = { state.endDrag() },
                        onTap = { p ->
                            if (g.hit(state, p) != null) {
                                state.popover = Popover("entry_high_soc", "path", g.tickKnob(state.highSoc().toFloat()))
                            } else if ((p - g.c1).getDistance() < g.r1 && state.enabled) {
                                state.popover = Popover("hvchg_icl_ma", "path", Offset(g.c1.x, g.c1.y - g.r1))
                            }
                        },
                    ),
            ) {
                val ink = cs.onSurface
                val ink2 = cs.onSurfaceVariant
                val idle = cs.outlineVariant
                val buck = cs.onSurfaceVariant
                val laneColor = arrayOf(id.pump, id.pump, buck)

                // lanes: idle ones thin and dashed, active ones thick (width = power) with flowing dots (speed = current)
                for (k in 0..2) {
                    if (widths[k] < 1f) {
                        drawPath(paths[k], idle, style = Stroke(1.5.dp.toPx(), pathEffect = dashed(4.dp.toPx(), 4.dp.toPx())))
                    }
                }
                for (k in 0..2) {
                    val w = widths[k].dp.toPx()
                    if (widths[k] < 1f) continue
                    drawPath(paths[k], laneColor[k].copy(alpha = 0.55f), style = Stroke(w, cap = StrokeCap.Round))
                    val spacing = 15.dp.toPx()
                    val steps = (laneI[k] * 4f).roundToInt().coerceIn(1, 12)
                    val off = (phase * steps * spacing) % spacing
                    val pm = measures[k]
                    val len = pm.length
                    var d = off
                    val r = max(w * 0.3f, 1.6.dp.toPx())
                    while (d < len) {
                        drawCircle(if (k == 2) cs.surface else Color.White.copy(alpha = 0.9f), r, pm.getPosition(d))
                        d += spacing
                    }
                }

                // pump blocks / buck tag on each lane, V·A above active lanes
                val pillText = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium)
                val names = arrayOf("主泵", "副泵", "5 V 直充")
                for (k in 0..2) {
                    val on = widths[k] >= 1f
                    val onPill = if (k == 2) cs.surface else Color.White
                    val l = tm.measure(names[k], pillText.copy(color = if (on) onPill else ink2))
                    val w = l.size.width + 14.dp.toPx()
                    val h = 20.dp.toPx()
                    val left = g.xMid - w / 2
                    val top = g.lanes[k] - h / 2
                    drawRoundRect(if (on) laneColor[k] else cs.surfaceContainerHighest, Offset(left, top), Size(w, h), CornerRadius(h / 2))
                    if (!on) drawRoundRect(idle, Offset(left, top), Size(w, h), CornerRadius(h / 2), style = Stroke(1.dp.toPx()))
                    drawText(l, topLeft = Offset(g.xMid - l.size.width / 2, g.lanes[k] - l.size.height / 2))
                    if (on) {
                        val va = when (k) {
                            0 -> "${f1((s.cpmVbusMv ?: 0) / 1000f)} V · ${f2(mI / 1000f)} A"
                            1 -> "${f1((s.cpsVbusMv ?: 0) / 1000f)} V · ${f2(sI / 1000f)} A"
                            else -> "${f1((s.cpmVbusMv ?: 0) / 1000f)} V"
                        }
                        textAt(tm, va, g.xMid, g.lanes[k] - h / 2 - 3.dp.toPx(), TextStyle(fontSize = 10.sp, color = ink2), 0.5f, 1f)
                    }
                }

                // charger node: input power (pumps) or bus voltage (buck: its current is not measured)
                drawCircle(cs.surfaceContainerLow, g.r1, g.c1)
                drawCircle(id.charger, g.r1, g.c1, style = Stroke(3.dp.toPx()))
                iconAt(plug, g.c1.x, g.c1.y - 22.dp.toPx(), 18.dp.toPx(), id.charger)
                val big = SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = ink)
                val unit = SpanStyle(fontSize = 12.sp, color = ink2)
                val chargerText = buildAnnotatedString {
                    if (pumps) {
                        withStyle(big) { append(f1(mW + sW)) }
                        withStyle(unit) { append(" W") }
                    } else {
                        withStyle(big) { append(f1((s.cpmVbusMv ?: 0) / 1000f)) }
                        withStyle(unit) { append(" V") }
                    }
                }
                val cl = tm.measure(chargerText)
                drawText(cl, topLeft = Offset(g.c1.x - cl.size.width / 2, g.c1.y + 4.dp.toPx() - cl.size.height / 2))

                // battery node: SOC gauge, battery power, pump entry threshold tick
                val arcTopLeft = Offset(g.c2.x - g.ringR, g.c2.y - g.ringR)
                val arcSize = Size(g.ringR * 2, g.ringR * 2)
                drawArc(cs.surfaceContainerHighest, 135f, 270f, false, arcTopLeft, arcSize, style = Stroke(g.ringW, cap = StrokeCap.Round))
                drawArc(id.battery, 135f, 270f * soc / 100f, false, arcTopLeft, arcSize, style = Stroke(g.ringW, cap = StrokeCap.Round))
                drawArc(
                    ink2.copy(alpha = 0.7f), g.gaugeDeg(highSoc), 270f * (100f - highSoc) / 100f, false, arcTopLeft, arcSize,
                    style = Stroke(g.ringW * 0.3f, pathEffect = dashed(2.dp.toPx(), 2.dp.toPx())),
                )
                drawCircle(cs.surfaceContainerLow, g.r2, g.c2)
                iconAt(if ((s.ibatMa ?: 0) > 0) battCharging else battIdle, g.c2.x, g.c2.y - 21.dp.toPx(), 16.dp.toPx(), id.battery)
                val battText = buildAnnotatedString {
                    withStyle(big) { append(f1(battW)) }
                    withStyle(unit) { append(" W") }
                }
                val bl = tm.measure(battText)
                drawText(bl, topLeft = Offset(g.c2.x - bl.size.width / 2, g.c2.y + 3.dp.toPx() - bl.size.height / 2))
                textAt(tm, "$soc %", g.c2.x, g.c2.y + g.ringR - 2.dp.toPx(), TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = ink), 0.5f, 0.5f)
                val handleAlpha = if (state.enabled) 1f else 0.38f
                val t0 = g.onRing(highSoc, g.ringR - g.ringW / 2 - 2.dp.toPx())
                val t1 = g.onRing(highSoc, g.ringR + g.ringW / 2 + 4.dp.toPx())
                drawLine(ink.copy(alpha = handleAlpha), t0, t1, 2.dp.toPx())
                val kn = g.tickKnob(highSoc)
                val dragging = state.isDragging("entry_high_soc")
                drawCircle((if (dragging) cs.primary else cs.surfaceContainerHighest).copy(alpha = handleAlpha), 6.dp.toPx(), kn)
                drawCircle(ink.copy(alpha = handleAlpha), 6.dp.toPx(), kn, style = Stroke(1.5.dp.toPx()))
                val tl = tm.measure("${highSoc.roundToInt()}", TextStyle(fontSize = 10.sp, color = ink2))
                val lx = (kn.x - tl.size.width / 2f).coerceAtMost(size.width - tl.size.width - 1f)
                drawText(tl, topLeft = Offset(lx, kn.y + 7.dp.toPx()))

                // limit clamp on the pump pair, at the end of the path where it acts
                if (limit != null) {
                    val x = g.limitX(limit.phoneSide)
                    val fill = if (limit.critical) id.critical else id.warn
                    val onFill = if (limit.critical) id.onCritical else id.onWarn
                    val top = g.lanes[0] - 12.dp.toPx()
                    val bottom = g.lanes[1] + 12.dp.toPx()
                    val w = 10.dp.toPx()
                    drawRoundRect(cs.surface.copy(alpha = 0.5f), Offset(x - w / 2, top), Size(w, bottom - top), CornerRadius(w / 2))
                    drawRoundRect(fill, Offset(x - w / 2, top), Size(w, bottom - top), CornerRadius(w / 2), style = Stroke(2.5.dp.toPx()))
                    val capY = g.lanes[0] - 34.dp.toPx()
                    val r = statusCapsule(tm, limitPainters.getValue(limit), limit.text, x, capY, fill, onFill)
                    drawLine(fill, Offset(x, r.bottom), Offset(x, top), 2.dp.toPx())
                }
            }
            state.cursor?.let { cur ->
                Surface(
                    onClick = { state.cursor = null },
                    shape = RoundedCornerShape(50),
                    color = cs.inverseSurface,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 4.dp, top = 2.dp).testTag("replay_chip"),
                ) {
                    Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.History, contentDescription = "回到现在", tint = cs.inverseOnSurface, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(agoText(state.tEnd - cur), style = MaterialTheme.typography.labelMedium, color = cs.inverseOnSurface)
                    }
                }
            }
            ParamPopover(state, "path")
        }
    }
}
