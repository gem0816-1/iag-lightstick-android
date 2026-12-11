package com.iag.lightstick

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.amenhancer.glass.LiquidMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class PlayerElements(
    val artwork: Rect = Rect.Zero,
    val title: Rect = Rect.Zero,
    val toggle: Rect = Rect.Zero,
)

internal fun Modifier.onPlayerBounds(onBounds: (Rect) -> Unit): Modifier = onGloballyPositioned {
    // Placeholders keep their full layout bounds even while the container clips their drawing.
    onBounds(Rect(it.positionInRoot(), Size(it.size.width.toFloat(), it.size.height.toFloat())))
}

@Stable
internal class AmPlayerMotionState(
    private val scope: CoroutineScope,
    private val density: Float,
    private val fallbackTravel: Float,
) {
    var progress by mutableFloatStateOf(0f)
        private set
    var miniBounds by mutableStateOf(Rect.Zero)
    var miniElements by mutableStateOf(PlayerElements())
    var fullElements by mutableStateOf(PlayerElements())
    var source by mutableStateOf(Rect.Zero)
        private set
    var sourceElements by mutableStateOf(PlayerElements())
        private set

    private var settleJob: Job? = null
    private var springVelocity = 0f
    private var releaseVelocity: Float? = null
    private var dragging = false

    private val travel get() = source.top.takeIf { it > 0f } ?: fallbackTravel
    val offset get() = PlayerMotion.sheetOffset(progress, travel)

    fun isShared(mini: Rect, full: Rect): Boolean =
        progress > 0f && progress < 1f && !mini.isEmpty && !full.isEmpty

    private fun captureMini() {
        source = miniBounds
        sourceElements = miniElements
    }

    fun setExpanded(expanded: Boolean) {
        if (expanded && dragging) return
        if ((expanded && progress == 0f) || (!expanded && progress == 1f)) captureMini()
        val velocity = releaseVelocity ?: springVelocity
        releaseVelocity = null
        settle(if (expanded) 1f else 0f, velocity)
    }

    fun beginDrag() {
        if (progress == 0f || progress == 1f) captureMini()
        settleJob?.cancel()
        springVelocity = 0f
        dragging = true
    }

    fun dragBy(delta: Float) {
        if (dragging) progress = PlayerMotion.dragProgress(progress, delta, travel)
    }

    fun endDrag(velocity: Float, fromMini: Boolean, onDismiss: () -> Unit) {
        if (!dragging) return
        dragging = false
        val normalized = if (travel > 0f && velocity.isFinite()) -velocity / travel else 0f
        val expand = if (fromMini) {
            PlayerMotion.shouldDismiss(travel * progress, -velocity, density)
        } else {
            !PlayerMotion.shouldDismiss(offset, velocity, density)
        }
        if (expand) {
            settle(1f, normalized)
        } else {
            releaseVelocity = normalized
            onDismiss()
        }
    }

    private fun settle(target: Float, initialVelocity: Float) {
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(progress, target, initialVelocity = initialVelocity, animationSpec = LiquidMotion.panel(0.0005f)) { value, speed ->
                progress = PlayerMotion.progress(value)
                springVelocity = speed
            }
            progress = target
            springVelocity = 0f
        }
    }
}

@Composable
internal fun rememberAmPlayerMotion(): AmPlayerMotionState {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val height = LocalWindowInfo.current.containerSize.height
    return remember(scope, density, height) { AmPlayerMotionState(scope, density, height.toFloat()) }
}

