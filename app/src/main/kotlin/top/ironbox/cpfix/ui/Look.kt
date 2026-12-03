package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** "最近 10 分钟": the length of the time axis. */
fun windowName(sec: Double): String =
    if (sec >= 90) "最近 ${(sec / 60).roundToInt()} 分钟" else "最近 ${sec.roundToInt().coerceAtLeast(1)} 秒"

/**
 * Events of the window as chips (newest first, scrolls sideways): time, what, why. A tap shows that moment.
 * Without events the row says so.
 */
@Composable
fun EventChips(state: PageState, modifier: Modifier = Modifier) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val chips = state.chips()
    if (chips.isEmpty()) {
        Text(
            windowName(state.winEnd - state.winStart) + "没有事件",
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            modifier = modifier.padding(horizontal = 12.dp).height(32.dp).testTag("no_events"),
        )
        return
    }
    Row(
        modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp).testTag("event_chips"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (c in chips) {
            FilterChip(
                selected = state.lookEvent == c,
                onClick = { state.lookAt(c) },
                label = { Text(state.clockText(c.t) + "  " + c.text, maxLines = 1) },
                leadingIcon = if (c.critical) {
                    { Icon(Icons.Filled.Error, contentDescription = "掉快充", tint = id.critical, modifier = Modifier.size(18.dp)) }
                } else null,
                modifier = Modifier.testTag("chip"),
            )
        }
    }
}

/** The time slider: left end = the start of the window, right end = now (live). */
@Composable
fun TimeSlider(state: PageState, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(windowWords(state.winEnd - state.winStart), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        Slider(
            value = state.sliderPos,
            onValueChange = {
                state.scrubbing = true
                state.slideTo(it)
            },
            onValueChangeFinished = { state.scrubbing = false },
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp).testTag("time_slider").semantics { contentDescription = "查看过去的某一刻" },
        )
        Text(
            "现在",
            style = MaterialTheme.typography.labelMedium,
            color = if (state.cursor == null) cs.primary else cs.onSurfaceVariant,
        )
    }
}

/** While looking back: which moment, and the way back. */
@Composable
fun LookBanner(state: PageState, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val ev = state.lookEvent
    Surface(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("look_banner"),
        shape = RoundedCornerShape(16.dp),
        color = cs.tertiaryContainer,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.History, contentDescription = null, tint = cs.onTertiaryContainer, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text("正在看 ${agoWords(state.agoS)}", style = MaterialTheme.typography.bodyMedium, color = cs.onTertiaryContainer)
                if (ev != null) {
                    Text(
                        "${state.clockText(ev.t)} ${ev.text}",
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.onTertiaryContainer,
                    )
                }
            }
            TextButton(onClick = { state.goLive() }, modifier = Modifier.testTag("go_live")) { Text("回到实时") }
        }
    }
}
