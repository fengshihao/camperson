#!/bin/bash
# 编译 → 安装 → 打开主页面,一条龙
set -e
cd "$(dirname "$0")"

adb get-state >/dev/null 2>&1 || { echo "✗ 没有已连接的设备"; exit 1; }

echo "▸ 编译..."
./gradlew :app:assembleDebug -q

echo "▸ 安装..."
adb install -r app/build/outputs/apk/debug/app-debug.apk

echo "▸ 启动浮窗入口..."
adb shell am force-stop com.camperson.recorder
adb shell am start -n com.camperson.recorder/.BootActivity

echo "✓ 完成"
