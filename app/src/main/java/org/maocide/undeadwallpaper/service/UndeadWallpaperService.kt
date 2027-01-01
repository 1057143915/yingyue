// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2025-2026 maocide

package org.maocide.undeadwallpaper.service

import org.maocide.undeadwallpaper.BuildConfig

import org.maocide.undeadwallpaper.data.LibraryStore
import org.maocide.undeadwallpaper.data.PlaylistManager
import org.maocide.undeadwallpaper.data.PreferencesManager
import org.maocide.undeadwallpaper.data.ProgressStore
import org.maocide.undeadwallpaper.data.VideoFileManager
import org.maocide.undeadwallpaper.model.BackdropMode
import org.maocide.undeadwallpaper.model.BufferConfig
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.model.StartTime
import org.maocide.undeadwallpaper.model.StatusBarColor
import org.maocide.undeadwallpaper.render.ClipSpec
import org.maocide.undeadwallpaper.render.FrameClipRing
import org.maocide.undeadwallpaper.render.RenderGeometryCalculator
import org.maocide.undeadwallpaper.utils.ColorMathHelper
import org.maocide.undeadwallpaper.utils.FileLogger
import org.maocide.undeadwallpaper.utils.HapticHelper

import android.app.WallpaperColors
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import org.maocide.undeadwallpaper.input.HomeGestureController
import org.maocide.undeadwallpaper.ui.HudOverlay
import org.maocide.undeadwallpaper.ui.MainActivity
import org.maocide.undeadwallpaper.ui.PlaybackOverlayController
import org.maocide.undeadwallpaper.ui.SeekTouchStrip
import java.io.File
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.service.wallpaper.WallpaperService
import android.view.Display
import android.view.MotionEvent


import android.view.Surface
import android.view.SurfaceHolder
import androidx.core.content.ContextCompat
import android.util.Log
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.RawResourceDataSource
import org.maocide.undeadwallpaper.R
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maocide.undeadwallpaper.event.WallpaperEvent
import org.maocide.undeadwallpaper.event.WallpaperEventBus
import org.maocide.undeadwallpaper.input.WallpaperGestureManager
import org.maocide.undeadwallpaper.model.VideoSettings
import org.maocide.undeadwallpaper.kinetic.KineticTransformPipeline
import org.maocide.undeadwallpaper.model.KineticEffectType


import kotlin.math.log
import org.maocide.undeadwallpaper.player.WallpaperPlayer
import org.maocide.undeadwallpaper.player.WallpaperPlayerListener
import org.maocide.undeadwallpaper.player.BufferPolicyCalculator
import org.maocide.undeadwallpaper.render.GLVideoRenderer


class UndeadWallpaperService : WallpaperService() {

    companion object {
        private const val PARALLAX_FRAME_RATE_SETTLE_MS = 250L
    }

