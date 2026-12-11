package com.iag.lightstick

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale

/** Stable project artwork; the bitmap is decoded once by the host theme. */
@Composable
internal fun AmPlayerArtwork(modifier: Modifier = Modifier) {
    val colors = LocalAmColors.current
    val field = remember(colors) { Brush.linearGradient(listOf(lerp(colors.panel, colors.key, 0.08f), colors.track)) }
    BoxWithConstraints(modifier.background(field), contentAlignment = Alignment.Center) {
        LocalPlayerArtwork.current?.let {
            Image(it, null, Modifier.fillMaxSize().padding(maxWidth * 0.05f), contentScale = ContentScale.Fit)
        }
    }
}
