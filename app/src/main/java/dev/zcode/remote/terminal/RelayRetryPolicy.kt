package dev.zcode.remote.terminal

import kotlin.math.floor
import kotlin.random.Random

class RelayRetryPolicy(
    private val random: Random = Random.Default,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastKickAt: Long? = null

    fun heartbeatDelayMs(): Long {
        val value = safeRandom(random.nextDouble())
        return HEARTBEAT_MIN_MS + floor(value * (HEARTBEAT_MAX_MS - HEARTBEAT_MIN_MS + 1)).toLong()
    }

    fun ackTimeoutMs(): Long = ACK_TIMEOUT_MS

    fun nextBackoff(attempt: Int): Long {
        val exponent = attempt.coerceIn(0, MAX_BACKOFF_EXPONENT)
        val base = minOf(MAX_BACKOFF_MS, INITIAL_BACKOFF_MS * (1L shl exponent))
        val factor = 1.0 - BACKOFF_JITTER + safeRandom(random.nextDouble()) * BACKOFF_JITTER * 2
        val jittered = floor(base * factor + 0.5).toLong()
        return minOf(MAX_BACKOFF_MS, jittered)
    }

    internal fun nextSpreadDelayMs(): Long {
        val value = safeRandom(random.nextDouble())
        return floor(value * SPREAD_WINDOW_MS).toLong()
    }

    @Synchronized
    fun nextKickedDelay(): Long? {
        val now = clock()
        val previous = lastKickAt
        if (previous != null && now - previous < KICKED_WINDOW_MS) {
            return null
        }
        lastKickAt = now
        val value = safeRandom(random.nextDouble())
        return KICKED_MIN_DELAY_MS +
            floor(value * (KICKED_MAX_DELAY_MS - KICKED_MIN_DELAY_MS + 1)).toLong()
    }

    @Synchronized
    fun onMatched() {
        lastKickAt = null
    }

    private fun safeRandom(value: Double): Double {
        if (!value.isFinite()) {
            return 0.0
        }
        return value.coerceIn(0.0, 0.999999999)
    }

    companion object {
        private const val HEARTBEAT_MIN_MS = 4_000L
        private const val HEARTBEAT_MAX_MS = 6_000L
        private const val ACK_TIMEOUT_MS = 15_000L
        private const val INITIAL_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 10_000L
        private const val MAX_BACKOFF_EXPONENT = 16
        private const val BACKOFF_JITTER = 0.2
        private const val KICKED_WINDOW_MS = 60_000L
        private const val KICKED_MIN_DELAY_MS = 2_000L
        private const val KICKED_MAX_DELAY_MS = 5_000L
        private const val SPREAD_WINDOW_MS = 1_500L
    }
}
