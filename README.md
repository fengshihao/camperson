# CampersonRecorder · 浮窗教学录屏

Android 应用:前置摄像头悬浮窗(可拖动/缩放/锁定),与屏幕一起录制成教学视频。锁定后摄像头窗口触摸穿透,旁边保留可点的解锁按钮。

- 交互与 UX 设计见 [DESIGN.md](DESIGN.md)
- 技术要点:
  - 点图标后直接进入浮窗 + 控制菜单
  - 悬浮窗:`TYPE_APPLICATION_OVERLAY` + CameraX PreviewView
  - 录屏:整屏 MediaProjection;虚拟屏用编码 Surface 创建,避免黑屏
  - 输出:MediaStore → `Movies/浮窗教学录屏`;录完后浮窗卡片和通知栏给出文件名与目录
  - 前台服务承载 camera|mediaProjection|microphone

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

首次使用授予相机和悬浮窗权限后,点图标完成整屏录制授权。浮窗菜单红色键开始录制。结束后打开保存卡片即可查看文件。
