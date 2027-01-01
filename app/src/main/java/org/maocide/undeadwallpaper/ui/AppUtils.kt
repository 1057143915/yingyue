// SPDX-License-Identifier: GPL-3.0-only
package org.maocide.undeadwallpaper.ui

import android.app.Activity
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale

object AppUtils {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun toast(context: Context, text: String) {
        try {
            Toast.makeText(context.applicationContext, text, Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000L
        val h = totalSeconds / 3600L
        val m = (totalSeconds % 3600L) / 60L
        val s = totalSeconds % 60L
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.ROOT, "%02d:%02d", m, s)
    }

    /** Accepts "1:23", "1:02:03" or plain seconds ("83", "83.5"). Returns ms or null. */
    fun parseTimeToMs(input: String): Long? {
        val s = input.trim()
        if (s.isEmpty()) return null
        return try {
            if (s.contains(":")) {
                val parts = s.split(":")
                if (parts.size > 3) return null
                var total = 0.0
                for (p in parts) {
                    val v = p.trim().toDoubleOrNull() ?: return null
                    if (v < 0) return null
                    total = total * 60.0 + v
                }
                (total * 1000.0).toLong()
            } else {
                val sec = s.toDoubleOrNull() ?: return null
                if (sec < 0) null else (sec * 1000.0).toLong()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun copyText(context: Context, label: String, text: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (_: Throwable) {
        }
    }

    /** Tries MiXplorer (Silver / regular / beta) first. Returns true when launched. */
    fun openInMiXplorer(context: Context, path: String): Boolean {
        val file = File(path)
        val dir = if (file.isDirectory) file.absolutePath else (file.parent ?: return false)
        val uri = Uri.parse("content://mixplorer.com" + dir)
        val candidates = listOf(
            "com.mixplorer.silver" to "com.mixplorer.activities.BrowseActivity",
            "com.mixplorer" to "com.mixplorer.activities.BrowseActivity",
            "com.mixplorer.beta" to "com.mixplorer.activities.BrowseActivity",
            "com.mixplorer.silver" to "com.mixplorer.activities.BrokenActivity",
            "com.mixplorer" to "com.mixplorer.activities.BrokenActivity"
        )
        for ((pkg, cls) in candidates) {
            try {
                val i = Intent().setClassName(pkg, cls).setData(uri)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(i)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    /** Try MiXplorer, then system DocumentsUI; returns true if some file manager opened. */
    fun openInFileManager(context: Context, path: String): Boolean {
        if (openInMiXplorer(context, path)) return true
        return try {
            val file = File(path)
            val dir = if (file.isDirectory) file else file.parentFile ?: return false
            val extRoot = Environment.getExternalStorageDirectory().absolutePath
            val abs = dir.absolutePath
            if (abs.startsWith(extRoot)) {
                val rel = abs.substring(extRoot.length).trimStart('/')
                val docId = "primary:" + rel
                val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", docId)
                val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.document/directory")
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivity(i)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun isAllFilesGranted(context: Context): Boolean {
        return try {
            Environment.isExternalStorageManager()
        } catch (_: Throwable) {
            true
        }
    }

    fun openAllFilesSettings(activity: Activity) {
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(intent)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Throwable) {
                toast(activity, "打不开权限设置，请到 系统设置 > 应用 > 影跃 > 所有文件访问")
            }
        }
    }

    fun hasUsageAccess(context: Context): Boolean {
        return try {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    fun openUsageAccessSettings(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        } catch (_: Throwable) {
            toast(activity, "打不开「使用情况访问」设置")
        }
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Throwable) {
            false
        }
    }

    @Suppress("BatteryLife")
    fun requestIgnoreBatteryOptimizations(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(i)
        } catch (_: Throwable) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
                toast(activity, "请到 系统设置 > 省电 里把本应用设为「无限制」")
            }
        }
    }

    fun canDrawOverlays(context: Context): Boolean {
        return try {
            Settings.canDrawOverlays(context)
        } catch (_: Throwable) {
            false
        }
    }

    fun openOverlaySettings(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            i.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(i)
        } catch (_: Throwable) {
            toast(activity, "请到 系统设置 > 应用 > 影跃 > 显示在其他应用上层 开启")
        }
    }

    fun openAppDetails(activity: Activity) {
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            i.data = Uri.parse("package:${activity.packageName}")
            activity.startActivity(i)
        } catch (_: Throwable) {
        }
    }

    /** Small rounded chip used for folder filters. */
    fun makeChip(context: Context, text: String, selected: Boolean): TextView {
        val tv = TextView(context)
        tv.text = text
        tv.textSize = 11f
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(context, 9), dp(context, 5), dp(context, 9), dp(context, 5))
        tv.setTextColor(if (selected) 0xFF0A0F0C.toInt() else 0xFFDDEBE1.toInt())
        val bg = GradientDrawable()
        bg.cornerRadius = dp(context, 12).toFloat()
        bg.setColor(if (selected) 0xFF3CDC84.toInt() else 0xFF1B2620.toInt())
        if (!selected) bg.setStroke(dp(context, 1), 0xFF2C3B33.toInt())
        tv.background = bg
        val lp = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, dp(context, 6), 0)
        tv.layoutParams = lp
        tv.isClickable = true
        tv.isFocusable = true
        return tv
    }
}