    override fun onCreate() {
        super.onCreate()
        // Warm up classes used by the playlist screen on a background thread so the first
        // double-tap open doesn't pay class-loading cost on the main thread.
        try {
            Thread {
                try {
                    // Load persisted media metadata so the playlist rows don't need probes.
                    try { org.maocide.undeadwallpaper.data.MediaMetaStore.preload(applicationContext) } catch (_: Throwable) {}
                    val cls = listOf(
                        "org.maocide.undeadwallpaper.ui.MainActivity",
                        "org.maocide.undeadwallpaper.ui.PlaylistAdapter",
                        "org.maocide.undeadwallpaper.ui.AppUtils",
                        "org.maocide.undeadwallpaper.databinding.ActivityMainRandBinding",
                        "org.maocide.undeadwallpaper.databinding.ItemPlaylistVideoBinding",
                        "androidx.recyclerview.widget.RecyclerView",
                        "androidx.recyclerview.widget.GridLayoutManager",
                        "com.google.android.material.dialog.MaterialAlertDialogBuilder",
                        "androidx.constraintlayout.widget.ConstraintLayout"
                    )
                    val loader = javaClass.classLoader
                    for (name in cls) {
                        try { Class.forName(name, false, loader) } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {
                }
            }.start()
        } catch (_: Throwable) {
        }
    }

    override fun onCreateEngine(): Engine {
        return MyWallpaperEngine()
    }


    private inner class MyWallpaperEngine : Engine(), WallpaperPlayerListener {

        private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        // Lazy instantiation for performance reuse
        private val prefs by lazy { PreferencesManager(baseContext) }
        private val playlistManager by lazy { PlaylistManager(baseContext, prefs) }
        private val videoFileManager by lazy { VideoFileManager(baseContext) }
        private val libraryStore by lazy { LibraryStore(baseContext) }
        private val hudOverlay by lazy { HudOverlay(baseContext) }

        // Pending seek (set by "从指定位置播放" when the target is not ready yet).
        private var pendingSeekPath: String? = null
        private var pendingSeekMs: Long = -1L
        private var pendingSeekAt: Long = 0L
        // MIUI launcher signals its state through wallpaper zoom: 1.0 = settled home,
        // 0.7 = recents/overview open, 0.3 = transition to/from an app or home.
        @Volatile private var currentZoom: Float = 1.0f
        private var playbackOverlay: PlaybackOverlayController? = null
        private var seekTouchStrip: SeekTouchStrip? = null
        /** True from visibility=true until the launcher settles at zoom 1.0 (returning-home animation). */
        @Volatile private var returningHome: Boolean = false
        // 方案二 (in-wallpaper GL progress bar) state
        private val glProgressHandler = Handler(Looper.getMainLooper())
        private var glProgressRunning = false
        @Volatile private var glDragging = false
        @Volatile private var glPosMs: Long = 0L
        @Volatile private var glDurMs: Long = 0L
        @Volatile private var glDragFraction: Float = -1f
        private val glProgressRunnable = object : Runnable {
            override fun run() {
                glProgressHandler.removeCallbacks(this)
                if (prefs.getProgressOverlayMode() != "gl") { glProgressRunning = false; return }
                if (!isVisible || isPreview || fsm.state !is EngineState.Ready) {
                    glProgressRunning = false
                    return
                }
                if (!glDragging) {
                    serviceScope.launch {
                        try {
                            val pos = wallpaperPlayer.getCurrentPositionSuspend()
                            val rawDur = try { wallpaperPlayer.getDurationSuspend() } catch (_: Throwable) { 0L }
                            val dur = if (rawDur > 0L) rawDur else {
                                val k = PreferencesManager.uriToKey(loadedVideoUriString)
                                prefs.getVideoSettings(k).durationMs ?: 0L
                            }
                            if (dur > 0L && !glDragging) {
                                glPosMs = pos.coerceIn(0L, dur)
                                glDurMs = dur
                                renderer?.updateProgressBar(glPosMs, dur, -1L)
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
                if (glProgressRunning) glProgressHandler.postDelayed(this, 1000L)
            }
        }

        // Lightweight perf markers for swipe latency diagnosis (logcat tag: RandWallPerf)
        @Volatile private var perfSwipeAt: Long = 0L
        @Volatile private var perfSwipeLabel: String = ""

        private val homeGestureController by lazy {
            HomeGestureController(
                context = baseContext,
                prefs = prefs,
                callback = object : HomeGestureController.Callback {
                    override fun onNext() = switchRelative(+1)
                    override fun onPrev() = switchRelative(-1)
                    override fun onDeleteCurrent() = deleteCurrentVideoByGesture()
                    override fun onOpenPlaylist() = openPlaylistFromWallpaper()
                }
            )
        }

        // Links each video frame to its clip. Lives as long as the engine, so what it learns about the
        // device's timestamps survives surface changes.
        private val frameClips = FrameClipRing<ClipSpec>()

        // Clips currently bound to the player, in playback order. Main thread only.
        private var boundClips: List<ClipSpec> = emptyList()

        private val wallpaperPlayer = WallpaperPlayer(baseContext, frameClips, this)
        private val fsm = EngineFSM(baseContext)

        private fun processEvent(event: EngineEvent) {
            val effect = fsm.transition(event)
            when (effect) {
                is EngineEffect.StartInitialization -> {
                    renderer?.setThanatosisZeroDecoder(false)
                    initializePlayer(effect.lumaScale)
                }

                is EngineEffect.ApplyPlayWhenReady -> wallpaperPlayer.setPlayWhenReadyAsync(effect.play && !isRecentsSuspended())
                is EngineEffect.StartThanatosis -> handleThanatosis(effect.cause, effect.isZeroDecoder)
                is EngineEffect.RestoreThanatosis -> restoreThanatosis(effect.cause, effect.isZeroDecoder)
                is EngineEffect.StartRelease -> {
                    renderer?.setThanatosisZeroDecoder(false)
                    releasePlayer()
                }

                is EngineEffect.None -> { /* no-op */
                }
            }
        }

        @OptIn(UnstableApi::class)
        private fun handleThanatosis(cause: String, isZeroDecoder: Boolean) {
            FileLogger.e(TAG, "Entering THANATOSIS (Apparent Death). Cause: $cause, ZeroDecoder: $isZeroDecoder")

            playerSetupJob?.cancel()
            thanatosisJob?.cancel()
            transitionJob?.cancel()
            renderer?.setIsTransitioning(false)

            playbackWatchdog.stop()
            gestureManager.destroy()
            kineticPipeline.reset()
            frameRateController.clearParallaxBoost()
            frameRateController.onPlaybackCleared()
            ambientBackdropJob?.cancel()
            syncFrameRate()

            if (isZeroDecoder || wallpaperPlayer.getPlayerInstance() == null) {
                // Type B: Hardware decoders starved, player missing, OR GL renderer failed/released.
                // Release WallpaperPlayer to return VPU decoders to the OS and render static WebP texture.
                val previousRelease = playerReleaseJob
                playerReleaseJob = serviceScope.launch {
                    previousRelease?.join()
                    if (wallpaperPlayer.getPlayerInstance() != null) {
                        wallpaperPlayer.releaseAsync().join()
                    }
                }
                val activeRenderer = renderer
                if (activeRenderer != null) {
                    activeRenderer.setThanatosisZeroDecoder(true)
                } else {
                    val holder = surfaceHolder
                    serviceScope.launch(Dispatchers.IO) {
                        drawSoftwareThanatosisFrame(holder)
                    }
                }
            } else {
                // Type A: Media/container corruption with healthy VPU.
                renderer?.setThanatosisZeroDecoder(false)
                thanatosisJob = serviceScope.launch {
                    playerReleaseJob?.join()
                    if (!isActive || wallpaperPlayer.getPlayerInstance() == null) return@launch
                    playThanatosisClip()
                }
            }
        }

        /**
         * Shows Thanatosis again after its display was released (surface recreated, preview shown
         * again, GL lost). Same type as before; never loads a user video.
         */
        @OptIn(UnstableApi::class)
        private fun restoreThanatosis(cause: String, isZeroDecoder: Boolean) {
            FileLogger.w(TAG, "Restoring THANATOSIS display. Cause: $cause, ZeroDecoder: $isZeroDecoder")
            if (isZeroDecoder) {
                handleThanatosis(cause, isZeroDecoder = true)
                return
            }

            // Type A needs a decoder on the current surface. Without one, the next surface restores it.
            val holder = surfaceHolder
            if (holder == null || !holder.surface.isValid) {
                FileLogger.w(TAG, "No valid surface yet; Thanatosis will be restored when it is created.")
                return
            }
            if (renderer == null) {
                createAndAttachRenderer(holder)
            }
            renderer?.setThanatosisZeroDecoder(false)

            playerSetupJob?.cancel()
            thanatosisJob?.cancel()
            transitionJob?.cancel()
            thanatosisJob = serviceScope.launch {
                val built = buildPlayerOnVideoSurface(
                    playbackMode = PlaybackMode.LOOP,
                    bufferConfig = BufferConfig.DEFAULT,
                    stillWanted = { fsm.state.let { it is EngineState.Thanatosis && !it.isReleased } }
                )
                if (!built) return@launch
                playThanatosisClip()
            }
        }

        /**
         * Loops the bundled static clip on the current player, with a neutral look of its own so no
         * playlist clip's settings can end up on it.
         */
        @OptIn(UnstableApi::class)
        private fun playThanatosisClip() {
            // Loop raw thanatosis_static.mp4 directly via ExoPlayer without disk allocation.
            val thanatosisUri = RawResourceDataSource.buildRawResourceUri(R.raw.thanatosis_static)
            loadedVideoUriString = thanatosisUri.toString()

            val thanatosisClip = ClipSpec(
                uri = loadedVideoUriString,
                settings = VideoSettings(
                    fileName = loadedVideoUriString,
                    backdropMode = BackdropMode.SOLID_COLOR,
                    backdropColor = Color.BLACK
                )
            )
            boundClips = listOf(thanatosisClip)
            renderer?.setFallbackClip(thanatosisClip)

            wallpaperPlayer.setPlayWhenReadyAsync(false)

            val dataSourceFactory = DefaultDataSource.Factory(baseContext)
            val mediaSourceFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
            val mediaItem = MediaItem.Builder()
                .setUri(thanatosisUri)
                .setMediaId(thanatosisClip.uri)
                .setTag(thanatosisClip)
                .build()
            val mediaSource = mediaSourceFactory.createMediaSource(mediaItem)

            wallpaperPlayer.setRepeatModeAsync(Player.REPEAT_MODE_ALL)
            wallpaperPlayer.setMediaSourcesAsync(listOf(mediaSource), startPositionMs = 0L)
            wallpaperPlayer.prepareAsync()
            wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
        }

        /**
         * Software-Canvas Type B Thanatosis fallback used when OpenGL / EGL itself failed
         * to initialize and [GLVideoRenderer] has been detached from [holder].
         *
         * Draws the same `thanatosis_static_frame` asset as [ThanatosisOverlay] once
         * via CPU Canvas so GL initialization failures present a consistent fallback frame.
         */
        private fun drawSoftwareThanatosisFrame(holder: SurfaceHolder?) {
            if (holder == null || !holder.surface.isValid) return
            val canvas = try {
                holder.lockCanvas()
            } catch (e: Exception) {
                FileLogger.e(TAG, "Unable to lock software canvas for Thanatosis frame", e)
                null
            } ?: return

            var bitmap: Bitmap? = null
            try {
                bitmap = BitmapFactory.decodeResource(resources, R.drawable.thanatosis_static_frame)
                if (bitmap != null) {
                    val dstRect = Rect(0, 0, canvas.width, canvas.height)
                    canvas.drawBitmap(bitmap, null, dstRect, null)
                } else {
                    canvas.drawColor(Color.BLACK)
                }
            } finally {
                bitmap?.recycle()
                try {
                    holder.unlockCanvasAndPost(canvas)
                } catch (e: Exception) {
                    FileLogger.e(TAG, "Failed to post software Thanatosis canvas", e)
                }
            }
        }

        private var surfaceHolder: SurfaceHolder? = null
        private var playheadTime: Long = 0L
        private val TAG: String = javaClass.simpleName
        private var activeLumaScale: Float = 1.0f

        private var currentPlaybackMode = PlaybackMode.LOOP

        // Also written from the playback thread in onMediaItemTransition.
        @Volatile
        private var loadedVideoUriString = ""
        private var hasPlaybackCompleted = false

        private val frameRateController = SurfaceFrameRateController(
            scope = serviceScope,
            settleDelayMs = PARALLAX_FRAME_RATE_SETTLE_MS,
            target = object : SurfaceFrameRateTarget {
                override fun isSurfaceValid(): Boolean = surfaceHolder?.surface?.isValid == true

                override fun setFrameRate(frameRate: Float, compatibility: Int) {
                    val surface = surfaceHolder?.surface ?: return
                    if (!surface.isValid) return
                    surface.setFrameRate(
                        frameRate,
                        compatibility,
                        Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                    )
                    FileLogger.i(TAG, "Surface frame rate vote: rate=$frameRate, compatibility=$compatibility")
                }

                override fun setPresentationTimeEnabled(enabled: Boolean) {
                    renderer?.setPresentationTimeEnabled(enabled)
                }
            }
        )

        private var renderer: GLVideoRenderer? = null

        // Hardware Info

        private var playerSetupJob: kotlinx.coroutines.Job? = null
        private var thanatosisJob: kotlinx.coroutines.Job? = null
        private var transitionJob: kotlinx.coroutines.Job? = null
        private var playerReleaseJob: kotlinx.coroutines.Job? = null
        private var ambientBackdropJob: kotlinx.coroutines.Job? = null

        private val playbackWatchdog = PlaybackWatchdog(wallpaperPlayer.playbackDispatcher) {
            FileLogger.e(TAG, "Watchdog: STALL CONFIRMED. Restarting player.")
            processEvent(EngineEvent.InitializeRequested) // Force restart
        }

        // Touch Interaction State
        private var isCurrentlyListeningForTouch = true // Engine onCreate defaults to true

        private var surfaceWidth = 0
        private var surfaceHeight = 0

        private val kineticPipeline = KineticTransformPipeline(
            onDeltasUpdated = { deltas ->
                renderer?.publishKineticDeltas(deltas)
            },
            requestRender = {
                renderer?.requestRender()
            },
            onActiveStateChanged = { isActive ->
                frameRateController.onKineticActiveChanged(isActive)
            }
        )

        // Initialize gesture manager
        private val gestureManager = WallpaperGestureManager(
            context = baseContext,
            isDisplayActive = { isDefaultDisplay() && activeLumaScale > 0.0f },
            onKineticTouch = { x, y ->
                val triggered = kineticPipeline.onTouch(x, y, surfaceWidth, surfaceHeight)
                if (triggered && prefs.isKineticHapticsEnabled()) {
                    HapticHelper.performKineticImpactFeedback(applicationContext, kineticPipeline.effectType)
                }
            }
        )

        private fun isEnginePlayingVideo(): Boolean {
            val state = fsm.state
            return !hasPlaybackCompleted &&
                    state !is EngineState.Uninitialized &&
                    state !is EngineState.Releasing &&
                    !(state is EngineState.Thanatosis && state.isZeroDecoder)
        }

        private fun syncFrameRate() {
            frameRateController.sync(isVisible = isVisible, isPlayingVideo = isEnginePlayingVideo())
        }

        /**
         * Resets the internal playback timeline variables.
         * @param seekPlayerToStart If true, also forces the active ExoPlayer instance to rewind to the beginning.
         */
        private fun resetPlaybackTimeline(seekPlayerToStart: Boolean = false) {
            playheadTime = 0L
            hasPlaybackCompleted = false
            if (seekPlayerToStart) {
                wallpaperPlayer.seekToDefaultPositionAsync()
            }
        }

        /**
         * Retrieves VideoSettings for the provided uri String.
         * @param uriString the uri string of the video to get settings from.
         */
        private fun getSettingsForUri(uriString: String): VideoSettings {
            val key = PreferencesManager.uriToKey(uriString)
            val base = prefs.getVideoSettings(key)
            val override = prefs.getGlobalScalingMode()
            return if (override != null) base.copy(scalingMode = override) else base
        }

        private fun updateActiveVideoState(newUriString: String) {
            loadedVideoUriString = newUriString
            prefs.saveActiveVideoUri(newUriString)
        }

        private fun updateTouchListeningState() {
            val wantsTouchEvents = kineticPipeline.isEnabled || prefs.hasAnyHomeGestureEnabled()

            // ONLY tell the OS to change the touch state if it's different from the current state.
            if (isCurrentlyListeningForTouch != wantsTouchEvents) {
                // BUGFIX: We MUST update our local state flag BEFORE calling setTouchEventsEnabled.
                // On some Android devices, setTouchEventsEnabled triggers a synchronous updateSurface()
                // which instantly fires onVisibilityChanged -> initializePlayer -> updateTouchListeningState.
                // If we don't update the flag first, we enter an infinite recursion loop.
                isCurrentlyListeningForTouch = wantsTouchEvents
                setTouchEventsEnabled(wantsTouchEvents)
                FileLogger.i(TAG, "Touch events enabled changed to: $wantsTouchEvents")
            }
        }

        /**
         * Binds the gapless chunk that starts at the current clip. Every media item carries its [ClipSpec],
         * which is how GL later knows which settings belong to which frame.
         */
        @OptIn(UnstableApi::class)
        private suspend fun bindPlaylistToPlayer(keepCurrentPlayback: Boolean) {
            val dataSourceFactory = DefaultDataSource.Factory(baseContext)
            val mediaSourceFactory = ProgressiveMediaSource.Factory(dataSourceFactory)

            if (getMediaUri() == null) return

            // Read before replacing the sources: that resets the player's position.
            val point = if (keepCurrentPlayback) wallpaperPlayer.getPlaybackPointSuspend() else null
            val currentUri = point?.mediaId ?: loadedVideoUriString
            val startPositionMs = point?.positionMs ?: playheadTime

            // The seal covers the playlist and the URI, not the file behind it. A file that no longer has
            // its imported size was replaced or damaged: never play it, and never pick another one.
            if (!playlistManager.matchesImportedSize(currentUri)) {
                FileLogger.e(TAG, "Active video no longer matches its imported size. Entering Thanatosis.")
                processEvent(EngineEvent.EnterThanatosis("ACTIVE_VIDEO_MODIFIED", isZeroDecoder = false))
                return
            }

            val playlistUris = playlistManager.getPlaylistUris()

            // While frames can be matched to their clip, the whole sequence plays in one gapless chunk.
            // On devices where they can't, a chunk stops where the visual settings change.
            val chunkUris = playlistManager.getGaplessChunkUris(
                currentUri = currentUri,
                playbackMode = currentPlaybackMode,
                useTimestampSync = frameClips.state != FrameClipRing.State.UNSUPPORTED,
                playlistUris = playlistUris
            )

            // If the chunk is empty for some reason, fallback to the single current clip
            val urisToLoad = chunkUris.ifEmpty { listOf(currentUri) }

            val previousClips = boundClips
            val smartScaling = prefs.getGlobalScalingSetting() == "smart"
            val clips = urisToLoad.map { uri ->
                ClipSpec(uri = uri, settings = getSettingsForUri(uri)).apply {
                    backdrop = previousClips.firstOrNull { it.uri == uri }?.backdrop
                    this.smartScaling = smartScaling
                }
            }

            val mediaSources = clips.map { clip ->
                val mediaItem = MediaItem.Builder()
                    .setUri(clip.uri.toUri())
                    .setMediaId(clip.uri)
                    .setTag(clip)
                    .build()
                mediaSourceFactory.createMediaSource(mediaItem)
            }

            // Full-Playlist Loop Optimization:
            // If the chunk we built contains every video in the playlist,
            // we can safely enable ExoPlayer's internal REPEAT_MODE_ALL. This gives perfect gapless looping
            // without ever hitting STATE_ENDED and incurring the manual flush pause.
            val canLoopAll = currentPlaybackMode == PlaybackMode.LOOP_ALL
                    && playlistUris.isNotEmpty() && chunkUris.size == playlistUris.size

            // Single-Item Shuffle Optimization:
            // With only 1 video in the playlist, shuffling has no sequence to regenerate.
            // We can safely loop it seamlessly instead of hitting STATE_ENDED and re-initializing the decoder.
            // NOTE: Multi-video SHUFFLE (> 1) MUST hit STATE_ENDED with REPEAT_MODE_OFF to regenerate a newly randomized sequence loop.
            val canLoopSingleVideoShuffle = currentPlaybackMode == PlaybackMode.SHUFFLE
                    && playlistUris.size == 1 && chunkUris.isNotEmpty()

            if (canLoopAll || canLoopSingleVideoShuffle) {
                wallpaperPlayer.setRepeatModeAsync(Player.REPEAT_MODE_ALL)
            } else if (currentPlaybackMode == PlaybackMode.LOOP_ALL || currentPlaybackMode == PlaybackMode.SHUFFLE) {
                wallpaperPlayer.setRepeatModeAsync(Player.REPEAT_MODE_OFF)
            }

            boundClips = clips
            renderer?.setFallbackClip(clips.first())
            onClipActive(clips.first())

            wallpaperPlayer.setMediaSourcesAsync(mediaSources, startPositionMs)

            // If the player died from a background buffer error on the deleted file,
            // setMediaSources won't automatically restart it. We MUST call prepare!
            // (If it's already playing, prepare() is a safe no-op).
            wallpaperPlayer.prepareAsync()
        }


        /**
         * Reloads the player immediately when the wallpaper is visible.
         * When hidden (e.g. behind fullscreen Settings while the UI preview holds a VPU decoder),
         * releases the stale player and defers initialization until [onVisibilityChanged] regains visibility.
         */
        private fun requestReinitOrDeferWhileHidden(reason: String) {
            resetPlaybackTimeline()
            if (isVisible) {
                processEvent(EngineEvent.InitializeRequested)
            } else {
                FileLogger.i(TAG, "$reason while hidden: releasing stale player and deferring init until visible.")
                loadedVideoUriString = ""
                processEvent(EngineEvent.ReleaseRequested)
            }
        }

        // Listen for internal configuration & playback events securely in-process
        private fun observeWallpaperEvents() {
            serviceScope.launch {
                WallpaperEventBus.events.collect { event ->
                    when (event) {
                        is WallpaperEvent.VideoUriChanged -> {
                            FileLogger.i(TAG, "Event received: Video uri changed, full re-initialization requested.")
                            resetPlaybackTimeline()
                            if (!isVisible) {
                                FileLogger.i(TAG, "Video uri changed while hidden: releasing stale player and deferring init until visible.")
                                loadedVideoUriString = ""
                            }
                            // The only event allowed to leave Thanatosis: the user picked a video.
                            processEvent(EngineEvent.UserVideoSelected(isVisible))
                            if (isVisible) notifyColorsChanged()
                        }

                        is WallpaperEvent.PlaybackModeChanged -> {
                            FileLogger.i(TAG, "Event received: Playback mode change, full re-initialization requested.")
                            requestReinitOrDeferWhileHidden("Playback mode changed")
                        }

                        is WallpaperEvent.StatusBarColorChanged -> {
                            FileLogger.i(TAG, "Event received: Color changed -> Update just sys colors.")
                            if (isVisible) notifyColorsChanged()
                        }

                        is WallpaperEvent.ThemeColorsChanged -> {
                            FileLogger.i(
                                TAG,
                                "Event received: Theme accent colors changed: (isVisible=$isVisible, isAnchorVideo=${event.isAnchorVideo}) -> Update sys colors."
                            )
                            if (isVisible && event.isAnchorVideo) {
                                notifyColorsChanged()
                            }
                        }

                        is WallpaperEvent.PlaylistReordered -> {
                            FileLogger.i(TAG, "Event received: Playlist reordered. Syncing ExoPlayer timeline.")
                            playlistManager.invalidateCache()
                            if (fsm.state is EngineState.Ready) {
                                bindPlaylistToPlayer(keepCurrentPlayback = true)
                            }
                        }

                        is WallpaperEvent.VideoSettingsChanged -> {
                            FileLogger.i(
                                TAG,
                                "Event received: Video settings changed for ${event.fileName}"
                            )
                            if (currentPlaybackMode == PlaybackMode.LOOP_ALL || currentPlaybackMode == PlaybackMode.SHUFFLE) {
                                requestReinitOrDeferWhileHidden("Video settings changed in playlist mode")
                            } else {
                                val activeFileName = PreferencesManager.uriToKey(loadedVideoUriString)
                                if (activeFileName == event.fileName) {
                                    activeBoundClip()?.let { clip ->
                                        clip.settings = getSettingsForUri(clip.uri)
                                        onClipActive(clip)
                                        renderer?.requestRender()
                                    }
                                }
                            }
                        }

                        is WallpaperEvent.KineticSettingsChanged -> {
                            FileLogger.i(TAG, "Event received: Kinetic settings changed.")
                            kineticPipeline.effectType = prefs.getKineticEffectType()
                            kineticPipeline.intensity = prefs.getKineticIntensity()
                            updateTouchListeningState()
                        }

                        is WallpaperEvent.ParallaxChanged -> {
                            FileLogger.i(TAG, "Event received: Parallax changed.")
                            if (!prefs.isParallaxEnabled()) {
                                frameRateController.resetParallaxTracking()
                                renderer?.setParallaxOffset(0f)
                            }
                            // Parallax can uncover a backdrop that wasn't needed before.
                            activeBoundClip()?.let { loadBackdrops(it) }
                        }

                        is WallpaperEvent.PlayRequested -> {
                            handlePlayRequested(event.path, event.seekMs)
                        }

                        is WallpaperEvent.SeekRequested -> {
                            val key = PreferencesManager.uriToKey(loadedVideoUriString)
                            if (key == event.path && fsm.state is EngineState.Ready) {
                                wallpaperPlayer.seekToAsync(event.positionMs.coerceAtLeast(0L))
                                wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
                            } else {
                                pendingSeekPath = event.path
                                pendingSeekMs = event.positionMs.coerceAtLeast(0L)
                                pendingSeekAt = System.currentTimeMillis()
                            }
                        }

                        is WallpaperEvent.SpeedChanged -> {
                            applySpeedForCurrentClip()
                        }

                        is WallpaperEvent.AudioSettingsChanged -> {
                            applyAudioSettingsToPlayer()
                        }

                        is WallpaperEvent.GestureSettingsChanged -> {
                            updateTouchListeningState()
                        }

                        is WallpaperEvent.PlaylistChanged -> {
                            // Playlist edits are picked up on the next select/reorder; active URI
                            // changes arrive as VideoUriChanged / PlayRequested.
                            playlistManager.invalidateCache()
                        }

                        is WallpaperEvent.ActiveVideoChanged -> {
                            // Informational event for the UI; nothing to do in the engine.
                        }

                        is WallpaperEvent.DisplayModeChanged -> {
                            FileLogger.i(TAG, "Event received: Global display mode changed.")
                            requestReinitOrDeferWhileHidden("Display mode changed")
                        }
                    }
                }
            }
        }

        // -----------------------------------------------------------------
        // Fork additions: home gestures, scheduling helpers, progress, audio
        // -----------------------------------------------------------------

        private fun showToast(text: String, durationMs: Long = 1200L) {
            Handler(Looper.getMainLooper()).post {
                try {
                    hudOverlay.show(text, durationMs)
                } catch (_: Throwable) {
                }
            }
        }

        private fun handlePlayRequested(path: String, seekMs: Long?) {
            val file = File(path)
            if (!file.isFile) {
                showToast("视频不存在")
                return
            }
            val targetKey = path
            val same = PreferencesManager.uriToKey(loadedVideoUriString) == targetKey
            if (same && fsm.state is EngineState.Ready) {
                if (seekMs != null) {
                    wallpaperPlayer.seekToAsync(seekMs.coerceAtLeast(0L))
                    wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
                } else {
                    resetPlaybackTimeline(seekPlayerToStart = true)
                    wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
                }
                if (isVisible) notifyColorsChanged()
                return
            }
            pendingSeekPath = if (seekMs != null) path else null
            pendingSeekMs = if (seekMs != null) seekMs.coerceAtLeast(0L) else -1L
            pendingSeekAt = System.currentTimeMillis()
            prefs.saveActiveVideoUri(PreferencesManager.keyToUri(path))
            resetPlaybackTimeline()
            if (!isVisible) {
                loadedVideoUriString = ""
            }
            processEvent(EngineEvent.UserVideoSelected(isVisible))
            if (isVisible) notifyColorsChanged()
        }

        /** True while the launcher is not settled on the home screen (recents, transitions). */
        private fun isRecentsSuspended(): Boolean {
            return isVisible && currentZoom < 0.95f
        }

        private fun startGlProgressTicker() {
            if (glProgressRunning) return
            glProgressRunning = true
            glProgressHandler.removeCallbacks(glProgressRunnable)
            glProgressHandler.post(glProgressRunnable)
        }

        private fun stopGlProgressTicker() {
            glProgressRunning = false
            glProgressHandler.removeCallbacks(glProgressRunnable)
        }

        /** Re-queries duration/position once at drag start so a still-unknown duration doesn't block. */
        private fun refreshGlProgressWhileDragging() {
            serviceScope.launch {
                try {
                    val pos = wallpaperPlayer.getCurrentPositionSuspend()
                    val rawDur = try { wallpaperPlayer.getDurationSuspend() } catch (_: Throwable) { 0L }
                    val k = PreferencesManager.uriToKey(loadedVideoUriString)
                    val dur = if (rawDur > 0L) rawDur else {
                        try { prefs.getVideoSettings(k).durationMs ?: 0L } catch (_: Throwable) { 0L }
                    }
                    if (dur > 0L) {
                        glDurMs = dur
                        if (glDragging) {
                            val frac = glDragFraction
                            if (frac >= 0f) {
                                val ms = (frac * dur).toLong().coerceIn(0L, dur)
                                renderer?.updateProgressBar(glPosMs, dur, ms)
                            } else {
                                renderer?.updateProgressBar(pos.coerceIn(0L, dur), dur, pos.coerceIn(0L, dur))
                            }
                        } else {
                            glPosMs = pos.coerceIn(0L, dur)
                            renderer?.updateProgressBar(glPosMs, dur, -1L)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Toggles the desktop progress bar according to the selected mode:
         * "overlay" = 方案一 floating window, "gl" = 方案二 drawn inside wallpaper GL layer, "off".
         */
        private fun updatePlaybackOverlay() {
            val mode = prefs.getProgressOverlayMode()
            val zoom = currentZoom
            // Show immediately when wallpaper becomes visible (including the return-to-home
            // transition), but hide immediately on any drop while already settled at home.
            val inRecents = zoom >= 0.55f && zoom < 0.98f
            val leavingHome = zoom < 0.55f && !returningHome
            val wantShow = mode != "off" &&
                    !isPreview &&
                    isDefaultDisplay() &&
                    isVisible &&
                    !inRecents &&
                    !leavingHome &&
                    fsm.state is EngineState.Ready &&
                    android.provider.Settings.canDrawOverlays(baseContext)
            val offsetDp = prefs.getProgressOverlayOffsetDp()

            if (!wantShow) {
                playbackOverlay?.hide()
                seekTouchStrip?.hide()
                glDragging = false
                stopGlProgressTicker()
                renderer?.setProgressBarVisible(false)
                return
            }

            if (mode == "overlay") {
                seekTouchStrip?.hide()
                stopGlProgressTicker()
                renderer?.setProgressBarVisible(false)
                val ctrl = try {
                    playbackOverlay ?: PlaybackOverlayController(
                        context = baseContext,
                        scope = serviceScope,
                        getPosition = { wallpaperPlayer.getCurrentPositionSuspend() },
                        getDuration = {
                            try {
                                val d = wallpaperPlayer.getDurationSuspend()
                                if (d > 0L) d else {
                                    val k = PreferencesManager.uriToKey(loadedVideoUriString)
                                    prefs.getVideoSettings(k).durationMs ?: 0L
                                }
                            } catch (_: Throwable) { 0L }
                        },
                        onSeek = { ms ->
                            wallpaperPlayer.seekToAsync(ms)
                            val k = PreferencesManager.uriToKey(loadedVideoUriString)
                            if (k.startsWith("/")) {
                                try { ProgressStore.record(baseContext, k, ms) } catch (_: Throwable) {}
                            }
                        },
                        onDragState = { dragging ->
                            wallpaperPlayer.setPlayWhenReadyAsync(
                                if (dragging) false else (isVisible && !isRecentsSuspended())
                            )
                        }
                    ).also { playbackOverlay = it }
                } catch (_: Throwable) { null }
                if (ctrl != null) {
                    try {
                        ctrl.show(offsetDp, prefs.getProgressBarWidthPct(), prefs.getProgressBarAlphaPct())
                    } catch (_: Throwable) {}
                }
            } else { // "gl" = 方案二
                playbackOverlay?.hide()
                renderer?.setProgressBarOffsetDp(offsetDp)
                renderer?.setProgressBarStyle(prefs.getProgressBarWidthPct(), prefs.getProgressBarAlphaPct())
                renderer?.setProgressBarVisible(true)
                val strip = seekTouchStrip ?: try {
                    SeekTouchStrip(
                        context = baseContext,
                        getWidthPercent = { prefs.getProgressBarWidthPct() },
                        onDragStart = {
                            glDragging = true
                            glDragFraction = -1f
                            val k = PreferencesManager.uriToKey(loadedVideoUriString)
                            if (glDurMs <= 0L) {
                                val fallback = try { prefs.getVideoSettings(k).durationMs ?: 0L } catch (_: Throwable) { 0L }
                                if (fallback > 0L) {
                                    glDurMs = fallback
                                    glPosMs = try { ProgressStore.get(baseContext, k).coerceIn(0L, fallback) } catch (_: Throwable) { 0L }
                                }
                            }
                            wallpaperPlayer.setPlayWhenReadyAsync(false)
                            renderer?.updateProgressBar(glPosMs, glDurMs, glPosMs)
                            refreshGlProgressWhileDragging()
                        },
                        onDragFraction = { frac ->
                            glDragFraction = frac
                            val dur = glDurMs
                            if (dur > 0L) {
                                val ms = (frac * dur).toLong().coerceIn(0L, dur)
                                renderer?.updateProgressBar(glPosMs, dur, ms)
                            } else {
                                refreshGlProgressWhileDragging()
                            }
                        },
                        onDragEnd = { frac ->
                            glDragging = false
                            glDragFraction = -1f
                            val dur = glDurMs
                            if (dur > 0L) {
                                val target = (frac * dur).toLong().coerceIn(0L, dur)
                                wallpaperPlayer.seekToAsync(target)
                                glPosMs = target
                                renderer?.updateProgressBar(target, dur, -1L)
                                val k = PreferencesManager.uriToKey(loadedVideoUriString)
                                if (k.startsWith("/")) {
                                    try { ProgressStore.record(baseContext, k, target) } catch (_: Throwable) {}
                                }
                            }
                            wallpaperPlayer.setPlayWhenReadyAsync(isVisible && !isRecentsSuspended())
                        }
                    ).also { seekTouchStrip = it }
                } catch (_: Throwable) { null }
                if (strip != null) {
                    try { strip.show(offsetDp) } catch (_: Throwable) {}
                }
                startGlProgressTicker()
            }
        }

        private fun applyRecentsSuspension(nowSuspended: Boolean, wasSuspended: Boolean) {
            if (nowSuspended == wasSuspended) return
            if (nowSuspended) {
                saveCurrentProgressNow()
                kineticPipeline.reset()
                wallpaperPlayer.setPlayWhenReadyAsync(false)
            } else {
                if (isVisible && !isRecentsSuspended() && fsm.state is EngineState.Ready) {
                    wallpaperPlayer.setPlayWhenReadyAsync(true)
                }
            }
            updatePlaybackOverlay()
        }

        private fun switchRelative(direction: Int) {
            if (fsm.state !is EngineState.Ready) {
                // Engine busy / hidden: just update the selected video; it loads once ready.
                serviceScope.launch {
                    val paths = playlistManager.getPlaylistPaths()
                    if (paths.isEmpty()) return@launch
                    val cur = PreferencesManager.uriToKey(loadedVideoUriString)
                        .ifEmpty { prefs.getActiveVideoKey() ?: "" }
                    val idx = paths.indexOf(cur).let { if (it < 0) 0 else it }
                    val nextIdx = ((idx + direction) % paths.size + paths.size) % paths.size
                    val next = paths[nextIdx]
                    prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next))
                    WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
                }
                return
            }
            transitionJob?.cancel()
            transitionJob = serviceScope.launch {
                perfSwipeAt = SystemClock.uptimeMillis()
                perfSwipeLabel = if (direction > 0) "next" else "prev"
                // Record the exact position before leaving this clip (short clips may be < sample interval).
                if (prefs.isProgressEnabled()) {
                    val oldPath = PreferencesManager.uriToKey(loadedVideoUriString)
                    if (oldPath.startsWith("/")) {
                        try {
                            val pos = wallpaperPlayer.getCurrentPositionSuspend()
                            if (pos > 0L) ProgressStore.record(baseContext, oldPath, pos)
                        } catch (_: Throwable) {
                        }
                    }
                }
                // Fast path: the next/previous clip is already part of the gapless chunk bound to
                // the single ExoPlayer instance -> just seek the player, no rebuild / decoder reset.
                val cur = loadedVideoUriString
                val curIdx = boundClips.indexOfFirst { it.uri == cur }
                if (curIdx >= 0) {
                    val targetIdx = curIdx + direction
                    if (targetIdx in boundClips.indices) {
                        pendingSeekPath = null
                        pendingSeekMs = -1L
                        wallpaperPlayer.seekToMediaIndexAsync(targetIdx, 0L)
                        wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
                        return@launch
                    }
                }
                val nextUri = if (direction > 0) {
                    playlistManager.getNextUri(loadedVideoUriString, currentPlaybackMode)
                } else {
                    playlistManager.getPreviousUri(loadedVideoUriString, currentPlaybackMode)
                }
                if (nextUri == null) {
                    showToast("播放列表是空的")
                    return@launch
                }
                pendingSeekPath = null
                pendingSeekMs = -1L
                performSwitchTo(nextUri, showHint = true)
            }
        }

        private suspend fun performSwitchTo(nextUriString: String, showHint: Boolean) {
            renderer?.setIsTransitioning(true)
            kineticPipeline.reset()
            updateActiveVideoState(nextUriString)
            resetPlaybackTimeline()
            bindPlaylistToPlayer(keepCurrentPlayback = false)
            wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
            if (showHint) showSwitchHint(nextUriString)
        }

        private fun showSwitchHint(uriString: String) {
            if (!prefs.isHintEnabled()) return
            val key = PreferencesManager.uriToKey(uriString)
            if (!key.startsWith("/")) return
            serviceScope.launch {
                val paths = playlistManager.getPlaylistPaths()
                val idx = paths.indexOf(key)
                if (idx >= 0 && paths.size > 1) {
                    showToast("${idx + 1} / ${paths.size}")
                }
            }
        }

        private fun openPlaylistFromWallpaper() {
            try {
                val intent = Intent(baseContext, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                    putExtra("from_gesture", true)
                    putExtra("open_at", SystemClock.uptimeMillis())
                }
                Log.i("YingYuePerf", "startActivity requested")
                baseContext.startActivity(intent)
            } catch (t: Throwable) {
                showToast("打开播放列表失败：${t.message}")
            }
        }

        private fun deleteCurrentVideoByGesture() {
            val path = PreferencesManager.uriToKey(loadedVideoUriString)
                .ifEmpty { prefs.getActiveVideoKey() ?: "" }
            if (path.isEmpty()) return
            if (!path.startsWith("/storage/") && !path.startsWith("/sdcard/")) {
                showToast("只能删除共享存储里的视频")
                return
            }
            serviceScope.launch(Dispatchers.IO) {
                val name = File(path).name
                // Deleting via gesture drives the next switch explicitly on the main thread below,
                // so suppress the generic VideoUriChanged event and avoid a second advance.
                val res = libraryStore.deleteVideoFromLibrary(path, deleteFile = true, emitUriChanged = false)
                withContext(Dispatchers.Main) {
                    if (res.error != null) {
                        showToast("删除失败：${res.error}")
                    } else {
                        libraryStore.cleanupCachesFor(path)
                        showToast("已删除：$name")
                        val next = res.nextPath
                        if (next != null) {
                            transitionJob?.cancel()
                            playlistManager.invalidateCache()
                            pendingSeekPath = null
                            pendingSeekMs = -1L
                            prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next))
                            resetPlaybackTimeline()
                            loadedVideoUriString = PreferencesManager.keyToUri(next)
                            processEvent(EngineEvent.UserVideoSelected(isVisible))
                        } else {
                            // No remaining playable item (should be rejected by LibraryStore).
                            processEvent(EngineEvent.InitializeRequested)
                        }
                    }
                }
            }
        }

        private fun applySpeedForCurrentClip() {
            val key = PreferencesManager.uriToKey(loadedVideoUriString)
            if (key.isEmpty() || !key.startsWith("/")) return
            val tempPath = prefs.getTempSpeedPath()
            if (tempPath != null && tempPath != key) {
                prefs.clearTempSpeed()
            }
            wallpaperPlayer.setPlaybackSpeedAsync(prefs.effectiveSpeedFor(key))
        }

        private fun applyAudioSettingsToPlayer() {
            wallpaperPlayer.applyAudioSettingsAsync(prefs.isAudioEnabled(), prefs.getAudioVolume())
        }

        private fun applyPendingSeekIfNeeded() {
            val path = pendingSeekPath ?: return
            val ms = pendingSeekMs
            if (ms < 0L) {
                pendingSeekPath = null
                return
            }
            if (System.currentTimeMillis() - pendingSeekAt > 15000L) {
                pendingSeekPath = null
                pendingSeekMs = -1L
                return
            }
            if (fsm.state !is EngineState.Ready) return
            val cur = PreferencesManager.uriToKey(loadedVideoUriString)
            if (cur != path) return
            pendingSeekPath = null
            pendingSeekMs = -1L
            wallpaperPlayer.seekToAsync(ms)
            wallpaperPlayer.setPlayWhenReadyAsync(isVisible)
        }

        private fun saveCurrentProgressNow() {
            if (!prefs.isProgressEnabled()) return
            val path = PreferencesManager.uriToKey(loadedVideoUriString)
            if (path.isEmpty() || !path.startsWith("/") || fsm.state !is EngineState.Ready) return
            serviceScope.launch {
                try {
                    val pos = wallpaperPlayer.getCurrentPositionSuspend()
                    if (pos > 0L) ProgressStore.record(baseContext, path, pos)
                } catch (_: Throwable) {
                }
            }
        }

        // The receiver that listens exclusively for OS-level Direct Boot unlock
        private val userUnlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
                    FileLogger.i(
                        TAG,
                        "Broadcast received: User Unlocked. Initializing player safely and restoring colors."
                    )
                    processEvent(EngineEvent.InitializeRequested)
                    notifyColorsChanged()
                }
            }
        }

        /**
         * Advances playlist to the next chunk of consecutive videos sharing visual settings.
         */
        private fun skipNextVideo() {
            if (fsm.state !is EngineState.Ready) return

            transitionJob?.cancel()
            transitionJob = serviceScope.launch {
                val nextUriString = playlistManager.getNextUri(loadedVideoUriString, currentPlaybackMode)

                if (nextUriString == null) {
                    FileLogger.w(TAG, "Transition aborted: Next URI is null.")
                    return@launch
                }

                FileLogger.i(TAG, "Transitioning across boundary to: $nextUriString")
                pendingSeekPath = null
                pendingSeekMs = -1L
                performSwitchTo(nextUriString, showHint = true)
            }
        }

        override fun onTouchEvent(event: MotionEvent?) {
            super.onTouchEvent(event)

            // If we actively decided we don't want touches, ignore any ghost touches
            // the Android OS accidentally forwards to us anyway.
            // Most likely needed too for VIVO and CHINESE phones.
            if (!isCurrentlyListeningForTouch || event == null) return
            val zoom = currentZoom
            val inRecents = zoom >= 0.55f && zoom < 0.98f
            if (inRecents) return
            val suspended = isRecentsSuspended()
            val returningTransition = returningHome && zoom < 0.55f
            if (suspended && !returningTransition) return

            try {
                // During the return-to-home zoom animation only double-tap is allowed;
                // swipe next/prev and two-finger delete stay blocked until zoom settles.
                homeGestureController.onTouchEvent(event, navigationAllowed = !suspended)
            } catch (_: Throwable) {
            }
            gestureManager.onTouchEvent(event)
        }

        private fun computeEffectiveLumaScale(): Float {
            val isConfined = isDefaultDisplay()
            val displayLumaModifier = if (isPreview && !isConfined) 0.0f else 1.0f
            val effectiveLumaScale = activeLumaScale * displayLumaModifier

            if (BuildConfig.DEBUG) {
                FileLogger.d(
                    TAG,
                    "DisplayConfinement: isPreview=$isPreview isConfined=$isConfined effectiveLumaScale=$effectiveLumaScale"
                )
            }
            return effectiveLumaScale
        }

        private fun activeBoundClip(): ClipSpec? = boundClips.firstOrNull { it.uri == loadedVideoUriString }

        /**
         * Updates what follows the playing clip outside of GL: frame-rate vote and backdrop loading.
         * GL itself never waits for this; it takes the clip from the frame. Main thread only.
         */
        private fun onClipActive(clip: ClipSpec) {
            frameRateController.onClipChanged(clip.uri, clip.settings.fps?.toFloat() ?: 0f)
            loadBackdrops(clip)
        }

        private fun needsBackdrop(clip: ClipSpec): Boolean =
            clip.backdrop == null &&
                    clip.settings.backdropMode == BackdropMode.AMBIENT_BLUR &&
                    RenderGeometryCalculator.isBackdropPotentiallyVisible(
                        settings = clip.settings,
                        viewportWidth = surfaceWidth,
                        viewportHeight = surfaceHeight,
                        isParallaxEnabled = prefs.isParallaxEnabled() || kineticPipeline.isEnabled
                    )

        /** Loads the backdrop of [clip] and of the one after it, so the next one is ready in time. */
        private fun loadBackdrops(clip: ClipSpec) {
            val index = boundClips.indexOf(clip)
            if (index == -1) return // Late event from an earlier playlist
            ambientBackdropJob?.cancel()
            val next = boundClips[(index + 1) % boundClips.size]
            ambientBackdropJob = serviceScope.launch {
                for (target in setOf(clip, next)) {
                    if (!needsBackdrop(target)) continue
                    target.backdrop = withContext(Dispatchers.IO) {
                        videoFileManager.getOrGenerateAmbientBackdrop(target.uri)
                    }
                    if (target === clip) renderer?.requestRender()
                }
            }
        }

        /** Called once when this device turns out not to return frame timestamps unchanged. */
        private fun onClipIdentityUnsupported() {
            serviceScope.launch {
                if (fsm.state !is EngineState.Ready || boundClips.size <= 1) return@launch
                FileLogger.w(TAG, "Frames can't be matched to clips here. Rebinding with same-settings chunks.")
                bindPlaylistToPlayer(keepCurrentPlayback = true)
            }
        }

        // WallpaperPlayerListener implementations
        override fun onPlayerError(error: PlaybackException) {
            renderer?.setIsTransitioning(false)

            // Check if the file vanished (unlinked from disk, deleted, or path missing).
            // Do NOT silently return here — a missing video file must enter Thanatosis (apparent death)
            // instead of stalling ExoPlayer and freezing on the last decoded frame!
            if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
                FileLogger.w(TAG, "Active video unlinked or missing (IO_FILE_NOT_FOUND). Entering Thanatosis.")
                processEvent(EngineEvent.EnterThanatosis(error.errorCodeName, isZeroDecoder = false))
                return
            }

            // Handled mostly by WallpaperPlayer, this is just for non-hardware errors or restart triggers
            if (BuildConfig.DEBUG) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(baseContext, "Error: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
                }
            }

            FileLogger.e(TAG, "PLAYER ERROR: ${error.errorCodeName}.")

            // Re-initialize if visible and retry limit not reached (retries handled by wallpaperPlayer but triggering re-init here)
            // If the wallpaperPlayer triggers a generic error, we just notify user.
            // If it triggered an auto-recovering hardware error, we might need to recreate the surface/player.
            // But wallpaperPlayer handles the retry delay internally and calls this. We actually need to initializePlayer here.
            val isDecoderError = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED

            if (isDecoderError) {
                if (fsm.state is EngineState.Thanatosis) {
                    // Decoder failed even on the fallback asset! Elevate to Type B Zero-Decoder!
                    processEvent(EngineEvent.EnterThanatosis(error.errorCodeName, isZeroDecoder = true))
                } else if (isVisible) {
                    processEvent(EngineEvent.InitializeRequested)
                }
            } else {
                // Non-decoder error (corrupted media, missing file, etc.)
                if (fsm.state is EngineState.Thanatosis) {
                    // Non-decoder error occurred while already in Thanatosis; escalate to Type B static texture
                    processEvent(EngineEvent.EnterThanatosis(error.errorCodeName, isZeroDecoder = true))
                } else {
                    // Enter Type A Thanatosis!
                    processEvent(EngineEvent.EnterThanatosis(error.errorCodeName, isZeroDecoder = false))
                }
            }
        }

        override fun onHardwareFailure(reason: String) {
            handleCriticalError(reason)
        }

        override fun onVideoFrameRateChanged(mediaId: String, frameRate: Float) {
            serviceScope.launch {
                frameRateController.onTrackFrameRateChanged(mediaId, frameRate)
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_ENDED -> {
                    if (fsm.state !is EngineState.Ready) return
                    val endedUri = try {
                        wallpaperPlayer.getPlayerInstance()?.currentMediaItem?.mediaId
                    } catch (_: Throwable) { null }
                    if (endedUri != null && endedUri != loadedVideoUriString) return
                    FileLogger.i(TAG, "Playback ended!")

                    // Mark the ended video as watched/finished for the playlist badges.
                    if (prefs.isProgressEnabled()) {
                        val path = PreferencesManager.uriToKey(loadedVideoUriString)
                        if (path.startsWith("/")) {
                            try { ProgressStore.markFinished(baseContext, path) } catch (_: Throwable) {}
                        }
                    }

                    if (currentPlaybackMode == PlaybackMode.ONE_SHOT) {
                        hasPlaybackCompleted = true
                        wallpaperPlayer.pauseAsync()
                        serviceScope.launch { syncFrameRate() }
                    } else if (currentPlaybackMode == PlaybackMode.LOOP_ALL || currentPlaybackMode == PlaybackMode.SHUFFLE) {
                        skipNextVideo()
                    }
                }

                Player.STATE_READY -> {
                    if (currentPlaybackMode == PlaybackMode.ONE_SHOT && hasPlaybackCompleted) {
                        wallpaperPlayer.pauseAsync()
                    } else {
                        serviceScope.launch {
                            applyPendingSeekIfNeeded()
                            applySpeedForCurrentClip()
                        }
                    }
                }
            }
        }

        @OptIn(UnstableApi::class)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            // Runs on the playback thread and not on the exact frame, so it never decides what GL shows.
            // Ignore callbacks from the old player while reinitializing after a delete/switch;
            // otherwise a late transition can overwrite loadedVideoUriString and skip one extra video.
            if (fsm.state !is EngineState.Ready) return
            val previousUri = loadedVideoUriString
            if (mediaItem == null || mediaItem.mediaId == loadedVideoUriString) return
            // Natural end / playlist loop transition: the previous video was fully watched.
            if (prefs.isProgressEnabled() &&
                (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)) {
                val prevKey = PreferencesManager.uriToKey(previousUri)
                if (prevKey.startsWith("/")) {
                    try { ProgressStore.markFinished(baseContext, prevKey) } catch (_: Throwable) {}
                }
            }
            val clip = mediaItem.localConfiguration?.tag as ClipSpec
            loadedVideoUriString = clip.uri
            val swipeBase = perfSwipeAt
            if (swipeBase > 0L) {
            }

            // Only used where frames can't be matched to their clip.
            renderer?.setFallbackClip(clip)

            // No notifyColorsChanged() here: system colours are reported on resume (onVisibilityChanged),
            // never on a clip transition.
            serviceScope.launch {
                onClipActive(clip)
                applySpeedForCurrentClip()
                if (isVisible) showSwitchHint(clip.uri)
                withContext(Dispatchers.IO) { prefs.saveActiveVideoUri(clip.uri) }
                val key = PreferencesManager.uriToKey(clip.uri)
                if (key.startsWith("/")) WallpaperEventBus.emit(WallpaperEvent.ActiveVideoChanged(key))
            }
        }

        override fun onRenderedFirstFrame() {
            val swipeBase = perfSwipeAt
            if (swipeBase > 0L) {
                perfSwipeAt = 0L
            }
            FileLogger.i(TAG, "SUCCESS: onRenderedFirstFrame called. Decoder actually pushed a frame to the screen!")
            renderer?.setIsTransitioning(false)
        }

        /**
         * Handles parallax by processing launcher events.
         */
        override fun onOffsetsChanged(
            xOffset: Float, yOffset: Float,
            xOffsetStep: Float, yOffsetStep: Float,
            xPixelOffset: Int, yPixelOffset: Int
        ) {
            super.onOffsetsChanged(xOffset, yOffset, xOffsetStep, yOffsetStep, xPixelOffset, yPixelOffset)
            if (!prefs.isParallaxEnabled()) return

            // Centred: the middle page shows the video centred, outer pages shift evenly.
            val shiftX = (0.5f - xOffset) * prefs.getParallaxStrength()
            renderer?.setParallaxOffset(shiftX)
            frameRateController.onParallaxOffset(shiftX)
        }

        override fun onZoomChanged(zoom: Float) {
            super.onZoomChanged(zoom)
            val wasSuspended = isRecentsSuspended()
            currentZoom = zoom
            if (zoom >= 0.98f) returningHome = false
            val nowSuspended = isRecentsSuspended()
            applyRecentsSuspension(nowSuspended, wasSuspended)
            updatePlaybackOverlay()
        }

        private fun createAndAttachRenderer(holder: SurfaceHolder) {
            renderer = GLVideoRenderer(
                context = applicationContext,
                initialPresentationTimeEnabled = frameRateController.isPresentationTimeEnabled,
                frameClips = frameClips,
                onClipIdentityUnsupported = { onClipIdentityUnsupported() },
                onGlContextLost = {
                    FileLogger.e(TAG, "GLVideoRenderer reported Context/Surface Lost! Forcing Engine Restart.")
                    processEvent(EngineEvent.HardwareFailure("GL Context Lost"))
                    processEvent(EngineEvent.InitializeRequested)
                }
            )
            renderer?.setIsPreview(this.isPreview)
            renderer?.onSurfaceCreated(holder)
        }

        @OptIn(UnstableApi::class)
        private fun initializePlayer(lumaScale: Float) {
            this.activeLumaScale = lumaScale

            // Direct Boot Check (FBE)
            // If the user hasn't unlocked the phone after a reboot, storage is heavily encrypted.
            // Do not attempt to read preferences or initialize the player.
            val userManager = getSystemService(Context.USER_SERVICE) as UserManager
            if (!userManager.isUserUnlocked) {
                FileLogger.w(TAG, "Phone is locked (Direct Boot). Aborting player initialization.")
                return
            }

            // Cancel any in-flight startup, Thanatosis, or playlist transition jobs to prevent races
            playerSetupJob?.cancel()
            thanatosisJob?.cancel()
            transitionJob?.cancel()

            // Allow the OS to send MotionEvents to this engine
            kineticPipeline.reset()
            kineticPipeline.effectType = prefs.getKineticEffectType()
            kineticPipeline.intensity = prefs.getKineticIntensity()
            updateTouchListeningState()

            // Get a surface
            val holder = surfaceHolder
            if (holder == null) {
                renderer?.setIsTransitioning(false)
                FileLogger.w(TAG, "Cannot initialize player: surface is not ready.")
                return
            }

            // Recover GL renderer if a prior GL init failure detached it while the SurfaceHolder is valid
            if (renderer == null && holder.surface.isValid) {
                FileLogger.i(TAG, "Recreating GLVideoRenderer for valid SurfaceHolder during initialization.")
                createAndAttachRenderer(holder)
            }
            renderer?.setLumaScale(computeEffectiveLumaScale())

            FileLogger.i(TAG, "Initializing ExoPlayer...")

            // Load prefs
            currentPlaybackMode = prefs.getPlaybackMode()

            hasPlaybackCompleted = false

            val mediaUri = getMediaUri()
            loadedVideoUriString = mediaUri?.toString() ?: ""

            if (mediaUri == null) {
                if (wallpaperPlayer.getPlayerInstance() != null) {
                    releasePlayer()
                }
                renderer?.setIsTransitioning(false)
                FileLogger.e(TAG, "Media URI is null, cannot play video.")
                return
            }

            // Lock out parallax/backdrop/kinetic redraws until the incoming decoder pushes frame #1
            renderer?.setIsTransitioning(true)

            val activeKey = PreferencesManager.uriToKey(mediaUri.toString())
            val activeSettings = prefs.getVideoSettings(activeKey)

            playerSetupJob = serviceScope.launch {
                val bufferConfig = BufferPolicyCalculator.compute(
                    playbackMode = currentPlaybackMode,
                    activeVideo = activeSettings,
                    playlist = prefs.getPlaylistSettings()
                )
                val built = buildPlayerOnVideoSurface(
                    playbackMode = currentPlaybackMode,
                    bufferConfig = bufferConfig,
                    stillWanted = { fsm.state is EngineState.Initializing }
                )
                if (!built) return@launch

                // Bind sources & prepare once, with finalSurface already attached.
                bindPlaylistToPlayer(keepCurrentPlayback = false)
                // Binding can refuse the active file and enter Thanatosis instead.
                if (fsm.state !is EngineState.Initializing) return@launch

                // DO NOT call play() here manually.
                // We tell the FSM that initialization is complete.
                processEvent(EngineEvent.InitializationComplete)

                // We then feed the current visibility state to the FSM so it can
                // compute the correct playWhenReady flag based on its rules!
                processEvent(EngineEvent.VisibilityChanged(isVisible))
                applySpeedForCurrentClip()
                applyPendingSeekIfNeeded()
                syncFrameRate()

                if (isVisible && fsm.state is EngineState.Ready) {
                    wallpaperPlayer.getPlayerInstance()?.let { playerInstance ->
                        playbackWatchdog.start(playerInstance, renderer)
                    }
                }
                updatePlaybackOverlay()
            }
        }

        /**
         * Releases any previous player, waits for the GL video surface and builds a new player on it.
         * Returns false when setup must stop: the job was cancelled, [stillWanted] no longer holds, or
         * the GL surface failed (which enters Thanatosis Type B).
         */
        private suspend fun CoroutineScope.buildPlayerOnVideoSurface(
            playbackMode: PlaybackMode,
            bufferConfig: BufferConfig,
            stillWanted: () -> Boolean
        ): Boolean {
            // Serialize against any in-flight release and release the previous player sequentially
            // BEFORE touching the GL surface or allocating a new ExoPlayer.
            playerReleaseJob?.join()
            if (wallpaperPlayer.getPlayerInstance() != null) {
                playheadTime = wallpaperPlayer.getCurrentPositionSuspend()
                wallpaperPlayer.releaseAsync().join()
            }

            // Await a valid GL Surface BEFORE creating ExoPlayer or calling prepareAsync()
            // so MediaCodec never initializes headless on a PlaceholderSurface.
            val finalSurface: android.view.Surface? = try {
                // Give it 3.0 seconds to provide an OpenGL surface, otherwise fail closed
                withTimeoutOrNull(3000L) {
                    renderer?.waitForVideoSurface()
                } ?: run {
                    FileLogger.w(TAG, "GL Surface timeout (3.0s)! Failing closed into Thanatosis Type B.")
                    throw java.util.concurrent.TimeoutException("Surface wait timed out")
                }
            } catch (e: Exception) {
                if (e is CancellationException) {
                    ensureActive()
                }
                FileLogger.e(TAG, "GL Renderer failed to provide surface; entering software Thanatosis Type B.", e)
                val failedRenderer = renderer
                renderer = null
                failedRenderer?.release()
                withContext(NonCancellable + Dispatchers.IO) {
                    failedRenderer?.awaitRelease(300L)
                }
                processEvent(EngineEvent.EnterThanatosis("GL Init Failed", isZeroDecoder = true))
                return false
            }

            // If this job was cancelled, video switch or anything, STOP.
            if (!isActive) {
                renderer?.setIsTransitioning(false)
                return false
            }

            // Check the engine still wants this player and both SurfaceHolder and GL video surface are valid.
            if (!stillWanted() || surfaceHolder?.surface?.isValid != true) {
                FileLogger.w(TAG, "Engine destroyed or surface invalid before player setup completed. Aborting.")
                renderer?.setIsTransitioning(false)
                return false
            }

            if (finalSurface == null || !finalSurface.isValid) {
                renderer?.setIsTransitioning(false)
                FileLogger.e(
                    TAG,
                    "Surface became invalid before player setup finished. Aborting player initialization."
                )
                return false
            }

            val initPath = PreferencesManager.uriToKey(loadedVideoUriString)
            val initSpeed = prefs.effectiveSpeedFor(initPath)
            wallpaperPlayer.initializeAsync(
                surface = finalSurface,
                playbackMode = playbackMode,
                bufferConfig = bufferConfig,
                audioEnabled = prefs.isAudioEnabled(),
                audioVolume = prefs.getAudioVolume(),
                initialSpeed = initSpeed
            ).join()
            if (wallpaperPlayer.getPlayerInstance() == null) {
                renderer?.setIsTransitioning(false)
                return false
            }

            if (!isActive || !stillWanted()) {
                renderer?.setIsTransitioning(false)
                return false
            }
            return true
        }

        /**
         * Releases the ExoPlayer instance.
         *
         * This function safely stops, clears, and releases the `mediaPlayer`. It stores the current
         * playback position (`playheadTime`) so that playback can be resumed from the same spot later.
         */
        private fun releasePlayer() {
            saveCurrentProgressNow()
            renderer?.setIsTransitioning(false)
            frameRateController.onPlaybackCleared()
            syncFrameRate()

            // Stop any in-flight startup, Thanatosis, or transition jobs
            playerSetupJob?.cancel()
            thanatosisJob?.cancel()
            transitionJob?.cancel()

            val previousRelease = playerReleaseJob
            playerReleaseJob = serviceScope.launch {
                previousRelease?.join()
                // Fetch the position safely on the background thread before release
                if (wallpaperPlayer.getPlayerInstance() != null) {
                    playheadTime = wallpaperPlayer.getCurrentPositionSuspend()
                    wallpaperPlayer.releaseAsync().join()
                }
            }
        }

        /**
         * Releases the [GLVideoRenderer] and its associated resources.
         * This should be called when the underlying surface is destroyed.
         * It ensures that OpenGL contexts and other graphics-related
         * resources are properly cleaned up to prevent memory leaks.
         *
         */
        private fun releaseRenderer() {
            playerSetupJob?.cancel() // Startup job waiting for GL surface cancelled
            thanatosisJob?.cancel()
            transitionJob?.cancel()
            ambientBackdropJob?.cancel()

            if (renderer != null) {
                FileLogger.i(TAG, "Releasing GlRenderer...")
                renderer?.release()
                renderer = null
            }
        }

        private fun getMediaUri(): Uri? {
            val uriString = prefs.getActiveVideoUri()

            return if (uriString.isNullOrEmpty()) {
                FileLogger.w(TAG, "Video URI is null or empty.")
                null
            } else {
                if (BuildConfig.DEBUG) {
                    FileLogger.i(TAG, "Found URI: $uriString")
                } else {
                    FileLogger.i(TAG, "Found URI in preferences")
                }
                uriString.toUri()
            }
        }

        /**
         * Called when the video file is "illegal" for the hardware (too large/unsupported).
         * This prevents a boot loop of the service crashing and restarting.
         */
        private fun handleCriticalError(reason: String) {
            FileLogger.e(TAG, "CRITICAL ERROR: $reason. Entering Thanatosis (Type B Zero-Decoder).")

            if (BuildConfig.DEBUG) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(baseContext, "Wallpaper Disabled: $reason", Toast.LENGTH_LONG).show()
                }
            }

            // Keep active URI untouched so Thanatosis never auto-recovers or triggers
            // ensureDefaultVideoExists() to duplicate the default clip; recovery is user-driven.
            processEvent(EngineEvent.EnterThanatosis(reason, isZeroDecoder = true))
        }


        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            FileLogger.i(TAG, "onSurfaceCreated")

