package io.highloadguard.engine

class RetryBackoffPolicy(
    val minBackoffMs: Long = 1_000L,
    val maxBackoffMs: Long = 30_000L,
    val multiplier: Double = 2.0,
) {
    init {
        require(minBackoffMs > 0L) { "minBackoffMs must be positive" }
        require(maxBackoffMs >= minBackoffMs) { "maxBackoffMs must be >= minBackoffMs" }
        require(multiplier >= 1.0) { "multiplier must be >= 1.0" }
    }

    fun delayForAttempt(attempt: Int, serverHintMs: Long? = null): Long {
        val exp = if (attempt <= 1) {
            minBackoffMs
        } else {
            var cur = minBackoffMs.toDouble()
            repeat(minOf(attempt - 1, 20)) { cur *= multiplier }
            cur.toLong()
        }
        val candidate = if (serverHintMs != null) maxOf(exp, serverHintMs) else exp
        return candidate.coerceIn(minBackoffMs, maxBackoffMs)
    }
}
