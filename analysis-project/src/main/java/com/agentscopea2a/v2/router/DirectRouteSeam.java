package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.skills.DirectSkillExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Optional;

/**
 * §10.4 两段式挂接缝（1A-2d，v1/v2 链路共用）。
 *
 * <p>NG-19 回退契约：flag OFF → {@link #intercept} 返回 empty，调用方走既有 planAll
 * 链路，行为与现状逐字节一致（一键回退保证，§28.2）。
 *
 * <p>A 点（planAll 之前，轻量预检）：有效补参 pending 轮经 peek 访问器放行既有链路（R1，
 * 绕过 Router）；PlanOrigin 由 planAllOutcome 显式标记产生，禁文本推断（PO-1）。
 *
 * <p>B 点（planAllOutcome 返回后、执行分发前，主判定）：Ask Plan 整体豁免让位（Ask 照常
 * 下发，pending 写入=既有合法行为，Router 不判不 Probe）；其余经 {@link DirectRouter#decide}
 * 输出 RouteCode 分发 —— DIRECT_FAST_PATH 原执行循环照跑；PROBE_THEN_AGENT → PROBE
 * （1A-8 挂接：调用方先跑只读探测+PR-1/PR-2 渲染，再落穿 Agent 链路，不写维度状态
 * WP-1 ISOLATE）；AGENT_FALLBACK 落穿 Agent。
 */
public class DirectRouteSeam {

    private static final Logger log = LoggerFactory.getLogger(DirectRouteSeam.class);

    /** B 点裁决：LEGACY_PLANS = 走既有 plans 分发（Ask 轮/空集落穿，语义未触碰）；
     *  DIRECT = 原执行循环照跑；PROBE = 只读探测后落穿 LLM 链路（不写维度状态，WP-1
     *  ISOLATE）；AGENT = 直接落穿 LLM 链路。 */
    public enum Verdict { LEGACY_PLANS, DIRECT, PROBE, AGENT }

    public record Result(Verdict verdict,
                         List<DirectSkillExecutor.DirectExecutionPlan> plans,
                         RouterDecision decision) {
    }

    private final DirectSkillExecutor executor;
    private final DirectRouter router;
    private final SchemaProvider schemaProvider;
    private final CoverageDomainIndex domainIndex;
    private final boolean enabled;

    public DirectRouteSeam(DirectSkillExecutor executor,
                           DirectRouter router,
                           SchemaProvider schemaProvider,
                           CoverageDomainIndex domainIndex,
                           boolean enabled) {
        this.executor = executor;
        this.router = router;
        this.schemaProvider = schemaProvider;
        this.domainIndex = domainIndex;
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * 两段式拦截：empty = 调用方走既有 planAll 链路（flag OFF / A 点 R1 有效 pending 轮）；
     * 非 empty = 已完成 B 点裁决，plans 为 planAllOutcome 产物（调用方按 verdict 分发）。
     */
    public Optional<Result> intercept(String question, String userId,
                                      String conversationId, DimensionState previousState) {
        if (!enabled || executor == null || router == null) {
            return Optional.empty();
        }
        // A 点 R1: 有效补参 pending 轮直接放行既有链路（peek 只读，不消费不清不重建）
        if (executor.hasActivePending(userId, conversationId)) {
            return Optional.empty();
        }
        DirectSkillExecutor.DirectPlanningOutcome outcome =
                executor.planAllOutcome(question, userId, previousState, conversationId);
        List<DirectSkillExecutor.DirectExecutionPlan> plans =
                outcome == null ? List.of() : outcome.plans();
        // B 点豁免: 非 NEW_REQUEST（PENDING_CONTINUATION / LEGACY_FOLLOWUP, R1）/
        // 空 plans（落穿语义不变）/ Ask Plan（整体豁免让位）→ Router 不判
        if (outcome == null
                || outcome.origin() != DirectSkillExecutor.PlanOrigin.NEW_REQUEST
                || plans.isEmpty()
                || plans.stream().anyMatch(DirectSkillExecutor.DirectExecutionPlan::needsAsk)) {
            return Optional.of(new Result(Verdict.LEGACY_PLANS, plans, null));
        }
        RouterDecision decision = router.decide(new DirectRouter.BPointInput(
                question, outcome,
                executor.isMultiExecEnabled(), executor.isProductLineGroupExpandEnabled(),
                schemaProvider, domainIndex,
                () -> Optional.ofNullable(
                        previousState == null ? null : previousState.getPeerDimension())));
        log.info("DirectRouteSeam: route={} coverage={} origin={} reasons={} f2Blocked={} negatives={} "
                        + "elapsedMs={} sessionId={}",
                decision.code(),
                decision.coverage() == null ? "n/a" : decision.coverage().state(),
                decision.origin(), decision.reasonCodes(),
                decision.f2Items().stream()
                        .filter(i -> i.state() != TriState.PASS)
                        .map(i -> i.index() + ":" + i.state()).toList(),
                decision.negativeHits().stream().map(RouterDecision.NegativeHit::nCode).toList(),
                decision.elapsedMs(), conversationId);
        return Optional.of(new Result(verdictOf(decision), plans, decision));
    }

    private static Verdict verdictOf(RouterDecision decision) {
        if (decision.fastPathAdmitted()) {
            return Verdict.DIRECT;
        }
        return decision.code() == RouteCode.PROBE_THEN_AGENT ? Verdict.PROBE : Verdict.AGENT;
    }
}
