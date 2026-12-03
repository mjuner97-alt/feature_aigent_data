package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Probe Result → Evidence 转换器（Doc 2 §33 1A-5；§18）。
 *
 * <p>七态映射（EC-2）：EXECUTED→SUCCESS / EXECUTED+truncated→TRUNCATED /
 * EMPTY→EMPTY / FAILED→FAILED / TIMEOUT→TIMEOUT / SKIPPED→SKIPPED；
 * 轮级聚合 PARTIAL = 成功与未成混合（§17.1 Partial Coverage 显式记录），
 * 无数据时 TIMEOUT &gt; FAILED &gt; EMPTY（与执行器六态优先级镜像）。
 */
public final class ProbeEvidenceMapper {

    private ProbeEvidenceMapper() {
    }

    /** ProbeOutcome + 请求上下文 → 轮级证据束（probeId 缺省生成）。 */
    public static ProbeEvidenceBundle toBundle(ProbeOutcome outcome,
                                               String question,
                                               String conversationId,
                                               PlanOrigin planOrigin,
                                               List<DirectExecutionPlan> plans) {
        return toBundle(outcome, question, conversationId, planOrigin, plans,
                UUID.randomUUID().toString());
    }

    public static ProbeEvidenceBundle toBundle(ProbeOutcome outcome,
                                               String question,
                                               String conversationId,
                                               PlanOrigin planOrigin,
                                               List<DirectExecutionPlan> plans,
                                               String probeId) {
        List<ProbeEvidence> evidences = new ArrayList<>();
        List<ProbeInvocationResult> results = outcome == null ? List.of() : outcome.results();
        for (int i = 0; i < results.size(); i++) {
            ProbeInvocationResult r = results.get(i);
            evidences.add(new ProbeEvidence(probeId,
                    r.skillName(), r.scriptId(), i, r.params(),
                    coveredMetrics(plans, r), statusOf(r), r.stdout(),
                    r.truncated(), r.error(), Instant.now(), true));
        }
        return new ProbeEvidenceBundle(probeId, conversationId, question,
                planOrigin == null ? PlanOrigin.NEW_REQUEST.name() : planOrigin.name(),
                outcome == null ? ProbeState.PROBE_NO_DIRECT_PLAN : outcome.state(),
                aggregate(evidences), evidences);
    }

    /** 该 Invocation 覆盖的 Objective 指标词（按 scriptId 关联 Plan 条目，§8.1 同源）；
     *  ProbeSatisfactionJudge 组装判定输入复用（单一真相源）。 */
    public static List<String> coveredMetrics(List<DirectExecutionPlan> plans,
                                              ProbeInvocationResult r) {
        if (plans == null) {
            return List.of();
        }
        for (DirectExecutionPlan plan : plans) {
            if (plan.scriptId() != null && plan.scriptId().equals(r.scriptId())
                    && plan.extraction() != null && plan.extraction().metrics() != null) {
                return plan.extraction().metrics();
            }
        }
        return List.of();
    }

    private static EvidenceStatus statusOf(ProbeInvocationResult r) {
        String s = r.status();
        if (ProbeInvocationResult.EXECUTED.equals(s)) {
            return r.truncated() ? EvidenceStatus.TRUNCATED : EvidenceStatus.SUCCESS;
        }
        if (ProbeInvocationResult.EMPTY.equals(s)) {
            return EvidenceStatus.EMPTY;
        }
        if (ProbeInvocationResult.TIMEOUT.equals(s)) {
            return EvidenceStatus.TIMEOUT;
        }
        if (ProbeInvocationResult.SKIPPED.equals(s)) {
            return EvidenceStatus.SKIPPED;
        }
        return EvidenceStatus.FAILED;
    }

    /** 轮级聚合七态：SUCCESS/TRUNCATED 视为有数据；无数据 TIMEOUT &gt; FAILED &gt; EMPTY。 */
    public static EvidenceStatus aggregate(List<ProbeEvidence> evidences) {
        boolean anyData = false;
        boolean anyTimeout = false;
        boolean anyFailed = false;
        boolean anyEmpty = false;
        boolean anySkipped = false;
        for (ProbeEvidence e : evidences) {
            switch (e.resultStatus()) {
                case SUCCESS, TRUNCATED -> anyData = true;
                case TIMEOUT -> anyTimeout = true;
                case FAILED -> anyFailed = true;
                case EMPTY -> anyEmpty = true;
                case SKIPPED -> anySkipped = true;
                default -> anyFailed = true;
            }
        }
        if (anyData) {
            return anyTimeout || anyFailed || anyEmpty || anySkipped
                    ? EvidenceStatus.PARTIAL : EvidenceStatus.SUCCESS;
        }
        if (anyTimeout) {
            return EvidenceStatus.TIMEOUT;
        }
        if (anyFailed) {
            return EvidenceStatus.FAILED;
        }
        if (anyEmpty) {
            return EvidenceStatus.EMPTY;
        }
        return anySkipped ? EvidenceStatus.SKIPPED : EvidenceStatus.EMPTY;
    }
}
