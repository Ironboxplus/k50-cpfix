package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Every parameter once, in Material list rows grouped by what it acts on. Switches and −/+ steppers change the
 * value at once (with the undo bar); the exact value is picked in a dialog with 确定 / 取消, never by a slider
 * inside the scrolling page.
 */
@Composable
fun SettingsSection(state: PageState, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().testTag("settings")) {
        Text("设置", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp))
        Text(
            if (state.enabled) "改动立即保存，可在底部提示里撤销" else "修复已关闭：打开右上角的“修复”开关后才能调整",
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.enabled) cs.onSurfaceVariant else cs.error,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp).testTag("settings_hint"),
        )
        for ((title, names) in Params.groups) {
            Spacer(Modifier.height(14.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = cs.primary,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp).testTag("group_$title"),
            )
            Surface(
                Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = cs.surfaceContainerLow,
            ) {
                Column {
                    names.forEachIndexed { k, name ->
                        if (k > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = cs.outlineVariant.copy(alpha = 0.5f))
                        SettingRow(state, Params.byName.getValue(name))
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingRow(state: PageState, p: Param) {
    val cs = MaterialTheme.colorScheme
    val enabled = state.enabled
    val v = state.shown(p.name)
    val warn = if (p.name == "fcc_cap_ma") fccCapWarning(v) else null
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(shortLabel(p.name), style = MaterialTheme.typography.bodyLarge) },
        supportingContent = {
            Column {
                Text(p.effect, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                if (warn != null) Text(warn, style = MaterialTheme.typography.bodyMedium, color = cs.error)
                val timing = p.timing
                val pending = state.pendingLoad(p.name)
                if (timing != null || pending) {
                    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (timing != null) TimingTag(timing)
                        if (pending) TimingTag("下次加载生效", Modifier.testTag("pending_mark"))
                    }
                }
            }
        },
        trailingContent = {
            if (p.isSwitch) {
                Switch(
                    checked = v != 0,
                    onCheckedChange = { state.commit(p.name, if (it) 1 else 0) },
                    enabled = enabled,
                    modifier = Modifier.testTag("switch_${p.name}"),
                )
            } else {
                Stepper(state, p, enabled)
            }
        },
        modifier = Modifier.alpha(if (enabled) 1f else 0.6f).testTag("row_${p.name}"),
    )
}

/** Small tag for when a change takes effect. */
@Composable
private fun TimingTag(text: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(50), color = cs.tertiaryContainer, modifier = modifier) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Schedule, contentDescription = null, tint = cs.onTertiaryContainer, modifier = Modifier.size(12.dp))
            Spacer(Modifier.width(4.dp))
            Text(text, style = MaterialTheme.typography.labelSmall, color = cs.onTertiaryContainer)
        }
    }
}

/** − value +: every press commits one step; the value opens the exact-value dialog. */
@Composable
private fun Stepper(state: PageState, p: Param, enabled: Boolean) {
    val cs = MaterialTheme.colorScheme
    val v = state.shown(p.name)
    val up = state.stepUpValue(p.name)
    val down = state.stepDownValue(p.name)
    var dialog by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { state.commit(p.name, down) },
            enabled = enabled && down != v,
            modifier = Modifier.size(40.dp).testTag("minus_${p.name}"),
        ) { Icon(Icons.Filled.Remove, contentDescription = "减少${shortLabel(p.name)}") }
        Surface(
            onClick = { dialog = true },
            enabled = enabled,
            shape = RoundedCornerShape(10.dp),
            color = cs.surfaceContainerHigh,
            modifier = Modifier.testTag("value_${p.name}"),
        ) {
            AnimatedContent(
                targetState = p.format(v),
                transitionSpec = { (slideInVertically(tween(160)) { it / 2 } + fadeIn(tween(160))) togetherWith (slideOutVertically(tween(160)) { -it / 2 } + fadeOut(tween(100))) },
                label = "value",
            ) { text ->
                Text(
                    text,
                    style = MaterialTheme.typography.titleSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.widthIn(min = 64.dp, max = 112.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
        }
        IconButton(
            onClick = { state.commit(p.name, up) },
            enabled = enabled && up != v,
            modifier = Modifier.size(40.dp).testTag("plus_${p.name}"),
        ) { Icon(Icons.Filled.Add, contentDescription = "增加${shortLabel(p.name)}") }
    }
    if (dialog) ValueDialog(state, p) { dialog = false }
}

/** The slider lives here, behind 确定 / 取消: nothing changes until 确定. */
@Composable
private fun ValueDialog(state: PageState, p: Param, onClose: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    var pos by remember { mutableFloatStateOf(p.toSlider(state.shown(p.name)).toFloat()) }
    fun value(): Int {
        val raw = p.fromSlider(pos.roundToInt())
        return if (p.name == "batt_temp_lo") minOf(raw, state.raw("batt_temp_hi") - Vendor.BAND_MIN_GAP) else raw
    }
    val steps = ((p.max - p.sliderMin) / p.step - 1).coerceAtLeast(0)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(shortLabel(p.name)) },
        text = {
            Column(Modifier.testTag("value_dialog")) {
                Text(p.effect, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                Text(
                    p.format(value()),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
                Slider(
                    value = pos,
                    onValueChange = { pos = it },
                    valueRange = p.sliderMin.toFloat()..p.max.toFloat(),
                    steps = steps,
                    modifier = Modifier.testTag("dialog_slider").semantics { contentDescription = shortLabel(p.name) },
                )
                if (p.name == "fcc_cap_ma") fccCapWarning(value())?.let { Text(it, color = cs.error, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            TextButton(onClick = { state.commit(p.name, value()); onClose() }, modifier = Modifier.testTag("dialog_ok")) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}
