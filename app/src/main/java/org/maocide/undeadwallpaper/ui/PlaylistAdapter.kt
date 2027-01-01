// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maocide.undeadwallpaper.data.VideoFileManager
import org.maocide.undeadwallpaper.databinding.ItemPlaylistVideoBinding
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 4-column thumbnail grid (like 安播放's playlist):
 * 3:4 thumbnail + badge (正在播 / 看完 / 已播) + "0:06 / 0:07" duration/progress line + thin progress bar.
 */
class PlaylistAdapter(
    context: Context,
    private val videoFileManager: VideoFileManager,
    private val onClick: (String) -> Unit,
    private val onMenu: (String) -> Unit,
    private val onNeedProbe: (String) -> Unit
) : RecyclerView.Adapter<PlaylistAdapter.Holder>() {

    data class Item(
        val path: String,
        val title: String,
        val folderName: String,
        val folderPath: String,
        var durationMs: Long,
        var width: Int,
        var height: Int,
        var fps: Int,
        val sizeBytes: Long,
        var progressMs: Long,
        var isCurrent: Boolean,
        var isWatched: Boolean,
        var isFinished: Boolean
    )

    private val appContext = context.applicationContext
    private var items: List<Item> = emptyList()
    private val requestedProbes = HashSet<String>()
    private val thumbDispatcher = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "randwall-thumb").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val thumbScope = CoroutineScope(SupervisorJob() + thumbDispatcher)

    class Holder(val binding: ItemPlaylistVideoBinding) : RecyclerView.ViewHolder(binding.root) {
        var thumbJob: Job? = null
    }

    fun submit(newItems: List<Item>) {
        items = newItems
        notifyDataSetChanged()
    }

    /** Updates one row's metadata in place without rebuilding the whole list. */
    fun updateMeta(path: String, metaDurationMs: Long, metaWidth: Int, metaHeight: Int, metaFps: Int) {
        val idx = items.indexOfFirst { it.path == path }
        if (idx < 0) return
        val old = items[idx]
        if (old.durationMs == metaDurationMs && old.width == metaWidth &&
            old.height == metaHeight && old.fps == metaFps
        ) return
        old.durationMs = metaDurationMs
        old.width = metaWidth
        old.height = metaHeight
        old.fps = metaFps
        notifyItemChanged(idx)
    }

    /** Current filtered item for a path, if shown. */
    fun currentItem(path: String): Item? = items.firstOrNull { it.path == path }

    fun shutdown() {
        try {
            thumbScope.cancel()
            thumbDispatcher.close()
        } catch (_: Throwable) {
        }
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        holder.thumbJob?.cancel()
        holder.thumbJob = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemPlaylistVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val b = holder.binding
        holder.itemView.tag = item.path
        holder.itemView.contentDescription = item.title

        // Thumbnail (3:4 centerCrop) - cancelled when recycled so fast flings don't queue jobs.
        holder.thumbJob?.cancel()
        holder.thumbJob = null
        b.itemThumb.setImageDrawable(null)
        b.itemThumb.setBackgroundColor(0xFF000000.toInt())
        val cached = videoFileManager.getCachedThumbnail(item.path)
        if (cached != null && !cached.isRecycled) {
            b.itemThumb.setImageBitmap(cached)
        } else {
            val path = item.path
            holder.thumbJob = thumbScope.launch {
                val bmp = try {
                    videoFileManager.getOrLoadThumbnailCached(File(path), 384, 512)
                } catch (_: Throwable) {
                    null
                }
                if (bmp != null) {
                    withContext(Dispatchers.Main) {
                        if (holder.itemView.tag == path) {
                            b.itemThumb.setImageBitmap(bmp)
                        }
                    }
                }
            }
        }

        // Badge
        val badgeText: String
        val badgeBg: Int
        when {
            item.isCurrent -> { badgeText = "正在播"; badgeBg = 0xFF1565C0.toInt() }
            item.isFinished -> { badgeText = "看完"; badgeBg = 0xFF2E7D32.toInt() }
            item.isWatched -> { badgeText = "已播"; badgeBg = 0xFF4A5A50.toInt() }
            else -> { badgeText = ""; badgeBg = 0 }
        }
        if (badgeText.isEmpty()) {
            b.itemBadge.visibility = View.GONE
        } else {
            b.itemBadge.visibility = View.VISIBLE
            b.itemBadge.text = badgeText
            b.itemBadge.background = roundedBg(badgeBg, 2, b.itemBadge)
        }

        // Duration / progress text
        val dur = item.durationMs
        val prog = item.progressMs.coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        val total = if (dur > 0L) fmt(dur) else "--:--"
        val showSlash = dur > 0L && (item.isCurrent || item.progressMs > 0L)
        b.itemDuration.text = if (dur > 0L) {
            if (showSlash) "${fmt(prog)}/$total" else total
        } else {
            ""
        }
        b.itemDuration.setTextColor(
            when {
                item.isCurrent -> 0xFF4FC3F7.toInt()
                item.isFinished -> 0xFF66BB6A.toInt()
                else -> 0xFFDDEBE1.toInt()
            }
        )

        // Thin progress bar
        if (dur > 0L && item.progressMs > 0L) {
            b.itemProgress.visibility = View.VISIBLE
            val p = (prog * 1000L / dur).toInt().coerceIn(0, 1000)
            b.itemProgress.progress = p
            val tint = if (item.isCurrent) 0xFF2196F3.toInt() else 0xFF66BB6A.toInt()
            b.itemProgress.progressTintList = ColorStateList.valueOf(tint)
        } else {
            b.itemProgress.visibility = View.GONE
        }

        if (dur <= 0L && requestedProbes.add(item.path)) {
            onNeedProbe(item.path)
        }

        holder.itemView.setOnClickListener { onClick(item.path) }
        holder.itemView.setOnLongClickListener { onMenu(item.path); true }
    }

    private fun roundedBg(color: Int, radiusDp: Int, view: View): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * view.resources.displayMetrics.density
        }

    private fun fmt(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val s = totalSeconds % 60L
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%d:%02d", m, s)
    }
}
