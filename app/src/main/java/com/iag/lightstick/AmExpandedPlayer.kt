package com.iag.lightstick

import dev.amenhancer.glass.LiquidMotion

import android.media.AudioManager
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.VolumeDown
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.OndemandVideo
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop

@Composable
private fun PlayerTransport(forward: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(68.dp, 61.dp).clip(CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        GlassGlyph(ImageVector.vectorResource(if (forward) R.drawable.am_player_next else R.drawable.am_player_previous),
            if (forward) "前进15秒" else "后退15秒", Modifier.size(46.dp, 39.dp), LocalAmColors.current.ink)
    }
}

@Composable
private fun PlayerFootAction(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.semantics { contentDescription = description }.size(48.dp).clip(CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        GlassGlyph(icon, null, Modifier.size(26.dp), LocalAmColors.current.ink)
    }
}

private fun amTrackTime(timeMs: Long): String {
    val total = (timeMs.coerceAtLeast(0L) / 1000L)
    val minutes = total / 60L
    val seconds = total % 60L
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}

@Composable
internal fun AmExpandedPlayer(projectName: String, field: Brush, motion: AmPlayerMotionState,
    project: LightingArrangement, position: () -> Long, playing: Boolean,
    onSeek: (Long) -> Unit,
    onToggle: () -> Unit, onStop: () -> Unit, onOpenVideo: () -> Unit, onDismiss: () -> Unit) {
    val colors = LocalAmColors.current
    var showTimeline by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    var showVolume by remember { mutableStateOf(false) }
    BackHandler(showActions || showTimeline || showVolume) {
        if (showVolume) showVolume = false else if (showActions) showActions = false else showTimeline = false
    }
    val dragModifier = Modifier.draggable(
        state = rememberDraggableState(motion::dragBy),
        orientation = Orientation.Vertical,
        onDragStarted = { motion.beginDrag() },
        onDragStopped = { velocity -> motion.endDrag(velocity, fromMini = false, onDismiss = onDismiss) },
    )
    val density = LocalDensity.current
    val backdrop = rememberCanvasBackdrop { drawRect(field) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cover = PlayerMotion.cover(maxWidth.value, maxHeight.value, density.fontScale).dp
        val compactViewport = maxHeight < 600.dp || density.fontScale > 1.3f
        val viewportScroll = rememberScrollState()
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().graphicsLayer {
                alpha = PlayerMotion.controlsAlpha(motion.progress)
            }
                .then(if (compactViewport) Modifier.verticalScroll(viewportScroll) else Modifier),
        ) {
            Column(Modifier.fillMaxWidth().then(dragModifier)) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).size(56.dp, 48.dp)
                        .clickable(role = Role.Button, onClickLabel = "收起播放器", onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(34.dp, 4.dp).clip(CircleShape).background(colors.tertiary))
                }
                Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp), contentAlignment = Alignment.Center) {
                    AmPlayerArtwork(Modifier.size(cover).onPlayerBounds {
                        motion.fullElements = motion.fullElements.copy(artwork = it)
                    }.graphicsLayer {
                        alpha = if (motion.isShared(motion.sourceElements.artwork, motion.fullElements.artwork)) 0f else 1f
                    }.clip(RoundedCornerShape(10.dp)))
                }
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AmPlayerTitle(projectName, 20f, 24f, Modifier.weight(1f).onPlayerBounds {
                        motion.fullElements = motion.fullElements.copy(title = it)
                    }.graphicsLayer {
                        alpha = if (motion.isShared(motion.sourceElements.title, motion.fullElements.title)) 0f else 1f
                    })
                    Box(Modifier.size(48.dp).clip(CircleShape).clickable { showActions = true }, contentAlignment = Alignment.Center) {
                        GlassGlyph(ImageVector.vectorResource(R.drawable.am_player_more), "更多播放选项", Modifier.size(28.dp), colors.ink)
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            PlayerProgress(position, project.durationMs, onSeek)
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                PlayerTransport(forward = false) { onSeek((position() - 15_000L).coerceAtLeast(0L)) }
                Spacer(Modifier.width(40.dp))
                Box(
                    Modifier.size(66.dp).clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onToggle)
                        .semantics { contentDescription = if (playing) "暂停" else "播放" },
                    contentAlignment = Alignment.Center,
                ) {
                    AmPlaybackGlyph(playing, Modifier.size(43.dp).onPlayerBounds {
                        motion.fullElements = motion.fullElements.copy(toggle = it)
                    }.graphicsLayer {
                        alpha = if (motion.isShared(motion.sourceElements.toggle, motion.fullElements.toggle)) 0f else 1f
                    })
                }
                Spacer(Modifier.width(40.dp))
                PlayerTransport(forward = true) { onSeek((position() + 15_000L).coerceAtMost(project.durationMs)) }
            }
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 32.dp).padding(top = 18.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerFootAction(Icons.Outlined.OndemandVideo, "打开关联视频", onOpenVideo)
                PlayerFootAction(Icons.Outlined.PowerSettingsNew, "停止并收起", onStop)
                PlayerFootAction(Icons.AutoMirrored.Outlined.QueueMusic, "灯光时间轴") { showTimeline = !showTimeline }
            }
            AnimatedVisibility(showTimeline, enter = fadeIn(LiquidMotion.enter()), exit = fadeOut(LiquidMotion.exit())) {
                PlayerTimeline(project, position, onSeek)
            }
            Spacer(Modifier.height(12.dp))
        }
        AmActionSheet(backdrop, showActions, actions = listOf(
            AmAction("媒体音量") { showActions = false; showVolume = true },
            AmAction("打开关联视频") { showActions = false; onOpenVideo() },
            AmAction("停止并收起", destructive = true) { showActions = false; onStop() },
        ), onDismiss = { showActions = false })
        AnimatedVisibility(showVolume, enter = fadeIn(LiquidMotion.enter()), exit = fadeOut(LiquidMotion.exit()), modifier = Modifier.align(Alignment.BottomCenter)) {
            ReadableGlass(backdrop, Modifier.navigationBarsPadding().padding(12.dp).fillMaxWidth()) {
                Column(Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlassLabel("媒体音量", Modifier.weight(1f), color = LocalAmColors.current.ink)
                        Box(Modifier.size(44.dp).clip(CircleShape).clickable { showVolume = false }, contentAlignment = Alignment.Center) {
                            GlassGlyph(Icons.Outlined.Close, "关闭", Modifier.size(22.dp), LocalAmColors.current.ink)
                        }
                    }
                    PlayerVolume(LocalAmColors.current.ink)
                }
            }
        }
    }
}

