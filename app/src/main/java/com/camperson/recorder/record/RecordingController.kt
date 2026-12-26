package com.camperson.recorder.record

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.camperson.recorder.R
import com.camperson.recorder.settings.RecResolution
import com.camperson.recorder.settings.SettingsStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MediaProjection 录屏。浮窗是画在屏幕上的系统窗口,会自然被镜像捕获,
 * 因此“屏幕 + 摄像头浮窗”合成在系统层完成,零额外开销。
 * 视频经 MediaStore 写入「电影/浮窗教学录屏」目录。
 */
class RecordingController(
    private val context: Context,
    private val projection: MediaProjection,
    private val micEnabled: Boolean,
    private val onStopped: (Uri?) -> Unit,
) {
    companion object { private const val TAG = "RecordingController" }

    private val recorder: MediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
    private var virtualDisplay: VirtualDisplay? = null
    private var savedUri: Uri? = null
    private var stopped = false

    fun start(): Boolean {
        android.util.Log.d(TAG, "recording start() begin")
        try {
            val metrics = screenMetrics()
            val (videoW, videoH) = targetVideoSize(metrics)
            savedUri = createMediaStoreEntry()

            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            if (micEnabled && hasMicPermission()) recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (micEnabled && hasMicPermission()) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(128_000)
                recorder.setAudioSamplingRate(44_100)
                recorder.setAudioChannels(2)
            }
            recorder.setVideoEncodingBitRate(SettingsStore.bitrateMbps.value * 1_000_000)
            recorder.setVideoFrameRate(SettingsStore.fps.value)
            recorder.setVideoSize(videoW, videoH)
            savedUri?.let { uri ->
                contentResolver().openFileDescriptor(uri, "rw")?.let { recorder.setOutputFile(it.fileDescriptor) }
            } ?: recorder.setOutputFile(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.resolve("fallback.mp4")?.absolutePath ?: "/dev/null"
            )
            recorder.prepare()
            recorder.setOnErrorListener { _, _, _ -> stop() }
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) stop()
            }

            virtualDisplay = projection.createVirtualDisplay(
                "camperson-recorder", videoW, videoH, metrics.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.surface, null, null
            )
            recorder.start()
            android.util.Log.d(TAG, "recorder.start() ok, video=${videoW}x$videoH mic=$micEnabled")
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            cleanupFailed()
            return false
        }
    }

    fun pause(): Boolean = runCatching { recorder.pause(); true }.getOrElse { false }
    fun resume(): Boolean = runCatching { recorder.resume(); true }.getOrElse { false }

    fun stop() {
        if (stopped) return
        stopped = true
        runCatching { recorder.stop() }
            .onFailure { Log.w(TAG, "stop failed", it); savedUri?.let { u -> runCatching { contentResolver().delete(u, null, null) } }; savedUri = null }
        runCatching { virtualDisplay?.release() }
        finalizeMediaStoreEntry()
        recorder.release()
        onStopped(savedUri)
    }

    fun releaseProjection() = runCatching { projection.stop() }

    private fun cleanupFailed() {
        runCatching { recorder.release() }
        runCatching { virtualDisplay?.release() }
        savedUri?.let { runCatching { contentResolver().delete(it, null, null) } }
        savedUri = null
    }

    // ---------------- 屏幕尺寸与目标分辨率 ----------------

    private fun screenMetrics(): DisplayMetrics {
        val wm = context.getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            metrics.widthPixels = b.width(); metrics.heightPixels = b.height()
            metrics.densityDpi = context.resources.configuration.densityDpi
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
        }
        return metrics
    }

    private fun targetVideoSize(m: DisplayMetrics): Pair<Int, Int> {
        var w = m.widthPixels; var h = m.heightPixels
        val target = when (SettingsStore.resolution.value) {
            RecResolution.ORIGINAL -> 0
            RecResolution.FHD_1080 -> 1080
            RecResolution.HD_720 -> 720
        }
        if (target > 0) {
            val shortSide = minOf(w, h)
            if (shortSide > target) {
                val f = target.toFloat() / shortSide
                w = (w * f).toInt(); h = (h * f).toInt()
            }
        }
        return (w / 2 * 2) to (h / 2 * 2)  // 编码器要求偶数
    }

    // ---------------- MediaStore ----------------

    private fun contentResolver() = context.contentResolver

    private fun createMediaStoreEntry(): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null  // 旧版本走 app 私有目录
        val name = "教学录制_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + context.getString(R.string.record_folder))
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return runCatching {
            contentResolver().insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        }.getOrNull()
    }

    private fun finalizeMediaStoreEntry() {
        val uri = savedUri ?: return
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { contentResolver().update(uri, values, null, null) }
        }
    }

    private fun hasMicPermission(): Boolean =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
}
