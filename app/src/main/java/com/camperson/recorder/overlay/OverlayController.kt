package com.camperson.recorder.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Outline
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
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
import com.camperson.recorder.R
import com.camperson.recorder.databinding.OverlayCameraBinding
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
 * 前置摄像头浮窗:拖动 / 捏合缩放 / 右下角手柄缩放 / 单击控制条 / 最小化成圆球 / 锁定穿透。
 * 录制时控制条自动隐藏(避免出现在视频里),点按可临时唤起并在 3 秒后自动收起。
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

    private var hideControlsRunnable: Runnable? = null
    private var cameraProvider: ProcessCameraProvider? = null

    init {
        measureScreen()
        setupParams()
        setupViews()
        setupCamera()
        observeSettings()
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

        binding.btnMirror.setOnClickListener { SettingsStore.setMirrored(!SettingsStore.mirrored.value) }
        binding.btnShape.setOnClickListener {
            val next = when (SettingsStore.shape.value) {
                OverlayShape.CIRCLE -> OverlayShape.ROUNDED
                OverlayShape.ROUNDED -> OverlayShape.SQUARE
                OverlayShape.SQUARE -> OverlayShape.CIRCLE
            }
            SettingsStore.setShape(next)
        }
        binding.btnFlip.setOnClickListener {
            SettingsStore.setLens(if (SettingsStore.lens.value == LensFacing.FRONT) LensFacing.BACK else LensFacing.FRONT)
        }
        binding.btnMinimize.setOnClickListener { toggleBubble() }
        binding.btnLock.setOnClickListener { SettingsStore.setLocked(!SettingsStore.locked.value) }
        binding.btnClose.setOnClickListener { onClosed() }

        binding.opacityBar.max = 100
        binding.opacityBar.progress = (SettingsStore.opacity.value * 100).toInt()
        binding.opacityBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) SettingsStore.setOpacity(progress / 100f)
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        applyVisuals()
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
        scope.launch { SettingsStore.windowScale.collect { updateWindowSize() } }
        scope.launch { SettingsStore.shape.collect { applyVisuals(); updateWindowSize() } }
        scope.launch { SettingsStore.opacity.collect { binding.previewView.alpha = it } }
        scope.launch { SettingsStore.mirrored.collect { applyVisuals() } }
        scope.launch { SettingsStore.locked.collect { applyLock() } }
        scope.launch { SettingsStore.lens.collect { bindCamera() } }   // 前后摄切换实时生效
        scope.launch { SettingsStore.recState.collectLatest { st -> applyRecordingVisibility(st) } }
    }

    private fun applyVisuals() {
        binding.previewView.scaleX = if (SettingsStore.mirrored.value) -1f else 1f
        binding.previewView.invalidateOutline()
        binding.btnMirror.alpha = if (SettingsStore.mirrored.value) 1f else 0.45f
        binding.btnLock.alpha = if (SettingsStore.locked.value) 1f else 0.45f
        binding.btnLock.setImageResource(if (SettingsStore.locked.value) R.drawable.ic_lock_closed else R.drawable.ic_lock_open)
    }

    private fun applyLock() {
        binding.root.post {
            applyVisuals()
            params.flags = if (SettingsStore.locked.value)
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            hideControlsNow()
            runCatching { wm.updateViewLayout(binding.root, params) }
        }
    }

    /** 录制中自动隐藏控制条;点按唤起的控制条 3 秒后自动收起。 */
    private fun applyRecordingVisibility(state: RecState) {
        binding.recDot.visibility = if (state != RecState.IDLE) View.VISIBLE else View.GONE
        if (state != RecState.IDLE) hideControlsNow()
    }

    private fun showControls() {
        if (inBubble) return
        binding.controlsBar.visibility = View.VISIBLE
        if (SettingsStore.recState.value != RecState.IDLE) {
            hideControlsRunnable?.let { binding.root.removeCallbacks(it) }
            hideControlsRunnable = Runnable { hideControlsNow() }.also { binding.root.postDelayed(it, 3000) }
        }
    }

    private fun hideControlsNow() {
        hideControlsRunnable?.let { binding.root.removeCallbacks(it) }
        hideControlsRunnable = null
        binding.controlsBar.visibility = View.GONE
    }

    private fun toggleBubble() {
        inBubble = !inBubble
        if (inBubble) {
            savedScaleBeforeBubble = SettingsStore.windowScale.value
            SettingsStore.setWindowScale(64f / (screenW / context.resources.displayMetrics.density))
            binding.controlsBar.visibility = View.GONE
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
        val w = (screenW * scale).toInt().coerceIn((72 * density).toInt(), (screenW * 0.85f).toInt())
        val h = (w * currentAspectHW()).toInt()
        params.width = w
        params.height = h
        clampPosition()
        runCatching { wm.updateViewLayout(binding.root, params) }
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
                if (!moved && !scaleDetector.isInProgress) {
                    when {
                        inBubble -> toggleBubble()   // 气泡状态:单击恢复
                        binding.controlsBar.visibility == View.VISIBLE -> hideControlsNow()
                        else -> showControls()
                    }
                }
                clampPosition()
                savePosition()
            }
        }
        if (moved) {
            clampPosition()
            runCatching { wm.updateViewLayout(binding.root, params) }
        }
        true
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

    fun destroy() {
        android.util.Log.d(TAG, "overlay destroy() called", Throwable("trace"))
        hideControlsRunnable?.let { binding.root.removeCallbacks(it) }
        runCatching { wm.removeView(binding.root) }
        SettingsStore.setOverlayActive(false)
    }
}
