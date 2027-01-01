// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.data

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import org.maocide.undeadwallpaper.event.WallpaperEvent
import org.maocide.undeadwallpaper.event.WallpaperEventBus
import org.maocide.undeadwallpaper.model.VideoSettings
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * Path-based local video library. Videos are referenced in place (never copied), so adding a
 * folder with hundreds of clips costs no extra storage.
 */
class LibraryStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs = PreferencesManager(appContext)

    companion object {
        const val MAX_ADD = 5000
        private const val MAX_DEPTH = 12
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "mov", "m4v", "3gp", "3g2", "ts", "m2ts", "avi", "flv", "f4v", "mpg", "mpeg", "wmv"
        )
        private val SKIP_DIRS = setOf("android", "lost.dir", "\$recycle.bin", "system volume information")

        private val lock = Any()

        fun isVideoName(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.length - 1) return false
            return VIDEO_EXTENSIONS.contains(name.substring(dot + 1).lowercase(Locale.ROOT))
        }

        fun isVideoFile(file: File): Boolean = file.isFile && isVideoName(file.name)

        /** Recursively (or directly) collects video files; sorted, skips hidden/irrelevant dirs. */
        fun scanVideos(folder: File, recursive: Boolean, max: Int = MAX_ADD): List<File> {
            val out = ArrayList<File>()
            if (!folder.isDirectory) return out
            collect(folder, recursive, 0, out, max)
            out.sortBy { it.absolutePath.lowercase(Locale.ROOT) }
            return out
        }

        private fun collect(dir: File, recursive: Boolean, depth: Int, out: MutableList<File>, max: Int) {
            if (out.size >= max) return
            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: return
            val dirs = ArrayList<File>()
            for (child in children) {
                if (out.size >= max) return
                val name = child.name
                if (name.startsWith(".")) continue
                if (child.isDirectory) {
                    if (recursive && depth < MAX_DEPTH && !SKIP_DIRS.contains(name.lowercase(Locale.ROOT))) {
                        dirs.add(child)
                    }
                } else if (isVideoFile(child)) {
                    out.add(child)
                }
            }
            if (recursive) {
                dirs.sortBy { it.name.lowercase(Locale.ROOT) }
                for (d in dirs) collect(d, true, depth + 1, out, max)
            }
        }

        /**
         * Bounded recursive search for the first video inside [dir] (used for folder preview
         * covers and for hiding folders that contain no video). Skips dot dirs and Android
         * system data; bounded by total entries/depth so huge trees stay cheap.
         */
        fun findFirstVideo(dir: File, maxEntries: Int = 2500, maxDepth: Int = 8): File? {
            class Node(val dir: File, val depth: Int)
            val stack = ArrayDeque<Node>()
            stack.addLast(Node(dir, 0))
            var visited = 0
            while (stack.isNotEmpty() && visited < maxEntries) {
                val node = stack.removeLast()
                val children = try { node.dir.listFiles() } catch (_: Throwable) { null } ?: continue
                visited += children.size
                val subdirs = ArrayList<File>()
                for (c in children) {
                    val name = c.name
                    if (name.startsWith(".")) continue
                    if (c.isFile) {
                        if (isVideoFile(c)) return c
                    } else if (c.isDirectory && node.depth < maxDepth) {
                        val lower = name.lowercase(Locale.ROOT)
                        if (lower == "lost.dir" || lower == "\$recycle.bin") continue
                        if (node.depth == 0 && lower == "android") continue
                        if (lower == "data" || lower == "obb") {
                            val parentName = node.dir.name.lowercase(Locale.ROOT)
                            if (parentName == "android") continue
                        }
                        subdirs.add(c)
                    }
                }
                subdirs.sortByDescending { it.name.lowercase(Locale.ROOT) }
                for (d in subdirs) stack.addLast(Node(d, node.depth + 1))
            }
            return null
        }

        fun listSubfolders(dir: File): List<File> {
            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: return emptyList()
            return children.filter {
                it.isDirectory && !it.name.startsWith(".") &&
                        !SKIP_DIRS.contains(it.name.lowercase(Locale.ROOT))
            }.sortedBy { it.name.lowercase(Locale.ROOT) }
        }

        /** Direct video count and recursive video count (capped) for folder browsing. */
        fun summarizeFolder(dir: File, max: Int = MAX_ADD): FolderSummary {
            val children = try {
                dir.listFiles()
            } catch (_: Throwable) {
                null
            } ?: return FolderSummary(0, 0, 0, false)
            var direct = 0
            var sub = 0
            for (c in children) {
                if (c.name.startsWith(".")) continue
                if (c.isDirectory) {
                    if (!SKIP_DIRS.contains(c.name.lowercase(Locale.ROOT))) sub++
                } else if (isVideoFile(c)) direct++
            }
            val total = ArrayList<File>()
            collect(dir, true, 0, total, max)
            val truncated = total.size >= max
            return FolderSummary(direct, total.size, sub, truncated)
        }
    }

    data class FolderSummary(val directVideos: Int, val recursiveVideos: Int, val subfolders: Int, val truncated: Boolean)

    data class AddResult(
        val added: Int,
        val alreadyPresent: Int,
        val totalFound: Int,
        val firstPath: String?,
        val folder: String
    )

    data class DeleteResult(
        val deletedFile: Boolean,
        val removedEntry: Boolean,
        val wasActive: Boolean,
        val nextPath: String?,
        val error: String? = null
    )

    data class RefreshResult(val added: Int, val removed: Int, val activeChanged: Boolean)

    // ---------------------------------------------------------------------
    // Ordering / added-at bookkeeping
    // ---------------------------------------------------------------------

    private fun durationOf(vs: VideoSettings): Long =
        vs.durationMs?.takeIf { it > 0L } ?: MediaMetaStore.get(appContext, vs.fileName)?.durationMs?.takeIf { it > 0L } ?: 0L

    private fun comparatorFor(mode: String): Comparator<VideoSettings> = when (mode) {
        "added_desc" -> compareByDescending<VideoSettings> { AddedAtStore.get(appContext, it.fileName) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "name_asc" -> compareBy<VideoSettings> { File(it.fileName).name.lowercase(Locale.ROOT) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "name_desc" -> compareByDescending<VideoSettings> { File(it.fileName).name.lowercase(Locale.ROOT) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "mtime_desc" -> compareByDescending<VideoSettings> { File(it.fileName).lastModified() }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "mtime_asc" -> compareBy<VideoSettings> { File(it.fileName).lastModified() }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "duration_desc" -> compareByDescending<VideoSettings> { durationOf(it) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "duration_asc" -> compareBy<VideoSettings> { durationOf(it) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "size_desc" -> compareByDescending<VideoSettings> { File(it.fileName).length() }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        "size_asc" -> compareBy<VideoSettings> { File(it.fileName).length() }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
        else -> compareBy<VideoSettings> { AddedAtStore.get(appContext, it.fileName) }
            .thenBy { it.fileName.lowercase(Locale.ROOT) }
    }

    /**
     * Re-sorts the stored playlist: videos stay grouped in folder blocks (folder order =
     * first occurrence order in the playlist), and only the order inside each folder follows
     * the selected sort mode. Caller holds lock.
     */
    private fun sortStoredPlaylistLocked() {
        val list = prefs.getPlaylistSettings()
        if (list.isEmpty()) return
        AddedAtStore.ensureSeeded(appContext, list.map { it.fileName })
        val cmp = comparatorFor(prefs.getSortMode())
        val blocks = LinkedHashMap<String, MutableList<VideoSettings>>()
        for (vs in list) {
            val folder = File(vs.fileName).parent ?: ""
            blocks.getOrPut(folder) { ArrayList() }.add(vs)
        }
        val sorted = ArrayList<VideoSettings>(list.size)
        for (group in blocks.values) {
            sorted.addAll(group.sortedWith(cmp))
        }
        if (sorted.map { it.fileName } != list.map { it.fileName }) {
            prefs.savePlaylistSettings(sorted)
        }
    }

    /** Re-sorts the playlist after the sort mode changed and notifies UI/engine. */
    fun resortPlaylist() {
        synchronized(lock) {
            sortStoredPlaylistLocked()
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistReordered)
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
    }

    fun registerFolder(folder: File, recursive: Boolean) {
        val path = folder.absolutePath
        val folders = prefs.getRegisteredFolders().toMutableList()
        val idx = folders.indexOfFirst { it.path == path }
        if (idx >= 0) {
            if (recursive && !folders[idx].recursive) {
                folders[idx] = RegisteredFolder(path, true)
            }
        } else {
            folders.add(RegisteredFolder(path, recursive))
        }
        prefs.setRegisteredFolders(folders)
    }

    /**
     * Replaces the whole playlist with the videos of [folder] (one active source only) and
     * plays the first one. Existing per-video settings for matching paths are kept; playback
     * progress is never cleared. If the folder has no videos the old playlist is left untouched.
     */
    fun addFolderAndPlay(folder: File, recursive: Boolean, playFirst: Boolean = true): AddResult {
        val files = scanVideos(folder, recursive)
        if (files.isEmpty()) {
            return AddResult(0, 0, 0, null, folder.absolutePath)
        }
        var added = 0
        var already = 0
        var firstPath: String? = null
        synchronized(lock) {
            val old = prefs.getPlaylistSettings()
            val oldMap = HashMap<String, VideoSettings>()
            old.forEach { oldMap[it.fileName] = it }
            val newList = ArrayList<VideoSettings>(files.size)
            val seen = HashSet<String>()
            val newPaths = ArrayList<String>()
            for (f in files) {
                val path = f.absolutePath
                if (!seen.add(path)) continue
                val prev = oldMap[path]
                if (prev != null) {
                    already++
                    newList.add(if (prev.expectedFileSize != f.length()) prev.copy(expectedFileSize = f.length()) else prev)
                } else {
                    added++
                    newList.add(VideoSettings(fileName = path, expectedFileSize = f.length(), page = 0))
                }
                newPaths.add(path)
                if (firstPath == null) firstPath = path
            }
            val removed = old.map { it.fileName }.filter { it !in seen }
            if (removed.isNotEmpty()) AddedAtStore.removePaths(appContext, removed)
            val now = System.currentTimeMillis()
            val batch = HashMap<String, Long>()
            newPaths.forEachIndexed { i, p -> batch[p] = now + i }
            AddedAtStore.putBatch(appContext, batch)
            prefs.savePlaylistSettings(newList)
            // One active source only: forget all previously registered folders.
            prefs.setRegisteredFolders(listOf(RegisteredFolder(folder.absolutePath, recursive)))
            sortStoredPlaylistLocked()
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (playFirst && firstPath != null) {
            playPath(firstPath, null, emit = true)
        }
        return AddResult(
            added = added,
            alreadyPresent = already,
            totalFound = files.size,
            firstPath = firstPath,
            folder = folder.absolutePath
        )
    }

    /**
     * Replaces the whole playlist with [files] (one active source only). If no valid video
     * is given the old playlist is left untouched.
     */
    fun addFilesAndPlay(files: List<File>, playFirst: Boolean = true): AddResult {
        val valid = files.filter { isVideoFile(it) }
        if (valid.isEmpty()) return AddResult(0, 0, 0, null, "")
        var added = 0
        var already = 0
        var firstPath: String? = null
        synchronized(lock) {
            val old = prefs.getPlaylistSettings()
            val oldMap = HashMap<String, VideoSettings>()
            old.forEach { oldMap[it.fileName] = it }
            val newList = ArrayList<VideoSettings>(valid.size)
            val seen = HashSet<String>()
            val newPaths = ArrayList<String>()
            for (f in valid) {
                val path = f.absolutePath
                if (!seen.add(path)) continue
                val prev = oldMap[path]
                if (prev != null) {
                    already++
                    newList.add(if (prev.expectedFileSize != f.length()) prev.copy(expectedFileSize = f.length()) else prev)
                } else {
                    added++
                    newList.add(VideoSettings(fileName = path, expectedFileSize = f.length(), page = 0))
                }
                newPaths.add(path)
                if (firstPath == null) firstPath = path
            }
            val removed = old.map { it.fileName }.filter { it !in seen }
            if (removed.isNotEmpty()) AddedAtStore.removePaths(appContext, removed)
            val now = System.currentTimeMillis()
            val batch = HashMap<String, Long>()
            newPaths.forEachIndexed { i, p -> batch[p] = now + i }
            AddedAtStore.putBatch(appContext, batch)
            prefs.savePlaylistSettings(newList)
            prefs.setRegisteredFolders(emptyList())
            sortStoredPlaylistLocked()
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (playFirst && firstPath != null) playPath(firstPath, null, emit = true)
        return AddResult(added, already, valid.size, firstPath, valid.firstOrNull()?.parent ?: "")
    }

    /** Copies a content:// video into app-private external storage and adds it to the playlist. */
    fun importContentAndPlay(uri: Uri, playFirst: Boolean = true): AddResult {
        val imported = importContentUris(listOf(uri))
        if (imported.isEmpty()) {
            return AddResult(0, 0, 0, null, "")
        }
        return addFilesAndPlay(imported, playFirst)
    }

    /**
     * Copies every content:// video to app-private storage with a unique name (never overwrites an
     * existing import; writes to a .part temp file first, then renames atomically).
     */
    fun importContentUris(uris: List<Uri>): List<File> {
        val dir = File(appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "imported")
        if (!dir.exists()) dir.mkdirs()
        val out = ArrayList<File>()
        for (uri in uris) {
            val file = importOne(uri, dir) ?: continue
            out.add(file)
        }
        return out
    }

    private fun importOne(uri: Uri, dir: File): File? {
        var displayName = "video_${System.currentTimeMillis()}.mp4"
        try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val clean = displayName.replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim()
            .ifEmpty { "video.mp4" }
        val dot = clean.lastIndexOf('.')
        val ext = if (dot > 0 && clean.length - dot <= 10) clean.substring(dot) else ".mp4"
        if (!isVideoName("video$ext")) return null
        val base = (if (dot > 0) clean.substring(0, dot) else clean).take(60).ifEmpty { "video" }
        val stamp = System.currentTimeMillis()
        var outFile: File? = null
        for (i in 0 until 1000) {
            val candidate = File(dir, if (i == 0) "${base}_$stamp$ext" else "${base}_${stamp}_$i$ext")
            if (!candidate.exists()) {
                outFile = candidate
                break
            }
        }
        val target = outFile ?: return null
        val tmp = File(dir, ".${target.name}.part")
        try {
            if (tmp.exists()) tmp.delete()
            val ok = appContext.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out, 256 * 1024) }
                true
            } ?: false
            if (!ok || !tmp.isFile || tmp.length() == 0L) {
                try { tmp.delete() } catch (_: Throwable) {}
                return null
            }
            if (!tmp.renameTo(target)) {
                // Rename normally succeeds in the same dir; if not, copy into a new unique name.
                try { tmp.delete() } catch (_: Throwable) {}
                return null
            }
            return target
        } catch (_: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            return null
        }
    }

    /**
     * Replaces the playlist with videos from the given files/folders in one transaction.
     * A single folder keeps its registered-folder metadata; multiple sources are merged once.
     */
    fun addSourcesAndPlay(files: List<File>, folders: List<File>, playFirst: Boolean = true): AddResult {
        if (folders.size == 1 && files.isEmpty()) {
            return addFolderAndPlay(folders[0], recursive = true, playFirst = playFirst)
        }
        val merged = LinkedHashMap<String, File>()
        for (f in files) {
            if (isVideoFile(f)) merged.putIfAbsent(f.absolutePath, f)
        }
        for (d in folders) {
            if (!d.isDirectory) continue
            for (f in scanVideos(d, recursive = true)) {
                merged.putIfAbsent(f.absolutePath, f)
                if (merged.size >= MAX_ADD) break
            }
            if (merged.size >= MAX_ADD) break
        }
        if (merged.isEmpty()) return AddResult(0, 0, 0, null, "")
        return addFilesAndPlay(merged.values.take(MAX_ADD), playFirst)
    }

    /** Sets the active video; optionally starts playback at [seekMs]. */
    fun playPath(path: String, seekMs: Long? = null, emit: Boolean = true) {
        val file = File(path)
        if (!file.isFile) return
        prefs.saveActiveVideoUri(PreferencesManager.keyToUri(path))
        prefs.saveAnchorVideoUri(PreferencesManager.keyToUri(path))
        if (emit) {
            WallpaperEventBus.emit(WallpaperEvent.PlayRequested(path, seekMs))
        }
    }

    /**
     * Removes the entry (and optionally deletes the video file). If it was the active video the
     * next item in the list becomes active and the engine is notified.
     */
    fun deleteVideoFromLibrary(path: String, deleteFile: Boolean, emitUriChanged: Boolean = true): DeleteResult {
        val file = File(path)
        var wasActive = false
        var nextPath: String? = null
        var removed = false
        var deleted = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings().toMutableList()
            val idx = current.indexOfFirst { it.fileName == path }
            if (idx < 0) {
                return DeleteResult(false, false, false, null, "不在播放列表里")
            }
            if (current.size <= 1) {
                return DeleteResult(false, false, false, null, "播放列表只剩 1 个视频，至少保留 1 个（请先添加别的视频）")
            }
            if (deleteFile) {
                if (file.exists()) {
                    deleted = try { file.delete() } catch (_: Throwable) { false }
                    if (!deleted) {
                        return DeleteResult(false, false, false, null, "删除文件失败（需要所有文件访问权限或文件被占用）")
                    }
                } else {
                    deleted = true // already gone
                }
            }
            val activeKey = prefs.getActiveVideoKey()
            wasActive = activeKey == path
            // choose the next existing video (prefer the following item)
            if (current.size > 1) {
                for (step in 1 until current.size) {
                    val candidate = current[(idx + step) % current.size].fileName
                    if (candidate != path && File(candidate).isFile) {
                        nextPath = candidate
                        break
                    }
                }
            }
            current.removeAt(idx)
            prefs.savePlaylistSettings(current)
            AddedAtStore.removePaths(appContext, listOf(path))
            // Playback progress is kept forever (unless the app's data is cleared / uninstalled),
            // even when the video is removed from the playlist or its file is deleted.
            removed = true
            if (wasActive) {
                if (nextPath != null) {
                    prefs.saveActiveVideoUri(PreferencesManager.keyToUri(nextPath!!))
                    prefs.saveAnchorVideoUri(PreferencesManager.keyToUri(nextPath!!))
                } else {
                    prefs.clearActiveVideoUri()
                }
            }
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (wasActive && emitUriChanged) {
            WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        }
        return DeleteResult(deleted, removed, wasActive, nextPath)
    }

    /** Keeps only the currently active video (and leaves the registered folders alone). */
    fun clearPlaylistKeepCurrent(): Int {
        var removedCount = 0
        var activeChanged = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings()
            val activeKey = prefs.getActiveVideoKey()
            var keep = if (activeKey != null) current.find { it.fileName == activeKey && File(it.fileName).isFile } else null
            // Module rule: the playlist must keep at least one playable video.
            if (keep == null) keep = current.firstOrNull { File(it.fileName).isFile }
            removedCount = current.size - (if (keep != null) 1 else 0)
            prefs.savePlaylistSettings(if (keep != null) listOf(keep) else emptyList())
            AddedAtStore.removePaths(appContext, current.filter { it.fileName != keep?.fileName }.map { it.fileName })
            if (keep == null) {
                prefs.clearActiveVideoUri()
                activeChanged = activeKey != null
            } else if (activeKey != keep.fileName) {
                prefs.saveActiveVideoUri(PreferencesManager.keyToUri(keep.fileName))
                prefs.saveAnchorVideoUri(PreferencesManager.keyToUri(keep.fileName))
                activeChanged = true
            }
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (activeChanged) WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        return removedCount
    }

    /**
     * Clears all videos of one folder tag from the playlist (files are NOT deleted).
     * Keeps at least one playable video overall; if the active video was in that folder it
     * switches to the first remaining one.
     */
    fun clearFolderFromPlaylist(folderPath: String): Int {
        var removedCount = 0
        var activeChanged = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings()
            val inFolder = current.filter { File(it.fileName).parent == folderPath }
            if (inFolder.isEmpty()) return 0
            val others = current.filter { File(it.fileName).parent != folderPath }
            val activeKey = prefs.getActiveVideoKey()
            val kept: List<VideoSettings>
            val removed: List<VideoSettings>
            if (others.isNotEmpty()) {
                kept = others
                removed = inFolder
            } else {
                // Only this folder is in the playlist: keep current (or first) video, like "清空只留当前".
                val keep = inFolder.find { it.fileName == activeKey && File(it.fileName).isFile }
                    ?: inFolder.firstOrNull { File(it.fileName).isFile }
                    ?: inFolder.first()
                kept = listOf(keep)
                removed = inFolder.filter { it.fileName != keep.fileName }
            }
            removedCount = removed.size
            prefs.savePlaylistSettings(kept)
            AddedAtStore.removePaths(appContext, removed.map { it.fileName })
            sortStoredPlaylistLocked()
            val finalList = prefs.getPlaylistSettings()
            if (activeKey == null || finalList.none { it.fileName == activeKey } || !File(activeKey).isFile) {
                val next = finalList.firstOrNull { File(it.fileName).isFile } ?: finalList.firstOrNull()
                if (next != null) {
                    prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next.fileName))
                    prefs.saveAnchorVideoUri(PreferencesManager.keyToUri(next.fileName))
                } else {
                    prefs.clearActiveVideoUri()
                }
                activeChanged = true
            }
        }
        WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (activeChanged) WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        return removedCount
    }

    /** Removes playlist entries whose files no longer exist. Returns number removed. */
    fun pruneMissingEntries(): Int {
        var removed = 0
        var activeChanged = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings()
            val kept = current.filter { File(it.fileName).isFile }
            removed = current.size - kept.size
            if (removed > 0) {
                prefs.savePlaylistSettings(kept)
                AddedAtStore.removePaths(appContext, current.filter { !File(it.fileName).isFile }.map { it.fileName })
                val activeKey = prefs.getActiveVideoKey()
                if (activeKey == null || kept.none { it.fileName == activeKey }) {
                    val next = kept.firstOrNull()
                    if (next != null) {
                        prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next.fileName))
                    } else {
                        prefs.clearActiveVideoUri()
                    }
                    activeChanged = true
                }
            }
        }
        if (removed > 0) {
            WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
            if (activeChanged) WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        }
        return removed
    }

    /** Rescans all registered folders: adds new files and prunes missing ones. */
    fun refreshRegisteredFolders(): RefreshResult {
        var added = 0
        var addedPlayFirst: String? = null
        val folders = prefs.getRegisteredFolders()
        val allScanned = LinkedHashSet<String>()
        for (f in folders) {
            val dir = File(f.path)
            if (!dir.isDirectory) continue
            for (file in scanVideos(dir, f.recursive)) {
                allScanned.add(file.absolutePath)
            }
        }
        var removed = 0
        var activeChanged = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings().toMutableList()
            AddedAtStore.ensureSeeded(appContext, current.map { it.fileName })
            val existing = HashSet<String>()
            current.forEach { existing.add(it.fileName) }
            val newPaths = ArrayList<String>()
            for (path in allScanned) {
                if (existing.add(path)) {
                    val file = File(path)
                    if (file.isFile) {
                        current.add(VideoSettings(fileName = path, expectedFileSize = file.length(), page = 0))
                        newPaths.add(path)
                        added++
                        if (addedPlayFirst == null) addedPlayFirst = path
                    }
                }
            }
            // update sizes for existing
            for (i in current.indices) {
                val f = File(current[i].fileName)
                if (f.isFile) {
                    if (current[i].expectedFileSize != f.length()) {
                        current[i] = current[i].copy(expectedFileSize = f.length())
                    }
                }
            }
            val removedPaths = current.filter { !File(it.fileName).isFile }.map { it.fileName }
            val kept = current.filter { File(it.fileName).isFile }
            removed = current.size - kept.size
            prefs.savePlaylistSettings(kept)
            if (removedPaths.isNotEmpty()) AddedAtStore.removePaths(appContext, removedPaths)
            if (newPaths.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val batch = HashMap<String, Long>()
                newPaths.forEachIndexed { i, p -> batch[p] = now + i }
                AddedAtStore.putBatch(appContext, batch)
            }
            sortStoredPlaylistLocked()
            val finalList = prefs.getPlaylistSettings()
            val activeKey = prefs.getActiveVideoKey()
            if (activeKey == null || finalList.none { it.fileName == activeKey } || !File(activeKey).isFile) {
                val next = if (addedPlayFirst != null && finalList.any { it.fileName == addedPlayFirst })
                    addedPlayFirst else finalList.firstOrNull { File(it.fileName).isFile }?.fileName
                if (next != null) {
                    prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next))
                } else {
                    prefs.clearActiveVideoUri()
                }
                activeChanged = true
            }
        }
        if (added > 0 || removed > 0) WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
        if (activeChanged) WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        return RefreshResult(added, removed, activeChanged)
    }

    /**
     * Makes sure the active URI points at an existing playlist video. Returns true if it was changed.
     * Does NOT emit events; callers decide.
     */
    fun ensureActiveValid(emitEvents: Boolean = false): Boolean {
        // Without All-Files access every external path looks missing; never wipe state then.
        if (!Environment.isExternalStorageManager()) return false
        var changed = false
        synchronized(lock) {
            val current = prefs.getPlaylistSettings()
            val activeKey = prefs.getActiveVideoKey()
            if (activeKey == null || current.none { it.fileName == activeKey } || !File(activeKey).isFile) {
                val next = current.firstOrNull { File(it.fileName).isFile }
                if (next != null) {
                    prefs.saveActiveVideoUri(PreferencesManager.keyToUri(next.fileName))
                } else {
                    prefs.clearActiveVideoUri()
                }
                changed = true
            }
        }
        if (changed && emitEvents) {
            WallpaperEventBus.emit(WallpaperEvent.PlaylistChanged)
            WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        }
        return changed
    }

    /** Deletes cached thumbnails / ambient backdrops of a path via VideoFileManager helper. */
    fun cleanupCachesFor(path: String) {
        try {
            VideoFileManager(appContext).deleteCachedArtifactsOnly(File(path))
        } catch (_: Throwable) {
        }
    }
}
