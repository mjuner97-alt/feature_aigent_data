package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.skills.DimensionSpanScanner;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectPlanningOutcome;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Rule-Based Fast Path Router 核心（Doc 2 §33 1A-2；§10 决策表 + §11 CF 判定式 + F-0）。
 *
 * <p>纯规则零 LLM（I-1/NG-6）、零硬编码词表（I-2/NG-7，F-0 词表走
 * {@link CoverageDomainIndex} 元数据）、无数值 Confidence（C-1/NG-30）。
 * B 点主判定：Ask Plan 豁免由挂接层先行（§10.4），本类对到达输入做
 * P0-P4 决策表映射（§10.2）+ CF-5 AND 门（F-0 ∧ Coverage=COMPLETE ∧
 * F-2 十项全 PASS ∧ N-1~N-7 零命中 ∧ 无 P0）。
 *
 * <p>fail-closed（I-7）：内部异常 P0 → plans 非空 PROBE_THEN_AGENT / 空 AGENT_FALLBACK；
 * CoverageDomainIndex 不可得 → F-0 UNRESOLVED → UNCERTAIN（CF-4 事实不可得路径）。
 *
 * <p>N 表触发源说明（封闭表结构条目）：N-3 读覆盖缺口 INVOCATION_PLAN_MISMATCH；
 * N-5 = 跨结果整合形态（COMPARISON/TREND/DISCOVERY）；N-6 = 指代通道值未投影进
 * 任何 Plan 参数（PL-7④ 保守升级）；N-7 = 时间 span 在场但既未进 Plan 参数也未进
 * 维度信号（既有时间轨归一失败且未反问的边缘形态）。N-1/N-2/N-4 在当前提取基建
 * （EXTRACTION/STATE 双源，键均来自配置化提取）无确定性触发源，本版不触发，
 * 触发源随信号源扩展按契约修订加入（CF-6 封闭性）。
 */
public class DirectRouter {

    private static final Logger log = LoggerFactory.getLogger(DirectRouter.class);

    /** 跨结果整合形态（N-5）：单次执行承载不了，需执行后整合。 */
    private static final Set<ShapeType> CROSS_RESULT_TYPES =
            Set.of(ShapeType.COMPARISON, ShapeType.TREND, ShapeType.DISCOVERY);

    /** 时间类参数/维度键判定片段（N-7 结构性判定；小写包含匹配）。 */
    private static final String[] TIME_KEY_MARKERS =
            {"version", "quarter", "time", "month", "date", "year", "week"};

    private final ShapeExtractor shapeExtractor;
    private final S9Lexicon s9Lexicon;
    private final ObjectiveCoverageCalculator coverageCalculator;

    /**
     * @param spanScanner 实体/时间 span 基建（与直接执行轨同一坐标体系）
     * @param s9Lexicon   S-9 词表单一数据源（1A-2c 共享服务）：Router 只读判决与
     *                    直接执行注入共用同一实例，禁两处各养一份
     */
    public DirectRouter(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon) {
        this(spanScanner, s9Lexicon, null);
    }

    /** @param dimensionKeySupplier 维度键词表（残余剥离词扩展用；null = 不扩展） */
    public DirectRouter(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                        Supplier<List<DimensionKeyConfig>> dimensionKeySupplier) {
        this(spanScanner, s9Lexicon, dimensionKeySupplier, false);
    }

    /** @param variantSpanConsumeEnabled 残余门变体消纳开关（方案A，false = 行为不变） */
    public DirectRouter(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                        Supplier<List<DimensionKeyConfig>> dimensionKeySupplier,
                        boolean variantSpanConsumeEnabled) {
        this(spanScanner, s9Lexicon, dimensionKeySupplier, variantSpanConsumeEnabled, null, false);
    }

    /** @param genericStripTermsSupplier 残留门通用排除词（管理页配置；null = 无） */
    public DirectRouter(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                        Supplier<List<DimensionKeyConfig>> dimensionKeySupplier,
                        boolean variantSpanConsumeEnabled,
                        Supplier<List<String>> genericStripTermsSupplier) {
        this(spanScanner, s9Lexicon, dimensionKeySupplier, variantSpanConsumeEnabled,
                genericStripTermsSupplier, false);
    }

