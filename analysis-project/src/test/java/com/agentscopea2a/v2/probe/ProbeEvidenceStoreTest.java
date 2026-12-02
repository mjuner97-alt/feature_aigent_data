package com.agentscopea2a.v2.probe;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ProbeEvidenceStore 会话级暂存（1A-6；ISO-10 证据不过轮存活）：
 * put/peek 轮内往返、覆盖旧轮、clear 轮末清理、TTL 兜底、按 user 隔离。
 */
class ProbeEvidenceStoreTest {

    private AgentFallbackContext context(String originalRequest) {
        ProbeEvidence evidence = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of("version", "11月版本"), List.of("缺陷密度"),
                EvidenceStatus.SUCCESS, "达标率 98.2%", false, null, null, false);
        ProbeEvidenceBundle bundle = new ProbeEvidenceBundle("probe-1", "req-1", originalRequest,
                com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin.NEW_REQUEST.name(),
                ProbeState.PROBE_SUCCESS, EvidenceStatus.SUCCESS, List.of(evidence));
        return new AgentFallbackContext(bundle, "PROBE_THEN_AGENT", "PARTIAL",
                List.of("DRILL_DOWN_UNEXPRESSED"), "metricShape=SINGLE_METRIC", "n/a");
    }

    @Test
    void putPeekRoundtripWithinSameRound() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", context("部门 7月缺陷密度"));
        AgentFallbackContext peeked = store.peek("alice", "conv-1");
        assertNotNull(peeked);
        assertEquals("部门 7月缺陷密度", peeked.bundle().originalRequest());
        assertEquals(1, store.size());
    }

    @Test
    void peekIsNonDestructiveForReActMultipleModelCalls() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", context("q"));
        assertNotNull(store.peek("alice", "conv-1"));
        assertNotNull(store.peek("alice", "conv-1"));
        assertEquals(1, store.size());
    }

    @Test
    void putOverwritesPreviousRound() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", context("上一轮请求"));
        store.put("alice", "conv-1", context("本轮请求"));
        assertEquals("本轮请求", store.peek("alice", "conv-1").bundle().originalRequest());
        assertEquals(1, store.size());
    }

    @Test
    void clearRemovesEntryAtRoundEnd() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", context("q"));
        store.clear("alice", "conv-1");
        assertNull(store.peek("alice", "conv-1"));
        assertEquals(0, store.size());
    }

    @Test
    void expiredEntryTreatedAsMissingAndEvicted() throws InterruptedException {
        ProbeEvidenceStore store = new ProbeEvidenceStore(1);
        store.put("alice", "conv-1", context("q"));
        Thread.sleep(20);
        assertNull(store.peek("alice", "conv-1"));
        assertEquals(0, store.size());
    }

    @Test
    void sameConversationDifferentUsersIsolated() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", context("alice 的请求"));
        store.put("bob", "conv-1", context("bob 的请求"));
        assertEquals("alice 的请求", store.peek("alice", "conv-1").bundle().originalRequest());
        assertEquals("bob 的请求", store.peek("bob", "conv-1").bundle().originalRequest());
    }

    @Test
    void invalidInputsIgnored() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", null);
        store.put("alice", null, context("q"));
        store.put("alice", "  ", context("q"));
        assertEquals(0, store.size());
        assertNull(store.peek("alice", null));
        assertNull(store.peek("alice", "  "));
        store.clear("alice", null);
        assertTrue(store.size() <= 0);
    }
}
