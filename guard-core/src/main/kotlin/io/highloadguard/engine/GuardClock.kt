package io.highloadguard.engine

fun interface GuardClock {
    fun nowEpochMs(): Long

    companion object {
        val SYSTEM: GuardClock = GuardClock { System.currentTimeMillis() }
    }
}
