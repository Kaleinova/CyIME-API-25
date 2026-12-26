package com.kingzcheung.xime.clipboard

/**
 * 弹出键盘时同一条复制的补读次数预算。
 *
 * 新系统每次复制带新的 timestamp，换一条计数自动清零；Android 7.x 读不到复制时间
 * （[clipTimestamp] 恒为 0），时间永远不变，预算用完后再也不会补读。键盘真正收起时调用 [reset]，
 * 下一次弹出重新给一次补读机会。
 */
internal class ClipboardOpenReadBudget(private val maxTries: Int = ClipboardManager.OPEN_READ_TRIES) {
    private var triedClip = -1L
    private var tries = 0

    private fun followClip(timestamp: Long) {
        if (timestamp != triedClip) {
            triedClip = timestamp
            tries = 0
        }
    }

    /** 这次弹出键盘还允不允许补读这条；用户主动打开剪贴板面板（[boardOpened]）不受次数限制。 */
    fun allowsRead(timestamp: Long, boardOpened: Boolean): Boolean {
        followClip(timestamp)
        return boardOpened || tries < maxTries
    }

    /** 这一次确实去读了才记一次（[ClipboardManager.readMissedCopy] 在 shouldReadOnOpen 通过后才调用）。 */
    fun recordRead(timestamp: Long) {
        followClip(timestamp)
        tries++
    }

    /** 键盘真正收起：本次弹出会话结束，下一次弹出重新获得补读预算。 */
    fun reset() {
        triedClip = -1L
        tries = 0
    }
}
