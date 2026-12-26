package com.camperson.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.camperson.recorder.databinding.ActivityMainBinding
import com.camperson.recorder.record.RecordingsRepo
import com.camperson.recorder.settings.LensFacing
import com.camperson.recorder.settings.OverlayShape
import com.camperson.recorder.settings.RecResolution
import com.camperson.recorder.settings.RecState
import com.camperson.recorder.settings.SettingsStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_CONFIG = "open_config"   // 从浮窗菜单 ⚙ 进入:只当配置页,不触发桌面启动流程

        fun openConfig(context: android.content.Context) {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_OPEN_CONFIG, true)
            )
        }

        /** 系统授权框固定只给「整个屏幕」:单应用路径会触发后台 FGS 的 camera/mic 限制(已修过的 bug)。 */
        fun wholeScreenConsentIntent(activity: Activity): Intent {
            val mpm = activity.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            return if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            else
                mpm.createScreenCaptureIntent()
        }
    }

    private lateinit var binding: ActivityMainBinding
    private var pendingStartWithOverlay = true

    // 录像多选模式(批量分享/删除)
    private var selecting = false
    private val selectedUris = mutableSetOf<Uri>()

    private val mediaProjectionManager by lazy { getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager }

    // ---------- 权限 ----------

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) toast("没有相机权限,浮窗摄像头无法使用")
        refreshUi()
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        SettingsStore.setMicEnabled(if (granted) true else false)
        if (!granted) toast("未授予麦克风,录制将没有你的解说声")
        refreshUi()
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshUi() }
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshUi() }

    private val screenCaptureConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val withOverlay = pendingStartWithOverlay
            // 教学路径:授权后只进入「浮窗就绪」状态,录制由浮窗菜单上的 ● 触发(倒计时在那时才跑);
            // 仅录屏路径:授权后立即开录,保留 3 秒倒计时避免把点按钮录进去。
            // onActivityResult 在 onResume 之前派发,判「可见(STARTED)」而非 RESUMED。
            val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!withOverlay && SettingsStore.countdown.value && visible) countdownThenStart(result.resultCode, result.data!!)
            else {
                launchRecording(result.resultCode, result.data!!, withOverlay, autoStart = !withOverlay)
                if (withOverlay) finish()   // 浮窗+菜单已就绪:回到桌面,浮窗留在屏幕上
            }
        } else {
            toast("未授权屏幕录制")
        }
    }

    // ---------- 生命周期 ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // targetSdk 35 强制 edge-to-edge:内容让出系统栏区域
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setupActionButtons()
        setupSettingsWidgets()
        observeLiveState()
        // 桌面图标启动走 BootActivity 跳板(不可见,直接进浮窗就绪);这里只是配置页
    }

    /** 录制/浮窗状态变化时实时刷新界面(如从通知栏停止)。 */
    private fun observeLiveState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(
                    SettingsStore.recState, SettingsStore.overlayActive
                ) { rec, overlay -> rec to overlay }.collect { (rec, _) ->
                    refreshUi()
                    if (rec == RecState.IDLE) RecordingsRepo.refresh(this@MainActivity) { renderRecordings() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        RecordingsRepo.refresh(this) { renderRecordings() }
    }

    private fun renderRecordings() {
        binding.recordingsContainer.removeAllViews()
        val items = RecordingsRepo.items
        binding.recordingsEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.btnMultiSelect.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        binding.btnMultiSelect.text = if (selecting) "退出多选" else "多选"
        binding.batchBar.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.btnBatchShare.text = "分享(${selectedUris.size})"
        binding.btnBatchDelete.text = "删除(${selectedUris.size})"
        binding.btnBatchShare.isEnabled = selectedUris.isNotEmpty()
        binding.btnBatchDelete.isEnabled = selectedUris.isNotEmpty()
        binding.btnBatchShare.alpha = if (selectedUris.isNotEmpty()) 1f else 0.4f
        binding.btnBatchDelete.alpha = if (selectedUris.isNotEmpty()) 1f else 0.4f

        items.forEach { item ->
            val row = layoutInflater.inflate(R.layout.item_recording, binding.recordingsContainer, false)
            row.findViewById<TextView>(R.id.item_name).text = item.displayName
            row.findViewById<TextView>(R.id.item_meta).text = item.meta
            val check = row.findViewById<android.widget.CheckBox>(R.id.item_check)
            if (selecting) {
                check.visibility = View.VISIBLE
                check.isChecked = item.uri in selectedUris
                check.isClickable = false   // CheckBox 不可自行点击,事件透传给整行,否则会吞掉选择联动
                check.isFocusable = false
                row.findViewById<TextView>(R.id.item_play).visibility = View.GONE
                row.findViewById<TextView>(R.id.item_share).visibility = View.GONE
                row.findViewById<TextView>(R.id.item_delete).visibility = View.GONE
                row.setOnClickListener {
                    if (item.uri in selectedUris) selectedUris.remove(item.uri) else selectedUris.add(item.uri)
                    renderRecordings()
                }
            } else {
                row.setOnClickListener { RecordingsRepo.play(this, item.uri) }   // 整行点击 = 播放
                row.setOnLongClickListener {   // 长按直接进入多选并选中该条
                    selecting = true
                    selectedUris.add(item.uri)
                    renderRecordings()
                    true
                }
                row.findViewById<TextView>(R.id.item_play).setOnClickListener { RecordingsRepo.play(this, item.uri) }
                row.findViewById<TextView>(R.id.item_share).setOnClickListener { RecordingsRepo.share(this, item.uri) }
                row.findViewById<TextView>(R.id.item_delete).setOnClickListener { confirmDelete(listOf(item)) }
            }
            binding.recordingsContainer.addView(row)
        }
    }

    /** 删除确认(单个/批量共用)。 */
    private fun confirmDelete(toDelete: List<RecordingsRepo.Item>) {
        val msg = if (toDelete.size == 1) "删除「${toDelete[0].displayName}」?此操作不可恢复。"
                  else "删除选中的 ${toDelete.size} 个视频?此操作不可恢复。"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除视频")
            .setMessage(msg)
            .setPositiveButton("删除") { _, _ ->
                RecordingsRepo.deleteAll(this, toDelete.map { it.uri }) {
                    selectedUris.clear()
                    selecting = false
                    RecordingsRepo.refresh(this) { renderRecordings() }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 开始/停止按钮 ----------

    private fun setupActionButtons() {
        binding.btnStartTutorial.setOnClickListener {
            pendingStartWithOverlay = true
            beginRecordFlow()
        }
        binding.btnRecordOnly.setOnClickListener {
            pendingStartWithOverlay = false
            beginRecordFlow()
        }
        binding.btnOverlayOnly.setOnClickListener { startOverlayOnly() }
        binding.btnStopAll.setOnClickListener {
            CaptureService.send(this, CaptureService.ACTION_EXIT_ALL)   // 存盘+关浮窗+释放投屏+退出
        }

        // 录像多选批量操作
        binding.btnMultiSelect.setOnClickListener {
            selecting = !selecting
            if (!selecting) selectedUris.clear()
            renderRecordings()
        }
        binding.btnBatchShare.setOnClickListener {
            if (selectedUris.isNotEmpty()) RecordingsRepo.shareMultiple(this, selectedUris.toList())
        }
        binding.btnBatchDelete.setOnClickListener {
            val toDelete = RecordingsRepo.items.filter { it.uri in selectedUris }
            if (toDelete.isNotEmpty()) confirmDelete(toDelete)
        }
    }

    private fun beginRecordFlow() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED &&
            SettingsStore.overlayActive.value == false) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            toast("先允许相机权限,下一步继续")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (SettingsStore.micEnabled.value &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            toast("需要麦克风权限用于解说;拒绝则录制无声")
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            gotoOverlaySettings()
            toast("请打开「允许显示在其他应用上层」后返回")
            return
        }
        screenCaptureConsent.launch(createScreenCaptureIntent())
    }

    /** 系统授权框固定整个屏幕(原因见 wholeScreenConsentIntent 注释)。 */
    private fun createScreenCaptureIntent(): Intent = wholeScreenConsentIntent(this)

    private fun startOverlayOnly() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            gotoOverlaySettings()
            return
        }
        CaptureService.startOverlay(this)
    }

    private fun gotoOverlaySettings() {
        overlayPermission.launch(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun countdownThenStart(resultCode: Int, data: Intent) {
        val dialog = AlertDialog.Builder(this)
            .setView(R.layout.dialog_countdown)
            .setCancelable(false)
            .create()
        dialog.show()
        lifecycleScope.launch {
            val tv = dialog.findViewById<TextView>(R.id.countdown_text)
            for (i in 3 downTo 1) {
                tv?.text = "$i"
                delay(1000)
            }
            dialog.dismiss()
            launchRecording(resultCode, data, withOverlay = false, autoStart = true)
        }
    }

    private fun launchRecording(resultCode: Int, data: Intent, withOverlay: Boolean, autoStart: Boolean) {
        val mic = SettingsStore.micEnabled.value && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        CaptureService.startRecording(this, resultCode, data, withOverlay, mic, autoStart)
        if (withOverlay) toast("浮窗已就绪:点浮窗菜单上的红色键开始录制")
        else toast("开始录制屏幕")
    }

    // ---------- 设置面板 ----------

    private fun setupSettingsWidgets() {
        // 浮窗大小:连续滑条(捏合缩放会产生任意值,不能用 stepSize)
        binding.sliderSize.valueFrom = 0.12f
        binding.sliderSize.valueTo = 0.6f
        binding.sliderSize.value = SettingsStore.windowScale.value.coerceIn(0.12f, 0.6f)
        binding.sliderSize.addOnChangeListener { _, v, fromUser -> if (fromUser) SettingsStore.setWindowScale(v) }

        // 透明度:0.05 步进,初始值必须吸附到网格,否则 Material Slider 会抛异常
        binding.sliderOpacity.valueFrom = 0.25f
        binding.sliderOpacity.valueTo = 1f
        binding.sliderOpacity.stepSize = 0.05f
        binding.sliderOpacity.value = snapToStep(SettingsStore.opacity.value)
        binding.sliderOpacity.addOnChangeListener { _, v, fromUser -> if (fromUser) SettingsStore.setOpacity(v) }

        // 形状
        bindToggle(binding.chipShape, SettingsStore.shape.value.name)
        binding.chipShape.addOnButtonCheckedListener { _, id, checked ->
            if (checked) when (id) {
                R.id.shape_circle -> SettingsStore.setShape(OverlayShape.CIRCLE)
                R.id.shape_rounded -> SettingsStore.setShape(OverlayShape.ROUNDED)
                R.id.shape_square -> SettingsStore.setShape(OverlayShape.SQUARE)
            }
        }

        // 摄像头朝向
        binding.chipLens.check(if (SettingsStore.lens.value == LensFacing.FRONT) R.id.lens_front else R.id.lens_back)
        binding.chipLens.addOnButtonCheckedListener { _, id, checked ->
            if (checked) SettingsStore.setLens(if (id == R.id.lens_front) LensFacing.FRONT else LensFacing.BACK)
        }

        binding.switchMirror.isChecked = SettingsStore.mirrored.value
        binding.switchMirror.setOnCheckedChangeListener { _, c -> SettingsStore.setMirrored(c) }
        binding.switchLock.isChecked = SettingsStore.locked.value
        binding.switchLock.setOnCheckedChangeListener { _, c -> SettingsStore.setLocked(c) }

        // 录制参数
        binding.chipRes.check(when (SettingsStore.resolution.value) {
            RecResolution.ORIGINAL -> R.id.res_original
            RecResolution.FHD_1080 -> R.id.res_1080
            RecResolution.HD_720 -> R.id.res_720
        })
        binding.chipRes.addOnButtonCheckedListener { _, id, checked ->
            if (checked) SettingsStore.setResolution(when (id) {
                R.id.res_original -> RecResolution.ORIGINAL
                R.id.res_1080 -> RecResolution.FHD_1080
                else -> RecResolution.HD_720
            })
        }

        binding.chipFps.check(if (SettingsStore.fps.value == 60) R.id.fps_60 else R.id.fps_30)
        binding.chipFps.addOnButtonCheckedListener { _, id, checked ->
            if (checked) SettingsStore.setFps(if (id == R.id.fps_60) 60 else 30)
        }

        binding.sliderBitrate.valueFrom = 2f
        binding.sliderBitrate.valueTo = 30f
        binding.sliderBitrate.stepSize = 1f
        binding.sliderBitrate.value = SettingsStore.bitrateMbps.value.toFloat()
        binding.sliderBitrate.setLabelFormatter { "${it.toInt()} Mbps" }
        binding.sliderBitrate.addOnChangeListener { _, v, fromUser -> if (fromUser) SettingsStore.setBitrateMbps(v.toInt()) }

        binding.switchMic.isChecked = SettingsStore.micEnabled.value
        binding.switchMic.setOnCheckedChangeListener { _, c ->
            if (c && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                binding.switchMic.isChecked = false
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            } else SettingsStore.setMicEnabled(c)
        }
        binding.switchCountdown.isChecked = SettingsStore.countdown.value
        binding.switchCountdown.setOnCheckedChangeListener { _, c -> SettingsStore.setCountdown(c) }
    }

    /** 把任意值吸附到 0.25f 起点、0.05 步进的网格上。 */
    private fun snapToStep(v: Float): Float {
        val from = 0.25f
        val step = 0.05f
        val snapped = from + Math.round((v - from) / step) * step
        return snapped.coerceIn(from, 1f)
    }

    private fun bindToggle(group: com.google.android.material.button.MaterialButtonToggleGroup, name: String) {
        group.check(when (name) {
            "CIRCLE" -> R.id.shape_circle
            "SQUARE" -> R.id.shape_square
            else -> R.id.shape_rounded
        })
    }

    // ---------- 状态刷新 ----------

    private fun refreshUi() {
        val overlayGranted = Settings.canDrawOverlays(this)
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifGranted = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        bindPermRow(binding.permOverlay.root, overlayGranted, "悬浮窗权限")
        bindPermRow(binding.permCamera.root, cameraGranted, "相机权限")
        bindPermRow(binding.permMic.root, micGranted, "麦克风(解说)")
        bindPermRow(binding.permNotif.root, notifGranted, "通知(用于控制录制)")

        binding.permCard.visibility =
            if (overlayGranted && cameraGranted && notifGranted) View.GONE else View.VISIBLE

        val recActive = SettingsStore.recState.value != RecState.IDLE
        val overlayActive = SettingsStore.overlayActive.value
        binding.btnStartTutorial.isEnabled = !recActive && !overlayActive   // 浮窗已就绪时无需再进
        binding.btnRecordOnly.isEnabled = !recActive
        binding.btnOverlayOnly.isEnabled = !overlayActive
        binding.btnStopAll.visibility = if (recActive || overlayActive) View.VISIBLE else View.GONE

        binding.statusLine.text = when {
            recActive && overlayActive -> "● 录制中 · 浮窗运行中"
            recActive -> "● 录制中"
            overlayActive && SettingsStore.projectionReady.value -> "○ 浮窗就绪 · 点浮窗菜单上的 ● 开始录制"
            overlayActive -> "○ 浮窗摄像头运行中"
            else -> "待机"
        }
        binding.statusLine.setTextColor(
            ContextCompat.getColor(this, if (recActive) R.color.rec_red else R.color.gray_text)
        )
    }

    private fun bindPermRow(row: View, granted: Boolean, label: String) {
        row.findViewById<TextView>(R.id.perm_label).text = label
        val status = row.findViewById<TextView>(R.id.perm_status)
        status.text = if (granted) "已授权 ✓" else "未授权,点击授权"
        status.setTextColor(ContextCompat.getColor(this, if (granted) R.color.green_ok else R.color.rec_red))
        row.findViewById<View>(R.id.perm_btn).visibility = if (granted) View.GONE else View.VISIBLE
        row.setOnClickListener {
            when (row.id) {
                R.id.perm_overlay -> gotoOverlaySettings()
                R.id.perm_camera -> cameraPermission.launch(Manifest.permission.CAMERA)
                R.id.perm_mic -> micPermission.launch(Manifest.permission.RECORD_AUDIO)
                R.id.perm_notif -> if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
