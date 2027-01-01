// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Persists the time each video path was added to the playlist, for the
 * "按加入播放列表的时间" sort modes. Older playlist entries get a synthetic increasing timestamp
 * so their existing order is preserved.
 */
object AddedAtStore {
    private const val FILE_NAME = "flowwall_added_at.json"
    private val lock = Any()
    private var loaded = false
    private val map = HashMap<String, Long>()
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "added-at-store").apply { isDaemon = true }
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun ensureLoadedLocked(context: Context) {
        if (loaded) return
        val f = file(context)
        if (f.isFile) {
            try {
                val root = JSONObject(f.readText(Charsets.UTF_8))
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = root.optLong(k, 0L)
                }
            } catch (_: Throwable) {
            }
        }
        loaded = true
    }

    fun get(context: Context, path: String): Long {
        synchronized(lock) {
            ensureLoadedLocked(context)
            return map[path] ?: 0L
        }
    }

    fun putBatch(context: Context, entries: Map<String, Long>) {
        if (entries.isEmpty()) return
        val snapshot: String
        synchronized(lock) {
            ensureLoadedLocked(context)
            map.putAll(entries)
            snapshot = serializeLocked()
        }
        scheduleWrite(context, snapshot)
    }

    /**
     * Assigns synthetic increasing timestamps (1,2,3...) to paths that have none, preserving the
     * current playlist order for the "added ascending" sort.
     */
    fun ensureSeeded(context: Context, orderedPaths: List<String>) {
        var changed = false
        val snapshot: String?
        synchronized(lock) {
            ensureLoadedLocked(context)
            for ((index, p) in orderedPaths.withIndex()) {
                if (p.isNotEmpty() && !map.containsKey(p)) {
                    map[p] = (index + 1).toLong()
                    changed = true
                }
            }
            snapshot = if (changed) serializeLocked() else null
        }
        if (snapshot != null) scheduleWrite(context, snapshot)
    }

    fun removePaths(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val snapshot: String?
        synchronized(lock) {
            ensureLoadedLocked(context)
            var changed = false
            for (p in paths) {
                if (map.remove(p) != null) changed = true
            }
            snapshot = if (changed) serializeLocked() else null
        }
        if (snapshot != null) scheduleWrite(context, snapshot)
    }

    private fun scheduleWrite(context: Context, snapshot: String) {
        try {
            // Snapshot is captured in order; a single writer thread preserves latest content.
            writer.execute { writeNow(context, snapshot) }
        } catch (_: Throwable) {
        }
    }

    private fun serializeLocked(): String {
        val root = JSONObject()
        for ((k, v) in map) root.put(k, v)
        return root.toString()
    }

    private fun writeNow(context: Context, json: String) {
        try {
            val dir = context.applicationContext.filesDir
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            val target = File(dir, FILE_NAME)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
