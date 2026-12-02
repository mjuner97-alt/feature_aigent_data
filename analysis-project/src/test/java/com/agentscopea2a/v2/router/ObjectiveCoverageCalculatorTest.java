package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DimensionExtraction;
import com.agentscopea2a.v2.skills.SkillCandidateSelection;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1A-1 对账器单测：三步对账 + 四态映射 + 缺口码断言（Doc 2 §8.1/§33 1A-1）。 */
class ObjectiveCoverageCalculatorTest {

    private final ObjectiveCoverageCalculator calculator = new ObjectiveCoverageCalculator();

    // ------------------------------------------------------------ 测试基建

    private static DimensionExtraction extraction(List<String> metrics,
                                                  Map<String, List<String>> extra) {
        return new DimensionExtraction(List.of("11月版本"), List.of(), List.of(),
                List.of("国库组"), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), metrics, "缺陷密度skill", extra);
    }

    private static DirectExecutionPlan plan(String scriptId, Map<String, Object> params,
                                            DimensionExtraction ex) {
        return new DirectExecutionPlan(ex, "缺陷密度skill", scriptId, params);
    }

    private static SkillCandidateSelection selection(List<String> skills,
                                                     List<SkillCandidateSelection.LevelTrackHit> hits,
                                                     List<String> keywords, boolean explicitNamed) {
        return new SkillCandidateSelection(skills, explicitNamed, true, false, keywords, false,
                hits, false, true);
    }

    private static SkillCandidateSelection.LevelTrackHit hit(String skill, List<String> terms) {
        return new SkillCandidateSelection.LevelTrackHit(skill, 2, false, terms, 0);
    }

    /** 单指标、单条目、schema 齐、无整合的 COMPLETE 基准形状。 */
    private static RequestShape completeShape() {
        return new RequestShape("缺陷密度",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0)),
                        List.of()),
                MetricShape.SINGLE_METRIC, RelationshipShape.A_SINGLE_DIMENSION,
                List.of(new DimensionSignal("groupName", List.of("国库组"),
                        ShapeSource.EXTRACTION, false)),
                false, false, null, false, null);
    }

    private static SchemaProvider schema(String scriptId, ParamInfo... params) {
        Map<String, List<ParamInfo>> map = new HashMap<>();
        map.put(scriptId, List.of(params));
        return id -> Optional.ofNullable(map.get(id));
    }

    private static SchemaProvider noSchema() {
        return id -> Optional.empty();
    }

    private static S9Lexicon lexicon(Map<String, S9Lexicon.Binding> bindings) {
        List<S9Lexicon.Word> words = List.of(new S9Lexicon.Word("最高", ShapeType.TOP_N));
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

    private static ObjectiveCoverage eval(RequestShape shape, List<DirectExecutionPlan> plans,
                                          SkillCandidateSelection selection,
                                          SchemaProvider schema, S9Lexicon lex) {
        return new ObjectiveCoverageCalculator().evaluate(new ObjectiveCoverageCalculator.EvalInput(
                shape, plans, selection, true, true, schema, lex));
    }

    private static ObjectiveCoverage evalDemote(RequestShape shape, List<DirectExecutionPlan> plans,
                                                SkillCandidateSelection selection,
                                                SchemaProvider schema, S9Lexicon lex) {
        return new ObjectiveCoverageCalculator(true).evaluate(new ObjectiveCoverageCalculator.EvalInput(
                shape, plans, selection, true, true, schema, lex));
    }

    // ------------------------------------------------------------ 四态基准

    @Test
    void completeBaselineShouldBeComplete() {
        ObjectiveCoverage cov = eval(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("group", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.COMPLETE, cov.state());
        assertTrue(cov.gaps().isEmpty());
    }

    @Test
    void emptyPlansShouldBeUnsupported() {
        ObjectiveCoverage cov = eval(completeShape(), List.of(),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1"), lexicon(Map.of()));
        assertEquals(CoverageState.UNSUPPORTED, cov.state());
        assertEquals("PLAN_COVERAGE_UNSUPPORTED", cov.gaps().get(0).code());
    }

    @Test
    void schemaUnavailableShouldFailClosed() {
        // R-IN-2：params_schema 不可得 ≠ 无参数 → UNCERTAIN
        ObjectiveCoverage cov = eval(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                noSchema(), lexicon(Map.of()));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertEquals("SHAPE_UNCERTAIN", cov.gaps().get(0).code());
    }

    // ------------------------------------------------- Step 1 四道门

    @Test
    void uncarriedMetricWithMultiDisabledShouldBePartial() {
        // 拍板⑤：flag 关多指标 top-1 条目 → MULTI_METRIC_PARTIAL_COVERAGE（PARTIAL）
        RequestShape shape = new RequestShape("q",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0),
                                new MetricSignal("测试用例执行率", "执行率skill", 10)),
                        List.of()),
                MetricShape.MULTI_METRIC_PARTIAL, RelationshipShape.A_SINGLE_DIMENSION,
                List.of(), false, false, null, false, null);
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度")),
                        hit("执行率skill", List.of("测试用例执行率"))),
                List.of("缺陷密度", "测试用例执行率"), false);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                sel,
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("MULTI_METRIC_PARTIAL_COVERAGE", cov.gaps().get(0).code());
    }

    @Test
    void legacyTrackMixingShouldFailToProbe() {
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill", "存量轨skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                List.of("缺陷密度"), false);
        ObjectiveCoverage cov = eval(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                sel,
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("SIGNAL_OUT_OF_DIRECT_COVERAGE", cov.gaps().get(0).code());
    }

    @Test
    void legacyTrackMixingDemotedWhenFullyCarriedAndFlagOn() {
        // 2026/12/02 收窄拍板：存量轨候选在场但指标已被 direct plan 完整承载 → 降级不否决
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill", "存量轨skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                List.of("缺陷密度"), false);
        ObjectiveCoverage cov = evalDemote(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                sel,
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("group", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.COMPLETE, cov.state());
        assertTrue(cov.gaps().isEmpty());
    }

    @Test
    void legacyTrackMixingStillVetoedWhenMetricUncarriedEvenFlagOn() {
        // 收窄边界：指标未完整承载时保持原否决（legacy 候选可能是真正承载者）
        RequestShape shape = new RequestShape("q",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0),
                                new MetricSignal("未闭环问题", "存量轨skill", 5)),
                        List.of()),
                MetricShape.MULTI_METRIC_PARTIAL, RelationshipShape.A_SINGLE_DIMENSION,
                List.of(), false, false, null, false, null);
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill", "存量轨skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                List.of("缺陷密度"), false);
        ObjectiveCoverage cov = evalDemote(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                sel,
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("SIGNAL_OUT_OF_DIRECT_COVERAGE", cov.gaps().get(0).code());
    }

    @Test
    void legacyTrackMixingSkippedWhenExplicitNameMatched() {
        // 显式点名候选不判存量轨混入（点名恒单执行，G6 契约）
        SkillCandidateSelection sel = selection(List.of("缺陷密度skill", "点名skill"),
                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                List.of("缺陷密度"), true);
        ObjectiveCoverage cov = eval(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                sel,
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("group", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.COMPLETE, cov.state());
    }

    @Test
    void compoundBranchConflictShouldBeUncertain() {
        // PA-32：R1 fail-fast → UNCERTAIN（非缺口型 PARTIAL）
        RequestShape shape = new RequestShape("q", completeShape().objectives(),
                MetricShape.SINGLE_METRIC, RelationshipShape.UNCERTAIN,
                completeShape().dimensionSignals(), false, true,
                "compound branches with different shapes", false, null);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertEquals("COMPOUND_BRANCH_SHAPE_MISMATCH", cov.gaps().get(0).code());
    }

    @Test
    void unconsumedResidualShouldBeUncertain() {
        // PA-33：残余门 fail-closed → UNCERTAIN
        RequestShape shape = new RequestShape("q", completeShape().objectives(),
                MetricShape.SINGLE_METRIC, RelationshipShape.UNCERTAIN,
                List.of(), false, false, null, true, "交付质量");
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertEquals("UNCONSUMED_RESIDUAL", cov.gaps().get(0).code());
    }

    // ------------------------------------------------- Step 2 维度对账

    @Test
    void missingRequiredParamShouldBeMismatch() {
        ObjectiveCoverage cov = eval(completeShape(),
                List.of(plan("s1", Map.of("version", "11月版本"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("group", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("INVOCATION_PLAN_MISMATCH", cov.gaps().get(0).code());
    }

    // ------------------------------------------------- Step 3 整合对账

    @Test
    void integrationWithFullBindingShouldPass() {
        // 拍板⑥：值参数+轴参数齐 → 承载成立
        RequestShape shape = new RequestShape("缺陷密度最高的人",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0)),
                        List.of(new IntegrationSignal("最高", ShapeType.TOP_N, null, null))),
                MetricShape.SINGLE_METRIC, RelationshipShape.UNCERTAIN,
                List.of(), false, false, null, false, null);
        Map<String, S9Lexicon.Binding> bindings = new HashMap<>();
        bindings.put("缺陷密度skill|TOP_N", binding("topN", "person"));
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("topN", false, "number"),
                        new ParamInfo("person", false, "string")),
                lexicon(bindings));
        assertEquals(CoverageState.COMPLETE, cov.state());
    }

    @Test
    void integrationWithoutBindingShouldFailClosed() {
        // CF-2：没配 → CAPABILITY_UNDECLARED → PARTIAL（宁可多走 Probe）
        RequestShape shape = new RequestShape("缺陷密度最高的人",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0)),
                        List.of(new IntegrationSignal("最高", ShapeType.TOP_N, null, null))),
                MetricShape.SINGLE_METRIC, RelationshipShape.UNCERTAIN,
                List.of(), false, false, null, false, null);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("CAPABILITY_UNDECLARED", cov.gaps().get(0).code());
    }

    @Test
    void integrationMissingAxisParamShouldFailClosed() {
        // 只有值参数无轴参数 → 组合不齐 → CAPABILITY_UNDECLARED
        RequestShape shape = new RequestShape("缺陷密度最高的人",
                new RequestObjectives(
                        List.of(new MetricSignal("缺陷密度", "缺陷密度skill", 0)),
                        List.of(new IntegrationSignal("最高", ShapeType.TOP_N, null, null))),
                MetricShape.SINGLE_METRIC, RelationshipShape.UNCERTAIN,
                List.of(), false, false, null, false, null);
        Map<String, S9Lexicon.Binding> bindings = new HashMap<>();
        bindings.put("缺陷密度skill|TOP_N", binding("topN", "person"));
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"), extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string"),
                        new ParamInfo("topN", false, "number")),
                lexicon(bindings));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("CAPABILITY_UNDECLARED", cov.gaps().get(0).code());
    }

    // ------------------------------------------------- PL-8 F-ND 禁折叠

    @Test
    void pl8DrillWithExpandOffShouldNotBeComplete() {
        RequestShape shape = new RequestShape("q", completeShape().objectives(),
                MetricShape.SINGLE_METRIC, RelationshipShape.D_DRILL_DOWN,
                List.of(new DimensionSignal("productLine", List.of("产品线B"),
                        ShapeSource.EXTRACTION, false),
                        new DimensionSignal("drillDown", List.of("组维度"),
                                ShapeSource.EXTRACTION, false)),
                false, false, null, false, null);
        ObjectiveCoverage cov = calculator.evaluate(
                new ObjectiveCoverageCalculator.EvalInput(shape,
                        List.of(plan("s1", Map.of("version", "11月版本"),
                                extraction(List.of("缺陷密度"), Map.of()))),
                        selection(List.of("缺陷密度skill"),
                                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                                List.of("缺陷密度"), false),
                        true, false,
                        schema("s1", new ParamInfo("version", true, "string")),
                        lexicon(Map.of())));
        assertEquals(CoverageState.PARTIAL, cov.state());
        assertEquals("DRILL_DOWN_UNEXPRESSED", cov.gaps().get(0).code());
    }

    @Test
    void pl8SwitchReadFailureShouldBeUncertain() {
        RequestShape shape = new RequestShape("q", completeShape().objectives(),
                MetricShape.SINGLE_METRIC, RelationshipShape.D_DRILL_DOWN,
                List.of(new DimensionSignal("productLine", List.of("产品线B"),
                        ShapeSource.EXTRACTION, false),
                        new DimensionSignal("drillDown", List.of("组维度"),
                                ShapeSource.EXTRACTION, false)),
                false, false, null, false, null);
        ObjectiveCoverage cov = calculator.evaluate(
                new ObjectiveCoverageCalculator.EvalInput(shape,
                        List.of(plan("s1", Map.of("version", "11月版本"),
                                extraction(List.of("缺陷密度"), Map.of()))),
                        selection(List.of("缺陷密度skill"),
                                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                                List.of("缺陷密度"), false),
                        true, null,
                        schema("s1", new ParamInfo("version", true, "string")),
                        lexicon(Map.of())));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertEquals("SHAPE_UNCERTAIN", cov.gaps().get(0).code());
    }

    @Test
    void pl8DrillWithExpandOnShouldPass() {
        RequestShape shape = new RequestShape("q", completeShape().objectives(),
                MetricShape.SINGLE_METRIC, RelationshipShape.D_DRILL_DOWN,
                List.of(new DimensionSignal("productLine", List.of("产品线B"),
                        ShapeSource.EXTRACTION, false),
                        new DimensionSignal("drillDown", List.of("组维度"),
                                ShapeSource.EXTRACTION, false)),
                false, false, null, false, null);
        ObjectiveCoverage cov = calculator.evaluate(
                new ObjectiveCoverageCalculator.EvalInput(shape,
                        List.of(plan("s1", Map.of("version", "11月版本"),
                                extraction(List.of("缺陷密度"), Map.of()))),
                        selection(List.of("缺陷密度skill"),
                                List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                                List.of("缺陷密度"), false),
                        true, true,
                        schema("s1", new ParamInfo("version", true, "string")),
                        lexicon(Map.of())));
        assertEquals(CoverageState.COMPLETE, cov.state());
    }

    // ------------------------------------------------- CF-3 指代

    @Test
    void unresolvedAnaphoraShouldBeUncertain() {
        RequestShape shape = new RequestShape("那个应用的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN, List.of(),
                true, false, null, false, null);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertEquals("ANAPHORA_RESOLUTION_FAILED", cov.gaps().get(0).code());
    }

    @Test
    void targetedAnaphoraWrongAxisShouldNotBeRescuedByOtherAxisState() {
        // 1A-10 PA-31 方向 A：T1 问产品线、T2「这个应用的各统计组」——指代目标轴=appName,
        // 上一轮遗留的 productLine STATE 值不得顶住 any-STATE 判定 → 强制 UNCERTAIN
        RequestShape shape = new RequestShape("这个应用的各统计组的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN,
                List.of(new DimensionSignal("productLine", List.of("个人信贷产品线"),
                                ShapeSource.STATE, true),
                        new DimensionSignal("groupName", List.of("各统计组"),
                                ShapeSource.EXTRACTION, false)),
                true, false, null, false, null, "appName");
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "各统计组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertEquals(CoverageState.UNCERTAIN, cov.state());
        assertTrue(cov.gaps().stream().anyMatch(g -> "ANAPHORA_RESOLUTION_FAILED".equals(g.code())),
                "错轴 STATE 值不得消解定向指代");
    }

    @Test
    void targetedAnaphoraSameAxisStateResolves() {
        // 「这个产品线的各统计组」+ T1 productLine peer → 同轴 STATE 值消解, 不出缺口
        RequestShape shape = new RequestShape("这个产品线的各统计组的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN,
                List.of(new DimensionSignal("productLine", List.of("个人信贷产品线"),
                        ShapeSource.STATE, true)),
                true, false, null, false, null, "productLine");
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "各统计组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertTrue(cov.gaps().stream().noneMatch(g -> "ANAPHORA_RESOLUTION_FAILED".equals(g.code())));
    }

    @Test
    void targetedAnaphoraSameAxisExtractionResolves() {
        // 指代词后紧跟名词且当轮抽取已显式给出该轴值（「这个应用F-ABC」）→ 自消解, 不查 STATE
        RequestShape shape = new RequestShape("这个应用F-ABC的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN,
                List.of(new DimensionSignal("appName", List.of("F-ABC"),
                        ShapeSource.EXTRACTION, false)),
                true, false, null, false, null, "appName");
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertTrue(cov.gaps().stream().noneMatch(g -> "ANAPHORA_RESOLUTION_FAILED".equals(g.code())));
    }

    @Test
    void bareAnaphoraWithOwnExtractionValueResolves() {
        // 「这个个贷的各统计组」：裸指代 + 当轮抽取已带 productLine 值（probe 轨不落状态,
        // STATE 通道为空）→ 问题自带口径, 自洽不拦（E2E 2026-11-30 实证误伤后收口）
        RequestShape shape = new RequestShape("这个个贷的各统计组的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN,
                List.of(new DimensionSignal("productLine", List.of("个人信贷产品线"),
                        ShapeSource.EXTRACTION, false)),
                true, false, null, false, null, null);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "各统计组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertTrue(cov.gaps().stream().noneMatch(g -> "ANAPHORA_RESOLUTION_FAILED".equals(g.code())));
    }

    @Test
    void bareAnaphoraWithEmptyChannelsShouldFail() {
        // 裸指代 + STATE 空 + EXTRACTION 空 → 仍 fail-closed（原 CF-3 语义）
        RequestShape shape = new RequestShape("刚才那个的缺陷密度",
                completeShape().objectives(), MetricShape.SINGLE_METRIC,
                RelationshipShape.UNCERTAIN, List.of(),
                true, false, null, false, null, null);
        ObjectiveCoverage cov = eval(shape,
                List.of(plan("s1", Map.of("version", "11月版本", "group", "国库组"),
                        extraction(List.of("缺陷密度"), Map.of()))),
                selection(List.of("缺陷密度skill"), List.of(hit("缺陷密度skill", List.of("缺陷密度"))),
                        List.of("缺陷密度"), false),
                schema("s1", new ParamInfo("version", true, "string")),
                lexicon(Map.of()));
        assertTrue(cov.gaps().stream().anyMatch(g -> "ANAPHORA_RESOLUTION_FAILED".equals(g.code())));
    }
}
