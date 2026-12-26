package com.camperson.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.camperson.recorder.overlay.OverlayController
import com.camperson.recorder.record.RecordingController
import com.camperson.recorder.settings.RecState
import com.camperson.recorder.settings.SettingsStore
import kotlinx.coroutines.launch

/**
 * 单一前台服务同时承载「摄像头浮窗」与「录屏」两个能力,
 * 通知栏合并为一个入口:显示录制时长、暂停/继续、停止、锁定/解锁浮窗。
 */
class CaptureService : LifecycleService() {

    companion object {
        private const val TAG = "Camperson"

        const val ACTION_START_OVERLAY = "com.camperson.recorder.START_OVERLAY"
        const val ACTION_START_RECORDING = "com.camperson.recorder.START_RECORDING"
        const val ACTION_STOP_OVERLAY = "com.camperson.recorder.STOP_OVERLAY"
        const val ACTION_STOP_RECORDING = "com.camperson.recorder.STOP_RECORDING"
        const val ACTION_TOGGLE_PAUSE = "com.camperson.recorder.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_LOCK = "com.camperson.recorder.TOGGLE_LOCK"
        const val ACTION_OVERLAY_VIEW_REMOVED = "com.camperson.recorder.OVERLAY_VIEW_REMOVED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION = "projection_data"
        const val EXTRA_WITH_OVERLAY = "with_overlay"
        const val EXTRA_MIC = "mic"

        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 1001

        fun startOverlay(context: android.content.Context) =
            context.startForegroundService(Intent(context, CaptureService::class.java).setAction(ACTION_START_OVERLAY))

        fun startRecording(context: android.content.Context, resultCode: Int, data: Intent, withOverlay: Boolean, mic: Boolean) =
            context.startForegroundService(
                Intent(context, CaptureService::class.java)
                    .setAction(ACTION_START_RECORDING)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_PROJECTION, data)
                    .putExtra(EXTRA_WITH_OVERLAY, withOverlay)
                    .putExtra(EXTRA_MIC, mic)
            )