@Composable
private fun PlayerProgress(position: () -> Long, duration: Long, onSeek: (Long) -> Unit) {
    val value = position()
    val colors = LocalAmColors.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp)) {
        AmScrubber(value, duration, onSeek, Modifier.fillMaxWidth(),
            colors.ink, trackTint = colors.ink.copy(alpha = 0.16f), showThumb = false)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth()) {
            GlassLabel(amTrackTime(value), Modifier.weight(1f), size = 12, color = colors.secondary)
            GlassLabel("−${amTrackTime(duration - value)}", size = 12, color = colors.secondary)
        }
    }
}

@Composable
private fun PlayerVolume(tint: Color) {
    val context = LocalContext.current
    val audio = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxVolume = remember(audio) { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var volume by remember(audio) { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    DisposableEffect(context, audio) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC) }
        }
        context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        GlassGlyph(Icons.AutoMirrored.Outlined.VolumeDown, "音量", Modifier.size(18.dp), tint.copy(alpha = 0.65f))
        AmSlider(volume, 0..maxVolume, { next ->
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
            volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        }, Modifier.weight(1f).padding(horizontal = 13.dp), tint.copy(alpha = 0.8f), description = "媒体音量")
        GlassGlyph(Icons.AutoMirrored.Outlined.VolumeUp, null, Modifier.size(21.dp), tint.copy(alpha = 0.65f))
    }
}

@Composable
private fun PlayerTimeline(project: LightingArrangement, position: () -> Long, onSeek: (Long) -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(12.dp))
        .background(LocalAmColors.current.ink.copy(alpha = 0.06f)).padding(10.dp)) {
        AmTimeline(project, position(), onSeek)
    }
}
