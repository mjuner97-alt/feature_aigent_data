package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.SkillCandidateSelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Objective Coverage 对账器（Doc 2 §8.1 三步对账 + §3.3 四态映射；§33 1A-1 交付物，
 * §33 1A-3 CV 规则落点）。四态输出附带 CoverageGap（code+detail）= 可解释依据（1A-3
 * Exit：四态判定可解释）。
 *
 * <p><b>CV-1~CV-7 规则实现点映射（§9.2，1A-3 逐条单测见 DirectCoverageGuardTest）：</b>
 * <ul>
 *   <li>CV-1 COMPLETE —— 本类全门零缺口时返回 COMPLETE（三步对账全过）；进 Fast Path 还须
 *       DirectRouter CF-5 AND 门全过（CV-6，在 Router 侧实现）。</li>
 *   <li>CV-2 PARTIAL —— 确定性缺口：MULTI_METRIC_PARTIAL_COVERAGE（指标无承载）/
 *       SIGNAL_OUT_OF_DIRECT_COVERAGE（F-0 出域 + 存量轨混入）/
 *       CAPABILITY_UNDECLARED（CF-2 能力未声明）/ DRILL_DOWN_UNEXPRESSED（PL-8）/
 *       INVOCATION_PLAN_MISMATCH（CV-5 归 PARTIAL 路径）。</li>
 *   <li>CV-3 UNSUPPORTED —— Direct Runtime 无法承载的执行形态：plans 为空
 *       （PLAN_COVERAGE_UNSUPPORTED，如 PA-19 动态维度形态）；趋势/对比类跨结果整合形态
 *       走 N-5 → P4（不占 UNSUPPORTED，Probe 可尝试）。</li>
 *   <li>CV-4 UNCERTAIN —— 事实不可得：SHAPE_UNCERTAIN（schema 不可得 R-IN-2 /
 *       空指标信号 / F-0 词表不可得 / PL-8 开关读取失败）/ UNCONSUMED_RESIDUAL /
 *       COMPOUND_BRANCH_SHAPE_MISMATCH / ANAPHORA_RESOLUTION_FAILED。</li>
 *   <li>CV-5 INVOCATION_PLAN_MISMATCH —— Step 2 params vs params_schema 必填缺失；
 *       多值×scalar 重复调用形态（PA-05）在 DirectRouter F-2 第 5 项判定（非覆盖缺口）。</li>
 *   <li>CV-6 —— COMPLETE ≠ Fast Path：Router 决策表 P4（F-2 任一 FAIL/N 命中 → Probe），
 *       本类只产出四态，不判 Fast Path。</li>
 *   <li>CV-7 —— 结构性保证：判定只消费 IN-5/IN-6 确定性事实（plans/selection/schema/
 *       状态通道），无任何数值 Confidence 字段（NG-30）；确定性由 DirectRouterTest
 *       sameInputShouldDecideDeterministically 断言。</li>
 * </ul>
 *
 * <p>Step 1 指标对账四道门（2026-11-25 第二轮拍板）：承载 / 存量轨混入 /
 * 未消纳残余（拍板 B）/ 同 skill 双分支（R1）。
 * Step 2 维度对账：Plan 条目自带 params vs params_schema 必填存在性（拍板②不新建请求侧维度清单）。
 * Step 3 整合对账：S-9 归类 + params_binding 声明 + params_schema 参数组合存在性（值+轴，拍板⑥）。
 * PL-8 F-ND 禁折叠：产品线有值 + 下钻 + expand 开关 OFF → 不得 COMPLETE；开关 null → UNCERTAIN。
 *
 * <p>纯规则零 LLM；原因码全部对齐 §12 既有码。归类拍板⑤：flag 关多指标 top-1 条目
 * 无承载 → MULTI_METRIC_PARTIAL_COVERAGE（PARTIAL），非 INVOCATION_PLAN_MISMATCH。
 */
public class ObjectiveCoverageCalculator {

    private static final Logger log = LoggerFactory.getLogger(ObjectiveCoverageCalculator.class);

    /**
     * 门2 存量轨混入收窄开关（2026/12/02 拍板，默认 OFF 行为不变）：存量轨候选在场但
     * 层级轨 direct plan 已完整承载全部指标信号时降级为审计记录不否决，对齐 G6 拍板①
     * 「存量轨剔除不阻断」；OFF = 任何存量轨混入照旧 SIGNAL_OUT_OF_DIRECT_COVERAGE。
     */
    private final boolean legacyDemoteOnCarryEnabled;

    public ObjectiveCoverageCalculator() {
        this(false);
    }

