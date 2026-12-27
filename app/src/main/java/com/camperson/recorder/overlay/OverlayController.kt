package com.camperson.recorder.overlay

import android.annotation.SuppressLint
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Outline
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.lifecycle.lifecycleScope
import com.camperson.recorder.CaptureService
import com.camperson.recorder.MainActivity
import com.camperson.recorder.R
import com.camperson.recorder.databinding.OverlayActionsBinding
import com.camperson.recorder.databinding.OverlayCameraBinding
import com.camperson.recorder.databinding.OverlayConfirmBinding
import com.camperson.recorder.databinding.OverlayCountdownBinding
import com.camperson.recorder.databinding.OverlayDrawBarBinding
import com.camperson.recorder.databinding.OverlaySavedBinding
import com.camperson.recorder.databinding.OverlayUnlockBinding
import com.camperson.recorder.record.RecordingsRepo
import com.camperson.recorder.settings.LensFacing
import com.camperson.recorder.settings.OverlayShape
import com.camperson.recorder.settings.RecState
import com.camperson.recorder.settings.SettingsStore
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.guava.await
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 前置摄像头浮窗:拖动 / 捏合缩放 / 右下角手柄缩放 / 单击唤出外置工具条 / 最小化成圆球 / 锁定穿透。
 * 工具条是独立系统窗口(overlay_actions.xml),FLAG_SECURE 不进录屏,固定按钮尺寸不随浮窗缩小,
 * 默认浮窗上方、放不下则下方、水平居中夹在屏幕内;第一页主控(开始/暂停/结束/画笔/配置/退出),
 * 第二页配置(镜像/前后摄/锁定/最小化/形状/透明度/大小)。
 * 点 ● 开始录制可选 3 秒倒计时(独立 FLAG_SECURE 浮层,方便切到目标应用)。
 * 画笔打开后全屏透明层接手触摸,红线停留约 3 秒后淡出,并会被录进视频。
 */
