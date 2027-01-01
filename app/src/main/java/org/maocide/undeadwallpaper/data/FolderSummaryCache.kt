// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Persistent cache for folder video counts so re-entering the folder browser is instant
 * instead of recursively scanning the whole tree again. Manual "刷新统计" clears it.
 */
object FolderSummaryCache {
    private const val FILE_NAME = "folder_summary_cache.json"
    private const val TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_ENTRIES = 6000

    private data class Entry(
        val direct: Int,
        val recursive: Int,
        val subfolders: Int,
        val truncated: Boolean,
        val at: Long
    )

    private val lock = Any()
    private var loaded = false
    private val map = HashMap<String, Entry>()
    private var savePending = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "folder-summary-cache").apply { isDaemon = true }
    }

    private fun file(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        val f = file(context)
        if (f.isFile) {
            try {
                val root = JSONObject(f.readText(Charsets.UTF_8))
                val keys = root.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = root.optJSONArray(k) ?: continue
                    if (arr.length() >= 5) {
                        map[k] = Entry(
                            direct = arr.optInt(0),
                            recursive = arr.optInt(1),
                            subfolders = arr.optInt(2),
                            truncated = arr.optInt(3) != 0,
                            at = arr.optLong(4)
                        )
                    }
                }
            } catch (_: Throwable) {
            }
        }
        loaded = true
    }

    fun get(context: Context, path: String): LibraryStore.FolderSummary? {
        synchronized(lock) {
            ensureLoaded(context)
            val e = map[path] ?: return null
            if (System.currentTimeMillis() - e.at > TTL_MS) {
                map.remove(path)
                return null
            }
            return LibraryStore.FolderSummary(e.direct, e.recursive, e.subfolders, e.truncated)
        }
    }

    fun put(context: Context, path: String, summary: LibraryStore.FolderSummary) {
        synchronized(lock) {
            ensureLoaded(context)
            if (map.size > MAX_ENTRIES) {
                // Drop expired entries; if still too many, clear (cache will rebuild lazily).
                val now = System.currentTimeMillis()
                map.entries.removeAll { now - it.value.at > TTL_MS }
                if (map.size > MAX_ENTRIES) map.clear()
            }
            map[path] = Entry(
                direct = summary.directVideos,
                recursive = summary.recursiveVideos,
                subfolders = summary.subfolders,
                truncated = summary.truncated,
                at = System.currentTimeMillis()
            )
        }
        scheduleSave(context)
    }

    fun clear(context: Context) {
        synchronized(lock) {
            ensureLoaded(context)
            map.clear()
            savePending = false
        }
        mainHandler.removeCallbacksAndMessages(null)
        writer.execute {
            try {
                val f = file(context)
                if (f.exists()) f.delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun flush(context: Context) {
        val json: String
        synchronized(lock) {
            ensureLoaded(context)
            json = serializeLocked()
            savePending = false
        }
        mainHandler.removeCallbacksAndMessages(null)
        writer.execute { writeNow(context, json) }
    }

    private fun scheduleSave(context: Context) {
        synchronized(lock) {
            if (savePending) return
            savePending = true
        }
        mainHandler.postDelayed({
            val json: String
            synchronized(lock) {
                ensureLoaded(context)
                json = serializeLocked()
                savePending = false
            }
            try {
                writer.execute { writeNow(context, json) }
            } catch (_: Throwable) {
            }
        }, 900L)
    }

    private fun serializeLocked(): String {
        val root = JSONObject()
        for ((k, e) in map) {
            val arr = JSONArray()
            arr.put(e.direct).put(e.recursive).put(e.subfolders).put(if (e.truncated) 1 else 0).put(e.at)
            root.put(k, arr)
        }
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
