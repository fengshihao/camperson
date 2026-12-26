package com.camperson.recorder.record

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import com.camperson.recorder.R
import java.io.File
import java.util.concurrent.TimeUnit

/** 「电影/浮窗教学录屏」目录下的录像列表 + 分享/删除。 */
object RecordingsRepo {

    data class Item(val uri: Uri, val displayName: String, val meta: String)

    fun folderLabel(context: Context): String = context.getString(R.string.record_path)

    fun displayName(context: Context, uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path ?: return "video").name
        context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "video"
        }
        return uri.lastPathSegment ?: "video"
    }

    var items: List<Item> = emptyList(); private set

    fun refresh(context: Context, done: () -> Unit) {
        Thread {
            items = query(context)
            android.os.Handler(context.mainLooper).post(done)
        }.start()
    }

    private fun query(context: Context): List<Item> {
        val folder = context.getString(R.string.record_folder)
        val out = mutableListOf<Item>()
        if (Build.VERSION.SDK_INT >= 29) {
            val proj = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
            )
            val selection = if (Build.VERSION.SDK_INT >= 29) {
                "(${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?) OR (${MediaStore.Video.Media.OWNER_PACKAGE_NAME}=?)"
            } else {
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            }
            val args = if (Build.VERSION.SDK_INT >= 29) {
                arrayOf("%${Environment.DIRECTORY_MOVIES}/$folder%", context.packageName)
            } else {
                arrayOf("%${Environment.DIRECTORY_MOVIES}/$folder%")
            }
            context.contentResolver.query(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                proj,
                selection,
                args,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext() && out.size < 20) {
                    val id = c.getLong(0)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), id)
                    val duration = c.getLong(2)
                    val size = c.getLong(3)
                    out += Item(uri, c.getString(1) ?: "video",
                        "${formatDuration(duration)} · ${formatSize(size)}")
                }
            }
        } else {
            // API < 29:落在 app 私有目录
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: return out
            dir.listFiles { f -> f.isFile && f.extension == "mp4" }
                ?.sortedByDescending { it.lastModified() }
                ?.take(20)
                ?.forEach { f ->
                    out += Item(Uri.fromFile(f), f.name,
                        "${formatDuration(f.length().let { 0L })} · ${formatSize(f.length())}")
                }
        }
        return out
    }

    /** 用系统播放器打开录像。 */
    fun play(context: Context, uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(grantable(context, uri), "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(view) }
            .onFailure { Toast.makeText(context, "没有可用的视频播放器", Toast.LENGTH_SHORT).show() }
    }

    fun share(context: Context, uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, grantable(context, uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(send, "分享录像")) }
            .onFailure { Toast.makeText(context, "分享失败", Toast.LENGTH_SHORT).show() }
    }

    /** 批量分享(如发到抖音剪辑);系统分享面板中选目标应用。 */
    fun shareMultiple(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (uris.size == 1) return share(context, uris[0])
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "video/mp4"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.map { grantable(context, it) }))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(send, "分享 ${uris.size} 个录像")) }
            .onFailure { Toast.makeText(context, "分享失败", Toast.LENGTH_SHORT).show() }
    }

    /** API<29 录像落在 app 私有目录,是 file:// URI;跨应用访问必须转成 FileProvider content://。 */
    private fun grantable(context: Context, uri: Uri): Uri =
        if (uri.scheme == "file") {
            runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(uri.path ?: return uri))
            }.getOrDefault(uri)
        } else uri

    fun deleteAll(context: Context, uris: List<Uri>, done: () -> Unit) {
        if (uris.isEmpty()) return done()
        Thread {
            val ok = uris.count { u -> runCatching { context.contentResolver.delete(u, null, null) > 0 }.getOrDefault(false) }
            android.os.Handler(context.mainLooper).post {
                if (ok == uris.size) Toast.makeText(context, "已删除 ${ok} 个", Toast.LENGTH_SHORT).show()
                else Toast.makeText(context, "已删除 $ok/${uris.size} 个(其余需系统确认)", Toast.LENGTH_SHORT).show()
                done()
            }
        }.start()
    }

    private fun formatDuration(ms: Long): String =
        String.format("%02d:%02d", TimeUnit.MILLISECONDS.toMinutes(ms), TimeUnit.MILLISECONDS.toSeconds(ms) % 60)

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1 shl 30 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 1 shl 20 -> "%.1f MB".format(bytes / 1e6)
        else -> "%.0f KB".format(bytes / 1e3)
    }
}
