package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.router.CoverageGap;
import com.agentscopea2a.v2.router.CoverageState;
import com.agentscopea2a.v2.router.MetricShape;
import com.agentscopea2a.v2.router.ObjectiveCoverage;
import com.agentscopea2a.v2.router.RelationshipShape;
import com.agentscopea2a.v2.router.RequestObjectives;
import com.agentscopea2a.v2.router.RequestShape;
import com.agentscopea2a.v2.router.RouteCode;
import com.agentscopea2a.v2.router.RouterDecision;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentFallbackContext 八项输入载体（Doc 2 §20；§33 1A-6）：
 * 1 原始请求 / 4 请求形态 / 5 Direct Plan / 7 Probe 六态 / 8 覆盖缺口逐项映射。
 */
class AgentFallbackContextTest {

    private static RouterDecision decision() {
        RequestShape shape = new RequestShape("两个部门缺陷密度对比", RequestObjectives.empty(),
                MetricShape.SINGLE_METRIC, RelationshipShape.C_MULTI_PEER, List.of(),
                false, false, null, false, null);
        ObjectiveCoverage coverage = new ObjectiveCoverage(CoverageState.PARTIAL, List.of(
                new CoverageGap("DRILL_DOWN_UNEXPRESSED", "未表达下钻")));
        return new RouterDecision(RouteCode.PROBE_THEN_AGENT, List.of("R-N5"),
                coverage, shape, List.of(), List.of(), PlanOrigin.NEW_REQUEST, 12L);
    }

    private static ProbeEvidenceBundle bundle() {
        ProbeEvidence evidence = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of("dept", "杭州开发一部"), List.of("缺陷密度"),
                EvidenceStatus.SUCCESS, "98.2%", false, null, null, false);
        return new ProbeEvidenceBundle("probe-1", "req-1", "两个部门缺陷密度对比",
                PlanOrigin.NEW_REQUEST.name(), ProbeState.PROBE_SUCCESS, EvidenceStatus.SUCCESS,
                List.of(evidence));
    }

    private static List<DirectExecutionPlan> plans() {
        return List.of(new DirectExecutionPlan(null, "缺陷密度skill", "script_a",
                Map.of("dept", "杭州开发一部")));
    }

    @Test
    void nullDecisionDefaultsToProbeThenAgentWithNaPlaceholders() {
        AgentFallbackContext ctx = AgentFallbackContext.of(null, bundle(), plans());
        assertEquals("PROBE_THEN_AGENT", ctx.routeCode());
        assertEquals("n/a", ctx.coverageState());
        assertTrue(ctx.coverageGaps().isEmpty());
        assertEquals("n/a", ctx.requestShapeSummary());
        assertTrue(ctx.planSummary().contains("script=script_a"));
    }

    @Test
    void carriesCoverageGapsRouteAndShapeSummary() {
        AgentFallbackContext ctx = AgentFallbackContext.of(decision(), bundle(), plans());
        assertEquals("PROBE_THEN_AGENT", ctx.routeCode());
        assertEquals("PARTIAL", ctx.coverageState());
        assertEquals(List.of("DRILL_DOWN_UNEXPRESSED: 未表达下钻"), ctx.coverageGaps());
        assertTrue(ctx.requestShapeSummary().contains("metricShape=SINGLE_METRIC"));
        assertTrue(ctx.requestShapeSummary().contains("relationship=C_MULTI_PEER"));
        assertTrue(ctx.planSummary().contains("skill=缺陷密度skill"));
    }

    @Test
    void bundleOriginalRequestIsCompleteRequestNg12() {
        AgentFallbackContext ctx = AgentFallbackContext.of(decision(), bundle(), plans());
        assertEquals("两个部门缺陷密度对比", ctx.bundle().originalRequest());
    }

    @Test
    void coverageGapsDefensivelyCopiedAndNullSafe() {
        ProbeEvidenceBundle b = bundle();
        List<String> mutable = new ArrayList<>();
        mutable.add("GAP_X");
        AgentFallbackContext ctx = new AgentFallbackContext(b, "PROBE_THEN_AGENT", "PARTIAL",
                mutable, "n/a", "n/a");
        mutable.clear();
        assertEquals(List.of("GAP_X"), ctx.coverageGaps());
        assertEquals(List.of(), new AgentFallbackContext(b, "PROBE_THEN_AGENT", "PARTIAL",
                null, "n/a", "n/a").coverageGaps());
    }

    @Test
    void bundleIsReadOnlyEc3() {
        ProbeEvidenceBundle b = bundle();
        assertThrows(UnsupportedOperationException.class, () -> b.evidences().add(null));
    }
}
