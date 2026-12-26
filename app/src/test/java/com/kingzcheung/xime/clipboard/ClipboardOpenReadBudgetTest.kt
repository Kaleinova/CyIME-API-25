package com.kingzcheung.xime.clipboard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android 7.x 读不到剪贴板复制时间（clipTimestamp 恒为 0）：同一条内容的补读次数要在键盘收起后重置，
 * 否则用完两次后复制新内容也不会再补读；新系统靠新的 timestamp 自动换预算。
 */
class ClipboardOpenReadBudgetTest {
    private fun read(budget: ClipboardOpenReadBudget, timestamp: Long, boardOpened: Boolean = false): Boolean {
        val allowed = budget.allowsRead(timestamp, boardOpened)
        if (allowed) budget.recordRead(timestamp)
        return allowed
    }

    @Test fun oldSystemReadsTwiceThenStopsWithinOneKeyboardSession() {
        val budget = ClipboardOpenReadBudget(maxTries = 2)
        assertTrue(read(budget, 0L))
        assertTrue(read(budget, 0L))
        assertFalse(read(budget, 0L))
    }

    @Test fun hidingTheKeyboardRestoresTheBudgetForTheNextOpen() {
        val budget = ClipboardOpenReadBudget(maxTries = 2)
        assertTrue(read(budget, 0L))
        assertTrue(read(budget, 0L))
        assertFalse(read(budget, 0L))
        // 键盘真正收起：下一次弹出重新算一次会话
        budget.reset()
        assertTrue(read(budget, 0L))
    }

    @Test fun aNewCopyTimestampGetsItsOwnBudget() {
        val budget = ClipboardOpenReadBudget(maxTries = 2)
        assertTrue(read(budget, 100L))
        assertTrue(read(budget, 100L))
        assertFalse(read(budget, 100L))
        // 新系统复制产生新的时间戳，换一条就重新给两次机会
        assertTrue(read(budget, 200L))
    }

    @Test fun openingTheBoardIgnoresTheKeyboardBudget() {
        val budget = ClipboardOpenReadBudget(maxTries = 2)
        assertTrue(read(budget, 0L))
        assertTrue(read(budget, 0L))
        assertFalse(read(budget, 0L))
        // 用户主动打开剪贴板面板就是要看刚复制的，不受弹出键盘的补读次数限制
        assertTrue(budget.allowsRead(0L, boardOpened = true))
    }

    @Test fun resetDoesNotForgetWhichCopyWasReadOnNewerSystems() {
        val budget = ClipboardOpenReadBudget(maxTries = 2)
        assertTrue(read(budget, 100L))
        budget.reset()
        // 重置只恢复次数；同一条旧复制是否再读仍由 shouldReadOnOpen 按时间戳判断
        assertTrue(budget.allowsRead(100L, boardOpened = false))
        assertFalse(ClipboardManager.shouldReadOnOpen(100L, 100L, 1_000_000L, smsCode = false,
            plainText = true, missed = false))
    }
}
