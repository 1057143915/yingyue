// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** In-memory (and disk-persisted) metadata cache so list rows never re-probe videos. */
data class MediaMeta(val durationMs: Long = 0L, val width: Int = 0, val height: Int = 0, val fps: Int = 0)

object MediaMetaStore {
    private const val FILE_NAME = "media_meta_cache.txt"
    private val map = ConcurrentHashMap<String, MediaMeta>()
    private val loaded = AtomicBoolean(false)
    private val saveScheduled = AtomicBoolean(false)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "media-meta-store").apply { isDaemon = true }
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun ensureLoaded(context: Context) {
        if (!loaded.compareAndSet(false, true)) return
        val f = file(context)
        if (!f.isFile) return
        try {
            f.forEachLine { line ->
                if (line.isEmpty()) return@forEachLine
                val parts = line.split('\t', limit = 5)
                if (parts.size == 5) {
                    val dur = parts[0].toLongOrNull() ?: 0L
                    val w = parts[1].toIntOrNull() ?: 0
                    val h = parts[2].toIntOrNull() ?: 0
                    val fps = parts[3].toIntOrNull() ?: 0
                    val path = parts[4]
                    if (path.isNotEmpty() && (dur > 0L || w > 0 || h > 0)) {
                        map[path] = MediaMeta(dur, w, h, fps)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** Loads the persisted cache ahead of time (e.g. from a background warm-up thread). */
    fun preload(context: Context) {
        ensureLoaded(context)
    }

    fun get(context: Context, path: String): MediaMeta? {
        ensureLoaded(context)
        return map[path]
    }

    fun get(path: String): MediaMeta? = map[path]

    fun put(context: Context, path: String, meta: MediaMeta) {
        ensureLoaded(context)
        map[path] = meta
        scheduleSave(context)
    }

    fun remove(context: Context, path: String) {
        ensureLoaded(context)
        if (map.remove(path) != null) scheduleSave(context)
    }

    private fun scheduleSave(context: Context) {
        if (!saveScheduled.compareAndSet(false, true)) return
        try {
            writer.execute {
                try {
                    Thread.sleep(800)
                } catch (_: InterruptedException) {
                }
                saveScheduled.set(false)
                val sb = StringBuilder()
                for ((k, v) in map) {
                    if (v.durationMs <= 0L && v.width <= 0 && v.height <= 0) continue
                    sb.append(v.durationMs).append('\t')
                        .append(v.width).append('\t')
                        .append(v.height).append('\t')
                        .append(v.fps).append('\t')
                        .append(k).append('\n')
                }
                try {
                    val dir = context.applicationContext.filesDir
                    val tmp = File(dir, "$FILE_NAME.tmp")
                    tmp.writeText(sb.toString(), Charsets.UTF_8)
                    val target = File(dir, FILE_NAME)
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        target.writeText(sb.toString(), Charsets.UTF_8)
                        tmp.delete()
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
