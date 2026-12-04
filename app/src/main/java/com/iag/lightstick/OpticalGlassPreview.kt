package com.iag.lightstick

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.glass.OpticalGlassSelector
import dev.amenhancer.glass.OpticalGlassStyle
import kotlin.math.floor

private val PreviewLabels = listOf("左", "中", "右")

@Composable
internal fun OpticalGlassPreview(settings: GlassSettings) {
    val colors = LocalAmColors.current
    val backdrop = rememberLayerBackdrop()
    val shape = remember { RoundedRectangle(20.dp, RoundedCornerStyle.Continuous) }
    var pan by remember { mutableFloatStateOf(0f) }
    var selected by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollableState { delta ->
        pan += delta
        delta
    }
    val background = if (colors.dark) Color(0xFF141928) else Color(0xFFF9F6F0)
    val bands = if (colors.dark) {
        listOf(Color(0xFF29436A), Color(0xFF403356), Color(0xFF1E514E), Color(0xFF56403C))
    } else {
        listOf(Color(0xFFA3C1EB), Color(0xFFC9B6E4), Color(0xFFA7D4CE), Color(0xFFEBC19E))
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        GlassLabel("上下拖动背景，左右拖动滑块。滑到右侧可观察融合。", size = 14, color = colors.panelSecondary)
        Box(Modifier.fillMaxWidth().height(164.dp).clip(shape).scrollable(scroll, Orientation.Vertical)) {
            Canvas(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
                drawRect(background)
                val step = 24.dp.toPx()
                val index = floor(pan / step).toInt()
                val offset = pan.mod(step)
                for (row in -1..(size.height / step).toInt()) {
                    val color = bands[(row - index).mod(bands.size)]
                    val y = row * step + offset
                    drawRoundRect(
                        color, Offset(size.width * 0.04f, y + 2.dp.toPx()),
                        Size(size.width * 0.92f, step - 4.dp.toPx()), CornerRadius(5.dp.toPx()),
                    )
                    for (column in 1..11) {
                        val x = size.width * column / 12f
                        drawLine(
                            lerp(color, background, 0.55f),
                            Offset(x, y + 5.dp.toPx()), Offset(x, y + step - 5.dp.toPx()),
                            strokeWidth = 1.dp.toPx(),
                        )
                    }
                }
            }
            OpticalGlassSelector(
                backdrop = backdrop,
                labels = PreviewLabels,
                selectedIndex = selected,
                onSelect = { selected = it },
                tone = colors.panel,
                foreground = if (colors.dark) Color.White else Color(0xFF17191F),
                modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 4.dp, vertical = 14.dp),
                style = OpticalGlassStyle(blur = settings.blurDp.dp),
                showCompanion = true,
            )
        }
    }
}
