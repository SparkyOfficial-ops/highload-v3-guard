package io.highloadguard.fsm

import io.highloadguard.model.BatchState
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BatchStateMachineTest {

    @Test
    fun `allows valid lifecycle transitions`() {
        assertTrue(BatchStateMachine.canTransition(BatchState.PENDING, BatchState.PACKED))
        assertTrue(BatchStateMachine.canTransition(BatchState.PACKED, BatchState.SENT))
        assertTrue(BatchStateMachine.canTransition(BatchState.SENT, BatchState.CONFIRMED))
        assertTrue(BatchStateMachine.canTransition(BatchState.SENT, BatchState.EXPIRED))
        assertTrue(BatchStateMachine.canTransition(BatchState.EXPIRED, BatchState.CONFIRMED))
        assertTrue(BatchStateMachine.canTransition(BatchState.EXPIRED, BatchState.FAILED))
    }

    @Test
    fun `blocks illegal backward or skip transitions`() {
        assertFalse(BatchStateMachine.canTransition(BatchState.PENDING, BatchState.SENT))
        assertFalse(BatchStateMachine.canTransition(BatchState.SENT, BatchState.PACKED))
        assertFalse(BatchStateMachine.canTransition(BatchState.EXPIRED, BatchState.PACKED))
        assertFalse(BatchStateMachine.canTransition(BatchState.CONFIRMED, BatchState.FAILED))
        assertFalse(BatchStateMachine.canTransition(BatchState.FAILED, BatchState.PENDING))

        assertThrows(InvalidStateTransitionException::class.java) {
            BatchStateMachine.requireTransition(1L, BatchState.SENT, BatchState.PACKED)
        }
    }

    @Test
    fun `forbids auto repack on SENT, EXPIRED, and CONFIRMED`() {
        assertTrue(BatchStateMachine.isRepackForbidden(BatchState.SENT))
        assertTrue(BatchStateMachine.isRepackForbidden(BatchState.EXPIRED))
        assertTrue(BatchStateMachine.isRepackForbidden(BatchState.CONFIRMED))
        assertFalse(BatchStateMachine.isRepackForbidden(BatchState.PENDING))
    }

    @Test
    fun `marks only CONFIRMED and FAILED as terminal`() {
        assertTrue(BatchStateMachine.isTerminal(BatchState.CONFIRMED))
        assertTrue(BatchStateMachine.isTerminal(BatchState.FAILED))
        assertFalse(BatchStateMachine.isTerminal(BatchState.EXPIRED))
        assertFalse(BatchStateMachine.isTerminal(BatchState.SENT))
    }
}
