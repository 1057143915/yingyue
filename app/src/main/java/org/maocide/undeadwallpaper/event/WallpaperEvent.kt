// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2025-2026 maocide

package org.maocide.undeadwallpaper.event

/**
 * In-memory event hierarchy representing internal configuration and state signals.
 */
sealed interface WallpaperEvent {
    /** Active video changed (URI is read from PreferencesManager). */
    data object VideoUriChanged : WallpaperEvent
    data object PlaybackModeChanged : WallpaperEvent
    data object PlaylistReordered : WallpaperEvent
    /** Playlist content / order / progress / active entry changed; UI should refresh. */
    data object PlaylistChanged : WallpaperEvent
    /** Engine advanced to another clip on its own (playlist loop / shuffle). */
    data class ActiveVideoChanged(val path: String) : WallpaperEvent
    data class VideoSettingsChanged(val fileName: String) : WallpaperEvent
    data object ParallaxChanged : WallpaperEvent
    data object KineticSettingsChanged : WallpaperEvent
    data object StatusBarColorChanged : WallpaperEvent
    data class ThemeColorsChanged(val isAnchorVideo: Boolean) : WallpaperEvent

    /** Ask engine to play [path]; optionally start at [seekMs]. */
    data class PlayRequested(val path: String, val seekMs: Long? = null) : WallpaperEvent
    /** Ask engine to seek current video to [positionMs]. */
    data class SeekRequested(val path: String, val positionMs: Long) : WallpaperEvent
    /** Global speed or temp-speed changed. */
    data object SpeedChanged : WallpaperEvent
    /** Audio enable / volume changed. */
    data object AudioSettingsChanged : WallpaperEvent
    /** Home gesture settings changed (touch listening state may change). */
    data object GestureSettingsChanged : WallpaperEvent
    /** Global display scaling mode changed (fit / fill / stretch / per-video). */
    data object DisplayModeChanged : WallpaperEvent
}
