package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.ToggleOff
import androidx.compose.material.icons.filled.ToggleOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import top.ironbox.cpfix.Params
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Fixed decimals with a real minus sign. */
fun f1(v: Float): String = String.format(Locale.ROOT, "%.1f", v).replace('-', '−')
fun f2(v: Float): String = String.format(Locale.ROOT, "%.2f", v).replace('-', '−')

// ---------------------------------------------------------------- drawing helpers

/** Draws [text] with its anchor point (ax, ay as fractions of the text box) at (x, y); returns its size. */
fun DrawScope.textAt(
    tm: TextMeasurer,
    text: String,
    x: Float,
    y: Float,
    style: TextStyle,
    ax: Float = 0f,
    ay: Float = 0f,
): Size {
    val l = tm.measure(text, style)
    drawText(l, topLeft = Offset(x - ax * l.size.width, y - ay * l.size.height))
    return Size(l.size.width.toFloat(), l.size.height.toFloat())
}

fun DrawScope.iconAt(p: Painter, cx: Float, cy: Float, size: Float, tint: Color) {
    translate(cx - size / 2, cy - size / 2) {
        with(p) { draw(Size(size, size), colorFilter = ColorFilter.tint(tint)) }
    }
}

/** 45° hatching clipped to [r]. */
fun DrawScope.hatch(r: Rect, color: Color, gap: Float, width: Float) {
    if (r.width <= 0f || r.height <= 0f) return
    clipRect(r.left, r.top, r.right, r.bottom) {
        var x = r.left - r.height
        while (x < r.right) {
            drawLine(color, Offset(x, r.bottom), Offset(x + r.height, r.top), width)
            x += gap
        }
    }
}

fun dashed(on: Float, off: Float): PathEffect = PathEffect.dashPathEffect(floatArrayOf(on, off), 0f)

/** Value handle: a pill carrying the number it stands for. */
fun DrawScope.knob(
    tm: TextMeasurer,
    r: Rect,
    text: String,
    style: TextStyle,
    fill: Color,
    border: Color,
    hatchColor: Color? = null,
) {
    val cr = CornerRadius(r.height / 2)
    drawRoundRect(fill, r.topLeft, r.size, cr)
    if (hatchColor != null) {
        clipPath(Path().apply { addRoundRect(RoundRect(r, cr)) }) {
            hatch(r, hatchColor, 4.dp.toPx(), 1.dp.toPx())
        }
    }
    drawRoundRect(border, r.topLeft, r.size, cr, style = Stroke(1.dp.toPx()))
    textAt(tm, text, r.center.x, r.center.y, style, 0.5f, 0.5f)
}

/** Status capsule: icon + 2-5 characters on a status colour; returns its bounds. */
fun DrawScope.statusCapsule(
    tm: TextMeasurer,
    icon: Painter,
    text: String,
    cx: Float,
    cy: Float,
    fill: Color,
    ink: Color,
    minX: Float = 0f,
    maxX: Float = size.width,
): Rect {
    val style = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = ink)
    val l = tm.measure(text, style)
    val h = 22.dp.toPx()
    val ic = 14.dp.toPx()
    val w = 6.dp.toPx() + ic + 3.dp.toPx() + l.size.width + 8.dp.toPx()
    val left = (cx - w / 2).coerceIn(minX, max(minX, maxX - w))
    val r = Rect(left, cy - h / 2, left + w, cy + h / 2)
    drawRoundRect(fill, r.topLeft, r.size, CornerRadius(h / 2))
    iconAt(icon, r.left + 6.dp.toPx() + ic / 2, cy, ic, ink)
    drawText(l, topLeft = Offset(r.left + 6.dp.toPx() + ic + 3.dp.toPx(), cy - l.size.height / 2f))
    return r
}

fun limitIcon(l: Limit): ImageVector = when (l) {
    Limit.NEAR_FULL -> Icons.Filled.BatteryFull
    Limit.THERMAL -> Icons.Filled.Thermostat
    Limit.MANUAL -> Icons.Filled.PanTool
    Limit.SOURCE -> Icons.Filled.Power
    Limit.PD_RESET -> Icons.Filled.SyncProblem
}

@Composable
fun rememberLimitPainters(): Map<Limit, VectorPainter> =
    Limit.entries.associateWith { rememberVectorPainter(limitIcon(it)) }

// ---------------------------------------------------------------- state helpers

