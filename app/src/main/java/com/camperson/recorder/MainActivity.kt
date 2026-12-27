package com.camperson.recorder

import android.Manifest
import android.app.Activity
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
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_CONFIG = "open_config"

        fun openConfig(context: android.content.Context) {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_OPEN_CONFIG, true)
            )
        }

        fun wholeScreenConsentIntent(activity: Activity): Intent {
            val mpm = activity.getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            return if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else
                mpm.createScreenCaptureIntent()
        }
    }

    private lateinit var binding: ActivityMainBinding
    private var selecting = false
    private val selectedUris = mutableSetOf<Uri>()
    private var showingSettings = false

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) toast("没有相机权限")
        refreshUi()
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        SettingsStore.setMicEnabled(granted)
        if (!granted) toast("未授予麦克风")
        refreshUi()
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshUi() }
    private val mediaPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        RecordingsRepo.refresh(this) { renderRecordings() }
    }
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshUi() }

    private val screenCaptureConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val mic = SettingsStore.micEnabled.value &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            CaptureService.startRecording(this, result.resultCode, result.data!!, withOverlay = true, mic = mic, autoStart = false)
            finish()
        } else {
            toast("未授权屏幕录制")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setupTabs()
        setupActionButtons()
        setupSettingsWidgets()
        observeLiveState()
        maybePlayFromIntent(intent)
        requestMediaPermissionIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        maybePlayFromIntent(intent)
    }

    private fun maybePlayFromIntent(intent: Intent?) {
        val raw = intent?.getStringExtra(CaptureService.EXTRA_PLAY_URI) ?: return
        RecordingsRepo.play(this, Uri.parse(raw))
    }

    private fun requestMediaPermissionIfNeeded() {
        val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT >= 33 || Build.VERSION.SDK_INT < 29) {
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                mediaPermission.launch(perm)
            }
        }
    }

    private fun setupTabs() {
        binding.tabFiles.setOnClickListener { showTab(false) }
        binding.tabSettings.setOnClickListener { showTab(true) }
        showTab(false)
    }

    private fun showTab(settings: Boolean) {
        showingSettings = settings
        binding.panelFiles.visibility = if (settings) View.GONE else View.VISIBLE
        binding.panelSettings.visibility = if (settings) View.VISIBLE else View.GONE
        binding.tabFiles.isSelected = !settings
        binding.tabSettings.isSelected = settings
        binding.tabFiles.setTextColor(ContextCompat.getColor(this, if (settings) R.color.gray_text else R.color.text))
        binding.tabSettings.setTextColor(ContextCompat.getColor(this, if (settings) R.color.text else R.color.gray_text))
        binding.tabFiles.setTypeface(null, if (settings) android.graphics.Typeface.NORMAL else android.graphics.Typeface.BOLD)
        binding.tabSettings.setTypeface(null, if (settings) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun observeLiveState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                kotlinx.coroutines.flow.combine(
                    SettingsStore.recState, SettingsStore.overlayActive, SettingsStore.lastSavedUri
                ) { rec, overlay, saved -> Triple(rec, overlay, saved) }.collect {
                    refreshUi()
                    if (it.first == RecState.IDLE) RecordingsRepo.refresh(this@MainActivity) { renderRecordings() }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        RecordingsRepo.refresh(this) { renderRecordings() }
    }

    private fun renderSavedCard() {
        val uri = SettingsStore.lastSavedUri.value
        val name = SettingsStore.lastSavedName.value
        if (uri.isNullOrBlank() || name.isNullOrBlank()) {
            binding.savedCard.visibility = View.GONE
            return
        }
        binding.savedCard.visibility = View.VISIBLE
        binding.savedName.text = name
        binding.savedPath.text = RecordingsRepo.folderLabel(this)
        val parsed = Uri.parse(uri)
        binding.btnSavedPlay.setOnClickListener { RecordingsRepo.play(this, parsed) }
        binding.btnSavedShare.setOnClickListener { RecordingsRepo.share(this, parsed) }
        binding.savedCard.setOnClickListener { RecordingsRepo.play(this, parsed) }
    }

    private fun renderRecordings() {
        renderSavedCard()
        binding.folderPath.text = RecordingsRepo.folderLabel(this)
        binding.recordingsContainer.removeAllViews()
        val items = RecordingsRepo.items
        binding.recordingsEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        binding.btnMultiSelect.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        binding.btnMultiSelect.text = if (selecting) "完成" else "多选"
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
            row.findViewById<TextView>(R.id.item_meta).text = "${item.meta} · ${RecordingsRepo.folderLabel(this)}"
            val check = row.findViewById<android.widget.CheckBox>(R.id.item_check)
            if (selecting) {
                check.visibility = View.VISIBLE
                check.isChecked = item.uri in selectedUris
                check.isClickable = false
                check.isFocusable = false
                row.findViewById<TextView>(R.id.item_play).visibility = View.GONE
                row.findViewById<TextView>(R.id.item_share).visibility = View.GONE
                row.findViewById<TextView>(R.id.item_delete).visibility = View.GONE
                row.setOnClickListener {
                    if (item.uri in selectedUris) selectedUris.remove(item.uri) else selectedUris.add(item.uri)
                    renderRecordings()
                }
            } else {
                row.setOnClickListener { RecordingsRepo.play(this, item.uri) }
                row.setOnLongClickListener {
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

    private fun confirmDelete(toDelete: List<RecordingsRepo.Item>) {
        val msg = if (toDelete.size == 1) "删除「${toDelete[0].displayName}」?"
        else "删除选中的 ${toDelete.size} 个视频?"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除")
            .setMessage(msg)
            .setPositiveButton("删除") { _, _ ->
                RecordingsRepo.deleteAll(this, toDelete.map { it.uri }) {
                    selectedUris.clear()
                    selecting = false
                    if (toDelete.any { it.uri.toString() == SettingsStore.lastSavedUri.value }) {
                        SettingsStore.setLastSaved(null, null)
                    }
                    RecordingsRepo.refresh(this) { renderRecordings() }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun setupActionButtons() {
        binding.btnOpenOverlay.setOnClickListener { beginReadyFlow() }
        binding.btnStopAll.setOnClickListener {
            CaptureService.send(this, CaptureService.ACTION_EXIT_ALL)
        }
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

    private fun beginReadyFlow() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (SettingsStore.micEnabled.value &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            gotoOverlaySettings()
            return
        }
        screenCaptureConsent.launch(wholeScreenConsentIntent(this))
    }

    private fun gotoOverlaySettings() {
        overlayPermission.launch(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        )
    }

    private fun setupSettingsWidgets() {
        binding.sliderSize.valueFrom = 0.12f
        binding.sliderSize.valueTo = 0.6f
        binding.sliderSize.value = SettingsStore.windowScale.value.coerceIn(0.12f, 0.6f)
        binding.sliderSize.addOnChangeListener { _, v, fromUser -> if (fromUser) SettingsStore.setWindowScale(v) }

        binding.sliderOpacity.valueFrom = 0.25f
        binding.sliderOpacity.valueTo = 1f
        binding.sliderOpacity.stepSize = 0.05f
        binding.sliderOpacity.value = snapToStep(SettingsStore.opacity.value)
        binding.sliderOpacity.addOnChangeListener { _, v, fromUser -> if (fromUser) SettingsStore.setOpacity(v) }

        bindToggle(binding.chipShape, SettingsStore.shape.value.name)
        binding.chipShape.addOnButtonCheckedListener { _, id, checked ->
            if (checked) when (id) {
                R.id.shape_circle -> SettingsStore.setShape(OverlayShape.CIRCLE)
                R.id.shape_rounded -> SettingsStore.setShape(OverlayShape.ROUNDED)
                R.id.shape_square -> SettingsStore.setShape(OverlayShape.SQUARE)
            }
        }

        binding.chipLens.check(if (SettingsStore.lens.value == LensFacing.FRONT) R.id.lens_front else R.id.lens_back)
        binding.chipLens.addOnButtonCheckedListener { _, id, checked ->
            if (checked) SettingsStore.setLens(if (id == R.id.lens_front) LensFacing.FRONT else LensFacing.BACK)
        }

        binding.switchMirror.isChecked = SettingsStore.mirrored.value
        binding.switchMirror.setOnCheckedChangeListener { _, c -> SettingsStore.setMirrored(c) }
        binding.switchLock.isChecked = SettingsStore.locked.value
        binding.switchLock.setOnCheckedChangeListener { _, c -> SettingsStore.setLocked(c) }

        binding.chipRes.check(
            when (SettingsStore.resolution.value) {
                RecResolution.ORIGINAL -> R.id.res_original
                RecResolution.FHD_1080 -> R.id.res_1080
                RecResolution.HD_720 -> R.id.res_720
            }
        )
        binding.chipRes.addOnButtonCheckedListener { _, id, checked ->
            if (checked) SettingsStore.setResolution(
                when (id) {
                    R.id.res_original -> RecResolution.ORIGINAL
                    R.id.res_1080 -> RecResolution.FHD_1080
                    else -> RecResolution.HD_720
                }
            )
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

    private fun snapToStep(v: Float): Float {
        val from = 0.25f
        val step = 0.05f
        val snapped = from + Math.round((v - from) / step) * step
        return snapped.coerceIn(from, 1f)
    }

    private fun bindToggle(group: com.google.android.material.button.MaterialButtonToggleGroup, name: String) {
        group.check(
            when (name) {
                "CIRCLE" -> R.id.shape_circle
                "SQUARE" -> R.id.shape_square
                else -> R.id.shape_rounded
            }
        )
    }

    private fun refreshUi() {
        val overlayGranted = Settings.canDrawOverlays(this)
        val cameraGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        bindPermRow(binding.permOverlay.root, overlayGranted, "悬浮窗")
        bindPermRow(binding.permCamera.root, cameraGranted, "相机")
        bindPermRow(binding.permMic.root, micGranted, "麦克风")
        bindPermRow(binding.permNotif.root, notifGranted, "通知")

        binding.permCard.visibility =
            if (overlayGranted && cameraGranted && notifGranted) View.GONE else View.VISIBLE

        val recActive = SettingsStore.recState.value != RecState.IDLE
        val overlayActive = SettingsStore.overlayActive.value
        binding.btnOpenOverlay.visibility = if (overlayActive) View.GONE else View.VISIBLE
        binding.btnStopAll.visibility = if (recActive || overlayActive) View.VISIBLE else View.GONE
        val stopLp = binding.btnStopAll.layoutParams as android.widget.LinearLayout.LayoutParams
        stopLp.marginStart = if (overlayActive) 0 else (8 * resources.displayMetrics.density).toInt()
        binding.btnStopAll.layoutParams = stopLp

        binding.statusLine.text = when {
            recActive && overlayActive -> "录制中"
            recActive -> "录制中"
            overlayActive && SettingsStore.projectionReady.value -> "就绪"
            overlayActive -> "浮窗中"
            else -> "待机"
        }
        binding.statusLine.setTextColor(
            ContextCompat.getColor(this, if (recActive) R.color.rec_red else R.color.gray_text)
        )
        renderSavedCard()
    }

    private fun bindPermRow(row: View, granted: Boolean, label: String) {
        row.findViewById<TextView>(R.id.perm_label).text = label
        val status = row.findViewById<TextView>(R.id.perm_status)
        status.text = if (granted) "已开" else "授权"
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
