package dev.zcode.remote.terminal

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayRetryPolicyTest {
    private class FixedRandom(private val bits: Int) : Random() {
        override fun nextBits(bitCount: Int): Int {
            if (bitCount >= 32) {
                return bits
            }
            return bits ushr (32 - bitCount)
        }
    }

    @Test
    fun heartbeatDelayStaysWithinV2JitterRange() {
        val low = RelayRetryPolicy(random = FixedRandom(0))
        val high = RelayRetryPolicy(random = FixedRandom(-1))
        assertEquals(4000L, low.heartbeatDelayMs())
        assertEquals(6000L, high.heartbeatDelayMs())

        val policy = RelayRetryPolicy(random = Random(17))
        repeat(500) {
            val delay = policy.heartbeatDelayMs()
            assertTrue("heartbeat delay $delay out of range", delay in 4000L..6000L)
        }
    }

    @Test
    fun reconnectSpreadStaysWithinSharedWindow() {
        val low = RelayRetryPolicy(random = FixedRandom(0))
        val high = RelayRetryPolicy(random = FixedRandom(-1))
        assertEquals(0L, low.nextSpreadDelayMs())
        assertEquals(1499L, high.nextSpreadDelayMs())

        val policy = RelayRetryPolicy(random = Random(31))
        repeat(500) {
            val delay = policy.nextSpreadDelayMs()
            assertTrue("spread delay $delay out of range", delay in 0L..1499L)
        }
    }

    @Test
    fun ackTimeoutMatchesSharedV2Deadline() {
        assertEquals(15_000L, RelayRetryPolicy().ackTimeoutMs())
    }

    @Test
    fun backoffMatchesPhoneCurveWithJitterAndTenSecondCap() {
        val policy = RelayRetryPolicy(random = Random(23))
        for (attempt in 0..3) {
            val base = 500L shl attempt
            val min = (base * 0.8).toLong()
            val max = minOf(10_000L, (base * 1.2).toLong())
            repeat(200) {
                val delay = policy.nextBackoff(attempt)
                assertTrue(
                    "attempt=$attempt delay=$delay not in $min..$max",
                    delay in min..max,
                )
            }
        }

        val low = RelayRetryPolicy(random = FixedRandom(0))
        val high = RelayRetryPolicy(random = FixedRandom(-1))
        assertEquals(400L, low.nextBackoff(0))
        assertEquals(600L, high.nextBackoff(0))
        assertEquals(800L, low.nextBackoff(1))
        assertEquals(1200L, high.nextBackoff(1))
        assertEquals(10_000L, high.nextBackoff(20))
        assertTrue(low.nextBackoff(20) in 8_000L..10_000L)
        for (attempt in 5..20) {
            assertTrue(policy.nextBackoff(attempt) <= 10_000L)
        }
    }

    @Test
    fun kickedDelayAllowsFirstAndAfterSixtySecondsButNotWithinWindow() {
        var now = 1_700_000_000_000L
        val low = RelayRetryPolicy(random = FixedRandom(0), clock = { now })
        val high = RelayRetryPolicy(random = FixedRandom(-1), clock = { now })

        assertEquals(2000L, low.nextKickedDelay())
        assertEquals(5000L, high.nextKickedDelay())

        now += 59_999L
        assertNull(low.nextKickedDelay())
        assertNull(high.nextKickedDelay())

        now += 1L
        val allowed = low.nextKickedDelay()
        assertNotNull(allowed)
        assertTrue(allowed!! in 2000L..5000L)
    }

    @Test
    fun onMatchedResetsKickedWindow() {
        var now = 1_700_000_000_000L
        val policy = RelayRetryPolicy(random = Random(29), clock = { now })

        val first = policy.nextKickedDelay()
        assertNotNull(first)
        assertTrue(first!! in 2000L..5000L)
        assertNull(policy.nextKickedDelay())

        policy.onMatched()
        now += 1_000L
        val afterMatched = policy.nextKickedDelay()
        assertNotNull(afterMatched)
        assertTrue(afterMatched!! in 2000L..5000L)
    }
}
