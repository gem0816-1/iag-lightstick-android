package com.iag.lightstick

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ClipData
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.location.LocationManager
import android.provider.Settings
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import dev.amenhancer.glass.BottomScrim
import dev.amenhancer.glass.GlassPolicy
import dev.amenhancer.glass.GlassBarCollapsePolicy
import dev.amenhancer.glass.GlassBarCollapseSpec
import dev.amenhancer.glass.GlassBarExpandSpec
import dev.amenhancer.glass.GlassScrollCollapseAccumulator
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : AppCompatActivity() {
    private lateinit var controller: LightStickController
    private lateinit var stickEffects: StickEffects
    private val stickPresets = listOf(
        StickPreset("应援橙", "#FF8C00", StickColorType.SOLID, 0),
        StickPreset("心跳红", "#FF0000", StickColorType.BREATHE, 5),
        StickPreset("闪光白", "#FFFFFF", StickColorType.FLASH, 3),
        StickPreset("彩环", "#FF0000", StickColorType.RAINBOW, 500),
        StickPreset("随机", "#000000", StickColorType.RANDOM, 0),
    )
    private val cloudClient by lazy { StickBackendClient(BuildConfig.IAG_CLOUD_BASE_URL, null) }
    private var showAppUpdate by mutableStateOf(false)
    private var showCloudArrangements by mutableStateOf(false)
    private var cloudBusy by mutableStateOf(false)
    private var cloudStatus by mutableStateOf("")
    private var cloudProjects by mutableStateOf<List<CloudArrangement>>(emptyList())

    private var activeTab by mutableStateOf(0)
    private var deviceState by mutableStateOf(LightStickController.State.IDLE)
    private var deviceName by mutableStateOf("")
    private var discoveredDevices by mutableStateOf<List<StickCandidate>>(emptyList())
    private var previewColor by mutableStateOf("#34CFFF")
    private var selectedBaseColor by mutableStateOf("#34CFFF")
    private var currentMode by mutableStateOf(1)
    private var brightness by mutableStateOf(100)
    private var musicBrightness by mutableStateOf(100)
    private var musicActive by mutableStateOf(false)
    private var latestMusicLevel by mutableStateOf(0)
    private var logText by mutableStateOf("等待操作…")
    private var showHelp by mutableStateOf(false)
    private var showSettings by mutableStateOf(false)
    private var showMenu by mutableStateOf(false)
    private var showGlassSettings by mutableStateOf(false)
    private var glassSettings by mutableStateOf(GlassSettings())
    private var showFollowDialog by mutableStateOf(false)
    private var nowPlayingExpanded by mutableStateOf(false)
    private var rowMenu by mutableStateOf<StoredArrangement?>(null)
    private var confirmDeleteId by mutableStateOf<String?>(null)
    private var arrangementMessage by mutableStateOf<String?>(null)
    private lateinit var arrangementStorage: ArrangementStorage
    private lateinit var importArrangementLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var exportArrangementLauncher: ActivityResultLauncher<String>
    private var pendingExportId: String? = null
    private data class PendingImport(val uri: Uri, val requestId: String)
    private val pendingImports = ArrayDeque<PendingImport>()
    private var incomingImportJob: Job? = null
    private val resolveOutput = ResolveOutputGate()
    private var arrangements by mutableStateOf<List<StoredArrangement>>(emptyList())
    private var selectedArrangementId by mutableStateOf<String?>(null)
    private var arrangementPositionMs by mutableStateOf(0L)
    private var arrangementPlaying by mutableStateOf(false)
    private var arrangementEffectLabel by mutableStateOf<String?>(null)
    private var arrangementAnchorPositionMs = 0L
    private var arrangementAnchorElapsedMs = 0L
    private var activeArrangementEventKey: String? = null
    private var followActive by mutableStateOf(false)
    private var followState by mutableStateOf<FollowState?>(null)
    private var followManual by mutableStateOf(false)
    private var followOffsetMs by mutableStateOf(0L)
    private var followEngine: FollowEngine? = null
    private var biliFollower: BiliMediaSessionFollower? = null
    private var biliProject: StoredArrangement? = null
    private var biliReading by mutableStateOf<BiliFollowReading?>(null)
    private var followNotice by mutableStateOf<String?>(null)
    private var biliSettingsProjectId: String? = null
    private var biliSettingsReturned = false
    private var arrangementsLoaded = false
    private var restoreBiliProjectId: String? = null
    private var restoreBiliOffsetMs = 0L
    private var audioPermissionProject: StoredArrangement? = null
    private var inForeground = false
    private var biliPlaybackServiceStarted = false
    private lateinit var biliSettingsLauncher: ActivityResultLauncher<Intent>
    private lateinit var audioPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var audioSettingsLauncher: ActivityResultLauncher<Intent>
    private var pendingFollowRefId = ""
    private var pendingManualFollow = false
    private var recordingRefId by mutableStateOf<String?>(null)
    private var pendingRecordRefId = ""

    private val uiHandler = Handler(Looper.getMainLooper())
    private val effectHandler = Handler(Looper.getMainLooper())
    private val musicHandler = Handler(Looper.getMainLooper())
    private val logLines = ArrayDeque<String>()
    private var pendingPermissionAction: (() -> Unit)? = null
    private var bluetoothActionAfterEnable: (() -> Unit)? = null
    private var refreshJob: Job? = null
    private var documentJob: Job? = null
    private var libraryJob: Job? = null
    private var captureSessionId: String? = null
    private var captureAuthorizationPending = false
    private var pendingCaptureMode = CaptureService.MODE_MUSIC
    private var effectTick = 0
    private var musicPaletteIndex = -1
    private var wheelColorChosen = false
    private var musicWheelColor: String? = null
    private var lastWheelDragFrameAt: Long? = null
    private var effectColors = StickEffects.RAINBOW_COLORS

    private val arrangementTicker = object : Runnable {
        override fun run() {
            if (!arrangementPlaying) return
            if (followActive || biliFollower != null) return
            val tickStartedAt = SystemClock.uptimeMillis()
            val stored = selectedStored() ?: run {
                pauseArrangement()
                return
            }
            val project = stored.arrangement
            val position = arrangementAnchorPositionMs + (SystemClock.elapsedRealtime() - arrangementAnchorElapsedMs)
            if (position >= project.durationMs) {
                arrangementPlaying = false
                stopArrangementForegroundService()
                activeArrangementEventKey = null
                renderArrangementPosition(project, project.durationMs, forceOutput = true)
                arrangementPositionMs = project.durationMs
                return
            }
            renderArrangementPosition(project, position)
            arrangementPositionMs = position
            uiHandler.postAtTime(this, tickStartedAt + stored.timing.nextDelayMs(position))
        }
    }

    private val musicPalette = listOf(
        Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255),
        Triple(255, 0, 63), Triple(160, 255, 0), Triple(0, 135, 194),
        Triple(255, 13, 83), Triple(60, 255, 20), Triple(30, 90, 255),
        Triple(255, 56, 0), Triple(26, 255, 58), Triple(174, 64, 255),
        Triple(255, 204, 0), Triple(0, 255, 80), Triple(203, 0, 255),
    )
    private val effectTicker = object : Runnable {
        override fun run() {
            if (currentMode != 6 && currentMode != 8) return
            val tick = effectTick++
            val color = if (currentMode == 6) effectColors[tick % effectColors.size]
                else if (tick % 3 == 2) "#000000" else effectColors.random()
            setCurrentPreviewColor(color)
            if (::controller.isInitialized && controller.state == LightStickController.State.CONNECTED) {
                controller.updateKeepAliveColor(colorComponent(color, 0), colorComponent(color, 2), colorComponent(color, 4))
            }
            val period = if (currentMode == 6) 150L else 300L
            effectHandler.postDelayed(this, period)
        }
    }

    private fun renderMusicFrame() {
        if (!musicActive || musicPaletteIndex !in musicPalette.indices) return
        val (red, green, blue) = musicWheelColor?.let { color ->
            Triple(colorComponent(color, 0), colorComponent(color, 2), colorComponent(color, 4))
        } ?: musicPalette[musicPaletteIndex]
        val gainSteps = latestMusicLevel.coerceIn(0, 200) * 120 / 200
        val gain = gainSteps / 120f * musicBrightness / 100f
        val rgb = Triple((red * gain).toInt(), (green * gain).toInt(), (blue * gain).toInt())
        controller.updateKeepAliveColor(rgb.first, rgb.second, rgb.third)
        setCurrentPreviewColor("#%02X%02X%02X".format(rgb.first, rgb.second, rgb.third))
    }

    private val musicColorTicker = object : Runnable {
        override fun run() {
            if (!musicActive) return
            musicPaletteIndex = (musicPaletteIndex + 1) % musicPalette.size
            renderMusicFrame()
            // The palette retains its original 400ms cadence. Levels render on arrival.
            musicHandler.postDelayed(this, 400L)
        }
    }

    private val captureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val sessionId = intent?.getStringExtra(CaptureService.EXTRA_SESSION_ID)
            if (captureSessionId == null || sessionId != captureSessionId) return
            val position = intent?.getLongExtra(CaptureService.EXTRA_POSITION_MS, Long.MIN_VALUE) ?: Long.MIN_VALUE
            if (position != Long.MIN_VALUE) {
                followEngine?.onSample(position)
                return
            }
            val level = intent?.getIntExtra(CaptureService.EXTRA_LEVEL, -1) ?: -1
            if (level >= 0) {
                latestMusicLevel = level.coerceIn(0, 200)
                renderMusicFrame()
                followEngine?.onLevel(level)
                return
            }
            val message = intent?.getStringExtra(CaptureService.EXTRA_MSG) ?: return
            log(message)
            if (message.contains("参考录制完成")) {
                recordingRefId = null
                return
            }
            if (message == "音频跟随已停止" && followActive) {
                stopFollowCapture()
                return
            }
            if (message.startsWith("捕获失败") || message.startsWith("❌") || message == "系统播放音频调光已停止") {
                recordingRefId = null
                if (followActive) stopFollowCapture() else stopMusicCapture(false)
            }
        }
    }

    private val realignReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ArrangementPlaybackService.ACTION_STATUS) {
                intent.getStringExtra(ArrangementPlaybackService.EXTRA_ERROR)?.let(::log)
                if (biliFollower != null) biliPlaybackServiceStarted = false
                return
            }
            followEngine?.forceRelock()
            log("跟随：等待重新咬合…")
        }
    }

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.SIMPLIFIED_CHINESE)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Follow system appearance; the host and AM++ glass observe the same configuration.
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        super.onCreate(savedInstanceState)
        glassSettings = GlassSettings.load(this)
        savedInstanceState?.let {
            activeTab = it.getInt("tab", 0).coerceIn(0, 3)
            selectedArrangementId = it.getString("projectId")
            arrangementPositionMs = it.getLong("position", 0L).coerceAtLeast(0L)
            selectedBaseColor = it.getString("baseColor")?.takeIf { color -> color.matches(Regex("#[0-9a-fA-F]{6}")) } ?: selectedBaseColor
            brightness = it.getInt("brightness", 100).coerceIn(0, 100)
            pendingCaptureMode = it.getString("captureMode") ?: CaptureService.MODE_MUSIC
            pendingFollowRefId = it.getString("followRef").orEmpty()
            pendingRecordRefId = it.getString("recordRef").orEmpty()
            pendingManualFollow = it.getBoolean("manualFollow", false)
            captureAuthorizationPending = it.getBoolean("capturePending", false)
            pendingExportId = it.getString("exportId")
            biliSettingsProjectId = it.getString("biliSettingsProjectId")
            restoreBiliProjectId = it.getString("biliFollowProjectId")
            restoreBiliOffsetMs = it.getLong("biliFollowOffset")
            val uris = it.getStringArrayList("incomingUris").orEmpty()
            val requests = it.getStringArrayList("incomingIds").orEmpty()
            uris.zip(requests).take(10).forEach { (uri, request) ->
                val parsed = Uri.parse(uri)
                if (parsed.scheme == "content" && request.matches(Regex("[0-9a-fA-F-]{36}"))) pendingImports.addLast(PendingImport(parsed, request))
            }
        }
        arrangementStorage = ArrangementStorage(applicationContext)
        refreshArrangements()
        importArrangementLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importArrangement(uri)
        }
        exportArrangementLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val targetId = pendingExportId
            pendingExportId = null
            if (uri != null) exportSelectedArrangement(uri, targetId)
        }
        biliSettingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            biliSettingsReturned = true
            finishBiliSettings()
        }
        audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            finishAudioPermissionRequest()
        }
        audioSettingsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            finishAudioPermissionRequest()
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        val lightBars = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = lightBars
            isAppearanceLightNavigationBars = lightBars
        }

        controller = LightStickController(
            applicationContext,
            ::log,
            { state, name ->
                runOnUiThread {
                    deviceState = state
                    deviceName = name
                    if (biliFollower != null) {
                        biliFollower?.refresh()
                        if (state == LightStickController.State.CONNECTED && arrangementPlaying) {
                            resetBiliOutputPhase()
                            biliProject?.let { renderArrangementPosition(it.arrangement, arrangementPositionMs, forceOutput = true) }
                        }
                        updateBiliPlaybackService()
                    } else if (state == LightStickController.State.CONNECTED && arrangementPlaying) {
                        uiHandler.post {
                            if (biliFollower != null) return@post
                            startArrangementForegroundService()
                            selectedArrangement()?.let { renderArrangementPosition(it, arrangementPositionMs, forceOutput = true) }
                        }
                    } else if (state == LightStickController.State.CONNECTED) {
                        currentMode = 1
                        setCurrentPreviewColor(StickProtocol.CONNECT_COLOR)
                    }
                    if (state == LightStickController.State.DISCONNECTED || state == LightStickController.State.IDLE) {
                        if (::stickEffects.isInitialized) stickEffects.disconnect()
                        effectHandler.removeCallbacks(effectTicker)
                        if (musicActive) stopMusicCapture(false, restoreColor = false)
                    }
                }
            },
            { devices -> runOnUiThread { discoveredDevices = devices } },
        )
        stickEffects = StickEffects(
            StickScheduler { milliseconds, action ->
                val task = Runnable { action() }
                effectHandler.postDelayed(task, milliseconds)
                StickCancellation { effectHandler.removeCallbacks(task) }
            },
            { frame ->
                if (frame.size >= 9 && frame[4].toInt() in 1..4) {
                    setCurrentPreviewColor("#%02X%02X%02X".format(frame[5].toInt() and 255,
                        frame[6].toInt() and 255, frame[7].toInt() and 255))
                }
                if (controller.state == LightStickController.State.CONNECTED) controller.sendRawFrame(frame)
            }, selectedBaseColor, brightness,
            onPresetChanged = { preset -> currentMode = when (preset.colorType) {
                StickColorType.SOLID -> 1; StickColorType.RANDOM -> 2; StickColorType.FLASH -> 3
                StickColorType.BREATHE -> 5; StickColorType.RAINBOW -> 7
            } },
            onManualOperation = {
                stopArrangementForManualControl()
                stopMusicCapture(false, restoreColor = false)
                effectHandler.removeCallbacks(effectTicker)
                controller.setKeepAlive(false)
            },
        )

        ContextCompat.registerReceiver(this, captureReceiver, IntentFilter(CaptureService.ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, realignReceiver, IntentFilter(ArrangementPlaybackService.ACTION_REALIGN).apply {
            addAction(ArrangementPlaybackService.ACTION_STATUS)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (savedInstanceState == null) requestLibrarySync()

        setContent {
            LaunchedEffect(glassSettings) {
                delay(250)
                glassSettings.save(applicationContext)
            }
            AmTheme { CompositionLocalProvider(LocalGlassSettings provides glassSettings) { AppContent() } }
        }
        log("IAG 光棒 App 已启动")
        if (savedInstanceState == null) acceptSharedArrangement(intent) else processIncomingImports()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptSharedArrangement(intent)
    }

    @Suppress("DEPRECATION")
    private fun acceptSharedArrangement(source: Intent) {
        if (source.action != Intent.ACTION_VIEW && source.action != Intent.ACTION_SEND) return
        val uri = runCatching {
            if (source.action == Intent.ACTION_SEND) {
                (if (Build.VERSION.SDK_INT >= 33) source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    else source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
                    ?: source.data ?: source.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            } else source.data
        }.getOrNull()
        if (uri?.scheme != "content") { log("请选择本机编排文件，暂不支持链接导入"); return }
        if (pendingImports.size >= 10) { log("待导入文件较多，请稍候再分享"); return }
        pendingImports.addLast(PendingImport(uri, UUID.randomUUID().toString()))
        processIncomingImports()
    }

    private fun processIncomingImports() {
        if (incomingImportJob?.isActive == true || pendingImports.isEmpty()) return
        incomingImportJob = lifecycleScope.launch {
            while (pendingImports.isNotEmpty()) {
                documentJob?.join()
                val request = pendingImports.first()
                importArrangement(request.uri, request.requestId)?.join()
                pendingImports.removeFirst()
            }
        }
    }

    @Composable
    private fun AppContent() {
        val palette = LocalAmColors.current
        LaunchedEffect(palette.dark) {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = !palette.dark
                isAppearanceLightNavigationBars = !palette.dark
            }
        }
        val playerMotion = rememberAmPlayerMotion()
        val playerCovered by remember(playerMotion) { derivedStateOf { playerMotion.progress == 1f } }
        val playerInTransition by remember(playerMotion) { derivedStateOf { playerMotion.progress > 0f } }
        val playerExpansion = remember(playerMotion) { { playerMotion.progress } }
        val selectedProject = selectedArrangement()
        val artworkColor = remember(selectedProject, selectedBaseColor) {
            selectedProject?.events?.firstOrNull { it.effect != ArrangementEffect.OFF }?.color ?: selectedBaseColor
        }
        val pageState = rememberSaveableStateHolder()
        val connected = deviceState == LightStickController.State.CONNECTED
        val hasProject = selectedProject != null
        val barVisible = connected || hasProject || musicActive
        val density = LocalDensity.current
        val windowSize = LocalWindowInfo.current.containerSize
        val collapseMotion = remember { Animatable(0f) }
        var dockCollapsed by remember(activeTab, windowSize) { mutableStateOf(false) }
        val collapseProgress = remember(glassSettings.enabled, glassSettings.collapseEnabled) {
            { if (glassSettings.enabled && glassSettings.collapseEnabled) collapseMotion.value else 0f }
        }
        val positionProvider = remember { { arrangementPositionMs } }
        val scrollIntent = remember(density, activeTab, windowSize) {
            GlassScrollCollapseAccumulator(with(density) { 6.dp.toPx() })
        }
        val pageScroll = remember(scrollIntent) {
            object : NestedScrollConnection {
                private var fractionalTravel = 0f

                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    // Only committed page travel drives the dock. Sliders and dock gestures
                    // never enter this nested-scroll subtree; layout/inset changes are ignored.
                    if (glassSettings.enabled && glassSettings.collapseEnabled && source == NestedScrollSource.UserInput && consumed.y.isFinite()) {
                        fractionalTravel += consumed.y
                        val delta = fractionalTravel.toInt()
                        fractionalTravel -= delta
                        scrollIntent.accumulate(delta)?.let { dockCollapsed = it }
                    }
                    return Offset.Zero
                }
            }
        }
        LaunchedEffect(dockCollapsed, glassSettings.enabled, glassSettings.collapseEnabled) {
            if (!glassSettings.enabled || !glassSettings.collapseEnabled) {
                dockCollapsed = false
                scrollIntent.reset()
            }
            collapseMotion.animateTo(if (dockCollapsed) 1f else 0f,
                if (dockCollapsed) GlassBarCollapseSpec else GlassBarExpandSpec)
        }
        val navigationInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val expandedStack = GlassPolicy.NAV_HEIGHT_DP +
            if (barVisible) GlassPolicy.MINI_HEIGHT_DP + GlassPolicy.GAP_DP else 0
        // Read the spring in child measurement, not in the root composition.
        val bottomPadding = remember(expandedStack, navigationInset, glassSettings.bottomGapDp, collapseProgress) {
            { (GlassBarCollapsePolicy.lerp(expandedStack.toFloat(), GlassPolicy.MINI_HEIGHT_DP.toFloat(),
                GlassBarCollapsePolicy.progress(collapseProgress())) + glassSettings.bottomGapDp).dp + navigationInset + 16.dp }
        }
        // Inline controls sample the base scene; floating glass samples the recorded page.
        // Keeping these separate avoids a component recording and sampling itself.
        val backdrop = rememberCanvasBackdrop { drawAmBackdropGlow(palette.background) }
        val pageBackdrop = rememberLayerBackdrop()
        val messageVisible = showGlassSettings || showMenu || rowMenu != null || showAppUpdate || showCloudArrangements ||
            confirmDeleteId != null || showHelp || showSettings || showFollowDialog
        BackHandler(enabled = messageVisible || nowPlayingExpanded) {
            when {
                showAppUpdate -> showAppUpdate = false
                showCloudArrangements -> if (!cloudBusy) showCloudArrangements = false
                showGlassSettings -> showGlassSettings = false
                showMenu -> showMenu = false
                rowMenu != null -> rowMenu = null
                confirmDeleteId != null -> confirmDeleteId = null
                showFollowDialog -> showFollowDialog = false
                showHelp -> showHelp = false
                showSettings -> showSettings = false
                nowPlayingExpanded -> nowPlayingExpanded = false
            }
        }
        Box(Modifier.fillMaxSize()) {
            // Keep page composition/scroll state alive while skipping all covered glass drawing.
            Box(
                Modifier.fillMaxSize()
                    .then(if (messageVisible || nowPlayingExpanded || playerInTransition) {
                        Modifier.clearAndSetSemantics { hideFromAccessibility() }
                    } else Modifier)
                    .drawWithContent { if (!playerCovered || !nowPlayingExpanded) drawContent() },
            ) {
            pageState.SaveableStateProvider(activeTab) {
            Box(Modifier.fillMaxSize().then(if (glassSettings.enabled) Modifier.layerBackdrop(pageBackdrop) else Modifier).nestedScroll(pageScroll)) {
                // 可见背景层（与玻璃取样源同源绘制）
                Canvas(Modifier.fillMaxSize()) { drawAmBackdropGlow(palette.background) }
                // 内容层：玻璃组件内嵌其中，采样上方背景
                Box(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding(),
                ) {
                    when (activeTab) {
                        0 -> AmControlPage(
                            backdrop = backdrop,
                            connected = connected,
                            musicActive = musicActive,
                            mode = currentMode,
                            previewColor = if (playerCovered) artworkColor else previewColor,
                            baseColor = selectedBaseColor,
                            brightness = brightness,
                            onColor = ::setBaseColor,
                            onBrightness = ::updateColorBrightness,
                            onDragColor = ::dragBaseColor,
                            onColorDragFinished = ::finishColorDrag,
                            onBrightnessFinished = { stickEffects.setBrightness(brightness, finished = true) },
                            presets = stickPresets,
                            onPreset = { selectStickPreset(it) },
                            onMode = ::chooseEffect,
                            onMainToggle = ::onMainToggle,
                            onMenu = { showMenu = true },
                            onOpenDevice = { activeTab = 3 },
                            bottomPadding = bottomPadding,
                        )
                        1 -> AmLibraryPage(
                            backdrop = backdrop,
                            projects = arrangements,
                            selectedId = selectedArrangementId,
                            positionMs = if (playerCovered) 0L else arrangementPositionMs,
                            playing = arrangementPlaying,
                            connected = connected,
                            previewColor = if (playerCovered) artworkColor else previewColor,
                            message = arrangementMessage,
                            followActive = followActive || biliReading != null,
                            followStatus = biliReading?.let(::biliStatusUi) ?: followStatusUi(followState, followManual),
                            followOffsetMs = biliReading?.offsetMs ?: followOffsetMs,
                            showFollowOffset = followActive || biliReading != null,
                            biliFollowing = biliReading != null,
                            followHint = followNotice ?: biliReading?.let(::biliHint),
                            onFollowToggle = ::onFollowToggle,
                            onFollowOffset = ::adjustFollowOffset,
                            onImport = { importArrangementLauncher.launch(arrayOf("*/*")) },
                            onCloudArrangements = ::openCloudArrangements,
                            onSelect = ::selectArrangement,
                            onRowMenu = { rowMenu = it },
                            onOpenVideo = ::openArrangementVideo,
                            onPlay = ::playArrangement,
                            onPause = ::pauseArrangement,
                            onStop = ::stopArrangement,
                            onSeek = ::seekArrangement,
                            bottomPadding = bottomPadding,
                        )
                        2 -> AmVibePage(
                            backdrop = backdrop,
                            level = if (playerCovered) 0 else latestMusicLevel,
                            brightness = musicBrightness,
                            active = musicActive,
                            onBrightness = { musicBrightness = it },
                            onToggle = { if (musicActive) stopMusicCapture(true) else startMusicCapture() },
                            bottomPadding = bottomPadding,
                        )
                        else -> AmDevicePage(
                            backdrop = backdrop,
                            state = deviceState,
                            deviceName = deviceName,
                            devices = discoveredDevices,
                            logs = logText,
                            onScan = ::searchDevices,
                            onConnect = ::connect,
                            onDisconnect = ::disconnectDevice,
                            bottomPadding = bottomPadding,
                        )
                    }
                }
            }

            } // Save each page independently; the dock keeps its animation scope across tabs.

            // AM++ smoothstep fade: blur the real content only behind the bottom controls.
            if (glassSettings.enabled) AmDockScrim(pageBackdrop, bottomPadding, Modifier.align(Alignment.BottomCenter))

            // AM++ host geometry: 43dp mini + 8dp gap + 56dp tabs, 16dp margins.
            AmGlassDock(
                backdrop = pageBackdrop,
                selected = activeTab,
                onSelect = { activeTab = it; dockCollapsed = false; scrollIntent.reset() },
                miniVisible = barVisible,
                collapseProgress = collapseProgress,
                playerExpansion = playerExpansion,
                onExpandRequest = { dockCollapsed = false; scrollIntent.reset() },
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                if (barVisible) {
                    AmNowPlayingBar(
                        backdrop = pageBackdrop,
                        title = when {
                            hasProject -> selectedProject.name
                            musicActive -> "音乐律动"
                            else -> effectAmTitle(currentMode)
                        },
                        subtitle = if (hasProject) arrangementEffectLabel.orEmpty() else "",
                        playing = if (hasProject) arrangementPlaying else null,
                        onToggle = { if (arrangementPlaying) pauseArrangement() else playArrangement() },
                        onForward = if (hasProject) {
                            { seekArrangement((arrangementPositionMs + 15_000L).coerceAtMost(selectedProject.durationMs)) }
                        } else null,
                        onOpen = { if (hasProject) nowPlayingExpanded = true },
                        onClose = { nowPlayingExpanded = false },
                        motion = playerMotion.takeIf { hasProject },
                    )
                }
            }

            }
            AmPlayerSheet(visible = nowPlayingExpanded && hasProject, motion = playerMotion,
                title = selectedProject?.name.orEmpty(),
                playing = arrangementPlaying,
            ) { field ->
                if (selectedProject != null) {
                    AmExpandedPlayer(
                        projectName = selectedProject.name,
                        field = field,
                        motion = playerMotion,
                        project = selectedProject,
                        position = positionProvider,
                        playing = arrangementPlaying,
                        onSeek = ::seekArrangement,
                        onToggle = { if (arrangementPlaying) pauseArrangement() else playArrangement() },
                        onStop = {
                            stopArrangement()
                            nowPlayingExpanded = false
                        },
                        onOpenVideo = ::openArrangementVideo,
                        onDismiss = { nowPlayingExpanded = false },
                    )
                }
            }

            AmMoreOptions(
                backdrop = pageBackdrop, visible = showMenu, settings = glassSettings,
                onSettings = { glassSettings = it.normalized() },
                onGlassSettings = { showMenu = false; showGlassSettings = true },
                onSync = { showMenu = false; requestLibrarySync(force = true) },
                onHelp = { showMenu = false; showHelp = true },
                onAbout = { showMenu = false; showSettings = true },
                onDismiss = { showMenu = false },
                onCheckUpdate = if (BuildConfig.DIRECT_APP_UPDATES) {
                    { showMenu = false; showAppUpdate = true }
                } else null,
            )
            if (BuildConfig.DIRECT_APP_UPDATES) {
                AppUpdateDialog(pageBackdrop, showAppUpdate, onDismiss = { showAppUpdate = false })
            }
            CloudArrangementPanel(pageBackdrop, showCloudArrangements, cloudBusy, cloudStatus, cloudProjects,
                onRefresh = ::refreshCloudArrangements,
                onDownload = ::downloadCloudArrangement, onDismiss = { showCloudArrangements = false })
            AmGlassSettingsPanel(pageBackdrop, showGlassSettings, glassSettings,
                onSettings = { glassSettings = it.normalized() }, onDismiss = { showGlassSettings = false })

            val row = rowMenu
            AmMessageActions(
                backdrop = pageBackdrop,
                visible = row != null,
                title = row?.arrangement?.name ?: "编排操作",
                actions = listOf(
                    AmAction(if (recordingRefId == null) "录制参考指纹" else "停止录制参考指纹") {
                        val target = row
                        rowMenu = null
                        if (recordingRefId != null) {
                            stopRecordRef()
                        } else if (target != null) {
                            startRecordRef(target)
                        }
                    },
                    AmAction("设为当前并播放") {
                        rowMenu = null
                        selectArrangement(row?.id ?: return@AmAction)
                        playArrangement()
                        nowPlayingExpanded = true
                    },
                    AmAction("打开关联视频") {
                        rowMenu = null
                        openVideoUrl(row?.arrangement?.videoUrl)
                    },
                    AmAction("刷新在线曲库") {
                        rowMenu = null
                        requestLibrarySync(force = true)
                    },
                    AmAction("导出 JSON") {
                        val target = row
                        rowMenu = null
                        if (target != null) {
                            pendingExportId = target.id
                            exportArrangementLauncher.launch(ArrangementShareFiles.fileName(target))
                        }
                    },
                    AmAction("分享文件") {
                        val target = row
                        rowMenu = null
                        if (target != null) shareArrangement(target)
                    },
                    AmAction("删除工程", destructive = true) {
                        confirmDeleteId = row?.id
                        rowMenu = null
                    },
                ),
                onDismiss = { rowMenu = null },
            )

            AmMessageActions(
                backdrop = pageBackdrop,
                visible = showFollowDialog,
                title = "跟随视频所需权限",
                actions = listOf(
                    AmAction(
                        "通知使用权",
                        detail = "跟随 B 站视频。系统授权可能涉及其他应用的通知。IAG 只读取 B 站媒体会话的播放状态、进度和视频标识。",
                    ) {
                        showFollowDialog = false
                        chooseBiliFollow()
                    },
                    AmAction(
                        "录音与屏幕捕获",
                        detail = "音频跟随。用 Android 的屏幕捕获授权读取系统播放音频。",
                    ) {
                        showFollowDialog = false
                        startFollow()
                    },
                ),
                onDismiss = { showFollowDialog = false },
            )

            AmDialog(
                backdrop = pageBackdrop,
                visible = confirmDeleteId != null,
                title = "删除这个工程？",
                message = "此操作会从本机 App 存储中移除这份编排。",
                confirmText = "删除",
                confirmDestructive = true,
                onConfirm = {
                    confirmDeleteId?.let(::deleteArrangement)
                    confirmDeleteId = null
                },
                onDismiss = { confirmDeleteId = null },
            )

            AmDialog(
                backdrop = pageBackdrop,
                visible = showHelp,
                title = "使用说明",
                message = "「编排」可导入 Resolve Cue、iaglight 或 RRNN 文件，行菜单可导出或分享。「跟随视频」里选「通知使用权」来跟随 B 站媒体会话，播放并确认对应视频后跟随。选「录音与屏幕捕获」使用原音频跟随，含参考指纹时可自动对齐。「设备」连接荧光棒，「控制」调整灯效，「律动」跟随系统音频。",
                confirmText = "知道了",
                showCancel = false,
                onConfirm = { showHelp = false },
                onDismiss = { showHelp = false },
            )

            AmDialog(
                backdrop = pageBackdrop,
                visible = showSettings,
                title = "IAG Official Light Stick",
                message = "版本 ${BuildConfig.VERSION_NAME}\n连接状态：${if (deviceState == LightStickController.State.CONNECTED) "已连接" else "未连接"}\n已保存编排：${arrangements.size} 份",
                confirmText = "好",
                showCancel = false,
                onConfirm = { showSettings = false },
                onDismiss = { showSettings = false },
            )
        }
    }

    private fun selectedStored(): StoredArrangement? = arrangements.firstOrNull { it.id == selectedArrangementId }

    private fun selectedArrangement(): LightingArrangement? = selectedStored()?.arrangement

    private fun requestLibrarySync(force: Boolean = false) {
        if (libraryJob?.isActive == true) { log("曲库正在同步，请稍候"); return }
        libraryJob = lifecycleScope.launch {
            val result = LibrarySync.sync(applicationContext, force)
            log(result)
            if (result.startsWith("曲库已更新") || result.startsWith("曲库已同步")) refreshArrangements()
        }
    }

    private fun refreshArrangements(preferredId: String? = selectedArrangementId) {
        refreshJob?.cancel()
        val selectionAtStart = selectedArrangementId
        refreshJob = lifecycleScope.launch {
            val failures = mutableListOf<ArrangementStorage.ReadFailure>()
            val loaded = try {
                withContext(Dispatchers.IO) {
                    arrangementStorage.listAndRemoveRetiredDemo { failures.add(it) }
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { log("读取已保存编排失败：${e.message}"); return@launch }
            val choice = if (selectedArrangementId != selectionAtStart) selectedArrangementId else preferredId
            val selected = loaded.firstOrNull { it.id == choice } ?: loaded.firstOrNull()
            val previousBiliProject = biliProject
            val biliOffset = biliReading?.offsetMs ?: 0L
            arrangements = loaded
            if (selected?.id != selectedArrangementId) {
                val authorizedProjectId = biliSettingsProjectId
                stopArrangement()
                if (authorizedProjectId == selected?.id) biliSettingsProjectId = authorizedProjectId
                arrangementPositionMs = 0L
                arrangementEffectLabel = null
            }
            selectedArrangementId = selected?.id
            arrangementPositionMs = arrangementPositionMs.coerceIn(0L, selected?.arrangement?.durationMs ?: 0L)
            if (selected != null && selected.id == previousBiliProject?.id &&
                (selected.arrangement != previousBiliProject.arrangement || selected.rrnn?.fxs != previousBiliProject.rrnn?.fxs ||
                    selected.resolve?.cues != previousBiliProject.resolve?.cues ||
                    selected.resolve?.numerator != previousBiliProject.resolve?.numerator ||
                    selected.resolve?.denominator != previousBiliProject.resolve?.denominator)
            ) {
                startBiliFollow(selected, biliOffset)
            }
            arrangementsLoaded = true
            finishBiliSettings()
            if (selected != null && selected.id == restoreBiliProjectId && BiliMediaSessionFollower.hasAccess(this@MainActivity)) {
                startBiliFollow(selected, restoreBiliOffsetMs)
            }
            restoreBiliProjectId = null
            if (failures.isNotEmpty()) {
                arrangementMessage = "有 ${failures.size} 份编排文件无法读取，原文件已保留"
                log("无法读取的编排：${failures.joinToString("；") { "${it.fileName}（${it.reason}）" }}")
            }
        }
    }

    private fun documentOperation(action: suspend () -> Unit): Job? {
        if (documentJob?.isActive == true) { log("正在处理文件，请稍候"); return null }
        return lifecycleScope.launch { action() }.also { documentJob = it }
    }

    private fun importArrangement(uri: Uri, requestId: String? = null) = documentOperation {
        try {
            val imported = withContext(Dispatchers.IO) {
                val json = contentResolver.openInputStream(uri)?.use { InputLimits.read(it, InputLimits.PROJECT_BYTES).toString(Charsets.UTF_8) }
                    ?: error("无法打开所选 JSON 文件")
                arrangementStorage.importJson(json, requestId)
            }
            refreshArrangements(imported.id)
            arrangementMessage = "已保存「${imported.arrangement.name}」"
            activeTab = 1
            log("已导入并保存「${imported.arrangement.name}」")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { arrangementMessage = "导入失败：${e.message}"; log(arrangementMessage!!) }
    }

    private fun openCloudArrangements() {
        showCloudArrangements = true
        refreshCloudArrangements()
    }

    private fun refreshCloudArrangements() {
        if (cloudBusy) return
        cloudBusy = true
        cloudStatus = "正在刷新…"
        lifecycleScope.launch {
            try {
                cloudProjects = withContext(Dispatchers.IO) { cloudClient.cloudArrangements() }
                cloudStatus = if (cloudProjects.isEmpty()) "云端还没有工程。" else "选择要下载的工程。"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudStatus = cloudFailure("刷新失败", e) }
            finally { cloudBusy = false }
        }
    }

    private fun downloadCloudArrangement(project: CloudArrangement) {
        if (cloudBusy) return
        val started = documentOperation {
            cloudBusy = true
            cloudStatus = "正在下载「${project.name}」…"
            try {
                val imported = withContext(Dispatchers.IO) {
                    arrangementStorage.saveCloudDownload(project.id, cloudClient.downloadCloudArrangement(project.id))
                }
                refreshArrangements(imported.id)
                arrangementMessage = "已下载「${imported.arrangement.name}」，可离线使用"
                showCloudArrangements = false
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { cloudStatus = cloudFailure("下载失败", e) }
            finally { cloudBusy = false }
        }
        if (started == null) cloudStatus = "正在处理其他工程，请稍候再试。"
    }

    private fun cloudFailure(action: String, error: Exception): String {
        if (error is StickBackendException && error.httpStatus == 404 && action == "下载失败") {
            return "工程暂不可下载，请刷新列表。"
        }
        return "$action，请稍后重试。"
    }

    private fun exportSelectedArrangement(uri: Uri, id: String? = selectedArrangementId) {
        val stored = arrangements.firstOrNull { it.id == id } ?: run { log("待导出的编排已不存在"); return }
        documentOperation {
            try {
                withContext(Dispatchers.IO) {
                    val raw = arrangementStorage.rawJson(stored.id)
                    val output = contentResolver.openOutputStream(uri, "wt") ?: error("无法创建目标文件")
                    output.bufferedWriter(Charsets.UTF_8).use { it.write(raw) }
                }
                arrangementMessage = "已导出「${stored.arrangement.name}」"
                log(arrangementMessage!!)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { arrangementMessage = "导出失败：${e.message}"; log(arrangementMessage!!) }
        }
    }

    private fun shareArrangement(stored: StoredArrangement) = documentOperation {
        try {
            val file = withContext(Dispatchers.IO) {
                ArrangementShareFiles.prepare(File(cacheDir, "shared-arrangements"), stored, arrangementStorage.rawJson(stored.id))
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.arrangements", file)
            val share = Intent(Intent.ACTION_SEND).setType("application/json")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newUri(contentResolver, file.name, uri) }
            startActivity(Intent.createChooser(share, "分享灯光编排"))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { arrangementMessage = "分享失败：${e.message}"; log(arrangementMessage!!) }
    }

    private fun deleteArrangement(id: String) {
        if (selectedArrangementId == id) stopArrangement()
        documentOperation {
            try {
                withContext(Dispatchers.IO) { arrangementStorage.delete(id) }
                refreshArrangements()
                log("已删除工程")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { log("删除编排失败：${e.message}") }
        }
    }

    private fun selectArrangement(id: String) {
        if (id == selectedArrangementId) return
        stopArrangement()
        arrangementMessage = null
        selectedArrangementId = arrangements.firstOrNull { it.id == id }?.id
        arrangementPositionMs = 0L
        activeArrangementEventKey = null
        arrangementEffectLabel = null
        rrnnLastCue = null
        rrnnLastFrame = null
        resolveOutput.reset()
    }

    private fun openArrangementVideo() {
        openVideoUrl(selectedArrangement()?.videoUrl)
    }

    private fun openVideoUrl(url: String?) {
        runCatching {
            val launched = launchArrangementVideo(url) { link ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link).normalizeScheme()))
            }
            if (!launched) log("这个编排没有关联视频链接")
        }.onFailure { log("无法打开视频链接：${it.message}") }
    }

    private fun playArrangement() {
        if (biliFollower != null) {
            toggleBiliPlayback()
            return
        }
        if (::stickEffects.isInitialized) stickEffects.stop()
        val project = selectedArrangement() ?: run {
            log("请先导入 Resolve Cue 或灯光工程")
            return
        }
        if (arrangementPlaying) return
        if (followActive) {
            log("跟随运行中，先停止跟随再手动播放")
            return
        }
        if (musicActive) stopMusicCapture(false)
        if (arrangementPositionMs >= project.durationMs) arrangementPositionMs = 0L
        arrangementAnchorPositionMs = arrangementPositionMs
        arrangementAnchorElapsedMs = SystemClock.elapsedRealtime()
        arrangementPlaying = true
        startArrangementForegroundService()
        renderArrangementPosition(project, arrangementPositionMs, forceOutput = true)
        uiHandler.removeCallbacks(arrangementTicker)
        uiHandler.post(arrangementTicker)
        if (deviceState != LightStickController.State.CONNECTED) log("编排开始：当前仅显示本机预览，连接荧光棒后会同步控制设备")
    }

    private fun pauseArrangement() {
        if (biliFollower != null) {
            toggleBiliPlayback()
            return
        }
        if (followActive) stopFollowCapture()
        val project = selectedArrangement()
        if (arrangementPlaying) {
            arrangementPositionMs = (arrangementAnchorPositionMs + SystemClock.elapsedRealtime() - arrangementAnchorElapsedMs)
                .coerceAtMost(project?.durationMs ?: Long.MAX_VALUE)
        }
        arrangementPlaying = false
        uiHandler.removeCallbacks(arrangementTicker)
        stopArrangementForegroundService()
        controller.cancelTimelineFrames()
        if (selectedStored()?.resolve != null) {
            resolveOutput.reset()
            setCurrentPreviewColor("#000000")
            if (controller.state == LightStickController.State.CONNECTED) {
                controller.setKeepAlive(false)
                controller.sendColorFrame(0, 0, 0)
            }
        } else if (project != null) renderArrangementPosition(project, arrangementPositionMs, forceOutput = true)
    }

    private fun stopArrangement() {
        stopBiliFollow()
        if (followActive) stopFollowCapture()
        arrangementPlaying = false
        uiHandler.removeCallbacks(arrangementTicker)
        stopArrangementForegroundService()
        arrangementPositionMs = 0L
        activeArrangementEventKey = null
        arrangementEffectLabel = null
        effectHandler.removeCallbacks(effectTicker)
        setCurrentPreviewColor("#000000")
        if (::controller.isInitialized && controller.state == LightStickController.State.CONNECTED) {
            controller.cancelTimelineFrames()
            if (selectedStored()?.resolve != null) {
                controller.setKeepAlive(false)
                controller.sendColorFrame(0, 0, 0)
            } else if (selectedStored()?.rrnn != null) controller.shutdownOff() else controller.setColor(0, 0, 0, 0x04)
        }
        rrnnLastCue = null
        rrnnLastFrame = null
        resolveOutput.reset()
    }

    private fun seekArrangement(positionMs: Long) {
        val stored = selectedStored() ?: return
        val project = stored.arrangement
        biliFollower?.let {
            followNotice = if (it.seekTo(positionMs)) null else "请在 B 站内拖动进度。"
            return
        }
        if (followActive) {
            stopFollowCapture()
            log("已退出跟随，手动定位")
        }
        val seekStartedAt = SystemClock.uptimeMillis()
        arrangementPositionMs = positionMs.coerceIn(0L, project.durationMs)
        if (arrangementPlaying) {
            arrangementAnchorPositionMs = arrangementPositionMs
            arrangementAnchorElapsedMs = SystemClock.elapsedRealtime()
            uiHandler.removeCallbacks(arrangementTicker)
            if (arrangementPositionMs >= project.durationMs) {
                arrangementPlaying = false
                stopArrangementForegroundService()
            }
        }
        renderArrangementPosition(project, arrangementPositionMs, forceOutput = true)
        if (arrangementPlaying) {
            uiHandler.postAtTime(arrangementTicker, seekStartedAt + stored.timing.nextDelayMs(arrangementPositionMs))
        }
    }

    private fun stopArrangementForManualControl() {
        if (::stickEffects.isInitialized) stickEffects.stop()
        stopBiliFollow()
        controller.cancelTimelineFrames()
        if (arrangementPlaying || activeArrangementEventKey != null) stopArrangement()
    }

    private fun startArrangementForegroundService(biliFollow: Boolean = false): Boolean {
        if (deviceState != LightStickController.State.CONNECTED) return false
        val intent = Intent(this, ArrangementPlaybackService::class.java)
            .putExtra(ArrangementPlaybackService.EXTRA_BILI_FOLLOW, biliFollow)
        if (!biliFollow) intent.putExtra(ArrangementPlaybackService.EXTRA_TITLE, selectedArrangement()?.name ?: "灯光编排")
        try {
            startForegroundService(intent)
            return true
        } catch (_: SecurityException) {
            log("蓝牙权限已变化，请重新授权后播放")
        } catch (_: IllegalStateException) {
            log("后台保活暂不可用，请回到应用后重新播放")
        }
        return false
    }

    private fun stopArrangementForegroundService() {
        stopService(Intent(this, ArrangementPlaybackService::class.java))
    }

    private fun renderArrangementPosition(
        project: LightingArrangement,
        positionMs: Long,
        forceOutput: Boolean = false,
    ) {
        val stored = selectedStored()
        if (forceOutput) controller.cancelTimelineFrames()
        stored?.resolve?.let {
            renderResolvePosition(it, positionMs, forceOutput)
            return
        }
        val rrnn = stored?.rrnn
        if (rrnn != null) {
            renderRrnnPosition(rrnn, positionMs, forceOutput)
            return
        }
        val event = project.activeEventAt(positionMs)
        arrangementEffectLabel = event?.effect?.label ?: "编排空段"
        val token = event?.let { "${it.trackId}:${it.id}:${it.effect.id}" }
        val color = event?.let { sampleArrangementEvent(it, positionMs) } ?: "#000000"
        val colorChanged = color != previewColor
        setCurrentPreviewColor(color)

        val changed = forceOutput || token != activeArrangementEventKey
        if (changed) {
            activeArrangementEventKey = token
            effectHandler.removeCallbacks(effectTicker)
            if (musicActive) stopMusicCapture(false)
            if (controller.state == LightStickController.State.CONNECTED) {
                val frame = when (event?.effect) {
                    ArrangementEffect.BLINK, ArrangementEffect.FAST_BLINK -> StickProtocol.flash(event.color, flashByte(event))
                    ArrangementEffect.BREATHE -> StickProtocol.breathe(event.color, event.breatheGear ?: 5)
                    else -> StickProtocol.color(color)
                }
                controller.sendTimelineFrame(frame)
            }
        } else if (colorChanged && (event?.effect == ArrangementEffect.FADE || event?.effect == ArrangementEffect.GRADIENT) &&
            controller.state == LightStickController.State.CONNECTED
        ) {
            controller.sendTimelineFrame(StickProtocol.color(color))
        }
    }

    private fun renderResolvePosition(sheet: ResolveCueSheet, positionMs: Long, force: Boolean) {
        val sample = sheet.sample(positionMs)
        arrangementEffectLabel = when {
            sample.state == ResolveLightState.BLACK -> "黑场"
            sample.gradient -> "渐变"
            sample.state.mode == "breathing" -> "呼吸"
            sample.state.mode == "flash" -> "闪烁"
            else -> "常亮"
        }
        setCurrentPreviewColor(sample.state.color)
        // Seek/import can update a preview while paused; only explicit playback/follow emits cues.
        if (!arrangementPlaying && !followActive && positionMs < sheet.durationMs) return
        val state = resolveOutput.next(sample, SystemClock.elapsedRealtime(), force) ?: return
        if (controller.state != LightStickController.State.CONNECTED) return
        val frame = when (state.mode) {
            "breathing" -> StickProtocol.breathe(state.color, state.speed ?: 5)
            "flash" -> StickProtocol.flash(state.color, state.speed ?: 6)
            else -> StickProtocol.color(state.color)
        }
        controller.sendTimelineFrame(frame)
    }

    // ---------- RRNN 回放（jiaoben.js Gate 语义：帧去重 + cue 边界强发 + 空段 OFF） ----------

    private var rrnnLastCue: RrnnCue? = null
    private var rrnnLastFrame: ByteArray? = null

    private fun renderRrnnPosition(payload: RrnnPayload, positionMs: Long, force: Boolean) {
        val t = positionMs / 1000.0
        val cue = StageCompile.active(payload.fxs, t)
        if (cue == null || cue.type == "off") {
            arrangementEffectLabel = "黑场"
            setCurrentPreviewColor("#000000")
            val off = StageCompile.OFF
            if (force || rrnnLastCue != null || !off.contentEquals(rrnnLastFrame)) {
                rrnnLastCue = null
                rrnnLastFrame = off
                if (::controller.isInitialized && controller.state == LightStickController.State.CONNECTED) {
                    controller.sendTimelineFrame(off)
                }
            }
            return
        }
        val frame = StageCompile.compileAt(cue, t)
        arrangementEffectLabel = rrnnEffectLabel(cue, frame)
        setCurrentPreviewColor(frame.hex)
        val bytes = StageCompile.pack(frame)
        val boundary = cue !== rrnnLastCue
        if (force || boundary || !bytes.contentEquals(rrnnLastFrame)) {
            rrnnLastCue = cue
            rrnnLastFrame = bytes
            if (::controller.isInitialized && controller.state == LightStickController.State.CONNECTED) {
                val wireFrame = when (frame.cmd) {
                    0x03 -> StickProtocol.flash(frame.hex, frame.freqByte ?: 6)
                    0x04 -> StickProtocol.breathe(frame.hex, frame.freqByte ?: 5)
                    0x00 -> bytes
                    else -> StickProtocol.color(frame.hex)
                }
                controller.sendTimelineFrame(wireFrame)
            }
        }
    }

    private fun rrnnEffectLabel(cue: RrnnCue, frame: StageCompile.CompiledFrame): String = when {
        frame.multiColor -> "彩色闪烁"
        cue.type == "flash" -> "闪烁"
        cue.type == "breathe" -> "呼吸"
        cue.type == "gradient" -> "渐变"
        cue.type == "rainbow" -> "彩虹"
        cue.type == "pulse" -> "脉冲"
        cue.type == "strobe" -> "频闪"
        cue.type == "color" -> "常亮"
        else -> "灯光"
    }

    private fun sampleArrangementEvent(event: ArrangementEvent, positionMs: Long): String {
        if (positionMs < event.startMs || positionMs >= event.endMs || event.effect == ArrangementEffect.OFF) return "#000000"
        val elapsed = positionMs - event.startMs
        val phase = when (event.effect) {
            ArrangementEffect.BLINK, ArrangementEffect.FAST_BLINK ->
                (elapsed.toDouble() * effectiveFlashHz(event) / 1_000.0) % 1.0
            ArrangementEffect.BREATHE -> {
                val rate = breatheGearHz(event.breatheGear ?: 5)
                if (rate != null) (elapsed.toDouble() * rate / 1_000.0) % 1.0
                else (elapsed % event.periodMs).toDouble() / event.periodMs.toDouble()
            }
            else -> (elapsed % event.periodMs).toDouble() / event.periodMs.toDouble()
        }
        val base = (1..6 step 2).map { offset -> event.color.substring(offset, offset + 2).toInt(16) }
        val factor = when (event.effect) {
            ArrangementEffect.SOLID, ArrangementEffect.BREATHE -> 1.0
            ArrangementEffect.BLINK -> if (phase < .5) 1.0 else 0.0
            ArrangementEffect.FAST_BLINK -> if (phase < .5) 1.0 else 0.0
            ArrangementEffect.FADE -> elapsed.toDouble() / (event.durationMs - 1L).coerceAtLeast(1L)
            ArrangementEffect.GRADIENT -> if (phase < .5) phase * 2.0 else (1.0 - phase) * 2.0
            ArrangementEffect.OFF -> 0.0
        }.coerceIn(0.0, 1.0)
        val amount = if (event.effect == ArrangementEffect.BREATHE) {
            .12 + .88 * (.5 - .5 * sin(2.0 * PI * phase - PI / 2.0))
        } else factor
        return "#" + base.joinToString("") { "%02X".format((it * amount).toInt().coerceIn(0, 255)) }
    }

    private fun flashByte(event: ArrangementEvent): Int = event.flashHz?.let { hz ->
        (52.05 / hz.coerceIn(0.5, 10.0)).roundToInt().coerceIn(5, 255)
    } ?: if (event.effect == ArrangementEffect.FAST_BLINK) 10 else 6

    private fun effectiveFlashHz(event: ArrangementEvent): Double = 52.05 / flashByte(event).toDouble()

    private fun breatheGearHz(gear: Int): Double? {
        val measured = listOf(3 to 0.590, 4 to 0.780, 5 to 0.977, 6 to 1.165, 8 to 1.579,
            10 to 1.935, 12 to 2.310, 15 to 3.000, 20 to 3.750)
        if (gear < measured.first().first || gear > measured.last().first) return null
        val pair = measured.zipWithNext().firstOrNull { (left, right) -> gear in left.first..right.first } ?: return null
        val (left, right) = pair
        val ratio = (gear - left.first).toDouble() / (right.first - left.first)
        return left.second + (right.second - left.second) * ratio
    }


    private fun setBaseColor(hex: String) {
        runCatching {
            lastWheelDragFrameAt = null
            selectedBaseColor = StickProtocol.normalizeColor(hex)
            wheelColorChosen = true
            applyWheelColor()
        }.onFailure { log(it.message ?: "颜色无效") }
    }

    private fun updateColorBrightness(value: Int) {
        brightness = value.coerceIn(0, 100)
        currentMode = 1
        stickEffects.setBrightness(brightness, finished = false)
        setCurrentPreviewColor(StickProtocol.scaleColor(selectedBaseColor, brightness))
    }

    private fun dragBaseColor(hex: String) {
        selectedBaseColor = StickProtocol.normalizeColor(hex)
        wheelColorChosen = true
        val now = SystemClock.uptimeMillis()
        val last = lastWheelDragFrameAt
        if (last == null || now - last >= StickEffects.COLOR_DRAG_INTERVAL_MS) {
            lastWheelDragFrameAt = now
            applyWheelColor()
        } else if (!musicActive) {
            setCurrentPreviewColor(StickProtocol.scaleColor(selectedBaseColor, brightness))
        }
    }

    private fun finishColorDrag() {
        if (lastWheelDragFrameAt == null) return
        lastWheelDragFrameAt = null
        applyWheelColor()
    }

    private fun applyWheelColor() {
        if (musicActive) {
            musicWheelColor = selectedBaseColor
            renderMusicFrame()
            return
        }
        // Picking from blackout turns the light back on using the chosen color.
        applyEffect(currentMode.takeIf { it in 1..8 } ?: 1, selectedBaseColor)
    }

    private fun selectStickPreset(preset: StickPreset, wheelColor: String? = null) {
        runCatching { stickEffects.select(preset, stickPresets, wheelColor) }
            .onFailure { log(it.message ?: "无法应用灯效") }
    }

    private fun chooseEffect(mode: Int) {
        lastWheelDragFrameAt = null
        applyEffect(mode, selectedBaseColor.takeIf { wheelColorChosen })
    }

    /** Apple Music 播放/暂停大钮：灯亮着则熄灭，已熄灭则恢复常亮；律动激活时先停止律动。 */
    private fun onMainToggle() {
        when {
            musicActive -> stopMusicCapture(true)
            currentMode == 0 -> applyEffect(1)
            else -> applyEffect(0)
        }
    }

    private fun searchDevices() = withBluetooth(forScan = true) { controller.startScan() }

    private fun connect(candidate: StickCandidate) = withBluetooth { controller.connect(candidate) }

    private fun disconnectDevice() {
        stickEffects.disconnect()
        stopMusicCapture(false, restoreColor = false)
        effectHandler.removeCallbacks(effectTicker)
        controller.disconnect()
    }

    private fun applyEffect(mode: Int, wheelColor: String? = null) {
        val previousPreset = stickEffects.activePreset.takeIf { wheelColor != null && currentMode == mode }
        effectHandler.removeCallbacks(effectTicker)
        stickEffects.stop()
        stopArrangementForManualControl()
        stopMusicCapture(false, restoreColor = false)
        controller.setKeepAlive(false)
        currentMode = mode
        when (mode) {
            0 -> {
                setCurrentPreviewColor("#000000")
                if (controller.state == LightStickController.State.CONNECTED) controller.setColor(0, 0, 0, 0x04)
            }
            1 -> {
                stickEffects.restore(selectedBaseColor, brightness)
                stickEffects.setColor(selectedBaseColor)
            }
            2 -> {
                selectStickPreset(stickPresets.firstOrNull { it.colorType == StickColorType.RANDOM }
                    ?: StickPreset("随机", "#000000", StickColorType.RANDOM), wheelColor)
            }
            3 -> selectStickPreset(previousPreset ?: stickPresets.firstOrNull { it.colorType == StickColorType.FLASH }
                ?: StickPreset("闪烁", selectedBaseColor, StickColorType.FLASH, 10), wheelColor)
            4 -> applyHardwareEffect(0x03, 6)
            5 -> selectStickPreset(previousPreset ?: stickPresets.firstOrNull { it.colorType == StickColorType.BREATHE }
                ?: StickPreset("呼吸", selectedBaseColor, StickColorType.BREATHE, 5), wheelColor)
            7 -> selectStickPreset(previousPreset ?: stickPresets.firstOrNull { it.colorType == StickColorType.RAINBOW }
                ?: StickPreset("彩环", selectedBaseColor, StickColorType.RAINBOW, 500), wheelColor)
            6, 8 -> {
                effectColors = when {
                    wheelColor == null -> StickEffects.RAINBOW_COLORS
                    mode == 8 -> listOf(wheelColor)
                    else -> StickEffects.paletteStartingWith(wheelColor)
                }
                effectTick = 0
                if (controller.state == LightStickController.State.CONNECTED) controller.setKeepAlive(true)
                effectTicker.run()
            }
        }
    }

    private fun applyHardwareEffect(command: Int, frequency: Int) {
        val color = StickProtocol.normalizeColor(selectedBaseColor)
        setCurrentPreviewColor(color)
        if (controller.state == LightStickController.State.CONNECTED) controller.setHardwareEffect(command, color, frequency)
    }

    private fun randomMusicColor(): String = musicPaletteColor((Math.random() * musicPalette.size).toInt())

    private fun musicPaletteColor(index: Int): String {
        val (red, green, blue) = musicPalette[index]
        return "#%02X%02X%02X".format(red, green, blue)
    }

    private fun scaleColor(hex: String, factor: Float): String {
        val value = hex.removePrefix("#")
        return "#" + (0..4 step 2).joinToString("") { offset ->
            val channel = floor(value.substring(offset, offset + 2).toInt(16) * factor.coerceIn(0f, 1f)).toInt()
            "%02X".format(channel)
        }
    }

    private fun colorComponent(hex: String, offset: Int): Int = hex.removePrefix("#").substring(offset, offset + 2).toInt(16)

    private fun setCurrentPreviewColor(hex: String) {
        previewColor = hex.uppercase(Locale.ROOT)
    }

    private fun startMusicCapture() {
        stopArrangementForManualControl()
        if (controller.state != LightStickController.State.CONNECTED) {
            log("请先搜索并连接 IAG 荧光棒")
            activeTab = 3
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            log("系统播放音频捕获需要 Android 10 或更高版本")
            return
        }
        ensureCapturePerms {
            pendingRecordRefId = ""
            pendingManualFollow = false
            pendingCaptureMode = CaptureService.MODE_MUSIC
            val manager = getSystemService(MediaProjectionManager::class.java)
            log("请求 Android 系统播放音频捕获授权（不启用麦克风音源）")
            runCatching { startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE) }
                .onFailure { captureAuthorizationPending = false; log("无法请求系统音频捕获授权：${it.message}") }
        }
    }

    private fun stopMusicCapture(userAction: Boolean, restoreColor: Boolean = true) {
        if (!musicActive) return
        musicActive = false
        captureSessionId = null
        musicHandler.removeCallbacks(musicColorTicker)
        stopService(Intent(this, CaptureService::class.java))
        if (currentMode == 99) {
            currentMode = 1
            val color = scaleColor(selectedBaseColor, brightness / 100f)
            setCurrentPreviewColor(color)
            if (restoreColor && controller.state == LightStickController.State.CONNECTED) controller.setColorHex(color)
        }
        if (userAction) log("音乐调光已停止")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_ENABLE_BLUETOOTH -> {
                if (resultCode == RESULT_OK) bluetoothActionAfterEnable?.invoke() else log("蓝牙未开启")
                bluetoothActionAfterEnable = null
            }
            REQUEST_CAPTURE -> {
                captureAuthorizationPending = false
                if (resultCode != RESULT_OK || data == null) {
                    if (pendingManualFollow || pendingCaptureMode == CaptureService.MODE_SYNC) {
                        followNotice = "未允许系统播放音频捕获，可继续手动播放编排。"
                    }
                    pendingRecordRefId = ""
                    pendingManualFollow = false
                    log("系统播放音频捕获授权被拒绝")
                    return
                }
                lifecycleScope.launch {
                    refreshJob?.join()
                    startCaptureService(resultCode, data)
                }
            }
        }
    }

    private fun newCaptureIntent(): Intent {
        captureSessionId = java.util.UUID.randomUUID().toString()
        return Intent(this, CaptureService::class.java).putExtra(CaptureService.EXTRA_SESSION_ID, captureSessionId)
    }

    private fun startCaptureService(resultCode: Int, data: Intent) {
        val recordRefId = pendingRecordRefId
        pendingRecordRefId = ""
        val manualFollow = pendingManualFollow
        pendingManualFollow = false
        if (biliFollower != null) return
        runCatching {
            val kind = CaptureRouting.resolve(pendingCaptureMode, recordRefId, manualFollow)
            if (kind == CaptureKind.REFERENCE) {
                startRecordCapture(resultCode, data, recordRefId)
                return@runCatching
            }
            if (kind == CaptureKind.MANUAL_FOLLOW) {
                startManualFollowCapture(resultCode, data)
                return@runCatching
            }
            if (kind == CaptureKind.FOLLOW) {
                startFollowCapture(resultCode, data)
                return@runCatching
            }
            currentMode = 99
            musicActive = true
            latestMusicLevel = 0
            musicPaletteIndex = -1
            musicWheelColor = selectedBaseColor.takeIf { wheelColorChosen }
            controller.setKeepAlive(true)
            musicHandler.removeCallbacks(musicColorTicker)
            musicHandler.post(musicColorTicker)
            val serviceIntent = newCaptureIntent()
                .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(CaptureService.EXTRA_DATA, data)
                .putExtra(CaptureService.EXTRA_MODE, pendingCaptureMode)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            log("音乐调光已启动：读取系统播放音频，不使用麦克风")
        }.onFailure {
            if (followActive) stopFollowCapture() else stopMusicCapture(false)
            log("启动捕获失败：${it.message}")
        }
    }

    // ---------- 视频跟随 ----------

    private fun chooseBiliFollow() {
        if (!canRequestFollowPermission()) return
        val project = selectedStored() ?: return
        if (BiliMediaSessionFollower.hasAccess(this)) {
            startBiliFollow(project)
            return
        }
        biliSettingsProjectId = project.id
        biliSettingsReturned = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val component = ComponentName(this, BiliNotificationListenerService::class.java).flattenToString()
            val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component)
            if (runCatching { biliSettingsLauncher.launch(detail) }.isSuccess) return
        }
        runCatching { biliSettingsLauncher.launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            .onFailure {
                biliSettingsProjectId = null
                followNotice = "无法打开系统设置。可在系统设置中搜索「通知使用权」。"
            }
    }

    private fun finishBiliSettings() {
        if (!biliSettingsReturned || !arrangementsLoaded) return
        val projectId = biliSettingsProjectId
        biliSettingsProjectId = null
        biliSettingsReturned = false
        val project = selectedStored()?.takeIf { it.id == projectId } ?: return
        if (BiliMediaSessionFollower.hasAccess(this)) startBiliFollow(project)
        else followNotice = "未开启通知使用权。仍可手动播放或选择音频跟随。"
    }

    private fun startBiliFollow(project: StoredArrangement, offsetMs: Long = 0L) {
        if (captureAuthorizationPending || recordingRefId != null) {
            followNotice = "请先完成系统授权或停止录制参考指纹。"
            return
        }
        if (project != selectedStored() || project.arrangement.durationMs <= 0L) return
        stopBiliFollow()
        stopFollowCapture()
        stopMusicCapture(false, restoreColor = false)
        stickEffects.stop()
        uiHandler.removeCallbacks(arrangementTicker)
        stopArrangementForegroundService()
        arrangementPlaying = false
        resetBiliOutputPhase()

        biliProject = project
        val follower = BiliMediaSessionFollower(
            applicationContext,
            uiHandler,
            project.arrangement.durationMs,
            arrangementPositionMs,
            BiliVideoRef.parse(project.arrangement.videoUrl)?.let { ref ->
                project.rrnn?.let { ref.copy(page = it.page) } ?: ref
            },
            offsetMs,
            project.timing::nextDelayMs,
            ::applyBiliReading,
        )
        biliFollower = follower
        follower.start()
        updateBiliPlaybackService()
    }

    private fun toggleBiliPlayback() {
        followNotice = if (biliFollower?.togglePlayback() == true) null else "请在 B 站内控制播放。"
    }

    private fun adjustFollowOffset(deltaMs: Long) {
        val follower = biliFollower
        if (follower != null) follower.adjustOffset(deltaMs)
        else followEngine?.let { followOffsetMs = it.adjustOffset(deltaMs) }
    }

    private fun applyBiliReading(reading: BiliFollowReading) {
        val project = biliProject ?: return
        if (reading.status == BiliFollowStatus.ACCESS_REVOKED) {
            stopBiliFollow()
            followNotice = "通知使用权已撤销，跟随已停止。"
            return
        }
        val wasPlaying = arrangementPlaying
        val previous = biliReading
        biliReading = reading
        arrangementPlaying = reading.status == BiliFollowStatus.PLAYING
        if (reading.forceOutput || (wasPlaying && !arrangementPlaying)) resetBiliOutputPhase()
        if (reading.emitFrame) {
            renderArrangementPosition(project.arrangement, reading.positionMs, reading.forceOutput)
        }
        arrangementPositionMs = reading.positionMs
        if (previous?.status != reading.status) followNotice = null
    }

    private fun resetBiliOutputPhase() {
        effectHandler.removeCallbacks(effectTicker)
        controller.setKeepAlive(false)
        controller.cancelTimelineFrames()
        activeArrangementEventKey = null
        rrnnLastCue = null
        rrnnLastFrame = null
        resolveOutput.reset()
    }

    private fun updateBiliPlaybackService() {
        if (biliFollower == null) return
        if (deviceState != LightStickController.State.CONNECTED) {
            if (controller.reconnecting) return
            stopBiliPlaybackService()
        } else if (inForeground && !biliPlaybackServiceStarted) {
            biliPlaybackServiceStarted = startArrangementForegroundService(biliFollow = true)
        }
    }

    private fun stopBiliPlaybackService() {
        if (!biliPlaybackServiceStarted) return
        biliPlaybackServiceStarted = false
        stopArrangementForegroundService()
    }

    private fun stopBiliFollow() {
        biliSettingsProjectId = null
        followNotice = null
        val follower = biliFollower ?: return
        biliFollower = null
        follower.stop()
        biliProject = null
        biliReading = null
        arrangementPlaying = false
        resetBiliOutputPhase()
        stopBiliPlaybackService()
    }

    private fun biliStatusUi(reading: BiliFollowReading): AmFollowStatus = when (reading.status) {
        BiliFollowStatus.PLAYING -> AmFollowStatus("B站跟随", Color(0xFF34C759))
        BiliFollowStatus.PAUSED -> AmFollowStatus("已暂停", Color(0xFFFF9500))
        BiliFollowStatus.ENDED -> AmFollowStatus("已结束", Color(0xFF8E8E93))
        BiliFollowStatus.VIDEO_MISMATCH -> AmFollowStatus("视频不符", Color(0xFFFF3B30))
        else -> AmFollowStatus("等待", Color(0xFF8E8E93))
    }

    private fun biliHint(reading: BiliFollowReading): String = when (reading.status) {
        BiliFollowStatus.WAITING_FOR_LISTENER -> "正在重新连接通知服务。若持续失败，可在系统设置里重新开启 IAG 的通知使用权。"
        BiliFollowStatus.ACCESS_REVOKED -> "通知使用权已撤销。"
        BiliFollowStatus.NO_SESSION -> "请在正式版 B 站播放与编排对应的视频。"
        BiliFollowStatus.MULTIPLE_SESSIONS -> "发现多个 B 站播放会话，关闭其他窗口后会自动跟随。"
        BiliFollowStatus.VIDEO_MISMATCH -> "B 站提供的视频标识与编排不符，已停止输出。"
        BiliFollowStatus.NO_POSITION -> "B 站暂未提供可信进度。可在 B 站暂停再继续，等它发布进度。"
        BiliFollowStatus.BUFFERING -> "B 站缓冲中，已保持当前位置。"
        BiliFollowStatus.STOPPED -> "B 站已停止播放，已保持当前位置。"
        BiliFollowStatus.ENDED -> "已到编排末尾。"
        BiliFollowStatus.PLAYING, BiliFollowStatus.PAUSED ->
            "B 站可能不提供视频标识，请播放与当前编排对应的视频。"
    }

    private fun onFollowToggle() {
        if (biliFollower != null) {
            stopBiliFollow()
        } else if (followActive) {
            stopFollowCapture()
            log("跟随已停止，转手动播放")
            if (arrangementPlaying) {
                arrangementAnchorPositionMs = arrangementPositionMs
                arrangementAnchorElapsedMs = SystemClock.elapsedRealtime()
                uiHandler.removeCallbacks(arrangementTicker)
                uiHandler.post(arrangementTicker)
            }
        } else {
            followNotice = null
            showFollowDialog = true
        }
    }

    private fun canRequestFollowPermission(): Boolean {
        if (captureAuthorizationPending || biliSettingsProjectId != null || recordingRefId != null) {
            followNotice = "请先完成系统授权或停止录制参考指纹。"
            return false
        }
        return true
    }

    private fun startFollow() {
        if (!canRequestFollowPermission()) return
        val project = selectedStored() ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            followNotice = "系统播放音频捕获需要 Android 10 或更高版本。"
            return
        }
        if (hasAudioPermission()) {
            requestFollowProjection(project.arrangement)
            return
        }

        audioPermissionProject = project
        captureAuthorizationPending = true
        val history = getSharedPreferences("permission_requests", Context.MODE_PRIVATE)
        val permission = Manifest.permission.RECORD_AUDIO
        runCatching {
            if (history.getBoolean("record_audio_requested", false) && !shouldShowRequestPermissionRationale(permission)) {
                audioSettingsLauncher.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            } else {
                history.edit().putBoolean("record_audio_requested", true).apply()
                audioPermissionLauncher.launch(permission)
            }
        }.onFailure {
            audioPermissionProject = null
            captureAuthorizationPending = false
            followNotice = "无法打开系统录音授权。可在应用详情的「权限」中查看。"
        }
    }

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun finishAudioPermissionRequest() {
        val project = audioPermissionProject ?: return
        audioPermissionProject = null
        captureAuthorizationPending = false
        if (project != selectedStored()) return
        if (hasAudioPermission()) {
            requestFollowProjection(project.arrangement)
        } else {
            followNotice = "未允许录音。可继续手动播放或用通知使用权跟随 B 站。"
        }
    }

    private fun requestFollowProjection(project: LightingArrangement) {
        stopBiliFollow()
        stickEffects.stop()
        effectHandler.removeCallbacks(effectTicker)
        val refId = LibrarySync.refIdFor(project.videoUrl, project.name)
        val hasRef = File(filesDir, "ref_$refId.bin").exists()
        if (musicActive) stopMusicCapture(false)
        captureAuthorizationPending = true
        pendingRecordRefId = ""
        pendingManualFollow = !hasRef
        pendingCaptureMode = if (hasRef) CaptureService.MODE_SYNC else CaptureService.MODE_MUSIC
        pendingFollowRefId = if (hasRef) refId else ""
        val manager = getSystemService(MediaProjectionManager::class.java)
        log(if (hasRef) "请求系统播放音频捕获授权（跟随模式）" else "无参考指纹库，进入手动对齐跟随")
        runCatching { startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE) }
            .onFailure {
                captureAuthorizationPending = false
                followNotice = "无法打开系统播放音频捕获授权。"
            }
    }

    private fun startFollowCapture(resultCode: Int, data: Intent) {
        followActive = true
        followOffsetMs = 0L
        followEngine = FollowEngine(
            handler = uiHandler,
            durationMs = { selectedArrangement()?.durationMs ?: 0L },
            onUpdate = ::updateFollowPosition,
            onState = { followState = it },
        ).also { it.start() }
        arrangementPlaying = true
        startArrangementForegroundService()
        if (deviceState != LightStickController.State.CONNECTED) {
            log("跟随开始：仅本机预览，连接荧光棒后同步控制设备")
        }
        val serviceIntent = newCaptureIntent()
            .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
            .putExtra(CaptureService.EXTRA_MODE, CaptureService.MODE_SYNC)
            .putExtra(CaptureService.EXTRA_VIDEO_ID, pendingFollowRefId)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
        log("跟随已启动：正在聆听音频寻找咬合…")
    }

    /** 手动对齐跟随（无指纹库降级）：武装监听，视频出声瞬间从当前进度开始外推。 */
    /** 参考指纹录制：把工程视频在 B 站完整播放一遍，录下 IAGREF1；之后跟随升级为自动对齐（可拖动）。 */
    private fun startRecordRef(stored: StoredArrangement) {
        stopBiliFollow()
        stickEffects.stop(); effectHandler.removeCallbacks(effectTicker)
        selectArrangement(stored.id)
        if (followActive) stopFollowCapture()
        if (musicActive) stopMusicCapture(false)
        val refId = LibrarySync.refIdFor(stored.arrangement.videoUrl, stored.arrangement.name)
        ensureCapturePerms {
            pendingManualFollow = false
            pendingRecordRefId = refId
            pendingCaptureMode = CaptureService.MODE_RECORD
            val manager = getSystemService(MediaProjectionManager::class.java)
            log("请求音频捕获授权（录制参考指纹）")
            runCatching { startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE) }
                .onFailure { captureAuthorizationPending = false; log("无法请求系统音频捕获授权：${it.message}") }
        }
    }

    private fun stopRecordRef() {
        if (recordingRefId == null) return
        log("参考录制停止，正在保存…")
        recordingRefId = null
        // Accept this session's final save result; a later start installs a new identity.
        stopService(Intent(this, CaptureService::class.java))
    }

    private fun startRecordCapture(resultCode: Int, data: Intent, refId: String) {
        recordingRefId = refId
        val serviceIntent = newCaptureIntent()
            .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
            .putExtra(CaptureService.EXTRA_MODE, CaptureService.MODE_RECORD)
            .putExtra(CaptureService.EXTRA_VIDEO_ID, refId)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
        log("参考录制中：请在 B 站把这首视频完整播放一遍（勿静音/暂停），录完再点「停止录制」")
    }

    private fun startManualFollowCapture(resultCode: Int, data: Intent) {
        followActive = true
        followManual = true
        followOffsetMs = 0L
        followEngine = FollowEngine(
            handler = uiHandler,
            durationMs = { selectedArrangement()?.durationMs ?: 0L },
            onUpdate = ::updateFollowPosition,
            onState = { followState = it },
        ).also { it.startArmed(arrangementPositionMs) }
        arrangementPlaying = true
        startArrangementForegroundService()
        if (deviceState != LightStickController.State.CONNECTED) {
            log("跟随（手动）：仅本机预览，连接荧光棒后同步控制设备")
        }
        val serviceIntent = newCaptureIntent()
            .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
            .putExtra(CaptureService.EXTRA_MODE, CaptureService.MODE_MUSIC)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
        log("监听已开启：播放视频后从当前进度开始跟随")
    }

    private fun stopFollowCapture() {
        if (!followActive) return
        followActive = false
        captureSessionId = null
        followManual = false
        followEngine?.stop()
        followState = null
        stopService(Intent(this, CaptureService::class.java))
    }

    private fun updateFollowPosition(posMs: Long, hard: Boolean) {
        val project = selectedArrangement() ?: run {
            stopFollowCapture()
            return
        }
        val pos = posMs.coerceIn(0L, project.durationMs)
        arrangementPositionMs = pos
        arrangementAnchorPositionMs = pos
        arrangementAnchorElapsedMs = SystemClock.elapsedRealtime()
        renderArrangementPosition(project, pos, forceOutput = hard)
        if (project.durationMs > 0 && pos >= project.durationMs) {
            log("跟随：播放完成")
            stopFollowCapture()
            stopArrangement()
        }
    }

    private fun followStatusUi(state: FollowState?, manual: Boolean = false): AmFollowStatus? = when (state) {
        FollowState.WAITING -> AmFollowStatus(if (manual) "监听中" else "等待", Color(0xFF8E8E93))
        FollowState.LOCKED -> AmFollowStatus(if (manual) "手动" else "已咬合", Color(0xFF34C759))
        FollowState.HOLD -> AmFollowStatus("保持", Color(0xFFFF9500))
        FollowState.LOST -> AmFollowStatus("失配", Color(0xFFFF3B30))
        null -> null
    }

    private fun withBluetooth(forScan: Boolean = false, action: () -> Unit) {
        val required = when {
            Build.VERSION.SDK_INT >= 31 -> buildList {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                if (forScan) add(Manifest.permission.BLUETOOTH_SCAN)
            }
            forScan -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> emptyList()
        }
        val permissions = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        requestPermissionsOrContinue(permissions) {
            if (forScan && Build.VERSION.SDK_INT < 31) {
                val location = getSystemService(LocationManager::class.java)
                val enabled = if (Build.VERSION.SDK_INT >= 28) location?.isLocationEnabled == true
                    else location?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
                        location?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
                if (!enabled) {
                    log("此 Android 版本搜索附近蓝牙设备需要开启系统定位。")
                    return@requestPermissionsOrContinue
                }
            }
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            if (adapter == null) {
                log("手机不支持蓝牙")
            } else if (!adapter.isEnabled) {
                bluetoothActionAfterEnable = action
                runCatching { startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQUEST_ENABLE_BLUETOOTH) }
                    .onFailure {
                        bluetoothActionAfterEnable = null
                        log("无法打开蓝牙设置：${it.message}")
                    }
            } else action()
        }
    }

    private fun ensureCapturePerms(action: () -> Unit) {
        if (captureAuthorizationPending) { log("请先完成当前系统授权"); return }
        if (Build.VERSION.SDK_INT < 29) {
            log("系统播放音频捕获需要 Android 10 或更高版本")
            return
        }
        captureAuthorizationPending = true
        val permissions = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissionsOrContinue(permissions, action)
    }

    private fun requestPermissionsOrContinue(permissions: List<String>, action: () -> Unit) {
        if (permissions.isEmpty()) runPermissionAction(action) else {
            pendingPermissionAction = action
            requestPermissions(permissions.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    private fun runPermissionAction(action: () -> Unit) {
        try { action() }
        catch (_: SecurityException) {
            captureAuthorizationPending = false
            log("权限已变化，请重新授权后操作")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        val action = pendingPermissionAction
        pendingPermissionAction = null
        val requiredGranted = grantResults.isNotEmpty() && permissions.indices.all { index ->
            (Build.VERSION.SDK_INT >= 33 && permissions[index] == Manifest.permission.POST_NOTIFICATIONS) ||
                grantResults.getOrNull(index) == PackageManager.PERMISSION_GRANTED
        }
        if (requiredGranted) {
            if (action != null) runPermissionAction(action) else { captureAuthorizationPending = false; log("权限已更新，请重新选择操作") }
        } else { captureAuthorizationPending = false; log("必要权限未授予，操作无法继续") }
    }

    private fun log(message: String) {
        val line = "${clock.format(Date())}  $message"
        runOnUiThread {
            logLines.addLast(line)
            while (logLines.size > 8) logLines.removeFirst()
            logText = logLines.joinToString("\n")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", activeTab)
        outState.putString("projectId", selectedArrangementId)
        outState.putLong("position", arrangementPositionMs)
        outState.putString("baseColor", selectedBaseColor)
        outState.putInt("brightness", brightness)
        outState.putString("captureMode", pendingCaptureMode)
        outState.putString("followRef", pendingFollowRefId)
        outState.putString("recordRef", pendingRecordRefId)
        outState.putBoolean("manualFollow", pendingManualFollow)
        outState.putBoolean("capturePending", captureAuthorizationPending && audioPermissionProject == null)
        outState.putString("exportId", pendingExportId)
        outState.putString("biliSettingsProjectId", biliSettingsProjectId)
        outState.putString("biliFollowProjectId", biliProject?.id ?: restoreBiliProjectId)
        outState.putLong("biliFollowOffset", biliReading?.offsetMs ?: restoreBiliOffsetMs)
        outState.putStringArrayList("incomingUris", ArrayList(pendingImports.map { it.uri.toString() }))
        outState.putStringArrayList("incomingIds", ArrayList(pendingImports.map { it.requestId }))
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        inForeground = true
        biliFollower?.refresh()
        updateBiliPlaybackService()
    }

    override fun onPause() {
        inForeground = false
        super.onPause()
    }

    override fun onStop() {
        glassSettings.save(applicationContext)
        super.onStop()
    }

    override fun onDestroy() {
        stopBiliFollow()
        if (::stickEffects.isInitialized) stickEffects.disconnect()
        incomingImportJob?.cancel()
        arrangementPlaying = false
        uiHandler.removeCallbacks(arrangementTicker)
        stopArrangementForegroundService()
        stopMusicCapture(false)
        effectHandler.removeCallbacksAndMessages(null)
        musicHandler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(captureReceiver) }
        runCatching { unregisterReceiver(realignReceiver) }
        followEngine?.stop()
        if (followActive || recordingRefId != null) stopService(Intent(this, CaptureService::class.java))
        if (::controller.isInitialized) controller.close()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 100
        private const val REQUEST_CAPTURE = 200
        private const val REQUEST_ENABLE_BLUETOOTH = 201
    }
}
