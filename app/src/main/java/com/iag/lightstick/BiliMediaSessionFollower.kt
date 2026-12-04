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
    private val onReading: (BiliFollowReading) -> Unit,
) {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listener = listenerComponent(appContext)
    private val timeline = BiliMediaTimeline(durationMs, initialPositionMs, expectedVideo, SystemClock::elapsedRealtime)
    private var running = false
    private var observingSessions = false
    private var binding: SessionBinding? = null
    private var lastReading: BiliFollowReading? = null
    private var destroyedToken: MediaSession.Token? = null
    private var nextSession = 0L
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
        if (!hasAccess(appContext)) {
            stop()
            timeline.block(BiliFollowStatus.ACCESS_REVOKED)
            timeline.read(timeline.generation, null)?.let(onReading)
            return
        }
        if (!BiliNotificationListenerService.connected) {
            detachSessionListener()
            block(BiliFollowStatus.WAITING_FOR_LISTENER)
            return
        }
        if (!observingSessions) {
            observingSessions = runCatching {
                manager.addOnActiveSessionsChangedListener(sessionsChanged, listener, handler)
            }.isSuccess
        }
        val candidates = runCatching {
            manager.getActiveSessions(listener)
                .filter { it.packageName == BILI_PACKAGE }
                .distinctBy { it.sessionToken }
        }.getOrElse {
            block(BiliFollowStatus.WAITING_FOR_LISTENER)
            return
        }
        if (candidates.none { it.sessionToken == destroyedToken }) destroyedToken = null
        val target = candidates.singleOrNull()
        if (target == null || target.sessionToken == destroyedToken) {
            block(if (candidates.size > 1) BiliFollowStatus.MULTIPLE_SESSIONS else BiliFollowStatus.NO_SESSION)
            return
        }
        synchronize(target, producer, callbackSample)
    }

    fun beginConfirmation(): Long? {
        refresh()
        if (!running) return null
        val reading = lastReading ?: return null
        if (!reading.canConfirm) return null
        if (reading.confirmed) {
            timeline.invalidate()
            publish()
        }
        return timeline.generation
    }

    fun confirm(generation: Long) {
        refresh()
        if (!running) return
        val reading = lastReading ?: return
        if (reading.generation == generation && timeline.confirm(reading)) publish()
    }

    fun adjustOffset(deltaMs: Long) {
        refresh()
        if (!running) return
        timeline.adjustOffset(deltaMs)
        publish()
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
        var current = binding?.takeIf { it.controller.sessionToken == controller.sessionToken }
            ?: attachController(controller) ?: return
        val (source, observed) = runCatching {
            val metadata = current.controller.metadata
            val id = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
            BiliMediaSource(
                session = current.serial,
                mediaId = id?.takeIf { it.length <= 160 && opaqueMediaId.matches(it) },
                videoFromId = BiliVideoRef.parse(id),
                videoFromUri = BiliVideoRef.parse(metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)),
            ) to current.controller.playbackState?.asSample()
        }.getOrElse {
            block(BiliFollowStatus.NO_SESSION)
            return
        }
        val oldGeneration = timeline.generation
        if (current.source != null && current.source != source) {
            // A callback already queued for the previous video must not seed the new video.
            current = attachController(controller) ?: return
        }
        val oldState = current.sample
        current.source = source.copy(session = current.serial)
        timeline.select(source.copy(session = current.serial))
        // The framework getter can extrapolate an unknown (-1) playing position into a
        // positive position. Only the raw playback callback can start a playing anchor.
        current.sample = if (observed?.kind == BiliPlaybackKind.PLAYING) {
            if (producer === current) callbackSample?.takeIf { it.kind == BiliPlaybackKind.PLAYING }
            else oldState?.takeIf { it.kind == BiliPlaybackKind.PLAYING }
        } else {
            observed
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
        handler.removeCallbacks(tick)
        val reading = timeline.read(timeline.generation, binding?.sample) ?: return
        lastReading = reading
        onReading(reading)
        if (running && reading.status == BiliFollowStatus.PLAYING) {
            handler.postDelayed(tick, POSITION_UPDATE_MS)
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

    private fun detachController() {
        val old = binding ?: return
        binding = null
        runCatching { old.controller.unregisterCallback(old.callback) }
    }

    private inner class SessionBinding(val controller: MediaController, val serial: Long) {
        var source: BiliMediaSource? = null
        var sample: BiliPlaybackSample? = null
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
        private const val POSITION_UPDATE_MS = 33L
        private const val HEALTH_CHECK_MS = 650L
        private val opaqueMediaId = Regex("[A-Za-z0-9][A-Za-z0-9:_-]*")

        private fun listenerComponent(context: Context) =
            ComponentName(context, BiliNotificationListenerService::class.java)

        fun hasAccess(context: Context): Boolean {
            val component = listenerComponent(context)
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    context.getSystemService(NotificationManager::class.java)
                        .isNotificationListenerAccessGranted(component)
                } else {
                    // On API 26 the framework authorizes getActiveSessions for the exact listener.
                    context.getSystemService(MediaSessionManager::class.java).getActiveSessions(component)
                    true
                }
            }.getOrDefault(false)
        }

        private fun PlaybackState.asSample() = BiliPlaybackSample(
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
        )
    }
}