        fun send(context: android.content.Context, action: String) =
            context.startService(Intent(context, CaptureService::class.java).setAction(action))
    }

    private var projection: MediaProjection? = null
    private var recorderCtl: RecordingController? = null
    private var overlayCtl: OverlayController? = null

    override fun onCreate() {
        super.onCreate()
        android.util.Log.d(TAG, "service onCreate")
        createChannel()
        // 服务一启动必须立刻进前台;部分 ROM 对 camera 类型校验极严,失败绝不能崩进程
        try {
            startForegroundInternal()
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "startForeground rejected in onCreate", t)
            toastSafely("服务启动被系统拒绝,请从应用内重试:${t.message}")
            stopSelf()
            return
        }
        observeState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        android.util.Log.d(TAG, "onStartCommand action=${intent?.action} startId=$startId")
        if (intent == null) {
            // 系统在后台重启服务(NOT_STICKY 下无任务可恢复);
            // 后台进程起 camera 类型 FGS 必被拒,直接退出
            android.util.Log.d(TAG, "null intent restart, stopSelf")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            when (intent.action) {
                ACTION_START_OVERLAY -> startOverlayIfPossible()
                ACTION_START_RECORDING -> startRecordingInternal(intent)
                ACTION_STOP_OVERLAY -> { android.util.Log.d(TAG, "ACTION_STOP_OVERLAY"); removeOverlay() }
                ACTION_STOP_RECORDING -> { android.util.Log.d(TAG, "ACTION_STOP_RECORDING"); stopRecording() }
                ACTION_TOGGLE_PAUSE -> togglePause()
                ACTION_TOGGLE_LOCK -> SettingsStore.setLocked(!SettingsStore.locked.value)
                ACTION_OVERLAY_VIEW_REMOVED -> { /* 浮窗视图已被移除,状态已同步 */ }
            }
            startForegroundInternal()
            if (SettingsStore.overlayActive.value == false && SettingsStore.recState.value == RecState.IDLE && projection == null) {
                android.util.Log.d(TAG, "nothing active, stopSelf")
                stopSelf()
            }
        } catch (t: Throwable) {
            // 任何启动失败(权限被 ROM 收紧、授权凭据失效等)都降级为退出服务,不崩应用
            android.util.Log.e(TAG, "handle command failed", t)
            toastSafely("启动失败,请重试:${t.message}")
            if (SettingsStore.recState.value == RecState.IDLE) stopSelf()  // onDestroy 会清理浮窗
        }
        return START_NOT_STICKY
    }

    private fun toastSafely(msg: String) = runCatching {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
    }

    // ---------------- 浮窗 ----------------

    private fun startOverlayIfPossible() {
        if (overlayCtl != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            android.widget.Toast.makeText(this, "请先授予「显示在其他应用上层」权限", android.widget.Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        overlayCtl = OverlayController(this, getSystemService(WINDOW_SERVICE) as android.view.WindowManager) {
            lifecycleScope.launch { removeOverlayInternal() }
        }
    }

    private fun removeOverlay() {
        overlayCtl?.destroy()
        removeOverlayInternal()
    }

    private fun removeOverlayInternal() {
        overlayCtl = null
        SettingsStore.setOverlayActive(false)
        if (SettingsStore.recState.value == RecState.IDLE) stopSelf() else startForegroundInternal()
    }

    // ---------------- 录制 ----------------

    private fun startRecordingInternal(intent: Intent) {
        if (recorderCtl != null) return
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
        val data = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION)
        if (resultCode == Int.MIN_VALUE || data == null) {
            android.widget.Toast.makeText(this, "录屏授权失效,请重新开始", android.widget.Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        if (intent.getBooleanExtra(EXTRA_WITH_OVERLAY, false)) startOverlayIfPossible()
        val mic = intent.getBooleanExtra(EXTRA_MIC, true)

        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14+ 要求 getMediaProjection 之前,前台服务已带 mediaProjection 类型。
        // 此时 projection 还没拿到,必须显式声明(授权弹窗已在 Activity 完成,系统校验的是同意凭据)。
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val extraTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (mic && micOk) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        startForegroundInternal(extraTypes)
        val mp = try { mpManager.getMediaProjection(resultCode, data) } catch (t: Throwable) {
            android.util.Log.e(TAG, "getMediaProjection failed", t)
            android.widget.Toast.makeText(this, "获取录屏权限失败:${t.message}", android.widget.Toast.LENGTH_LONG).show()
            if (overlayCtl == null) stopSelf()   // 保留浮窗,用户可回主界面重试
            return
        }
        android.util.Log.d(TAG, "getMediaProjection ok")
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { lifecycleScope.launch { stopRecording() } }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
        projection = mp

        val ctl = RecordingController(this, mp, mic) { SettingsStore.setRecState(RecState.IDLE) }
        if (ctl.start()) {
            recorderCtl = ctl
            SettingsStore.setRecState(RecState.RECORDING)
            android.util.Log.d(TAG, "recording started ok")
            if (!mic) android.widget.Toast.makeText(this, "未授权麦克风,本次录制无声", android.widget.Toast.LENGTH_SHORT).show()
        } else {
            android.util.Log.e(TAG, "recording start failed")
            android.widget.Toast.makeText(this, "录制启动失败", android.widget.Toast.LENGTH_LONG).show()
            SettingsStore.setRecState(RecState.IDLE)
            mp.stop()
        }
        startForegroundInternal()
    }

    private fun togglePause() {
        val ctl = recorderCtl ?: return
        if (SettingsStore.recState.value == RecState.RECORDING) {
            if (ctl.pause()) SettingsStore.setRecState(RecState.PAUSED)
        } else if (SettingsStore.recState.value == RecState.PAUSED) {
            if (ctl.resume()) SettingsStore.setRecState(RecState.RECORDING)
        }
    }

    private fun stopRecording() {
        android.util.Log.d(TAG, "stopRecording called", Throwable("trace"))
        recorderCtl?.stop()
        recorderCtl = null
        runCatching { projection?.stop() }
        projection = null
        SettingsStore.setRecState(RecState.IDLE)
        if (!SettingsStore.overlayActive.value) stopSelf() else startForegroundInternal()
    }

    // ---------------- 前台 + 通知 ----------------

    private fun foregroundTypes(): Int {
        val camOk = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        var types = 0
        if ((SettingsStore.overlayActive.value || overlayCtl != null) && camOk) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (recorderCtl != null || projection != null) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (recorderCtl != null && SettingsStore.micEnabled.value && micOk) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (types == 0) types = if (camOk) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return types
    }

    private fun startForegroundInternal(extraTypes: Int = 0) {
        val notif = buildNotification()
        ServiceCompat.startForeground(this, NOTIF_ID, notif, foregroundTypes() or extraTypes)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rec = SettingsStore.recState.value != RecState.IDLE
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)

        if (rec) {
            b.setContentTitle(if (SettingsStore.recState.value == RecState.PAUSED) "录制已暂停" else "正在录制屏幕")
            b.setContentText("点击打开控制面板")
            b.addAction(0, if (SettingsStore.recState.value == RecState.PAUSED) "继续" else "暂停",
                actionIntent(ACTION_TOGGLE_PAUSE))
        } else {
            b.setContentTitle("浮窗摄像头运行中")
            b.setContentText("在应用内开始录制,或点击关闭浮窗")
            b.addAction(0, "关闭浮窗", actionIntent(ACTION_STOP_OVERLAY))
        }
        b.addAction(0, if (SettingsStore.locked.value) "解锁浮窗" else "锁定浮窗", actionIntent(ACTION_TOGGLE_LOCK))
        if (rec) b.addAction(0, "停止", actionIntent(ACTION_STOP_RECORDING))
        return b.build()
    }

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getService(this, action.hashCode(), Intent(this, CaptureService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun observeState() {
        val refresh = {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
            Unit
        }
        lifecycleScope.launch { kotlinx.coroutines.flow.combine(
            SettingsStore.recState, SettingsStore.locked, SettingsStore.overlayActive
        ) { _, _, _ -> Unit }.collect { refresh() } }
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "录制控制", NotificationManager.IMPORTANCE_LOW)
        ch.description = "录制状态与停止/暂停控制"
        ch.setShowBadge(false)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    override fun onDestroy() {
        android.util.Log.w(TAG, "service onDestroy", Throwable("trace"))
        overlayCtl?.destroy()
        overlayCtl = null
        recorderCtl?.stop()
        recorderCtl = null
        runCatching { projection?.stop() }
        projection = null
        SettingsStore.setOverlayActive(false)
        SettingsStore.setRecState(RecState.IDLE)
        super.onDestroy()
    }
}
