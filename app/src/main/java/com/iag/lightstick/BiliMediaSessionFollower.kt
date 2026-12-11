package com.iag.lightstick

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat

class BiliNotificationListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        connectedListener = this
        onConnectionChanged?.invoke()
    }

    override fun onListenerDisconnected() {
        if (connectedListener === this) {
            connectedListener = null
            onConnectionChanged?.invoke()
        }
    }

    override fun onDestroy() {
        onListenerDisconnected()
        super.onDestroy()
    }

    companion object {
        private var connectedListener: BiliNotificationListenerService? = null
        internal val connected: Boolean get() = connectedListener != null
        internal var onConnectionChanged: (() -> Unit)? = null
    }
}

/** All callbacks, permission checks and timeline updates run on the main looper. */
internal class BiliMediaSessionFollower(
    context: Context,
    private val handler: Handler,
    durationMs: Long,
    initialPositionMs: Long,
    expectedVideo: BiliVideoRef?,
    initialOffsetMs: Long,
    private val nextDelayMs: (Long, Float) -> Long,
    private val onReading: (BiliFollowReading) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listener = listenerComponent(appContext)
    private val timeline = BiliMediaTimeline(durationMs, initialPositionMs, expectedVideo, initialOffsetMs, SystemClock::elapsedRealtime)
    private var running = false
    private var observingSessions = false
    private var binding: SessionBinding? = null
    private var lastReading: BiliFollowReading? = null
    private var destroyedToken: MediaSession.Token? = null
    private var nextSession = 0L
    private var lastRebindAt: Long? = null
    private var pendingSeek: Runnable? = null
    private val connectionChanged: () -> Unit = ::refresh
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { refresh() }
    private val tick = Runnable { publish() }
    private val healthCheck = object : Runnable {
        override fun run() {
            refresh()
            if (running) handler.postDelayed(this, HEALTH_CHECK_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        BiliNotificationListenerService.onConnectionChanged = connectionChanged
        refresh()
        if (running) handler.postDelayed(healthCheck, HEALTH_CHECK_MS)
    }

    fun refresh() = refresh(null, null)

    private fun refresh(producer: SessionBinding?, callbackSample: BiliPlaybackSample?) {
        if (!running) return
        if (access(appContext) == false) {
            stop()
            timeline.block(BiliFollowStatus.ACCESS_REVOKED)
            timeline.read(timeline.generation, null)?.let(onReading)
            return
        }
        // MediaSessionManager authorizes the enabled component. The service binding callback
        // can be late or absent on some devices, even when the session query already works.
        if (!BiliNotificationListenerService.connected) requestRebind()
        val candidates = runCatching {
            manager.getActiveSessions(listener)
                .filter { it.packageName == BILI_PACKAGE }
                .distinctBy { it.sessionToken }
        }.getOrElse {
            requestRebind()
            detachSessionListener()
            block(BiliFollowStatus.WAITING_FOR_LISTENER)
            return
        }
        if (!observingSessions) {
            observingSessions = runCatching {
                manager.addOnActiveSessionsChangedListener(sessionsChanged, listener, handler)
            }.isSuccess
        }
        if (candidates.none { it.sessionToken == destroyedToken }) destroyedToken = null
        val target = candidates.singleOrNull()
        if (target == null || target.sessionToken == destroyedToken) {
            block(if (candidates.size > 1) BiliFollowStatus.MULTIPLE_SESSIONS else BiliFollowStatus.NO_SESSION)
            return
        }
        synchronize(target, producer, callbackSample)
    }

    fun adjustOffset(deltaMs: Long) {
        refresh()
        if (!running) return
        timeline.adjustOffset(deltaMs)
        publish()
    }

    fun togglePlayback(): Boolean {
        val current = binding ?: return false
        return runCatching {
            val state = current.controller.playbackState ?: return false
            val playing = state.state == PlaybackState.STATE_PLAYING
            val action = if (playing) PlaybackState.ACTION_PAUSE else PlaybackState.ACTION_PLAY
            if (state.actions and (action or PlaybackState.ACTION_PLAY_PAUSE) == 0L) return false
            if (playing) current.controller.transportControls.pause() else current.controller.transportControls.play()
            true
        }.getOrDefault(false)
    }

    fun seekTo(positionMs: Long): Boolean {
        val current = binding ?: return false
        val reading = lastReading ?: return false
        if (reading.status == BiliFollowStatus.VIDEO_MISMATCH) return false
        val actions = runCatching { current.controller.playbackState?.actions }.getOrNull() ?: return false
        if (actions and PlaybackState.ACTION_SEEK_TO == 0L) return false
        cancelPendingSeek()
        pendingSeek = Runnable {
            pendingSeek = null
            if (binding === current) runCatching {
                current.controller.transportControls.seekTo((positionMs - reading.offsetMs).coerceAtLeast(0L))
            }
        }.also { handler.postDelayed(it, SEEK_DEBOUNCE_MS) }
        return true
    }

    private fun requestRebind() {
        val now = SystemClock.elapsedRealtime()
        if (lastRebindAt?.let { now - it < REBIND_INTERVAL_MS } == true) return
        lastRebindAt = now
        runCatching { NotificationListenerService.requestRebind(listener) }
    }

    fun stop() {
        running = false
        if (BiliNotificationListenerService.onConnectionChanged === connectionChanged) {
            BiliNotificationListenerService.onConnectionChanged = null
        }
        handler.removeCallbacks(tick)
        handler.removeCallbacks(healthCheck)
        detachSessionListener()
        detachController()
        timeline.block(BiliFollowStatus.NO_SESSION)
        lastReading = null
    }

    private fun synchronize(
        controller: MediaController,
        producer: SessionBinding?,
        callbackSample: BiliPlaybackSample?,
    ) {
        val current = binding?.takeIf { it.controller.sessionToken == controller.sessionToken }
            ?: attachController(controller) ?: return
        val (source, observed) = runCatching {
            val metadata = current.controller.metadata
            val id = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
            BiliMediaSource(
                session = current.serial,
                mediaId = id?.takeIf { it.length <= 160 && opaqueMediaId.matches(it) },
                videoFromId = BiliVideoRef.parse(id),
                videoFromUri = BiliVideoRef.parse(metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)),
            ) to current.controller.playbackState?.asSample(fromQuery = true)
        }.getOrElse {
            block(BiliFollowStatus.NO_SESSION)
            return
        }
        val oldGeneration = timeline.generation
        val oldState = current.sample
        if (current.source != null && current.source != source) {
            // Keep this callback registered: a fresh playback state can already be queued
            // behind metadata for the new video. Discard samples from the prior source.
            current.previousSourceSample = current.lastRawSample
            current.awaitingFreshPlayback = true
            current.sample = null
            cancelPendingSeek()
        }
        current.source = source
        timeline.select(source)
        // The getter can seed an already playing session. Prefer raw callbacks because the
        // framework may project the getter's position, including when the raw value is unknown.
        val previousRaw = current.previousSourceSample
        val freshCallback = current === producer && callbackSample?.kind == observed?.kind &&
            (previousRaw == null || callbackSample != null &&
                (callbackSample.updatedAtMs > previousRaw.updatedAtMs ||
                    callbackSample.updatedAtMs == previousRaw.updatedAtMs && callbackSample != previousRaw))
        current.sample = when {
            freshCallback -> {
                current.awaitingFreshPlayback = false
                current.previousSourceSample = null
                val lastRaw = current.lastRawSample
                if (callbackSample != null && (lastRaw == null || callbackSample.updatedAtMs >= lastRaw.updatedAtMs)) {
                    current.lastRawSample = callbackSample
                }
                callbackSample
            }
            observed?.kind != BiliPlaybackKind.PLAYING -> observed
            current.awaitingFreshPlayback -> null
            else -> current.sample?.takeIf { it.kind == BiliPlaybackKind.PLAYING } ?: observed
        }
        // A delayed callback with unchanged data does not reset the short playback timer.
        if (current.sample != oldState || oldGeneration != timeline.generation) publish()
    }

    private fun attachController(controller: MediaController): SessionBinding? {
        detachController()
        val next = SessionBinding(controller, ++nextSession)
        binding = next
        if (runCatching { controller.registerCallback(next.callback, handler) }.isSuccess) return next
        block(BiliFollowStatus.NO_SESSION)
        return null
    }

    private fun publish() {
        if (!running) return
        val tickStartedAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(tick)
        val sample = binding?.sample
        val reading = timeline.read(timeline.generation, sample) ?: return
        val previous = lastReading
        lastReading = reading
        if (reading != previous || reading.emitFrame) onReading(reading)
        if (running && sample != null && reading.status == BiliFollowStatus.PLAYING) {
            handler.postAtTime(tick, tickStartedAt + nextDelayMs(reading.positionMs, sample.speed))
        }
    }

    private fun block(reason: BiliFollowStatus) {
        detachController()
        timeline.block(reason)
        publish()
    }

    private fun detachSessionListener() {
        if (!observingSessions) return
        observingSessions = false
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionsChanged) }
    }

    private fun cancelPendingSeek() {
        pendingSeek?.let(handler::removeCallbacks)
        pendingSeek = null
    }

    private fun detachController() {
        cancelPendingSeek()
        val old = binding ?: return
        binding = null
        runCatching { old.controller.unregisterCallback(old.callback) }
    }

    private inner class SessionBinding(val controller: MediaController, val serial: Long) {
        var source: BiliMediaSource? = null
        var sample: BiliPlaybackSample? = null
        var lastRawSample: BiliPlaybackSample? = null
        var previousSourceSample: BiliPlaybackSample? = null
        var awaitingFreshPlayback = false
        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (binding === this@SessionBinding) refresh(this@SessionBinding, state?.asSample())
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                if (binding === this@SessionBinding) refresh()
            }

            override fun onSessionDestroyed() {
                if (binding !== this@SessionBinding) return
                destroyedToken = controller.sessionToken
                block(BiliFollowStatus.NO_SESSION)
            }
        }
    }

    companion object {
        private const val BILI_PACKAGE = "tv.danmaku.bili"
        private const val HEALTH_CHECK_MS = 650L
        private const val REBIND_INTERVAL_MS = 6_000L
        private const val SEEK_DEBOUNCE_MS = 100L
        private val opaqueMediaId = Regex("[A-Za-z0-9][A-Za-z0-9:_-]*")

        private fun listenerComponent(context: Context) =
            ComponentName(context, BiliNotificationListenerService::class.java)

        fun hasAccess(context: Context): Boolean = access(context) == true

        private fun access(context: Context): Boolean? {
            val component = listenerComponent(context)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    context.getSystemService(NotificationManager::class.java)
                        .isNotificationListenerAccessGranted(component)
                } else {
                    // The session query still checks the exact component on API 26.
                    context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
                }
            }.getOrNull()
        }

        private fun PlaybackState.asSample(fromQuery: Boolean = false) = BiliPlaybackSample(
            kind = when (state) {
                PlaybackState.STATE_PLAYING -> BiliPlaybackKind.PLAYING
                PlaybackState.STATE_PAUSED -> BiliPlaybackKind.PAUSED
                PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING,
                PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING,
                PlaybackState.STATE_SKIPPING_TO_NEXT, PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
                PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> BiliPlaybackKind.BUFFERING
                PlaybackState.STATE_STOPPED -> BiliPlaybackKind.STOPPED
                else -> BiliPlaybackKind.UNKNOWN
            },
            positionMs = position,
            updatedAtMs = lastPositionUpdateTime,
            speed = playbackSpeed,
            projected = fromQuery && state == PlaybackState.STATE_PLAYING,
        )
    }
}
