package io.highloadguard.model

data class QueryId(
    val shift: Int,
    val bitNumber: Int,
) : Comparable<QueryId> {
    init {
        require(shift in 0..MAX_SHIFT) { "shift out of range 0..$MAX_SHIFT: $shift" }
        require(bitNumber in 0..MAX_BIT_NUMBER) { "bitNumber out of range 0..$MAX_BIT_NUMBER: $bitNumber" }
    }

    val rawValue: Int
        get() = (shift shl BIT_WIDTH) or bitNumber

    fun next(): QueryId {
        return if (bitNumber < MAX_BIT_NUMBER) {
            QueryId(shift, bitNumber + 1)
        } else {
            val nextShift = if (shift < MAX_SHIFT) shift + 1 else 0
            QueryId(nextShift, 0)
        }
    }

    override fun compareTo(other: QueryId): Int = rawValue.compareTo(other.rawValue)

    override fun toString(): String = "QueryId(shift=$shift, bit=$bitNumber, raw=$rawValue)"

    companion object {
        const val SHIFT_BITS = 13
        const val BIT_WIDTH = 10
        const val MAX_SHIFT = (1 shl SHIFT_BITS) - 1 // 8191
        // bit 1023 is reserved/invalid in highload-v3 contract
        const val MAX_BIT_NUMBER = (1 shl BIT_WIDTH) - 2 // 1022
        const val TOTAL_SLOTS: Long = (MAX_SHIFT + 1L) * (MAX_BIT_NUMBER + 1L)

        val ZERO = QueryId(0, 0)

        fun fromRaw(raw: Int): QueryId {
            require(raw >= 0) { "raw query_id must be non-negative: $raw" }
            val shift = raw ushr BIT_WIDTH
            val bit = raw and ((1 shl BIT_WIDTH) - 1)
            return QueryId(shift, bit)
        }
    }
}

data class QueryIdCursor(
    val walletAddress: String,
    val lastShift: Int,
    val lastBit: Int,
    val updatedAt: Long,
) {
    fun asQueryId(): QueryId = QueryId(lastShift, lastBit)
}
