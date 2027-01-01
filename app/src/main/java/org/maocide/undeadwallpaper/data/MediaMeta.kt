// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import java.util.concurrent.ConcurrentHashMap

/** In-memory metadata cache so probing visible list rows never rewrites the big playlist JSON. */
data class MediaMeta(val durationMs: Long = 0L, val width: Int = 0, val height: Int = 0, val fps: Int = 0)

object MediaMetaStore {
    private val map = ConcurrentHashMap<String, MediaMeta>()

    fun get(path: String): MediaMeta? = map[path]

    fun put(path: String, meta: MediaMeta) {
        map[path] = meta
    }

    fun remove(path: String) {
        map.remove(path)
    }
}