            // Skip OpenGL/EGL and ExoPlayer allocation on secondary/virtual displays.
            if (!isDefaultDisplay()) {
                return
            }

            this.surfaceHolder = holder

            if (renderer != null) {
                FileLogger.w(
                    TAG,
                    "INFO: Non-standard lifecycle detected! onSurfaceCreated called without onSurfaceDestroyed. Renderer already exists."
                )
                renderer?.setIsPreview(this.isPreview)
                frameRateController.onSurfaceRecreated()
                return
            }

            createAndAttachRenderer(holder)
            frameRateController.onSurfaceRecreated()

            notifyColorsChanged()

            processEvent(EngineEvent.InitializeRequested)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            FileLogger.i(TAG, "onSurfaceChanged: New dimensions ${width}x${height}")

            surfaceWidth = width
            surfaceHeight = height
            prefs.saveRawScreenDimensions(width, height)

            this.surfaceHolder = holder

            val activeRenderer = renderer
            if (activeRenderer != null) {
                activeRenderer.onSurfaceChanged(width, height)
                // A new shape can uncover a backdrop that wasn't needed before.
                activeBoundClip()?.let { loadBackdrops(it) }
            } else if (fsm.state is EngineState.Thanatosis) {
                serviceScope.launch(Dispatchers.IO) {
                    drawSoftwareThanatosisFrame(holder)
                }
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            FileLogger.i(TAG, "onSurfaceDestroyed")
            saveCurrentProgressNow()
            try { playbackOverlay?.hide() } catch (_: Throwable) {}
            try { seekTouchStrip?.hide() } catch (_: Throwable) {}
            stopGlProgressTicker()
            try { renderer?.setProgressBarVisible(false) } catch (_: Throwable) {}
            frameRateController.onSurfaceDestroyed()
            playbackWatchdog.stop()
            processEvent(EngineEvent.ReleaseRequested)

            // Synchronously detach surface from ExoPlayer before destroying GL renderer/context
            try {
                runBlocking {
                    withTimeoutOrNull(250) {
                        wallpaperPlayer.clearVideoSurfaceSuspend()
                    }
                }
            } catch (e: Exception) {
                FileLogger.w(TAG, "Timeout or error clearing video surface on surface destroyed", e)
            }

            releaseRenderer()
            this.surfaceHolder = null
        }

