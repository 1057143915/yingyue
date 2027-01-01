// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2025-2026 maocide
// Path-based rewrite for the random wallpaper fork.

package org.maocide.undeadwallpaper.data

import android.content.Context
import android.net.Uri
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.render.RenderGeometryCalculator
import org.maocide.undeadwallpaper.utils.FileLogger
import java.io.File

/**
 * Playlist sequencing for LOOP / LOOP_ALL / SHUFFLE modes.
 * All entries are absolute file paths referenced in place.
 */
class PlaylistManager(
    private val context: Context,
    private val prefs: PreferencesManager
) {
    private val TAG = javaClass.simpleName

    companion object {
        /** Bound gapless chunks so a 4000-video library doesn't build thousands of MediaSources. */
        private const val MAX_CHUNK_CLIPS = 50
    }

    private var shuffledIndices: List<Int>? = null
    private var shuffledForSize: Int = -1

    // Cached playlist URIs (large libraries can hold thousands of files; stat'ing all of
    // them on every clip switch would waste time and battery).
    @Volatile private var cachedUris: List<String>? = null
    @Volatile private var cachedSize: Int = -1

    fun invalidateCache() {
        cachedUris = null
        cachedSize = -1
        shuffledIndices = null
        shuffledForSize = -1
    }

    private fun buildPlaylistUris(): List<String> {
        val settings = prefs.getPlaylistSettings()
        val out = ArrayList<String>(settings.size)
        for (vs in settings) {
            val path = vs.fileName
            if (path.isEmpty()) continue
            val f = File(path)
            if (f.isFile) {
                out.add(Uri.fromFile(f).toString())
            } else {
                FileLogger.w(TAG, "Playlist file missing on disk: $path")
            }
        }
        return out
    }

    suspend fun getPlaylistUris(): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val size = prefs.getPlaylistSettings().size
        val existing = cachedUris
        if (existing != null && cachedSize == size) return@withContext existing
        val built = buildPlaylistUris()
        cachedUris = built
        cachedSize = size
        built
    }

    /** Returns the current playlist as absolute paths (only existing files). */
    suspend fun getPlaylistPaths(): List<String> = getPlaylistUris().map { PreferencesManager.uriToKey(it) }

    suspend fun matchesImportedSize(uri: String): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val key = PreferencesManager.uriToKey(uri)
        if (key.isEmpty()) return@withContext false
        File(key).isFile
    }

    private fun isFinishedPath(key: String): Boolean {
        if (key.isEmpty()) return false
        val progress = ProgressStore.get(context, key)
        val dur = prefs.getVideoSettings(key).durationMs?.takeIf { it > 0L }
            ?: MediaMetaStore.get(context, key)?.durationMs?.takeIf { it > 0L }
            ?: 0L
        return ProgressStore.isFinished(progress, dur)
    }

    private fun getShuffleOrder(playlistSize: Int): List<Int> {
        if (shuffledIndices == null || shuffledForSize != playlistSize) {
            regenerateShuffleOrder(playlistSize)
        }
        return shuffledIndices ?: emptyList()
    }

    fun regenerateShuffleOrder(playlistSize: Int) {
        if (playlistSize > 0) {
            shuffledIndices = (0 until playlistSize).shuffled()
            shuffledForSize = playlistSize
        } else {
            shuffledIndices = null
            shuffledForSize = -1
        }
    }

    suspend fun getGaplessChunkUris(
        currentUri: String,
        playbackMode: PlaybackMode,
        useTimestampSync: Boolean,
        playlistUris: List<String>? = null
    ): List<String> {
        val actualPlaylistUris = playlistUris ?: getPlaylistUris()
        if (actualPlaylistUris.isEmpty()) return emptyList()

        val chunkUris = mutableListOf<String>()
        chunkUris.add(currentUri)
        // When skipping finished videos, transition one-by-one so every next item goes through
        // getNextUri() and can skip finished entries instead of preloading them in a chunk.
        if (prefs.isSkipFinishedPlayback() &&
            (playbackMode == PlaybackMode.LOOP_ALL || playbackMode == PlaybackMode.SHUFFLE)
        ) {
            return chunkUris
        }

        if (playbackMode != PlaybackMode.LOOP_ALL && playbackMode != PlaybackMode.SHUFFLE) {
            return chunkUris
        }

        val settingsMap = if (useTimestampSync) emptyMap() else prefs.getPlaylistSettings().associateBy { it.fileName }
        val baseKey = PreferencesManager.uriToKey(currentUri)
        val baseSettings = if (useTimestampSync) null else {
            settingsMap[baseKey] ?: prefs.getVideoSettings(baseKey)
        }
        val isBackdropVisible = if (baseSettings == null) false else {
            RenderGeometryCalculator.isBackdropPotentiallyVisible(
                settings = baseSettings,
                viewportWidth = prefs.getRawScreenShortSide(),
                viewportHeight = prefs.getRawScreenLongSide(),
                isParallaxEnabled = prefs.isParallaxEnabled()
            )
        }

        var currentIndex = actualPlaylistUris.indexOf(currentUri)
        if (currentIndex == -1) currentIndex = 0

        val sequenceOrder = if (playbackMode == PlaybackMode.SHUFFLE) {
            getShuffleOrder(actualPlaylistUris.size)
        } else {
            (0 until actualPlaylistUris.size).toList()
        }

        val currentPositionInSequence = sequenceOrder.indexOf(currentIndex).takeIf { it != -1 } ?: 0

        for (i in 1 until actualPlaylistUris.size) {
            if (chunkUris.size >= MAX_CHUNK_CLIPS) break
            val nextPositionInSequence = currentPositionInSequence + i

            if (playbackMode == PlaybackMode.SHUFFLE && nextPositionInSequence >= actualPlaylistUris.size) {
                break
            }

            val wrappedPositionInSequence = nextPositionInSequence % actualPlaylistUris.size
            val nextLogicalIndex = sequenceOrder[wrappedPositionInSequence]
            val nextUriStr = actualPlaylistUris[nextLogicalIndex]

            if (useTimestampSync) {
                chunkUris.add(nextUriStr)
            } else {
                val nextKey = PreferencesManager.uriToKey(nextUriStr)
                val nextSettings = settingsMap[nextKey] ?: prefs.getVideoSettings(nextKey)
                if (baseSettings!!.hasSameVisualTransformsAs(nextSettings, isBackdropVisible = isBackdropVisible)) {
                    chunkUris.add(nextUriStr)
                } else {
                    break
                }
            }
        }
        return chunkUris
    }

    suspend fun getNextUri(currentUri: String, playbackMode: PlaybackMode): String? {
        val playlistUris = getPlaylistUris()
        if (playlistUris.isEmpty()) return null

        var currentIndex = playlistUris.indexOf(currentUri)
        if (currentIndex == -1) currentIndex = 0

        val sequenceOrder = if (playbackMode == PlaybackMode.SHUFFLE) {
            getShuffleOrder(playlistUris.size)
        } else {
            (0 until playlistUris.size).toList()
        }

        val currentPositionInSequence = sequenceOrder.indexOf(currentIndex).takeIf { it != -1 } ?: 0
        if (prefs.isSkipFinishedPlayback() &&
            (playbackMode == PlaybackMode.LOOP_ALL || playbackMode == PlaybackMode.SHUFFLE)
        ) {
            val currentKey = PreferencesManager.uriToKey(currentUri)
            for (step in 1 until playlistUris.size) {
                val wrapped = (currentPositionInSequence + step) % playlistUris.size
                val candidate = playlistUris[sequenceOrder[wrapped]]
                val candidateKey = PreferencesManager.uriToKey(candidate)
                if (candidateKey != currentKey && !isFinishedPath(candidateKey)) {
                    return candidate
                }
            }
        }
        val nextPositionInSequence = currentPositionInSequence + 1

        if (nextPositionInSequence >= playlistUris.size) {
            if (playbackMode == PlaybackMode.SHUFFLE) {
                regenerateShuffleOrder(playlistUris.size)
                val newOrder = getShuffleOrder(playlistUris.size)
                return playlistUris[newOrder[0]]
            }
            return playlistUris[0]
        }

        return playlistUris[sequenceOrder[nextPositionInSequence]]
    }

    /** Previous URI in linear order (wraps around). SHUFFLE also walks the shuffled order. */
    suspend fun getPreviousUri(currentUri: String, playbackMode: PlaybackMode): String? {
        val playlistUris = getPlaylistUris()
        if (playlistUris.isEmpty()) return null
        var currentIndex = playlistUris.indexOf(currentUri)
        if (currentIndex == -1) currentIndex = 0
        val sequenceOrder = if (playbackMode == PlaybackMode.SHUFFLE) {
            getShuffleOrder(playlistUris.size)
        } else {
            (0 until playlistUris.size).toList()
        }
        val pos = sequenceOrder.indexOf(currentIndex).takeIf { it != -1 } ?: 0
        if (prefs.isSkipFinishedPlayback() &&
            (playbackMode == PlaybackMode.LOOP_ALL || playbackMode == PlaybackMode.SHUFFLE)
        ) {
            val currentKey = PreferencesManager.uriToKey(currentUri)
            for (step in 1 until playlistUris.size) {
                val wrapped = (pos - step + playlistUris.size * 2) % playlistUris.size
                val candidate = playlistUris[sequenceOrder[wrapped]]
                val candidateKey = PreferencesManager.uriToKey(candidate)
                if (candidateKey != currentKey && !isFinishedPath(candidateKey)) {
                    return candidate
                }
            }
        }
        val prevPos = (pos - 1 + playlistUris.size) % playlistUris.size
        return playlistUris[sequenceOrder[prevPos]]
    }

    fun collapseEmptyPages(settings: MutableList<org.maocide.undeadwallpaper.model.VideoSettings>): Boolean = false

    fun invalidateShuffle() {
        shuffledIndices = null
        shuffledForSize = -1
    }
}
