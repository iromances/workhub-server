package cn.aslight.workhub.service.ticket;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 迭代工单状态机规则单测（REQ-2c66af44）。 */
class IterationTicketStateRulesTest {

    @Test
    void fullHappyPathAndOptionalDevCompletedStepWork() {
        assertEquals(IterationTicketStateRules.DEVELOPING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_DEV, "START_DEV", null, false));
        assertEquals(IterationTicketStateRules.DEVELOPMENT_COMPLETED,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.DEVELOPING, "MARK_DEV_COMPLETED", null, false));
        assertEquals(IterationTicketStateRules.TESTING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.DEVELOPING, "SUBMIT_TEST", null, false));
        assertEquals(IterationTicketStateRules.TESTING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.DEVELOPMENT_COMPLETED, "SUBMIT_TEST", null, true));
        assertEquals(IterationTicketStateRules.PENDING_ACCEPTANCE,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.TESTING, "TEST_PASS", null, true));
        assertEquals(IterationTicketStateRules.PENDING_RELEASE,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_ACCEPTANCE, "ACCEPT_PASS", null, true));
        assertEquals(IterationTicketStateRules.RELEASED,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_RELEASE, "RELEASE_DONE", null, true));
    }

    @Test
    void rejectRollbackCloseAndReopenTransitionsAreEnforced() {
        assertEquals(IterationTicketStateRules.DEVELOPING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.TESTING, "TEST_REJECT", null, false));
        assertEquals(IterationTicketStateRules.DEVELOPING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_ACCEPTANCE, "ACCEPT_REJECT", null, false));
        assertEquals(IterationTicketStateRules.TESTING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_ACCEPTANCE, "ACCEPT_REJECT", "TESTING", false));
        assertThrows(IllegalArgumentException.class,
                () -> IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_ACCEPTANCE, "ACCEPT_REJECT", "RELEASED", false));

        assertEquals(IterationTicketStateRules.PENDING_DEV,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.DEVELOPING, "ROLLBACK_STAGE", null, false));
        assertEquals(IterationTicketStateRules.DEVELOPMENT_COMPLETED,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.TESTING, "ROLLBACK_STAGE", null, true));
        assertEquals(IterationTicketStateRules.DEVELOPING,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.TESTING, "ROLLBACK_STAGE", null, false));

        assertEquals(IterationTicketStateRules.CLOSED,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.TESTING, "CLOSE", null, false));
        assertEquals(IterationTicketStateRules.PENDING_DEV,
                IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.CLOSED, "REOPEN", null, false));
    }

    @Test
    void illegalSkipsAndTerminalTransitionsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_DEV, "RELEASE_DONE", null, false));
        assertThrows(IllegalArgumentException.class,
                () -> IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.RELEASED, "CLOSE", null, true));
        assertThrows(IllegalArgumentException.class,
                () -> IterationTicketStateRules.resolveNextStatus(IterationTicketStateRules.PENDING_DEV, "ROLLBACK_STAGE", null, false));
    }
}
