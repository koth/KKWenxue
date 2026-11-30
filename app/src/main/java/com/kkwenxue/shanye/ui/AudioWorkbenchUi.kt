package com.kkwenxue.shanye.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow

internal enum class AudioWorkbenchMode {
    PLAYBACK,
    LOCAL_REALTIME,
    SERVER
}

internal val WorkbenchWhite = Color(0xFFF4F1E8)
internal val WorkbenchMuted = WorkbenchWhite.copy(alpha = .68f)
internal val WorkbenchAccent = Color(0xFFE2AD91)
internal val WorkbenchPanel = NightPanel

/**
 * The one navigation shell shared by imported audio, local realtime TTS and
 * server synthesis.  The content below the shell can differ, but entering,
 * switching and leaving the three paths is always identical.
 */
@Composable
internal fun AudioWorkbenchHeader(
    title: String,
    subtitle: String?,
    mode: AudioWorkbenchMode,
    onModeSelected: (AudioWorkbenchMode) -> Unit,
    onClose: () -> Unit,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WorkbenchIcon("收起听书工作台", onClose)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(title, fontFamily = Serif, fontSize = 17.sp, fontWeight = FontWeight.Medium,
                    color = WorkbenchWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
                subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(it, Modifier.padding(top = 3.dp), fontSize = 10.sp, color = WorkbenchMuted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            trailing()
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
                .clip(RoundedCornerShape(15.dp)).background(WorkbenchWhite.copy(alpha = .055f)).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AudioWorkbenchMode.entries.forEach { item ->
                val selected = item == mode
                Box(
                    Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(11.dp))
                        .background(if (selected) WorkbenchWhite.copy(alpha = .12f) else Color.Transparent)
                        .clickable { onModeSelected(item) }
                        .semantics { contentDescription = "播放来源：${item.label()}" },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        item.label(),
                        color = if (selected) WorkbenchAccent else WorkbenchMuted,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

private fun AudioWorkbenchMode.label(): String = when (this) {
    AudioWorkbenchMode.PLAYBACK -> "已有音频"
    AudioWorkbenchMode.LOCAL_REALTIME -> "本地实时"
    AudioWorkbenchMode.SERVER -> "服务器合成"
}

/** One compact reader bar shared by imported playback and local realtime TTS. */
@Composable
internal fun ReaderAudioMiniBar(
    colors: ReaderColors,
    title: String,
    detail: String,
    currentText: String?,
    isPlaying: Boolean,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(colors.panel)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconAction(if (isPlaying) "pause" else "play", if (isPlaying) "暂停听书" else "继续听书", Accent, onToggle)
        Column(Modifier.weight(1f).clickable(onClick = onOpen).padding(horizontal = 5.dp)) {
            Text(title, fontSize = 10.sp, color = Accent, maxLines = 1)
            Text(detail, Modifier.padding(top = 2.dp), fontSize = 11.sp, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            currentText?.trim()?.takeIf { it.isNotBlank() }?.let {
                Text(it, Modifier.padding(top = 2.dp), fontFamily = Serif, fontSize = 13.sp, color = colors.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconAction("close", "退出听书", colors.muted, onClose)
    }
}

@Composable
private fun WorkbenchIcon(label: String, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Box(
        Modifier.size(44.dp)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Glyph("collapse", WorkbenchWhite, size = 26.dp)
    }
}
