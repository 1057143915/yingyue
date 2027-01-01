// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2025-2026 maocide

package org.maocide.undeadwallpaper.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.upstream.DefaultAllocator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.maocide.undeadwallpaper.model.BufferConfig
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.render.ClipSpec
import org.maocide.undeadwallpaper.render.FrameClipRing
import org.maocide.undeadwallpaper.utils.FileLogger
import kotlin.random.Random

interface WallpaperPlayerListener {
    fun onPlayerError(error: PlaybackException)
    fun onVideoFrameRateChanged(mediaId: String, frameRate: Float)
    fun onPlaybackStateChanged(playbackState: Int)
    fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int)
    fun onRenderedFirstFrame()
    fun onHardwareFailure(reason: String)
}

class WallpaperPlayer(
    private val context: Context,
    private val frameClips: FrameClipRing<ClipSpec>,
    private val listener: WallpaperPlayerListener
) {
    private val TAG: String = javaClass.simpleName

    private var player: ExoPlayer? = null
    private var playerListener: Player.Listener? = null
    private val playbackThread = HandlerThread("ExoPlaybackThread").apply { start() }
    val playbackDispatcher: CoroutineDispatcher =
        Handler(playbackThread.looper).asCoroutineDispatcher("ExoPlaybackDispatcher")
    private val playbackScope = CoroutineScope(SupervisorJob() + playbackDispatcher)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var retryJob: Job? = null

    private var recoveryAttempts = 0

    // Expose just enough surface area for UndeadWallpaperService to use

    /** Playing item and its position, read together so they always belong to each other. */
    class PlaybackPoint(val mediaId: String?, val positionMs: Long)

    suspend fun getPlaybackPointSuspend(): PlaybackPoint = kotlinx.coroutines.withContext(playbackDispatcher) {
        PlaybackPoint(player?.currentMediaItem?.mediaId, player?.currentPosition ?: 0L)
    }

    suspend fun getCurrentPositionSuspend(): Long = kotlinx.coroutines.withContext(playbackDispatcher) {
        player?.currentPosition ?: 0L
    }

    suspend fun getPlayWhenReadySuspend(): Boolean = kotlinx.coroutines.withContext(playbackDispatcher) {
        player?.playWhenReady ?: false
    }

    fun setPlayWhenReadyAsync(playWhenReady: Boolean) = playbackScope.launch {
        player?.playWhenReady = playWhenReady
    }

    val isPlaybackThreadAlive: Boolean
        @OptIn(UnstableApi::class)
        get() = player?.playbackLooper?.thread?.isAlive ?: false

    /** Replaces the playlist and starts its first item at [startPositionMs]. */
    @OptIn(UnstableApi::class)
    fun setMediaSourcesAsync(mediaSources: List<MediaSource>, startPositionMs: Long) = playbackScope.launch {
        player?.setMediaSources(mediaSources, 0, startPositionMs)
    }

    fun seekToDefaultPositionAsync() = playbackScope.launch {
        player?.seekToDefaultPosition()
    }

    fun seekToAsync(positionMs: Long) = playbackScope.launch {
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    fun seekToMediaIndexAsync(index: Int, positionMs: Long = 0L) = playbackScope.launch {
        player?.seekTo(index, positionMs.coerceAtLeast(0L))
    }

    suspend fun getDurationSuspend(): Long = kotlinx.coroutines.withContext(playbackDispatcher) {
        val d = player?.duration ?: 0L
        if (d > 0 && d != C.TIME_UNSET) d else 0L
    }

    fun setVolumeAsync(volume: Float) = playbackScope.launch {
        player?.volume = volume.coerceIn(0f, 1f)
    }

    /** Enables/disables the audio track and sets volume; safe to call while playing. */
    fun applyAudioSettingsAsync(enabled: Boolean, volume: Float) = playbackScope.launch {
        val p = player ?: return@launch
        p.volume = if (enabled) volume.coerceIn(0f, 1f) else 0f
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !enabled)
            .build()
    }

    fun setPlaybackSpeedAsync(speed: Float) = playbackScope.launch {
        val p = player ?: return@launch
        val s = speed.coerceIn(0.25f, 4.0f)
        val cur = p.playbackParameters
        if (kotlin.math.abs(cur.speed - s) < 0.001f && kotlin.math.abs(cur.pitch - 1.0f) < 0.001f) {
            return@launch
        }
        p.playbackParameters = PlaybackParameters(s, 1.0f)
    }

    fun setVideoSurfaceAsync(surface: android.view.Surface) = playbackScope.launch {
        player?.setVideoSurface(surface)
    }

    suspend fun clearVideoSurfaceSuspend() = kotlinx.coroutines.withContext(playbackDispatcher) {
        player?.stop()
        player?.clearVideoSurface()
    }

    fun clearVideoSurfaceAsync() = playbackScope.launch {
        player?.stop()
        player?.clearVideoSurface()
    }

    fun prepareAsync() = playbackScope.launch {
        player?.prepare()
    }

    fun playAsync() = playbackScope.launch {
        player?.play()
    }

    fun pauseAsync() = playbackScope.launch {
        player?.pause()
    }

    fun setRepeatModeAsync(mode: Int) = playbackScope.launch {
        player?.repeatMode = mode
    }

    fun getPlayerInstance(): androidx.media3.common.Player? {
        return player
    }

    /**
     * Main player initialization code,
     * includes buffering settings, seek mode, and wires events.
     */
    @OptIn(UnstableApi::class)
    fun initialize(
        surface: Surface?,
        playbackMode: PlaybackMode,
        bufferConfig: BufferConfig = BufferConfig.DEFAULT,
        audioEnabled: Boolean = true,
        audioVolume: Float = 1.0f,
        initialSpeed: Float = 1.0f
    ) {
        retryJob?.cancel()
        retryJob = null

        if (player != null) {
            release()
        }

        FileLogger.i(TAG, "Initializing ExoPlayer...")

        // Configure the LoadControl
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
            .setBufferDurationsMs(
                bufferConfig.minBufferMs,
                bufferConfig.maxBufferMs,
                bufferConfig.bufferForPlaybackMs,
                bufferConfig.bufferForPlaybackAfterRebufferMs
            )
            .setTargetBufferBytes(bufferConfig.targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        // Factory to give on creation to enable a fallback for non standard res, possible very hi res.
        val renderersFactory = ClipRenderersFactory(context, frameClips).apply {
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
            setEnableDecoderFallback(true) // Crucial for non-standard resolutions
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()

        player = ExoPlayer.Builder(context, renderersFactory)
            .setLooper(playbackThread.looper)
            .setLoadControl(loadControl)
            .setSeekParameters(SeekParameters.NEXT_SYNC)
            .setAudioAttributes(audioAttributes, true)
            .build()
            .apply {
                // Video sound is a first-class feature in this fork (toggleable + volume).
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !audioEnabled)
                    .build()

                volume = if (audioEnabled) audioVolume.coerceIn(0f, 1f) else 0f
                playbackParameters = PlaybackParameters(initialSpeed.coerceIn(0.25f, 4.0f), 1.0f)

                when (playbackMode) {
                    PlaybackMode.LOOP -> {
                        repeatMode = Player.REPEAT_MODE_ONE
                        shuffleModeEnabled = false
                    }

                    PlaybackMode.ONE_SHOT -> {
                        repeatMode = Player.REPEAT_MODE_OFF
                        shuffleModeEnabled = false
                    }

                    PlaybackMode.LOOP_ALL -> {
                        repeatMode = Player.REPEAT_MODE_OFF // We handle looping manually via chunking
                        shuffleModeEnabled = false
                    }

                    PlaybackMode.SHUFFLE -> {
                        repeatMode = Player.REPEAT_MODE_OFF // We handle shuffling manually via chunking
                        shuffleModeEnabled = false
                    }
                }

                playerListener = object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        FileLogger.e(TAG, "ExoPlayer Error: ${error.errorCodeName} - ${error.message}")

                        val isDecoderError = error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                                error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                                error.errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED

                        if (isDecoderError) {
                            val msg = error.message ?: ""
                            val causeMsg = error.cause?.message ?: ""
                            if (msg.contains("NO_MEMORY") || causeMsg.contains("NO_MEMORY")) {
                                listener.onHardwareFailure("Memory limit exceeded.")
                                return
                            }

                            if (recoveryAttempts < 3) {
                                recoveryAttempts++
                                FileLogger.w(
                                    TAG,
                                    "Hardware Decoder lost (Attempt $recoveryAttempts/3). Auto-recovering..."
                                )

                                release()

                                retryJob = mainScope.launch {
                                    delay(2000)
                                    // Trigger error callback so service can re-initialize if visible
                                    listener.onPlayerError(error)
                                }
                            } else {
                                recoveryAttempts = 0
                                listener.onHardwareFailure("Persistent hardware failure (Loop detected).")
                            }
                        } else {
                            listener.onPlayerError(error)
                        }
                    }

                    override fun onTracksChanged(tracks: Tracks) {
                        super.onTracksChanged(tracks)
                        val mediaId = player?.currentMediaItem?.mediaId ?: ""
                        for (group in tracks.groups) {
                            if (group.type == C.TRACK_TYPE_VIDEO && group.isSelected) {
                                for (i in 0 until group.length) {
                                    if (group.isTrackSelected(i)) {
                                        val frameRate = group.getTrackFormat(i).frameRate
                                        if (frameRate != Format.NO_VALUE.toFloat() && frameRate > 0f && frameRate.isFinite()) {
                                            listener.onVideoFrameRateChanged(mediaId, frameRate)
                                        } else {
                                            FileLogger.i(
                                                TAG,
                                                "Video track reports unknown frame rate ($frameRate); clearing track vote."
                                            )
                                            listener.onVideoFrameRateChanged(mediaId, 0f)
                                        }
                                        return
                                    }
                                }
                            }
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        super.onPlaybackStateChanged(playbackState)
                        if (playbackState == Player.STATE_READY) {
                            recoveryAttempts = 0
                        }
                        listener.onPlaybackStateChanged(playbackState)
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        super.onMediaItemTransition(mediaItem, reason)
                        listener.onMediaItemTransition(mediaItem, reason)
                    }

                    override fun onRenderedFirstFrame() {
                        super.onRenderedFirstFrame()
                        listener.onRenderedFirstFrame()
                    }
                }
                addListener(playerListener!!)

                if (surface != null) {
                    this.setVideoSurface(surface)
                }
            }
    }

    fun release() {
        retryJob?.cancel()
        retryJob = null

        player?.let { p ->
            FileLogger.i(TAG, "Releasing ExoPlayer...")

            // Detach listeners before destroying the pipeline so we don't fire false STATE_ENDED events
            // and artificially trigger playlist transitions during UI mode changes.
            playerListener?.let { p.removeListener(it) }
            playerListener = null

            // Stop decoding and detach surface immediately to prevent MediaCodec use-after-free
            p.stop()
            p.clearVideoSurface()

            // Do NOT call clearMediaItems(). It triggers STATE_ENDED on the listener synchronously if we didn't remove it.
            // p.release() handles all cleanup internally.
            p.release()
        }
        player = null
    }

    fun initializeAsync(
        surface: Surface?,
        playbackMode: PlaybackMode,
        bufferConfig: BufferConfig = BufferConfig.DEFAULT,
        audioEnabled: Boolean = true,
        audioVolume: Float = 1.0f,
        initialSpeed: Float = 1.0f
    ) = playbackScope.launch {
        initialize(surface, playbackMode, bufferConfig, audioEnabled, audioVolume, initialSpeed)
    }

    fun releaseAsync() = playbackScope.launch {
        release()
    }

    /**
     * Releases the underlying ExoPlayer on [playbackDispatcher], cancels internal scopes,
     * and quits [playbackThread]. Must be called when the owning Engine is destroyed.
     */
    suspend fun destroySuspend() {
        try {
            kotlinx.coroutines.withContext(playbackDispatcher) {
                release()
            }
        } finally {
            shutdownThread()
        }
    }

    /**
     * Cancels internal scopes and quits [playbackThread] safely.
     * Safe to call as a fallback if [destroySuspend] times out.
     */
    fun shutdownThread() {
        retryJob?.cancel()
        retryJob = null
        playbackScope.cancel()
        mainScope.cancel()
        playbackThread.quitSafely()
    }
}