package dev.zcode.remote.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserSessionParserTest {
    @Test
    fun parsesValidSessionIntoCredentials() {
        val raw = """{"version":1,"userInfo":{"id":"u1"},"zcodeJwtToken":"jwt-1"}"""

        val credentials = BrowserSessionParser.parse(
            rawSessionJson = raw,
            endpointOrigin = "https://zcode.z.ai",
            deviceSid = "sid-1",
            deviceMid = "mid-1",
        )

        assertEquals("jwt-1", credentials?.jwt)
        assertEquals("https://zcode.z.ai", credentials?.endpointOrigin)
        assertEquals("sid-1", credentials?.deviceSid)
        assertEquals("mid-1", credentials?.deviceMid)
    }

    @Test
    fun missingEmptyOrInvalidJwtReturnsNull() {
        assertNull(parse("""{"userInfo":{"id":"u1"}}"""))
        assertNull(parse("""{"zcodeJwtToken":""}"""))
        assertNull(parse("""{"zcodeJwtToken":"   "}"""))
        assertNull(parse("not json"))
    }

    @Test
    fun missingSidOrEmptyOriginReturnsNull() {
        val raw = """{"zcodeJwtToken":"jwt-1"}"""
        assertNull(
            BrowserSessionParser.parse(raw, "https://zcode.z.ai", "", "mid-1"),
        )
        assertNull(
            BrowserSessionParser.parse(raw, "https://zcode.z.ai", "   ", "mid-1"),
        )
        assertNull(
            BrowserSessionParser.parse(raw, "", "sid-1", "mid-1"),
        )
        assertNull(
            BrowserSessionParser.parse(raw, "   ", "sid-1", "mid-1"),
        )
    }

    @Test
    fun userInfoDoesNotAffectParsedCredentials() {
        val withUser = parse("""{"userInfo":{"id":"u1","name":"A"},"zcodeJwtToken":"jwt-1"}""")
        val withoutUser = parse("""{"zcodeJwtToken":"jwt-1"}""")

        assertEquals("jwt-1", withUser?.jwt)
        assertEquals("jwt-1", withoutUser?.jwt)
        assertEquals(withoutUser, withUser)
    }

    private fun parse(raw: String): TerminalCredentials? = BrowserSessionParser.parse(
        rawSessionJson = raw,
        endpointOrigin = "https://zcode.z.ai",
        deviceSid = "sid-1",
        deviceMid = "mid-1",
    )
}
