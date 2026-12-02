package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.DimensionSpanScanner;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1A-2 Router 单测：§10 决策表全分支 + CF 判定式三态 + F-0 + N 表 + fail-closed（Doc 2 §33 1A-2）。 */
class DirectRouterTest {

    // ------------------------------------------------------------ 测试基建

    private static S9Lexicon lexicon(Map<String, S9Lexicon.Binding> bindings) {
        List<S9Lexicon.Word> words = List.of(
                new S9Lexicon.Word("最高", ShapeType.TOP_N),
                new S9Lexicon.Word("排名", ShapeType.RANKING),
                new S9Lexicon.Word("对比", ShapeType.COMPARISON),
                new S9Lexicon.Word("趋势", ShapeType.TREND));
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

    private static S9Lexicon.Binding binding(String valueParam, String axisParam) {
        return new S9Lexicon.Binding(valueParam, axisParam, true);
    }

    private static DirectRouter router(S9Lexicon lex) {
        return new DirectRouter(new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L), lex);
    }

    private static DirectRouter routerDemote(S9Lexicon lex) {
        return new DirectRouter(new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L),
                lex, null, false, null, true);
    }

    private static SkillCandidateSelection selection(List<String> skills,
                                                     List<SkillCandidateSelection.LevelTrackHit> hits,
                                                     List<String> keywords) {
        return new SkillCandidateSelection(skills, false, true, false, keywords, false,
                hits, false, true);
    }

    private static SkillCandidateSelection.LevelTrackHit hit(String skill, List<String> terms) {
        return new SkillCandidateSelection.LevelTrackHit(skill, 2, false, terms, 0);
    }

    private static DimensionExtraction extraction(List<String> dept, List<String> group,
                                                  List<String> app, List<String> productLine,
                                                  List<String> version, List<String> metrics,
                                                  Map<String, List<String>> extra) {
        return new DimensionExtraction(version, List.of(), dept, group, app, productLine,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                metrics, "缺陷密度skill", extra);
    }

    private static DirectExecutionPlan plan(DimensionExtraction ex, String skill,
                                            String scriptId, Map<String, Object> params) {
        return new DirectExecutionPlan(ex, skill, scriptId, params);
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

    private static CoverageDomainIndex unavailableDomain() {
        return new CoverageDomainIndex() {
            @Override
            public Set<String> coverageTerms() {
                return Set.of();
            }

            @Override
            public boolean available() {
                return false;
            }
        };
    }

    /** Fast Path 基准：单指标单部门轴，schema 齐，覆盖域含指标词。 */
    private static DirectRouter.BPointInput baseline(SchemaProvider schema,
                                                     CoverageDomainIndex domain) {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectPlanningOutcome outcome = new DirectPlanningOutcome(
                List.of(plan(extraction(List.of("杭州开发一部"), List.of(), List.of(),
                                List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1",
                        Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                sel, PlanOrigin.NEW_REQUEST);
        return new DirectRouter.BPointInput("11月版本杭州开发一部的缺陷密度", outcome,
                true, true, schema, domain, () -> Optional.empty());
    }

    private static SchemaProvider baselineSchema() {
        return schema("s1", new ParamInfo("version", true, "string"),
                new ParamInfo("dept", true, "string"));
    }

    // ---------------------------------------------------------- P3 Fast Path

    @Test
    void completeBaselineShouldAdmitFastPath() {
        RouterDecision d = router(lexicon(Map.of())).decide(
                baseline(baselineSchema(), domain("缺陷密度")));
        assertEquals(RouteCode.DIRECT_FAST_PATH, d.code());
        assertTrue(d.reasonCodes().contains("FAST_PATH_ADMITTED"));
        assertTrue(d.fastPathAdmitted());
        assertTrue(d.f2Items().stream().allMatch(i -> i.state() == TriState.PASS),
                "十项准入应全 PASS: " + d.f2Items());
        assertTrue(d.negativeHits().isEmpty());
    }

    @Test
    void sameInputShouldDecideDeterministically() {
        DirectRouter r = router(lexicon(Map.of()));
        DirectRouter.BPointInput in = baseline(baselineSchema(), domain("缺陷密度"));
        RouterDecision a = r.decide(in);
        RouterDecision b = r.decide(in);
        assertEquals(a.code(), b.code());
        assertEquals(a.reasonCodes(), b.reasonCodes());
        assertEquals(a.f2Items(), b.f2Items());
        assertEquals(a.negativeHits(), b.negativeHits());
        assertEquals(a.coverage().state(), b.coverage().state());
    }

    // ------------------------------------------------- P1 UNSUPPORTED

    @Test
    void emptyPlansShouldFallToAgentWithoutProbe() {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput("缺陷密度",
                new DirectPlanningOutcome(List.of(), sel, PlanOrigin.NEW_REQUEST),
                true, true, baselineSchema(), domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.AGENT_FALLBACK, d.code());
        assertTrue(d.reasonCodes().contains("PLAN_COVERAGE_UNSUPPORTED"));
    }

    @Test
    void unsupportedShouldBeatF0OutOfDomain() {
        // F-0 边界澄清：UNSUPPORTED 直达 Agent 不 Probe（NG-32 不适用）
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput("缺陷密度",
                new DirectPlanningOutcome(List.of(), sel, PlanOrigin.NEW_REQUEST),
                true, true, baselineSchema(), domain("别的领域"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.AGENT_FALLBACK, d.code());
        assertTrue(d.reasonCodes().contains("PLAN_COVERAGE_UNSUPPORTED"));
        assertFalse(d.reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
    }

    // ------------------------------------------------- P2 覆盖缺口

    @Test
    void schemaUnavailableShouldRouteProbeWithUnresolvedItem6() {
        DirectRouter.BPointInput in = baseline(id -> Optional.empty(), domain("缺陷密度"));
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.UNCERTAIN, d.coverage().state());
        // CF-4：事实不可得 → UNRESOLVED（fail-closed 但带区分性原因）
        assertEquals(TriState.UNRESOLVED, d.f2Items().stream()
                .filter(i -> i.index() == 6).findFirst().orElseThrow().state());
    }

    @Test
    void f0OutOfDomainShouldBePartialProbeNotAgent() {
        // NG-32：F-0 出域 = 覆盖缺口，Probe 照常尝试，不得 AGENT_FALLBACK
        DirectRouter.BPointInput in = baseline(baselineSchema(), domain("别的领域"));
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertTrue(d.reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
    }

    @Test
    void legacyMixDemotedToAuditShouldAdmitFastPathWhenFlagOn() {
        // 2026/12/02 门2 收窄拍板：存量轨候选在场但指标完整承载 → 不否决，直执放行；
        // F2 第 3 项 PASS 且 basis 带降级审计说明
        SkillCandidateSelection sel = selection(
                List.of("缺陷密度skill", "存量轨skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectPlanningOutcome outcome = new DirectPlanningOutcome(
                List.of(plan(extraction(List.of("杭州开发一部"), List.of(), List.of(),
                                List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1",
                        Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                sel, PlanOrigin.NEW_REQUEST);
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本杭州开发一部的缺陷密度", outcome, true, true,
                baselineSchema(), domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = routerDemote(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.DIRECT_FAST_PATH, d.code());
        assertFalse(d.reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
        RouterDecision.F2Item item3 = d.f2Items().stream()
                .filter(i -> i.index() == 3).findFirst().orElseThrow();
        assertEquals(TriState.PASS, item3.state());
        assertTrue(item3.basis().contains("存量轨skill"),
                "降级 basis 应带存量轨候选名: " + item3.basis());
        assertTrue(item3.basis().contains("demoted to audit"));
    }

    @Test
    void legacyMixShouldStillProbeWhenFlagOff() {
        // 开关 OFF = 行为与现状一致：存量轨混入照旧否决转 Probe
        SkillCandidateSelection sel = selection(
                List.of("缺陷密度skill", "存量轨skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectPlanningOutcome outcome = new DirectPlanningOutcome(
                List.of(plan(extraction(List.of("杭州开发一部"), List.of(), List.of(),
                                List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1",
                        Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                sel, PlanOrigin.NEW_REQUEST);
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本杭州开发一部的缺陷密度", outcome, true, true,
                baselineSchema(), domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
    }

    @Test
    void f0ShouldCompareMetricTermInNormalizedCoordinate() {
        // 2026/11/30 Q1卡口实证：coverageTerms 是 normalize 坐标系（"q1"），selector 存
        // 原文关键词（"Q1"），恒等比较把大小写敏感词误判出域 → PARTIAL 误转 Probe
        SkillCandidateSelection sel = selection(List.of("q2_1skill"),
                List.of(hit("q2_1skill", List.of("Q1", "达标率"))), List.of("Q1"));
        DirectPlanningOutcome outcome = new DirectPlanningOutcome(
                List.of(plan(extraction(List.of("杭州开发三部"), List.of(), List.of(),
                                List.of(), List.of("2026年7月份版本"), List.of("Q1", "达标率"),
                                Map.of("qGate", List.of("Q1"))),
                        "q2_1skill", "s1",
                        Map.of("version", List.of("2026年7月份版本"),
                                "dept", List.of("杭州开发三部")))),
                sel, PlanOrigin.NEW_REQUEST);
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "杭州三部7月Q1的达标率", outcome, true, true,
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("dept", true, "string")),
                domain("q1", "达标率"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertFalse(d.reasonCodes().contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"),
                "大小写敏感指标词不得误判出域（normalize 同坐标系比较）");
    }

    @Test
    void f0IndexUnavailableShouldFailClosedToUncertain() {
        DirectRouter.BPointInput in = baseline(baselineSchema(), unavailableDomain());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.UNCERTAIN, d.coverage().state());
    }

    @Test
    void missingRequiredParamShouldProbeWithN3() {
        DirectRouter.BPointInput in = baseline(
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("dept", true, "string")),
                domain("缺陷密度"));
        // 去 dept 参数 → INVOCATION_PLAN_MISMATCH
        DirectRouter.BPointInput patched = new DirectRouter.BPointInput(in.normalizedQuestion(),
                new DirectPlanningOutcome(
                        List.of(plan(in.outcome().plans().get(0).extraction(), "缺陷密度skill",
                                "s1", Map.of("version", "11月版本"))),
                        in.outcome().selection(), PlanOrigin.NEW_REQUEST),
                true, true, in.schemaProvider(), domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(patched);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertTrue(d.reasonCodes().contains("INVOCATION_PLAN_MISMATCH"));
        assertTrue(d.negativeHits().stream().anyMatch(n -> "N-3".equals(n.nCode())));
        assertEquals(TriState.FAIL, d.f2Items().stream()
                .filter(i -> i.index() == 6).findFirst().orElseThrow().state());
    }

    // ------------------------------------------------- Step 3 / CF-2 能力复查

    @Test
    void capabilityUndeclaredShouldRouteProbe() {
        // CF-2：TOP_N 未配 binding → CAPABILITY_UNDECLARED（PARTIAL，宁可多走 Probe）
        DirectRouter.BPointInput in = topNInput();
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertTrue(d.reasonCodes().contains("CAPABILITY_UNDECLARED"));
        assertEquals(TriState.FAIL, d.f2Items().stream()
                .filter(i -> i.index() == 10).findFirst().orElseThrow().state());
    }

    // ------------------------------------------------- P4 COMPLETE 但被否决

    @Test
    void crossResultComparisonShouldBlockFastPathWithN5() {
        // N-5：对比 = 跨结果整合，Coverage COMPLETE 仍不得 Fast（P4）
        Map<String, S9Lexicon.Binding> bindings = new HashMap<>();
        bindings.put("缺陷密度skill|COMPARISON", binding("cmpA", "cmpB"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "产品线B的缺陷密度对比",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of(), List.of(),
                                        List.of("产品线B"), List.of(), List.of("缺陷密度"), Map.of()),
                                "缺陷密度skill", "s1",
                                Map.of("productLine", "产品线B"))),
                        selection(List.of("缺陷密度skill"),
                                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                                List.of("缺陷密度")),
                        PlanOrigin.NEW_REQUEST),
                true, true,
                schema("s1", new ParamInfo("productLine", true, "string"),
                        new ParamInfo("cmpA", false, "string"),
                        new ParamInfo("cmpB", false, "string")),
                domain("缺陷密度", "对比"), () -> Optional.empty());
        RouterDecision d = router(lexicon(bindings)).decide(in);
        assertEquals(CoverageState.COMPLETE, d.coverage().state(), d.coverage().gaps().toString());
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("INTEGRATION_REQUIRED"));
        assertTrue(d.negativeHits().stream().anyMatch(n -> "N-5".equals(n.nCode())));
        assertEquals(TriState.FAIL, d.f2Items().stream()
                .filter(i -> i.index() == 10).findFirst().orElseThrow().state());
    }

    // ------------------------------------------------- PA-32 / PA-33 / CF-3 边界

    @Test
    void pa32DualBranchShouldRouteProbe() {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本国库组的缺陷密度和那个人的缺陷密度最高",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of("国库组"), List.of(),
                                        List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                                "缺陷密度skill", "s1",
                                Map.of("version", "11月版本", "group", "国库组"))),
                        sel, PlanOrigin.NEW_REQUEST),
                true, true,
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("group", true, "string")),
                domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.UNCERTAIN, d.coverage().state());
        assertTrue(d.reasonCodes().contains("COMPOUND_BRANCH_SHAPE_MISMATCH"));
    }

    @Test
    void pa33ResidualShouldRouteProbe() {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "看缺陷密度和交付质量",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of(), List.of(),
                                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                                "缺陷密度skill", "s1", Map.of("version", "11月版本"))),
                        sel, PlanOrigin.NEW_REQUEST),
                true, true,
                schema("s1", new ParamInfo("version", true, "string")),
                domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("UNCONSUMED_RESIDUAL"));
    }

    @Test
    void unresolvedAnaphoraShouldRouteProbe() {
        // CF-3：指代解析失败 → UNCERTAIN（fail-closed，非否决）
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "那个应用的缺陷密度",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of(), List.of(),
                                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                                "缺陷密度skill", "s1", Map.of("version", "11月版本"))),
                        sel, PlanOrigin.NEW_REQUEST),
                true, true,
                schema("s1", new ParamInfo("version", true, "string")),
                domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertEquals(CoverageState.UNCERTAIN, d.coverage().state());
        assertTrue(d.reasonCodes().contains("ANAPHORA_RESOLUTION_FAILED"));
    }

    // ------------------------------------------------- P0 fail-closed 注入

    @Test
    void injectedExceptionShouldFailClosedToProbeWhenPlansExist() {
        SchemaProvider throwing = id -> {
            throw new IllegalStateException("injected");
        };
        RouterDecision d = router(lexicon(Map.of())).decide(
                baseline(throwing, domain("缺陷密度")));
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("ROUTER_EXCEPTION_FAIL_CLOSED"));
    }

    @Test
    void injectedExceptionShouldFailClosedToAgentWhenNoPlans() {
        // outcome=null 注入 P0 异常：无可执行 Plan → AGENT_FALLBACK（Probe 不可用）
        DirectRouter.BPointInput in = new DirectRouter.BPointInput("缺陷密度",
                null, true, true, baselineSchema(),
                domain("缺陷密度"), () -> Optional.empty());
        RouterDecision d = router(lexicon(Map.of())).decide(in);
        assertEquals(RouteCode.AGENT_FALLBACK, d.code());
        assertTrue(d.reasonCodes().contains("ROUTER_EXCEPTION_FAIL_CLOSED"));
    }

    // ------------------------------------------------------------ 辅助输入

    private static DirectRouter.BPointInput topNInput() {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))), List.of("缺陷密度"));
        return new DirectRouter.BPointInput(
                "缺陷密度最高的部门",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of(), List.of(),
                                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                                "缺陷密度skill", "s1",
                                Map.of("version", "11月版本"))),
                        sel, PlanOrigin.NEW_REQUEST),
                true, true,
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("topN", false, "number"),
                        new ParamInfo("group", false, "string")),
                domain("缺陷密度"), () -> Optional.empty());
    }
}
