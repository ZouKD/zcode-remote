package dev.zcode.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class NotifierTest {

    @Test
    fun truncate_short_title_unchanged() {
        assertEquals("修复通知", Notifier.truncateTitle("修复通知"))
    }

    @Test
    fun truncate_exactly_max_unchanged() {
        val s = "一".repeat(Notifier.SESSION_TITLE_MAX)
        assertEquals(s, Notifier.truncateTitle(s))
    }

    @Test
    fun truncate_over_max_appends_ellipsis() {
        val s = "一".repeat(Notifier.SESSION_TITLE_MAX + 1)
        val out = Notifier.truncateTitle(s)
        assertEquals(Notifier.SESSION_TITLE_MAX + 1, out.length)
        assertEquals("一".repeat(Notifier.SESSION_TITLE_MAX) + "…", out)
    }

    @Test
    fun truncate_empty_unchanged() {
        assertEquals("", Notifier.truncateTitle(""))
    }

    @Test
    fun truncate_mixed_ascii_and_cjk() {
        // 中英混排按字符数计，不按字节数
        val s = "fix 安卓通知 title 截断问题"
        val out = Notifier.truncateTitle(s, max = 10)
        assertEquals("fix 安卓通知 t…", out)
    }

    @Test
    fun truncate_does_not_split_emoji_surrogate_pair() {
        // emoji 占两个 UTF-16 单元，截断不能劈成半个字符
        val s = "😀".repeat(5)
        val out = Notifier.truncateTitle(s, max = 2)
        assertEquals("😀😀…", out)
    }

    @Test
    fun truncate_does_not_split_zwj_grapheme() {
        // 家庭 emoji 由 5 个码点 + ZWJ 组成一个字形；按码点切会留下悬空 ZWJ
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
        val s = "中".repeat(3) + family + "文".repeat(3)
        val out = Notifier.truncateTitle(s, max = 4)
        assertEquals("中中中" + family + "…", out)
    }

    @Test
    fun truncate_does_not_split_regional_indicator_flag() {
        // 国旗是区域指示符对，JVM BreakIterator 会拆成两个
        val flag = "\uD83C\uDDEF\uD83C\uDDF5"
        val s = "中".repeat(23) + flag + "文"
        val out = Notifier.truncateTitle(s, max = 24)
        assertEquals("中".repeat(23) + flag + "…", out)
    }

    @Test
    fun truncate_does_not_split_skin_tone_modifier() {
        // 肤色修饰符跟随前一个 emoji
        val thumb = "\uD83D\uDC4D\uD83C\uDFFD"
        val s = "中".repeat(23) + thumb + "文"
        val out = Notifier.truncateTitle(s, max = 24)
        assertEquals("中".repeat(23) + thumb + "…", out)
    }
}
