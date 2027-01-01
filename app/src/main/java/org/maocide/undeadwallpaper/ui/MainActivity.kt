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
import android.os.Environment
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.PopupWindow
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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
import org.maocide.undeadwallpaper.databinding.ItemBrowserFolderBinding
import org.maocide.undeadwallpaper.databinding.ItemBrowserVideoBinding
import org.maocide.undeadwallpaper.event.WallpaperEvent
import org.maocide.undeadwallpaper.event.WallpaperEventBus
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.model.VideoSettings
import org.maocide.undeadwallpaper.model.ScalingMode
import org.maocide.undeadwallpaper.service.UndeadWallpaperService
import org.maocide.undeadwallpaper.utils.MediaAnalyzer
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainRandBinding
    private lateinit var prefs: PreferencesManager
    private lateinit var library: LibraryStore
    private lateinit var videoFileManager: VideoFileManager
    private lateinit var adapter: PlaylistAdapter
    private lateinit var browserAdapter: BrowserAdapter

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
    @Volatile private var lastUiRefreshAt = 0L
    private var cachedSettingsRef: List<VideoSettings>? = null

    // MiXplorer-like folder browser state ("全部" view)
    private lateinit var browserRoot: File
    private lateinit var browserDir: File
    private var browserOnlyVideos: Boolean = false
    private var hiddenFolders: Set<String> = emptySet()
    private var browserGeneration: Int = 0
    private var browserUpChip: TextView? = null
    private var browserPathView: TextView? = null
    private var browserOnlyChip: TextView? = null
    private var emptyAction: (() -> Unit)? = null
    private val browserThumbExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "randwall-browser-thumb").apply { isDaemon = true }
    }
    private val browserThumbScope = CoroutineScope(SupervisorJob() + browserThumbExecutor.asCoroutineDispatcher())

    companion object {
        @Volatile private var lastAutoScanAt = 0L
        // Process-wide browser caches so reopening the list does not re-scan the whole root.
        private val browserFolderVideoCache = ConcurrentHashMap<String, FolderVideoCacheEntry>()
        private val browserCoverCache = ConcurrentHashMap<String, BrowserCoverCacheEntry>()
    }

    private data class FolderVideoCacheEntry(val videoPath: String, val dirModified: Long)
    private data class BrowserCoverCacheEntry(val videoPath: String, val dirModified: Long)

    private fun clearBrowserCaches() {
        browserFolderVideoCache.clear()
        browserCoverCache.clear()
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
        browserRoot = Environment.getExternalStorageDirectory()
        browserDir = browserRoot
        browserOnlyVideos = prefs.isBrowserOnlyVideos()
        hiddenFolders = prefs.getHiddenFolders()
        library = LibraryStore(this)
        videoFileManager = VideoFileManager(this)

        val startAt = SystemClock.uptimeMillis()
        binding = ActivityMainRandBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val tInflate = SystemClock.uptimeMillis()

        setupToolbar()
        setupRecycler()
        setupBrowserBar()
        val tBrowser = SystemClock.uptimeMillis()
        setupBackHandler()
        setupListeners()
        setupPermissionBanner()
        val tSetup = SystemClock.uptimeMillis()

        library.ensureActiveValid(false)
        val tValid = SystemClock.uptimeMillis()
        if (intent != null && handleShareIntent(intent)) {
            // handled asynchronously
        }
        val fromGesture = intent?.getBooleanExtra("from_gesture", false) == true
        if (fromGesture) {
            // Apply the current folder before the single initial refresh (no duplicate work).
            val cur = prefs.getActiveVideoKey()
            val parent = cur?.let { File(it).parent }
            if (!parent.isNullOrEmpty()) {
                folderFilter = parent
                pendingScrollToCurrent = true
            }
        }
        refreshUi(scrollToCurrent = !fromGesture)
        val tRefresh = SystemClock.uptimeMillis()
        val openAt = intent?.getLongExtra("open_at", 0L) ?: 0L
        Log.i(
            "YingYuePerf",
            "MainActivity onCreate fromGesture=$fromGesture inflate=${tInflate - startAt}ms browserBar=${tBrowser - tInflate}ms setup=${tSetup - tBrowser}ms valid=${tValid - tSetup}ms refresh=${tRefresh - tValid}ms total=${tRefresh - startAt}ms fromGestureLatency=${if (openAt > 0L) SystemClock.uptimeMillis() - openAt else -1}ms"
        )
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
        val openAt = intent.getLongExtra("open_at", 0L)
        if (handleShareIntent(intent)) {
            refreshUi(scrollToCurrent = false)
        } else if (intent.getBooleanExtra("from_gesture", false)) {
            val cur = prefs.getActiveVideoKey()
            val parent = cur?.let { File(it).parent }
            folderFilter = if (!parent.isNullOrEmpty() && allRows.any { it.folderPath == parent }) parent else null
            pendingScrollToCurrent = true
            refreshUi(scrollToCurrent = true)
            Log.i(
                "YingYuePerf",
                "MainActivity onNewIntent fromGesture latency=${if (openAt > 0L) SystemClock.uptimeMillis() - openAt else -1}ms"
            )
        } else {
            refreshUi(scrollToCurrent = true)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
        // Skip the duplicate full refresh when onCreate/onNewIntent just did one.
        if (SystemClock.uptimeMillis() - lastUiRefreshAt > 250L) {
            refreshUi(scrollToCurrent = false)
        }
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
        clearBrowserCaches()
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
        try { browserThumbScope.cancel() } catch (_: Throwable) {}
        try { browserThumbExecutor.shutdown() } catch (_: Throwable) {}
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
            "已隐藏目录" to R.id.menu_hidden_folders,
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
            R.id.menu_hidden_folders -> showHiddenFoldersDialog()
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
        browserAdapter = BrowserAdapter(
            onClick = { entry ->
                if (entry.isFolder) {
                    enterBrowserDir(entry.file)
                } else {
                    val parent = entry.file.parentFile
                    if (parent != null) applyBrowserFolder(parent, entry.file)
                }
            },
            onLongClick = { entry ->
                if (entry.isFolder) showFolderLongPressDialog(entry)
            }
        )
        binding.folderGrid.layoutManager = GridLayoutManager(this, 4)
        binding.folderGrid.adapter = browserAdapter
    }

    private fun setupListeners() {
        binding.emptyAddBtn.setOnClickListener {
            emptyAction?.invoke() ?: startActivity(Intent(this, FolderBrowserActivity::class.java))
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
        val refreshT0 = SystemClock.uptimeMillis()
        if (scrollToCurrent) pendingScrollToCurrent = true
        val settings = prefs.getPlaylistSettings()
        val activeKey = prefs.getActiveVideoKey()
        val progressAll = ProgressStore.all(this)
        val reuse = settings === cachedSettingsRef && allRows.size == settings.size
        val rows: List<PlaylistAdapter.Item>
        if (reuse) {
            // Same playlist instance: only refresh fast-changing fields in place (no allocations).
            for (i in settings.indices) {
                val path = settings[i].fileName
                val row = allRows[i]
                val progress = progressAll[path] ?: -1L
                val meta = MediaMetaStore.get(this, path)
                val dur = meta?.durationMs?.takeIf { it > 0L } ?: (settings[i].durationMs ?: 0L)
                row.durationMs = dur
                if (meta != null) {
                    if (meta.width > 0) row.width = meta.width
                    if (meta.height > 0) row.height = meta.height
                    if (meta.fps > 0) row.fps = meta.fps
                }
                row.progressMs = progress
                row.isCurrent = path == activeKey
                row.isWatched = ProgressStore.isWatched(progress)
                row.isFinished = ProgressStore.isFinished(progress, dur)
            }
            rows = allRows
        } else {
            val built = ArrayList<PlaylistAdapter.Item>(settings.size)
            for (vs in settings) {
                val path = vs.fileName
                val slash = path.lastIndexOf('/')
                val parent = if (slash > 0) path.substring(0, slash) else ""
                val folderName = if (parent.isEmpty()) "" else {
                    val ps = parent.lastIndexOf('/')
                    if (ps >= 0) parent.substring(ps + 1) else parent
                }
                val title = vs.displayName ?: if (slash >= 0) path.substring(slash + 1) else path
                val progress = progressAll[path] ?: -1L
                val meta = MediaMetaStore.get(this, path)
                val dur = meta?.durationMs?.takeIf { it > 0L } ?: (vs.durationMs ?: 0L)
                built.add(
                    PlaylistAdapter.Item(
                        path = path,
                        title = title,
                        folderName = folderName,
                        folderPath = parent,
                        durationMs = dur,
                        width = meta?.width?.takeIf { it > 0 } ?: (vs.width ?: 0),
                        height = meta?.height?.takeIf { it > 0 } ?: (vs.height ?: 0),
                        fps = meta?.fps?.takeIf { it > 0 } ?: (vs.fps ?: 0),
                        sizeBytes = vs.expectedFileSize ?: 0L,
                        progressMs = progress,
                        isCurrent = path == activeKey,
                        isWatched = ProgressStore.isWatched(progress),
                        isFinished = ProgressStore.isFinished(progress, dur)
                    )
                )
            }
            rows = built
            cachedSettingsRef = settings
        }
        allRows = rows
        val t3 = SystemClock.uptimeMillis()

        if (folderFilter != null && rows.none { it.folderPath == folderFilter }) {
            folderFilter = null
        }

        rebuildFolderChips()
        val t4 = SystemClock.uptimeMillis()
        applyFilter()
        val t5 = SystemClock.uptimeMillis()
        updateSummary()
        val t6 = SystemClock.uptimeMillis()
        lastUiRefreshAt = t6
        if (t6 - refreshT0 > 60L) {
            Log.i(
                "YingYuePerf",
                "refreshUi n=${settings.size} reuse=$reuse rows=${t3 - refreshT0}ms chips=${t4 - t3}ms filter=${t5 - t4}ms summary=${t6 - t5}ms total=${t6 - refreshT0}ms"
            )
        }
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
        val hideChips = prefs.isHideFolderChips()
        for ((path, count) in sorted) {
            val name = if (path.isEmpty()) "(未知目录)" else File(path).name.ifEmpty { path }
            val done = allDoneByFolder[path] == true
            if (hideCompletedFolders && done) continue
            if (hideChips && path != folderFilter) continue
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

    private data class BrowserEntry(
        val isFolder: Boolean,
        val file: File,
        val name: String,
        val count: Int = 0,
        val done: Boolean = false,
        val coverVideo: File? = null,
        val totalInPlaylist: Int = 0,
        val unplayedInPlaylist: Int = 0
    )

    private class RegisteredInfo {
        var count: Int = 0
        var done: Boolean = true
        var firstVideo: File? = null
    }

    private fun buildRegisteredInfoMap(): HashMap<String, RegisteredInfo> {
        val map = HashMap<String, RegisteredInfo>()
        for (row in allRows) {
            val info = map.getOrPut(row.folderPath) { RegisteredInfo() }
            info.count++
            info.done = info.done && row.isFinished
            if (info.firstVideo == null) info.firstVideo = File(row.path)
        }
        return map
    }

    private fun countCompletedFolders(): Int {
        val done = HashMap<String, Boolean>()
        for (row in allRows) {
            val key = row.folderPath
            done[key] = (done[key] ?: true) && row.isFinished
        }
        return done.values.count { it }
    }

    private fun showEmptyState(title: String, hint: String, buttonText: String?, action: (() -> Unit)?) {
        binding.emptyView.visibility = View.VISIBLE
        binding.emptyTitle.text = title
        if (hint.isEmpty()) {
            binding.emptyHint.visibility = View.GONE
        } else {
            binding.emptyHint.visibility = View.VISIBLE
            binding.emptyHint.text = hint
        }
        emptyAction = action
        if (buttonText.isNullOrEmpty()) {
            binding.emptyAddBtn.visibility = View.GONE
        } else {
            binding.emptyAddBtn.visibility = View.VISIBLE
            binding.emptyAddBtn.text = buttonText
        }
    }

    private fun applyFilter() {
        val q = searchQuery
        val showBrowser = folderFilter == null && q.isEmpty()
        if (showBrowser) {
            binding.browserBar.visibility = View.VISIBLE
            updateBrowserBar()
            filteredRows = emptyList()
            adapter.submit(emptyList())
            binding.playlistRecycler.visibility = View.GONE
            loadBrowserEntries()
            return
        }
        browserGeneration++
        binding.browserBar.visibility = View.GONE
        binding.folderGrid.visibility = View.GONE

        val filtered = allRows.filter { row ->
            (folderFilter == null || row.folderPath == folderFilter) &&
                    (!unplayedOnly || !row.isWatched || row.isCurrent) &&
                    (q.isEmpty() || row.title.contains(q, ignoreCase = true) ||
                            row.folderName.contains(q, ignoreCase = true) ||
                            File(row.path).name.contains(q, ignoreCase = true))
        }
        filteredRows = filtered
        adapter.submit(filtered)

        if (filtered.isEmpty()) {
            binding.playlistRecycler.visibility = View.GONE
            when {
                q.isNotEmpty() -> showEmptyState("没有匹配的视频", "", "清除搜索") {
                    searchQuery = ""
                    applyFilter()
                    updateSummary()
                }
                unplayedOnly -> showEmptyState("没有视频", "仅未播模式下没有可显示的视频", "显示全部") {
                    unplayedOnly = false
                    prefs.setUnplayedOnly(false)
                    rebuildFolderChips()
                    applyFilter()
                    updateSummary()
                }
                else -> showEmptyState("没有视频", "", "添加文件夹") {
                    startActivity(Intent(this@MainActivity, FolderBrowserActivity::class.java))
                }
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

    // ------------------------------------------------------------------
    // MiXplorer-like folder browser ("全部" view)
    // ------------------------------------------------------------------

    private fun setupBrowserBar() {
        val bar = binding.browserBar
        bar.removeAllViews()
        val up = AppUtils.makeChip(this, "↑ 上一级", false).apply {
            setOnClickListener { browserUp() }
        }
        val path = TextView(this).apply {
            textSize = 10.5f
            setTextColor(0xFF9FB3A6.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(AppUtils.dp(this@MainActivity, 6), 0, AppUtils.dp(this@MainActivity, 6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val only = AppUtils.makeChip(this, "只看有视频", false).apply {
            setOnClickListener { toggleBrowserOnlyVideos() }
        }
        val apply = AppUtils.makeChip(this, "设为壁纸", false).apply {
            setOnClickListener { applyBrowserFolder(browserDir, null) }
        }
        bar.addView(up)
        bar.addView(path)
        bar.addView(only)
        bar.addView(apply)
        browserUpChip = up
        browserPathView = path
        browserOnlyChip = only
        updateBrowserBar()
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (folderFilter == null && searchQuery.isEmpty() && canBrowserUp()) {
                    enterBrowserDir(browserDir.parentFile!!)
                } else {
                    finish()
                }
            }
        })
    }

    private fun canBrowserUp(): Boolean {
        if (!::browserDir.isInitialized || !::browserRoot.isInitialized) return false
        val parent = browserDir.parentFile ?: return false
        return browserDir.absolutePath != browserRoot.absolutePath &&
                (parent.absolutePath == browserRoot.absolutePath ||
                        parent.absolutePath.startsWith(browserRoot.absolutePath + "/"))
    }

    private fun browserUp() {
        if (canBrowserUp()) enterBrowserDir(browserDir.parentFile!!)
    }

    private fun enterBrowserDir(dir: File) {
        browserDir = dir
        updateBrowserBar()
        loadBrowserEntries()
        binding.folderGrid.scrollToPosition(0)
    }

    private fun toggleBrowserOnlyVideos() {
        browserOnlyVideos = !browserOnlyVideos
        prefs.setBrowserOnlyVideos(browserOnlyVideos)
        updateBrowserBar()
        loadBrowserEntries()
    }

    private fun updateBrowserBar() {
        if (!::browserDir.isInitialized) return
        browserPathView?.text = browserDir.absolutePath
        browserUpChip?.let { tv ->
            val enabled = canBrowserUp()
            tv.isEnabled = enabled
            tv.alpha = if (enabled) 1f else 0.35f
        }
        browserOnlyChip?.let { tv ->
            tv.text = if (browserOnlyVideos) "只看有视频 ✓" else "只看有视频"
            tv.setTextColor(if (browserOnlyVideos) 0xFF0A0F0C.toInt() else 0xFFDDEBE1.toInt())
            val bg = GradientDrawable()
            bg.cornerRadius = AppUtils.dp(this, 12).toFloat()
            bg.setColor(if (browserOnlyVideos) 0xFF3CDC84.toInt() else 0xFF1B2620.toInt())
            if (!browserOnlyVideos) bg.setStroke(AppUtils.dp(this, 1), 0xFF2C3B33.toInt())
            tv.background = bg
        }
    }

    private suspend fun findFirstVideoCached(dir: File): File? {
        val path = dir.absolutePath
        val mod = try { dir.lastModified() } catch (_: Throwable) { 0L }
        val cached = browserFolderVideoCache[path]
        if (cached != null && cached.dirModified == mod) {
            return if (cached.videoPath.isEmpty()) null else File(cached.videoPath).takeIf { it.isFile }
        }
        val found = try { LibraryStore.findFirstVideo(dir) } catch (_: Throwable) { null }
        browserFolderVideoCache[path] = FolderVideoCacheEntry(found?.absolutePath ?: "", mod)
        return found
    }

    private fun loadBrowserEntries() {
        if (!::browserDir.isInitialized) return
        val gen = ++browserGeneration
        val dir = browserDir
        val only = browserOnlyVideos
        val hideDone = hideCompletedFolders
        val regMap = buildRegisteredInfoMap()
        val rowSnapshot = allRows
        val hiddenSnapshot = hiddenFolders
        binding.folderGrid.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE
        ioScope.launch {
            val children = try { dir.listFiles()?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }
            // Only "."-prefixed directories/files are hidden; Android, Movies, etc. stay visible
            // unless the "only folders with videos" filter hides them.
            val subDirs = children
                .filter { it.isDirectory && !it.name.startsWith(".") && !hiddenSnapshot.contains(it.absolutePath) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
            val videos = children
                .filter { it.isFile && LibraryStore.isVideoFile(it) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }

            // Recursively look for a preview/first video for each subfolder (cached, bounded,
            // a few folders at a time) so covers work even when videos sit in nested folders.
            val resolved = ArrayList<Pair<File, File?>>()
            for (chunk in subDirs.chunked(6)) {
                val part = chunk.map { d ->
                    async(Dispatchers.IO) { d to findFirstVideoCached(d) }
                }.awaitAll()
                resolved.addAll(part)
            }

            fun folderStats(dirPath: String): Pair<Int, Int> {
                val prefix = if (dirPath.endsWith("/")) dirPath else "$dirPath/"
                var total = 0
                var unplayed = 0
                for (r in rowSnapshot) {
                    if (r.folderPath == dirPath || r.folderPath.startsWith(prefix)) {
                        total++
                        if (!r.isFinished) unplayed++
                    }
                }
                return total to unplayed
            }
            val entries = ArrayList<BrowserEntry>()
            for ((d, found) in resolved) {
                val reg = regMap[d.absolutePath]
                if (hideDone && reg?.done == true) continue
                val cover = found ?: reg?.firstVideo?.takeIf { it.isFile }
                if (only && cover == null) continue // folder has no videos (any depth): hide it
                val (totalInList, unplayedInList) = folderStats(d.absolutePath)
                entries.add(
                    BrowserEntry(
                        isFolder = true,
                        file = d,
                        name = d.name,
                        count = reg?.count ?: 0,
                        done = reg?.done ?: false,
                        coverVideo = cover,
                        totalInPlaylist = totalInList,
                        unplayedInPlaylist = unplayedInList
                    )
                )
            }
            for (v in videos) {
                entries.add(BrowserEntry(false, v, v.name))
            }
            withContext(Dispatchers.Main) {
                if (gen != browserGeneration) return@withContext
                if (folderFilter != null || searchQuery.isNotEmpty()) return@withContext
                browserAdapter.submit(entries)
                if (entries.isEmpty()) {
                    binding.folderGrid.visibility = View.GONE
                    showBrowserEmptyState()
                } else {
                    binding.folderGrid.visibility = View.VISIBLE
                    binding.emptyView.visibility = View.GONE
                }
            }
        }
    }

    private fun showBrowserEmptyState() {
        val hiddenDone = countCompletedFolders()
        when {
            hideCompletedFolders && hiddenDone > 0 -> showEmptyState(
                "没有可显示的目录",
                "已隐藏 $hiddenDone 个看完目录",
                "显示看完目录"
            ) {
                hideCompletedFolders = false
                prefs.setHideCompletedFolders(false)
                rebuildFolderChips()
                applyFilter()
                updateSummary()
            }
            browserOnlyVideos -> showEmptyState(
                "没有找到有视频的文件夹",
                "当前文件夹里没有直接包含视频的子文件夹",
                "显示全部文件夹"
            ) {
                browserOnlyVideos = false
                prefs.setBrowserOnlyVideos(false)
                updateBrowserBar()
                loadBrowserEntries()
            }
            unplayedOnly -> showEmptyState(
                "没有可显示的目录",
                "仅未播模式下没有可显示的内容",
                "显示全部"
            ) {
                unplayedOnly = false
                prefs.setUnplayedOnly(false)
                rebuildFolderChips()
                applyFilter()
                updateSummary()
            }
            canBrowserUp() -> showEmptyState(
                "这个文件夹里没有子文件夹或视频",
                "",
                "上一级"
            ) { browserUp() }
            else -> showEmptyState("这个文件夹里没有子文件夹或视频", "", null, null)
        }
    }

    private fun showFolderLongPressDialog(entry: BrowserEntry) {
        val options = arrayOf("设为壁纸（含子文件夹）", "隐藏此目录")
        MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> applyBrowserFolder(entry.file, null)
                    1 -> hideBrowserFolder(entry.file)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun hideBrowserFolder(folder: File) {
        prefs.hideFolder(folder.absolutePath)
        hiddenFolders = prefs.getHiddenFolders()
        AppUtils.toast(this, "已隐藏「${folder.name}」，可在 ⋮ 菜单的「已隐藏目录」恢复")
        loadBrowserEntries()
    }

    private fun showHiddenFoldersDialog() {
        val paths = prefs.getHiddenFolders().sorted()
        if (paths.isEmpty()) {
            AppUtils.toast(this, "没有隐藏的目录")
            return
        }
        val labels = paths.map { p ->
            val name = File(p).name.ifEmpty { p }
            "$name\n$p"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("已隐藏目录（点一个恢复显示）")
            .setItems(labels) { _, which ->
                val p = paths[which]
                prefs.unhideFolder(p)
                hiddenFolders = prefs.getHiddenFolders()
                AppUtils.toast(this, "已恢复显示「${File(p).name}」")
                if (folderFilter == null && searchQuery.isEmpty()) loadBrowserEntries()
            }
            .setNeutralButton("全部恢复") { _, _ ->
                prefs.clearHiddenFolders()
                hiddenFolders = emptySet()
                AppUtils.toast(this, "已恢复全部隐藏目录")
                if (folderFilter == null && searchQuery.isEmpty()) loadBrowserEntries()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun applyBrowserFolder(folder: File, playFile: File?) {
        if (!folder.isDirectory) return
        if (folder.absolutePath == browserRoot.absolutePath) {
            AppUtils.toast(this, "请进入具体文件夹后再设为壁纸")
            return
        }
        if (!AppUtils.isAllFilesGranted(this)) {
            AppUtils.toast(this, "请先授予「所有文件访问」权限")
            AppUtils.openAllFilesSettings(this)
            return
        }
        AppUtils.toast(this, "正在扫描并设为壁纸…")
        ioScope.launch {
            val res = try {
                library.addFolderAndPlay(folder, recursive = true, playFirst = playFile == null)
            } catch (_: Throwable) { null }
            if (playFile != null) {
                try { library.playPath(playFile.absolutePath, emit = true) } catch (_: Throwable) {}
            }
            withContext(Dispatchers.Main) {
                if (res == null) {
                    AppUtils.toast(this@MainActivity, "添加失败：无法读取目录")
                } else if (res.totalFound == 0) {
                    AppUtils.toast(this@MainActivity, "这个文件夹里没有视频")
                } else {
                    AppUtils.toast(this@MainActivity, "已设为壁纸：共 ${res.totalFound} 个视频")
                    clearBrowserCaches()
                    folderFilter = folder.absolutePath
                    pendingScrollToCurrent = playFile != null
                    refreshUi(scrollToCurrent = playFile != null)
                }
            }
        }
    }

    private inner class BrowserAdapter(
        private val onClick: (BrowserEntry) -> Unit,
        private val onLongClick: (BrowserEntry) -> Unit
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {

        private var items: List<BrowserEntry> = emptyList()

        inner class FolderHolder(val binding: ItemBrowserFolderBinding) :
            androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root) {
            var thumbJob: Job? = null
        }

        inner class VideoHolder(val binding: ItemBrowserVideoBinding) :
            androidx.recyclerview.widget.RecyclerView.ViewHolder(binding.root) {
            var thumbJob: Job? = null
        }

        fun submit(newItems: List<BrowserEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = if (items[position].isFolder) 0 else 1

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): androidx.recyclerview.widget.RecyclerView.ViewHolder {
            val inflater = android.view.LayoutInflater.from(parent.context)
            return if (viewType == 0) {
                FolderHolder(ItemBrowserFolderBinding.inflate(inflater, parent, false))
            } else {
                VideoHolder(ItemBrowserVideoBinding.inflate(inflater, parent, false))
            }
        }

        override fun onViewRecycled(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            when (holder) {
                is FolderHolder -> { holder.thumbJob?.cancel(); holder.thumbJob = null }
                is VideoHolder -> { holder.thumbJob?.cancel(); holder.thumbJob = null }
            }
        }

        override fun onBindViewHolder(holder: androidx.recyclerview.widget.RecyclerView.ViewHolder, position: Int) {
            val entry = items[position]
            when (holder) {
                is FolderHolder -> {
                    val b = holder.binding
                    val path = entry.file.absolutePath
                    holder.itemView.tag = path
                    b.browserName.text = entry.name
                    b.browserCount.text = when {
                        entry.totalInPlaylist > 0 && entry.unplayedInPlaylist > 0 ->
                            "未播 ${entry.unplayedInPlaylist} / 共 ${entry.totalInPlaylist}"
                        entry.totalInPlaylist > 0 -> "共 ${entry.totalInPlaylist} · 看完"
                        else -> ""
                    }
                    b.browserCount.visibility = if (entry.totalInPlaylist > 0) View.VISIBLE else View.GONE
                    b.browserBadge.visibility = if (entry.done) View.VISIBLE else View.GONE
                    holder.thumbJob?.cancel()
                    holder.thumbJob = null
                    b.browserCover.setImageDrawable(null)
                    b.browserDefaultIcon.visibility = View.VISIBLE
                    val dirMod = try { entry.file.lastModified() } catch (_: Throwable) { 0L }
                    var cover = entry.coverVideo
                    if (cover == null) {
                        val cp = browserCoverCache[path]
                        if (cp != null && cp.dirModified == dirMod && cp.videoPath.isNotEmpty()) {
                            cover = File(cp.videoPath).takeIf { it.isFile }
                        }
                    }
                    if (cover != null && cover.isFile) {
                        val cached = videoFileManager.getCachedThumbnail(cover.absolutePath)
                        if (cached != null && !cached.isRecycled) {
                            b.browserCover.setImageBitmap(cached)
                            b.browserDefaultIcon.visibility = View.GONE
                        } else {
                            val coverFile = cover
                            holder.thumbJob = browserThumbScope.launch {
                                val bmp = try { videoFileManager.getOrLoadThumbnailCached(coverFile, 320, 320) } catch (_: Throwable) { null }
                                if (bmp != null) {
                                    withContext(Dispatchers.Main) {
                                        if (holder.itemView.tag == path) {
                                            b.browserCover.setImageBitmap(bmp)
                                            b.browserDefaultIcon.visibility = View.GONE
                                        }
                                    }
                                }
                            }
                        }
                    } else if (entry.coverVideo == null && browserCoverCache[path]?.dirModified != dirMod) {
                        // Lazily look for a direct video in this folder (shallow, only for visible tiles)
                        // so non-registered folders also get a preview cover without an upfront scan.
                        holder.thumbJob = browserThumbScope.launch {
                            val found = try {
                                entry.file.listFiles()
                                    ?.filter { it.isFile && LibraryStore.isVideoFile(it) }
                                    ?.minByOrNull { it.name.lowercase(Locale.ROOT) }
                            } catch (_: Throwable) { null }
                            browserCoverCache[path] = BrowserCoverCacheEntry(found?.absolutePath ?: "", dirMod)
                            if (found != null) {
                                val bmp = try { videoFileManager.getOrLoadThumbnailCached(found, 320, 320) } catch (_: Throwable) { null }
                                if (bmp != null) {
                                    withContext(Dispatchers.Main) {
                                        if (holder.itemView.tag == path) {
                                            b.browserCover.setImageBitmap(bmp)
                                            b.browserDefaultIcon.visibility = View.GONE
                                        }
                                    }
                                }
                            }
                        }
                    }
                    holder.itemView.setOnClickListener { onClick(entry) }
                    holder.itemView.setOnLongClickListener { onLongClick(entry); true }
                }
                is VideoHolder -> {
                    val b = holder.binding
                    val path = entry.file.absolutePath
                    holder.itemView.tag = path
                    b.browserVideoName.text = entry.name
                    b.browserVideoDuration.visibility = View.GONE
                    holder.thumbJob?.cancel()
                    holder.thumbJob = null
                    b.browserVideoCover.setImageDrawable(null)
                    val cached = videoFileManager.getCachedThumbnail(path)
                    if (cached != null && !cached.isRecycled) {
                        b.browserVideoCover.setImageBitmap(cached)
                    } else {
                        holder.thumbJob = browserThumbScope.launch {
                            val bmp = try { videoFileManager.getOrLoadThumbnailCached(entry.file, 320, 320) } catch (_: Throwable) { null }
                            if (bmp != null) {
                                withContext(Dispatchers.Main) {
                                    if (holder.itemView.tag == path) {
                                        b.browserVideoCover.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                    holder.itemView.setOnClickListener { onClick(entry) }
                }
            }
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
        val skipLabel = if (prefs.isSkipFinishedPlayback()) " · 跳过看完" else ""
        val hideLabel = if (hideCompletedFolders) " · 隐藏看完" else ""
        val searchLabel = if (searchQuery.isNotEmpty()) " · 搜索:$searchQuery" else ""
        // Two small lines instead of the old big title + one long truncated subtitle.
        binding.mainStatusText.text = "$curText · $modeLabel\n" +
                "显示${displayModeLabel(prefs.getGlobalScalingSetting())} · ${speed}x$unplayedLabel$skipLabel$hideLabel$searchLabel"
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
                        "已设为壁纸：${res.totalFound} 个视频（覆盖旧列表），开始播放第 1 个"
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
                    val dur = if (meta.durationMs > 0L) meta.durationMs else 0L
                    MediaMetaStore.put(
                        this@MainActivity,
                        path,
                        org.maocide.undeadwallpaper.data.MediaMeta(
                            durationMs = dur,
                            width = meta.width,
                            height = meta.height,
                            fps = meta.fps
                        )
                    )
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && dur > 0L) {
                            // Update just this row instead of rebuilding the whole list.
                            adapter.updateMeta(path, dur, meta.width, meta.height, meta.fps)
                            val row = allRows.firstOrNull { it.path == path }
                            if (row != null) {
                                row.durationMs = dur
                                row.width = meta.width
                                row.height = meta.height
                                row.fps = meta.fps
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                synchronized(probingPaths) { probingPaths.remove(path) }
            }
        }
    }

    private fun refreshScan() {
        clearBrowserCaches()
        val folders = prefs.getRegisteredFolders()
        if (folders.isEmpty()) {
            AppUtils.toast(this, "还没有登记过的文件夹，请先添加文件夹")
            if (folderFilter == null && searchQuery.isEmpty()) loadBrowserEntries()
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
        val values = arrayOf(
            "added_asc", "added_desc", "name_asc", "name_desc",
            "mtime_desc", "mtime_asc", "duration_desc", "duration_asc",
            "size_desc", "size_asc"
        )
        val labels = arrayOf(
            "按加入播放列表的时间（旧→新）",
            "按加入播放列表的时间（新→旧）",
            "按文件名（A→Z）",
            "按文件名（Z→A）",
            "按视频修改时间（新→旧）",
            "按视频修改时间（旧→新）",
            "按时长（长→短）",
            "按时长（短→长）",
            "按文件大小（大→小）",
            "按文件大小（小→大）"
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
        clearBrowserCaches()
        ioScope.launch {
            val res = library.deleteVideoFromLibrary(path, deleteFile)
            if (!deleteFile) library.cleanupCachesFor(path)
            MediaMetaStore.remove(this@MainActivity, path)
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
            val localVideos = ArrayList<File>()
            val folders = ArrayList<File>()
            val contentUris = ArrayList<Uri>()
            fun addUri(u: Uri) {
                when (u.scheme?.lowercase(Locale.ROOT)) {
                    "file" -> {
                        val f = u.path?.let { File(it) } ?: return
                        if (f.isDirectory) folders.add(f)
                        else if (f.isFile && LibraryStore.isVideoFile(f)) localVideos.add(f)
                    }
                    "content" -> contentUris.add(u)
                }
            }
            for (u in uris) addUri(u)
            // Security: only content:// URIs from text are considered; raw paths/file URIs in
            // EXTRA_TEXT from other apps are ignored so they cannot silently change the playlist.
            for (t in texts) {
                val trimmed = t.trim()
                if (trimmed.startsWith("content://", ignoreCase = true)) {
                    try { Uri.parse(trimmed).let { if (DocumentsContract.isTreeUri(it) || (contentResolver.getType(it) ?: "").startsWith("video/")) contentUris.add(it) } } catch (_: Throwable) {}
                }
            }
            val treeFolders = ArrayList<File>()
            val videoContentUris = ArrayList<Uri>()
            for (u in contentUris) {
                try {
                    if (DocumentsContract.isTreeUri(u)) {
                        treeUriToFolder(u)?.let { if (it.isDirectory) treeFolders.add(it) }
                    } else {
                        val mime = contentResolver.getType(u) ?: ""
                        if (mime.startsWith("video/") || mime.isEmpty()) videoContentUris.add(u)
                    }
                } catch (_: Throwable) {
                }
            }
            folders.addAll(treeFolders)
            val imported = if (videoContentUris.isNotEmpty()) {
                try { library.importContentUris(videoContentUris) } catch (_: Throwable) { emptyList() }
            } else emptyList()
            val allFiles = ArrayList<File>(localVideos.size + imported.size)
            allFiles.addAll(localVideos)
            allFiles.addAll(imported)
            val res = if (allFiles.isEmpty() && folders.isEmpty()) null else {
                try { library.addSourcesAndPlay(allFiles, folders, playFirst = true) } catch (_: Throwable) { null }
            }
            withContext(Dispatchers.Main) {
                if (res != null && res.totalFound > 0) {
                    AppUtils.toast(this@MainActivity, "已加入播放列表并开始播放（共 ${res.totalFound} 个视频）")
                    clearBrowserCaches()
                    val cur = prefs.getActiveVideoKey()
                    val parent = cur?.let { File(it).parent }
                    if (parent != null && allRows.any { it.folderPath == parent } || prefs.getPlaylistSettings().any { File(it.fileName).parent == parent }) {
                        if (parent != null) folderFilter = parent
                    }
                    refreshUi(scrollToCurrent = true)
                } else {
                    AppUtils.toast(this@MainActivity, "没有识别到可用的视频或文件夹")
                }
            }
        }
        return true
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