    /** @param legacyDemoteOnCarryEnabled 门2 存量轨混入收窄开关（2026/12/02 拍板，false = 行为不变） */
    public DirectRouter(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                        Supplier<List<DimensionKeyConfig>> dimensionKeySupplier,
                        boolean variantSpanConsumeEnabled,
                        Supplier<List<String>> genericStripTermsSupplier,
                        boolean legacyDemoteOnCarryEnabled) {
        this.s9Lexicon = s9Lexicon;
        this.shapeExtractor = new ShapeExtractor(spanScanner, s9Lexicon, dimensionKeySupplier,
                variantSpanConsumeEnabled, genericStripTermsSupplier);
        this.coverageCalculator = new ObjectiveCoverageCalculator(legacyDemoteOnCarryEnabled);
    }

    /** B 点主输入（全部只读事实；归一化文本为 span 坐标基准）。 */
    public record BPointInput(String normalizedQuestion,
                              DirectPlanningOutcome outcome,
                              boolean multiExecEnabled,
                              /** PL-8 expand 开关；null = 读取失败 → UNCERTAIN fail-closed。 */
                              Boolean expandEnabled,
                              SchemaProvider schemaProvider,
                              CoverageDomainIndex domainIndex,
                              /** DimensionState 指代通道（IN-3）；仅指代信号在场时被读取。 */
                              Supplier<Optional<DimensionState.PeerDimension>> stateDimension) {
    }

    public RouterDecision decide(BPointInput in) {
        long start = System.nanoTime();
        try {
            return doDecide(in, start);
        } catch (RuntimeException e) {
            // P0（I-7）：异常 fail-closed，绝不进 Fast Path；Probe 可用性 = 有无可执行 Plan
            log.warn("DirectRouter: P0 exception, fail-closed: {}", e.getMessage());
            RouteCode code = (in.outcome() != null && !in.outcome().plans().isEmpty())
                    ? RouteCode.PROBE_THEN_AGENT : RouteCode.AGENT_FALLBACK;
            return new RouterDecision(code,
                    List.of("ROUTER_EXCEPTION_FAIL_CLOSED"), null, null,
                    List.of(), List.of(), originOf(in), elapsed(start));
        }
    }

    private RouterDecision doDecide(BPointInput in, long start) {
        DirectPlanningOutcome outcome = in.outcome();
        PlanOrigin origin = originOf(in);
        List<DirectExecutionPlan> plans = outcome.plans();
        // 防御性归一（span 坐标基准与 strip 词表同一坐标系，SkillTermMatcher.normalize 为准）
        String normalizedQuestion = com.agentscopea2a.v2.skills.SkillTermMatcher
                .normalize(in.normalizedQuestion());

        RequestShape shape = shapeExtractor.extract(new ShapeExtractor.ShapeInput(
                normalizedQuestion, outcome.selection(), plans, in.stateDimension()));

        ObjectiveCoverage cov = coverageCalculator.evaluate(
                new ObjectiveCoverageCalculator.EvalInput(shape, plans, outcome.selection(),
                        in.multiExecEnabled(), in.expandEnabled(), in.schemaProvider(),
                        s9Lexicon));
        F0Outcome f0Outcome = applyF0(shape, cov, in.domainIndex());
        cov = f0Outcome.coverage();
        TriState f0 = f0Outcome.state();

        List<RouterDecision.F2Item> f2 = f2TenItems(shape, cov, plans, in, outcome.selection());
        List<RouterDecision.NegativeHit> negatives = negativeTable(shape, cov, plans, normalizedQuestion);

        RouteCode code;
        List<String> collected = new ArrayList<>();
        switch (cov.state()) {
            case UNSUPPORTED -> {
                code = RouteCode.AGENT_FALLBACK;
                cov.gaps().forEach(g -> collected.add(g.code()));
            }
            case PARTIAL, UNCERTAIN -> {
                code = RouteCode.PROBE_THEN_AGENT;
                cov.gaps().forEach(g -> collected.add(g.code()));
            }
            default -> {
                boolean blocked = f0 != TriState.PASS
                        || anyBlocking(f2) || !negatives.isEmpty();
                if (blocked) {
                    code = RouteCode.PROBE_THEN_AGENT;
                    collected.add(f0 != TriState.PASS ? "SIGNAL_OUT_OF_DIRECT_COVERAGE" : null);
                    negatives.forEach(n -> collected.add(n.reasonCode()));
                    f2.stream().filter(i -> i.state() != TriState.PASS)
                            .forEach(i -> collected.add(itemReasonCode(i)));
                } else {
                    code = RouteCode.DIRECT_FAST_PATH;
                    collected.add("FAST_PATH_ADMITTED");
                }
            }
        }
        List<String> reasons = collected.stream()
                .filter(java.util.Objects::nonNull).distinct().toList();

        logDecision(code, cov.state(), origin, reasons, f2, negatives, start);
        return new RouterDecision(code, reasons, cov, shape, f2, negatives, origin, elapsed(start));
    }

