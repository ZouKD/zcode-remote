package dev.zcode.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppUpdaterTest {

    @Test
    fun `compares version segments numerically`() {
        assertTrue(AppVersion.isNewer(AppVersion.parse("1.10.0")!!, AppVersion.parse("1.9.0")!!))
        assertTrue(AppVersion.isNewer(AppVersion.parse("1.11")!!, AppVersion.parse("1.10.3")!!))
        assertFalse(AppVersion.isNewer(AppVersion.parse("1.10.0")!!, AppVersion.parse("1.10.0")!!))
        assertFalse(AppVersion.isNewer(AppVersion.parse("1.9.0")!!, AppVersion.parse("1.10.0")!!))
    }

    @Test
    fun `rejects versions that are not plain numbers`() {
        assertNull(AppVersion.parse("1.2.3-rc1"))
        assertNull(AppVersion.parse("nightly"))
    }

    @Test
    fun `parses release feed`() {
        val feed = """{"version": "1.11.0", "url": "https://github.com/x/y/releases/download/v1.11.0/a.apk"}"""
        assertEquals(ApkRelease("1.11.0", "https://github.com/x/y/releases/download/v1.11.0/a.apk"), ReleaseFeed.parse(feed))
    }

    @Test
    fun `rejects non https download url in feed`() {
        assertNull(ReleaseFeed.parse("""{"version": "1.11.0", "url": "http://github.com/x/y/a.apk"}"""))
    }

    @Test
    fun `release feed points at the version being built`() {
        // 发布安卓版时须同步改 app/latest.json，漏改则用户收不到更新提示
        val feed = File("latest.json").readText()
        assertEquals(System.getProperty("zcode.versionName"), ReleaseFeed.parse(feed)!!.version)
    }
}