/** Spring towards the value in force; follows the finger without animation while anything is dragged. */
@Composable
fun PageState.animated(name: String): Float {
    val target = effShown(name).toFloat()
    val anim = remember(name) { Animatable(target) }
    val dragging = drag != null
    LaunchedEffect(target, dragging) {
        if (dragging) {
            anim.snapTo(target)
        } else {
            anim.animateTo(target, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    return anim.value
}

// ---------------------------------------------------------------- gestures

/** A handle under a finger: its name, the centre of its knob, and where its value sits (the line; a knob may be pushed inside the chart). */
class KnobHit(val name: String, val center: Offset, val origin: Offset = center)

/**
 * Handles on a chart. Only the knob itself reacts: a short touch on it is a tap ([onTap]), a long press picks
 * it up ([onLift], with a vibration) and the following drag moves it ([onDrag] gets the knob position the finger
 * stands for), the release ends it ([onDragEnd]). Touches that start elsewhere, and any movement before the long
 * press, are not consumed at all: the page scrolls.
 */
fun Modifier.knobGestures(
    key: Any?,
    haptic: HapticFeedback,
    hitTest: (Offset) -> KnobHit?,
    onLift: (String) -> Unit,
    onDrag: (String, Offset) -> Unit,
    onDragEnd: () -> Unit,
    onTap: (Offset) -> Unit,
): Modifier = pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val hit = hitTest(down.position) ?: return@awaitEachGesture
        val slop = viewConfiguration.touchSlop
        var tap = false
        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull Unit
                if (change.isConsumed) return@withTimeoutOrNull Unit
                val moved = (change.position - down.position).getDistance() > slop
                if (change.changedToUpIgnoreConsumed()) {
                    tap = !moved
                    return@withTimeoutOrNull Unit
                }
                if (moved) return@withTimeoutOrNull Unit
            }
        }
        if (ended != null) {
            if (tap) onTap(down.position)
            return@awaitEachGesture
        }
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onLift(hit.name)
        val shift = hit.origin - down.position
        drag(down.id) { c ->
            onDrag(hit.name, c.position + shift)
            c.consume()
        }
        onDragEnd()
    }
}

// ---------------------------------------------------------------- popover

private class AnchorAbove(val anchor: IntOffset, val gap: Int, val margin: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val ax = anchorBounds.left + anchor.x
        val ay = anchorBounds.top + anchor.y
        val x = (ax - popupContentSize.width / 2).coerceIn(margin, max(margin, windowSize.width - popupContentSize.width - margin))
        var y = ay - gap - popupContentSize.height
        if (y < 0) y = ay + gap
        return IntOffset(x, y)
    }
}

/** − value + for the handle that was tapped; every step is committed (and can be undone). */
@Composable
fun ParamPopover(state: PageState, area: String) {
    val pop = state.popover ?: return
    if (pop.area != area) return
    val cs = MaterialTheme.colorScheme
    val p = Params.byName.getValue(pop.name)
    val v = state.shown(pop.name)
    val up = state.stepUpValue(pop.name)
    val down = state.stepDownValue(pop.name)
    val gap = with(LocalDensity.current) { 14.dp.roundToPx() }
    val margin = with(LocalDensity.current) { 8.dp.roundToPx() }
    val provider = remember(pop, gap, margin) {
        AnchorAbove(IntOffset(pop.anchor.x.roundToInt(), pop.anchor.y.roundToInt()), gap, margin)
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = { state.popover = null },
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = cs.surfaceContainerHigh,
            shadowElevation = 6.dp,
            tonalElevation = 2.dp,
            border = BorderStroke(1.dp, cs.outlineVariant),
            modifier = Modifier.testTag("popover"),
        ) {
            Column(
                Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(shortLabel(pop.name), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                p.timing?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = cs.tertiary) }
                if (state.pendingLoad(pop.name)) PendingMark()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { state.commit(pop.name, down) }, enabled = down != v) {
                        Icon(Icons.Filled.Remove, contentDescription = "减")
                    }
                    Text(
                        p.format(v),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(min = 88.dp),
                    )
                    IconButton(onClick = { state.commit(pop.name, up) }, enabled = up != v) {
                        Icon(Icons.Filled.Add, contentDescription = "加")
                    }
                }
            }
        }
    }
}

/** The small mark of a parameter that only reached cpfix.conf. */
@Composable
fun PendingMark(modifier: Modifier = Modifier) {
    Text(
        "下次加载生效",
        fontSize = 9.sp,
        maxLines = 1,
        softWrap = false,
        color = MaterialTheme.colorScheme.tertiary,
        modifier = modifier.testTag("pending_mark"),
    )
}

/** A small count on its own (e.g. on a link line next to the switch it belongs to), never over a label. */
@Composable
fun CountBadge(text: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .sizeIn(minWidth = 18.dp, minHeight = 18.dp)
            .background(cs.tertiary, CircleShape)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = cs.onTertiary, maxLines = 1)
    }
}

// ---------------------------------------------------------------- time labels

/** Axis label of a grid line [ago] seconds before now. */
fun tickText(ago: Int): String = when {
    ago == 0 -> "现在"
    ago >= 120 && ago % 60 == 0 -> "−${ago / 60} 分"
    else -> "−$ago s"
}

/** Replay time: how long before the newest sample. */
fun agoText(sec: Double): String {
    val s = sec.roundToInt().coerceAtLeast(0)
    return if (s < 60) "−$s s" else "−${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}
