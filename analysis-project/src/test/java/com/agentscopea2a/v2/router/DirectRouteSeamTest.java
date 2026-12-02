package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.skills.DimensionSpanScanner;
import com.agentscopea2a.v2.skills.DirectSkillExecutor;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectPlanningOutcome;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DimensionExtraction;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;
import com.agentscopea2a.v2.skills.SkillCandidateSelection;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 1A-2d 两段式挂接缝单测（§10.4）：R1 放行 / Ask 豁免 / verdict 映射 / NG-19 flag OFF。 */
class DirectRouteSeamTest {

    private final DirectSkillExecutor executor = mock(DirectSkillExecutor.class);
    private final DirectRouter router = mock(DirectRouter.class);
    private final SchemaProvider schemaProvider = mock(SchemaProvider.class);
    private final CoverageDomainIndex domainIndex = mock(CoverageDomainIndex.class);

    private DirectRouteSeam seam(boolean enabled) {
        return new DirectRouteSeam(executor, router, schemaProvider, domainIndex, enabled);
    }

    private static DirectPlanningOutcome outcome(List<DirectExecutionPlan> plans, PlanOrigin origin) {
        return new DirectPlanningOutcome(plans, null, origin);
    }

    private static DirectExecutionPlan execPlan() {
        return new DirectExecutionPlan(null, "缺陷密度skill", "s1", Map.of("version", "11月版本"));
    }

    private static DirectExecutionPlan askPlan() {
        return new DirectExecutionPlan(null, "缺陷密度skill", "s1", Map.of(), List.of("部门"));
    }

    private static RouterDecision decision(RouteCode code) {
        return new RouterDecision(code, List.of(), null, null, List.of(), List.of(),
                PlanOrigin.NEW_REQUEST, 0L);
    }

    // ------------------------------------------------------------ NG-19 / A 点

    @Test
    void flagOffReturnsEmptyAndNeverTouchesExecutorOrRouter() {
        Optional<DirectRouteSeam.Result> r = seam(false).intercept("缺陷密度", "alice", "conv-1", null);
        assertTrue(r.isEmpty());
        verifyNoInteractions(executor, router);
    }

    @Test
    void activePendingRoundBypassesRouterWithoutPlanAllOutcome() {
        // A 点 R1: 有效补参 pending 轮放行既有链路 (peek 只读, planAllOutcome 都不调)
        when(executor.hasActivePending("alice", "conv-1")).thenReturn(true);
        Optional<DirectRouteSeam.Result> r = seam(true).intercept("补参回答", "alice", "conv-1", null);
        assertTrue(r.isEmpty());
        verify(executor).hasActivePending("alice", "conv-1");
        verifyNoInteractions(router);
    }

    // ------------------------------------------------------------ B 点豁免

    @Test
    void emptyPlansStayLegacyWithoutRouterJudgment() {
        when(executor.planAllOutcome("缺陷密度", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(), PlanOrigin.NEW_REQUEST));
        DirectRouteSeam.Result r = seam(true).intercept("缺陷密度", "alice", "conv-1", null).orElseThrow();
        assertEquals(DirectRouteSeam.Verdict.LEGACY_PLANS, r.verdict());
        assertTrue(r.plans().isEmpty());
        assertNull(r.decision());
        verifyNoInteractions(router);
    }

    @Test
    void askPlanRoundExemptedFromRouter() {
        // B 点: Ask Plan 整体豁免让位, Ask 照常下发 (pending 写入=既有合法行为)
        when(executor.planAllOutcome("缺参轮", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(askPlan()), PlanOrigin.NEW_REQUEST));
        DirectRouteSeam.Result r = seam(true).intercept("缺参轮", "alice", "conv-1", null).orElseThrow();
        assertEquals(DirectRouteSeam.Verdict.LEGACY_PLANS, r.verdict());
        assertEquals(1, r.plans().size());
        assertTrue(r.plans().get(0).needsAsk());
        assertNull(r.decision());
        verifyNoInteractions(router);
    }

    @Test
    void nonNewRequestOriginsStayLegacy() {
        // R1: PENDING_CONTINUATION / LEGACY_FOLLOWUP 轮 Router 不判
        when(executor.planAllOutcome("追问", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(execPlan()), PlanOrigin.LEGACY_FOLLOWUP))
                .thenReturn(outcome(List.of(execPlan()), PlanOrigin.PENDING_CONTINUATION));
        assertEquals(DirectRouteSeam.Verdict.LEGACY_PLANS,
                seam(true).intercept("追问", "alice", "conv-1", null).orElseThrow().verdict());
        assertEquals(DirectRouteSeam.Verdict.LEGACY_PLANS,
                seam(true).intercept("追问", "alice", "conv-1", null).orElseThrow().verdict());
        verifyNoInteractions(router);
    }

    // ------------------------------------------------------------ verdict 映射

    @Test
    void fastPathAdmittedMapsToDirect() {
        when(executor.planAllOutcome("11月版本的缺陷密度", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(execPlan()), PlanOrigin.NEW_REQUEST));
        when(executor.isMultiExecEnabled()).thenReturn(false);
        when(executor.isProductLineGroupExpandEnabled()).thenReturn(false);
        when(router.decide(org.mockito.ArgumentMatchers.any(DirectRouter.BPointInput.class)))
                .thenReturn(decision(RouteCode.DIRECT_FAST_PATH));
        DirectRouteSeam.Result r = seam(true)
                .intercept("11月版本的缺陷密度", "alice", "conv-1", null).orElseThrow();
        assertEquals(DirectRouteSeam.Verdict.DIRECT, r.verdict());
        assertTrue(r.decision().fastPathAdmitted());
        assertEquals(1, r.plans().size());
    }

