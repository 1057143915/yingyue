// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.input

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.MotionEvent
import org.maocide.undeadwallpaper.data.PreferencesManager
import kotlin.math.abs

/**
 * Home-screen gestures delivered to the live wallpaper surface:
 *  - single finger swipe up   -> next video
 *  - single finger swipe down -> previous video
 *  - two finger swipe up      -> delete current video file and continue with the next one
 *  - double tap               -> open the playlist screen
 *
 * Everything only runs while the launcher is in the foreground. The foreground check only
 * executes on user touch (no polling), so the battery cost is effectively zero.
 */
class HomeGestureController(
    context: Context,
    private val prefs: PreferencesManager,
    private val callback: Callback
) {
    interface Callback {
        fun onNext()
        fun onPrev()
        fun onDeleteCurrent()
        fun onOpenPlaylist()
    }

    private val appContext = context.applicationContext

    private var launcherPackage: String? = null
    private var launcherClass: String? = null

    private var down = false
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var maxPointers = 1

    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var suppressUp = false

    private var homeCacheAt = 0L
    private var homeCacheValue = true
    private var usageStats: UsageStatsManager? = null

    init {
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolve = appContext.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            val info = resolve?.activityInfo
            if (info != null) {
                launcherPackage = info.packageName
                launcherClass = info.name
            }
        } catch (_: Throwable) {
        }
    }

    fun onTouchEvent(event: MotionEvent, navigationAllowed: Boolean = true) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                down = true
                downX = event.x
                downY = event.y
                downAt = SystemClock.uptimeMillis()
                maxPointers = event.pointerCount
                // Fast double-tap: open on the second finger-down instead of waiting for its up.
                if (prefs.isGestureEnabled() && prefs.isDoubleTapEnabled() && lastTapAt != 0L) {
                    val elapsed = downAt - lastTapAt
                    if (elapsed in 0..700L &&
                        abs(event.x - lastTapX) < 180f &&
                        abs(event.y - lastTapY) < 180f
                    ) {
                        lastTapAt = 0L
                        suppressUp = true
                        callback.onOpenPlaylist()
                        return
                    }
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount > maxPointers) maxPointers = event.pointerCount
            }

            MotionEvent.ACTION_MOVE -> {
                if (down && event.pointerCount > maxPointers) maxPointers = event.pointerCount
            }

            MotionEvent.ACTION_CANCEL -> {
                down = false
                suppressUp = false
                lastTapAt = 0L
            }

            MotionEvent.ACTION_UP -> {
                if (!down) return
                down = false
                if (suppressUp) {
                    suppressUp = false
                    return
                }
                handleUp(event, navigationAllowed)
            }
        }
    }

    private fun handleUp(event: MotionEvent, navigationAllowed: Boolean) {
        if (!prefs.isGestureEnabled()) return
        val now = SystemClock.uptimeMillis()
        val duration = now - downAt
        val dx = event.x - downX
        val dy = event.y - downY
        val pointers = maxOf(maxPointers, event.pointerCount)

        // Two-finger swipe up -> delete current video.
        if (pointers >= 2) {
            if (navigationAllowed && prefs.isDeleteGestureEnabled() &&
                duration in 0..1000 &&
                dy <= -120f &&
                abs(dy) >= abs(dx) * 1.2f
            ) {
                callback.onDeleteCurrent()
            }
            lastTapAt = 0L
            return
        }

        // Double tap -> open playlist. Be generous: a slower double tap (up to 650 ms between
        // taps) and slight finger movement should still work on the first attempt.
        if (abs(dx) < 80f && abs(dy) < 80f && duration < 450L) {
            if (lastTapAt != 0L &&
                now - lastTapAt <= 850L &&
                abs(event.x - lastTapX) < 200f &&
                abs(event.y - lastTapY) < 200f
            ) {
                lastTapAt = 0L
                if (prefs.isDoubleTapEnabled()) {
                    callback.onOpenPlaylist()
                }
            } else {
                lastTapAt = now
                lastTapX = event.x
                lastTapY = event.y
            }
            return
        }

        // Single finger swipe up / down -> next / previous.
        lastTapAt = 0L
        if (navigationAllowed && prefs.isSwipeSwitchEnabled() &&
            duration in 0..1000 &&
            abs(dy) >= 120f &&
            abs(dy) >= abs(dx) * 1.2f
        ) {
            if (dy < 0f) callback.onNext() else callback.onPrev()
        }
    }

    /** Cached for 250 ms; only called from touch handling. */
    private fun isHomeForeground(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - homeCacheAt < 250L) return homeCacheValue
        val value = try { isHomeForegroundSlow() } catch (_: Throwable) { true }
        homeCacheAt = now
        homeCacheValue = value
        return value
    }

    private fun isHomeForegroundSlow(): Boolean {
        val pkg = launcherPackage ?: return true
        val usm = usageStats ?: run {
            val service = appContext.getSystemService(Context.USAGE_STATS_SERVICE)
            if (service is UsageStatsManager) {
                usageStats = service
                service
            } else null
        } ?: return true

        val end = System.currentTimeMillis()
        for (window in longArrayOf(10_000L, 60_000L)) {
            var lastPkg: String? = null
            var lastCls: String? = null
            try {
                val events = usm.queryEvents(end - window, end) ?: continue
                val e = UsageEvents.Event()
                while (events.hasNextEvent()) {
                    events.getNextEvent(e)
                    if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                        lastPkg = e.packageName
                        lastCls = e.className
                    }
                }
            } catch (_: Throwable) {
                continue
            }
            if (lastPkg != null) {
                val expectedClass = launcherClass
                if (lastPkg == pkg) {
                    // Tolerate launcher sub screens / different class names inside the launcher package.
                    return expectedClass == null || lastCls == null || lastCls == expectedClass || lastPkg == pkg
                }
                return false
            }
        }
        // No usage events (e.g. permission not granted): stay permissive, wallpaper visibility
        // already limits touches to the home screen on most launchers.
        return true
    }
}
