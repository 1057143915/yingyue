// SPDX-License-Identifier: GPL-3.0-only
// Forked from UndeadWallpaper (C) 2025-2026 maocide; heavily modified for path-based library.

package org.maocide.undeadwallpaper.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.edit
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.maocide.undeadwallpaper.model.KineticEffectType
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.model.StartTime
import org.maocide.undeadwallpaper.model.StatusBarColor
import org.maocide.undeadwallpaper.model.VideoSettings
import org.maocide.undeadwallpaper.model.ScalingMode
import java.io.File

/**
 * Single SharedPreferences store for the app.
 *
 * Playlist entries are [VideoSettings] objects whose `fileName` field stores the absolute
 * path of the video on disk (kept as `fileName` for source compatibility with the engine).
 */
class PreferencesManager(private val context: Context) {

    private val sharedPrefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // The playlist JSON can be hundreds of KB with large libraries. Keep it in its own file so
    // frequent small writes (active video URI on every clip switch) stay tiny and fast.
    private val playlistPrefs: SharedPreferences =
        context.getSharedPreferences(PLAYLIST_PREFS_NAME, Context.MODE_PRIVATE)

    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val lock = Any()

    init {
        migratePlaylistIfNeeded()
    }

    companion object {
        private const val PREFS_NAME = "DEFAULT"
        private const val PLAYLIST_PREFS_NAME = "flowwall_playlist"
        private const val KEY_SPARSE_SETTINGS = "settings_sparse_v3"
        private const val PLAYLIST_PATHS_FILE = "flowwall_playlist_paths.json"
        private const val KEY_GLOBAL_SCALING_SETTING = "rw_global_scaling_setting"
        private const val KEY_SORT_MODE = "rw_sort_mode"
        private const val KEY_AUTO_DISCOVER = "rw_auto_discover"
        private const val KEY_PROGRESS_OVERLAY_ENABLED = "rw_progress_overlay_enabled"
        private const val KEY_PROGRESS_OVERLAY_OFFSET_DP = "rw_progress_overlay_offset_dp"
        private const val KEY_PROGRESS_OVERLAY_MODE = "rw_progress_overlay_mode"
        private const val KEY_UNPLAYED_ONLY = "rw_unplayed_only"
        private const val KEY_HIDE_COMPLETED_FOLDERS = "rw_hide_completed_folders"
        private const val KEY_HIDE_FOLDER_CHIPS = "rw_hide_folder_chips"
        private val SORT_MODES = setOf(
            "added_asc", "added_desc", "name_asc", "name_desc",
            "mtime_desc", "mtime_asc", "duration_desc", "duration_asc",
            "size_desc", "size_asc"
        )
        private const val KEY_BROWSER_ONLY_VIDEOS = "rw_browser_only_videos"
        private const val KEY_PROGRESS_BAR_WIDTH = "rw_progress_bar_width"
        private const val KEY_PROGRESS_BAR_ALPHA = "rw_progress_bar_alpha"
        private const val KEY_SKIP_FINISHED_PLAYBACK = "rw_skip_finished_playback"
        private const val KEY_HIDDEN_FOLDERS = "rw_hidden_folders"

        // Process-wide playlist caches (shared by every PreferencesManager instance).
        @Volatile private var cachePaths: List<String>? = null
        @Volatile private var cachePathSet: HashSet<String>? = null
        @Volatile private var cacheSparse: HashMap<String, VideoSettings>? = null
        @Volatile private var cacheList: List<VideoSettings>? = null

        private const val KEY_VIDEO_URI = "video_uri"
        private const val KEY_ANCHOR_VIDEO_URI = "anchor_video_uri"
        private const val KEY_LOGGING_ENABLED = "logging_enabled"
        private const val KEY_PLAYBACK_MODE = "playback_mode"
        private const val KEY_STATUSBAR_COLOR = "statusbar_color"
        private const val KEY_START_TIME = "start_time"
        private const val KEY_PLAYLIST_SETTINGS = "playlist_settings"

        private const val KEY_PARALLAX_ENABLED = "parallax_enabled"
        private const val KEY_PARALLAX_STRENGTH = "parallax_strength"
        private const val KEY_FLOATING_PREVIEW_ENABLED = "floating_preview_enabled"

        private const val KEY_KINETIC_EFFECT_TYPE = "kinetic_effect_type"
        private const val KEY_KINETIC_INTENSITY = "kinetic_intensity"
        private const val KEY_KINETIC_HAPTICS_ENABLED = "kinetic_haptics_enabled"

        private const val KEY_RAW_SCREEN_LONG_SIDE = "raw_screen_long_side"
        private const val KEY_RAW_SCREEN_SHORT_SIDE = "raw_screen_short_side"

        // --- New random-wallpaper settings ---
        private const val KEY_AUDIO_ENABLED = "rw_audio_enabled"
        private const val KEY_AUDIO_VOLUME = "rw_audio_volume"
        private const val KEY_GLOBAL_SPEED = "rw_global_speed"
        private const val KEY_TEMP_SPEED_PATH = "rw_temp_speed_path"
        private const val KEY_TEMP_SPEED_VALUE = "rw_temp_speed_value"
        private const val KEY_GESTURE_ENABLED = "rw_gesture_enabled"
        private const val KEY_GESTURE_SWIPE_ENABLED = "rw_gesture_swipe_enabled"
        private const val KEY_GESTURE_DOUBLE_TAP_ENABLED = "rw_gesture_double_tap_enabled"
        private const val KEY_GESTURE_DELETE_ENABLED = "rw_gesture_delete_enabled"
        private const val KEY_HINT_ENABLED = "rw_hint_enabled"
        private const val KEY_PROGRESS_ENABLED = "rw_progress_enabled"
        private const val KEY_FOLDERS = "rw_folders"
        private const val KEY_ACCORDION_EPOCH = "accordion_seen_epoch_"
        private const val KEY_LAST_VIDEO_SETTINGS_TAB = "last_video_settings_tab"

        // Removed / legacy keys kept for harmless compatibility
        const val KEY_SEEN_EPOCH_VIDEO_THEME = "seen_epoch_video_theme"
        const val KEY_SEEN_EPOCH_VIDEO_COLOR = "seen_epoch_video_color"
        const val KEY_TOMBSTONE_LEAN_ANGLE = "tombstone_lean_angle"
        const val KEY_TOMBSTONE_IS_BROKEN = "tombstone_is_broken"
        const val KEY_TOMBSTONE_MANUAL_TAP_COUNT = "tombstone_manual_tap_count"
        private const val KEY_UNDEAD = "is_undead"

        const val FEATURE_EPOCH_VIDEO_THEME = 1
        const val FEATURE_EPOCH_VIDEO_COLOR = 1
        const val VIDEO_SETTINGS_TAB_POSITIONING = 0
        const val VIDEO_SETTINGS_TAB_COLOR = 1
        const val VIDEO_SETTINGS_TAB_THEME = 2

        fun uriToKey(uriString: String?): String {
            if (uriString.isNullOrEmpty()) return ""
            val uri = Uri.parse(uriString)
            return if (uri.scheme == "file" && !uri.path.isNullOrEmpty()) uri.path!! else uriString
        }

        fun keyToUri(key: String): String = Uri.fromFile(java.io.File(key)).toString()

        /** Only user-facing visual/override fields count; scan metadata is re-probed lazily. */
        private fun hasCustomSettings(vs: VideoSettings): Boolean {
            val d = VideoSettings(vs.fileName)
            return vs.scalingMode != d.scalingMode ||
                vs.positionX != d.positionX ||
                vs.positionY != d.positionY ||
                vs.zoom != d.zoom ||
                vs.rotation != d.rotation ||
                vs.brightness != d.brightness ||
                vs.contrast != d.contrast ||
                vs.saturation != d.saturation ||
                vs.temperature != d.temperature ||
                vs.tint != d.tint ||
                vs.hue != d.hue ||
                vs.primaryColor != d.primaryColor ||
                vs.secondaryColor != d.secondaryColor ||
                vs.tertiaryColor != d.tertiaryColor ||
                vs.colorHints != d.colorHints ||
                vs.displayName != d.displayName ||
                vs.flipHorizontal != d.flipHorizontal ||
                vs.flipVertical != d.flipVertical ||
                vs.backdropMode != d.backdropMode ||
                vs.backdropColor != d.backdropColor ||
                vs.customAccentColor != d.customAccentColor
        }
    }

