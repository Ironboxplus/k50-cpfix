package top.ironbox.cpfix.ui

import top.ironbox.cpfix.*

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ln

/** Patch points grouped by vendor module; shade = hit count (log), mismatch = red outline + icon. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PatchSheet(state: PageState) {
    val id = LocalIdentity.current
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selected by remember { mutableStateOf<String?>(null) }
    val maxHits = state.session.patches.maxOfOrNull { it.hits } ?: 0L
    fun shade(hits: Long): Float = if (maxHits <= 0) 0f else (ln(hits + 1.0) / ln(maxHits + 1.0)).toFloat()
    val total = state.session.patches.size
    val allOk = state.patchesOk == total

    ModalBottomSheet(onDismissRequest = { state.sheet = false }, sheetState = sheetState) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("patch_sheet"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (allOk) Icons.Filled.CheckCircle else Icons.Filled.Error,
                    contentDescription = null,
                    tint = if (allOk) id.good else id.critical,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("${state.patchesOk}/$total", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text(state.session.version, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            Spacer(Modifier.height(10.dp))
            // legend: shade = hits
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("命中 0", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                for (k in 0..5) {
                    Box(Modifier.size(width = 16.dp, height = 10.dp).background(lerp(cs.surfaceContainerHighest, cs.primary, k / 5f)))
                }
                Spacer(Modifier.width(6.dp))
                Text("$maxHits", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
            }
            for ((module, list) in state.patchGroups) {
                Text(
                    module,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(top = 14.dp, bottom = 6.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (p in list) {
                        val pid = p.id
                        val hits = p.hits
                        val sh = shade(hits)
                        val ok = state.patchOk(p)
                        val fill = lerp(cs.surfaceContainerHighest, cs.primary, sh)
                        val text = if (sh > 0.55f) cs.onPrimary else cs.onSurface
                        val isSel = selected == pid
                        Box(
                            Modifier
                                .size(40.dp)
                                .background(fill, RoundedCornerShape(8.dp))
                                .then(
                                    when {
                                        !ok -> Modifier.border(BorderStroke(2.dp, id.critical), RoundedCornerShape(8.dp))
                                        isSel -> Modifier.border(BorderStroke(2.dp, cs.onSurface), RoundedCornerShape(8.dp))
                                        else -> Modifier
                                    },
                                )
                                .clickable { selected = if (isSel) null else pid },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(pid, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = text)
                            if (!ok) {
                                Icon(
                                    Icons.Filled.Error, contentDescription = "不符", tint = id.critical,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(2.dp).size(11.dp),
                                )
                            } else if (p.state == "observe") {
                                Icon(
                                    Icons.Filled.Visibility, contentDescription = "只观察", tint = text,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(2.dp).size(10.dp),
                                )
                            }
                        }
                    }
                }
            }
            val sel = selected?.let { s -> state.session.patches.firstOrNull { it.id == s } }
            if (sel != null) {
                Surface(
                    color = cs.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.padding(top = 16.dp),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(
                            "${sel.id} · ${sel.target.substringAfter(':')}",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            "${sel.hits} 次" + if (state.patchOk(sel)) "" else " · ${sel.expected} ≠ ${sel.actual}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state.patchOk(sel)) cs.onSurfaceVariant else id.critical,
                        )
                    }
                }
            }
            LogSection(state.log)
        }
    }
}

/** cpfix.log tail, collapsed until asked for. */
@Composable
private fun LogSection(lines: List<String>) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier
            .padding(top = 18.dp)
            .fillMaxWidth()
            .clickable { open = !open }
            .padding(vertical = 6.dp)
            .testTag("log_header"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("日志", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.weight(1f))
        Icon(
            if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null,
            tint = cs.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
    if (open) {
        Surface(color = cs.surfaceContainerHigh, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Text(
                if (lines.isEmpty()) "无" else lines.joinToString("\n"),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(10.dp).testTag("log_text"),
            )
        }
    }
}
