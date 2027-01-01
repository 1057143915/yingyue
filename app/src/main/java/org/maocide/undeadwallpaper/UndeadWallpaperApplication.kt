// SPDX-License-Identifier: GPL-3.0-only
// Forked from UndeadWallpaper (C) 2025-2026 maocide.

package org.maocide.undeadwallpaper

import android.app.Application
import android.content.res.Configuration
import android.util.Log
import org.maocide.undeadwallpaper.data.PreferencesManager
import org.maocide.undeadwallpaper.utils.FileLogger

class UndeadWallpaperApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        try {
            val prefs = PreferencesManager(this)
            FileLogger.setLoggingEnabled(prefs.isLoggingEnabled())
            FileLogger.init(this)
        } catch (t: Throwable) {
            Log.w("RandWall", "App init failed", t)
        }
    }
}
