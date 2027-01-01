// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maocide.undeadwallpaper.R
import org.maocide.undeadwallpaper.data.FolderSummaryCache
import org.maocide.undeadwallpaper.data.LibraryStore
import org.maocide.undeadwallpaper.databinding.ActivityFolderBrowserBinding
import org.maocide.undeadwallpaper.databinding.ItemFolderBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Grid folder browser (folder icons + names, like a file manager).
 * - Browsing the root/home page does NOT scan folder contents; it only lists directory names.
 * - Entering a folder scans that folder only (video count), using a persistence cache.
 * - Long-press a folder -> "加入列表" / "加入列表（含子文件夹）".
 */
class FolderBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFolderBrowserBinding
    private lateinit var library: LibraryStore
    private lateinit var adapter: FolderAdapter

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var rootDir: File
    private lateinit var currentDir: File
    private var searchQuery = ""
    private val generation = AtomicInteger(0)

    data class FolderRow(val dir: File, val name: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = LibraryStore(this)
        binding = ActivityFolderBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)

        rootDir = Environment.getExternalStorageDirectory()
        val startPath = intent.getStringExtra("path")
        currentDir = if (!startPath.isNullOrBlank()) File(startPath) else rootDir
        if (!currentDir.isDirectory || !isInsideRoot(currentDir)) currentDir = rootDir

        binding.fbToolbar.setNavigationOnClickListener { navigateUpOrFinish() }
        binding.fbToolbar.inflateMenu(R.menu.menu_folder_browser)
        binding.fbToolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.fb_menu_refresh) {
                FolderSummaryCache.clear(this)
                loadCurrentDir()
                true
            } else false
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateUpOrFinish()
            }
        })

        setupGrid()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        loadCurrentDir()
    }

    override fun onPause() {
        super.onPause()
        FolderSummaryCache.flush(this)
    }

    private fun dp(v: Int) = AppUtils.dp(this, v)

    private fun setupGrid() {
        adapter = FolderAdapter(
            onClick = { row -> enterDir(row.dir) },
            onLongClick = { row -> showAddDialog(row.dir, row.name) }
        )
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val span = (widthDp / 92f).toInt().coerceIn(3, 6)
        binding.fbGrid.layoutManager = GridLayoutManager(this, span)
        binding.fbGrid.adapter = adapter
    }

    private fun setupListeners() {
        binding.fbSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim() ?: ""
                adapter.setFilter(searchQuery)
                updateEmptyState()
            }
        })
        binding.fbAddDirect.setOnClickListener { addFolderAndPlay(currentDir, recursive = false) }
        binding.fbAddRecursive.setOnClickListener { addFolderAndPlay(currentDir, recursive = true) }
        binding.fbStats.setOnClickListener {
            if (!AppUtils.isAllFilesGranted(this)) AppUtils.openAllFilesSettings(this)
        }
    }

    private fun isInsideRoot(dir: File): Boolean {
        val root = rootDir.absolutePath
        val path = dir.absolutePath
        return path == root || path.startsWith(root + "/")
    }

    private fun navigateUpOrFinish() {
        val parent = currentDir.parentFile
        if (currentDir != rootDir && parent != null && isInsideRoot(parent)) {
            enterDir(parent)
        } else {
            finish()
        }
    }

    private fun enterDir(dir: File) {
        if (!dir.isDirectory) return
        currentDir = dir
        searchQuery = ""
        binding.fbSearch.setText("")
        loadCurrentDir()
    }

    private fun loadCurrentDir() {
        val gen = generation.incrementAndGet()
        val dir = currentDir
        binding.fbPath.text = dir.absolutePath
        binding.fbStats.text = "正在读取…"

        if (!AppUtils.isAllFilesGranted(this)) {
            binding.fbStats.text = "需要「所有文件访问」权限"
        }

        ioScope.launch {
            val subDirs = LibraryStore.listSubfolders(dir)
            withContext(Dispatchers.Main) {
                if (gen != generation.get()) return@withContext
                adapter.setRows(subDirs.map { FolderRow(it, it.name) })
                updateEmptyState()
                // Root/home page: never scan folder contents. Other folders: scan only this folder.
                if (dir == rootDir) {
                    binding.fbStats.text = "共 ${subDirs.size} 个子文件夹"
                } else {
                    computeCurrentDirSummary(dir, gen, subDirs.size)
                }
            }
        }
    }

    private fun computeCurrentDirSummary(dir: File, gen: Int, subfolderCount: Int) {
        val cached = FolderSummaryCache.get(this, dir.absolutePath)
        if (cached != null) {
            applySummary(cached, subfolderCount)
            return
        }
        binding.fbStats.text = "正在统计…"
        ioScope.launch {
            val sum = try {
                LibraryStore.summarizeFolder(dir).also { FolderSummaryCache.put(this@FolderBrowserActivity, dir.absolutePath, it) }
            } catch (_: Throwable) {
                null
            }
            withContext(Dispatchers.Main) {
                if (gen != generation.get() || sum == null) return@withContext
                applySummary(sum, subfolderCount)
            }
        }
    }

    private fun applySummary(sum: LibraryStore.FolderSummary, subfolderCount: Int) {
        val plus = if (sum.truncated) "+" else ""
        binding.fbStats.text = "直接 ${sum.directVideos} 个 · 共 ${sum.recursiveVideos}$plus 个视频 · $subfolderCount 个子文件夹"
    }

    private fun updateEmptyState() {
        val hasRows = adapter.visibleCount() > 0
        if (hasRows) {
            binding.fbGrid.visibility = View.VISIBLE
            binding.fbEmpty.visibility = View.GONE
        } else {
            binding.fbGrid.visibility = View.GONE
            binding.fbEmpty.visibility = View.VISIBLE
            binding.fbEmpty.text = when {
                searchQuery.isNotEmpty() -> "没有匹配的文件夹"
                else -> "没有子文件夹"
            }
        }
    }

    private fun showAddDialog(dir: File, name: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setPositiveButton("加入列表（含子文件夹）") { _, _ ->
                addFolderAndPlay(dir, recursive = true)
            }
            .setNegativeButton("加入列表") { _, _ ->
                addFolderAndPlay(dir, recursive = false)
            }
            .show()
    }

    private fun addFolderAndPlay(dir: File, recursive: Boolean) {
        if (!AppUtils.isAllFilesGranted(this)) {
            AppUtils.toast(this, "请先授予「所有文件访问」权限")
            AppUtils.openAllFilesSettings(this)
            return
        }
        AppUtils.toast(this, "正在扫描并加入播放列表…")
        ioScope.launch {
            val res = try { library.addFolderAndPlay(dir, recursive, playFirst = true) } catch (_: Throwable) { null }
            withContext(Dispatchers.Main) {
                if (res == null) {
                    AppUtils.toast(this@FolderBrowserActivity, "添加失败：无法读取目录")
                } else if (res.totalFound == 0) {
                    AppUtils.toast(this@FolderBrowserActivity, "这个文件夹里没有视频")
                } else {
                    val label = if (recursive) "（含子文件夹）" else "（不含子文件夹）"
                    AppUtils.toast(
                        this@FolderBrowserActivity,
                        "已加入${label} ${res.totalFound} 个视频，开始播放第 1 个"
                    )
                    finish()
                }
            }
        }
    }

    // ------------------------------------------------------------------

    private inner class FolderAdapter(
        private val onClick: (FolderRow) -> Unit,
        private val onLongClick: (FolderRow) -> Unit
    ) : RecyclerView.Adapter<FolderAdapter.Holder>() {

        private var rows: List<FolderRow> = emptyList()
        private var visible: List<FolderRow> = emptyList()
        private var query: String = ""

        inner class Holder(val binding: ItemFolderBinding) : RecyclerView.ViewHolder(binding.root)

        fun setRows(newRows: List<FolderRow>) {
            rows = newRows
            rebuildVisible()
            notifyDataSetChanged()
        }

        fun setFilter(q: String) {
            query = q
            rebuildVisible()
            notifyDataSetChanged()
        }

        fun visibleCount(): Int = visible.size

        private fun rebuildVisible() {
            visible = if (query.isEmpty()) rows else rows.filter { it.name.contains(query, ignoreCase = true) }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemFolderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun getItemCount(): Int = visible.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = visible[position]
            holder.binding.folderName.text = row.name
            holder.itemView.setOnClickListener { onClick(row) }
            holder.itemView.setOnLongClickListener {
                onLongClick(row)
                true
            }
        }
    }
}
