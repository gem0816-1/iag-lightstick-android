package com.iag.lightstick

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.shapes.RoundedCornerStyle
import com.kyant.shapes.RoundedRectangle
import dev.amenhancer.backdrop.VibrantBlur
import dev.amenhancer.glass.LiquidMotion

internal fun Modifier.amMessageBounds(): Modifier =
    systemBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp).widthIn(max = 440.dp).fillMaxWidth()

/** The panel and the page it samples share a window and a coordinate space. */
@Composable
internal fun AmMessageOverlay(
    visible: Boolean,
    onDismiss: () -> Unit,
    dismissEnabled: Boolean = true,
    alignment: Alignment = Alignment.Center,
    dim: Float = 0.24f,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    val dismiss by rememberUpdatedState(onDismiss)
    val canDismiss by rememberUpdatedState(visible && dismissEnabled)
    val focus = LocalFocusManager.current
    LaunchedEffect(visible) {
        if (visible) focus.clearFocus(force = true)
    }
    AnimatedVisibility(visible, enter = fadeIn(LiquidMotion.enter()), exit = fadeOut(LiquidMotion.exit())) {
        Box(Modifier.fillMaxSize(), contentAlignment = alignment) {
            Box(
                Modifier.matchParentSize().background(Color.Black.copy(alpha = dim))
                    .pointerInput(Unit) { detectTapGestures { if (canDismiss) dismiss() } },
            )
            content()
        }
    }
}

@Composable
internal fun AmMessageSurface(
    backdrop: Backdrop,
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val settings = LocalGlassSettings.current
    val colors = LocalAmColors.current
    val shape = remember { RoundedRectangle(26.dp, RoundedCornerStyle.Continuous) }
    val effectsAvailable = Build.VERSION.SDK_INT >= 31 && LocalView.current.isHardwareAccelerated
    val material = when {
        !settings.enabled -> Modifier.clip(shape).background(colors.panel)
        effectsAvailable -> {
            val radius = with(LocalDensity.current) { settings.blurDp.dp.toPx() }
            val blur = remember(radius) { VibrantBlur(radius) }
            Modifier.drawBackdrop(
                backdrop,
                shape = { shape },
                effects = {
                    blur.applyTo(this)
                    val refraction = minOf(14.dp.toPx(), size.minDimension * 0.18f)
                    lens(refraction, refraction)
                },
                highlight = { Highlight.Default.copy(alpha = 0.45f) },
                shadow = null,
                onDrawSurface = { drawRect(colors.panel.copy(alpha = 0.90f)) },
            )
        }
        else -> Modifier.clip(shape).background(colors.panel.copy(alpha = 0.96f))
            .border(0.5.dp, Color.White.copy(alpha = if (colors.dark) 0.20f else 0.72f), shape)
    }
    Box(
        modifier.then(material)
            .semantics {
                paneTitle = title
                isTraversalGroup = true
            }
            // Keep the panel's blank area from hitting the scrim without adding a fake button.
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        content = content,
    )
}