class OverlayController(
    private val service: CaptureService,
    private val wm: WindowManager,
    private val onClosed: () -> Unit,
) {
    companion object { private const val TAG = "Camperson" }
    private val context: Context = service
    private val binding = OverlayCameraBinding.inflate(android.view.LayoutInflater.from(service))
    private val params = WindowManager.LayoutParams()

    private val actionsBinding = OverlayActionsBinding.inflate(android.view.LayoutInflater.from(service))
    private val actionsParams = WindowManager.LayoutParams()
    private var actionsShown = false
    private var lastRecState = RecState.IDLE

    private val confirmBinding = OverlayConfirmBinding.inflate(android.view.LayoutInflater.from(service))
    private val confirmParams = WindowManager.LayoutParams()
    private var confirmShown = false

    private val countBinding = OverlayCountdownBinding.inflate(android.view.LayoutInflater.from(service))
    private val countParams = WindowManager.LayoutParams()
    private var countingDown = false
    private val cdHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val savedBinding = OverlaySavedBinding.inflate(android.view.LayoutInflater.from(service))
    private val savedParams = WindowManager.LayoutParams()
    private var savedShown = false
    private var savedUri: android.net.Uri? = null

    private val unlockBinding = OverlayUnlockBinding.inflate(android.view.LayoutInflater.from(service))
    private val unlockParams = WindowManager.LayoutParams()
    private var unlockShown = false

    private val drawCanvas = DrawCanvasView(service)
    private val drawParams = WindowManager.LayoutParams()
    private var drawCanvasShown = false
    private var drawingMode = false
    private val drawBarBinding = OverlayDrawBarBinding.inflate(android.view.LayoutInflater.from(service))
    private val drawBarParams = WindowManager.LayoutParams()
    private var drawBarShown = false

    private var sizeDragging = false

    private var screenW = 0
    private var screenH = 0
    private var aspectHW = 4f / 3f          // 窗口 高/宽
    private var inBubble = false
    private var savedScaleBeforeBubble = 0.26f

    private var lastRawX = 0f
    private var lastRawY = 0f
    private var startWinX = 0
    private var startWinY = 0
    private var moved = false
    private val touchSlop = 24f

    private var hideActionsRunnable: Runnable? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) { onDisplayChanged() }
        override fun onLowMemory() {}
    }

    init {
        measureScreen()
        setupParams()
        setupViews()
        setupActions()
        setupConfirm()
        setupSaved()
        setupUnlock()
        setupDraw()
        setupCamera()
        observeSettings()
        context.registerComponentCallbacks(configCallbacks)
        android.util.Log.d(TAG, "overlay init complete, adding view")
        wm.addView(binding.root, params)
        updateWindowSize()
        SettingsStore.setOverlayActive(true)
        android.util.Log.d(TAG, "overlay window added")
    }

    private fun measureScreen() {
        val dm: DisplayMetrics = if (Build.VERSION.SDK_INT >= 30) {
            val m = context.getSystemService(WindowManager::class.java).maximumWindowMetrics
            DisplayMetrics().apply { m.bounds.let { widthPixels = it.width(); heightPixels = it.height() }; densityDpi = context.resources.configuration.densityDpi }
        } else {
            @Suppress("DEPRECATION")
            val d = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
            DisplayMetrics().also(d::getRealMetrics)
        }
        screenW = dm.widthPixels
        screenH = dm.heightPixels
    }

    private fun setupParams() {
        params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        params.format = PixelFormat.TRANSLUCENT
        params.gravity = Gravity.TOP or Gravity.START
        params.x = (screenW * SettingsStore.posFx).toInt()
        params.y = (screenH * SettingsStore.posFy).toInt()
    }

    private fun setupViews() {
        binding.previewView.implementationMode = androidx.camera.view.PreviewView.ImplementationMode.COMPATIBLE
        binding.previewView.clipToOutline = true
        binding.previewView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = when (SettingsStore.shape.value) {
                    OverlayShape.CIRCLE -> min(view.width, view.height) / 2f
                    OverlayShape.ROUNDED -> view.resources.displayMetrics.density * 18f
                    OverlayShape.SQUARE -> 0f
                }
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }

        binding.root.setOnTouchListener(rootTouchListener())
        binding.handleResize.setOnTouchListener(handleTouchListener())

        applyVisuals()
    }

    /** 外置工具条:独立窗口(FLAG_SECURE,不进视频)。第一页主控,第二页配置。 */
    private fun setupActions() {
        actionsParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        actionsParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        actionsParams.format = PixelFormat.TRANSLUCENT
        actionsParams.gravity = Gravity.TOP or Gravity.START
        actionsParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        actionsParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        // 控制菜单是给操作者的:FLAG_SECURE 让系统屏幕采集(录屏/截屏)跳过本窗口
        actionsParams.flags = actionsParams.flags or WindowManager.LayoutParams.FLAG_SECURE

        // 红色键三态:待录=开始录制(可选倒计时) / 录制中=暂停(同文件) / 暂停中=继续(同文件)
        val onPause = View.OnClickListener {
            when (SettingsStore.recState.value) {
                RecState.RECORDING, RecState.PAUSED ->
                    CaptureService.send(context, CaptureService.ACTION_TOGGLE_PAUSE)
                RecState.IDLE ->
                    if (SettingsStore.projectionReady.value) {
                        val start: () -> Unit = { CaptureService.send(context, CaptureService.ACTION_START_SEGMENT) }
                        if (SettingsStore.countdown.value) showCountdown(start) else start()
                    } else {
                        android.widget.Toast.makeText(context, "录屏授权已失效,请回应用内重新开始", android.widget.Toast.LENGTH_SHORT).show()
                        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
            }
            resetHideTimer()
        }
        actionsBinding.btnPause.setOnClickListener(onPause)
        actionsBinding.actionPause.setOnClickListener(onPause)
        val onStop = View.OnClickListener {
            CaptureService.send(context, CaptureService.ACTION_STOP_RECORDING)
            resetHideTimer()
        }
        actionsBinding.btnStop.setOnClickListener(onStop)
        actionsBinding.actionStop.setOnClickListener(onStop)
        // ⚙ 进配置页 / 「完成」回主控页 / 「更多设置」打开应用配置页
        val onFiles = View.OnClickListener {
            MainActivity.openConfig(context)
            resetHideTimer()
        }
        actionsBinding.btnFiles.setOnClickListener(onFiles)
        actionsBinding.actionFiles.setOnClickListener(onFiles)
        val onConfig = View.OnClickListener { flipConfigPage(); resetHideTimer() }
        actionsBinding.btnConfig.setOnClickListener(onConfig)
        actionsBinding.actionConfig.setOnClickListener(onConfig)
        actionsBinding.btnConfigDone.setOnClickListener { flipConfigPage(); resetHideTimer() }
        actionsBinding.btnMoreSettings.setOnClickListener {
            MainActivity.openConfig(context)
            resetHideTimer()
        }
        val onPen = View.OnClickListener {
            setDrawingMode(!drawingMode)
            resetHideTimer()
        }
        actionsBinding.btnPen.setOnClickListener(onPen)
        actionsBinding.actionPen.setOnClickListener(onPen)
        // ✕:有录制或投屏时先确认(停止录制并整体退出);纯浮窗浏览时直接关
        val onClose = View.OnClickListener {
            val risky = SettingsStore.recState.value != RecState.IDLE || SettingsStore.projectionReady.value
            if (risky) showConfirm() else onClosed()
        }
        actionsBinding.btnClose.setOnClickListener(onClose)
        actionsBinding.actionClose.setOnClickListener(onClose)

        // ---- 配置页 ----
        val onMirror = View.OnClickListener { SettingsStore.setMirrored(!SettingsStore.mirrored.value); resetHideTimer() }
        actionsBinding.btnMirror.setOnClickListener(onMirror)
        actionsBinding.actionMirror.setOnClickListener(onMirror)
        val onFlip = View.OnClickListener {
            SettingsStore.setLens(if (SettingsStore.lens.value == LensFacing.FRONT) LensFacing.BACK else LensFacing.FRONT)
            resetHideTimer()
        }
        actionsBinding.btnFlip.setOnClickListener(onFlip)
        actionsBinding.actionFlip.setOnClickListener(onFlip)
        val onLock = View.OnClickListener { SettingsStore.setLocked(!SettingsStore.locked.value); resetHideTimer() }
        actionsBinding.btnLock.setOnClickListener(onLock)
        actionsBinding.actionLock.setOnClickListener(onLock)
        val onMinimize = View.OnClickListener { toggleBubble(); resetHideTimer() }
        actionsBinding.btnMinimize.setOnClickListener(onMinimize)
        actionsBinding.actionMinimize.setOnClickListener(onMinimize)
        actionsBinding.btnShapeCircle.setOnClickListener { SettingsStore.setShape(OverlayShape.CIRCLE); resetHideTimer() }
        actionsBinding.btnShapeRounded.setOnClickListener { SettingsStore.setShape(OverlayShape.ROUNDED); resetHideTimer() }
        actionsBinding.btnShapeSquare.setOnClickListener { SettingsStore.setShape(OverlayShape.SQUARE); resetHideTimer() }

        actionsBinding.opacityBar.max = 100
        actionsBinding.opacityBar.progress = (SettingsStore.opacity.value * 100).toInt()
        actionsBinding.opacityBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) SettingsStore.setOpacity(progress / 100f)
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) { resetHideTimer() }
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) { resetHideTimer() }
        })

        actionsBinding.sizeBar.max = 100
        actionsBinding.sizeBar.progress = scaleToProgress(SettingsStore.windowScale.value)
        actionsBinding.sizeBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) SettingsStore.setWindowScale(0.12f + 0.48f * progress / 100f)
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) { sizeDragging = true; resetHideTimer() }
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) { sizeDragging = false; resetHideTimer() }
        })

        applyVisuals()
    }

    private fun flipConfigPage() {
        val toConfig = actionsBinding.actionsPage2.visibility != View.VISIBLE
        actionsBinding.actionsPage1.visibility = if (toConfig) View.GONE else View.VISIBLE
        actionsBinding.actionsPage2.visibility = if (toConfig) View.VISIBLE else View.GONE
        if (actionsShown) {   // 页面尺寸变了,重新定位
            positionActions()
            runCatching { wm.updateViewLayout(actionsBinding.root, actionsParams) }
        }
    }

    /** ⏺ 开始录制前的 3 秒倒计时:全屏透明浮层(FLAG_SECURE 不录进视频,不可触摸),
     *  给用户时间切到要演示的应用;倒计时结束再真正开录。 */
    private fun showCountdown(onDone: () -> Unit) {
        if (countingDown) return
        countingDown = true
        drawCanvas.drawingEnabled = false
        countParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        countParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_SECURE
        countParams.format = PixelFormat.TRANSLUCENT
        countParams.gravity = Gravity.CENTER
        countParams.width = WindowManager.LayoutParams.MATCH_PARENT
        countParams.height = WindowManager.LayoutParams.MATCH_PARENT
        var n = 3
        countBinding.countdownNum.text = n.toString()
        runCatching { wm.addView(countBinding.root, countParams) }
        fun tick() {
            n--
            if (n > 0) {
                countBinding.countdownNum.text = n.toString()
                cdHandler.postDelayed({ tick() }, 1000)
            } else {
                runCatching { wm.removeView(countBinding.root) }
                countingDown = false
                drawCanvas.drawingEnabled = drawingMode
                onDone()
            }
        }
        cdHandler.postDelayed({ tick() }, 1000)
    }

    /** ✕ 确认弹窗:独立窗口,屏幕居中。 */
    private fun setupConfirm() {
        confirmParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        confirmParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        confirmParams.format = PixelFormat.TRANSLUCENT
        confirmParams.gravity = Gravity.TOP or Gravity.START
        confirmParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        confirmParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        confirmParams.flags = confirmParams.flags or WindowManager.LayoutParams.FLAG_SECURE

        confirmBinding.btnCancel.setOnClickListener {
            hideConfirm()
            showActions()
        }
        confirmBinding.btnExit.setOnClickListener {
            hideConfirm()
            CaptureService.send(context, CaptureService.ACTION_EXIT_ALL)
        }
    }

    private fun setupSaved() {
        savedParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        savedParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            WindowManager.LayoutParams.FLAG_SECURE
        savedParams.format = PixelFormat.TRANSLUCENT
        savedParams.gravity = Gravity.TOP or Gravity.START
        savedParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        savedParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        savedBinding.savedPath.text = RecordingsRepo.folderLabel(context)
        savedBinding.btnSavedOpen.setOnClickListener {
            savedUri?.let { RecordingsRepo.play(context, it) }
        }
        savedBinding.btnSavedList.setOnClickListener {
            hideSaved()
            MainActivity.openConfig(context)
        }
        savedBinding.btnSavedClose.setOnClickListener { hideSaved() }
    }

    /** 锁定后摄像头窗口穿透,但保留这块可点的解锁条,避免只剩通知栏才能恢复。 */
    private fun setupUnlock() {
        unlockParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        unlockParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        unlockParams.format = PixelFormat.TRANSLUCENT
        unlockParams.gravity = Gravity.TOP or Gravity.START
        unlockParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        unlockParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        unlockBinding.root.setOnClickListener {
            SettingsStore.setLocked(false)
            showActions()
        }
    }

    /** 画布要进成片,所以不加 FLAG_SECURE;结束条同样不加,避免部分 ROM 因安全窗口把整段录成黑屏。 */
    private fun setupDraw() {
        drawParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        drawParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        drawParams.format = PixelFormat.TRANSLUCENT
        drawParams.gravity = Gravity.TOP or Gravity.START
        drawParams.width = WindowManager.LayoutParams.MATCH_PARENT
        drawParams.height = WindowManager.LayoutParams.MATCH_PARENT
        if (Build.VERSION.SDK_INT >= 28) {
            drawParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= 30) drawParams.setFitInsetsTypes(0)
        drawCanvas.onStrokesEmpty = { maybeRemoveDrawCanvas() }

        drawBarParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        drawBarParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        drawBarParams.format = PixelFormat.TRANSLUCENT
        drawBarParams.gravity = Gravity.TOP or Gravity.START
        drawBarParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        drawBarParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        drawBarBinding.root.setOnClickListener { setDrawingMode(false) }
    }

    fun showSavedClip(uri: android.net.Uri, name: String) {
        binding.root.post {
            hideActions()
            savedUri = uri
            savedBinding.savedName.text = name
            savedBinding.savedPath.text = RecordingsRepo.folderLabel(context)
            savedBinding.root.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val margin = (12 * context.resources.displayMetrics.density).toInt()
            savedParams.x = ((screenW - savedBinding.root.measuredWidth) / 2).coerceAtLeast(margin)
            savedParams.y = (screenH * 0.72f).toInt()
            if (!savedShown) {
                savedShown = true
                runCatching { wm.addView(savedBinding.root, savedParams) }.onFailure { savedShown = false }
            } else {
                runCatching { wm.updateViewLayout(savedBinding.root, savedParams) }
            }
        }
    }

    private fun hideSaved() {
        if (!savedShown) return
        savedShown = false
        runCatching { wm.removeView(savedBinding.root) }
    }

    fun hideActionsForRecording() {
        binding.root.post { hideActions() }
    }

    private fun showConfirm() {
        if (confirmShown) return
        hideActions()
        confirmShown = true
        confirmBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        confirmParams.x = (screenW - confirmBinding.root.measuredWidth) / 2
        confirmParams.y = (screenH - confirmBinding.root.measuredHeight) / 2
        runCatching { wm.addView(confirmBinding.root, confirmParams) }.onFailure { confirmShown = false }
    }

    private fun hideConfirm() {
        if (!confirmShown) return
        confirmShown = false
        runCatching { wm.removeView(confirmBinding.root) }
    }

    private fun setupCamera() {
        android.util.Log.d(TAG, "setupCamera start")
        service.lifecycleScope.launch {
            try {
                val provider = ProcessCameraProvider.getInstance(context).await()
                android.util.Log.d(TAG, "camera provider ready")
                cameraProvider = provider
                bindCamera()
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                android.util.Log.w(TAG, "camera coroutine cancelled (lifecycle teardown), not an error", ce)
                throw ce   // 协程取消 ≠ 相机故障,不得触发关浮窗连锁
            } catch (t: Throwable) {
                android.util.Log.e(TAG, "camera bind failed", t)
                android.widget.Toast.makeText(context, "相机被占用或不可用:${t.message}", android.widget.Toast.LENGTH_LONG).show()
                onClosed()
            }
        }
    }

    /** 按当前设置(前/后摄)绑定相机;切换朝向时重新调用。 */
    private suspend fun bindCamera() {
        val provider = cameraProvider ?: return
        val selector = if (SettingsStore.lens.value == LensFacing.FRONT)
            CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
            )
            .build()
        preview.setSurfaceProvider(binding.previewView.surfaceProvider)
        provider.unbindAll()
        provider.bindToLifecycle(service, selector, preview)
        android.util.Log.d(TAG, "camera bound ok lens=${SettingsStore.lens.value}")
        preview.resolutionInfo?.let { info ->
            val (w, h) = info.resolution.width to info.resolution.height
            aspectHW = if (info.rotationDegrees % 180 == 0) h.toFloat() / w else w.toFloat() / h
            binding.root.post { updateWindowSize() }
        }
    }

    private fun observeSettings() {
        val scope = service.lifecycleScope
        scope.launch { SettingsStore.windowScale.collect { updateWindowSize(); if (!sizeDragging) actionsBinding.sizeBar.progress = scaleToProgress(it) } }
        scope.launch { SettingsStore.shape.collect {
            applyVisuals(); updateWindowSize()
            bindShapeChip(actionsBinding.btnShapeCircle, it == OverlayShape.CIRCLE)
            bindShapeChip(actionsBinding.btnShapeRounded, it == OverlayShape.ROUNDED)
            bindShapeChip(actionsBinding.btnShapeSquare, it == OverlayShape.SQUARE)
        } }
        scope.launch { SettingsStore.opacity.collect { binding.previewView.alpha = it } }
        scope.launch { SettingsStore.mirrored.collect { applyVisuals() } }
        scope.launch { SettingsStore.locked.collect { applyLock() } }
        scope.launch { SettingsStore.lens.collect { bindCamera() } }   // 前后摄切换实时生效
        scope.launch { SettingsStore.projectionReady.collect { updateRecActions(SettingsStore.recState.value) } }
        scope.launch { SettingsStore.recState.collectLatest { st -> applyRecordingVisibility(st) } }
    }

    private fun scaleToProgress(scale: Float): Int = (((scale - 0.12f) / 0.48f) * 100).toInt().coerceIn(0, 100)

    private fun applyVisuals() {
        binding.previewView.scaleX = if (SettingsStore.mirrored.value) -1f else 1f
        binding.previewView.invalidateOutline()
        actionsBinding.btnMirror.alpha = if (SettingsStore.mirrored.value) 1f else 0.45f
        actionsBinding.btnLock.alpha = if (SettingsStore.locked.value) 1f else 0.45f
        actionsBinding.btnLock.setImageResource(if (SettingsStore.locked.value) R.drawable.ic_lock_closed else R.drawable.ic_lock_open)
        actionsBinding.btnPen.setBackgroundResource(if (drawingMode) R.drawable.bg_menu_btn_rec else R.drawable.bg_menu_btn)
        actionsBinding.labelPen.setTextColor(if (drawingMode) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt())
        bindShapeChip(actionsBinding.btnShapeCircle, SettingsStore.shape.value == OverlayShape.CIRCLE)
        bindShapeChip(actionsBinding.btnShapeRounded, SettingsStore.shape.value == OverlayShape.ROUNDED)
        bindShapeChip(actionsBinding.btnShapeSquare, SettingsStore.shape.value == OverlayShape.SQUARE)
    }

    private fun bindShapeChip(chip: android.widget.TextView, selected: Boolean) {
        chip.alpha = 1f
        chip.setBackgroundResource(if (selected) R.drawable.bg_shape_on else R.drawable.bg_shape_off)
        chip.setTextColor(if (selected) 0xFFFFFFFF.toInt() else 0x99FFFFFF.toInt())
    }

    private fun applyLock() {
        binding.root.post {
            applyVisuals()
            params.flags = if (SettingsStore.locked.value)
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            hideActions()
            runCatching { wm.updateViewLayout(binding.root, params) }
            if (SettingsStore.locked.value) showUnlockChip() else hideUnlockChip()
        }
    }

    private fun showUnlockChip() {
        positionUnlockChip()
        if (unlockShown) {
            runCatching { wm.updateViewLayout(unlockBinding.root, unlockParams) }
            return
        }
        unlockShown = true
        runCatching { wm.addView(unlockBinding.root, unlockParams) }.onFailure { unlockShown = false }
    }

    private fun hideUnlockChip() {
        if (!unlockShown) return
        unlockShown = false
        runCatching { wm.removeView(unlockBinding.root) }
    }

    private fun positionUnlockChip() {
        unlockBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val bw = unlockBinding.root.measuredWidth
        val bh = unlockBinding.root.measuredHeight
        val margin = (10 * context.resources.displayMetrics.density).toInt()
        var y = params.y + params.height + margin
        if (y + bh > screenH - margin) y = params.y - bh - margin
        y = y.coerceIn(margin, (screenH - bh - margin).coerceAtLeast(margin))
        var x = params.x + (params.width - bw) / 2
        x = x.coerceIn(margin, (screenW - bw - margin).coerceAtLeast(margin))
        unlockParams.x = x
        unlockParams.y = y
    }

    /** 录制状态变化:更新红点/暂停按钮;工具条已排除出录屏,开录不再强制收起。 */
    private fun applyRecordingVisibility(state: RecState) {
        binding.recDot.visibility = if (state != RecState.IDLE) View.VISIBLE else View.GONE
        updateRecActions(state)
        // 录制一开始就收起 FLAG_SECURE 控制条:部分 ROM 只要屏幕上有安全窗口,整段录屏都会变黑
        if (state != RecState.IDLE && lastRecState == RecState.IDLE) hideActions()
        else if (actionsShown) resetHideTimer()
        lastRecState = state
    }

    /** 红色键三态图标 + 结束本段键显隐(其余低频项都在配置页)。 */
    private fun updateRecActions(state: RecState) {
        val rec = state != RecState.IDLE
        actionsBinding.btnPause.visibility = View.VISIBLE
        actionsBinding.actionStop.visibility = if (rec) View.VISIBLE else View.GONE
        actionsBinding.btnPause.setImageResource(when (state) {
            RecState.RECORDING -> R.drawable.ic_pause
            RecState.PAUSED -> R.drawable.ic_play
            RecState.IDLE -> R.drawable.ic_record
        })
        actionsBinding.labelPause.text = when (state) {
            RecState.RECORDING -> "暂停"
            RecState.PAUSED -> "继续"
            RecState.IDLE -> "录制"
        }
        actionsBinding.btnPause.contentDescription = when (state) {
            RecState.RECORDING -> "暂停(继续时录同一个文件)"
            RecState.PAUSED -> "继续(录同一个文件)"
            RecState.IDLE -> "开始录制"
        }
        actionsBinding.btnStop.contentDescription = "结束本段,保存 MP4"
    }

    // ---------------- 外置工具条 ----------------

    private fun showActions() {
        if (inBubble || SettingsStore.locked.value || actionsShown) return
        actionsShown = true
        positionActions()
        runCatching {
            android.util.Log.d(TAG, "show actions bar")
            wm.addView(actionsBinding.root, actionsParams)
        }.onFailure { actionsShown = false }
        resetHideTimer()
    }

    /** 就绪模式(授权后不自动开录)由服务调用:浮窗出现的同时直接打开控制菜单,等用户点 ●。 */
    fun openActions() {
        binding.root.post { showActions() }
    }

    private fun hideActions() {
        hideActionsRunnable?.let { binding.root.removeCallbacks(it) }
        hideActionsRunnable = null
        if (!actionsShown) return
        actionsShown = false
        runCatching { wm.removeView(actionsBinding.root) }
    }

    /** 工具条出现在浮窗上方;上方放不下放下方;水平与浮窗居中,整体夹在屏幕内。 */
    private fun positionActions() {
        actionsBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val bw = actionsBinding.root.measuredWidth
        val bh = actionsBinding.root.measuredHeight
        val margin = (10 * context.resources.displayMetrics.density).toInt()
        var y = params.y - bh - margin
        if (y < margin) y = params.y + params.height + margin
        y = y.coerceIn(margin, (screenH - bh - margin).coerceAtLeast(margin))
        var x = params.x + (params.width - bw) / 2
        x = x.coerceIn(margin, (screenW - bw - margin).coerceAtLeast(margin))
        actionsParams.x = x
        actionsParams.y = y
    }

    /** 录制中控制条 3 秒后自动收起,避免 FLAG_SECURE 窗口长时间留在屏幕上把整段录成黑屏。 */
    private fun resetHideTimer() {
        hideActionsRunnable?.let { binding.root.removeCallbacks(it) }
        hideActionsRunnable = null
        if (!actionsShown || SettingsStore.recState.value == RecState.IDLE) return
        hideActionsRunnable = Runnable { hideActions() }.also { binding.root.postDelayed(it, 3000) }
    }

    private fun toggleBubble() {
        inBubble = !inBubble
        if (inBubble) {
            savedScaleBeforeBubble = SettingsStore.windowScale.value
            SettingsStore.setWindowScale(64f / (screenW / context.resources.displayMetrics.density))
            hideActions()
            binding.handleResize.visibility = View.GONE
            SettingsStore.setShape(OverlayShape.CIRCLE)
        } else {
            SettingsStore.setWindowScale(savedScaleBeforeBubble)
            binding.handleResize.visibility = View.VISIBLE
        }
    }

    // ---------------- 窗口尺寸 ----------------

    private fun currentAspectHW(): Float = if (SettingsStore.shape.value == OverlayShape.CIRCLE) 1f else aspectHW

    private fun updateWindowSize() {
        val scale = SettingsStore.windowScale.value
        val density = context.resources.displayMetrics.density
        val maxW = min((screenW * 0.85f).toInt(), context.resources.getDimensionPixelSize(R.dimen.overlay_max_width))
        val w = (screenW * scale).toInt().coerceIn((72 * density).toInt(), maxW)
        val h = (w * currentAspectHW()).toInt()
        params.width = w
        params.height = h
        clampPosition()
        runCatching { wm.updateViewLayout(binding.root, params) }
        if (actionsShown) {
            positionActions()
            runCatching { wm.updateViewLayout(actionsBinding.root, actionsParams) }
        }
        if (unlockShown) {
            positionUnlockChip()
            runCatching { wm.updateViewLayout(unlockBinding.root, unlockParams) }
        }
    }

    private fun clampPosition() {
        val keep = (40 * context.resources.displayMetrics.density).toInt()
        params.x = params.x.coerceIn(-(params.width - keep), screenW - keep)
        params.y = params.y.coerceIn(0, screenH - keep)
    }

    private fun savePosition() {
        SettingsStore.posFx = params.x / screenW.toFloat()
        SettingsStore.posFy = params.y / screenH.toFloat()
    }

    // ---------------- 手势 ----------------

    private fun rootTouchListener() = @SuppressLint("ClickableViewAccessibility") { v: View, e: MotionEvent ->
        val scaleDetector = scaleDetector()
        scaleDetector.onTouchEvent(e)
        gestureDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = e.rawX; lastRawY = e.rawY
                startWinX = params.x; startWinY = params.y
                moved = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> moved = true   // 进入双指捏合,不当作点击
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress) {
                    val dx = e.rawX - lastRawX
                    val dy = e.rawY - lastRawY
                    if (!moved && (abs(e.rawX - lastRawX) > touchSlop || abs(e.rawY - lastRawY) > touchSlop)) moved = true
                    if (moved) {
                        params.x = startWinX + (e.rawX - lastRawX).toInt()
                        params.y = startWinY + (e.rawY - lastRawY).toInt()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                clampPosition()
                savePosition()
            }
        }
        if (moved) {
            clampPosition()
            runCatching { wm.updateViewLayout(binding.root, params) }
            if (actionsShown) {   // 拖动浮窗时工具条跟随
                positionActions()
                runCatching { wm.updateViewLayout(actionsBinding.root, actionsParams) }
            }
        }
        true
    }

    /** 单击:唤出/收起工具条(气泡状态下单击恢复)。onSingleTapConfirmed 带约 300ms 确认延迟,用于排除双击。 */
    private val gestureDetector by lazy {
        GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (inBubble) { toggleBubble(); return true }
                if (SettingsStore.locked.value) return true
                if (actionsShown) hideActions() else showActions()
                return true
            }
        })
    }

    private fun scaleDetector(): ScaleGestureDetector {
        if (!::det.isInitialized) {
            det = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    SettingsStore.setWindowScale(SettingsStore.windowScale.value * d.scaleFactor)
                    return true
                }
            })
        }
        return det
    }
    private lateinit var det: ScaleGestureDetector

    /** 右下角手柄:水平拖动精确调大小,严格 1:1 跟手(Δ宽度 = Δ手指像素)。 */
    private var handleStartScale = 0.26f
    private fun handleTouchListener() = @SuppressLint("ClickableViewAccessibility") { v: View, e: MotionEvent ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastRawX = e.rawX
                handleStartScale = SettingsStore.windowScale.value   // 按下时锁定起点,避免逐帧复利叠加
            }
            MotionEvent.ACTION_MOVE ->
                SettingsStore.setWindowScale(handleStartScale + (e.rawX - lastRawX) / screenW)
        }
        true
    }

    fun onDisplayChanged() {
        binding.root.post {
            val oldW = screenW
            val oldH = screenH
            measureScreen()
            if (oldW == screenW && oldH == screenH) {
                refreshFloatingWindows()
                return@post
            }
            params.x = (screenW * SettingsStore.posFx).toInt()
            params.y = (screenH * SettingsStore.posFy).toInt()
            drawCanvas.clearNow()
            updateWindowSize()
            refreshFloatingWindows()
        }
    }

    private fun refreshFloatingWindows() {
        if (drawCanvasShown) {
            drawParams.width = screenW
            drawParams.height = screenH
            runCatching { wm.updateViewLayout(drawCanvas, drawParams) }
        }
        if (drawBarShown) {
            positionDrawBar()
            runCatching { wm.updateViewLayout(drawBarBinding.root, drawBarParams) }
        }
        if (actionsShown) {
            positionActions()
            runCatching { wm.updateViewLayout(actionsBinding.root, actionsParams) }
        }
        if (unlockShown) {
            positionUnlockChip()
            runCatching { wm.updateViewLayout(unlockBinding.root, unlockParams) }
        }
        if (confirmShown) {
            confirmParams.x = (screenW - confirmBinding.root.measuredWidth) / 2
            confirmParams.y = (screenH - confirmBinding.root.measuredHeight) / 2
            runCatching { wm.updateViewLayout(confirmBinding.root, confirmParams) }
        }
        if (savedShown) {
            val margin = (12 * context.resources.displayMetrics.density).toInt()
            savedParams.x = ((screenW - savedBinding.root.measuredWidth) / 2).coerceAtLeast(margin)
            savedParams.y = (screenH * 0.72f).toInt()
            runCatching { wm.updateViewLayout(savedBinding.root, savedParams) }
        }
    }

    private fun setDrawingMode(enabled: Boolean) {
        drawingMode = enabled
        drawCanvas.drawingEnabled = enabled && !countingDown
        applyVisuals()
        if (enabled) {
            showDrawCanvas(touchable = true)
            showDrawBar()
            hideActions()
            bringChromeToFront()
        } else {
            hideDrawBar()
            if (drawCanvas.hasVisibleStrokes()) showDrawCanvas(touchable = false)
            else hideDrawCanvas()
            bringChromeToFront()
        }
    }

    private fun showDrawCanvas(touchable: Boolean) {
        drawParams.flags = if (touchable)
            drawParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else
            drawParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        drawParams.width = screenW
        drawParams.height = screenH
        if (!drawCanvasShown) {
            drawCanvasShown = true
            runCatching { wm.addView(drawCanvas, drawParams) }.onFailure { drawCanvasShown = false }
        } else {
            runCatching { wm.updateViewLayout(drawCanvas, drawParams) }
        }
    }

    private fun hideDrawCanvas() {
        if (!drawCanvasShown) return
        drawCanvasShown = false
        runCatching { wm.removeView(drawCanvas) }
    }

    private fun maybeRemoveDrawCanvas() {
        if (drawingMode || drawCanvas.hasVisibleStrokes()) return
        hideDrawCanvas()
    }

    private fun showDrawBar() {
        positionDrawBar()
        if (drawBarShown) {
            runCatching { wm.updateViewLayout(drawBarBinding.root, drawBarParams) }
            return
        }
        drawBarShown = true
        runCatching { wm.addView(drawBarBinding.root, drawBarParams) }.onFailure { drawBarShown = false }
    }

    private fun hideDrawBar() {
        if (!drawBarShown) return
        drawBarShown = false
        runCatching { wm.removeView(drawBarBinding.root) }
    }

    private fun positionDrawBar() {
        drawBarBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val margin = (16 * context.resources.displayMetrics.density).toInt()
        drawBarParams.x = ((screenW - drawBarBinding.root.measuredWidth) / 2).coerceAtLeast(margin)
        drawBarParams.y = (screenH - drawBarBinding.root.measuredHeight - margin * 2).coerceAtLeast(margin)
    }

    /** 画布铺满全屏后,把摄像头、解锁条、结束条和控制菜单重新抬到上层,避免被画布挡住。 */
    private fun bringChromeToFront() {
        readd(binding.root, params)
        binding.previewView.post { binding.previewView.invalidate() }
        if (unlockShown) readd(unlockBinding.root, unlockParams)
        if (drawBarShown) readd(drawBarBinding.root, drawBarParams)
        if (actionsShown) readd(actionsBinding.root, actionsParams)
        if (confirmShown) readd(confirmBinding.root, confirmParams)
        if (savedShown) readd(savedBinding.root, savedParams)
        if (countingDown) readd(countBinding.root, countParams)
    }

    private fun readd(view: View, lp: WindowManager.LayoutParams) {
        runCatching { wm.removeView(view) }
        runCatching { wm.addView(view, lp) }
    }

    fun destroy() {
        android.util.Log.d(TAG, "overlay destroy() called", Throwable("trace"))
        runCatching { context.unregisterComponentCallbacks(configCallbacks) }
        hideActionsRunnable?.let { binding.root.removeCallbacks(it) }
        cdHandler.removeCallbacksAndMessages(null)
        if (countingDown) { runCatching { wm.removeView(countBinding.root) }; countingDown = false }
        hideActions()
        hideConfirm()
        hideSaved()
        hideUnlockChip()
        drawingMode = false
        hideDrawBar()
        drawCanvas.clearNow()
        hideDrawCanvas()
        SettingsStore.setLocked(false)
        runCatching { wm.removeView(binding.root) }
        SettingsStore.setOverlayActive(false)
    }
}
