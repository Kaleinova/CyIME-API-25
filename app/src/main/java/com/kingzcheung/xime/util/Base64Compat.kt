package com.kingzcheung.xime.util

import android.util.Base64

/**
 * `java.util.Base64` 是 API 26 才有的（core library desugaring 也不提供），minSdk 25 的机器上一调用就
 * `NoClassDefFoundError`。统一走 `android.util.Base64`（API 8 起），参数与原 java.util 用法一一对应。
 */
object Base64Compat {
    /** 等价于 `Base64.getEncoder().encodeToString(bytes)`（标准字母表、带填充）。 */
    fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    /** 等价于 `Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)`。 */
    fun encodeUrlSafe(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** 等价于 `Base64.getUrlDecoder().decode(text)`；缺填充也接受。 */
    fun decodeUrlSafe(text: String): ByteArray =
        Base64.decode(text, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    /** 等价于 `Base64.getDecoder().decode(text)`。 */
    fun decode(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