    // ------------------------------------------------------------- F-0

    /**
     * F-0 覆盖域前置门（§11）：指标信号必须全部落在 CoverageDomainIndex 词表内
     * （维度值覆盖归 Step 2 对账，维度概念出域归 N-1）。出域 = 覆盖缺口
     * SIGNAL_OUT_OF_DIRECT_COVERAGE（PARTIAL，Probe 照常尝试，NG-32 非 Agent 直达）；
     * 词表不可得 = 事实不可得 → UNCERTAIN（CF-4）。UNSUPPORTED 保持原态（P1 优先）。
     *
     * <p>1A-10 FP-03 实证修订：整合词（S-9 加工词）不在 F-0 检查范围——doc §11 F-0
     * 只覆盖「指标/维度信号」，整合词的承载归 Step 3 参数组合存在性 + F-2 第 10 项
     * （跨结果整合 N-5 / CAPABILITY_UNDECLARED），误查会让已种 TOP_N 的请求
     * （加工词不在 skill 层级标签词表内）被误判出域。
     */
    private F0Outcome applyF0(RequestShape shape, ObjectiveCoverage cov,
                              CoverageDomainIndex domainIndex) {
        TriState f0;
        List<String> outOfDomain = new ArrayList<>();
        if (domainIndex == null || !domainIndex.available()) {
            f0 = TriState.UNRESOLVED;
        } else {
            Set<String> terms = domainIndex.coverageTerms();
            for (MetricSignal m : shape.objectives().metrics()) {
                // coverageTerms 是 normalize 坐标系（MetadataCoverageDomainIndex 统一 normalize），
                // 指标词须同坐标系比较——selector 存原文关键词（如 "Q1"），恒等比较会把
                // 大小写敏感词误判出域（2026/11/30 Q1卡口 实证）
                if (!terms.contains(com.agentscopea2a.v2.skills.SkillTermMatcher.normalize(m.term()))) {
                    outOfDomain.add(m.term());
                }
            }
            f0 = outOfDomain.isEmpty() ? TriState.PASS : TriState.FAIL;
        }
        if (f0 == TriState.PASS || cov.state() == CoverageState.UNSUPPORTED) {
            return new F0Outcome(cov, f0);
        }
        List<CoverageGap> gaps = new ArrayList<>(cov.gaps());
        CoverageState state;
        if (f0 == TriState.UNRESOLVED) {
            gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                    "coverage domain index unavailable (F-0 fail-closed)"));
            state = CoverageState.UNCERTAIN;
        } else {
            gaps.add(new CoverageGap("SIGNAL_OUT_OF_DIRECT_COVERAGE",
                    "signal(s) out of direct-exec coverage domain: " + outOfDomain));
            state = cov.state() == CoverageState.COMPLETE ? CoverageState.PARTIAL : cov.state();
        }
        return new F0Outcome(new ObjectiveCoverage(state, gaps), f0);
    }

    /** F-0 判定结果：覆盖缺口注入后的 coverage + 三态结论（决策映射用）。 */
    private record F0Outcome(ObjectiveCoverage coverage, TriState state) {
    }

    /**
     * 存量轨候选名（与 ObjectiveCoverageCalculator 门2 同一 diff 逻辑）：selection 中
     * 不在层级轨命中集里的候选；显式点名轮恒空（点名不判混入）。
     */
    private static List<String> legacyCandidateNames(
            com.agentscopea2a.v2.skills.SkillCandidateSelection selection) {
        if (selection == null || selection.explicitNameMatched()) {
            return List.of();
        }
        Set<String> tracked = new HashSet<>();
        for (var hit : selection.levelTrackHits()) {
            tracked.add(hit.skillName());
        }
        List<String> legacy = new ArrayList<>();
        for (String name : selection.skillNames()) {
            if (!tracked.contains(name)) {
                legacy.add(name);
            }
        }
        return legacy;
    }

    // ------------------------------------------------------------- F-2

    /** F-2 十项准入（CF-1 三态；判定依据仅 IN-1~IN-6 + PL 仲裁结果）。 */
    private List<RouterDecision.F2Item> f2TenItems(RequestShape shape, ObjectiveCoverage cov,
                                                   List<DirectExecutionPlan> plans,
                                                   BPointInput in,
                                                   com.agentscopea2a.v2.skills.SkillCandidateSelection selection) {
        List<RouterDecision.F2Item> items = new ArrayList<>();
        boolean hasSchemaUnavailable = cov.gaps().stream().anyMatch(g ->
                "SHAPE_UNCERTAIN".equals(g.code()) && g.detail() != null
                        && g.detail().contains("params_schema unavailable"));
        boolean invocationMismatch = gapPresent(cov, "INVOCATION_PLAN_MISMATCH");
        boolean metricUncovered = gapPresent(cov, "MULTI_METRIC_PARTIAL_COVERAGE");
        boolean legacyMixed = gapPresent(cov, "SIGNAL_OUT_OF_DIRECT_COVERAGE")
                && cov.gaps().stream().anyMatch(g -> "SIGNAL_OUT_OF_DIRECT_COVERAGE".equals(g.code())
                && g.detail() != null && g.detail().contains("legacy-track"));

        // 1 请求形态明确
        items.add(new RouterDecision.F2Item(1, "请求形态明确",
                shape.metricShape() == MetricShape.UNCERTAIN_METRIC_SIGNAL ? TriState.FAIL : TriState.PASS,
                "metricShape=" + shape.metricShape()));
        // 2 Objective 结构清晰
        boolean objectivesClear = !shape.objectives().metrics().isEmpty()
                || !shape.objectives().integrations().isEmpty();
        items.add(new RouterDecision.F2Item(2, "Objective 结构清晰",
                objectivesClear ? TriState.PASS : TriState.FAIL,
                "metrics=" + shape.objectives().metrics().size()
                        + " integrations=" + shape.objectives().integrations().size()));
        // 3 提取稳定（五分支；与 Step 1 门同构，读同一缺口集，Router 不重跑 selector）
        TriState i3;
        String basis3;
        List<String> legacyNames = legacyCandidateNames(selection);
        if (selection == null) {
            i3 = TriState.UNRESOLVED;
            basis3 = "selection snapshot unavailable (metadata row missing)";
        } else if (legacyMixed) {
            i3 = TriState.FAIL;
            basis3 = "legacy-track candidate mixed in (LLM execution track required)";
        } else if (!legacyNames.isEmpty()) {
            // 门2 收窄降级路径：缺口未产出但存量轨候选在场 = 指标已被 direct plan 完整承载
            i3 = TriState.PASS;
            basis3 = "legacy-track candidates " + legacyNames
                    + " demoted to audit (metric signals fully carried by direct plans)";
        } else if (metricUncovered) {
            i3 = TriState.FAIL;
            basis3 = "metric(s) not covered by level-track keywords";
        } else {
            i3 = TriState.PASS;
            basis3 = "level-track hits cover all metric signals";
        }
        items.add(new RouterDecision.F2Item(3, "指标与维度提取稳定", i3, basis3));

        // 4 Coverage=COMPLETE
        items.add(new RouterDecision.F2Item(4, "当前 Direct Plan 可完整覆盖",
                cov.state() == CoverageState.COMPLETE ? TriState.PASS : TriState.FAIL,
                "coverage=" + cov.state()));
        // 5 执行实例数量与请求一致（请求形态 × 参数类型；PA-05/CV-5）
        items.add(execInstanceCount(shape, plans, in, hasSchemaUnavailable));
        // 6 参数配置完整
        TriState i6 = invocationMismatch ? TriState.FAIL
                : hasSchemaUnavailable ? TriState.UNRESOLVED : TriState.PASS;
        items.add(new RouterDecision.F2Item(6, "参数配置完整", i6,
                invocationMismatch ? "INVOCATION_PLAN_MISMATCH"
                        : hasSchemaUnavailable ? "params_schema unavailable" : "required params all present"));
        // 7 没有未知的执行依赖（当前无确定性触发源；N-4 保留）
        items.add(new RouterDecision.F2Item(7, "没有未知的执行依赖", TriState.PASS,
                "no deterministic dependency signal source (N-4 reserved)"));
        // 8 没有无法表达的维度关系
        TriState i8 = gapPresent(cov, "DRILL_DOWN_UNEXPRESSED") || shape.relationshipShape()
                == RelationshipShape.UNCERTAIN ? TriState.FAIL : TriState.PASS;
        items.add(new RouterDecision.F2Item(8, "没有无法表达的维度关系", i8,
                "relationship=" + shape.relationshipShape()
                        + (gapPresent(cov, "DRILL_DOWN_UNEXPRESSED") ? " DRILL_DOWN_UNEXPRESSED" : "")));
        // 9 没有未覆盖 Objective
        items.add(new RouterDecision.F2Item(9, "没有未覆盖 Objective",
                metricUncovered ? TriState.FAIL : TriState.PASS,
                metricUncovered ? "MULTI_METRIC_PARTIAL_COVERAGE" : "all objectives carried"));
        // 10 没有需要跨执行结果整合的复杂任务
        boolean crossResult = shape.objectives().integrations().stream()
                .anyMatch(s -> CROSS_RESULT_TYPES.contains(s.shapeType()));
        boolean capabilityUndeclared = gapPresent(cov, "CAPABILITY_UNDECLARED");
        TriState i10 = shape.objectives().integrations().isEmpty() ? TriState.PASS
                : crossResult ? TriState.FAIL
                : capabilityUndeclared ? TriState.FAIL : TriState.PASS;
        items.add(new RouterDecision.F2Item(10, "没有需要跨执行结果整合的复杂任务", i10,
                shape.objectives().integrations().isEmpty() ? "no integration signal"
                        : crossResult ? "cross-result integration required (N-5)"
                        : capabilityUndeclared ? "CAPABILITY_UNDECLARED (CF-2)" : "in-execution integrations bound"));
        return items;
    }

    private RouterDecision.F2Item execInstanceCount(RequestShape shape,
                                                    List<DirectExecutionPlan> plans,
                                                    BPointInput in, boolean schemaUnavailable) {
        List<DimensionSignal> multiValue = shape.dimensionSignals().stream()
                .filter(s -> !s.anaphora() && s.values().size() > 1).toList();
        if (multiValue.isEmpty() || plans.size() > 1) {
            return new RouterDecision.F2Item(5, "执行实例数量与请求一致", TriState.PASS,
                    multiValue.isEmpty() ? "no multi-value request" : "N plans for N skills");
        }
        boolean listCarried = plans.stream().anyMatch(p -> p.params() != null
                && p.params().values().stream().anyMatch(v -> v instanceof List<?> l && !l.isEmpty()));
        if (listCarried) {
            return new RouterDecision.F2Item(5, "执行实例数量与请求一致", TriState.PASS,
                    "multi-value carried by List/array param");
        }
        if (schemaUnavailable) {
            return new RouterDecision.F2Item(5, "执行实例数量与请求一致", TriState.UNRESOLVED,
                    "params_schema unavailable");
        }
        boolean arrayParam = plans.stream().anyMatch(p -> {
            var schema = in.schemaProvider().schemaFor(p.scriptId());
            return schema.isPresent() && schema.get().stream().anyMatch(pi -> pi != null
                    && pi.type() != null
                    && (pi.type().equalsIgnoreCase("array") || pi.type().equalsIgnoreCase("list")));
        });
        return new RouterDecision.F2Item(5, "执行实例数量与请求一致",
                arrayParam ? TriState.PASS : TriState.FAIL,
                arrayParam ? "array param declared in schema"
                        : "multi-value x scalar param (PA-05: repeated invocation required)");
    }

    // ------------------------------------------------------------- N 表

    /** §11 负向封闭表（结构性条目）判定；N-1/N-2/N-4 无触发源（见类注释）。 */
    private List<RouterDecision.NegativeHit> negativeTable(RequestShape shape, ObjectiveCoverage cov,
                                                           List<DirectExecutionPlan> plans,
                                                           String normalizedQuestion) {
        List<RouterDecision.NegativeHit> hits = new ArrayList<>();
        // N-3
        if (gapPresent(cov, "INVOCATION_PLAN_MISMATCH")) {
            hits.add(new RouterDecision.NegativeHit("N-3", "INVOCATION_PLAN_MISMATCH",
                    "plan params mismatch params_schema required fields"));
        }
        // N-5
        boolean crossResult = shape.objectives().integrations().stream()
                .anyMatch(s -> CROSS_RESULT_TYPES.contains(s.shapeType()));
        if (crossResult) {
            hits.add(new RouterDecision.NegativeHit("N-5", "INTEGRATION_REQUIRED",
                    "cross-result integration shapes present"));
        }
        // N-6：指代通道值未投影进任何 Plan 参数（PL-7④ 投影不一致保守升级）
        for (DimensionSignal signal : shape.dimensionSignals()) {
            if (signal.source() != ShapeSource.STATE || signal.values().isEmpty()) {
                continue;
            }
            boolean projected = plans.stream().anyMatch(p -> p.params() != null
                    && p.params().values().stream().anyMatch(v -> v != null
                    && signal.values().contains(String.valueOf(v))));
            if (!projected) {
                hits.add(new RouterDecision.NegativeHit("N-6", "SHAPE_UNCERTAIN",
                        "anaphora state axis not projected into plan params"));
            }
        }
        // N-7：时间 span 在场但既未进 Plan 参数也未进维度信号（归一失败且未反问的边缘形态）
        if (!plans.isEmpty()) {
            List<int[]> timeSpans = List.of();
            try {
                timeSpans = DimensionStateManager.timeShieldSpans(normalizedQuestion);
            } catch (RuntimeException e) {
                log.debug("DirectRouter: N-7 time span probe failed (skip): {}", e.getMessage());
            }
            boolean planHasTime = plans.stream().anyMatch(p -> p.params() != null
                    && p.params().keySet().stream().anyMatch(DirectRouter::isTimeKey));
            boolean shapeHasTime = shape.dimensionSignals().stream()
                    .anyMatch(s -> isTimeKey(s.dimKey()));
            if (!timeSpans.isEmpty() && !planHasTime && !shapeHasTime) {
                hits.add(new RouterDecision.NegativeHit("N-7", "TIME_RESOLUTION_AMBIGUOUS",
                        "time mention present but resolved into neither plan params nor dimension signals"));
            }
        }
        return hits;
    }

    private static boolean isTimeKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase();
        for (String marker : TIME_KEY_MARKERS) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------- 杂项

    private boolean gapPresent(ObjectiveCoverage cov, String code) {
        return cov.gaps().stream().anyMatch(g -> code.equals(g.code()));
    }

    private boolean anyBlocking(List<RouterDecision.F2Item> items) {
        return items.stream().anyMatch(i -> i.state() != TriState.PASS);
    }

    /** F-2 条目阻塞时的 §12 归因码（无法精确归属的落 SHAPE_UNCERTAIN）。 */
    private String itemReasonCode(RouterDecision.F2Item item) {
        return switch (item.index()) {
            case 5 -> "REPEATED_INVOCATION_REQUIRED";
            case 8 -> item.basis() != null && item.basis().contains("DRILL_DOWN")
                    ? "DRILL_DOWN_UNEXPRESSED" : "SHAPE_UNCERTAIN";
            case 10 -> "INTEGRATION_REQUIRED";
            default -> "SHAPE_UNCERTAIN";
        };
    }

    private PlanOrigin originOf(BPointInput in) {
        return in.outcome() == null ? PlanOrigin.NEW_REQUEST : in.outcome().origin();
    }

    private long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    /** 决策日志（I-8）：仅低基数枚举与计数，不含原始请求/用户标识（NG-18）。 */
    private void logDecision(RouteCode code, CoverageState state, PlanOrigin origin,
                             List<String> reasons, List<RouterDecision.F2Item> f2,
                             List<RouterDecision.NegativeHit> negatives, long start) {
        StringBuilder f2Summary = new StringBuilder();
        for (RouterDecision.F2Item item : f2) {
            if (item.state() != TriState.PASS) {
                if (f2Summary.length() > 0) {
                    f2Summary.append(',');
                }
                f2Summary.append(item.index()).append(':').append(item.state());
            }
        }
        log.info("DirectRouter: route={} coverage={} origin={} reasons={} f2Blocked=[{}] "
                        + "negatives={} elapsedMs={}",
                code, state, origin, reasons, f2Summary,
                negatives.stream().map(RouterDecision.NegativeHit::nCode).toList(),
                elapsed(start));
    }
}
