package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** Geometry of the power path: charger node, three parallel lanes (main pump, slave pump, 5 V buck), battery node. */
class PathGeom(val width: Float, d: Density) {
    private val density = d.density
    fun dp(v: Number): Float = v.toFloat() * density

    val height = dp(228)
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

    fun limitX(phoneSide: Boolean): Float = if (phoneSide) xB + dp(10) else xA - dp(10)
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
    val ibat = state.recent(i) { it.ibatMa }
    val vbat = state.recent(i) { it.vbatMv }
    val temp = state.recent(i) { it.tempDc }
    val relax = state.relaxStates()
    val limit = state.limitAt(i, relax, state.fvTarget(), state.predictedExit())
    val highSoc = state.animated("entry_high_soc").let { if (it < 1f) Vendor.DT_HIGH_SOC.toFloat() else it }

    // the 5 V lane carries power only with a charger attached (null = history sample, recorded while online)
    val online = (s.online ?: 1) != 0
    val active = booleanArrayOf(pumps && mI > 50, pumps && sI > 50, !pumps && online)
    val laneW = floatArrayOf(mW, sW, max(battW, 0.5f))
    val laneI = floatArrayOf(mI / 1000f, sI / 1000f, max((s.ibatMa ?: 0) / 1000f, 0.2f))
    val spec = if (state.scrubbing) snap<Float>() else spring<Float>()
    val widths = (0..2).map { k ->
        val target = if (active[k]) (2.5f + 1.1f * laneW[k]).coerceIn(2.5f, 13f) else 0f
        animateFloatAsState(target, spec, label = "lane$k").value
    }
    // Flowing dots: their own layer, phase read only while drawing it, about 30 updates a second, and
    // nothing at all without current (the frame clock pauses while the activity is stopped).
    val phase = remember { mutableFloatStateOf(0f) }
    val flowing = active.any { it }
    if (flowing) {
        LaunchedEffect(Unit) {
            // infinite-animation frames: tests (InfiniteAnimationPolicy) stop them instead of waiting forever
            val start = withInfiniteAnimationFrameMillis { it }
            while (true) {
                withInfiniteAnimationFrameMillis { now -> phase.floatValue = ((now - start) % FLOW_PERIOD_MS) / FLOW_PERIOD_MS.toFloat() }
                delay(FLOW_FRAME_MS)
            }
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val g = remember(constraints.maxWidth, density) { PathGeom(constraints.maxWidth.toFloat(), density) }
        val paths = remember(g) { (0..2).map { g.lanePath(it) } }
        val measures = remember(paths) { paths.map { p -> PathMeasure().apply { setPath(p, false) } } }
        Box(Modifier.fillMaxWidth().height(with(density) { g.height.toDp() })) {
            // lanes: idle ones thin and dashed, active ones thick (width = power)
            Canvas(Modifier.fillMaxSize()) {
                val idle = cs.outlineVariant
                val laneColor = arrayOf(id.pump, id.pump, cs.onSurfaceVariant)
                for (k in 0..2) {
                    if (widths[k] < 1f) {
                        drawPath(paths[k], idle, style = Stroke(1.5.dp.toPx(), pathEffect = dashed(4.dp.toPx(), 4.dp.toPx())))
                    } else {
                        drawPath(paths[k], laneColor[k].copy(alpha = 0.55f), style = Stroke(widths[k].dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }
            // dots on the active lanes (speed = current); the only layer redrawn while they move
            if (flowing) {
                FlowDots(phase, widths, laneI, measures, dotColors = arrayOf(Color.White.copy(alpha = 0.9f), Color.White.copy(alpha = 0.9f), cs.surface))
            }
            Canvas(Modifier.fillMaxSize().testTag("path_canvas")) {
                val ink = cs.onSurface
                val ink2 = cs.onSurfaceVariant
                val idle = cs.outlineVariant
                val buck = cs.onSurfaceVariant
                val laneColor = arrayOf(id.pump, id.pump, buck)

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
                // below the node: input voltage and total current (the buck path has no current reading)
                val numStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = ink)
                val chargerNums = if (pumps) "${f1((s.cpmVbusMv ?: 0) / 1000f)} V · ${f2((mI + sI) / 1000f)} A" else null
                if (chargerNums != null) {
                    val nl = tm.measure(chargerNums, numStyle)
                    drawText(nl, topLeft = Offset((g.c1.x - nl.size.width / 2).coerceAtLeast(2.dp.toPx()), g.c1.y + g.r1 + 8.dp.toPx()))
                }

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
                // the pump entry line on the ring: a passive tick (the level is set in the settings)
                val t0 = g.onRing(highSoc, g.ringR - g.ringW / 2 - 2.dp.toPx())
                val t1 = g.onRing(highSoc, g.ringR + g.ringW / 2 + 4.dp.toPx())
                drawLine(ink, t0, t1, 2.dp.toPx())
                val tl = tm.measure("进泵 ${highSoc.roundToInt()} %", TextStyle(fontSize = 10.sp, color = ink2))
                val tp = g.onRing(highSoc, g.ringR + g.ringW / 2 + 6.dp.toPx())
                drawText(tl, topLeft = Offset((tp.x - tl.size.width / 2f).coerceIn(0f, size.width - tl.size.width), tp.y + 1.dp.toPx()))
                // below the node: battery current (signed), voltage and temperature, always as numbers
                val nums = tm.measure(
                    currentText(ibat ?: 0),
                    TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = ink),
                )
                val ny = g.c2.y + g.ringR + 18.dp.toPx()
                drawText(nums, topLeft = Offset((g.c2.x - nums.size.width / 2).coerceAtMost(size.width - nums.size.width - 2.dp.toPx()), ny))
                val vt = (vbat?.let { f2(it / 1000f) + " V" } ?: "—") + " · " + (temp?.let { f1(it / 10f) + " °C" } ?: "—")
                val vl = tm.measure(vt, TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, color = ink))
                drawText(vl, topLeft = Offset((g.c2.x - vl.size.width / 2).coerceAtMost(size.width - vl.size.width - 2.dp.toPx()), ny + nums.size.height + 1.dp.toPx()))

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
        }
    }
}

private const val FLOW_PERIOD_MS = 1000L
private const val FLOW_FRAME_MS = 33L

@Composable
private fun FlowDots(
    phase: MutableFloatState,
    widths: List<Float>,
    laneI: FloatArray,
    measures: List<PathMeasure>,
    dotColors: Array<Color>,
) {
    Canvas(Modifier.fillMaxSize()) {
        val ph = phase.floatValue
        val spacing = 15.dp.toPx()
        for (k in 0..2) {
            if (widths[k] < 1f) continue
            val steps = (laneI[k] * 4f).roundToInt().coerceIn(1, 12)
            val pm = measures[k]
            val len = pm.length
            var d = (ph * steps * spacing) % spacing
            val r = max(widths[k].dp.toPx() * 0.3f, 1.6.dp.toPx())
            while (d < len) {
                drawCircle(dotColors[k], r, pm.getPosition(d))
                d += spacing
            }
        }
    }
}
