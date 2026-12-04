package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.router.CoverageGap;
import com.agentscopea2a.v2.router.DirectRouter;
import com.agentscopea2a.v2.router.RouteCode;
import com.agentscopea2a.v2.router.RouterDecision;

import java.util.ArrayList;
import java.util.List;

/**
 * Agent Fallback 上下文（Doc 2 §20 八项输入的载体；§33 1A-6）。
 *
 * <p>八项对照：1 原始请求 = bundle.originalRequest（NG-12 冻结不变式：禁只传剩余）；
 * 2 会话上下文 / 3 确定性维度上下文 = Agent 链路既有载体（会话历史 + 维度注入）；
 * 4 请求形态 = requestShapeSummary；5 Direct Plan = planSummary；6 Probe 证据 =
 * bundle.evidences；7 Probe 六态 = bundle.probeState；8 覆盖缺口 = coverageGaps。
 * ACX-1：Evidence 仅可复用参考，注入块明示不强制复用/重跑（判定权 §19 在 Agent）。
 */
public record AgentFallbackContext(ProbeEvidenceBundle bundle,
                                   String routeCode,
                                   String coverageState,
                                   List<String> coverageGaps,
                                   String requestShapeSummary,
                                   String planSummary,
                                   JudgeResult judge) {

    public AgentFallbackContext {
        coverageGaps = coverageGaps == null ? List.of() : List.copyOf(coverageGaps);
    }

    /** 旧 6 参形态（无满足度判定），存量测试/调用点兼容。 */
    public AgentFallbackContext(ProbeEvidenceBundle bundle,
                                String routeCode,
                                String coverageState,
                                List<String> coverageGaps,
                                String requestShapeSummary,
                                String planSummary) {
        this(bundle, routeCode, coverageState, coverageGaps, requestShapeSummary, planSummary, null);
    }

    /** 满足度判定完成后回写判定结果（PARTIAL/UNSURE 注入用；SATISFIED 轮末清理不落 Agent）。 */
    public AgentFallbackContext withJudge(JudgeResult judge) {
        return new AgentFallbackContext(bundle, routeCode, coverageState, coverageGaps,
                requestShapeSummary, planSummary, judge);
    }

    /** Router 判定 + Probe 证据束 → 上下文（stream 服务缝内组装）。 */
    public static AgentFallbackContext of(RouterDecision decision, ProbeEvidenceBundle bundle,
                                          List<com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan> plans) {
        List<String> gaps = new ArrayList<>();
        if (decision != null && decision.coverage() != null) {
            for (CoverageGap gap : decision.coverage().gaps()) {
                gaps.add(gap.code() + (gap.detail() == null ? "" : ": " + gap.detail()));
            }
        }
        return new AgentFallbackContext(bundle,
                decision == null ? RouteCode.PROBE_THEN_AGENT.name() : decision.code().name(),
                decision == null || decision.coverage() == null ? "n/a"
                        : decision.coverage().state().name(),
                gaps,
                decision == null ? "n/a" : summarizeShape(decision.shape()),
                summarizePlans(plans));
    }

    private static String summarizeShape(com.agentscopea2a.v2.router.RequestShape shape) {
        if (shape == null) {
            return "n/a";
        }
        return "metricShape=" + shape.metricShape()
                + " relationship=" + shape.relationshipShape()
                + " anaphora=" + shape.anaphoraPresent()
                + " compoundBranchConflict=" + shape.compoundBranchConflict()
                + " unconsumedResidual=" + shape.unconsumedResidual();
    }

    private static String summarizePlans(
            List<com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan> plans) {
        if (plans == null || plans.isEmpty()) {
            return "n/a";
        }
        StringBuilder sb = new StringBuilder();
        for (com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan plan : plans) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("skill=").append(plan.skillName())
                    .append(" script=").append(plan.scriptId())
                    .append(" params=").append(plan.params());
        }
        return sb.toString();
    }
}
