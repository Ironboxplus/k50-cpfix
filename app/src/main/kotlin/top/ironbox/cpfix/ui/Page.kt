package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Power
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * One page: top bar (patch health, master switch), what the charge is doing now, the power path,
 * the last minutes (events, three charts, time slider), charger and phone, the settings.
 * [fullPage]: no scrolling, the column wraps its content (screenshots).
 */
@Composable
fun CpfixPage(state: PageState, fullPage: Boolean = false, autoHideMs: Long = 4000L) {
    val cs = MaterialTheme.colorScheme
    // Surface, not a plain background: it also sets the content colour (onSurface) for the text
    Surface(Modifier.fillMaxSize(), color = cs.surface) {
        Box(Modifier.fillMaxSize()) {
            val outer = if (fullPage) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
            Column(outer.testTag("page").background(cs.surface).statusBarsPadding()) {
                TopBar(state)
                if (!state.session.moduleLoaded) NotLoadedNotice()
                // the way back is always in view, whatever the page is scrolled to
                if (state.cursor != null) {
                    LookBanner(state, Modifier.padding(bottom = 6.dp))
                }
                val body = if (fullPage) Modifier else Modifier.weight(1f).verticalScroll(rememberScrollState()).testTag("scroll")
                Column(body) {
                    StatusHeadline(state)
                    PowerPath(state, Modifier.padding(horizontal = 12.dp).testTag("sec_path"))
                    Spacer(Modifier.height(6.dp))
                    Section(Modifier.testTag("sec_timeline")) {
                        Column {
                            Text(
                                windowName(state.winEnd - state.winStart),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 6.dp),
                            )
                            EventChips(state)
                            Spacer(Modifier.height(10.dp))
                            Timeline(state)
                            Spacer(Modifier.height(2.dp))
                            TimeSlider(state)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Section(Modifier.testTag("sec_pd")) { PdLink(state) }
                    Spacer(Modifier.height(20.dp))
                    SettingsSection(state)
                    Spacer(Modifier.height(32.dp))
                    Spacer(Modifier.navigationBarsPadding())
                }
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
        state.onToggleNotify?.let { toggleNotify ->
            Surface(
                onClick = toggleNotify,
                shape = RoundedCornerShape(50),
                color = if (state.notifyEnabled) id.good.copy(alpha = 0.14f) else cs.surfaceContainerHigh,
                modifier = Modifier.testTag("notify_pill").semantics {
                    contentDescription = if (state.notifyEnabled) "关闭通知栏实时功率" else "开启通知栏实时功率"
                },
            ) {
                Row(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (state.notifyEnabled) Icons.Filled.NotificationsActive else Icons.Outlined.NotificationsOff,
                        contentDescription = null,
                        tint = if (state.notifyEnabled) id.good else cs.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
        }
        Surface(
            onClick = { state.sheet = true },
            shape = RoundedCornerShape(50),
            color = cs.surfaceContainerHigh,
            modifier = Modifier.testTag("patch_pill").semantics { contentDescription = "查看修复是否全部就位" },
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
        Spacer(Modifier.width(14.dp))
        Text("修复", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = state.raw("enable") != 0,
            onCheckedChange = { state.commit("enable", if (it) 1 else 0) },
            modifier = Modifier.testTag("enable").semantics { contentDescription = "修复开关" },
        )
    }
}

/** The module is not loaded: the page shows the saved values, changes apply at the next load. */
@Composable
private fun NotLoadedNotice() {
    val cs = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("not_loaded"),
        shape = RoundedCornerShape(16.dp),
        color = cs.errorContainer,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, contentDescription = null, tint = cs.onErrorContainer, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text("修复模块没有加载。图表是空的，改动会保存，下次加载时生效。", style = MaterialTheme.typography.bodyMedium, color = cs.onErrorContainer)
        }
    }
}

/** What the charge is doing now and why, as one sentence with the key numbers. */
@Composable
fun StatusHeadline(state: PageState, modifier: Modifier = Modifier) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val i = state.shownIndex
    val s = state.view[i]
    val pumps = state.pumpsOn[i]
    val limit = state.limitAt(i, state.relaxStates(), state.fvTarget(), state.predictedExit())
    val exitV = if (pumps) null else state.tuneIndexAtOrBefore(i)?.let { j -> state.recent(j) { it.vbatMv } }
    val h = headline(s, state.recent(i) { it.ibatMa }, pumps, limit, state.highSoc(), exitV)
    val (icon, tint, bg) = when (h.tone) {
        Tone.GOOD -> Triple(Icons.Filled.Bolt, id.good, id.good.copy(alpha = 0.16f))
        Tone.WARN -> Triple(h.limit?.let(::limitIcon) ?: Icons.Filled.Warning, id.onWarn, id.warn)
        Tone.CRITICAL -> Triple(limitIcon(Limit.PD_RESET), id.onCritical, id.critical)
        Tone.IDLE -> Triple(
            if ((s.online ?: 1) == 0) Icons.Filled.PowerOff else Icons.Filled.Power,
            cs.onSurfaceVariant, cs.surfaceContainerHigh,
        )
    }
    val bgNow = animateColorAsState(bg, label = "headBg").value
    val tintNow = animateColorAsState(tint, label = "headTint").value
    Row(
        modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).testTag("headline"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(bgNow, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = tintNow, modifier = Modifier.size(24.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(h.text, style = MaterialTheme.typography.titleMedium)
            h.detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant) }
        }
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

/** Full-screen message: icon, title, one line of help; [loading] shows progress instead of the icon. */
@Composable
fun StatusMessage(title: String, body: String, icon: ImageVector? = null, loading: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = cs.surface) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().padding(32.dp).testTag("status_message"),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (loading) {
                CircularProgressIndicator()
            } else if (icon != null) {
                Icon(icon, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(48.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

/** The messages before the page exists: waiting for root, no root, reading. */
@Composable
fun NoRootMessage() = StatusMessage(
    "需要 root 权限",
    "请在 KernelSU 管理器里给 cpfix 授予超级用户权限，然后重新打开应用。",
    icon = Icons.Filled.Lock,
)

private class Holder(var change: Change? = null)

/** "<name> → <value> · <when it takes effect> · 撤销" after every committed change; [autoHideMs] 0 keeps it (screenshots). */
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
            val text = listOfNotNull(
                "${shortLabel(shown.name)} → ${p.format(shown.new)}",
                p.timing,
                "下次加载生效".takeIf { state.pendingLoad(shown.name) },
            ).joinToString(" · ")
            Text(text)
        }
    }
}
