# CampersonRecorder · 浮窗教学录屏

Android 应用:前置摄像头悬浮窗(可拖动/缩放/锁定),与屏幕一起录制成教学视频。

- 交互与 UX 设计见 [DESIGN.md](DESIGN.md)
- 技术要点:
  - 悬浮窗:`TYPE_APPLICATION_OVERLAY` + CameraX PreviewView(TextureView 模式,支持镜像/透明度/圆角裁剪)
  - 录屏:MediaProjection 虚拟显示器镜像整屏(悬浮窗天然入画)+ MediaRecorder(H264/AAC)
  - 输出:MediaStore → `Movies/浮窗教学录屏`,主界面可直接分享/删除
  - 前台服务单实例承载 camera|mediaProjection|microphone 三种类型,通知栏含 暂停/继续/停止/锁定

## 构建

```bash
./gradlew assembleDebug
# 产物: app/build/outputs/apk/debug/app-debug.apk
```

要求 JDK 17;compileSdk 35 / minSdk 26(Android 8.0+)。

## 安装运行

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

首次使用按引导授予:相机 → 悬浮窗("显示在其他应用上层")→(可选)麦克风、通知 →
点「开始教学录制」→ 系统弹投屏授权 → 3 秒倒计时 → 去演示即可。