@Composable
internal fun AmPlayerTitle(title: String, size: Float, lineHeight: Float, modifier: Modifier = Modifier) {
    BasicText(
        text = title,
        modifier = modifier,
        style = TextStyle(fontSize = size.sp, lineHeight = lineHeight.sp,
            fontWeight = FontWeight.Medium, color = LocalAmColors.current.ink),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
internal fun AmPlayerSheet(
    visible: Boolean,
    motion: AmPlayerMotionState,
    title: String,
    playing: Boolean,
    content: @Composable (Brush) -> Unit,
) {
    LaunchedEffect(visible, motion) { motion.setExpanded(visible) }
    val present by remember(visible, motion) { derivedStateOf { visible || motion.progress > 0f } }
    if (!present) return

    val colors = LocalAmColors.current
    val field = remember(colors) {
        val top = if (colors.dark) Color(0xFF252832) else Color(0xFFF5F7FA)
        val bottom = if (colors.dark) Color(0xFF13151B) else Color(0xFFE4E9F0)
        Brush.verticalGradient(listOf(top, bottom))
    }
    Box(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        Box(Modifier.fillMaxSize().drawBehind {
            drawRect(Color.Black, alpha = motion.progress * 0.18f)
        }.pointerInput(Unit) {
            awaitEachGesture {
                do {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        })

        Box(Modifier.fillMaxSize().graphicsLayer {
            val p = motion.progress
            clip = p < 1f
            if (clip) {
                val mini = motion.source
                val frame = PlayerMotion.frame(p, size.width, size.height, mini.left, mini.top, mini.width, mini.height)
                shape = object : Shape {
                    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                        val bounds = Rect(frame.x, frame.y, frame.x + size.width * frame.scaleX, frame.y + size.height * frame.scaleY)
                        return Outline.Rounded(RoundRect(bounds, CornerRadius(frame.corner)))
                    }
                }
            }
        }.drawBehind {
            drawRect(field, alpha = 1f - PlayerMotion.miniAlpha(motion.progress))
        }) { content(field) }

        SharedPlayerElements(motion, title, playing)
    }
}

@Composable
private fun SharedPlayerElements(motion: AmPlayerMotionState, title: String, playing: Boolean) {
    val start = motion.sourceElements
    val end = motion.fullElements
    val density = LocalDensity.current
    val artworkShared by remember(motion, start, end) {
        derivedStateOf { motion.isShared(start.artwork, end.artwork) }
    }
    val toggleShared by remember(motion, start, end) {
        derivedStateOf { motion.isShared(start.toggle, end.toggle) }
    }
    val titleShared by remember(motion, start, end) {
        derivedStateOf { motion.isShared(start.title, end.title) }
    }
    if (artworkShared) {
        AmPlayerArtwork(Modifier.sharedPlayerLayer(motion, start.artwork, end.artwork, clipArtwork = true))
    }
    if (toggleShared) {
        AmPlaybackGlyph(playing, Modifier.sharedPlayerLayer(motion, start.toggle, end.toggle))
    }
    if (titleShared) {
        val p = motion.progress
        val titleBox = lerp(start.title, end.title, p)
        val miniScale = density.fontScale.coerceAtMost(1.5f) / density.fontScale
        val size = 13f * miniScale * (1f - p) + 20f * p
        val lineHeight = 14f * miniScale * (1f - p) + 24f * p
        AmPlayerTitle(title, size, lineHeight, Modifier
            .absoluteOffset { IntOffset(titleBox.left.roundToInt(), titleBox.top.roundToInt()) }
            .width(with(density) { titleBox.width.toDp() })
            .clearAndSetSemantics { hideFromAccessibility() })
    }
}

@Composable
private fun Modifier.sharedPlayerLayer(motion: AmPlayerMotionState, start: Rect, end: Rect, clipArtwork: Boolean = false): Modifier {
    val density = LocalDensity.current
    return size(with(density) { end.width.toDp() }, with(density) { end.height.toDp() }).graphicsLayer {
        val p = motion.progress
        val frame = PlayerMotion.artwork(p, start.left, start.top, start.width, start.height,
            end.left, end.top, end.width, end.height, targetScale = 1f)
        transformOrigin = TransformOrigin(0f, 0f)
        translationX = frame.x
        translationY = frame.y
        scaleX = frame.scaleX
        scaleY = frame.scaleY
        if (clipArtwork) {
            val radius = (5f + 5f * p) / frame.scaleX.coerceAtLeast(0.01f)
            shape = androidx.compose.foundation.shape.RoundedCornerShape(radius.dp)
            clip = true
        }
    }
}
