package dev.amenhancer.glass

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import kotlin.math.abs
import kotlin.math.roundToInt

@Immutable
data class OpticalGlassSprings(
    val positionDamping: Float = 0.81f,
    val positionStiffness: Float = 320f,
    val pressDamping: Float = 0.72f,
    val pressStiffness: Float = 480f,
) {
    init {
        require(positionDamping.isFinite() && positionDamping > 0f)
        require(positionStiffness.isFinite() && positionStiffness > 0f)
        require(pressDamping.isFinite() && pressDamping > 0f)
        require(pressStiffness.isFinite() && pressStiffness > 0f)
    }
}

private val SelectorInset = 8.dp
private val CompanionReserve = 54.dp

/** A single optical thumb over real selectable tabs. Selection commits on tap or successful drag. */
@Composable
fun OpticalGlassSelector(
    backdrop: Backdrop,
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    tone: Color,
    foreground: Color,
    modifier: Modifier = Modifier,
    style: OpticalGlassStyle = OpticalGlassStyle(),
    springs: OpticalGlassSprings = OpticalGlassSprings(),
    showCompanion: Boolean = false,
) {
    if (labels.isEmpty()) return
    val last = labels.lastIndex
    val selected = selectedIndex.coerceIn(0, last)
    val select by rememberUpdatedState(onSelect)
    val ltr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val motionEnabled = rememberNavigationMotionEnabled()

    val travel = remember(last) { Animatable(selected.toFloat(), visibilityThreshold = 0.002f) }
    var transient by remember(last) { mutableStateOf<Float?>(null) }
    var dragging by remember(last) { mutableStateOf(false) }
    var pressed by remember(last) { mutableStateOf(false) }
    var contact by remember(last) { mutableStateOf(Offset.Zero) }
    var speed by remember(last) { mutableFloatStateOf(0f) }
    var releaseVelocity by remember(last) { mutableFloatStateOf(0f) }
    var release by remember(last) { mutableIntStateOf(0) }

    val pressure = animateFloatAsState(
        if (pressed && motionEnabled) 1f else 0f,
        spring(springs.pressDamping, springs.pressStiffness, 0.002f),
        label = "opticalGlassPress",
    )

    LaunchedEffect(selected, dragging, release, motionEnabled, springs) {
        if (dragging) return@LaunchedEffect
        transient?.let {
            travel.snapTo(it)
            transient = null
        }
        val velocity = releaseVelocity
        releaseVelocity = 0f
        if (motionEnabled) {
            travel.animateTo(
                selected.toFloat(),
                spring(springs.positionDamping, springs.positionStiffness, 0.002f),
                initialVelocity = velocity,
            )
        } else {
            travel.snapTo(selected.toFloat())
        }
    }

    val endInset = if (showCompanion) CompanionReserve else SelectorInset
    Box(modifier.fillMaxWidth().heightIn(min = 72.dp).pointerInput(labels.size, ltr, showCompanion) {
        awaitEachGesture {
            // Wait through the same down event as the tab's own click handler.
            val down = awaitFirstDown(requireUnconsumed = false)
            val track = SelectorTrack(size.width.toFloat(), this, labels.size, ltr, showCompanion)
            if (!track.contains(down.position.x)) return@awaitEachGesture
            val tracker = VelocityTracker()
            tracker.addPosition(down.uptimeMillis, down.position)
            contact = down.position
            speed = 0f
            pressed = true
            var started = false
            try {
                val first = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                    ?: return@awaitEachGesture
                started = true
                dragging = true
                fun follow(change: PointerInputChange) {
                    val elapsed = (change.uptimeMillis - change.previousUptimeMillis).coerceAtLeast(1L)
                    val velocity = (change.position.x - change.previousPosition.x) * 1000f / elapsed.toFloat()
                    val normalized = (velocity / 1450.dp.toPx()).coerceIn(-1f, 1f)
                    speed = 0.55f * speed + 0.45f * normalized
                    contact = change.position
                    transient = track.index(change.position.x)
                    tracker.addPosition(change.uptimeMillis, change.position)
                }
                follow(first)
                if (horizontalDrag(first.id) { change ->
                        follow(change)
                        change.consume()
                    }) {
                    val upAt = currentEvent.changes.firstOrNull { it.id == first.id }
                    if (upAt != null) tracker.addPosition(upAt.uptimeMillis, upAt.position)
                    val velocity = tracker.calculateVelocity().x
                    releaseVelocity = (track.direction * velocity / track.cell).coerceIn(-5f, 5f)
                    select(requireNotNull(transient).roundToInt().coerceIn(0, last))
                }
            } finally {
                pressed = false
                if (started) {
                    dragging = false
                    release++
                }
            }
        }
    }) {
        OpticalGlassSurface(backdrop, tone, Modifier.matchParentSize(), style) {
            val track = SelectorTrack(size.width, this, labels.size, ltr, showCompanion)
            val position = transient ?: if (motionEnabled) travel.value else selected.toFloat()
            val press = if (motionEnabled) pressure.value.coerceIn(-0.1f, 1.08f) else 0f
            val motion = if (motionEnabled) speed * press.coerceAtLeast(0f) else 0f
            track.frame(size, position, press, motion, contact)
        }

        Row(
            Modifier.align(Alignment.Center).fillMaxWidth()
                .padding(start = SelectorInset, end = endInset).selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            labels.forEachIndexed { index, label ->
                Box(
                    Modifier.weight(1f).heightIn(min = 48.dp).selectable(
                        selected = index == selected,
                        interactionSource = null,
                        indication = null,
                        role = Role.Tab,
                        onClick = { select(index) },
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        label,
                        style = TextStyle(color = foreground, fontSize = 14.sp,
                            fontWeight = if (index == selected) FontWeight.Bold else FontWeight.Medium),
                    )
                }
            }
        }
    }
}