    // ---------------------------------------------------------------------
    // Playlist storage: a compact JSON array of paths + sparse custom settings.
    // (Decoding 4000 full VideoSettings objects on startup was slow; most entries have no
    //  custom settings at all, so only those are stored separately.)
    // ---------------------------------------------------------------------

    private fun pathsFile(): File = File(context.applicationContext.filesDir, PLAYLIST_PATHS_FILE)

    private fun writePathsLocked(paths: List<String>) {
        try {
            val json = jsonParser.encodeToString(paths)
            val dir = context.applicationContext.filesDir
            val tmp = File(dir, "$PLAYLIST_PATHS_FILE.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            val target = File(dir, PLAYLIST_PATHS_FILE)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
        cachePaths = paths
        cachePathSet = HashSet(paths)
        cacheList = null
    }

    private fun loadPathsLocked(): List<String> {
        cachePaths?.let { return it }
        val f = pathsFile()
        val list = try {
            if (f.isFile) jsonParser.decodeFromString<List<String>>(f.readText(Charsets.UTF_8)) else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        cachePaths = list
        cachePathSet = HashSet(list)
        return list
    }

    private fun loadSparseLocked(): HashMap<String, VideoSettings> {
        cacheSparse?.let { return it }
        val map = HashMap<String, VideoSettings>()
        try {
            val json = playlistPrefs.getString(KEY_SPARSE_SETTINGS, null)
            if (!json.isNullOrBlank()) {
                jsonParser.decodeFromString<List<VideoSettings>>(json).forEach { map[it.fileName] = it }
            }
        } catch (_: Exception) {
        }
        cacheSparse = map
        return map
    }

    private fun saveSparseLocked(map: HashMap<String, VideoSettings>) {
        try {
            val json = jsonParser.encodeToString(map.values.toList())
            playlistPrefs.edit(commit = true) { putString(KEY_SPARSE_SETTINGS, json) }
        } catch (_: Throwable) {
        }
        cacheSparse = map
        cacheList = null
    }

    private fun migratePlaylistIfNeeded() {
        synchronized(lock) {
            try {
                // 1) older builds kept the playlist inside the main prefs
                val oldShared = sharedPrefs.getString(KEY_PLAYLIST_SETTINGS, null)
                if (oldShared != null) {
                    if (!playlistPrefs.contains(KEY_PLAYLIST_SETTINGS) && !pathsFile().exists()) {
                        playlistPrefs.edit(commit = true) { putString(KEY_PLAYLIST_SETTINGS, oldShared) }
                    }
                    sharedPrefs.edit(commit = true) { remove(KEY_PLAYLIST_SETTINGS) }
                }
                // 2) v1.0.1 kept one big JSON list in flowwall_playlist.xml -> compact files
                val oldJson = playlistPrefs.getString(KEY_PLAYLIST_SETTINGS, null)
                if (!oldJson.isNullOrBlank()) {
                    val decoded = jsonParser.decodeFromString<List<VideoSettings>>(oldJson)
                    writePathsLocked(decoded.map { it.fileName })
                    val sparse = HashMap<String, VideoSettings>()
                    for (vs in decoded) {
                        if (hasCustomSettings(vs)) sparse[vs.fileName] = vs
                    }
                    saveSparseLocked(sparse)
                    playlistPrefs.edit(commit = true) { remove(KEY_PLAYLIST_SETTINGS) }
                    cacheList = null
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun getPlaylistSettings(): List<VideoSettings> {
        synchronized(lock) {
            cacheList?.let { return it }
            val paths = loadPathsLocked()
            val sparse = loadSparseLocked()
            val out = ArrayList<VideoSettings>(paths.size)
            for (p in paths) {
                out.add(sparse[p] ?: VideoSettings(p))
            }
            cacheList = out
            return out
        }
    }

    fun savePlaylistSettings(playlist: List<VideoSettings>) {
        synchronized(lock) {
            writePathsLocked(playlist.map { it.fileName })
            val sparse = HashMap<String, VideoSettings>()
            for (vs in playlist) {
                if (hasCustomSettings(vs)) sparse[vs.fileName] = vs
            }
            saveSparseLocked(sparse)
            cacheList = playlist
        }
    }

    fun getActivePage(): Int = 0

    fun saveActivePage(page: Int) { /* single-page fork */ }

    fun updateVideoSettings(fileName: String, updater: (VideoSettings) -> VideoSettings) {
        synchronized(lock) {
            val paths = loadPathsLocked()
            val sparse = HashMap(loadSparseLocked())
            var added = false
            if (!(cachePathSet ?: HashSet(paths)).contains(fileName)) {
                val newPaths = ArrayList<String>(paths)
                newPaths.add(fileName)
                writePathsLocked(newPaths)
                added = true
            }
            val current = sparse[fileName] ?: VideoSettings(fileName)
            val updated = updater(current)
            if (hasCustomSettings(updated)) {
                sparse[fileName] = updated
            } else {
                sparse.remove(fileName)
            }
            saveSparseLocked(sparse)
            if (!added) cacheList = null
        }
    }

    fun getVideoSettings(fileName: String): VideoSettings {
        synchronized(lock) {
            val set = cachePathSet ?: run {
                loadPathsLocked()
                cachePathSet
            } ?: return VideoSettings(fileName)
            if (!set.contains(fileName)) return VideoSettings(fileName)
            return loadSparseLocked()[fileName] ?: VideoSettings(fileName)
        }
    }

    fun removeVideoSettings(fileName: String) {
        synchronized(lock) {
            val paths = loadPathsLocked()
            if (paths.contains(fileName)) {
                writePathsLocked(paths.filter { it != fileName })
            }
            val sparse = HashMap(loadSparseLocked())
            if (sparse.remove(fileName) != null) saveSparseLocked(sparse)
            cacheList = null
        }
    }

    // Playlist sort mode: added_asc / added_desc / name_asc / mtime_desc / mtime_asc
    fun getSortMode(): String {
        val raw = sharedPrefs.getString(KEY_SORT_MODE, null)
        return if (raw in SORT_MODES) raw!! else "added_asc"
    }

    fun setSortMode(mode: String) {
        val v = if (mode in SORT_MODES) mode else "added_asc"
        sharedPrefs.edit(commit = true) { putString(KEY_SORT_MODE, v) }
    }

    fun isHideFolderChips(): Boolean = sharedPrefs.getBoolean(KEY_HIDE_FOLDER_CHIPS, false)

    fun setHideFolderChips(hide: Boolean) {
        sharedPrefs.edit(commit = true) { putBoolean(KEY_HIDE_FOLDER_CHIPS, hide) }
    }

    fun isBrowserOnlyVideos(): Boolean = sharedPrefs.getBoolean(KEY_BROWSER_ONLY_VIDEOS, true)

    fun setBrowserOnlyVideos(only: Boolean) {
        sharedPrefs.edit(commit = true) { putBoolean(KEY_BROWSER_ONLY_VIDEOS, only) }
    }

    /** Progress bar width as percent of screen width (50..100). */
    fun getProgressBarWidthPct(): Int = sharedPrefs.getInt(KEY_PROGRESS_BAR_WIDTH, 80).coerceIn(50, 100)

    fun setProgressBarWidthPct(pct: Int) {
        sharedPrefs.edit(commit = true) { putInt(KEY_PROGRESS_BAR_WIDTH, pct.coerceIn(50, 100)) }
    }

    /** Progress bar opacity percent (30..100). */
    fun getProgressBarAlphaPct(): Int = sharedPrefs.getInt(KEY_PROGRESS_BAR_ALPHA, 100).coerceIn(30, 100)

    fun setProgressBarAlphaPct(pct: Int) {
        sharedPrefs.edit(commit = true) { putInt(KEY_PROGRESS_BAR_ALPHA, pct.coerceIn(30, 100)) }
    }

    /** Progress bar mode: "overlay" (方案一, floating), "gl" (方案二, inside wallpaper), "off". */
    fun getProgressOverlayMode(): String {
        val raw = sharedPrefs.getString(KEY_PROGRESS_OVERLAY_MODE, null)
        if (raw == "off" || raw == "overlay" || raw == "gl") return raw
        // Migrate from the old on/off switch.
        val enabled = sharedPrefs.getBoolean(KEY_PROGRESS_OVERLAY_ENABLED, true)
        return if (enabled) "overlay" else "off"
    }

    fun setProgressOverlayMode(mode: String) {
        val v = if (mode == "off" || mode == "gl" || mode == "overlay") mode else "overlay"
        sharedPrefs.edit(commit = true) {
            putString(KEY_PROGRESS_OVERLAY_MODE, v)
            putBoolean(KEY_PROGRESS_OVERLAY_ENABLED, v != "off")
        }
    }

    fun isHideCompletedFolders(): Boolean = sharedPrefs.getBoolean(KEY_HIDE_COMPLETED_FOLDERS, false)

    fun setHideCompletedFolders(hide: Boolean) {
        sharedPrefs.edit(commit = true) { putBoolean(KEY_HIDE_COMPLETED_FOLDERS, hide) }
    }

    fun isUnplayedOnly(): Boolean = sharedPrefs.getBoolean(KEY_UNPLAYED_ONLY, false)

    fun setUnplayedOnly(enabled: Boolean) {
        sharedPrefs.edit(commit = true) { putBoolean(KEY_UNPLAYED_ONLY, enabled) }
    }

    fun isSkipFinishedPlayback(): Boolean =
        sharedPrefs.getBoolean(KEY_SKIP_FINISHED_PLAYBACK, false)

    fun setSkipFinishedPlayback(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_SKIP_FINISHED_PLAYBACK, enabled) }
    }

    /** Manually hidden folders in the "全部" browser (absolute paths). */
    fun getHiddenFolders(): Set<String> {
        val raw = sharedPrefs.getString(KEY_HIDDEN_FOLDERS, null) ?: return emptySet()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = LinkedHashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "")
                if (v.isNotEmpty()) out.add(v)
            }
            out
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun saveHiddenFolders(paths: Set<String>) {
        val arr = org.json.JSONArray()
        for (p in paths) arr.put(p)
        sharedPrefs.edit(commit = true) { putString(KEY_HIDDEN_FOLDERS, arr.toString()) }
    }

    fun hideFolder(path: String) {
        if (path.isEmpty()) return
        val set = getHiddenFolders().toMutableSet()
        if (set.add(path)) saveHiddenFolders(set)
    }

    fun unhideFolder(path: String) {
        val set = getHiddenFolders().toMutableSet()
        if (set.remove(path)) saveHiddenFolders(set)
    }

    fun clearHiddenFolders() {
        sharedPrefs.edit(commit = true) { remove(KEY_HIDDEN_FOLDERS) }
    }

    fun isProgressOverlayEnabled(): Boolean = getProgressOverlayMode() != "off"

    fun setProgressOverlayEnabled(enabled: Boolean) {
        setProgressOverlayMode(if (enabled) "overlay" else "off")
    }

    /** Vertical offset of the desktop progress bar above the bottom edge, in dp (16..400). */
    fun getProgressOverlayOffsetDp(): Int =
        sharedPrefs.getInt(KEY_PROGRESS_OVERLAY_OFFSET_DP, 36).coerceIn(16, 400)

    fun setProgressOverlayOffsetDp(dp: Int) {
        sharedPrefs.edit(commit = true) { putInt(KEY_PROGRESS_OVERLAY_OFFSET_DP, dp.coerceIn(16, 400)) }
    }

    fun isAutoDiscoverEnabled(): Boolean = sharedPrefs.getBoolean(KEY_AUTO_DISCOVER, false)

    fun setAutoDiscoverEnabled(enabled: Boolean) {
        sharedPrefs.edit(commit = true) { putBoolean(KEY_AUTO_DISCOVER, enabled) }
    }

    // Global display scaling: "smart" (default: landscape->fit, others per-video),
    // "fit" / "fill" / "stretch" override every video, "per" = per-video only.
    fun getGlobalScalingSetting(): String {
        val raw = sharedPrefs.getString(KEY_GLOBAL_SCALING_SETTING, null)
        return when (raw) {
            "smart", "fit", "fill", "stretch", "per" -> raw
            else -> "smart"
        }
    }

    fun setGlobalScalingSetting(setting: String) {
        val v = when (setting) {
            "smart", "fit", "fill", "stretch", "per" -> setting
            else -> "smart"
        }
        sharedPrefs.edit(commit = true) { putString(KEY_GLOBAL_SCALING_SETTING, v) }
    }

    /** Forced mode for simple global overrides; null when smart/per-video handling applies. */
    fun getGlobalScalingMode(): ScalingMode? = when (getGlobalScalingSetting()) {
        "fit" -> ScalingMode.FIT
        "fill" -> ScalingMode.FILL
        "stretch" -> ScalingMode.STRETCH
        else -> null
    }

    // ---------------------------------------------------------------------
    // Active video / anchor
    // ---------------------------------------------------------------------

    fun saveActiveVideoUri(uri: String) {
        synchronized(lock) {
            sharedPrefs.edit(commit = true) { putString(KEY_VIDEO_URI, uri) }
        }
    }

    fun clearActiveVideoUri() {
        synchronized(lock) {
            sharedPrefs.edit(commit = true) { remove(KEY_VIDEO_URI) }
        }
    }

    fun getActiveVideoUri(): String? {
        val uri = sharedPrefs.getString(KEY_VIDEO_URI, null)
        return if (uri.isNullOrBlank() || uri == "null") null else uri
    }

    fun getActiveVideoKey(): String? = getActiveVideoUri()?.let { uriToKey(it) }?.takeIf { it.isNotEmpty() }

    fun saveAnchorVideoUri(uri: String) {
        sharedPrefs.edit(commit = true) { putString(KEY_ANCHOR_VIDEO_URI, uri) }
    }

    fun getAnchorVideoUri(): String? {
        val uri = sharedPrefs.getString(KEY_ANCHOR_VIDEO_URI, null)
        if (!uri.isNullOrBlank() && uri != "null") return uri
        return getActiveVideoUri()
    }

    fun isAnchorVideo(key: String): Boolean {
        val anchor = getAnchorVideoUri() ?: return false
        return uriToKey(anchor) == key
    }

    fun resolveColorSourceSettings(): VideoSettings? {
        synchronized(lock) {
            val playlist = getPlaylistSettings()
            if (playlist.isEmpty()) return null
            val anchorKey = uriToKey(sharedPrefs.getString(KEY_ANCHOR_VIDEO_URI, null))
            val activeKey = uriToKey(sharedPrefs.getString(KEY_VIDEO_URI, null))
            val anchor = playlist.find { it.fileName == anchorKey }
            if (anchor != null && (anchor.customAccentColor != null || anchor.primaryColor != null)) {
                return anchor
            }
            return playlist.find { it.fileName == activeKey }
        }
    }

    // ---------------------------------------------------------------------
    // Existing engine preferences
    // ---------------------------------------------------------------------

    fun getPlaybackMode(): PlaybackMode {
        val raw = sharedPrefs.getString(KEY_PLAYBACK_MODE, PlaybackMode.LOOP_ALL.name)
        return try {
            PlaybackMode.valueOf(raw ?: PlaybackMode.LOOP_ALL.name)
        } catch (_: Exception) {
            PlaybackMode.LOOP_ALL
        }
    }

    fun setPlaybackMode(mode: PlaybackMode) {
        sharedPrefs.edit(commit = true) { putString(KEY_PLAYBACK_MODE, mode.name) }
    }

    fun saveStartTime(startTime: StartTime) {
        sharedPrefs.edit { putString(KEY_START_TIME, startTime.name) }
    }

    fun getStartTime(): StartTime {
        val raw = sharedPrefs.getString(KEY_START_TIME, StartTime.RESUME.name)
        return try {
            StartTime.valueOf(raw ?: StartTime.RESUME.name)
        } catch (_: Exception) {
            StartTime.RESUME
        }
    }

    fun saveStatusBarColor(color: StatusBarColor) {
        sharedPrefs.edit { putString(KEY_STATUSBAR_COLOR, color.name) }
    }

    fun getStatusBarColor(): StatusBarColor {
        val raw = sharedPrefs.getString(KEY_STATUSBAR_COLOR, StatusBarColor.AUTO.name)
        return try {
            StatusBarColor.valueOf(raw ?: StatusBarColor.AUTO.name)
        } catch (_: Exception) {
            StatusBarColor.AUTO
        }
    }

    fun saveLoggingEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_LOGGING_ENABLED, enabled) }
    }

    fun isLoggingEnabled(): Boolean = sharedPrefs.getBoolean(KEY_LOGGING_ENABLED, false)

    fun setParallaxEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_PARALLAX_ENABLED, enabled) }
    }

    fun isParallaxEnabled(): Boolean = sharedPrefs.getBoolean(KEY_PARALLAX_ENABLED, true)

    fun setParallaxStrength(strength: Float) {
        sharedPrefs.edit { putFloat(KEY_PARALLAX_STRENGTH, strength.coerceIn(0f, 1f)) }
    }

    fun getParallaxStrength(): Float = sharedPrefs.getFloat(KEY_PARALLAX_STRENGTH, 0.4f)

    fun setFloatingPreviewEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_FLOATING_PREVIEW_ENABLED, enabled) }
    }

    fun isFloatingPreviewEnabled(): Boolean = sharedPrefs.getBoolean(KEY_FLOATING_PREVIEW_ENABLED, false)

    fun setKineticEffectType(type: KineticEffectType) {
        sharedPrefs.edit { putString(KEY_KINETIC_EFFECT_TYPE, type.id) }
    }

    fun getKineticEffectType(): KineticEffectType =
        KineticEffectType.fromId(sharedPrefs.getString(KEY_KINETIC_EFFECT_TYPE, KineticEffectType.NONE.id))

    fun setKineticIntensity(intensity: Float) {
        sharedPrefs.edit { putFloat(KEY_KINETIC_INTENSITY, intensity.coerceIn(0f, 2f)) }
    }

    fun getKineticIntensity(): Float = sharedPrefs.getFloat(KEY_KINETIC_INTENSITY, 1.0f)

    fun setKineticHapticsEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_KINETIC_HAPTICS_ENABLED, enabled) }
    }

    fun isKineticHapticsEnabled(): Boolean = sharedPrefs.getBoolean(KEY_KINETIC_HAPTICS_ENABLED, true)

    fun saveRawScreenDimensions(width: Int, height: Int) {
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        sharedPrefs.edit {
            putInt(KEY_RAW_SCREEN_LONG_SIDE, longSide)
            putInt(KEY_RAW_SCREEN_SHORT_SIDE, shortSide)
        }
    }

    fun getRawScreenLongSide(): Int = sharedPrefs.getInt(KEY_RAW_SCREEN_LONG_SIDE, 0)

    fun getRawScreenShortSide(): Int = sharedPrefs.getInt(KEY_RAW_SCREEN_SHORT_SIDE, 0)

    fun getAccordionSeenEpoch(key: String): Int =
        sharedPrefs.getInt(KEY_ACCORDION_EPOCH + key, 0)

    fun setAccordionSeenEpoch(key: String, epoch: Int) {
        sharedPrefs.edit { putInt(KEY_ACCORDION_EPOCH + key, epoch) }
    }

    fun getLastVideoSettingsTab(): Int = sharedPrefs.getInt(KEY_LAST_VIDEO_SETTINGS_TAB, 0)

    fun setLastVideoSettingsTab(tabIndex: Int) {
        sharedPrefs.edit { putInt(KEY_LAST_VIDEO_SETTINGS_TAB, tabIndex) }
    }

    fun setUndead(isUndead: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_UNDEAD, isUndead) }
    }

    fun isUndead(): Boolean = sharedPrefs.getBoolean(KEY_UNDEAD, false)

    fun getTombstoneLeanAngle(): Float = sharedPrefs.getFloat(KEY_TOMBSTONE_LEAN_ANGLE, 0f)

    fun isTombstoneBroken(): Boolean = sharedPrefs.getBoolean(KEY_TOMBSTONE_IS_BROKEN, false)

    fun getTombstoneTapCount(): Int = sharedPrefs.getInt(KEY_TOMBSTONE_MANUAL_TAP_COUNT, 0)

    fun saveTombstoneState(angle: Float, isBroken: Boolean, tapCount: Int) {
        sharedPrefs.edit {
            putFloat(KEY_TOMBSTONE_LEAN_ANGLE, angle)
            putBoolean(KEY_TOMBSTONE_IS_BROKEN, isBroken)
            putInt(KEY_TOMBSTONE_MANUAL_TAP_COUNT, tapCount)
        }
    }

    fun saveTombstoneTapCount(tapCount: Int) {
        sharedPrefs.edit { putInt(KEY_TOMBSTONE_MANUAL_TAP_COUNT, tapCount) }
    }

    // ---------------------------------------------------------------------
    // New random-wallpaper settings
    // ---------------------------------------------------------------------

    fun isAudioEnabled(): Boolean = sharedPrefs.getBoolean(KEY_AUDIO_ENABLED, true)

    fun setAudioEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_AUDIO_ENABLED, enabled) }
    }

    fun getAudioVolume(): Float = sharedPrefs.getFloat(KEY_AUDIO_VOLUME, 1.0f).coerceIn(0f, 1f)

    fun setAudioVolume(volume: Float) {
        sharedPrefs.edit { putFloat(KEY_AUDIO_VOLUME, volume.coerceIn(0f, 1f)) }
    }

    fun getGlobalSpeed(): Float = sharedPrefs.getFloat(KEY_GLOBAL_SPEED, 1.0f).coerceIn(0.25f, 4.0f)

    fun setGlobalSpeed(speed: Float) {
        sharedPrefs.edit { putFloat(KEY_GLOBAL_SPEED, speed.coerceIn(0.25f, 4.0f)) }
    }

    fun getTempSpeedPath(): String? {
        val p = sharedPrefs.getString(KEY_TEMP_SPEED_PATH, null)
        return if (p.isNullOrBlank()) null else p
    }

    fun getTempSpeedValue(): Float = sharedPrefs.getFloat(KEY_TEMP_SPEED_VALUE, 0f)

    fun setTempSpeed(path: String, speed: Float) {
        sharedPrefs.edit(commit = true) {
            putString(KEY_TEMP_SPEED_PATH, path)
            putFloat(KEY_TEMP_SPEED_VALUE, speed.coerceIn(0.25f, 4.0f))
        }
    }

    fun clearTempSpeed() {
        sharedPrefs.edit(commit = true) {
            remove(KEY_TEMP_SPEED_PATH)
            remove(KEY_TEMP_SPEED_VALUE)
        }
    }

    /** Effective speed for [path]: per-video temporary override else global speed. */
    fun effectiveSpeedFor(path: String): Float {
        val tp = getTempSpeedPath()
        if (tp != null && tp == path) {
            val v = getTempSpeedValue()
            if (v >= 0.25f && v <= 4.0f) return v
        }
        return getGlobalSpeed()
    }

    fun isGestureEnabled(): Boolean = sharedPrefs.getBoolean(KEY_GESTURE_ENABLED, true)

    fun setGestureEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_GESTURE_ENABLED, enabled) }
    }

    fun isSwipeSwitchEnabled(): Boolean = sharedPrefs.getBoolean(KEY_GESTURE_SWIPE_ENABLED, true)

    fun setSwipeSwitchEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_GESTURE_SWIPE_ENABLED, enabled) }
    }

    fun isDoubleTapEnabled(): Boolean = sharedPrefs.getBoolean(KEY_GESTURE_DOUBLE_TAP_ENABLED, true)

    fun setDoubleTapEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_GESTURE_DOUBLE_TAP_ENABLED, enabled) }
    }

    fun isDeleteGestureEnabled(): Boolean = sharedPrefs.getBoolean(KEY_GESTURE_DELETE_ENABLED, true)

    fun setDeleteGestureEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_GESTURE_DELETE_ENABLED, enabled) }
    }

    fun isHintEnabled(): Boolean = sharedPrefs.getBoolean(KEY_HINT_ENABLED, true)

    fun setHintEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_HINT_ENABLED, enabled) }
    }

    fun isProgressEnabled(): Boolean = sharedPrefs.getBoolean(KEY_PROGRESS_ENABLED, true)

    fun setProgressEnabled(enabled: Boolean) {
        sharedPrefs.edit { putBoolean(KEY_PROGRESS_ENABLED, enabled) }
    }

    fun hasAnyHomeGestureEnabled(): Boolean =
        isGestureEnabled() && (isSwipeSwitchEnabled() || isDoubleTapEnabled() || isDeleteGestureEnabled())

    // Registered folders: JSON array entries {"path":"...","recursive":true}
    fun getRegisteredFolders(): List<RegisteredFolder> {
        val raw = sharedPrefs.getString(KEY_FOLDERS, null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<RegisteredFolder>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val path = o.optString("path", "")
                if (path.isNotEmpty()) out.add(RegisteredFolder(path, o.optBoolean("recursive", true)))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun setRegisteredFolders(folders: List<RegisteredFolder>) {
        val arr = org.json.JSONArray()
        for (f in folders) {
            arr.put(org.json.JSONObject().put("path", f.path).put("recursive", f.recursive))
        }
        sharedPrefs.edit(commit = true) { putString(KEY_FOLDERS, arr.toString()) }
    }
}

data class RegisteredFolder(val path: String, val recursive: Boolean = true)
