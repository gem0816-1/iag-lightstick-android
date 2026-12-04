package dev.amenhancer.glass

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader as AndroidRuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import kotlin.math.ceil

@Immutable
data class OpticalGlassStyle(
    val blur: Dp = 4.dp,
    val edge: Dp = 10.dp,
    val refraction: Dp = 11.dp,
    val dispersion: Dp = 1.35.dp,
    val thickness: Float = 0.78f,
    val fusion: Dp = 24.dp,
)

@Immutable
data class OpticalGlassFrame(
    val capsule: Rect,
    val companion: Rect? = null,
    val touch: Offset = Offset.Zero,
    val pressure: Float = 0f,
)

internal enum class OpticalGlassBackend { Tint, Blur, Shader }

internal fun opticalGlassBackend(sdk: Int, hardware: Boolean): OpticalGlassBackend = when {
    !hardware || sdk < 31 -> OpticalGlassBackend.Tint
    sdk < 33 -> OpticalGlassBackend.Blur
    else -> OpticalGlassBackend.Shader
}

/** Draws only the optical material. The caller lays out text and handles input on a sibling above it. */
@Composable
fun OpticalGlassSurface(
    backdrop: Backdrop,
    tone: Color,
    modifier: Modifier = Modifier,
    style: OpticalGlassStyle = OpticalGlassStyle(),
    frame: DrawScope.() -> OpticalGlassFrame,
) {
    val backend = opticalGlassBackend(Build.VERSION.SDK_INT, LocalView.current.isHardwareAccelerated)
    val layer = if (backend == OpticalGlassBackend.Tint) null else rememberGraphicsLayer()
    val density = LocalDensity.current
    val optics = remember(style, density) { with(density) { OpticalPixels(style, this) } }
    val effects = if (Build.VERSION.SDK_INT >= 31 && layer != null) {
        remember(optics, tone, backend) { LayerEffects(optics, tone, backend) }
    } else null
    val mask = remember { Path() }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val locate = if (layer != null && backdrop.isCoordinatesDependent) {
        Modifier.onGloballyPositioned { coordinates = it }
    } else Modifier

    Box(modifier.then(locate).clipToBounds().drawWithContent {
        val glass = frame()
        if (glass.capsule.width <= 0f || glass.capsule.height <= 0f) {
            drawContent()
            return@drawWithContent
        }

        val origin = coordinates?.takeIf { it.isAttached }
        if (layer != null && effects != null && Build.VERSION.SDK_INT >= 31 &&
            drawContext.canvas.nativeCanvas.isHardwareAccelerated &&
            (!backdrop.isCoordinatesDependent || origin != null)
        ) {
            val pad = optics.padding
            val bounds = IntSize(size.width.toInt() + pad * 2, size.height.toInt() + pad * 2)
            layer.renderEffect = effects.forFrame(glass, bounds)
            layer.record(this, layoutDirection, bounds) {
                translate(pad.toFloat(), pad.toFloat()) {
                    with(backdrop) { drawBackdrop(this@translate, origin) }
                }
            }
            layer.topLeft = IntOffset(-pad, -pad)
            if (effects.usesShader) {
                drawLayer(layer)
            } else {
                mask.setCapsules(glass)
                clipPath(mask) {
                    drawLayer(layer)
                    drawRect(tone.copy(alpha = 0.26f))
                }
            }
        } else {
            mask.setCapsules(glass)
            drawPath(mask, tone.copy(alpha = 0.62f))
        }
        drawContent()
    })
}

private fun Path.setCapsules(frame: OpticalGlassFrame) {
    fun append(rect: Rect) {
        addRoundRect(RoundRect(rect, CornerRadius(minOf(rect.width, rect.height) / 2f)))
    }
    rewind()
    append(frame.capsule)
    frame.companion?.let { append(it) }
}

