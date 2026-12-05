package com.kingzcheung.xime.util

import android.app.Application
import com.kingzcheung.xime.platform.AndroidPlatform
import java.io.File

/**
 * 当前进程名（主进程是包名，模型/语音进程带 `:asr` 之类后缀）。
 *
 * `Application.getProcessName()` 是 API 28 才有的静态方法：minSdk 25 的机器上直接调用会抛
 * `NoSuchMethodError`，表现为一启动就闪退（vivo X9 / Android 7.1 实测）。低版本退回读
 * `/proc/self/cmdline`（以 NUL 分隔），拿不到时返回 [fallback]。
 */
fun currentProcessName(fallback: String = ""): String {
    if (AndroidPlatform.applicationProcessName) {
        return runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: fallback
    }
    return runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }
        .getOrNull()?.takeIf { it.isNotEmpty() } ?: fallback
}
