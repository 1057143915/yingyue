// SPDX-License-Identifier: GPL-3.0-only
// Forked from UndeadWallpaper (C) 2025-2026 maocide; UI rewritten for random wallpaper use.

package org.maocide.undeadwallpaper.ui

import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.provider.DocumentsContract
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.PopupWindow
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.maocide.undeadwallpaper.BuildConfig
import org.maocide.undeadwallpaper.R
import org.maocide.undeadwallpaper.data.LibraryStore
import org.maocide.undeadwallpaper.data.MediaMetaStore
import org.maocide.undeadwallpaper.data.PreferencesManager
import org.maocide.undeadwallpaper.data.ProgressStore
import org.maocide.undeadwallpaper.data.VideoFileManager
import org.maocide.undeadwallpaper.databinding.ActivityMainRandBinding
import org.maocide.undeadwallpaper.databinding.ItemFolderBinding
import org.maocide.undeadwallpaper.event.WallpaperEvent
import org.maocide.undeadwallpaper.event.WallpaperEventBus
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.model.ScalingMode
import org.maocide.undeadwallpaper.service.UndeadWallpaperService
import org.maocide.undeadwallpaper.utils.MediaAnalyzer
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainRandBinding
    private lateinit var prefs: PreferencesManager
    private lateinit var library: LibraryStore
    private lateinit var videoFileManager: VideoFileManager
    private lateinit var adapter: PlaylistAdapter
    private lateinit var folderAdapter: FolderGridAdapter

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probingPaths = HashSet<String>()
    // Keep at most 2 media probes running at once so fast scrolling can't spin up dozens of decoders.
    private val probeSemaphore = Semaphore(2)

    private var allRows: List<PlaylistAdapter.Item> = emptyList()
    private var filteredRows: List<PlaylistAdapter.Item> = emptyList()
    private var folderFilter: String? = null
    private var unplayedOnly: Boolean = false
    private var searchQuery: String = ""
    private var hideCompletedFolders: Boolean = false
    private var pendingScrollToCurrent = false
    private var bannerKind = 0

    companion object {
        @Volatile private var lastAutoScanAt = 0L
    }

    private val speedValues = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private val speedLabels = arrayOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")

    private val folderPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) handlePickedTree(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.setBackgroundDrawableResource(R.color.dark_background)
        } catch (_: Throwable) {
        }
        prefs = PreferencesManager(this)
        unplayedOnly = prefs.isUnplayedOnly()
        hideCompletedFolders = prefs.isHideCompletedFolders()
        library = LibraryStore(this)
        videoFileManager = VideoFileManager(this)

        val startAt = SystemClock.uptimeMillis()
        binding = ActivityMainRandBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupToolbar()
        setupRecycler()
        setupListeners()
        setupPermissionBanner()

        library.ensureActiveValid(false)
        if (intent != null && handleShareIntent(intent)) {
            // handled asynchronously
        }
        refreshUi(scrollToCurrent = true)
        if (intent?.getBooleanExtra("from_gesture", false) == true) {
            focusCurrentFolder()
        }
        val readyMs = SystemClock.uptimeMillis() - startAt
    }

    private fun focusCurrentFolder() {
        val cur = prefs.getActiveVideoKey() ?: return
        val parent = File(cur).parent ?: return
        if (allRows.any { it.folderPath == parent }) {
            folderFilter = parent
            pendingScrollToCurrent = true
            rebuildFolderChips()
            applyFilter()
            updateSummary()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleShareIntent(intent)) {
            refreshUi(scrollToCurrent = false)
        } else if (intent.getBooleanExtra("from_gesture", false)) {
            refreshUi(scrollToCurrent = true)
            focusCurrentFolder()
        } else {
            refreshUi(scrollToCurrent = true)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
        refreshUi(scrollToCurrent = false)
        // The wallpaper engine saves the paused position a moment after losing visibility;
        // refresh once more shortly after so the "正在播" item shows the fresh time.
        binding.root.postDelayed({
            if (!isFinishing && !isDestroyed) refreshUi(scrollToCurrent = false)
        }, 800L)
        maybeAutoDiscover()
    }

    private fun maybeAutoDiscover() {
        if (!prefs.isAutoDiscoverEnabled()) return
        val now = System.currentTimeMillis()
        if (now - lastAutoScanAt < 5 * 60 * 1000L) return
        lastAutoScanAt = now
        ioScope.launch {
            val res = try { library.refreshRegisteredFolders() } catch (_: Throwable) { null }
            if (res != null && (res.added > 0 || res.removed > 0)) {
                withContext(Dispatchers.Main) {
                    AppUtils.toast(this@MainActivity, "自动发现：新增 ${res.added} 个视频，移除 ${res.removed} 个")
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        adapter.shutdown()
    }

    // ------------------------------------------------------------------
    // UI setup
    // ------------------------------------------------------------------

    private fun setupToolbar() {
        binding.btnFolderPage.setOnClickListener {
            startActivity(Intent(this, FolderBrowserActivity::class.java))
        }
        binding.mainStatusText.setOnClickListener {
            val active = prefs.getActiveVideoKey()
            if (active == null) {
                AppUtils.toast(this, "当前没有正在播放的视频")
                return@setOnClickListener
            }
            if (folderFilter == null) {
                val parent = File(active).parent
                if (parent != null && allRows.any { it.folderPath == parent }) {
                    folderFilter = parent
                    rebuildFolderChips()
                    applyFilter()
                    updateSummary()
                }
            }
            val idx = filteredRows.indexOfFirst { it.path == active }
            if (idx >= 0) {
                binding.playlistRecycler.scrollToPosition(idx)
                AppUtils.toast(this, "已定位到当前播放")
            } else {
                AppUtils.toast(this, "当前视频不在当前筛选里")
            }
        }
        binding.btnOverflow.setOnClickListener { anchor -> showOverflowMenu(anchor) }
    }

    private fun showOverflowMenu(anchor: View) {
        val entries = listOf(
            "添加文件夹" to R.id.menu_add_folder,
            "刷新扫描" to R.id.menu_refresh,
            "播放顺序" to R.id.menu_play_order,
            "视频显示方式" to R.id.menu_display_mode,
            "搜索" to R.id.menu_search,
            "排序方式" to R.id.menu_sort_order,
            "全局倍速" to R.id.menu_global_speed,
            "设置" to R.id.menu_settings,
            "关于" to R.id.menu_about
        )
        val density = resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            cornerRadius = 12f * density
            setColor(0xFF1B2620.toInt())
            setStroke((1f * density).toInt(), 0xFF2C3B33.toInt())
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding((3f * density).toInt(), (3f * density).toInt(), (3f * density).toInt(), (3f * density).toInt())
        }
        val popup = PopupWindow(
            container,
            (150f * density).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 8f * density
        }
        for ((label, id) in entries) {
            val tv = TextView(this).apply {
                text = label
                textSize = 12.5f
                setTextColor(0xFFE8F2EC.toInt())
                setPadding((12f * density).toInt(), (4f * density).toInt(), (12f * density).toInt(), (4f * density).toInt())
                background = selectableItemBackgroundDrawable()
                setOnClickListener {
                    popup.dismiss()
                    handleMenuAction(id)
                }
            }
            container.addView(tv)
        }
        popup.showAsDropDown(anchor, 0, (2f * density).toInt(), Gravity.END)
    }

    private fun selectableItemBackgroundDrawable(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        return if (theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true) && out.resourceId != 0) {
            androidx.core.content.ContextCompat.getDrawable(this, out.resourceId)
        } else null
    }

    private fun handleMenuAction(id: Int) {
        when (id) {
            R.id.menu_add_folder -> openFolderPicker()
            R.id.menu_refresh -> refreshScan()
            R.id.menu_play_order -> showPlayOrderDialog()
            R.id.menu_display_mode -> showDisplayModeDialog()
            R.id.menu_sort_order -> showSortOrderDialog()
            R.id.menu_search -> showSearchDialog()
            R.id.menu_global_speed -> showGlobalSpeedDialog()
            R.id.menu_settings -> startActivity(Intent(this, SettingsActivity::class.java))
            R.id.menu_about -> showAboutDialog()
        }
    }

    private fun setupRecycler() {
        adapter = PlaylistAdapter(
            context = this,
            videoFileManager = videoFileManager,
            onClick = { path -> playItem(path) },
            onMenu = { path -> showItemMenu(path) },
            onNeedProbe = { path -> probeMetadata(path) }
        )
        binding.playlistRecycler.layoutManager = GridLayoutManager(this, 4)
        binding.playlistRecycler.adapter = adapter
        folderAdapter = FolderGridAdapter { tile ->
            folderFilter = tile.path
            pendingScrollToCurrent = false
            rebuildFolderChips()
            applyFilter()
            updateSummary()
        }
        binding.folderGrid.layoutManager = GridLayoutManager(this, 4)
        binding.folderGrid.adapter = folderAdapter
    }

    private fun setupListeners() {
        binding.emptyAddBtn.setOnClickListener {
            startActivity(Intent(this, FolderBrowserActivity::class.java))
        }
        binding.btnSetWallpaper.setOnClickListener { applyWallpaper() }
        binding.permissionButton.setOnClickListener {
            when (bannerKind) {
                1 -> AppUtils.openAllFilesSettings(this)
                2 -> AppUtils.openUsageAccessSettings(this)
                else -> AppUtils.openAppDetails(this)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WallpaperEventBus.events.collect { event ->
                    when (event) {
                        is WallpaperEvent.PlaylistChanged,
                        is WallpaperEvent.PlaylistReordered,
                        is WallpaperEvent.VideoUriChanged,
                        is WallpaperEvent.ActiveVideoChanged,
                        is WallpaperEvent.PlaybackModeChanged -> {
                            refreshUi(scrollToCurrent = false)
                        }
                        else -> { /* no UI refresh needed */ }
                    }
                }
            }
        }
    }

    private fun setupPermissionBanner() {
        updatePermissionBanner()
    }

    private fun updatePermissionBanner() {
        if (!AppUtils.isAllFilesGranted(this)) {
            bannerKind = 1
            binding.permissionBanner.visibility = View.VISIBLE
            binding.permissionText.text = "需要「所有文件访问」权限才能读取和删除手机中的视频"
            binding.permissionButton.text = "去授权"
        } else {
            bannerKind = 0
            binding.permissionBanner.visibility = View.GONE
        }
    }

    // ------------------------------------------------------------------
    // List loading / filtering
    // ------------------------------------------------------------------

    private fun refreshUi(scrollToCurrent: Boolean) {
        if (isFinishing) return
        if (scrollToCurrent) pendingScrollToCurrent = true
        val settings = prefs.getPlaylistSettings()
        val activeKey = prefs.getActiveVideoKey()
        val progressAll = ProgressStore.all(this)
        val rows = ArrayList<PlaylistAdapter.Item>(settings.size)
        for (vs in settings) {
            val path = vs.fileName
            val file = File(path)
            val progress = progressAll[path] ?: -1L
            val meta = MediaMetaStore.get(path)
            val dur = meta?.durationMs?.takeIf { it > 0L } ?: (vs.durationMs ?: 0L)
            val parent = file.parent ?: ""
            val folderName = if (parent.isEmpty()) "" else File(parent).name.ifEmpty { parent }
            val size = when {
                vs.expectedFileSize != null && vs.expectedFileSize!! > 0L -> vs.expectedFileSize!!
                file.exists() -> file.length()
                else -> 0L
            }
            rows.add(
                PlaylistAdapter.Item(
                    path = path,
                    title = vs.getEffectiveDisplayName(),
                    folderName = folderName,
                    folderPath = parent,
                    durationMs = dur,
                    width = meta?.width?.takeIf { it > 0 } ?: (vs.width ?: 0),
                    height = meta?.height?.takeIf { it > 0 } ?: (vs.height ?: 0),
                    fps = meta?.fps?.takeIf { it > 0 } ?: (vs.fps ?: 0),
                    sizeBytes = size,
                    progressMs = progress,
                    isCurrent = path == activeKey,
                    isWatched = ProgressStore.isWatched(progress),
                    isFinished = ProgressStore.isFinished(progress, dur)
                )
            )
        }
        allRows = rows

        if (folderFilter != null && rows.none { it.folderPath == folderFilter }) {
            folderFilter = null
        }

        rebuildFolderChips()
        applyFilter()
        updateSummary()
    }

    private fun rebuildFolderChips() {
        val container = binding.folderChips
        container.removeAllViews()
        val counts = LinkedHashMap<String, Int>()
        val allDoneByFolder = HashMap<String, Boolean>()
        for (row in allRows) {
            val key = row.folderPath
            counts[key] = (counts[key] ?: 0) + 1
            allDoneByFolder[key] = (allDoneByFolder[key] ?: true) && row.isFinished
        }
        val allDone = allRows.isNotEmpty() && allRows.all { it.isFinished }
        val allLabel = "全部 (${allRows.size}${if (allDone) " ✅" else ""})"
        val allChip = AppUtils.makeChip(this, allLabel, folderFilter == null)
        allChip.setOnClickListener {
            folderFilter = null
            rebuildFolderChips()
            applyFilter()
            updateSummary()
        }
        allChip.setOnLongClickListener {
            showChipLongPressDialog(null, "全部")
            true
        }
        container.addView(allChip)

        // Keep folder chips in the same order as the playlist (playback order), not alphabetical.
        val sorted = counts.entries
        val hiddenCompleted = if (hideCompletedFolders) {
            sorted.filter { allDoneByFolder[it.key] == true }.map { it.key }.toHashSet()
        } else emptySet()
        if (folderFilter != null && hiddenCompleted.contains(folderFilter)) {
            folderFilter = null
        }
        for ((path, count) in sorted) {
            val name = if (path.isEmpty()) "(未知目录)" else File(path).name.ifEmpty { path }
            val done = allDoneByFolder[path] == true
            if (hideCompletedFolders && done) continue
            val label = "$name ($count${if (done) " ✅" else ""})"
            val chip = AppUtils.makeChip(this, label, folderFilter == path)
            chip.tag = path
            chip.setOnClickListener {
                folderFilter = path
                rebuildFolderChips()
                applyFilter()
                updateSummary()
            }
            chip.setOnLongClickListener {
                showChipLongPressDialog(path, name)
                true
            }
            container.addView(chip)
        }
        if (folderFilter != null) {
            val selected = (0 until container.childCount)
                .map { container.getChildAt(it) }
                .firstOrNull { it.tag == folderFilter }
            if (selected != null) {
                binding.folderChipsScroll.post {
                    binding.folderChipsScroll.smoothScrollTo((selected.left - AppUtils.dp(this, 40)).coerceAtLeast(0), 0)
                }
            }
        }
    }

    private data class FolderTile(val path: String, val name: String, val count: Int, val done: Boolean)

    private fun buildFolderTiles(): List<FolderTile> {
        class Acc(var count: Int = 0, var done: Boolean = true, var visible: Boolean = false)
        val map = LinkedHashMap<String, Acc>()
        for (row in allRows) {
            val matchesUnplayed = !unplayedOnly || !row.isWatched || row.isCurrent
            val acc = map.getOrPut(row.folderPath) { Acc() }
            acc.count++
            acc.done = acc.done && row.isFinished
            if (matchesUnplayed) acc.visible = true
        }
        val out = ArrayList<FolderTile>()
        for ((path, acc) in map) {
            if (!acc.visible) continue
            if (hideCompletedFolders && acc.done) continue
            val name = if (path.isEmpty()) "(未知目录)" else File(path).name.ifEmpty { path }
            out.add(FolderTile(path, name, acc.count, acc.done))
        }
        return out
    }

    private fun applyFilter() {
        val q = searchQuery
        val showFolderGrid = folderFilter == null && q.isEmpty()
        if (showFolderGrid) {
            val tiles = buildFolderTiles()
            folderAdapter.submit(tiles)
            filteredRows = emptyList()
            adapter.submit(emptyList())
            binding.playlistRecycler.visibility = View.GONE
            binding.emptyHint.visibility = View.GONE
            if (tiles.isEmpty()) {
                binding.folderGrid.visibility = View.GONE
                binding.emptyView.visibility = View.VISIBLE
                binding.emptyTitle.text = if (allRows.isEmpty()) "还没有视频" else "没有目录"
            } else {
                binding.folderGrid.visibility = View.VISIBLE
                binding.emptyView.visibility = View.GONE
            }
            return
        }
        binding.folderGrid.visibility = View.GONE
        val filtered = allRows.filter { row ->
            (folderFilter == null || row.folderPath == folderFilter) &&
                    (!unplayedOnly || !row.isWatched || row.isCurrent) &&
                    (q.isEmpty() || row.title.contains(q, ignoreCase = true) ||
                            File(row.path).name.contains(q, ignoreCase = true))
        }
        filteredRows = filtered
        adapter.submit(filtered)

        if (filtered.isEmpty()) {
            binding.playlistRecycler.visibility = View.GONE
            binding.emptyView.visibility = View.VISIBLE
            binding.emptyHint.visibility = View.GONE
            if (allRows.isEmpty()) {
                binding.emptyTitle.text = "还没有视频"
            } else if (q.isNotEmpty()) {
                binding.emptyTitle.text = "没有匹配的视频"
            } else {
                binding.emptyTitle.text = "没有视频"
            }
        } else {
            binding.playlistRecycler.visibility = View.VISIBLE
            binding.emptyView.visibility = View.GONE
            if (pendingScrollToCurrent) {
                pendingScrollToCurrent = false
                val idx = filtered.indexOfFirst { it.isCurrent }
                if (idx >= 0) binding.playlistRecycler.post { binding.playlistRecycler.scrollToPosition(idx) }
            }
        }
    }

    /** Folder icon grid shown when the "全部" tag is selected. */
    private inner class FolderGridAdapter(
        private val onClick: (FolderTile) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<FolderGridAdapter.Holder>() {

        private var items: List<FolderTile> = emptyList()

        inner class Holder(val binding: ItemFolderBinding) :
            androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root)

        fun submit(newItems: List<FolderTile>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): Holder {
            val b = ItemFolderBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val tile = items[position]
            holder.binding.folderName.text =
                "${tile.name}\n(${tile.count}${if (tile.done) " ✅" else ""})"
            holder.itemView.setOnClickListener { onClick(tile) }
        }
    }

    private fun updateSummary() {
        val activeKey = prefs.getActiveVideoKey()
        val curIdx = allRows.indexOfFirst { it.path == activeKey }
        val modeLabel = when (prefs.getPlaybackMode()) {
            PlaybackMode.LOOP -> "单曲循环"
            PlaybackMode.LOOP_ALL -> "顺序循环"
            PlaybackMode.SHUFFLE -> "随机播放"
            PlaybackMode.ONE_SHOT -> "播放一次"
        }
        val speed = String.format(Locale.ROOT, "%.2f", prefs.getGlobalSpeed()).trimEnd('0').trimEnd('.')
        val curText = if (curIdx >= 0) "当前第 ${curIdx + 1} 个" else "未选当前视频"
        val unplayedLabel = if (unplayedOnly) " · 仅未播" else ""
        val hideLabel = if (hideCompletedFolders) " · 隐藏看完" else ""
        val searchLabel = if (searchQuery.isNotEmpty()) " · 搜索:$searchQuery" else ""
        // Two small lines instead of the old big title + one long truncated subtitle.
        binding.mainStatusText.text = "$curText · $modeLabel\n" +
                "显示${displayModeLabel(prefs.getGlobalScalingSetting())} · ${speed}x$unplayedLabel$hideLabel$searchLabel"
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private fun openFolderPicker() {
        try {
            folderPickerLauncher.launch(null)
        } catch (_: Throwable) {
            AppUtils.toast(this, "系统文件夹选择器不可用，正在打开内置文件夹主页")
            startActivity(Intent(this, FolderBrowserActivity::class.java))
        }
    }

    private fun handlePickedTree(uri: Uri) {
        val folder = treeUriToFolder(uri)
        if (folder == null || !folder.isDirectory) {
            AppUtils.toast(this, "无法解析该文件夹，正在打开内置文件夹主页")
            startActivity(Intent(this, FolderBrowserActivity::class.java))
            return
        }
        if (!AppUtils.isAllFilesGranted(this)) {
            AppUtils.toast(this, "请先授予「所有文件访问」权限")
            AppUtils.openAllFilesSettings(this)
            return
        }
        ioScope.launch {
            val res = try {
                library.addFolderAndPlay(folder, recursive = true, playFirst = true)
            } catch (t: Throwable) {
                null
            }
            withContext(Dispatchers.Main) {
                if (res == null) {
                    AppUtils.toast(this@MainActivity, "添加失败：无法读取文件夹")
                } else if (res.totalFound == 0) {
                    AppUtils.toast(this@MainActivity, "这个文件夹里没有视频")
                } else {
                    AppUtils.toast(
                        this@MainActivity,
                        "已添加 ${res.added} 个视频（已存在 ${res.alreadyPresent} 个），开始播放第 1 个"
                    )
                }
                folderFilter = folder.absolutePath
                refreshUi(scrollToCurrent = true)
            }
        }
    }

    private fun treeUriToFolder(uri: Uri): File? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            val vol = parts[0]
            val rel = if (parts.size > 1) parts[1] else ""
            val base = if (vol.equals("primary", true)) Environment.getExternalStorageDirectory() else File("/storage/$vol")
            if (rel.isEmpty()) base else File(base, rel)
        } catch (_: Throwable) {
            null
        }
    }

    private fun playItem(path: String) {
        if (!File(path).isFile) {
            AppUtils.toast(this, "视频文件不存在")
            refreshUi(false)
            return
        }
        library.playPath(path, null, emit = true)
        refreshUi(false)
    }

    private fun probeMetadata(path: String) {
        synchronized(probingPaths) {
            if (!probingPaths.add(path)) return
        }
        ioScope.launch {
            try {
                probeSemaphore.withPermit {
                    val meta = MediaAnalyzer.extractVideoMetadata(path)
                    MediaMetaStore.put(
                        path,
                        org.maocide.undeadwallpaper.data.MediaMeta(
                            durationMs = if (meta.durationMs > 0L) meta.durationMs else 0L,
                            width = meta.width,
                            height = meta.height,
                            fps = meta.fps
                        )
                    )
                }
            } catch (_: Throwable) {
            } finally {
                synchronized(probingPaths) { probingPaths.remove(path) }
            }
            withContext(Dispatchers.Main) {
                if (!isFinishing) refreshUi(false)
            }
        }
    }

    private fun refreshScan() {
        val folders = prefs.getRegisteredFolders()
        if (folders.isEmpty()) {
            AppUtils.toast(this, "还没有登记过的文件夹，请先添加文件夹")
            return
        }
        ioScope.launch {
            val res = try { library.refreshRegisteredFolders() } catch (_: Throwable) { null }
            withContext(Dispatchers.Main) {
                if (res == null) {
                    AppUtils.toast(this@MainActivity, "扫描失败")
                } else {
                    AppUtils.toast(this@MainActivity, "扫描完成：新增 ${res.added} 个，移除 ${res.removed} 个")
                }
                refreshUi(false)
            }
        }
    }

    private fun showPlayOrderDialog() {
        val modes = arrayOf(PlaybackMode.LOOP_ALL, PlaybackMode.LOOP, PlaybackMode.SHUFFLE)
        val labels = arrayOf("顺序循环", "单曲循环", "随机播放")
        val current = modes.indexOf(prefs.getPlaybackMode())
        MaterialAlertDialogBuilder(this)
            .setTitle("播放顺序")
            .setSingleChoiceItems(labels, if (current < 0) 0 else current) { dialog, which ->
                prefs.setPlaybackMode(modes[which])
                WallpaperEventBus.emit(WallpaperEvent.PlaybackModeChanged)
                AppUtils.toast(this, "播放顺序：${labels[which]}")
                dialog.dismiss()
                updateSummary()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun displayModeLabel(setting: String): String = when (setting) {
        "smart" -> "智能"
        "fit" -> "全部"
        "fill" -> "铺满"
        "stretch" -> "拉伸"
        else -> "单视频设置"
    }

    private fun showDisplayModeDialog() {
        val values = arrayOf("smart", "fit", "fill", "stretch", "per")
        val shortLabels = arrayOf("智能", "全部", "铺满", "拉伸", "单视频设置")
        val labels = arrayOf(
            "智能（横屏视频完整显示，竖屏铺满）",
            "显示全部（完整显示，按屏幕留黑边）",
            "铺满（裁剪铺满屏幕）",
            "拉伸（填满屏幕但画面会变形）",
            "按每个视频单独设置"
        )
        val cur = values.indexOf(prefs.getGlobalScalingSetting()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("视频显示方式")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setGlobalScalingSetting(values[which])
                WallpaperEventBus.emit(WallpaperEvent.DisplayModeChanged)
                AppUtils.toast(this, "视频显示方式：${shortLabels[which]}")
                dialog.dismiss()
                updateSummary()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showGlobalSpeedDialog() {
        val cur = prefs.getGlobalSpeed()
        var checked = 0
        var best = Float.MAX_VALUE
        for (i in speedValues.indices) {
            val d = kotlin.math.abs(speedValues[i] - cur)
            if (d < best) {
                best = d
                checked = i
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("全局播放倍速")
            .setSingleChoiceItems(speedLabels, checked) { dialog, which ->
                prefs.setGlobalSpeed(speedValues[which])
                WallpaperEventBus.emit(WallpaperEvent.SpeedChanged)
                AppUtils.toast(this, "全局倍速：${speedLabels[which]}")
                dialog.dismiss()
                updateSummary()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showChipLongPressDialog(folderPath: String?, label: String) {
        val toggleUnplayed = if (unplayedOnly) "显示全部" else "仅未播"
        val toggleHide = if (hideCompletedFolders) "显示已看完的目录" else "隐藏已看完的目录"
        val clearLabel = if (folderPath == null) "清空播放列表（只留当前）" else "清空「$label」的视频"
        val options = arrayOf(toggleHide, toggleUnplayed, clearLabel)
        MaterialAlertDialogBuilder(this)
            .setTitle(label)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        hideCompletedFolders = !hideCompletedFolders
                        prefs.setHideCompletedFolders(hideCompletedFolders)
                        rebuildFolderChips()
                        applyFilter()
                        updateSummary()
                    }
                    1 -> {
                        unplayedOnly = !unplayedOnly
                        prefs.setUnplayedOnly(unplayedOnly)
                        rebuildFolderChips()
                        applyFilter()
                        updateSummary()
                    }
                    2 -> {
                        if (folderPath == null) confirmClearPlaylist() else confirmClearFolder(folderPath, label)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearFolder(folderPath: String, label: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空「$label」的视频？")
            .setPositiveButton("清空") { _, _ ->
                ioScope.launch {
                    val removed = library.clearFolderFromPlaylist(folderPath)
                    withContext(Dispatchers.Main) {
                        AppUtils.toast(this@MainActivity, "已从列表移出 $removed 个「$label」视频")
                        refreshUi(false)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSearchDialog() {
        val edit = EditText(this).apply {
            hint = "文件名关键词"
            setText(searchQuery)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AppUtils.dp(this@MainActivity, 20), AppUtils.dp(this@MainActivity, 8), AppUtils.dp(this@MainActivity, 20), 0)
            addView(edit)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("搜索视频")
            .setView(container)
            .setPositiveButton("确定") { _, _ ->
                searchQuery = edit.text.toString().trim()
                applyFilter()
                updateSummary()
            }
            .setNegativeButton("清除") { _, _ ->
                searchQuery = ""
                applyFilter()
                updateSummary()
            }
            .setNeutralButton("取消", null)
            .show()
    }

    private fun showSortOrderDialog() {
        val values = arrayOf("added_asc", "added_desc", "name_asc", "mtime_desc", "mtime_asc")
        val labels = arrayOf(
            "按加入播放列表的时间（旧→新）",
            "按加入播放列表的时间（新→旧）",
            "按文件名（A→Z）",
            "按视频修改时间（新→旧）",
            "按视频修改时间（旧→新）"
        )
        val cur = values.indexOf(prefs.getSortMode()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("排序方式")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setSortMode(values[which])
                dialog.dismiss()
                AppUtils.toast(this, "排序方式：${labels[which]}")
                ioScope.launch {
                    library.resortPlaylist()
                    withContext(Dispatchers.Main) { refreshUi(false) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmClearPlaylist() {
        // Triggered by long-pressing the "全部" / folder tag in the top filter bar.
        val active = prefs.getActiveVideoKey()
        val count = prefs.getPlaylistSettings().size
        val keep = if (active != null) 1 else 0
        val removeCount = (count - keep).coerceAtLeast(0)
        if (removeCount <= 0) {
            AppUtils.toast(this, "列表里只有当前正在播放的这个视频，无需清空")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("清空播放列表（只留当前，不删文件）")
            .setPositiveButton("清空") { _, _ ->
                ioScope.launch {
                    val removed = library.clearPlaylistKeepCurrent()
                    withContext(Dispatchers.Main) {
                        AppUtils.toast(this@MainActivity, "已清空 $removed 条，仅保留当前视频")
                        refreshUi(false)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAboutDialog() {
        val msg = "影跃 v${BuildConfig.VERSION_NAME}\n基于 UndeadWallpaper (GPL-3.0)"
        MaterialAlertDialogBuilder(this)
            .setTitle("关于")
            .setMessage(msg)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun applyWallpaper() {
        library.ensureActiveValid(false)
        val active = prefs.getActiveVideoUri()
        if (active.isNullOrEmpty()) {
            AppUtils.toast(this, "请先添加装有视频的文件夹")
            return
        }
        // If the wallpaper engine is already running, this notifies it to reload the active file.
        WallpaperEventBus.emit(WallpaperEvent.VideoUriChanged)
        val intent = Intent(android.app.WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
        intent.putExtra(
            android.app.WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
            ComponentName(this, UndeadWallpaperService::class.java)
        )
        try {
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(android.app.WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (_: Throwable) {
                AppUtils.toast(this, "系统不支持直接打开动态壁纸设置，请到 设置 > 壁纸 > 动态壁纸 选择「影跃」")
            }
        }
    }

    // ------------------------------------------------------------------
    // Item menu
    // ------------------------------------------------------------------

    private fun showItemMenu(path: String) {
        val item = allRows.firstOrNull { it.path == path }
        if (item == null) {
            AppUtils.toast(this, "该视频已不在播放列表里")
            refreshUi(false)
            return
        }
        val options = arrayOf(
            "从指定位置播放…",
            "当前视频临时倍速…",
            "视频画面设置…",
            "在文件管理器中打开所在目录",
            "复制文件路径",
            "从播放列表移除（不删文件）",
            "删除此视频（同时删除文件）"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle(item.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showSeekDialog(item)
                    1 -> showTempSpeedDialog(item)
                    2 -> openVideoSettings(item)
                    3 -> {
                        val dir = File(path).parent ?: ""
                        if (!AppUtils.openInFileManager(this, path)) {
                            AppUtils.copyText(this, "目录路径", dir)
                            AppUtils.toast(this, "未找到 MiXplorer/文件管理器，已复制目录路径")
                        }
                    }
                    4 -> {
                        AppUtils.copyText(this, "视频路径", path)
                        AppUtils.toast(this, "已复制文件路径")
                    }
                    5 -> removeFromPlaylist(path, deleteFile = false)
                    6 -> confirmDeleteFile(item)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSeekDialog(item: PlaylistAdapter.Item) {
        val dur = item.durationMs
        if (dur <= 0L) {
            showSeekDialogByText(item)
            return
        }
        val saved = ProgressStore.get(this, item.path)
        val finished = ProgressStore.isFinished(saved, dur)
        val initial = if (finished) 0L else saved.coerceIn(0L, dur)

        val timeLabel = TextView(this).apply {
            textSize = 20f
            setTextColor(0xFF3CDC84.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, AppUtils.dp(this@MainActivity, 14), 0, AppUtils.dp(this@MainActivity, 6))
        }
        val seek = SeekBar(this).apply {
            max = 1000
            progress = (initial * 1000L / dur).toInt().coerceIn(0, 1000)
        }
        fun currentMs(): Long = (seek.progress.toLong() * dur / 1000L).coerceIn(0L, dur)
        fun updateLabel() {
            timeLabel.text = "${AppUtils.formatDuration(currentMs())} / ${AppUtils.formatDuration(dur)}"
        }
        updateLabel()
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { updateLabel() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AppUtils.dp(this@MainActivity, 20), AppUtils.dp(this@MainActivity, 4), AppUtils.dp(this@MainActivity, 20), AppUtils.dp(this@MainActivity, 4))
            addView(timeLabel)
            addView(seek)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("从指定位置播放")
            .setView(container)
            .setPositiveButton("播放") { _, _ ->
                val target = currentMs()
                library.playPath(item.path, target, emit = true)
                AppUtils.toast(this, "将从 ${AppUtils.formatDuration(target)} 开始播放")
                refreshUi(false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSeekDialogByText(item: PlaylistAdapter.Item) {
        val edit = EditText(this).apply {
            hint = "例如 1:23 或 83（秒）"
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSingleLine(true)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AppUtils.dp(this@MainActivity, 20), AppUtils.dp(this@MainActivity, 8), AppUtils.dp(this@MainActivity, 20), 0)
            addView(edit)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("从指定位置播放")
            .setView(container)
            .setPositiveButton("播放") { _, _ ->
                val ms = AppUtils.parseTimeToMs(edit.text.toString())
                if (ms == null) {
                    AppUtils.toast(this, "时间格式不对，请输入 1:23 或 83（秒）")
                    return@setPositiveButton
                }
                var target = ms
                if (item.durationMs > 0L && target > item.durationMs) target = (item.durationMs - 500).coerceAtLeast(0L)
                library.playPath(item.path, target, emit = true)
                AppUtils.toast(this, "将从 ${AppUtils.formatDuration(target)} 开始播放")
                refreshUi(false)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showTempSpeedDialog(item: PlaylistAdapter.Item) {
        val labels = arrayOf("跟随全局倍速（默认）", "0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")
        val tempPath = prefs.getTempSpeedPath()
        var checked = 0
        if (tempPath == item.path) {
            val v = prefs.getTempSpeedValue()
            for (i in speedValues.indices) {
                if (kotlin.math.abs(speedValues[i] - v) < 0.01f) {
                    checked = i + 1
                    break
                }
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("当前视频临时倍速")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                if (which == 0) {
                    prefs.clearTempSpeed()
                } else {
                    prefs.setTempSpeed(item.path, speedValues[which - 1])
                }
                WallpaperEventBus.emit(WallpaperEvent.SpeedChanged)
                AppUtils.toast(this, "已设置，切到下一个视频会恢复全局倍速")
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openVideoSettings(item: PlaylistAdapter.Item) {
        val meta = buildMetadataText(item)
        try {
            VideoSettingsSheet.newInstance(item.path, meta)
                .show(supportFragmentManager, "VideoSettingsBottomSheet")
        } catch (t: Throwable) {
            AppUtils.toast(this, "打开画面设置失败：${t.message}")
        }
    }

    private fun buildMetadataText(item: PlaylistAdapter.Item): String {
        val sb = StringBuilder()
        if (item.durationMs > 0) sb.append(AppUtils.formatDuration(item.durationMs)).append(" • ")
        if (item.width > 0 && item.height > 0) sb.append("${item.width}x${item.height}").append(" • ")
        if (item.fps > 0) sb.append("${item.fps}fps").append(" • ")
        val mb = item.sizeBytes / (1024 * 1024)
        sb.append("$mb MB")
        return sb.toString()
    }

    private fun removeFromPlaylist(path: String, deleteFile: Boolean) {
        ioScope.launch {
            val res = library.deleteVideoFromLibrary(path, deleteFile)
            if (!deleteFile) library.cleanupCachesFor(path)
            MediaMetaStore.remove(path)
            withContext(Dispatchers.Main) {
                if (res.error != null) {
                    AppUtils.toast(this@MainActivity, res.error ?: "操作失败")
                } else {
                    AppUtils.toast(this@MainActivity, if (deleteFile) "已删除视频" else "已从列表移除")
                }
                refreshUi(false)
            }
        }
    }

    private fun confirmDeleteFile(item: PlaylistAdapter.Item) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除视频")
            .setMessage("确定删除文件并移出播放列表？\n\n${item.title}\n${item.path}")
            .setPositiveButton("删除") { _, _ -> removeFromPlaylist(item.path, deleteFile = true) }
            .setNegativeButton("取消", null)
            .show()
    }

    // ------------------------------------------------------------------
    // Share / Open intents (from MiXplorer / MT Manager etc.)
    // ------------------------------------------------------------------

    private fun handleShareIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action ?: return false
        val uris = ArrayList<Uri>()
        val texts = ArrayList<String>()
        when (action) {
            Intent.ACTION_SEND -> {
                val t = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!t.isNullOrBlank()) texts.add(t)
                val stream = getStreamUri(intent)
                if (stream != null) uris.add(stream)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = getStreamUris(intent)
                if (list != null) uris.addAll(list)
                val t = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!t.isNullOrBlank()) texts.add(t)
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { uris.add(it) }
            }
            else -> return false
        }
        if (uris.isEmpty() && texts.isEmpty()) return false

        ioScope.launch {
            var message: String? = null
            var anyAdded = false
            for (t in texts) {
                val trimmed = t.trim()
                val file: File? = when {
                    trimmed.startsWith("file://") -> try { Uri.parse(trimmed).path?.let { File(it) } } catch (_: Throwable) { null }
                    trimmed.startsWith("/") -> File(trimmed)
                    else -> null
                }
                if (file != null) {
                    val msg = addLocalFileOrFolder(file)
                    if (msg != null) { message = msg; anyAdded = true }
                } else if (trimmed.startsWith("content://")) {
                    val msg = addContentUri(Uri.parse(trimmed))
                    if (msg != null) { message = msg; anyAdded = true }
                }
            }
            for (u in uris) {
                val msg = when (u.scheme?.lowercase(Locale.ROOT)) {
                    "file" -> u.path?.let { addLocalFileOrFolder(File(it)) }
                    "content" -> addContentUri(u)
                    else -> null
                }
                if (msg != null) { message = msg; anyAdded = true }
            }
            withContext(Dispatchers.Main) {
                if (anyAdded) {
                    AppUtils.toast(this@MainActivity, message ?: "已加入播放列表并开始播放")
                    val cur = prefs.getActiveVideoKey()
                    val parent = cur?.let { File(it).parent }
                    if (parent != null && allRows.any { it.folderPath == parent } || prefs.getPlaylistSettings().any { File(it.fileName).parent == parent }) {
                        if (parent != null) folderFilter = parent
                    }
                    refreshUi(scrollToCurrent = true)
                } else {
                    AppUtils.toast(this@MainActivity, "没有识别到可用的视频或文件夹路径")
                }
            }
        }
        return true
    }

    private fun addLocalFileOrFolder(file: File): String? {
        if (!file.exists()) return null
        return if (file.isDirectory) {
            val res = library.addFolderAndPlay(file, recursive = true, playFirst = true)
            if (res.totalFound == 0) "目录下没有视频文件" else "已加入目录「${file.name}」${res.totalFound} 个视频，开始播放第 1 个"
        } else if (LibraryStore.isVideoFile(file)) {
            val res = library.addFilesAndPlay(listOf(file), playFirst = true)
            "已加入 ${res.totalFound} 个视频并切到该路径"
        } else {
            null
        }
    }

    private fun addContentUri(uri: Uri): String? {
        return try {
            val mime = contentResolver.getType(uri) ?: ""
            if (mime.startsWith("video/")) {
                val res = library.importContentAndPlay(uri, playFirst = true)
                if (res.totalFound == 0) "导入视频失败" else "已导入 1 个视频并开始播放"
            } else {
                // Maybe a folder tree uri
                val folder = treeUriToFolder(uri)
                if (folder != null && folder.isDirectory) addLocalFileOrFolder(folder) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun getStreamUri(intent: Intent): Uri? {
        return try {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        } catch (_: Throwable) {
            null
        }
    }

    private fun getStreamUris(intent: Intent): List<Uri>? {
        return try {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        } catch (_: Throwable) {
            null
        }
    }
}
