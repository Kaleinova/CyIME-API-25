package com.kingzcheung.xime.clipboard

import android.content.ClipDescription
import com.kingzcheung.xime.platform.AndroidPlatform

/**
 * 系统给这条剪贴板内容记的复制时间（毫秒）。`ClipDescription.getTimestamp()` 是 API 26 的成员，
 * 更老的系统（如 Android 7.1）读不到，返回 0 表示「时间未知」。
 *
 * 0 在调用处按「不知道是哪一条」处理：弹出键盘时最多补读一两次，打开剪贴板面板时照常读。
 * 直接读 `description.timestamp` 会在旧系统上抛 NoSuchMethodError，键盘进程直接挂掉。
 */
internal fun ClipDescription?.clipTimestamp(): Long =
    if (AndroidPlatform.clipTimestamps) this?.timestamp ?: 0L else 0L
