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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 1A-3 Direct Coverage Guard 单测（§9 CV-1~CV-7 逐条 + NG-1 断言；§33 1A-3）。
 *
 * <p>与 DirectRouterTest 分工：该类已覆盖 CV-1（基线 COMPLETE）/CV-3（UNSUPPORTED）/CV-4
 * 三变体/CV-5 N-3/CV-6 N-5/CV-7 确定性；本类补齐 CV-2 PARTIAL 变体（多指标无承载、
 * PL-8 禁折叠）、CV-4 PL-8 null 变体、CV-5 PA-05 多值×scalar 形态、NG-1 结构性断言、
 * 四态附依据（CoverageGap detail 非空）断言。
 */
class DirectCoverageGuardTest {

    // ------------------------------------------------------------ 测试基建

    private static DirectRouter router() {
        return new DirectRouter(new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L),
                lexicon(Map.of()));
    }

    private static S9Lexicon lexicon(Map<String, S9Lexicon.Binding> bindings) {
        return new S9Lexicon() {
            @Override
            public List<S9Lexicon.Word> words() {
                return List.of();
            }

            @Override
            public Optional<S9Lexicon.Binding> binding(String skillName, ShapeType shapeType) {
                return Optional.ofNullable(bindings.get(skillName + "|" + shapeType));
            }
        };
    }

    private static SkillCandidateSelection selection(List<String> keywords,
                                                     List<SkillCandidateSelection.LevelTrackHit> hits) {
        return new SkillCandidateSelection(List.of("缺陷密度skill"), false, true, false,
                keywords, false, hits, false, true);
    }

    private static SkillCandidateSelection.LevelTrackHit hit(List<String> terms) {
        return new SkillCandidateSelection.LevelTrackHit("缺陷密度skill", 2, false, terms, 0);
    }

    private static DimensionExtraction extraction(List<String> dept, List<String> productLine,
                                                  List<String> metrics,
                                                  Map<String, List<String>> extra) {
        return new DimensionExtraction(List.of("11月版本"), List.of(), dept, List.of(), List.of(),
                productLine, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                metrics, "缺陷密度skill", extra);
    }

    private static DirectExecutionPlan plan(DimensionExtraction ex, Map<String, Object> params) {
        return new DirectExecutionPlan(ex, "缺陷密度skill", "s1", params);
    }

    private static SchemaProvider schema(String scriptId, ParamInfo... params) {
        Map<String, List<ParamInfo>> map = new HashMap<>();
        map.put(scriptId, List.of(params));
        return id -> Optional.ofNullable(map.get(id));
    }

    private static SchemaProvider baselineSchema() {
        return schema("s1", new ParamInfo("version", true, "string"),
                new ParamInfo("dept", true, "string"));
    }

    private static CoverageDomainIndex domain(String... terms) {
        java.util.Set<String> set = java.util.Set.of(terms);
        return new CoverageDomainIndex() {
            @Override
            public java.util.Set<String> coverageTerms() {
                return set;
            }

            @Override
            public boolean available() {
                return true;
            }
        };
    }

    /** 四态附依据断言（1A-3 Exit：可解释）：非 COMPLETE 时缺口必须 code+detail 齐备。 */
    private static void assertExplainable(RouterDecision d) {
        if (d.coverage().state() != CoverageState.COMPLETE) {
            assertFalse(d.coverage().gaps().isEmpty(),
                    "非 COMPLETE 四态必须附带缺口依据");
            for (CoverageGap gap : d.coverage().gaps()) {
                assertNotNull(gap.code(), "gap code missing");
                assertNotNull(gap.detail(), "gap detail missing (不可解释缺口): " + gap.code());
            }
        }
    }

    // ---------------------------------------------------------- CV-2a 多指标无承载

    @Test
    void cv2MultiMetricUncoveredByTop1EntryShouldBePartial() {
        // 拍板⑤：multi-exec 关时双指标仅 top-1 条目承载 → PARTIAL（非 CV-5）
        SkillCandidateSelection sel = selection(List.of("缺陷密度"),
                List.of(hit(List.of("缺陷密度", "代码量"))));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本缺陷密度和代码量",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of("杭州开发一部"), List.of(),
                                        List.of("缺陷密度"), Map.of()),
                                Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                        sel, PlanOrigin.NEW_REQUEST),
                false, true, baselineSchema(), domain("缺陷密度", "代码量"),
                () -> Optional.empty());
        RouterDecision d = router().decide(in);
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("MULTI_METRIC_PARTIAL_COVERAGE"));
        assertFalse(d.reasonCodes().contains("INVOCATION_PLAN_MISMATCH"),
                "拍板⑤：多指标无承载归 PARTIAL 缺口，非 CV-5");
        assertEquals(TriState.FAIL, f2(d, 9).state(), "F-2 第 9 项未覆盖 Objective 应 FAIL");
        assertExplainable(d);
    }

    // ---------------------------------------------------------- CV-2b PL-8 禁折叠

    @Test
    void cv2ProductLineDrillDownWithExpandOffShouldBePartial() {
        // PL-8：产品线有值 + 下钻词 → expand OFF 时不得 COMPLETE（F-ND 禁折叠）
        Map<String, List<String>> extra = Map.of("drillDown", List.of("分布"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本产品线B的缺陷密度分布",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of("产品线B"),
                                        List.of("缺陷密度"), extra),
                                Map.of("version", "11月版本", "productLine", "产品线B"))),
                        selection(List.of("缺陷密度"), List.of(hit(List.of("缺陷密度")))),
                        PlanOrigin.NEW_REQUEST),
                true, false, baselineSchema(), domain("缺陷密度"),
                () -> Optional.empty());
        RouterDecision d = router().decide(in);
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("DRILL_DOWN_UNEXPRESSED"));
        assertEquals(TriState.FAIL, f2(d, 8).state(), "F-2 第 8 项维度关系应 FAIL");
        assertExplainable(d);
    }

    // ---------------------------------------------------------- CV-4 PL-8 null 变体

    @Test
    void cv4ExpandSwitchReadFailureShouldBeUncertain() {
        Map<String, List<String>> extra = Map.of("drillDown", List.of("分布"));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本产品线B的缺陷密度分布",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of(), List.of("产品线B"),
                                        List.of("缺陷密度"), extra),
                                Map.of("version", "11月版本", "productLine", "产品线B"))),
                        selection(List.of("缺陷密度"), List.of(hit(List.of("缺陷密度")))),
                        PlanOrigin.NEW_REQUEST),
                true, null, baselineSchema(), domain("缺陷密度"),
                () -> Optional.empty());
        RouterDecision d = router().decide(in);
        assertEquals(CoverageState.UNCERTAIN, d.coverage().state(),
                "PL-8 开关读取失败 = 事实不可得 → UNCERTAIN fail-closed");
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertExplainable(d);
    }

    // ---------------------------------------------------------- CV-5 PA-05 多值×scalar

    @Test
    void cv5MultiValueScalarParamShouldRequireRepeatedInvocation() {
        // PA-05：双部门 × scalar 参数 = 同 skill 重复调用，单 Plan 表达不了 → F-2 第 5 项 FAIL
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本杭州开发一部和杭州开发二部的缺陷密度",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of("杭州开发一部", "杭州开发二部"), List.of(),
                                        List.of("缺陷密度"), Map.of()),
                                Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                        selection(List.of("缺陷密度"), List.of(hit(List.of("缺陷密度")))),
                        PlanOrigin.NEW_REQUEST),
                true, true, baselineSchema(), domain("缺陷密度"),
                () -> Optional.empty());
        RouterDecision d = router().decide(in);
        assertEquals(CoverageState.COMPLETE, d.coverage().state(),
                "PA-05 是执行实例形态缺口（F-2 第 5 项），非覆盖缺口");
        assertEquals(RouteCode.PROBE_THEN_AGENT, d.code());
        assertTrue(d.reasonCodes().contains("REPEATED_INVOCATION_REQUIRED"));
        assertEquals(TriState.FAIL, f2(d, 5).state(), "F-2 第 5 项执行实例数量应 FAIL");
        assertTrue(d.f2Items().stream().allMatch(i -> i.index() == 5 || i.state() == TriState.PASS),
                "其余九项应保持 PASS（单点归因）");
        assertExplainable(d);
    }

    // ---------------------------------------------------------- NG-1 结构性断言

    @Test
    void ng1PartialCoverageMustNeverAdmitFastPath() {
        // NG-1（C-2）：Coverage=PARTIAL 时无论清单如何不得进 Fast Path；
        // 「全 PASS + PARTIAL」结构性不可达——F-2 第 4 项直接镜像 coverage 状态。
        SkillCandidateSelection sel = selection(List.of("缺陷密度"),
                List.of(hit(List.of("缺陷密度", "代码量"))));
        DirectRouter.BPointInput in = new DirectRouter.BPointInput(
                "11月版本缺陷密度和代码量",
                new DirectPlanningOutcome(
                        List.of(plan(extraction(List.of("杭州开发一部"), List.of(),
                                        List.of("缺陷密度"), Map.of()),
                                Map.of("version", "11月版本", "dept", "杭州开发一部"))),
                        sel, PlanOrigin.NEW_REQUEST),
                false, true, baselineSchema(), domain("缺陷密度", "代码量"),
                () -> Optional.empty());
        RouterDecision d = router().decide(in);
        assertEquals(CoverageState.PARTIAL, d.coverage().state());
        assertNotEquals(RouteCode.DIRECT_FAST_PATH, d.code(), "NG-1: PARTIAL 不得 Fast Path");
        assertFalse(d.fastPathAdmitted());
        assertEquals(TriState.FAIL, f2(d, 4).state(),
                "F-2 第 4 项镜像 coverage，PARTIAL 时必 FAIL（全 PASS+PARTIAL 不可达）");
    }

    private static RouterDecision.F2Item f2(RouterDecision d, int index) {
        return d.f2Items().stream().filter(i -> i.index() == index).findFirst().orElseThrow();
    }
}
