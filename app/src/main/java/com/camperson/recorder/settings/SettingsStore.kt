package com.camperson.recorder.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class OverlayShape { CIRCLE, ROUNDED, SQUARE }
enum class LensFacing { FRONT, BACK }
enum class RecResolution { ORIGINAL, FHD_1080, HD_720 }
enum class RecState { IDLE, RECORDING, PAUSED }

/** 前置摄像头浮窗 / 录制的全部可调参数。UI 改这里,浮窗服务实时响应。 */
object SettingsStore {

    private lateinit var prefs: SharedPreferences

    // ---------- 浮窗外观 ----------
    private val _windowScale = MutableStateFlow(0.26f)        // 窗口宽 = 屏宽 * scale
    private val _opacity = MutableStateFlow(0.92f)            // 预览不透明度
    private val _shape = MutableStateFlow(OverlayShape.ROUNDED)
    private val _mirrored = MutableStateFlow(true)            // 前摄默认镜像(照镜子习惯)
    private val _lens = MutableStateFlow(LensFacing.FRONT)
    private val _locked = MutableStateFlow(false)             // 锁定后窗口不挡操作

    // ---------- 录制参数 ----------
    private val _resolution = MutableStateFlow(RecResolution.FHD_1080)
    private val _fps = MutableStateFlow(30)
    private val _bitrateMbps = MutableStateFlow(12)
    private val _micEnabled = MutableStateFlow(true)
    private val _countdown = MutableStateFlow(true)           // 开始前 3 秒倒计时(避免把点按钮录进去)

    // ---------- 运行时状态(不持久化) ----------
    private val _overlayActive = MutableStateFlow(false)
    private val _recState = MutableStateFlow(RecState.IDLE)
    private val _projectionReady = MutableStateFlow(false)   // 投屏凭据仍有效,可免授权开下一段
    private val _lastSavedUri = MutableStateFlow<String?>(null)
    private val _lastSavedName = MutableStateFlow<String?>(null)

    // 浮窗位置(屏幕比例),由 OverlayController 读写
    var posFx: Float
        get() = prefs.getFloat("pos_fx", 0.62f)
        set(v) = prefs.edit().putFloat("pos_fx", v).apply()
    var posFy: Float
        get() = prefs.getFloat("pos_fy", 0.06f)
        set(v) = prefs.edit().putFloat("pos_fy", v).apply()

    val windowScale: StateFlow<Float> = _windowScale
    val opacity: StateFlow<Float> = _opacity
    val shape: StateFlow<OverlayShape> = _shape
    val mirrored: StateFlow<Boolean> = _mirrored
    val lens: StateFlow<LensFacing> = _lens
    val locked: StateFlow<Boolean> = _locked
    val resolution: StateFlow<RecResolution> = _resolution
    val fps: StateFlow<Int> = _fps
    val bitrateMbps: StateFlow<Int> = _bitrateMbps
    val micEnabled: StateFlow<Boolean> = _micEnabled
    val countdown: StateFlow<Boolean> = _countdown
    val overlayActive: StateFlow<Boolean> = _overlayActive
    val recState: StateFlow<RecState> = _recState
    val projectionReady: StateFlow<Boolean> = _projectionReady
    val lastSavedUri: StateFlow<String?> = _lastSavedUri
    val lastSavedName: StateFlow<String?> = _lastSavedName

    fun init(context: Context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _windowScale.value = prefs.getFloat("window_scale", 0.26f)
        _opacity.value = prefs.getFloat("opacity", 0.92f)
        _shape.value = prefs.getString("shape", null)?.let { runCatching { OverlayShape.valueOf(it) }.getOrNull() } ?: OverlayShape.ROUNDED
        _mirrored.value = prefs.getBoolean("mirrored", true)
        _lens.value = prefs.getString("lens", null)?.let { runCatching { LensFacing.valueOf(it) }.getOrNull() } ?: LensFacing.FRONT
        // 锁定只在当前浮窗会话内有效。跨启动保留会让桌面图标进来后只剩穿透浮窗,无法操作。
        _locked.value = false
        if (prefs.contains("locked")) prefs.edit().remove("locked").apply()
        _resolution.value = prefs.getString("resolution", null)?.let { runCatching { RecResolution.valueOf(it) }.getOrNull() } ?: RecResolution.FHD_1080
        _fps.value = prefs.getInt("fps", 30)
        _bitrateMbps.value = prefs.getInt("bitrate_mbps", 12)
        _micEnabled.value = prefs.getBoolean("mic", true)
        _countdown.value = prefs.getBoolean("countdown", true)
        _lastSavedUri.value = prefs.getString("last_saved_uri", null)
        _lastSavedName.value = prefs.getString("last_saved_name", null)
    }

    fun setWindowScale(v: Float) { _windowScale.value = v.coerceIn(0.12f, 0.6f); prefs.edit().putFloat("window_scale", _windowScale.value).apply() }
    fun setOpacity(v: Float) { _opacity.value = v.coerceIn(0.25f, 1f); prefs.edit().putFloat("opacity", _opacity.value).apply() }
    fun setShape(v: OverlayShape) { _shape.value = v; prefs.edit().putString("shape", v.name).apply() }
    fun setMirrored(v: Boolean) { _mirrored.value = v; prefs.edit().putBoolean("mirrored", v).apply() }
    fun setLens(v: LensFacing) { _lens.value = v; prefs.edit().putString("lens", v.name).apply() }
    fun setLocked(v: Boolean) { _locked.value = v }
    fun setResolution(v: RecResolution) { _resolution.value = v; prefs.edit().putString("resolution", v.name).apply() }
    fun setFps(v: Int) { _fps.value = v; prefs.edit().putInt("fps", v).apply() }
    fun setBitrateMbps(v: Int) { _bitrateMbps.value = v.coerceIn(2, 30); prefs.edit().putInt("bitrate_mbps", _bitrateMbps.value).apply() }
    fun setMicEnabled(v: Boolean) { _micEnabled.value = v; prefs.edit().putBoolean("mic", v).apply() }
    fun setCountdown(v: Boolean) { _countdown.value = v; prefs.edit().putBoolean("countdown", v).apply() }

    fun setOverlayActive(v: Boolean) { _overlayActive.value = v }
    fun setRecState(v: RecState) { _recState.value = v }
    fun setProjectionReady(v: Boolean) { _projectionReady.value = v }

    fun setLastSaved(uri: String?, name: String?) {
        _lastSavedUri.value = uri
        _lastSavedName.value = name
        prefs.edit()
            .putString("last_saved_uri", uri)
            .putString("last_saved_name", name)
            .apply()
    }
}
