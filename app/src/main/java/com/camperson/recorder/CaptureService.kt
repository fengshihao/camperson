package com.camperson.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.VirtualDisplay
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
        const val ACTION_START_SEGMENT = "com.camperson.recorder.START_SEGMENT"   // ⏺ 复用投屏,开新一段
        const val ACTION_EXIT_ALL = "com.camperson.recorder.EXIT_ALL"            // ✕ 确认后:存盘+关浮窗+退出
        const val ACTION_TOGGLE_PAUSE = "com.camperson.recorder.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_LOCK = "com.camperson.recorder.TOGGLE_LOCK"
        const val ACTION_SHOW_CONTROLS = "com.camperson.recorder.SHOW_CONTROLS"
        const val ACTION_OVERLAY_VIEW_REMOVED = "com.camperson.recorder.OVERLAY_VIEW_REMOVED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION = "projection_data"
        const val EXTRA_WITH_OVERLAY = "with_overlay"
        const val EXTRA_MIC = "mic"
        const val EXTRA_AUTO_START = "auto_start"   // false = 就绪模式:浮窗+投屏就绪,不开录

        const val ACTION_OPEN_SAVED = "com.camperson.recorder.OPEN_SAVED"
        const val EXTRA_PLAY_URI = "play_uri"

        private const val CHANNEL_ID = "capture"
        private const val CHANNEL_SAVED = "saved"
        private const val NOTIF_ID = 1001
        private const val NOTIF_SAVED_ID = 1002

        fun startOverlay(context: android.content.Context) =
            context.startForegroundService(Intent(context, CaptureService::class.java).setAction(ACTION_START_OVERLAY))

        fun startRecording(context: android.content.Context, resultCode: Int, data: Intent, withOverlay: Boolean, mic: Boolean, autoStart: Boolean = true) =
            context.startForegroundService(
                Intent(context, CaptureService::class.java)
                    .setAction(ACTION_START_RECORDING)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_PROJECTION, data)
                    .putExtra(EXTRA_WITH_OVERLAY, withOverlay)
                    .putExtra(EXTRA_MIC, mic)
                    .putExtra(EXTRA_AUTO_START, autoStart)
            )

        fun send(context: android.content.Context, action: String) =
            context.startService(Intent(context, CaptureService::class.java).setAction(action))
    }

    private var projection: MediaProjection? = null
    private var screenDisplay: VirtualDisplay? = null   // 跨段复用的共享虚拟屏(投屏单次会话,绝不中途 release)
    private var recorderCtl: RecordingController? = null
    private var overlayCtl: OverlayController? = null
    private var activeFgsTypes = 0          // 最近一次成功 startForeground 携带的类型集合
    private var cameraTypeBlocked = false   // 本实例内 camera 类型曾被系统拒绝(后台启动限制)
    private var micTypeBlocked = false
    private var micInUse = false            // 本次录制是否实际启用麦克风
    private var sessionW = 0
    private var sessionH = 0
    private var sessionDpi = 0

    /** 息屏自动暂停、回到工作自动续录同一文件;只续「因息屏而暂停」的,手动暂停不受影响。 */
    private var pausedByScreenOff = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF ->
                    if (SettingsStore.recState.value == RecState.RECORDING && recorderCtl?.pause() == true) {
                        pausedByScreenOff = true
                        SettingsStore.setRecState(RecState.PAUSED)
                        android.util.Log.d(TAG, "screen off, auto pause")
                    }
                Intent.ACTION_SCREEN_ON -> if (pausedByScreenOff) {   // 无锁屏设备:亮屏即续
                    val km = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
                    if (!km.isKeyguardLocked) resumeAfterScreenOn()
                }
                Intent.ACTION_USER_PRESENT -> resumeAfterScreenOn()   // 有锁屏设备:解锁后续录
            }
        }
    }

    private fun resumeAfterScreenOn() {
        if (!pausedByScreenOff) return
        pausedByScreenOff = false
        if (SettingsStore.recState.value == RecState.PAUSED && recorderCtl?.resume() == true) {
            SettingsStore.setRecState(RecState.RECORDING)
            android.util.Log.d(TAG, "screen on, auto resume")
        }
    }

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
        val screenFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        screenFilter.addAction(Intent.ACTION_SCREEN_ON)
        screenFilter.addAction(Intent.ACTION_USER_PRESENT)
        registerReceiver(screenStateReceiver, screenFilter)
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
                ACTION_START_OVERLAY -> { resetTypeBlocks(); startOverlayIfPossible() }
                ACTION_START_RECORDING -> { resetTypeBlocks(); startRecordingInternal(intent) }
                ACTION_STOP_OVERLAY -> { android.util.Log.d(TAG, "ACTION_STOP_OVERLAY"); removeOverlay() }
                ACTION_STOP_RECORDING -> { android.util.Log.d(TAG, "ACTION_STOP_RECORDING"); stopSegment() }
                ACTION_START_SEGMENT -> startSegment()
                ACTION_EXIT_ALL -> exitAll()
                ACTION_TOGGLE_PAUSE -> togglePause()
                ACTION_TOGGLE_LOCK -> SettingsStore.setLocked(!SettingsStore.locked.value)
                ACTION_SHOW_CONTROLS -> {
                    SettingsStore.setLocked(false)
                    overlayCtl?.openActions()
                }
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
        FileLog.append(this, "toast: $msg")   // ROM 屏蔽了应用 logcat,失败信息落文件便于排查
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
    }

    // ---------------- 浮窗 ----------------

    /** 用户从应用内主动发起的新一轮启动:解除上一次的降级记录,重新尝试申请 camera/mic 类型。 */
    private fun resetTypeBlocks() {
        cameraTypeBlocked = false
        micTypeBlocked = false
    }

    private fun startOverlayIfPossible() {
        if (overlayCtl != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            android.widget.Toast.makeText(this, "请先授予「显示在其他应用上层」权限", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        SettingsStore.setLocked(false)
        overlayCtl = OverlayController(this, getSystemService(WINDOW_SERVICE) as android.view.WindowManager) {
            lifecycleScope.launch { removeOverlay() }   // 必须走 removeOverlay:destroy() 移除窗口视图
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
        val wantOverlay = intent.getBooleanExtra(EXTRA_WITH_OVERLAY, false)
        val mic = intent.getBooleanExtra(EXTRA_MIC, true)

        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // 新一轮授权前,释放上一段遗留的投屏(其 onStop 回调带对象身份校验,不会误杀新会话)
        releaseProjection()
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val camOk = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // Android 14+ 要求 getMediaProjection 之前,前台服务已带 mediaProjection 类型。
        // 此时 projection 还没拿到,必须显式声明(授权弹窗已在 Activity 完成,系统校验的是同意凭据)。
        // 关键:录「单个应用」时系统会立刻切到目标应用,本服务是在后台被拉起的——
        // Android 12+ 的 while-in-use 限制会直接拒绝 camera/microphone 类型并抛 SecurityException,
        // 旧行为在这里整段失败(「启动失败,请重试」)。改为:申请时降级,保证录屏本身必定能启动。
        val extraTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (wantOverlay && camOk) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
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
            override fun onStop() { lifecycleScope.launch { onProjectionRevoked(mp) } }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
        projection = mp
        SettingsStore.setProjectionReady(true)
        // 虚拟屏不在这里提前建:就绪模式下空挂几秒再绑 surface 会导致首段 start 失败(荣耀实测)。
        // 改为第一段开录时创建(见 startSegment / 下方 RecordingController 构造),创建后跨段复用不释放。

        // 浮窗只有在 camera 类型真正获批时才创建,否则 CameraX 绑定会失败并连锁关掉服务
        val cameraAllowed = (activeFgsTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0
        val autoStart = intent.getBooleanExtra(EXTRA_AUTO_START, true)
        if (wantOverlay && cameraAllowed) {
            startOverlayIfPossible()
            // 就绪模式:菜单直接打开,等用户点 ● (可选倒计时)后才真正开录
            if (!autoStart) overlayCtl?.openActions()
        } else if (wantOverlay) toastSafely("后台启动受限,浮窗摄像头未能开启,本次仅录屏")
        val micActive = mic && micOk && (activeFgsTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0
        micInUse = micActive
        if (mic && micOk && !micActive) toastSafely("后台启动受限,本次录制无声")

        if (!autoStart) {   // 就绪模式到此为止:投屏已就绪,recState 保持 IDLE
            startForegroundInternal()
            return
        }
        if (startPreparedSegment(mp, micActive)) {
            android.util.Log.d(TAG, "recording started ok, cameraType=$cameraAllowed mic=$micActive")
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

    /**
     * 先 prepare 拿到编码 Surface,再用这块 Surface 创建虚拟屏。
     * 空 Surface 建屏再事后绑定,部分机型会整段录成黑屏。
     */
    private fun startPreparedSegment(mp: MediaProjection, mic: Boolean): Boolean {
        val ctl = RecordingController(this, mp, screenDisplay, mic) { uri -> onSegmentSaved(uri) }
        if (!ctl.prepare(sessionW, sessionH, sessionDpi)) return false
        return try {
            if (screenDisplay == null) {
                sessionW = ctl.videoW
                sessionH = ctl.videoH
                sessionDpi = ctl.densityDpi
                screenDisplay = RecordingController.createDisplay(mp, ctl.recorderSurface, sessionW, sessionH, sessionDpi)
            }
            ctl.attachDisplay(screenDisplay!!)
            if (!ctl.begin()) return false
            recorderCtl = ctl
            SettingsStore.setRecState(RecState.RECORDING)
            overlayCtl?.hideActionsForRecording()
            true
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "create display failed", t)
            FileLog.append(this, "create display failed: $t")
            ctl.stop()
            false
        }
    }

    private fun onSegmentSaved(uri: Uri?) {
        SettingsStore.setRecState(RecState.IDLE)
        if (uri != null) {
            val name = com.camperson.recorder.record.RecordingsRepo.displayName(this, uri)
            SettingsStore.setLastSaved(uri.toString(), name)
            overlayCtl?.showSavedClip(uri, name)
            notifySaved(uri, name)
            toastSafely("已保存到 ${com.camperson.recorder.record.RecordingsRepo.folderLabel(this)}")
        }
        startForegroundInternal()
    }

    /** ⏹ 结束本段:保存 MP4;投屏与浮窗保留,可立刻 ⏺ 开下一段。 */
    private fun stopSegment() {
        pausedByScreenOff = false
        recorderCtl?.stop()
        recorderCtl = null
        SettingsStore.setRecState(RecState.IDLE)
        startForegroundInternal()
    }

    /** ⏺ 开新一段:复用未失效的投屏,免重新授权;失效则引导回应用。 */
    private fun startSegment() {
        if (recorderCtl != null) return
        val mp = projection
        if (mp == null || !SettingsStore.projectionReady.value) {
            toastSafely("录屏授权已失效,请回应用内重新开始")
            openMainActivity()
            return
        }
        if (!startPreparedSegment(mp, micInUse)) {
            android.util.Log.e(TAG, "segment start failed")
            toastSafely("录制启动失败,请回应用内重新开始")
            SettingsStore.setRecState(RecState.IDLE)
            releaseProjection()   // 大概率凭据失效,回应用重新授权
        }
        startForegroundInternal()
    }

    /** 投屏被系统/用户终止;若对象已被主动更换(重新授权流程)则忽略。 */
    private fun onProjectionRevoked(mp: MediaProjection) {
        if (projection !== mp) return
        android.util.Log.d(TAG, "projection revoked by system")
        pausedByScreenOff = false
        recorderCtl?.stop()
        recorderCtl = null
        SettingsStore.setRecState(RecState.IDLE)
        releaseProjection()
        if (!SettingsStore.overlayActive.value) stopSelf() else startForegroundInternal()
    }

    /** ✕ 确认后:保存当前录制 → 关浮窗 → 释放投屏 → 退出服务。 */
    private fun exitAll() {
        android.util.Log.d(TAG, "exitAll called")
        pausedByScreenOff = false
        recorderCtl?.stop()
        recorderCtl = null
        SettingsStore.setRecState(RecState.IDLE)
        removeOverlay()
        releaseProjection()
        stopSelf()
    }

    /** 释放整条投屏会话:先解绑并释放共享虚拟屏,再停 MediaProjection。 */
    private fun releaseProjection() {
        runCatching { screenDisplay?.setSurface(null) }
        runCatching { screenDisplay?.release() }
        screenDisplay = null
        sessionW = 0
        sessionH = 0
        sessionDpi = 0
        val mp = projection
        projection = null
        SettingsStore.setProjectionReady(false)
        runCatching { mp?.stop() }
    }

    private fun openMainActivity() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---------------- 前台 + 通知 ----------------

    private fun foregroundTypes(): Int {
        val camOk = checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        // while-in-use 限制:应用不可见时申请 camera/microphone 类型必被系统拒绝,
        // 因此新申请这两种类型仅限应用可见时;已获批的类型经 activeFgsTypes 保留,不受影响。
        val visible = CampersonApp.appIsVisible()
        var types = 0
        if ((SettingsStore.overlayActive.value || overlayCtl != null) && camOk && !cameraTypeBlocked && visible)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (recorderCtl != null || projection != null) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (micInUse && micOk && !micTypeBlocked && visible) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (types == 0) types = if (camOk && visible) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                               else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return types
    }

    private fun startForegroundInternal(extraTypes: Int = 0) {
        val notif = buildNotification()
        var types = activeFgsTypes or extraTypes or foregroundTypes()
        while (true) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, notif, types)
                activeFgsTypes = types
                return
            } catch (e: SecurityException) {
                // 只降级「本次新申请」的类型(camera → microphone),保住 mediaProjection 让录制继续;
                // 已生效的类型若被拒则如实上抛,交给上层统一兜底。
                val newly = types and activeFgsTypes.inv()
                when {
                    (newly and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0 -> {
                        cameraTypeBlocked = true
                        android.util.Log.w(TAG, "FGS camera type rejected (background start), degrade", e)
                        types = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv()
                    }
                    (newly and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0 -> {
                        micTypeBlocked = true
                        android.util.Log.w(TAG, "FGS microphone type rejected (background start), degrade", e)
                        types = types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv()
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)

        when (SettingsStore.recState.value) {
            RecState.RECORDING -> {
                b.setContentTitle("正在录制屏幕")
                b.setContentText("点击打开控制面板")
                b.addAction(0, "暂停", actionIntent(ACTION_TOGGLE_PAUSE))
                b.addAction(0, "结束本段", actionIntent(ACTION_STOP_RECORDING))
            }
            RecState.PAUSED -> {
                b.setContentTitle("录制已暂停")
                b.setContentText("点击打开控制面板")
                b.addAction(0, "继续", actionIntent(ACTION_TOGGLE_PAUSE))
                b.addAction(0, "结束本段", actionIntent(ACTION_STOP_RECORDING))
            }
            RecState.IDLE -> if (SettingsStore.projectionReady.value) {
                val saved = SettingsStore.lastSavedName.value
                b.setContentTitle(if (saved != null) "已保存 $saved" else "可以开始录制")
                b.setContentText(com.camperson.recorder.record.RecordingsRepo.folderLabel(this))
                SettingsStore.lastSavedUri.value?.let { raw ->
                    val play = savedPlayIntent(raw)
                    b.setContentIntent(play)
                    b.addAction(0, "打开", play)
                }
                b.addAction(0, "开始录制", actionIntent(ACTION_START_SEGMENT))
                b.addAction(0, "退出", actionIntent(ACTION_EXIT_ALL))
            } else {
                b.setContentTitle("浮窗摄像头运行中")
                b.setContentText("在应用内开始录制,或点击退出")
                b.addAction(0, "退出", actionIntent(ACTION_EXIT_ALL))
            }
        }
        b.addAction(0, if (SettingsStore.locked.value) "解锁浮窗" else "锁定浮窗", actionIntent(ACTION_TOGGLE_LOCK))
        return b.build()
    }

    private fun savedPlayIntent(uri: String): PendingIntent =
        PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_CONFIG, true)
                .putExtra(EXTRA_PLAY_URI, uri),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun notifySaved(uri: Uri, name: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_SAVED)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("已保存 $name")
            .setContentText(com.camperson.recorder.record.RecordingsRepo.folderLabel(this))
            .setContentIntent(savedPlayIntent(uri.toString()))
            .setAutoCancel(true)
            .addAction(0, "打开", savedPlayIntent(uri.toString()))
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_SAVED_ID, n)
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
            SettingsStore.recState, SettingsStore.locked, SettingsStore.overlayActive, SettingsStore.projectionReady, SettingsStore.lastSavedName
        ) { _, _, _, _, _ -> Unit }.collect { refresh() } }
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "录制控制", NotificationManager.IMPORTANCE_LOW)
        ch.description = "录制状态与停止/暂停控制"
        ch.setShowBadge(false)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        val saved = NotificationChannel(CHANNEL_SAVED, "录像保存", NotificationManager.IMPORTANCE_DEFAULT)
        saved.description = "录制完成后提示文件位置"
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(saved)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayCtl?.onDisplayChanged()
        resizeProjectionIfIdle()
    }

    /** 平板横竖屏切换后,未在录的下一段按新屏幕尺寸重建画面规格。录制中途不改,避免编码器尺寸突变。 */
    private fun resizeProjectionIfIdle() {
        if (recorderCtl != null) return
        val display = screenDisplay ?: return
        val spec = RecordingController.sessionSpec(this)
        if (spec.first == sessionW && spec.second == sessionH && spec.third == sessionDpi) return
        runCatching {
            display.resize(spec.first, spec.second, spec.third)
            sessionW = spec.first
            sessionH = spec.second
            sessionDpi = spec.third
            android.util.Log.d(TAG, "projection resized to ${sessionW}x$sessionH")
        }.onFailure {
            android.util.Log.w(TAG, "projection resize failed", it)
        }
    }

    override fun onDestroy() {
        android.util.Log.w(TAG, "service onDestroy", Throwable("trace"))
        runCatching { unregisterReceiver(screenStateReceiver) }
        overlayCtl?.destroy()
        overlayCtl = null
        recorderCtl?.stop()
        recorderCtl = null
        releaseProjection()
        micInUse = false
        activeFgsTypes = 0
        SettingsStore.setOverlayActive(false)
        SettingsStore.setRecState(RecState.IDLE)
        super.onDestroy()
    }
}
