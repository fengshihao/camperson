package com.camperson.recorder.record

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.camperson.recorder.R
import com.camperson.recorder.settings.RecResolution
import com.camperson.recorder.settings.SettingsStore
import java.io.File
import java.nio.ByteBuffer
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
    private var display: VirtualDisplay?,   // 服务持有、跨段复用的共享虚拟屏
    private val micEnabled: Boolean,
    private val onStopped: (Uri?) -> Unit,
) {
    companion object {
        private const val TAG = "RecordingController"
        private const val LUMA_BLACK = 20                 // 平均亮度低于此视为黑帧
        private const val HEAD_SCAN_US = 1_500_000L       // 首尾各扫描 1.5s

        /**
         * 投屏会话只创建一次、跨段复用的虚拟屏。
         * 关键:Android 14+ 的投屏是单次会话——虚拟屏一旦 release,系统立刻 stop 整个
         * MediaProjection,凭据作废(荣耀机上已实测)。因此分段录制时绝不 release 虚拟屏,
         * 只在 start()/stop() 里绑定/解绑 surface。
         */
        fun sessionSpec(context: Context): Triple<Int, Int, Int> {
            val metrics = screenMetrics(context)
            val (w, h) = targetVideoSize(metrics)
            return Triple(w, h, metrics.densityDpi.coerceAtLeast(160))
        }

        /**
         * 虚拟屏必须带着有效编码 Surface 创建。先建空 Surface 再 setSurface,
         * 部分机型(含荣耀)镜像不会真正启动,成片整段黑屏。
         */
        fun createDisplay(
            projection: MediaProjection,
            surface: Surface,
            width: Int,
            height: Int,
            dpi: Int,
        ): VirtualDisplay {
            return projection.createVirtualDisplay(
                "camperson-recorder", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, null
            ) ?: error("无法创建录屏虚拟屏")
        }

        private fun screenMetrics(context: Context): DisplayMetrics {
            val wm = context.getSystemService(WindowManager::class.java)
            val metrics = DisplayMetrics()
            if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.maximumWindowMetrics.bounds
                metrics.widthPixels = b.width(); metrics.heightPixels = b.height()
                metrics.densityDpi = context.resources.displayMetrics.densityDpi
            } else {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
            }
            if (metrics.densityDpi <= 0) metrics.densityDpi = context.resources.displayMetrics.densityDpi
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
            // H.264 常见要求 16 对齐;只做偶数在部分编码器上会出黑帧或直接失败
            return (w / 16 * 16).coerceAtLeast(16) to (h / 16 * 16).coerceAtLeast(16)
        }
    }

    private val recorder: MediaRecorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
    private var savedUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var stopped = false
    var videoW: Int = 0; private set
    var videoH: Int = 0; private set
    var densityDpi: Int = 160; private set
    val recorderSurface: Surface get() = recorder.surface

    fun attachDisplay(d: VirtualDisplay) { display = d }

    /** 配置编码器并 prepare,之后才能拿到可用 Surface 去创建/绑定虚拟屏。 */
    fun prepare(sessionW: Int = 0, sessionH: Int = 0, sessionDpi: Int = 0): Boolean {
        android.util.Log.d(TAG, "recording prepare() begin")
        try {
            val spec = sessionSpec(context)
            videoW = if (sessionW > 0) sessionW else spec.first
            videoH = if (sessionH > 0) sessionH else spec.second
            densityDpi = if (sessionDpi > 0) sessionDpi else spec.third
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
                outputPfd = contentResolver().openFileDescriptor(uri, "rw")
                outputPfd?.let { recorder.setOutputFile(it.fileDescriptor) }
                    ?: error("无法打开录像文件")
            } ?: recorder.setOutputFile(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.resolve("fallback.mp4")?.absolutePath ?: "/dev/null"
            )
            recorder.prepare()
            recorder.setOnErrorListener { _, _, _ -> stop() }
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) stop()
            }
            android.util.Log.d(TAG, "recorder prepared, video=${videoW}x$videoH mic=$micEnabled")
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "prepare failed", t)
            com.camperson.recorder.FileLog.append(context, "recording prepare failed: $t")
            cleanupFailed()
            return false
        }
    }

    fun begin(): Boolean {
        return try {
            val vd = display ?: error("虚拟屏尚未创建")
            vd.setSurface(recorder.surface)
            recorder.start()
            android.util.Log.d(TAG, "recorder.start() ok, video=${videoW}x$videoH mic=$micEnabled")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            com.camperson.recorder.FileLog.append(context, "recording start failed: $t")
            cleanupFailed()
            false
        }
    }

    fun start(): Boolean = prepare() && begin()

    fun pause(): Boolean = runCatching { recorder.pause(); true }.getOrElse { false }
    fun resume(): Boolean = runCatching { recorder.resume(); true }.getOrElse { false }

    fun stop() {
        if (stopped) return
        stopped = true
        runCatching { recorder.stop() }
            .onFailure { Log.w(TAG, "stop failed", it); savedUri?.let { u -> runCatching { contentResolver().delete(u, null, null) } }; savedUri = null }
        runCatching { display?.setSurface(null) }   // 解绑但保留虚拟屏:投屏会话不回收,可开下一段
        recorder.release()
        runCatching { outputPfd?.close() }
        outputPfd = null
        val uri = savedUri
        if (uri == null) { onStopped(null); return }
        Thread {
            // 息屏自动暂停前屏幕已开始变黑(尾部几帧黑),虚拟屏(重)绑定后镜像要几帧才出画面(开头几帧黑)。
            // 保存时解码首尾片段,把黑帧裁掉;裁剪成功给用户一个可见反馈。
            runCatching { trimBlackEnds(uri) }
                .onSuccess { msg ->
                    com.camperson.recorder.FileLog.append(context, "trim result: ${msg ?: "无需裁剪"}")
                    msg?.let {
                        android.os.Handler(context.mainLooper).post {
                            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .onFailure {
                    Log.w(TAG, "trim skipped", it)
                    com.camperson.recorder.FileLog.append(context, "trim failed: $it")
                }
            finalizeMediaStoreEntry()
            android.os.Handler(context.mainLooper).post { onStopped(uri) }
        }.start()
    }

    private fun cleanupFailed() {
        runCatching { recorder.release() }
        runCatching { display?.setSurface(null) }
        runCatching { outputPfd?.close() }
        outputPfd = null
        savedUri?.let { runCatching { contentResolver().delete(it, null, null) } }
        savedUri = null
    }

    // ---------------- 首尾黑帧裁剪 ----------------
    // 尾部:按电源键到屏幕真正熄灭有个过渡,镜像先变黑、ACTION_SCREEN_OFF 后到,自动暂停前的几帧黑帧已入文件。
    // 开头:虚拟屏(重)绑定后镜像要几帧才出画面,头几帧是黑的。
    // 保存时解码首尾片段,找黑帧(平均亮度 < 阈值);尾部裁到最后一个非黑帧,
    // 开头只能从关键帧起切(不到关键帧则放弃,免得破坏解码)。失败一律保留原文件。

    /** 返回裁剪提示(有裁剪才提示);null = 没有可裁的黑帧。 */
    private fun trimBlackEnds(uri: Uri): String? {
        contentResolver().openFileDescriptor(uri, "rw")?.use { pfd ->
            if (pfd.statSize <= 0) return null
            val ex = MediaExtractor()
            try {
                ex.setDataSource(pfd.fileDescriptor, 0, pfd.statSize)
                var videoTrack = -1
                var audioTrack = -1
                var vFormat: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    when (f.getString(MediaFormat.KEY_MIME)?.substringBefore('/')) {
                        "video" -> if (videoTrack < 0) { videoTrack = i; vFormat = f }
                        "audio" -> if (audioTrack < 0) audioTrack = i
                    }
                }
                val format = vFormat ?: return null
                if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                if (durationUs < 1_000_000L) return null

                // 开头扫描
                val headFrames = decodeLumaTimeline(ex, videoTrack, format, 0L, HEAD_SCAN_US)
                var headCutUs = -1L
                if (headFrames.size >= 3) {
                    val firstLitIdx = headFrames.indexOfFirst { it.second >= LUMA_BLACK }
                    if (firstLitIdx >= 2) {   // 开头连续 ≥2 帧黑
                        val firstLitUs = headFrames[firstLitIdx].first
                        // 切口必须是关键帧(解码器输出不带同步标志,从容器直接扫):
                        // 找 firstLit 之后第一个关键帧,代价超 1.5s 就放弃
                        val sync = syncFramePts(ex, videoTrack, firstLitUs, firstLitUs + 1_500_000L).firstOrNull()
                        if (sync != null) headCutUs = sync
                    }
                }

                // 结尾扫描
                val tailFromUs = (durationUs - HEAD_SCAN_US).coerceAtLeast(0)
                val tailFrames = decodeLumaTimeline(ex, videoTrack, format, tailFromUs, Long.MAX_VALUE)
                var tailCutUs = -1L
                if (tailFrames.size >= 4) {
                    var run = 0
                    while (run < tailFrames.size && tailFrames[tailFrames.size - 1 - run].second < LUMA_BLACK) run++
                    if (run in 2 until tailFrames.size) {
                        tailCutUs = tailFrames[tailFrames.size - 1 - run].first   // 最后一个非黑帧
                    }
                }
                if (headCutUs < 0 && tailCutUs < 0) return null
                Log.d(TAG, "trim: head=$headCutUs tail=$tailCutUs duration=$durationUs")

                // 重封装 [headCutUs, tailCutUs],音视频同步截断,PTS 平移对齐
                val startUs = if (headCutUs > 0) headCutUs else 0L
                val tmp = File(context.cacheDir, "trim_${System.currentTimeMillis()}.mp4")
                try {
                    ex.unselectTrack(videoTrack); ex.selectTrack(videoTrack)
                    if (audioTrack >= 0) { ex.unselectTrack(audioTrack); ex.selectTrack(audioTrack) }
                    ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val vIdx = muxer.addTrack(format)
                        val aIdx = if (audioTrack >= 0) muxer.addTrack(ex.getTrackFormat(audioTrack)) else -1
                        muxer.start()
                        val buffer = ByteBuffer.allocateDirect(4 * 1024 * 1024)
                        val info = MediaCodec.BufferInfo()
                        var basePts = -1L
                        while (true) {
                            buffer.clear()
                            val size = ex.readSampleData(buffer, 0)
                            if (size < 0) break
                            val pts = ex.sampleTime
                            if (pts < 0 || (tailCutUs > 0 && pts > tailCutUs)) break
                            val src = ex.getSampleTrackIndex()
                            if (src != videoTrack && src != audioTrack || pts < startUs) { ex.advance(); continue }
                            if (basePts < 0) basePts = pts
                            val sync = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            info.set(0, size, pts - basePts, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            muxer.writeSampleData(if (src == videoTrack) vIdx else aIdx, buffer, info)
                            ex.advance()
                        }
                        muxer.stop()
                    } finally {
                        muxer.release()
                    }
                    // 用裁剪后的内容覆盖原文件
                    contentResolver().openOutputStream(uri, "wt")?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    } ?: return null
                } finally {
                    tmp.delete()
                }
                return when {
                    headCutUs > 0 && tailCutUs > 0 -> "已自动裁剪首尾黑帧"
                    headCutUs > 0 -> "已自动裁剪开头黑帧"
                    else -> "已自动裁剪结尾黑帧"
                }
            } finally {
                ex.release()
            }
        }
        return null
    }

    /** 扫描 [fromUs, toUs] 内的关键帧 PTS(纯元数据,不解码)。 */
    private fun syncFramePts(ex: MediaExtractor, track: Int, fromUs: Long, toUs: Long): List<Long> {
        ex.unselectTrack(track)
        ex.selectTrack(track)
        ex.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val out = mutableListOf<Long>()
        val probe = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        while (true) {
            probe.clear()
            val size = ex.readSampleData(probe, 0)
            if (size < 0) break
            val pts = ex.sampleTime
            if (pts > toUs) break
            if (pts >= fromUs && ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) out += pts
            ex.advance()
        }
        return out
    }

    /** 解码 [fromUs, toUs] 的视频帧,返回 (pts, 平均亮度) 列表。 */
    private fun decodeLumaTimeline(ex: MediaExtractor, track: Int, format: MediaFormat, fromUs: Long, toUs: Long): List<Pair<Long, Int>> {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return emptyList()
        ex.unselectTrack(track)
        ex.selectTrack(track)
        ex.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val codec = MediaCodec.createDecoderByType(mime)
        val out = mutableListOf<Pair<Long, Int>>()
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var spins = 0
            while (!outputDone && spins < 600) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx) ?: error("no input buffer")
                        buf.clear()
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0 || ex.sampleTime > toUs) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    codec.getOutputImage(outIdx)?.let { out += info.presentationTimeUs to avgLuma(it) }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
                spins++
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        return out
    }

    /** Y 平面隔行抽样的平均亮度(0-255)。纯黑帧 <12,正常内容普遍 >20。 */
    private fun avgLuma(img: android.media.Image): Int {
        val p = img.planes[0]
        val buf = p.buffer
        val rowStride = p.rowStride
        val pixStride = p.pixelStride
        var sum = 0L
        var n = 0
        var y = 0
        while (y < img.height) {
            var x = 0
            while (x < img.width) {
                val idx = y * rowStride + x * pixStride
                if (idx < buf.capacity()) { sum += buf.get(idx).toInt() and 0xFF; n++ }
                x += 16
            }
            y += 16
        }
        img.close()
        return if (n == 0) 0 else (sum / n).toInt()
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
