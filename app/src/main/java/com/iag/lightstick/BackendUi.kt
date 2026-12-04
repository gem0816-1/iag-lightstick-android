package com.iag.lightstick

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import java.text.DateFormat
import java.util.Date

@Composable
internal fun CloudAction(label: String, enabled: Boolean, action: () -> Unit) {
    val colors = LocalAmColors.current
    BasicText(label, Modifier.fillMaxWidth().padding(vertical = 4.dp).heightIn(min = 48.dp)
        .clip(RoundedCornerShape(20.dp)).background(colors.fill.copy(alpha = 0.72f))
        .clickable(enabled = enabled, role = Role.Button, onClick = action).padding(13.dp),
        style = TextStyle(color = colors.ink.copy(alpha = if (enabled) 1f else 0.4f), fontSize = 16.sp))
}

@Composable
internal fun CloudArrangementPanel(
    backdrop: Backdrop,
    visible: Boolean,
    busy: Boolean,
    status: String,
    projects: List<CloudArrangement>,
    onRefresh: () -> Unit,
    onDownload: (CloudArrangement) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val colors = LocalAmColors.current
    val dates = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    AmMessageOverlay(visible, onDismiss, dismissEnabled = !busy) {
        AmMessageSurface(backdrop, "云端工程", Modifier.amMessageBounds()) {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 540.dp),
                contentPadding = PaddingValues(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    BasicText("云端工程", style = TextStyle(color = colors.ink, fontSize = 22.sp))
                    CloudAction("刷新", !busy, onRefresh)
                    if (status.isNotBlank()) {
                        BasicText(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = TextStyle(color = colors.ink, fontSize = 14.sp))
                    }
                }
                items(projects, key = CloudArrangement::id) { project ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(14.dp))
                            .background(colors.fill.copy(alpha = 0.72f))
                            .clickable(enabled = !busy, role = Role.Button, onClickLabel = "下载") { onDownload(project) }
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            BasicText(project.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = colors.ink, fontSize = 16.sp))
                            BasicText(dates.format(Date(project.createdAtMs)),
                                style = TextStyle(color = colors.ink, fontSize = 12.sp))
                        }
                        BasicText("下载", style = TextStyle(color = colors.ink, fontSize = 14.sp))
                    }
                }
                item {
                    CloudAction("关闭", !busy, onDismiss)
                }
            }
        }
    }
}