    @Test
    void probeThenAgentMapsToProbeVerdict() {
        // 1A-8 挂接后: PROBE_THEN_AGENT → PROBE (先只读探测再落穿 Agent, 不误跑原执行循环)
        when(executor.planAllOutcome("q", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(execPlan()), PlanOrigin.NEW_REQUEST));
        when(router.decide(org.mockito.ArgumentMatchers.any(DirectRouter.BPointInput.class)))
                .thenReturn(decision(RouteCode.PROBE_THEN_AGENT));
        assertEquals(DirectRouteSeam.Verdict.PROBE,
                seam(true).intercept("q", "alice", "conv-1", null).orElseThrow().verdict());
    }

    @Test
    void agentFallbackMapsToAgent() {
        when(executor.planAllOutcome("q", "alice", null, "conv-1"))
                .thenReturn(outcome(List.of(execPlan()), PlanOrigin.NEW_REQUEST));
        when(router.decide(org.mockito.ArgumentMatchers.any(DirectRouter.BPointInput.class)))
                .thenReturn(decision(RouteCode.AGENT_FALLBACK));
        assertEquals(DirectRouteSeam.Verdict.AGENT,
                seam(true).intercept("q", "alice", "conv-1", null).orElseThrow().verdict());
    }

    // -------------------------------------------- 真实 Router 端到端 (缝内联动)

    @Test
    void realRouterCompleteBaselineAdmitsDirect() {
        DirectRouteSeam seam = new DirectRouteSeam(executor,
                realRouter(lexicon(Map.of())),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("dept", true, "string")),
                domain("缺陷密度"), true);
        when(executor.hasActivePending("alice", "conv-1")).thenReturn(false);
        when(executor.isMultiExecEnabled()).thenReturn(false);
        when(executor.isProductLineGroupExpandEnabled()).thenReturn(false);
        when(executor.planAllOutcome("11月版本杭州开发一部的缺陷密度", "alice", null, "conv-1"))
                .thenReturn(baselineOutcome());

        DirectRouteSeam.Result r = seam
                .intercept("11月版本杭州开发一部的缺陷密度", "alice", "conv-1", null).orElseThrow();
        assertEquals(DirectRouteSeam.Verdict.DIRECT, r.verdict());
        assertTrue(r.decision().reasonCodes().contains("FAST_PATH_ADMITTED"));
    }

    @Test
    void realRouterOutOfDomainFallsToProbeThenAgent() {
        // 1A-8 挂接后: 域外信号 → PROBE_THEN_AGENT → Verdict.PROBE (只读探测后落穿 Agent)
        DirectRouteSeam seam = new DirectRouteSeam(executor,
                realRouter(lexicon(Map.of())),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("dept", true, "string")),
                domain("别的领域"), true);
        when(executor.hasActivePending("alice", "conv-1")).thenReturn(false);
        when(executor.isMultiExecEnabled()).thenReturn(false);
        when(executor.isProductLineGroupExpandEnabled()).thenReturn(false);
        when(executor.planAllOutcome("11月版本杭州开发一部的缺陷密度", "alice", null, "conv-1"))
                .thenReturn(baselineOutcome());

        DirectRouteSeam.Result r = seam
                .intercept("11月版本杭州开发一部的缺陷密度", "alice", "conv-1", null).orElseThrow();
        assertEquals(DirectRouteSeam.Verdict.PROBE, r.verdict());
        assertTrue(r.decision().reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
    }

    /** Fast Path 基准 outcome（与 DirectRouterTest.baseline 同构）: 单指标单部门轴齐参 plan。 */
    private static DirectPlanningOutcome baselineOutcome() {
        SkillCandidateSelection sel = new SkillCandidateSelection(List.of("缺陷密度skill"), false, true,
                false, List.of("缺陷密度"), false,
                List.of(new SkillCandidateSelection.LevelTrackHit("缺陷密度skill", 2, false,
                        List.of("缺陷密度"), 0)),
                false, true);
        DimensionExtraction ex = new DimensionExtraction(List.of("11月版本"), List.of(),
                List.of("杭州开发一部"), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("缺陷密度"), "缺陷密度skill", Map.of());
        DirectExecutionPlan plan = new DirectExecutionPlan(ex, "缺陷密度skill", "s1",
                Map.of("version", "11月版本", "dept", "杭州开发一部"));
        return new DirectPlanningOutcome(List.of(plan), sel, PlanOrigin.NEW_REQUEST);
    }

    // ------------------------------------------------- fixtures (DirectRouterTest 同款)

    private static DirectRouter realRouter(S9Lexicon lex) {
        return new DirectRouter(new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L), lex);
    }

    private static S9Lexicon lexicon(Map<String, S9Lexicon.Binding> bindings) {
        List<S9Lexicon.Word> words = List.of(
                new S9Lexicon.Word("最高", ShapeType.TOP_N),
                new S9Lexicon.Word("对比", ShapeType.COMPARISON));
        return new S9Lexicon() {
            @Override
            public List<S9Lexicon.Word> words() {
                return words;
            }

            @Override
            public Optional<S9Lexicon.Binding> binding(String skillName, ShapeType shapeType) {
                return Optional.ofNullable(bindings.get(skillName + "|" + shapeType));
            }
        };
    }

    private static SchemaProvider schema(String scriptId, ParamInfo... params) {
        Map<String, List<ParamInfo>> map = new HashMap<>();
        map.put(scriptId, List.of(params));
        return id -> Optional.ofNullable(map.get(id));
    }

    private static CoverageDomainIndex domain(String... terms) {
        Set<String> set = Set.of(terms);
        return new CoverageDomainIndex() {
            @Override
            public Set<String> coverageTerms() {
                return set;
            }

            @Override
            public boolean available() {
                return true;
            }
        };
    }
}
