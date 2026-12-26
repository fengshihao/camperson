package com.camperson.recorder

import java.io.File

/** 极简文件日志:这台荣耀 ROM 屏蔽了应用 logcat,排障信息落到 getExternalFilesDir/debug.log,可被 adb 读取。 */
object FileLog {
    fun append(context: android.content.Context, line: String) {
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: return
            File(dir, "debug.log").appendText("${System.currentTimeMillis()} $line\n")
        }
    }
}