    public ObjectiveCoverageCalculator(boolean legacyDemoteOnCarryEnabled) {
        this.legacyDemoteOnCarryEnabled = legacyDemoteOnCarryEnabled;
    }

    /** 对账输入（Router B 点组装；全部只读）。 */
    public record EvalInput(RequestShape shape,
                            List<DirectExecutionPlan> plans,
                            SkillCandidateSelection selection,
                            /** 多执行开关（拍板⑤归类说明用，不改变判定结果）。 */
                            boolean multiExecEnabled,
                            /** PL-8 expandProductLineToGroups 开关；null = 读取失败 → UNCERTAIN。 */
                            Boolean expandEnabled,
                            SchemaProvider schemaProvider,
                            S9Lexicon s9Lexicon) {

        public EvalInput {
            plans = plans == null ? List.of() : List.copyOf(plans);
        }
    }

    public ObjectiveCoverage evaluate(EvalInput in) {
        List<CoverageGap> gaps = new ArrayList<>();
        List<DirectExecutionPlan> plans = in.plans();

        // 无任何可执行 Plan 项 → UNSUPPORTED（四态映射；不 Probe 直接 Agent）
        if (plans.isEmpty()) {
            gaps.add(new CoverageGap("PLAN_COVERAGE_UNSUPPORTED",
                    "no executable plan item produced by planAll"));
            return new ObjectiveCoverage(CoverageState.UNSUPPORTED, gaps);
        }

        // 防御：Ask Plan 不应到达覆盖判定（B 点 Ask 豁免在先）
        for (DirectExecutionPlan plan : plans) {
            if (plan.needsAsk()) {
                gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                        "ask plan reached coverage stage, router should have exempted"));
                return new ObjectiveCoverage(CoverageState.UNCERTAIN, gaps);
            }
        }

        step1MetricGates(in, gaps);
        step2DimensionReconcile(plans, in.schemaProvider(), gaps);
        step3IntegrationReconcile(in, gaps);
        pl8NoCollapse(in, gaps);
        anaphoraResolution(in, gaps);

        return new ObjectiveCoverage(aggregate(gaps), gaps);
    }

    // -------------------------------------------------------------- Step 1

    private void step1MetricGates(EvalInput in, List<CoverageGap> gaps) {
        List<DirectExecutionPlan> plans = in.plans();
        RequestShape shape = in.shape();

        // 门 4：同 skill 双分支（PA-32）——先于承载门（结构不确定优先于缺口归类）
        if (shape.compoundBranchConflict()) {
            gaps.add(new CoverageGap("COMPOUND_BRANCH_SHAPE_MISMATCH",
                    shape.shapeConflictReason() == null ? "compound dual-branch shapes differ"
                            : shape.shapeConflictReason()));
            return;
        }

        // 门 3：未消纳残余（拍板 B，PA-33）
        if (shape.unconsumedResidual()) {
            gaps.add(new CoverageGap("UNCONSUMED_RESIDUAL",
                    "unconsumed residual: " + shape.residualSnippet()));
            return;
        }

        List<MetricSignal> metrics = shape.objectives().metrics();
        if (metrics.isEmpty()) {
            // R-IN-2：来源缺失降级 Uncertain，不猜测、不默认
            gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                    "no metric signal available (selection missing or empty)"));
            return;
        }

        // 门 2：存量轨混入（仅关键词、无层级关键词 = 需 LLM 执行轨；与 F-2 第 3 项同构）
        // 收窄（2026/12/02 拍板，对齐 G6 拍板①「存量轨剔除不阻断」）：存量轨候选在场
        // 但 direct plan 已完整承载全部指标信号时，legacy 候选是冗余信号而非缺口，
        // 降级为审计记录不否决；未完整承载时保持原否决（legacy 候选可能是真正承载者）
        SkillCandidateSelection selection = in.selection();
        if (selection != null && !selection.explicitNameMatched()) {
            Set<String> tracked = new HashSet<>();
            for (SkillCandidateSelection.LevelTrackHit hit : selection.levelTrackHits()) {
                tracked.add(hit.skillName());
            }
            List<String> legacy = new ArrayList<>();
            for (String name : selection.skillNames()) {
                if (!tracked.contains(name)) {
                    legacy.add(name);
                }
            }
            if (!legacy.isEmpty()) {
                Set<String> carried = carriedMetricTerms(plans);
                boolean fullyCarried = metrics.stream().allMatch(m -> carried.contains(m.term()));
                if (legacyDemoteOnCarryEnabled && fullyCarried) {
                    log.info("coverage audit: legacy-track candidates {} present but metric "
                                    + "signals {} fully carried by direct plans, demoted (no veto)",
                            legacy, metrics.stream().map(MetricSignal::term).toList());
                } else {
                    gaps.add(new CoverageGap("SIGNAL_OUT_OF_DIRECT_COVERAGE",
                            "legacy-track candidates mixed in (keyword-only, LLM execution required): "
                                    + legacy));
                    return;
                }
            }
        }

        // 门 1：指标承载——每个请求侧指标词必须有 Plan 条目承载（extraction.metrics 同源数据）
        Set<String> carried = carriedMetricTerms(plans);
        List<String> uncarried = new ArrayList<>();
        for (MetricSignal m : metrics) {
            if (!carried.contains(m.term())) {
                uncarried.add(m.term());
            }
        }
        if (!uncarried.isEmpty()) {
            gaps.add(new CoverageGap("MULTI_METRIC_PARTIAL_COVERAGE",
                    "metric(s) not carried by any plan entry" + (in.multiExecEnabled() ? ""
                            : " (multi-exec disabled, top-1 entry only)") + ": " + uncarried));
        }
    }

    /** Plan 条目承载的指标词集（extraction.metrics 同源数据）。 */
    private static Set<String> carriedMetricTerms(List<DirectExecutionPlan> plans) {
        Set<String> carried = new HashSet<>();
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() != null && plan.extraction().metrics() != null) {
                carried.addAll(plan.extraction().metrics());
            }
        }
        return carried;
    }

    // -------------------------------------------------------------- Step 2

    /** 维度对账：条目 params（已按 paramMapping 填充）vs params_schema 必填字段存在性。 */
    private void step2DimensionReconcile(List<DirectExecutionPlan> plans,
                                         SchemaProvider schemaProvider,
                                         List<CoverageGap> gaps) {
        for (DirectExecutionPlan plan : plans) {
            var schema = schemaProvider.schemaFor(plan.scriptId());
            if (schema.isEmpty()) {
                // R-IN-2 fail-closed：schema 不可得 ≠ 无参数
                gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                        "params_schema unavailable for script " + plan.scriptId()));
                continue;
            }
            Set<String> required = new HashSet<>();
            for (ParamInfo p : schema.get()) {
                if (p != null && p.required()) {
                    required.add(p.name());
                }
            }
            for (String name : required) {
                if (!hasValue(plan.params().get(name))) {
                    gaps.add(new CoverageGap("INVOCATION_PLAN_MISMATCH",
                            "required param missing: " + name + " (script " + plan.scriptId() + ")"));
                }
            }
        }
    }

    private boolean hasValue(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof String s) {
            return !s.isBlank();
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        return true;
    }

    // -------------------------------------------------------------- Step 3

    /**
     * 整合对账（拍板⑥参数组合存在性）：binding 声明（值参数+轴参数）+ params_schema
     * 组合在场核对；没配 → CAPABILITY_UNDECLARED fail-closed（CF-2，宁可多走 Probe）。
     */
    private void step3IntegrationReconcile(EvalInput in, List<CoverageGap> gaps) {
        List<IntegrationSignal> integrations = in.shape().objectives().integrations();
        if (integrations.isEmpty()) {
            return;
        }
        for (DirectExecutionPlan plan : in.plans()) {
            for (IntegrationSignal signal : integrations) {
                var binding = in.s9Lexicon().binding(plan.skillName(), signal.shapeType());
                if (binding.isEmpty() || !binding.get().supported()) {
                    gaps.add(new CoverageGap("CAPABILITY_UNDECLARED",
                            "integration " + signal.word() + " (" + signal.shapeType()
                                    + ") undeclared for skill " + plan.skillName()));
                    continue;
                }
                var schema = in.schemaProvider().schemaFor(plan.scriptId());
                if (schema.isEmpty()) {
                    gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                            "params_schema unavailable for script " + plan.scriptId()));
                    continue;
                }
                Set<String> names = new HashSet<>();
                for (ParamInfo p : schema.get()) {
                    if (p != null) {
                        names.add(p.name());
                    }
                }
                List<String> missing = new ArrayList<>();
                if (!names.contains(binding.get().valueParam())) {
                    missing.add(binding.get().valueParam());
                }
                if (!names.contains(binding.get().axisParam())) {
                    missing.add(binding.get().axisParam());
                }
                if (!missing.isEmpty()) {
                    gaps.add(new CoverageGap("CAPABILITY_UNDECLARED",
                            "integration binding incomplete (missing schema param(s) " + missing
                                    + "): " + signal.word() + " on script " + plan.scriptId()));
                }
            }
        }
    }

    // ---------------------------------------------------------------- PL-8

    /**
     * F-ND 禁折叠（PL-8）：产品线有值 + 下钻词组合永不折叠；expand 开关 OFF →
     * 不得 COMPLETE（缺口 DRILL_DOWN_UNEXPRESSED）；开关读取失败（null）→ UNCERTAIN。
     */
    private void pl8NoCollapse(EvalInput in, List<CoverageGap> gaps) {
        boolean drillPresent = false;
        boolean productLineValued = false;
        for (DimensionSignal signal : in.shape().dimensionSignals()) {
            if (signal.anaphora()) {
                continue;
            }
            if ("drillDown".equals(signal.dimKey()) && !signal.values().isEmpty()) {
                drillPresent = true;
            }
            if ("productLine".equals(signal.dimKey()) && !signal.values().isEmpty()) {
                productLineValued = true;
            }
        }
        if (!drillPresent || !productLineValued) {
            return;
        }
        Boolean expand = in.expandEnabled();
        if (expand == null) {
            gaps.add(new CoverageGap("SHAPE_UNCERTAIN",
                    "product-line group expand switch read failed (PL-8 fail-closed)"));
        } else if (!expand) {
            gaps.add(new CoverageGap("DRILL_DOWN_UNEXPRESSED",
                    "valued product line + drill-down must stay filter+drill dual structure "
                            + "(expand switch OFF, PL-8 no-collapse)"));
        }
    }

    // ------------------------------------------------------------- anaphora

    /**
     * CF-3：指代信号存在但状态通道未解析出值 → UNCERTAIN（fail-closed，非否决）。
     * PA-31 方向 A（1A-10 挂账⑧）：指代词后紧跟维度名词（「那个应用」）时按轴对账——
     * 仅该轴有 STATE/EXTRACTION 值才算解析（其他轴的值不能顶住，防错轴穿透）；
     * 裸指代（无名词）保持宽松兜底：STATE（历史）或 EXTRACTION（当轮文本自带口径）
     * 任一有值即自洽，双空才 fail-closed。
     */
    private void anaphoraResolution(EvalInput in, List<CoverageGap> gaps) {
        if (!in.shape().anaphoraPresent()) {
            return;
        }
        String targetAxis = in.shape().anaphoraTargetAxis();
        boolean resolved = false;
        for (DimensionSignal signal : in.shape().dimensionSignals()) {
            if (signal.values().isEmpty()) {
                continue;
            }
            if (targetAxis == null) {
                // 裸指代：当轮 EXTRACTION 已抽出任意维度值 = 问题自带口径（指代词不承载
                // 信息），或历史 STATE 有值 = 指代通道解析成功；两者皆空才 fail-closed
                if (signal.source() == ShapeSource.STATE
                        || signal.source() == ShapeSource.EXTRACTION) {
                    resolved = true;
                    break;
                }
            } else if (targetAxis.equals(signal.dimKey())
                    && (signal.source() == ShapeSource.STATE
                    || signal.source() == ShapeSource.EXTRACTION)) {
                resolved = true;
                break;
            }
        }
        if (!resolved) {
            gaps.add(new CoverageGap("ANAPHORA_RESOLUTION_FAILED",
                    targetAxis == null
                            ? "anaphora signal present but state channel yielded no value"
                            : "anaphora targets '" + targetAxis
                            + "' but that axis has no STATE/EXTRACTION value"));
        }
    }

    // ------------------------------------------------------------ aggregate

    /** 四态映射（§8.1）：UNCERTAIN > UNSUPPORTED > PARTIAL > COMPLETE。 */
    private CoverageState aggregate(List<CoverageGap> gaps) {
        boolean uncertain = false;
        boolean unsupported = false;
        for (CoverageGap gap : gaps) {
            if ("SHAPE_UNCERTAIN".equals(gap.code()) || "UNCONSUMED_RESIDUAL".equals(gap.code())
                    || "COMPOUND_BRANCH_SHAPE_MISMATCH".equals(gap.code())
                    || "ANAPHORA_RESOLUTION_FAILED".equals(gap.code())) {
                uncertain = true;
            } else if ("PLAN_COVERAGE_UNSUPPORTED".equals(gap.code())) {
                unsupported = true;
            }
        }
        if (uncertain) {
            return CoverageState.UNCERTAIN;
        }
        if (unsupported) {
            return CoverageState.UNSUPPORTED;
        }
        return gaps.isEmpty() ? CoverageState.COMPLETE : CoverageState.PARTIAL;
    }
}
