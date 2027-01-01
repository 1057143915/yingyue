// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight persistent playback progress ("已播 / 看完" markers and resume position).
 * Values are keyed by absolute video path. All writes are asynchronous (SharedPreferences.apply).
 */
object ProgressStore {
    private const val PREFS = "flowwall_progress"
    private const val PREFIX = "p:"
    const val FINISHED_SENTINEL = Long.MAX_VALUE / 4

    private val lock = Any()
    private var loaded = false
    private val map = HashMap<String, Long>()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        val p = prefs(context)
        map.clear()
        for ((k, v) in p.all) {
            if (k.startsWith(PREFIX) && v is Long && v > 0L) {
                map[k.substring(PREFIX.length)] = v
            }
        }
        loaded = true
    }

    fun get(context: Context, path: String): Long {
        synchronized(lock) {
            ensureLoaded(context)
            return map[path] ?: -1L
        }
    }

    fun all(context: Context): Map<String, Long> {
        synchronized(lock) {
            ensureLoaded(context)
            return HashMap(map)
        }
    }

    /** Stores a positive position; [-1] / non-positive values are ignored. */
    fun record(context: Context, path: String, positionMs: Long) {
        if (path.isEmpty() || positionMs <= 0L) return
        synchronized(lock) {
            ensureLoaded(context)
            val old = map[path]
            if (old != null && kotlin.math.abs(old - positionMs) < 400L) return
            map[path] = positionMs
            prefs(context).edit().putLong(PREFIX + path, positionMs).apply()
        }
    }

    /** Marks a video as fully watched (used when playback naturally reaches the end). */
    fun markFinished(context: Context, path: String) {
        if (path.isEmpty()) return
        synchronized(lock) {
            ensureLoaded(context)
            map[path] = FINISHED_SENTINEL
            prefs(context).edit().putLong(PREFIX + path, FINISHED_SENTINEL).apply()
        }
    }

    fun clearPath(context: Context, path: String) {
        synchronized(lock) {
            ensureLoaded(context)
            map.remove(path)
            prefs(context).edit().remove(PREFIX + path).apply()
        }
    }

    fun clearAll(context: Context) {
        synchronized(lock) {
            map.clear()
            val p = prefs(context)
            val edit = p.edit()
            for (k in p.all.keys) {
                if (k.startsWith(PREFIX)) edit.remove(k)
            }
            edit.apply()
        }
    }

    /** Has the video been played at least a little? */
    fun isWatched(progressMs: Long): Boolean = progressMs >= 500L

    /** Has the video been watched to 90% (or reached the natural end)? */
    fun isFinished(progressMs: Long, durationMs: Long): Boolean {
        if (progressMs <= 0L) return false
        if (progressMs >= FINISHED_SENTINEL) return true
        if (durationMs > 0L) {
            return progressMs >= (durationMs * 9L / 10L)
        }
        return false
    }
}
