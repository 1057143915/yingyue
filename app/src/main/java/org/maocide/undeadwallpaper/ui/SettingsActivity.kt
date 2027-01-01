// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.maocide.undeadwallpaper.data.LibraryStore
import org.maocide.undeadwallpaper.data.VideoFileManager
import org.maocide.undeadwallpaper.data.PreferencesManager
import org.maocide.undeadwallpaper.data.ProgressStore
import org.maocide.undeadwallpaper.databinding.ActivitySettingsRandBinding
import org.maocide.undeadwallpaper.event.WallpaperEvent
import org.maocide.undeadwallpaper.event.WallpaperEventBus
import org.maocide.undeadwallpaper.model.KineticEffectType
import org.maocide.undeadwallpaper.model.PlaybackMode
import org.maocide.undeadwallpaper.model.ScalingMode
import org.maocide.undeadwallpaper.model.StartTime
import org.maocide.undeadwallpaper.model.StatusBarColor
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsRandBinding
    private lateinit var prefs: PreferencesManager
    private val refreshers = ArrayList<() -> Unit>()

    private val speedValues = floatArrayOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private val speedLabels = arrayOf("0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = PreferencesManager(this)
        binding = ActivitySettingsRandBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.settingsToolbar.setNavigationOnClickListener { finish() }
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        refreshers.forEach { it() }
    }

    private fun dp(v: Int) = AppUtils.dp(this, v)

    private fun rebuild() {
        buildUi()
    }

    private fun buildUi() {
        val c = binding.settingsContainer
        c.removeAllViews()
        refreshers.clear()

        // ---------------- 声音 ----------------
        addSection("声音")
        addSwitch(
            title = "视频原声",
            subtitle = "壁纸视频自带的声音；关闭后会禁用音轨更省电",
            checked = prefs.isAudioEnabled(),
            onChange = { checked ->
                prefs.setAudioEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.AudioSettingsChanged)
                binding.root.post { rebuild() }
            }
        )
        addSeek(
            title = "壁纸音量",
            subtitle = "视频原声的音量（0%–100%）" + if (!prefs.isAudioEnabled()) "（当前原声已关闭）" else "",
            progress = (prefs.getAudioVolume() * 100f).toInt().coerceIn(0, 100),
            max = 100,
            onChanged = { value ->
                prefs.setAudioVolume(value / 100f)
                WallpaperEventBus.emit(WallpaperEvent.AudioSettingsChanged)
            }
        )
        addSwitch(
            title = "返回壁纸时从头播放",
            subtitle = "关闭：回到桌面继续上次位置；开启：每次回到桌面都从头播",
            checked = prefs.getStartTime() == StartTime.RESTART,
            onChange = { checked ->
                prefs.saveStartTime(if (checked) StartTime.RESTART else StartTime.RESUME)
            }
        )

        // ---------------- 播放 ----------------
        addSection("播放")
        val orderValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "播放顺序",
            subtitle = "顺序循环 / 单曲循环 / 随机播放",
            valueView = orderValue,
            onClick = { showPlayOrderDialog(orderValue) }
        )
        refreshers.add { orderValue.text = playOrderLabel(prefs.getPlaybackMode()) }

        val speedValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "全局播放倍速",
            subtitle = "0.5x–2.0x，仅改变播放速度不改变音调",
            valueView = speedValue,
            onClick = {
                val labels = speedLabels
                val cur = nearestSpeedIndex(prefs.getGlobalSpeed())
                MaterialAlertDialogBuilder(this)
                    .setTitle("全局播放倍速")
                    .setSingleChoiceItems(labels, cur) { dialog, which ->
                        prefs.setGlobalSpeed(speedValues[which])
                        WallpaperEventBus.emit(WallpaperEvent.SpeedChanged)
                        dialog.dismiss()
                        rebuild()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        )
        refreshers.add {
            speedValue.text = String.format(Locale.ROOT, "%.2f", prefs.getGlobalSpeed()).trimEnd('0').trimEnd('.') + "x"
        }

        addSwitch(
            title = "记录播放进度",
            subtitle = "只用于播放列表的已播/看完标记和进度条；仅在播放时每 3 秒记录一次，不使用时不耗电",
            checked = prefs.isProgressEnabled(),
            onChange = { checked -> prefs.setProgressEnabled(checked) }
        )
        addSwitch(
            title = "播放时跳过已看完",
            subtitle = "开启后循环播放会自动跳过已看完的视频；全部看完后照常循环",
            checked = prefs.isSkipFinishedPlayback(),
            onChange = { checked ->
                prefs.setSkipFinishedPlayback(checked)
                WallpaperEventBus.emit(WallpaperEvent.PlaybackModeChanged)
            }
        )
        val sortValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "播放列表排序",
            subtitle = "按加入时间 / 文件名 / 视频修改时间排序",
            valueView = sortValue,
            onClick = { showSortOrderDialog() }
        )
        refreshers.add { sortValue.text = sortModeLabel(prefs.getSortMode()) }
        addSwitch(
            title = "隐藏顶部目录标签",
            subtitle = "",
            checked = prefs.isHideFolderChips(),
            onChange = { checked -> prefs.setHideFolderChips(checked) }
        )
        addSwitch(
            title = "自动发现新视频",
            subtitle = "打开 App 时自动扫描已添加的文件夹，把新增视频加入列表（会增加一点扫描耗电）",
            checked = prefs.isAutoDiscoverEnabled(),
            onChange = { checked -> prefs.setAutoDiscoverEnabled(checked) }
        )

        // ---------------- 桌面手势 ----------------
        addSection("桌面手势")
        addSwitch(
            title = "启用桌面手势",
            subtitle = "总开关，关闭后桌面不再响应下面的手势",
            checked = prefs.isGestureEnabled(),
            onChange = { checked ->
                prefs.setGestureEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.GestureSettingsChanged)
                binding.root.post { rebuild() }
            }
        )
        addSwitch(
            title = "单指上滑 / 下滑切换视频",
            subtitle = "上滑下一个，下滑上一个",
            checked = prefs.isSwipeSwitchEnabled(),
            onChange = { checked ->
                prefs.setSwipeSwitchEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.GestureSettingsChanged)
            },
            enabled = prefs.isGestureEnabled()
        )
        addSwitch(
            title = "双击壁纸打开播放列表",
            subtitle = "双击桌面空白处打开相册式播放列表（定位到当前视频所在目录）",
            checked = prefs.isDoubleTapEnabled(),
            onChange = { checked ->
                prefs.setDoubleTapEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.GestureSettingsChanged)
            },
            enabled = prefs.isGestureEnabled()
        )
        addSwitch(
            title = "双指上滑删除当前视频",
            subtitle = "直接删除当前视频文件并切到下一个（只对共享存储 /storage 下的视频有效，慎用）",
            checked = prefs.isDeleteGestureEnabled(),
            onChange = { checked ->
                prefs.setDeleteGestureEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.GestureSettingsChanged)
            },
            enabled = prefs.isGestureEnabled()
        )
        addSwitch(
            title = "切换视频后提示「第几个 / 共几个」",
            subtitle = "用短提示显示当前在播放列表里的位置",
            checked = prefs.isHintEnabled(),
            onChange = { checked -> prefs.setHintEnabled(checked) }
        )

        // ---------------- 画面 ----------------
        addSection("画面与互动")
        addSwitch(
            title = "视差效果",
            subtitle = "左右滑动桌面时壁纸跟着轻微偏移",
            checked = prefs.isParallaxEnabled(),
            onChange = { checked ->
                prefs.setParallaxEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.ParallaxChanged)
            }
        )
        addSeek(
            title = "视差强度",
            subtitle = "0%–100%",
            progress = (prefs.getParallaxStrength() * 100f).toInt().coerceIn(0, 100),
            max = 100,
            onChanged = { value ->
                prefs.setParallaxStrength(value / 100f)
                WallpaperEventBus.emit(WallpaperEvent.ParallaxChanged)
            }
        )
        val progressModeValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "进度条显示方式",
            subtitle = "",
            valueView = progressModeValue,
            onClick = { showProgressModeDialog() }
        )
        refreshers.add { progressModeValue.text = progressModeLabel(prefs.getProgressOverlayMode()) }
        addSeek(
            title = "进度条距屏幕底部高度",
            subtitle = "",
            progress = prefs.getProgressOverlayOffsetDp(),
            max = 300,
            unit = "dp",
            onChanged = { value -> prefs.setProgressOverlayOffsetDp(value.coerceAtLeast(16)) }
        )
        addSeek(
            title = "进度条宽度",
            subtitle = "",
            progress = prefs.getProgressBarWidthPct(),
            max = 100,
            unit = "%",
            onChanged = { value -> prefs.setProgressBarWidthPct(value.coerceIn(50, 100)) }
        )
        addSeek(
            title = "进度条不透明度",
            subtitle = "",
            progress = prefs.getProgressBarAlphaPct(),
            max = 100,
            unit = "%",
            onChanged = { value -> prefs.setProgressBarAlphaPct(value.coerceIn(30, 100)) }
        )
        val displayValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "视频显示方式",
            subtitle = "横屏视频显示不全时可选「显示全部」；铺满会裁剪两侧，拉伸会变形",
            valueView = displayValue,
            onClick = { showDisplayModeDialog() }
        )
        refreshers.add { displayValue.text = displayModeLabel(prefs.getGlobalScalingSetting()) }
        val kineticValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "触摸互动效果",
            subtitle = "点桌面时壁纸的物理反馈（不需要可设为关闭省电）",
            valueView = kineticValue,
            onClick = { showKineticDialog() }
        )
        refreshers.add { kineticValue.text = kineticLabel(prefs.getKineticEffectType()) }
        addSeek(
            title = "触摸互动强度",
            subtitle = "0%–200%",
            progress = (prefs.getKineticIntensity() * 100f).toInt().coerceIn(0, 200),
            max = 200,
            onChanged = { value ->
                prefs.setKineticIntensity(value / 100f)
                WallpaperEventBus.emit(WallpaperEvent.KineticSettingsChanged)
            }
        )
        addSwitch(
            title = "触摸震动反馈",
            subtitle = "触摸互动触发时轻微震动",
            checked = prefs.isKineticHapticsEnabled(),
            onChange = { checked ->
                prefs.setKineticHapticsEnabled(checked)
                WallpaperEventBus.emit(WallpaperEvent.KineticSettingsChanged)
            }
        )
        val statusValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "状态栏图标颜色",
            subtitle = "自动 / 浅色图标 / 深色图标",
            valueView = statusValue,
            onClick = {
                val modes = arrayOf(StatusBarColor.AUTO, StatusBarColor.LIGHT, StatusBarColor.DARK)
                val labels = arrayOf("自动", "浅色图标", "深色图标")
                val cur = modes.indexOf(prefs.getStatusBarColor()).coerceAtLeast(0)
                MaterialAlertDialogBuilder(this)
                    .setTitle("状态栏图标颜色")
                    .setSingleChoiceItems(labels, cur) { dialog, which ->
                        prefs.saveStatusBarColor(modes[which])
                        WallpaperEventBus.emit(WallpaperEvent.StatusBarColorChanged)
                        dialog.dismiss()
                        rebuild()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        )
        refreshers.add { statusValue.text = statusLabel(prefs.getStatusBarColor()) }

        // ---------------- 权限与省电 ----------------
        addSection("权限与省电")
        val storageValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "所有文件访问",
            subtitle = "读取、扫描和删除手机 / SD 卡上的视频文件夹（必需）",
            valueView = storageValue,
            onClick = { AppUtils.openAllFilesSettings(this) }
        )
        refreshers.add { storageValue.text = if (AppUtils.isAllFilesGranted(this)) "已授权" else "未授权" }

        val overlayValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "显示在其他应用上层",
            subtitle = "双击桌面手势打开播放列表时，部分系统需要这个权限才允许后台弹出界面",
            valueView = overlayValue,
            onClick = { AppUtils.openOverlaySettings(this) }
        )
        refreshers.add { overlayValue.text = if (AppUtils.canDrawOverlays(this)) "已授权" else "未授权" }

        val batteryValue = TextView(this).apply { textSize = 13f }
        addClick(
            title = "忽略电池优化（后台权限）",
            subtitle = "防止系统在锁屏/切后台时杀掉壁纸服务",
            valueView = batteryValue,
            onClick = { AppUtils.requestIgnoreBatteryOptimizations(this) }
        )
        refreshers.add { batteryValue.text = if (AppUtils.isIgnoringBatteryOptimizations(this)) "已设置" else "未设置" }


        // ---------------- 其他 ----------------
        addSection("其他")
        addClick("清理缩略图缓存", "", null) {
            Thread {
                val freed = try { VideoFileManager(applicationContext).clearAllCaches() } catch (_: Throwable) { 0L }
                runOnUiThread {
                    val mb = freed / 1024f / 1024f
                    AppUtils.toast(
                        this,
                        if (freed > 0) "已清理缩略图缓存 %.1f MB".format(mb) else "缓存已清理"
                    )
                }
            }.start()
        }
        addClick("应用信息", "系统应用设置（通知、权限、存储等）", null) { AppUtils.openAppDetails(this) }
        addClick("关于影跃", "版本与开源许可", null) {
            MaterialAlertDialogBuilder(this)
                .setTitle("关于")
                .setMessage("影跃\n基于 UndeadWallpaper (GPL-3.0)")
                .setPositiveButton("知道了", null)
                .show()
        }

        // Populate dynamic value labels right away (rebuild() does not trigger onResume).
        refreshers.forEach { it() }
    }

    // ------------------------------------------------------------------
    // Dialog helpers
    // ------------------------------------------------------------------

    private fun progressModeLabel(mode: String): String = when (mode) {
        "gl" -> "壁纸内（方案二）"
        "off" -> "关闭"
        else -> "悬浮条（方案一）"
    }

    private fun showProgressModeDialog() {
        val values = arrayOf("overlay", "gl", "off")
        val labels = arrayOf(
            "悬浮条（方案一，可拖动，有悬浮窗）",
            "壁纸内（方案二，画在画面里，不遮挡动画）",
            "关闭"
        )
        val cur = values.indexOf(prefs.getProgressOverlayMode()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("进度条显示方式")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setProgressOverlayMode(values[which])
                dialog.dismiss()
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun sortModeLabel(mode: String): String = when (mode) {
        "added_asc" -> "加入时间旧→新"
        "added_desc" -> "加入时间新→旧"
        "name_asc" -> "文件名 A→Z"
        "name_desc" -> "文件名 Z→A"
        "mtime_desc" -> "修改时间新→旧"
        "mtime_asc" -> "修改时间旧→新"
        "duration_desc" -> "时长长→短"
        "duration_asc" -> "时长短→长"
        "size_desc" -> "大小大→小"
        "size_asc" -> "大小小→大"
        else -> "加入时间旧→新"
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
            .setTitle("播放列表排序")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setSortMode(values[which])
                dialog.dismiss()
                Thread {
                    try { LibraryStore(applicationContext).resortPlaylist() } catch (_: Throwable) {}
                }.start()
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun displayModeLabel(setting: String): String = when (setting) {
        "smart" -> "智能"
        "fit" -> "显示全部"
        "fill" -> "铺满"
        "stretch" -> "拉伸"
        else -> "单视频设置"
    }

    private fun showDisplayModeDialog() {
        val values = arrayOf("smart", "fit", "fill", "stretch", "per")
        val labels = arrayOf(
            "智能（横屏视频完整显示，竖屏铺满）",
            "显示全部（完整显示，按屏幕留黑边）",
            "铺满（裁剪填满屏幕）",
            "拉伸（填满屏幕但画面会变形）",
            "按每个视频单独设置"
        )
        val cur = values.indexOf(prefs.getGlobalScalingSetting()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("视频显示方式")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setGlobalScalingSetting(values[which])
                WallpaperEventBus.emit(WallpaperEvent.DisplayModeChanged)
                dialog.dismiss()
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun playOrderLabel(mode: PlaybackMode): String = when (mode) {
        PlaybackMode.LOOP -> "单曲循环"
        PlaybackMode.LOOP_ALL -> "顺序循环"
        PlaybackMode.SHUFFLE -> "随机播放"
        PlaybackMode.ONE_SHOT -> "播放一次"
    }

    private fun showPlayOrderDialog(valueView: TextView? = null) {
        val modes = arrayOf(PlaybackMode.LOOP_ALL, PlaybackMode.LOOP, PlaybackMode.SHUFFLE)
        val labels = arrayOf("顺序循环", "单曲循环", "随机播放")
        val cur = modes.indexOf(prefs.getPlaybackMode()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("播放顺序")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setPlaybackMode(modes[which])
                WallpaperEventBus.emit(WallpaperEvent.PlaybackModeChanged)
                dialog.dismiss()
                valueView?.text = labels[which]
                AppUtils.toast(this, "播放顺序：${labels[which]}")
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showKineticDialog() {
        val types = arrayOf(
            KineticEffectType.NONE,
            KineticEffectType.SEISMIC_JOLT,
            KineticEffectType.VERTICAL_HOP,
            KineticEffectType.ELASTIC_BOUNCE,
            KineticEffectType.DIRECTIONAL_RECOIL,
            KineticEffectType.CARDIAC_PULSE,
            KineticEffectType.PHOTONIC_FLARE,
            KineticEffectType.LIGHTNING_STRIKE
        )
        val labels = arrayOf("关闭", "震动冲击", "垂直跳", "弹性回弹", "方向反冲", "心跳脉冲", "光子闪耀", "闪电")
        val cur = types.indexOf(prefs.getKineticEffectType()).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("触摸互动效果")
            .setSingleChoiceItems(labels, cur) { dialog, which ->
                prefs.setKineticEffectType(types[which])
                WallpaperEventBus.emit(WallpaperEvent.KineticSettingsChanged)
                dialog.dismiss()
                rebuild()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun kineticLabel(type: KineticEffectType): String = when (type) {
        KineticEffectType.NONE -> "关闭"
        KineticEffectType.SEISMIC_JOLT -> "震动冲击"
        KineticEffectType.VERTICAL_HOP -> "垂直跳"
        KineticEffectType.ELASTIC_BOUNCE -> "弹性回弹"
        KineticEffectType.DIRECTIONAL_RECOIL -> "方向反冲"
        KineticEffectType.CARDIAC_PULSE -> "心跳脉冲"
        KineticEffectType.PHOTONIC_FLARE -> "光子闪耀"
        KineticEffectType.LIGHTNING_STRIKE -> "闪电"
    }

    private fun statusLabel(s: StatusBarColor): String = when (s) {
        StatusBarColor.AUTO -> "自动"
        StatusBarColor.LIGHT -> "浅色图标"
        StatusBarColor.DARK -> "深色图标"
    }

    private fun nearestSpeedIndex(speed: Float): Int {
        var idx = 0
        var best = Float.MAX_VALUE
        for (i in speedValues.indices) {
            val d = kotlin.math.abs(speedValues[i] - speed)
            if (d < best) { best = d; idx = i }
        }
        return idx
    }

    // ------------------------------------------------------------------
    // View builders
    // ------------------------------------------------------------------

    private fun rowBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(0xFF18221C.toInt())
        setStroke(dp(1), 0xFF26352C.toInt())
    }

    private fun addSection(title: String) {
        val tv = TextView(this)
        tv.text = title
        tv.textSize = 13f
        tv.setTextColor(0xFF3CDC84.toInt())
        tv.setTypeface(null, Typeface.BOLD)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(18)
        lp.bottomMargin = dp(6)
        tv.layoutParams = lp
        binding.settingsContainer.addView(tv)
    }

    private fun addNote(text: String) {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 12f
        tv.setTextColor(0xFF9FB3A6.toInt())
        tv.setLineSpacing(dp(2).toFloat(), 1f)
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(4)
        lp.bottomMargin = dp(8)
        tv.layoutParams = lp
        binding.settingsContainer.addView(tv)
    }

    private fun addSwitch(
        title: String,
        subtitle: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
        enabled: Boolean = true
    ) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(12), dp(10), dp(10), dp(10))
        row.background = rowBackground()
        row.alpha = if (enabled) 1f else 0.5f
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(6)
        row.layoutParams = lp

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        texts.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val tvTitle = TextView(this)
        tvTitle.text = title
        tvTitle.textSize = 15f
        tvTitle.setTextColor(0xFFE8F2EC.toInt())
        texts.addView(tvTitle)
        row.addView(texts)

        val sw = MaterialSwitch(this)
        sw.isChecked = checked
        sw.isEnabled = enabled
        sw.setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        row.addView(sw)
        row.setOnClickListener { if (enabled) sw.toggle() }
        binding.settingsContainer.addView(row)
    }

    private fun addClick(
        title: String,
        subtitle: String,
        valueView: TextView?,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(12), dp(10), dp(12), dp(10))
        row.background = rowBackground()
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(6)
        row.layoutParams = lp

        val texts = LinearLayout(this)
        texts.orientation = LinearLayout.VERTICAL
        texts.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val tvTitle = TextView(this)
        tvTitle.text = title
        tvTitle.textSize = 15f
        tvTitle.setTextColor(0xFFE8F2EC.toInt())
        texts.addView(tvTitle)
        row.addView(texts)

        if (valueView != null) {
            valueView.setTextColor(0xFF3CDC84.toInt())
            valueView.setPadding(dp(8), 0, dp(4), 0)
            row.addView(valueView)
        }
        val arrow = TextView(this)
        arrow.text = "›"
        arrow.textSize = 22f
        arrow.setTextColor(0xFF6E8577.toInt())
        arrow.setPadding(dp(4), 0, 0, 0)
        row.addView(arrow)
        row.setOnClickListener { onClick() }
        binding.settingsContainer.addView(row)
    }

    private fun addSeek(
        title: String,
        subtitle: String,
        progress: Int,
        max: Int,
        unit: String = "%",
        onChanged: (Int) -> Unit
    ) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.VERTICAL
        row.setPadding(dp(12), dp(10), dp(12), dp(6))
        row.background = rowBackground()
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = dp(6)
        row.layoutParams = lp

        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val tvTitle = TextView(this)
        tvTitle.text = title
        tvTitle.textSize = 15f
        tvTitle.setTextColor(0xFFE8F2EC.toInt())
        tvTitle.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        head.addView(tvTitle)
        val tvValue = TextView(this)
        tvValue.text = "$progress$unit"
        tvValue.textSize = 13f
        tvValue.setTextColor(0xFF3CDC84.toInt())
        head.addView(tvValue)
        row.addView(head)

        val seek = SeekBar(this)
        seek.max = max
        seek.progress = progress
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                tvValue.text = "$p$unit"
                if (fromUser) onChanged(p)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        row.addView(seek)
        binding.settingsContainer.addView(row)
    }
}
