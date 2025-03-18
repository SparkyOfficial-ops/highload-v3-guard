package io.highloadguard.fsm

import io.highloadguard.model.BatchState

class InvalidStateTransitionException(
    val batchId: Long,
    val from: BatchState,
    val to: BatchState,
) : IllegalStateException("Invalid batch#$batchId state transition: $from -> $to")

object BatchStateMachine {
    private val allowed: Map<BatchState, Set<BatchState>> = mapOf(
        BatchState.PENDING to setOf(BatchState.PACKED, BatchState.FAILED),
        BatchState.PACKED to setOf(BatchState.SENT, BatchState.FAILED),
        BatchState.SENT to setOf(BatchState.CONFIRMED, BatchState.EXPIRED, BatchState.FAILED),
        // expired batch can still land on-chain if confirmed later during inspection/check
        BatchState.EXPIRED to setOf(BatchState.CONFIRMED, BatchState.FAILED),
        BatchState.CONFIRMED to emptySet(),
        BatchState.FAILED to emptySet(),
    )

    fun canTransition(from: BatchState, to: BatchState): Boolean =
        allowed[from]?.contains(to) == true

    fun requireTransition(batchId: Long, from: BatchState, to: BatchState) {
        if (!canTransition(from, to)) {
            throw InvalidStateTransitionException(batchId, from, to)
        }
    }

    fun isTerminal(state: BatchState): Boolean =
        state == BatchState.CONFIRMED || state == BatchState.FAILED

    fun isRepackForbidden(state: BatchState): Boolean =
        state == BatchState.SENT || state == BatchState.EXPIRED || state == BatchState.CONFIRMED
}
