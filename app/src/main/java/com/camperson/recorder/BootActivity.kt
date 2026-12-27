package com.camperson.recorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.camperson.recorder.settings.RecState
import com.camperson.recorder.settings.SettingsStore

/**
 * 桌面启动跳板:Theme.NoDisplay 全程不可见。
 * 权限齐 → 直接拉「整个屏幕」投屏授权 → 浮窗+控制菜单就绪(不开录)→ 延迟退出;
 * 浮窗已在运行 → 直接退出;缺权限 → 跳配置页引导。
 */
class BootActivity : AppCompatActivity() {

    private val mainHandler = Handler(Looper.getMainLooper())

    private val screenCaptureConsent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val mic = SettingsStore.micEnabled.value &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            // 就绪模式:只起浮窗+控制菜单,不开录;延迟 finish 让相机在「应用可见」窗口内完成绑定
            CaptureService.startRecording(this, result.resultCode, result.data!!, withOverlay = true, mic = mic, autoStart = false)
            Toast.makeText(this, "浮窗已就绪:点浮窗菜单上的红色键开始录制", Toast.LENGTH_SHORT).show()
            mainHandler.postDelayed({ finish() }, 1500)
        } else {
            Toast.makeText(this, "未授权屏幕录制", Toast.LENGTH_SHORT).show()
            MainActivity.openConfig(this)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SettingsStore.overlayActive.value || SettingsStore.recState.value != RecState.IDLE) {
            // 浮窗已在运行:解开锁定并重新打开控制菜单,同时进入录像页,避免只剩穿透浮窗
            CaptureService.send(this, CaptureService.ACTION_SHOW_CONTROLS)
            MainActivity.openConfig(this)
            finish()
            return
        }
        val overlayOk = Settings.canDrawOverlays(this)
        val cameraOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!overlayOk || !cameraOk) {
            Toast.makeText(this, "请先在页面里授权悬浮窗/相机权限", Toast.LENGTH_SHORT).show()
            MainActivity.openConfig(this)
            finish()
            return
        }
        screenCaptureConsent.launch(MainActivity.wholeScreenConsentIntent(this))
    }
}
