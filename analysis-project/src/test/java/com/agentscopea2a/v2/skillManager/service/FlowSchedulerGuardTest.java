package com.agentscopea2a.v2.skillManager.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

class FlowSchedulerGuardTest {
    @Test
    void failsClosedWhenDatabaseMapperIsUnavailable() {
        // 29fd05b revert 后语义：mapper 不可用 → NPE → fail-closed 关调度
        FlowSchedulerGuard guard = new FlowSchedulerGuard(true, null);

        assertFalse(guard.isAllowed());
    }
}
