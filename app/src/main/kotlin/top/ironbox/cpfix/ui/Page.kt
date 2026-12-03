package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import top.ironbox.cpfix.Params

/**
 * One page, four places: top bar (master switch, patch health), power path (hero), cause timeline,
 * charger ⇄ phone. [fullPage]: no scrolling, the column wraps its content (screenshots).
 */
@Composable
fun CpfixPage(state: PageState, fullPage: Boolean = false, autoHideMs: Long = 4000L) {
    val cs = MaterialTheme.colorScheme
    // Surface, not a plain background: it also sets the content colour (onSurface) for the text
    Surface(Modifier.fillMaxSize(), color = cs.surface) {
        Box(Modifier.fillMaxSize()) {
            val column = if (fullPage) {
                Modifier.fillMaxWidth()
            } else {
                Modifier.fillMaxWidth().fillMaxHeight().verticalScroll(rememberScrollState())
            }
            Column(column.testTag("page").background(cs.surface).statusBarsPadding()) {
                TopBar(state)
                PowerPath(state, Modifier.padding(horizontal = 12.dp).testTag("sec_path"))
                Spacer(Modifier.height(6.dp))
                Section(Modifier.testTag("sec_timeline")) { Timeline(state) }
                Spacer(Modifier.height(12.dp))
                Section(Modifier.testTag("sec_pd")) { PdLink(state) }
                Spacer(Modifier.height(24.dp))
                Spacer(Modifier.navigationBarsPadding())
            }
            UndoSnackbar(state, autoHideMs, Modifier.align(Alignment.BottomCenter))
            if (state.sheet) PatchSheet(state)
        }
    }
}

@Composable
private fun TopBar(state: PageState) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val total = state.session.patches.size
    val ok = state.patchesOk
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("cpfix", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        Surface(
            onClick = { state.sheet = true },
            shape = RoundedCornerShape(50),
            color = cs.surfaceContainerHigh,
            modifier = Modifier.testTag("patch_pill"),
        ) {
            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val loaded = state.session.moduleLoaded
                val good = loaded && ok == total
                Icon(
                    if (good) Icons.Filled.CheckCircle else Icons.Filled.Error,
                    contentDescription = null,
                    tint = if (good) id.good else id.critical,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    if (loaded) "$ok/$total" else "未加载",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (loaded) Color.Unspecified else id.critical,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = state.raw("enable") != 0,
            onCheckedChange = { state.commit("enable", if (it) 1 else 0) },
            modifier = Modifier.testTag("enable"),
        )
    }
}

@Composable
private fun Section(modifier: Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier.padding(horizontal = 12.dp).fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Box(Modifier.padding(start = 6.dp, end = 6.dp, top = 12.dp, bottom = 10.dp)) { content() }
    }
}

private class Holder(var change: Change? = null)

/** "<label> → <value> · 撤销" after every committed change; [autoHideMs] 0 keeps it (screenshots). */
@Composable
private fun UndoSnackbar(state: PageState, autoHideMs: Long, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val c = state.snack
    val last = remember { Holder() }
    if (c != null) last.change = c
    LaunchedEffect(c?.id) {
        if (c != null && autoHideMs > 0) {
            delay(autoHideMs)
            if (state.snack?.id == c.id) state.snack = null
        }
    }
    AnimatedVisibility(
        visible = c != null,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
        modifier = modifier,
    ) {
        val shown = last.change ?: return@AnimatedVisibility
        val p = Params.byName.getValue(shown.name)
        Snackbar(
            modifier = Modifier.padding(12.dp).navigationBarsPadding().testTag("snackbar"),
            action = {
                TextButton(
                    onClick = { state.undo() },
                    colors = ButtonDefaults.textButtonColors(contentColor = cs.inversePrimary),
                ) { Text("撤销") }
            },
        ) {
            val note = if (state.pendingLoad(shown.name)) " · 下次加载生效" else ""
            Text("${shortLabel(shown.name)} → ${p.format(shown.new)}$note")
        }
    }
}