        override fun onDestroy() {
            super.onDestroy()
            FileLogger.i(TAG, "Engine onDestroy")
            saveCurrentProgressNow()
            try { playbackOverlay?.destroy() } catch (_: Throwable) {}
            playbackOverlay = null
            try { seekTouchStrip?.destroy() } catch (_: Throwable) {}
            seekTouchStrip = null
            stopGlProgressTicker()
            frameRateController.onSurfaceDestroyed()
            kineticPipeline.reset()
            playbackWatchdog.stop() // Kill the playback watchdog
            processEvent(EngineEvent.ReleaseRequested)

            try {
                runBlocking {
                    val destroyed = withTimeoutOrNull(500) {
                        wallpaperPlayer.destroySuspend()
                        true
                    }
                    if (destroyed == null) {
                        FileLogger.w(
                            TAG,
                            "Timed out destroying WallpaperPlayer on engine destroy; shutting down thread."
                        )
                        wallpaperPlayer.shutdownThread()
                    }
                }
            } catch (e: Exception) {
                FileLogger.w(TAG, "Error destroying WallpaperPlayer on engine destroy", e)
                wallpaperPlayer.shutdownThread()
            }

            releaseRenderer()
            gestureManager.destroy()
            try { hudOverlay.destroy() } catch (_: Throwable) {}
            try {
                unregisterReceiver(userUnlockReceiver)
            } catch (_: IllegalArgumentException) {
                FileLogger.w(TAG, "Receiver was not registered, skipping unregister.")
            }
            serviceScope.cancel()
        }


