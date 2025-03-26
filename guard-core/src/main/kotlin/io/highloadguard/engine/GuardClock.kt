package io.highloadguard.engine

fun interface GuardClock {
    fun nowEpochMs(): Long

    fun nowEpochSeconds(): Long = nowEpochMs() / 1000L

    companion object {
        val SYSTEM: GuardClock = GuardClock { System.currentTimeMillis() }
    }
}
