package com.jiche.carwith.screen

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings

/** 应用内下载更新包，再交给系统安装器。 */
object UpdateDownloader {
    private const val MIME = "application/vnd.android.package-archive"
    private const val DIR = "updates"

    data class Progress(val state: Int, val done: Long, val total: Long) {
        val fraction: Float
            get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    }

    fun fileName(version: String): String =
        "MotoScreen-${version.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk"

    fun start(context: Context, url: String, version: String): Long? {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return null
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("机车投屏 $version")
            .setDescription("正在下载更新")
            .setMimeType(MIME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(
                context,
                Environment.DIRECTORY_DOWNLOADS,
                "$DIR/${fileName(version)}",
            )
            .setAllowedOverRoaming(false)
        return runCatching { manager.enqueue(request) }.getOrNull()
    }

    fun progress(context: Context, id: Long): Progress? {
        val manager = context.getSystemService(DownloadManager::class.java) ?: return null
        val cursor = runCatching {
            manager.query(DownloadManager.Query().setFilterById(id))
        }.getOrNull() ?: return null
        cursor.use {
            if (!it.moveToFirst()) return null
            return Progress(
                state = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                done = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
                total = it.getLong(it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
            )
        }
    }

    fun install(context: Context, id: Long): String? {
        val manager = context.getSystemService(DownloadManager::class.java)
            ?: return "系统下载器不可用"
        val uri = manager.getUriForDownloadedFile(id) ?: return "找不到下载好的安装包"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            null
        } catch (e: Exception) {
            e.message ?: "系统没有可用的安装器"
        }
    }

    fun canInstall(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun openInstallSettings(context: Context) {
        val direct = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(direct)
        } catch (_: Exception) {
            runCatching { context.startActivity(fallback) }
        }
    }
}
