package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.skills.DimensionSpanScanner;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DimensionExtraction;
import com.agentscopea2a.v2.skills.SkillCandidateSelection;
import com.agentscopea2a.v2.router.ShapeExtractor.ShapeInput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1A-1 提取器单测：五视角提取 + Case 形态识别 + PA-32/PA-33 守卫门边界（Doc 2 §33 1A-1）。 */
class ShapeExtractorTest {

    private static S9Lexicon lexicon() {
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
                return Optional.empty();
            }
        };
    }

    private static ShapeExtractor extractor() {
        DimensionSpanScanner scanner =
                new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L);
        return new ShapeExtractor(scanner, lexicon());
    }

    private static ShapeInput input(String question, SkillCandidateSelection selection,
                                    List<DirectExecutionPlan> plans,
                                    Optional<DimensionState.PeerDimension> state) {
        return new ShapeInput(question, selection, plans, () -> state);
    }

    private static SkillCandidateSelection selection(List<String> skills,
                                                     List<SkillCandidateSelection.LevelTrackHit> hits,
                                                     List<String> keywords) {
        return new SkillCandidateSelection(skills, false, true, false, keywords, false,
                hits, false, true);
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

    // ---------------------------------------------------------- 视角 1 指标

    @Test
    void singleMetricSingleDimensionShouldBeCase1ShapeA() {
        // FP-06 形态：11月版本杭州开发一部的缺陷密度 → 单指标；dept 轴 → A
        ShapeInput in = input("11月版本杭州开发一部的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 9)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of("杭州开发一部"), List.of(), List.of(),
                        List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(MetricShape.SINGLE_METRIC, shape.metricShape());
        assertEquals(RelationshipShape.A_SINGLE_DIMENSION, shape.relationshipShape());
        assertFalse(shape.compoundBranchConflict());
        assertFalse(shape.unconsumedResidual());
        assertFalse(shape.anaphoraPresent());
        assertEquals(1, shape.objectives().metrics().size());
        assertEquals("缺陷密度", shape.objectives().metrics().get(0).term());
        assertEquals(ShapeSource.EXTRACTION, shape.dimensionSignals().get(0).source());
    }

    @Test
    void fallbackInjectedHitShouldBeFiltered() {
        // 拍板④：firstMentionPos=MAX_VALUE 的分组保底注入词不计入 metrics
        ShapeInput in = input("缺陷密度",
                selection(List.of("缺陷密度skill", "保底skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 0),
                                new SkillCandidateSelection.LevelTrackHit(
                                        "保底skill", 3, false, List.of("保底词"), Integer.MAX_VALUE)),
                        List.of("缺陷密度", "保底词")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(1, shape.objectives().metrics().size());
        assertEquals("缺陷密度", shape.objectives().metrics().get(0).term());
        assertEquals(MetricShape.SINGLE_METRIC, shape.metricShape());
    }

    @Test
    void subsumedSubstringMetricShouldBeAbsorbed() {
        // 1A-10 FP-01 冒烟发现：缺陷密度skill 命中「缺陷密度」时，另一 skill 的子串命中词
        // 「缺陷」（mention 完全落在「缺陷密度」内）不是独立指标，吸收
        ShapeInput in = input("11月版本国库组的缺陷密度",
                selection(List.of("缺陷密度skill", "保底skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                        "缺陷密度skill", 2, false, List.of("缺陷密度"), 9),
                                new SkillCandidateSelection.LevelTrackHit(
                                        "保底skill", 1, false, List.of("缺陷"), 9)),
                        List.of("缺陷密度", "缺陷")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(1, shape.objectives().metrics().size());
        assertEquals("缺陷密度", shape.objectives().metrics().get(0).term());
    }

    @Test
    void parallelMentionsOfSubstringMetricShouldSurvive() {
        // 「缺陷和缺陷密度」并列提法：「缺陷」有独立 mention（不在「缺陷密度」内）→ 保留
        ShapeInput in = input("11月版本国库组的缺陷和缺陷密度",
                selection(List.of("缺陷密度skill", "保底skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                        "缺陷密度skill", 2, false, List.of("缺陷密度"), 12),
                                new SkillCandidateSelection.LevelTrackHit(
                                        "保底skill", 1, false, List.of("缺陷"), 9)),
                        List.of("缺陷密度", "缺陷")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(2, shape.objectives().metrics().size());
    }

    // ------------------------------------------------- 视角 3 整合 + 指代屏蔽

    @Test
    void s9SpanShouldSwallowAnaphoraTail() {
        // PA-32 span 断言：「最高的那个人」整体吞为 S-9 span，不触发指代
        ShapeInput in = input("缺陷密度最高的那个人",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 0)),
                        List.of("缺陷密度")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.anaphoraPresent(), "span 内指代词不得触发指代信号");
        assertEquals(1, shape.objectives().integrations().size());
        assertEquals(ShapeType.TOP_N, shape.objectives().integrations().get(0).shapeType());
        assertNull(shape.objectives().integrations().get(0).axis());
    }

    @Test
    void standaloneAnaphoraShouldUnlockStateChannel() {
        // 「那个应用的缺陷密度」→ 指代信号 → 状态通道查询（PL-4）
        ShapeInput in = input("那个应用的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 5)),
                        List.of("缺陷密度")),
                List.of(),
                Optional.of(new DimensionState.PeerDimension(
                        DimensionState.PeerDimensionType.APPLICATION, List.of("应用A"))));
        RequestShape shape = extractor().extract(in);
        assertTrue(shape.anaphoraPresent());
        assertEquals(1, shape.dimensionSignals().stream()
                .filter(s -> s.source() == ShapeSource.STATE).count());
        assertEquals("appName", shape.dimensionSignals().stream()
                .filter(s -> s.source() == ShapeSource.STATE).findFirst().orElseThrow().dimKey());
    }

    // ------------------------------------------------ 双分支门（PA-32，R1）

    @Test
    void compoundDualBranchDifferentShapesShouldTriggerR1() {
        // PA-32：段①维度值聚合 + 段②黏 S-9 加工词 → UNCERTAIN
        ShapeInput in = input("11月版本国库组的缺陷密度和那个人的缺陷密度最高",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 9)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of("国库组"), List.of(),
                        List.of(), List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertTrue(shape.compoundBranchConflict());
        assertEquals(RelationshipShape.UNCERTAIN, shape.relationshipShape());
    }

    @Test
    void compoundSameShapeConjunctionShouldNotTrigger() {
        // 「缺陷密度和代码量」同为普通指标、同脚本一次出两列 → 不触发
        ShapeInput in = input("国库组的缺陷密度和代码量",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度", "代码量"), 4)),
                        List.of("缺陷密度", "代码量")),
                List.of(plan(extraction(List.of(), List.of("国库组"), List.of(),
                        List.of(), List.of(), List.of("缺陷密度", "代码量"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.compoundBranchConflict());
        assertEquals(MetricShape.MULTI_METRIC_COMPLETE, shape.metricShape());
    }

    @Test
    void singleBranchArgmaxShouldNotTrigger() {
        // 单分支 argmax（「缺陷密度最高的前十个人」）不触发，走 Step 3 正常判决
        ShapeInput in = input("缺陷密度最高的前十个人",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 0)),
                        List.of("缺陷密度")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.compoundBranchConflict());
        assertEquals(MetricShape.SINGLE_METRIC, shape.metricShape());
        assertEquals(1, shape.objectives().integrations().size());
    }

    // ------------------------------------------------- 残余门（拍板 B，PA-33）

    @Test
    void unconsumedResidualShouldFire() {
        // PA-33：交付质量任何词表零命中 → 残余「交付质量」≥2 字
        ShapeInput in = input("看缺陷密度和交付质量",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 1)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertTrue(shape.unconsumedResidual());
        assertEquals("交付质量", shape.residualSnippet());
    }

    @Test
    void allNoiseResidualShouldNotFire() {
        // 「帮我看看缺陷密度怎么样」全噪音残余 → 不触发
        ShapeInput in = input("帮我看看缺陷密度怎么样",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 4)),
                        List.of("缺陷密度")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.unconsumedResidual());
    }

    @Test
    void wrappedLexiconWordShouldNotResidual() {
        // 「缺陷密度率」⊃「缺陷密度」裹长变形 → 率 1 字 < 2 不归残余门
        ShapeInput in = input("国库组的缺陷密度率",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 4)),
                        List.of("缺陷密度")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.unconsumedResidual());
    }

    // ------------------------------------------------- 视角 4 关系形态

    @Test
    void drillDownShouldJudgeShapeD() {
        ShapeInput in = input("产品线B各统计组的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 7)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of("产品线B"),
                        List.of(), List.of("缺陷密度"),
                        Map.of("drillDown", List.of("组维度"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.D_DRILL_DOWN, shape.relationshipShape());
    }

    @Test
    void multipleDrillTargetsShouldJudgeShapeE() {
        ShapeInput in = input("各应用再按统计组展开看缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 10)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"),
                        Map.of("drillDown", List.of("应用", "统计组"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.E_MULTI_DRILL_DOWN, shape.relationshipShape());
    }

    @Test
    void crossLevelAxesShouldJudgeShapeB() {
        ShapeInput in = input("杭州开发一部张三的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 9)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of("杭州开发一部"), List.of(), List.of(),
                        List.of(), List.of(), List.of("缺陷密度"),
                        Map.of("person", List.of("张三"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.B_CROSS_LEVEL, shape.relationshipShape());
    }

    @Test
    void peerAxesShouldJudgeShapeC() {
        ShapeInput in = input("应用A和产品线B的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 8)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of("应用A"),
                        List.of("产品线B"), List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.C_MULTI_PEER, shape.relationshipShape());
    }

    @Test
    void noDimensionSignalShouldBeUncertain() {
        // PL-6：空来源 ≠ 简单票——零维度信号不得判 A
        ShapeInput in = input("缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 0)),
                        List.of("缺陷密度")),
                List.of(), Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.UNCERTAIN, shape.relationshipShape());
    }

    // ------------------------------------------------- 多值时间参数（FP-05 形态）

    @Test
    void timeValueNotCountedAsDimensionAxis() {
        // 「11月版本和10月版本国库组的缺陷密度」：版本多值是时间键，不计维度轴
        ShapeInput in = input("11月版本和10月版本国库组的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 13)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of("国库组"), List.of(),
                        List.of(), List.of("11月版本", "10月版本"),
                        List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertEquals(RelationshipShape.A_SINGLE_DIMENSION, shape.relationshipShape());
        assertFalse(shape.compoundBranchConflict());
        assertFalse(shape.unconsumedResidual());
    }

    // ------------------------------------- 动态维度词剥离（1A-10 FP-07/FP-08 实证）

    @Test
    void firedDynamicKeyAliasWordShouldNotResidual() {
        // FP-08：杭研→dimension=部门 / drillDown=杭研维度，键出场后其明文 alias「杭研」剥离
        DimensionSpanScanner scanner =
                new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L);
        List<DimensionKeyConfig> keys = List.of(
                new DimensionKeyConfig(23L, "dimension", "统计维度", false,
                        List.of(new DimensionKeyConfig.AliasMapping("杭研", "部门", null)), true, null),
                new DimensionKeyConfig(24L, "drillDown", "下钻维度", false,
                        List.of(new DimensionKeyConfig.AliasMapping("杭研", "杭研维度", null)), true, null));
        ShapeExtractor withKeys = new ShapeExtractor(scanner, lexicon(), () -> keys);
        ShapeInput in = input("11月版本杭研的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 4)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of("11月版本"), List.of("缺陷密度"),
                        Map.of("dimension", List.of("部门"), "drillDown", List.of("杭研维度"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = withKeys.extract(in);
        assertFalse(shape.unconsumedResidual(), "出场键的明文 alias 不得计残余");
    }

    @Test
    void firedDynamicKeyLabelShouldNotResidual() {
        // FP-07（适配输入）：prodDate 非内置键 label「投产日期」随键出场剥离
        DimensionSpanScanner scanner =
                new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L);
        List<DimensionKeyConfig> keys = List.of(
                new DimensionKeyConfig(30L, "prodDate", "投产日期", false,
                        List.of(), true, null));
        ShapeExtractor withKeys = new ShapeExtractor(scanner, lexicon(), () -> keys);
        ShapeInput in = input("投产日期11月10日的11月版本缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 12)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of("11月版本"), List.of("缺陷密度"),
                        Map.of("prodDate", List.of("2026-11-10"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = withKeys.extract(in);
        assertFalse(shape.unconsumedResidual(), "出场非内置键 label 不得计残余");
    }

    @Test
    void unfiredKeyAliasShouldStillResidual() {
        // 键未出场（无 prodDate 提取）时 label 不剥 →「投产日期」仍计残余（fail-closed）
        ShapeInput in = input("投产日期11月10日的11月版本缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 12)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of("11月版本"), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertTrue(shape.unconsumedResidual());
        assertEquals("投产日期", shape.residualSnippet());
    }

    // ------------------------------------- 部门简称正则轨消纳（2026/11/30 路由误判 Probe 实证）

    @Test
    void deptAbbreviationShouldNotResidualWhenDeptAxisConsumed() {
        // 「杭州三部」经 EXPLICIT_DEPT 正则轨归一成标准名「杭州开发三部」，按值字面
        // 剥离覆盖不到原文简称 → 简称 span 必须计入已消纳（否则残余门误判 UNCERTAIN 转 Probe）
        ShapeInput in = input("杭州三部7月完成率",
                selection(List.of("q2_1skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "q2_1skill", 2, false, List.of("完成率"), 6)),
                        List.of("完成率")),
                List.of(plan(extraction(List.of("杭州开发三部"), List.of(), List.of(),
                        List.of(), List.of("2026年7月份版本"), List.of("完成率"), Map.of()),
                        "q2_1skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.unconsumedResidual(), "部门简称不得计残余");
        assertEquals("杭州开发三部", shape.dimensionSignals().get(0).values().get(0));
    }

    @Test
    void bareDeptSuffixAloneShouldNotResidualWhenDeptAxisConsumed() {
        // 裸「三部」同样命中 EXPLICIT_DEPT 正则轨（normalizeDepartment → 杭州开发三部）
        ShapeInput in = input("三部7月完成率",
                selection(List.of("q2_1skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "q2_1skill", 2, false, List.of("完成率"), 4)),
                        List.of("完成率")),
                List.of(plan(extraction(List.of("杭州开发三部"), List.of(), List.of(),
                        List.of(), List.of("2026年7月份版本"), List.of("完成率"), Map.of()),
                        "q2_1skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertFalse(shape.unconsumedResidual(), "裸部门简称不得计残余");
    }

    @Test
    void deptLikeTokenShouldStillResidualWhenDeptAxisNotConsumed() {
        // 提取轨未消费部门轴（deptName 空）时简称不剥 → 仍计残余（fail-closed 不放宽）
        ShapeInput in = input("杭州三部7月完成率",
                selection(List.of("q2_1skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "q2_1skill", 2, false, List.of("完成率"), 6)),
                        List.of("完成率")),
                List.of(plan(extraction(List.of(), List.of(), List.of(),
                        List.of(), List.of("2026年7月份版本"), List.of("完成率"), Map.of()),
                        "q2_1skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = extractor().extract(in);
        assertTrue(shape.unconsumedResidual(), "部门轴未消费时简称仍计残余");
    }

    // ------------------------------------- 变体消纳（残余门变体消纳方案.md 方案A）

    /** 变体消纳开关可调提取器（dimensionKeySupplier 可空）。 */
    private static ShapeExtractor variantExtractor(List<DimensionKeyConfig> keys,
                                                   boolean variantSpanConsumeEnabled) {
        DimensionSpanScanner scanner =
                new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L);
        return new ShapeExtractor(scanner, lexicon(), () -> keys, variantSpanConsumeEnabled);
    }

    @Test
    void bareAppVariantSpanShouldConsumeWhenFlagOn() {
        // FMBM→F-FMBM 形态差：appName 轨消费后，裸码命中段消纳，不再误判残余
        ShapeInput in = input("fmbm的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 5)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of("F-FMBM"),
                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape on = variantExtractor(null, true).extract(in);
        assertFalse(on.unconsumedResidual(), "appName 轨消费的裸码变体段不得计残余");
        RequestShape off = variantExtractor(null, false).extract(in);
        assertTrue(off.unconsumedResidual(), "开关 OFF 时行为不变（裸码仍计残余）");
        assertEquals("fmbm", off.residualSnippet());
    }

    @Test
    void trueResidualShouldStillFireWithFlagOn() {
        // 负例：未消费的「加班时长」在 flag ON 下仍计残余（fail-closed 不放宽）
        ShapeInput in = input("fmbm和加班时长的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 10)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of("F-FMBM"),
                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = variantExtractor(null, true).extract(in);
        assertTrue(shape.unconsumedResidual(), "真残余不得被变体消纳洗白");
        assertEquals("加班时长", shape.residualSnippet());
    }

    @Test
    void bareAppStopwordShouldNotBeConsumed() {
        // BARE_APP_STOP 技术词（sql）不补 F- 前缀也不消纳 → 仍计残余
        ShapeInput in = input("fmbm和sql的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 8)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of("F-FMBM"),
                        List.of(), List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = variantExtractor(null, true).extract(in);
        assertTrue(shape.unconsumedResidual(), "技术词不得被消纳");
        assertEquals("sql", shape.residualSnippet());
    }

    @Test
    void deptVariantShouldConsumeWhenFlagOn() {
        // 部门简称 span 消纳收编进键驱动提供器后行为等价（回归）
        ShapeInput in = input("杭州三部7月完成率",
                selection(List.of("q2_1skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "q2_1skill", 2, false, List.of("完成率"), 6)),
                        List.of("完成率")),
                List.of(plan(extraction(List.of("杭州开发三部"), List.of(), List.of(),
                        List.of(), List.of("2026年7月份版本"), List.of("完成率"), Map.of()),
                        "q2_1skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = variantExtractor(null, true).extract(in);
        assertFalse(shape.unconsumedResidual(), "flag ON 部门简称消纳行为不变");
    }

    @Test
    void firedKeyAliasSpanShouldConsumeWhenFlagOn() {
        // 出场键词表词（杭研）按段消纳：与 D-11 剥离词双保险，行为等价不放大
        List<DimensionKeyConfig> keys = List.of(
                new DimensionKeyConfig(23L, "dimension", "统计维度", false,
                        List.of(new DimensionKeyConfig.AliasMapping("杭研", "部门", null)), true, null),
                new DimensionKeyConfig(24L, "drillDown", "下钻维度", false,
                        List.of(new DimensionKeyConfig.AliasMapping("杭研", "杭研维度", null)), true, null));
        ShapeInput in = input("杭研的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 6)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"),
                        Map.of("dimension", List.of("部门"), "drillDown", List.of("杭研维度"))),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = variantExtractor(keys, true).extract(in);
        assertFalse(shape.unconsumedResidual(), "出场键词表词段不得计残余");
    }

    // ------------------------------------- 残留门通用排除词（管理页第四 Tab，2026/12/02）

    /** 通用排除词提取器（dimensionKeySupplier 可空，键不出场场景）。 */
    private static ShapeExtractor genericExtractor(List<String> genericWords) {
        DimensionSpanScanner scanner =
                new DimensionSpanScanner(() -> List.of(), () -> null, 60_000L);
        return new ShapeExtractor(scanner, lexicon(), null, false,
                genericWords == null ? null : () -> genericWords);
    }

    /** 无键出场的杭研问句（方案A 键驱动消纳覆盖不到的形态：脚本没配 dimension/drillDown 键）。 */
    private static ShapeInput hangyanInput() {
        return input("杭研的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 6)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
    }

    @Test
    void genericStripWordShouldConsumeResidual() {
        // 管理员配置「杭研」→ 无条件剥离，键不出场也消纳
        RequestShape shape = genericExtractor(List.of("杭研")).extract(hangyanInput());
        assertFalse(shape.unconsumedResidual(), "通用排除词应无条件剥离");
    }

    @Test
    void genericStripWordAbsentShouldStillResidual() {
        // 未配置（null supplier）/空列表 = 行为与现状一致，杭研仍计残余
        ShapeExtractor noSupplier = genericExtractor(null);
        ShapeExtractor emptyList = genericExtractor(List.of());
        for (ShapeExtractor ex : List.of(noSupplier, emptyList)) {
            RequestShape shape = ex.extract(hangyanInput());
            assertTrue(shape.unconsumedResidual(), "未配置排除词时不得放宽");
            assertEquals("杭研", shape.residualSnippet());
        }
    }

    @Test
    void genericStripWordShouldNormalize() {
        // 配置词带空格/大写 → normalize（lowercase+trim）后与 normalized 问句同坐标系命中
        ShapeInput in = input("fmbm的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 6)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = genericExtractor(List.of(" Fmbm ")).extract(in);
        assertFalse(shape.unconsumedResidual(), "排除词应经 normalize 后剥离");
    }

    @Test
    void genericStripWordShouldNotMaskTrueResidual() {
        // 排除词只剥自身命中段：真残余（加班时长）不受放宽
        ShapeInput in = input("杭研和加班时长的缺陷密度",
                selection(List.of("缺陷密度skill"),
                        List.of(new SkillCandidateSelection.LevelTrackHit(
                                "缺陷密度skill", 2, false, List.of("缺陷密度"), 10)),
                        List.of("缺陷密度")),
                List.of(plan(extraction(List.of(), List.of(), List.of(), List.of(),
                        List.of(), List.of("缺陷密度"), Map.of()),
                        "缺陷密度skill", "s1", Map.of())),
                Optional.empty());
        RequestShape shape = genericExtractor(List.of("杭研")).extract(in);
        assertTrue(shape.unconsumedResidual(), "排除词外的真残余仍应触发");
        assertEquals("加班时长", shape.residualSnippet());
    }

    @Test
    void genericStripWordShortEntryShouldBeIgnored() {
        // normalize 后不足 2 字的条目不入剥离词集（防剥离面过大）
        ShapeExtractor ex = genericExtractor(List.of("a", "杭"));
        RequestShape shape = ex.extract(hangyanInput());
        assertTrue(shape.unconsumedResidual(), "过短排除词不得生效");
    }
}