        override fun onVisibilityChanged(visible: Boolean) {
            val wasSuspended = isRecentsSuspended()
            super.onVisibilityChanged(visible)
            returningHome = visible
            // Visibility change may flip the effective recents-suspended state (e.g. screen off while in recents).
            applyRecentsSuspension(isRecentsSuspended(), wasSuspended)

            FileLogger.i(
                TAG,
                "onVisibilityChanged: visible = $visible isPreview = $isPreview, playbackMode = $currentPlaybackMode"
            )

            if (visible) {
                renderer?.setIsPreview(this.isPreview)
                notifyColorsChanged()
                val currentUriOnDisk = getMediaUri().toString()
                val isSurfaceDead = surfaceHolder?.surface?.isValid != true
                var wasJustInitialized = false

                // Check if player is initialized AND if the internal thread survived the sleep
                val isThreadDead = fsm.state is EngineState.Ready && !wallpaperPlayer.isPlaybackThreadAlive

                // We only force a restart if we are in Ready state and something is corrupted.
                val forceRestart =
                    fsm.state is EngineState.Ready && (currentUriOnDisk != loadedVideoUriString || isSurfaceDead || isThreadDead)

                if (forceRestart) {
                    if (isThreadDead) {
                        FileLogger.e(TAG, "WakeUp Check: ExoPlayer internal thread was killed by OS. Forcing restart.")
                    } else if (currentUriOnDisk != loadedVideoUriString) {
                        FileLogger.i(TAG, "WakeUp Check: URI changed while sleeping! Reloading.")
                    } else if (isSurfaceDead) {
                        FileLogger.w(TAG, "WakeUp Check: Surface died silently. Forcing restart.")
                    }

                    // If the user wants a restart, reset playhead BEFORE init
                    if (prefs.getStartTime() == StartTime.RESTART) {
                        resetPlaybackTimeline()
                    }

                    processEvent(EngineEvent.VisibilityChanged(isVisible = true, forceRestart = true))
                    wasJustInitialized = true
                }

                // Handle Timeline
                // We only apply timeline manipulations if the player wasn't just freshly initialized and engine is in Ready state.
                if (!wasJustInitialized && fsm.state is EngineState.Ready) {
                    val startTimePref = prefs.getStartTime()
                    when (startTimePref) {
                        StartTime.RESUME -> {
                            if (currentPlaybackMode == PlaybackMode.ONE_SHOT && hasPlaybackCompleted && !isPreview()) {
                                resetPlaybackTimeline(seekPlayerToStart = true)
                            }
                        }

                        StartTime.RESTART -> {
                            resetPlaybackTimeline(seekPlayerToStart = true)
                        }
                    }
                }

                try {
                    // Tell FSM we are visible
                    if (!wasJustInitialized) {
                        processEvent(EngineEvent.VisibilityChanged(isVisible = true, forceRestart = false))
                    }

                    if (fsm.state is EngineState.Ready) {
                        wallpaperPlayer.getPlayerInstance()?.let { playerInstance ->
                            playbackWatchdog.start(playerInstance, renderer) // Monitor for playback running
                        }
                    }
                    syncFrameRate()
                    applySpeedForCurrentClip()
                } catch (e: IllegalStateException) {
                    FileLogger.e(
                        TAG,
                        "WakeUp Crash Prevented: ExoPlayer thread died silently during sleep. Forcing re-init."
                    )
                    processEvent(EngineEvent.InitializeRequested)
                }

            } else {
                saveCurrentProgressNow()
                playbackWatchdog.stop()
                gestureManager.destroy()
                kineticPipeline.reset()
                frameRateController.clearParallaxBoost()
                if (isPreview) {
                    FileLogger.i(TAG, "Preview hidden. Releasing player to save decoders.")
                    processEvent(EngineEvent.ReleaseRequested)
                } else { // It's the live wallpaper
                    // EXPLICIT CANCELLATION HOOK: Abort any pending async initialization!
                    if (playerSetupJob?.isActive == true) {
                        FileLogger.w(TAG, "Screen turned off while player was initializing. Aborting and releasing.")
                        processEvent(EngineEvent.ReleaseRequested)
                    } else {
                        processEvent(EngineEvent.VisibilityChanged(isVisible = false))
                        if (fsm.state is EngineState.Ready) {
                            serviceScope.launch {
                                playheadTime = wallpaperPlayer.getCurrentPositionSuspend()
                            }
                        }
                    }
                }
                syncFrameRate()
            }
            updatePlaybackOverlay()
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            FileLogger.i(TAG, "Engine onCreate")
            if (prefs.isUndead()) {
                FileLogger.i(TAG, "Brains and parts detected...")
            }

            // Start listening for in-process UI configuration events
            observeWallpaperEvents()

            // OS-level Direct Boot broadcast
            val intentFilter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            ContextCompat.registerReceiver(
                this@UndeadWallpaperService,
                userUnlockReceiver,
                intentFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }


        private fun getCachedColorsForActiveVideo(): WallpaperColors? {
            val settings = prefs.resolveColorSourceSettings() ?: return null
            val resolved = ColorMathHelper.resolveWallpaperPalette(
                settings = settings,
                darkTextHintBit = WallpaperColors.HINT_SUPPORTS_DARK_TEXT
            ) ?: return null

            val primaryColor = Color.valueOf(resolved.primaryArgb)
            val secondaryColor = resolved.secondaryArgb?.let { Color.valueOf(it) }
            val tertiaryColor = resolved.tertiaryArgb?.let { Color.valueOf(it) }

            if (resolved.isCustomAccent) {
                FileLogger.i(
                    javaClass.simpleName,
                    "Custom accent color (source=${settings.fileName}): ${ColorMathHelper.formatHex(resolved.primaryArgb)}, canvasHints=${resolved.colorHints}"
                )
            } else {
                FileLogger.i(
                    javaClass.simpleName,
                    "Cached colors (source=${settings.fileName}, graded=${resolved.isGraded}): $primaryColor, $secondaryColor, $tertiaryColor"
                )
            }

            return WallpaperColors(primaryColor, secondaryColor, tertiaryColor, resolved.colorHints)
        }

        override fun onComputeColors(): WallpaperColors? {
            val mode = prefs.getStatusBarColor()
            val cachedColors = getCachedColorsForActiveVideo() // Retrieve from model

            // AUTO MODE: Best case scenario.
            // Give the OS the real video colors and let it figure out the contrast.
            if (mode == StatusBarColor.AUTO) {
                return cachedColors ?: super.onComputeColors()
            }

            val isLightText = (mode == StatusBarColor.LIGHT)

            // SAMSUNG CASE
            // Samsung ignores hints and averages colors. If a Samsung user forces a
            // status bar color, we use the old trick (sacrificing Material You theming).
            val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

            if (isSamsung) {
                val baseColor = if (isLightText) Color.BLACK else Color.WHITE
                val colorObj = Color.valueOf(baseColor)
                val hints = if (!isLightText) WallpaperColors.HINT_SUPPORTS_DARK_TEXT else 0
                // TRICK: Pass identical colors to prevent Samsung from mixing
                return WallpaperColors(colorObj, colorObj, colorObj, hints)
            }

            // STANDARD MODERN ANDROID (API 31+)
            // Keep the beautiful real colors for Material You, but forcibly inject or
            // remove the Dark Text hint based on the user's setting.
            if (cachedColors != null) {
                var hints = cachedColors.colorHints
                hints = if (!isLightText) {
                    hints or WallpaperColors.HINT_SUPPORTS_DARK_TEXT // Force Black Icons
                } else {
                    hints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT.inv() // Force White Icons
                }

                return WallpaperColors(
                    cachedColors.primaryColor,
                    cachedColors.secondaryColor,
                    cachedColors.tertiaryColor,
                    hints
                )
            }

            return super.onComputeColors()
        }

        /** Fail-closed: an engine whose display is unknown is treated as off the built-in display. */
        private fun isDefaultDisplay(): Boolean {
            val displayId = displayContext?.display?.displayId
            if (displayId == null) {
                FileLogger.w(TAG, "DisplayConfinement: engine display unavailable, treated as not built-in")
                return false
            }
            if (BuildConfig.DEBUG && displayId != Display.DEFAULT_DISPLAY) {
                FileLogger.d(TAG, "DisplayConfinement: engine displayId=$displayId blocked")
            }
            return displayId == Display.DEFAULT_DISPLAY
        }
    }
}