package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DimensionExtraction;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 1A-5 Evidence 单测：七态映射（EC-2）+ 聚合 + 域标记（EC-4/ISO-10）+ 只读（EC-3）+ 端到端。 */
class ProbeEvidenceMapperTest {

    private final ScriptExecTool scriptExecTool = mock(ScriptExecTool.class);

    private static ProbeEvidence evidence(EvidenceStatus status) {
        return new ProbeEvidence("p1", "skill", "s1", 0, Map.of(), List.of(),
                status, null, false, null, null, true);
    }

    // ------------------------------------------------- EC-2 七态映射

    @Test
    void executedMapsToSuccess() {
        ProbeInvocationResult r = new ProbeInvocationResult("skill", "s1", Map.of(),
                ProbeInvocationResult.EXECUTED, "|DATA|", false, null);
        assertEquals(EvidenceStatus.SUCCESS, invokeStatus(r));
    }

    @Test
    void executedTruncatedMapsToTruncated() {
        ProbeInvocationResult r = new ProbeInvocationResult("skill", "s1", Map.of(),
                ProbeInvocationResult.EXECUTED, "x", true, null);
        assertEquals(EvidenceStatus.TRUNCATED, invokeStatus(r));
    }

    @Test
    void emptyFailedTimeoutSkippedMapOneToOne() {
        assertEquals(EvidenceStatus.EMPTY, invokeStatus(new ProbeInvocationResult(
                "skill", "s1", Map.of(), ProbeInvocationResult.EMPTY, "", false, null)));
        assertEquals(EvidenceStatus.FAILED, invokeStatus(new ProbeInvocationResult(
                "skill", "s1", Map.of(), ProbeInvocationResult.FAILED, null, false, "exit=1")));
        assertEquals(EvidenceStatus.TIMEOUT, invokeStatus(new ProbeInvocationResult(
                "skill", "s1", Map.of(), ProbeInvocationResult.TIMEOUT, null, false, "timeout")));
        assertEquals(EvidenceStatus.SKIPPED, invokeStatus(new ProbeInvocationResult(
                "skill", "s1", Map.of(), ProbeInvocationResult.SKIPPED, null, false, "budget")));
    }

    private static EvidenceStatus invokeStatus(ProbeInvocationResult r) {
        ProbeOutcome outcome = new ProbeOutcome(ProbeState.PROBE_SUCCESS, List.of(r), false);
        return ProbeEvidenceMapper.toBundle(outcome, "q", "conv-1", PlanOrigin.NEW_REQUEST,
                List.of()).evidences().get(0).resultStatus();
    }

    // ------------------------------------------------- 轮级聚合七态

    @Test
    void aggregateAllSuccess() {
        assertEquals(EvidenceStatus.SUCCESS, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.SUCCESS), evidence(EvidenceStatus.SUCCESS))));
    }

    @Test
    void aggregateMixedDataAndFailureIsPartial() {
        // §17.1：只执行了部分 Objective 必须显式记录 Partial Coverage
        assertEquals(EvidenceStatus.PARTIAL, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.SUCCESS), evidence(EvidenceStatus.FAILED))));
        assertEquals(EvidenceStatus.PARTIAL, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.SUCCESS), evidence(EvidenceStatus.SKIPPED))));
    }

    @Test
    void aggregateNoDataTimeoutBeatsFailed() {
        assertEquals(EvidenceStatus.TIMEOUT, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.TIMEOUT), evidence(EvidenceStatus.FAILED))));
        assertEquals(EvidenceStatus.FAILED, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.FAILED), evidence(EvidenceStatus.EMPTY))));
        assertEquals(EvidenceStatus.EMPTY, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.EMPTY))));
        assertEquals(EvidenceStatus.SKIPPED, ProbeEvidenceMapper.aggregate(
                List.of(evidence(EvidenceStatus.SKIPPED))));
    }

    // ------------------------------------------------- EC-4/ISO-10 域标记

    @Test
    void iso10ProbeDomainMarkerForcedTrueAndCannotBeForged() {
        ProbeEvidence forged = new ProbeEvidence("p1", "skill", "s1", 0, Map.of(), List.of(),
                EvidenceStatus.SUCCESS, null, false, null, null, false);
        assertTrue(forged.probeDomain(), "ISO-10: 域标记不可丢失、不可伪造（强制 true）");
    }

    // ------------------------------------------------- EC-3 只读

    @Test
    void ec3EvidenceIsReadOnlyImmutable() {
        ProbeOutcome outcome = new ProbeOutcome(ProbeState.PROBE_SUCCESS,
                List.of(new ProbeInvocationResult("skill", "s1", Map.of(),
                        ProbeInvocationResult.EXECUTED, "|DATA|", false, null)), false);
        ProbeEvidenceBundle bundle = ProbeEvidenceMapper.toBundle(outcome, "q", "conv-1",
                PlanOrigin.NEW_REQUEST, List.of());
        assertThrows(UnsupportedOperationException.class,
                () -> bundle.evidences().add(evidence(EvidenceStatus.SUCCESS)));
        assertThrows(UnsupportedOperationException.class,
                () -> bundle.evidences().get(0).objectiveMetrics().add("x"));
    }

    // ------------------------------------------------- 端到端可传递（Exit）

    @Test
    void endToEndExecutorToBundleCarriesAllFields() {
        when(scriptExecTool.executeStructured(eq("s1"), any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(0, "|DATA|\n密度表"));
        DimensionExtraction ex = new DimensionExtraction(List.of("11月版本"), List.of(),
                List.of("杭州开发一部"), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("缺陷密度"), "缺陷密度skill", Map.of());
        DirectExecutionPlan plan = new DirectExecutionPlan(ex, "缺陷密度skill", "s1",
                Map.of("version", "11月版本", "dept", "杭州开发一部"));

        DirectProbeExecutor executor = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT);
        ProbeOutcome outcome = executor.probe(List.of(plan));
        ProbeEvidenceBundle bundle = ProbeEvidenceMapper.toBundle(outcome,
                "11月版本杭州开发一部的缺陷密度", "conv-1", PlanOrigin.NEW_REQUEST, List.of(plan));

        assertEquals(ProbeState.PROBE_SUCCESS, bundle.probeState());
        assertEquals(EvidenceStatus.SUCCESS, bundle.aggregateStatus());
        assertEquals(1, bundle.evidences().size());
        ProbeEvidence e = bundle.evidences().get(0);
        assertEquals("s1", e.scriptId());
        assertEquals("缺陷密度skill", e.skillName());
        assertEquals(List.of("缺陷密度"), e.objectiveMetrics(), "objectiveCoverage 按条目携带");
        assertEquals(Map.of("version", "11月版本", "dept", "杭州开发一部"),
                e.invocationParameters());
        assertTrue(e.resultSummary().contains("密度表"));
        assertTrue(e.probeDomain());
        assertEquals("conv-1", bundle.requestId());
        assertEquals("11月版本杭州开发一部的缺陷密度", bundle.originalRequest());
        assertEquals(PlanOrigin.NEW_REQUEST.name(), bundle.planOrigin());
        assertEquals(bundle.probeId(), e.probeId(), "probeId 轮级一致（端到端可关联）");
        assertFalse(ProbeDomainMarkers.isActive(), "端到端后域标记复位");
    }
}
