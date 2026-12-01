package dev.amenhancer.glass

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.kyant.shapes.Capsule
import com.kyant.shapes.RoundedCornerStyle

/** Navigation-only colors. The global theme and player keep their existing palette. */
data class NavigationGlassPalette(val surface: Long, val ink: Long, val accent: Long)

object NavigationGlass {
    const val HeightDp = 56
    const val PaddingDp = 4
    const val TouchDp = 48
    const val SurfaceAlpha = 0.88f
    val Shape = Capsule(RoundedCornerStyle.Continuous)
    val Light = NavigationGlassPalette(0xFFFAFAFA, 0xFF101010, 0xFF004C99)
    val Dark = NavigationGlassPalette(0xFF121212, 0xFFFFFFFF, 0xFF79C4FF)
    fun palette(dark: Boolean) = if (dark) Dark else Light
    fun supportsBlur(sdk: Int, hardwareAccelerated: Boolean) = sdk >= 31 && hardwareAccelerated
    fun minimumWidthDp(tabs: Int): Int = tabs * TouchDp + PaddingDp * 2
    fun labelsOnly(fontScale: Float) = !fontScale.isFinite() || fontScale > 2f
    fun scale(enabled: Boolean, value: Float) = if (enabled && value.isFinite()) value else 1f
}

/** Observe the system switch; removing animation also removes instant pressed scaling. */
@Composable
fun rememberNavigationMotionEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun read() = runCatching {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(true)
    var enabled by remember(resolver) { mutableStateOf(read()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = read() }
        }
        val registered = runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        }.isSuccess
        enabled = read()
        onDispose { if (registered) runCatching { resolver.unregisterContentObserver(observer) } }
    }
    return enabled
}