internal class SelectorTrack(
    private val width: Float,
    private val density: Density,
    private val count: Int,
    ltr: Boolean,
    private val showCompanion: Boolean,
) {
    private val start = with(density) { SelectorInset.toPx() }
    private val end = width - with(density) { (if (showCompanion) CompanionReserve else SelectorInset).toPx() }
    val cell = ((end - start) / count).coerceAtLeast(1f)
    val direction = if (ltr) 1f else -1f

    private fun mirror(x: Float): Float = if (direction > 0f) x else width - x

    fun contains(x: Float): Boolean = mirror(x) in start..end

    fun index(x: Float): Float = ((mirror(x) - start) / cell - 0.5f).coerceIn(0f, (count - 1).toFloat())

    fun frame(size: Size, position: Float, press: Float, speed: Float, touch: Offset): OpticalGlassFrame = with(density) {
        val baseCenter = mirror(start + (position.coerceIn(-0.075f, count - 0.925f) + 0.5f) * cell)
        val baseWidth = (cell - 6.dp.toPx()).coerceAtLeast(1f)
        val baseHeight = minOf(48.dp.toPx(), size.height)
        val stretch = abs(speed)
        val halfWidth = baseWidth * (1f + 0.05f * press + 0.18f * stretch) / 2f
        val halfHeight = baseHeight * (1f + 0.08f * press - 0.12f * stretch) / 2f
        val center = Offset(baseCenter + speed * 5.dp.toPx(), size.height / 2f)
        val capsule = Rect(center.x - halfWidth, center.y - halfHeight,
            center.x + halfWidth, center.y + halfHeight)
        val companion = if (showCompanion) {
            val radius = 21.dp.toPx()
            val x = mirror(width - 30.dp.toPx())
            Rect(x - radius, center.y - radius, x + radius, center.y + radius)
        } else null
        OpticalGlassFrame(capsule, companion, touch, press)
    }
}