private data class OpticalPixels(
    val blur: Float,
    val edge: Float,
    val refraction: Float,
    val dispersion: Float,
    val thickness: Float,
    val fusion: Float,
) {
    constructor(style: OpticalGlassStyle, density: Density) : this(
        blur = density.pixels(style.blur, 0f, 16f),
        edge = density.pixels(style.edge, 1f, 28f),
        refraction = density.pixels(style.refraction, 0f, 20f),
        dispersion = density.pixels(style.dispersion, 0f, 3f),
        thickness = style.thickness.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
        fusion = density.pixels(style.fusion, 0f, 36f),
    )

    val padding: Int = ceil(3f * blur + refraction + dispersion + 1f).toInt()
}

private fun Density.pixels(dp: Dp, min: Float, max: Float): Float =
    (dp.value.takeIf { it.isFinite() } ?: min).coerceIn(min, max) * density

@RequiresApi(31)
private class LayerEffects(
    private val optics: OpticalPixels,
    private val tone: Color,
    backend: OpticalGlassBackend,
) {
    private val blur = if (optics.blur > 0f) {
        AndroidRenderEffect.createBlurEffect(optics.blur, optics.blur, Shader.TileMode.CLAMP)
    } else null
    private val blurOnly = blur?.asComposeRenderEffect()
    private val shader = if (backend == OpticalGlassBackend.Shader && Build.VERSION.SDK_INT >= 33) {
        try {
            LensPass(optics, tone, blur)
        } catch (error: RuntimeException) {
            Log.w("IagOpticalGlass", "Could not compile glass shader, using blurred glass", error)
            null
        }
    } else null
    private var shaderFailed = false
    val usesShader: Boolean get() = shader != null && !shaderFailed

    fun forFrame(frame: OpticalGlassFrame, bounds: IntSize): RenderEffect? {
        if (Build.VERSION.SDK_INT >= 33 && shader != null && !shaderFailed) {
            try {
                return shader.effect(frame, bounds)
            } catch (error: RuntimeException) {
                shaderFailed = true
                Log.w("IagOpticalGlass", "Could not apply glass shader, using blurred glass", error)
            }
        }
        return blurOnly
    }
}

@RequiresApi(33)
private class LensPass(
    private val optics: OpticalPixels,
    tone: Color,
    private val blur: AndroidRenderEffect?,
) {
    private val shader = AndroidRuntimeShader(OpticalGlassAgsl).apply {
        setFloatUniform("optics", optics.edge, optics.refraction, optics.dispersion, optics.thickness)
        setFloatUniform("fusion", optics.fusion)
        setFloatUniform("padding", optics.padding.toFloat())
        setColorUniform("tone", tone.toArgb())
    }
    private var lastFrame: OpticalGlassFrame? = null
    private var lastBounds = IntSize.Zero
    private var lastEffect: RenderEffect? = null

    fun effect(frame: OpticalGlassFrame, bounds: IntSize): RenderEffect {
        lastEffect?.let { if (frame == lastFrame && bounds == lastBounds) return it }

        shader.setCapsule("capsule", frame.capsule)
        shader.setCapsule("companion", frame.companion ?: Rect.Zero)
        val height = frame.capsule.height
        shader.setFloatUniform(
            "touch", frame.touch.x, frame.touch.y,
            height * 0.095f * frame.pressure.coerceIn(0f, 1f), maxOf(1f, height * 0.76f),
        )
        shader.setFloatUniform("sampleSize", bounds.width.toFloat(), bounds.height.toFloat())
        val lens = AndroidRenderEffect.createRuntimeShaderEffect(shader, "backdrop")
        val combined = if (blur == null) lens else AndroidRenderEffect.createChainEffect(lens, blur)
        return combined.asComposeRenderEffect().also {
            lastFrame = frame
            lastBounds = bounds
            lastEffect = it
        }
    }

    private fun AndroidRuntimeShader.setCapsule(name: String, rect: Rect) {
        setFloatUniform(name, rect.center.x, rect.center.y, rect.width / 2f, rect.height / 2f)
    }
}
