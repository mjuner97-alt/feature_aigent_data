package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.hooks.ScriptExecOutputExtractor;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Direct Probe 执行器（Doc 2 §33 1A-4；§14/§15/§16/§17）。
 *
 * <p>bounded Probe：至多一次（PE-2，每请求仅调一轮）、复用既有 Direct 执行链
 * （script_exec 只读查询路径，E-10；副作用工具零调用 E-11/NG-10）、资格 = 路由判定
 * 本身（2026-11-26 拍板 C2，无 per-skill 白名单）。
 *
 * <p>写点三分类（WP-2）：Probe 域标记 {@link ProbeDomainMarkers} 在整轮执行期置位，
 * 台账写点（如 {@code DirectSkillExecutor.recordResult}，SKIP 类）入口统一查标记跳过
 * （NG-28）；ISOLATE 类（DimensionState）由挂接层路线条件保证不真写（1A-8 接线，
 * NG-29）；KEEP 类（决策日志+渲染事件）照常打 probe 标签。直执轮 Java 直调
 * script_exec 不经 runner，middleware 类写点（ledger/episodic/daily file）天然不可达
 * （1A-0 审计结论）。
 *
 * <p>六态聚合（§17.1）：有数据 → PROBE_SUCCESS（混合结果以 per-invocation status 区分，
 * Partial Coverage 由 Evidence 层 1A-5 记录）；无数据时 TIMEOUT &gt; FAILED &gt; EMPTY
 * （超时 = 事实未闭合，fail-closed 优先级最高）。
 */
public class DirectProbeExecutor {

    private static final Logger log = LoggerFactory.getLogger(DirectProbeExecutor.class);

    private final ScriptExecTool scriptExecTool;
    private final ProbeBudget budget;

    public DirectProbeExecutor(ScriptExecTool scriptExecTool, ProbeBudget budget) {
        this.scriptExecTool = scriptExecTool;
        this.budget = budget == null ? ProbeBudget.DEFAULT : budget;
    }

    /**
     * Probe 进度回调（2026/12/01，/ai/chat 探测轮实时进度行）：脚本开始执行前回调，
     * 让前端在长脚本执行期间先看到「已匹配技能…直接执行脚本…」提示（与直接执行轮
     * 同款进度语义）。回调异常由执行器兜住降级日志，不影响 Probe 本体。
     */
    public interface ProbeProgressListener {

        void onScriptStart(String skillName, String scriptId);
    }

    /**
     * 执行一轮 Probe（PB-2 至多一次由调用方保证：每请求至多调用本方法一次）。
     * 输入 = B 点 Router 判定后的 Plan 集合（Ask Plan 已在缝内豁免，不达此处；
     * 防御性过滤）。
     */
    public ProbeOutcome probe(List<DirectExecutionPlan> plans) {
        return probe(plans, null);
    }

    public ProbeOutcome probe(List<DirectExecutionPlan> plans, ProbeProgressListener listener) {
        List<DirectExecutionPlan> input = plans == null ? List.of() : plans;
        // PE-1/NG-11：无 eligible Invocation 不发起任何执行
        List<DirectExecutionPlan> eligible = new ArrayList<>();
        boolean unsupportedForm = false;
        for (DirectExecutionPlan plan : input) {
            if (plan == null || plan.needsAsk()) {
                continue;
            }
            if (plan.scriptId() == null || plan.scriptId().isBlank()) {
                // 形态 Direct Runtime 无法执行（无脚本承载）→ UNSUPPORTED 语义
                unsupportedForm = true;
                continue;
            }
            eligible.add(plan);
        }
        if (eligible.isEmpty()) {
            ProbeState state = unsupportedForm ? ProbeState.PROBE_UNSUPPORTED
                    : ProbeState.PROBE_NO_DIRECT_PLAN;
            log.info("DirectProbeExecutor: skip probe (state={}, plans={})", state, input.size());
            return new ProbeOutcome(state, List.of(), false);
        }

        ProbeDomainMarkers.enter();
        try {
            return executeEligible(eligible, listener);
        } finally {
            ProbeDomainMarkers.exit();
        }
    }

    private ProbeOutcome executeEligible(List<DirectExecutionPlan> eligible,
                                         ProbeProgressListener listener) {
        boolean limitReached = eligible.size() > budget.maxInvocations();
        List<ProbeInvocationResult> results = new ArrayList<>();
        boolean anyData = false;
        boolean anyTimeout = false;
        boolean anyFailed = false;
        boolean anyEmpty = false;
        for (int i = 0; i < eligible.size(); i++) {
            DirectExecutionPlan plan = eligible.get(i);
            if (i >= budget.maxInvocations()) {
                // E-3 预算：超出部分不执行，以 SKIPPED 记录（禁止无限制全量执行 PE-3）
                results.add(new ProbeInvocationResult(plan.skillName(), plan.scriptId(),
                        plan.params(), ProbeInvocationResult.SKIPPED, null, false,
                        "invocation budget exhausted (" + budget.maxInvocations() + ")"));
                continue;
            }
            if (listener != null) {
                try {
                    listener.onScriptStart(plan.skillName(), plan.scriptId());
                } catch (Exception e) {
                    log.warn("DirectProbeExecutor: progress listener failed (ignored): {}", e.getMessage());
                }
            }
            ProbeInvocationResult r = invoke(plan);
            results.add(r);
            if (r.hasData()) {
                anyData = true;
            } else if (ProbeInvocationResult.TIMEOUT.equals(r.status())) {
                anyTimeout = true;
            } else if (ProbeInvocationResult.FAILED.equals(r.status())) {
                anyFailed = true;
            } else if (ProbeInvocationResult.EMPTY.equals(r.status())) {
                anyEmpty = true;
            }
        }
        ProbeState state;
        if (anyData) {
            state = ProbeState.PROBE_SUCCESS;
        } else if (anyTimeout) {
            state = ProbeState.PROBE_TIMEOUT;
        } else if (anyFailed) {
            state = ProbeState.PROBE_EXECUTION_FAILED;
        } else {
            state = ProbeState.PROBE_EMPTY_RESULT;
        }
        log.info("DirectProbeExecutor: state={} invocations={} limitReached={}",
                state, results.size(), limitReached);
        return new ProbeOutcome(state, results, limitReached);
    }

    /** 单 Plan 实弹执行（E-4 外层超时 + E-7 截断；失败为正常分支 E-8）。 */
    private ProbeInvocationResult invoke(DirectExecutionPlan plan) {
        try {
            // 异步执行线程独立于调用线程，域标记必须在任务体内成对置位（WP-4 贯穿链路）
            CompletableFuture<ScriptExecTool.ScriptExecution> future =
                    CompletableFuture.supplyAsync(() -> {
                        ProbeDomainMarkers.enter();
                        try {
                            return scriptExecTool.executeStructured(plan.scriptId(), plan.params());
                        } finally {
                            ProbeDomainMarkers.exit();
                        }
                    });
            ScriptExecTool.ScriptExecution execution;
            try {
                execution = future.get(budget.timeoutMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                future.cancel(true);
                return new ProbeInvocationResult(plan.skillName(), plan.scriptId(), plan.params(),
                        ProbeInvocationResult.TIMEOUT, null, false,
                        "probe timeout after " + budget.timeoutMillis() + "ms");
            }
            String stdout = ScriptExecOutputExtractor.extractStdout(execution.fullText());
            if (!execution.success()) {
                return new ProbeInvocationResult(plan.skillName(), plan.scriptId(), plan.params(),
                        ProbeInvocationResult.FAILED, stdout, false,
                        "script exit=" + execution.exitCode());
            }
            if (stdout == null || stdout.isBlank()) {
                return new ProbeInvocationResult(plan.skillName(), plan.scriptId(), plan.params(),
                        ProbeInvocationResult.EMPTY, stdout, false, null);
            }
            boolean truncated = stdout.length() > budget.maxResultChars();
            if (truncated) {
                stdout = stdout.substring(0, budget.maxResultChars());
            }
            return new ProbeInvocationResult(plan.skillName(), plan.scriptId(), plan.params(),
                    ProbeInvocationResult.EXECUTED, stdout, truncated, null);
        } catch (Exception e) {
            return new ProbeInvocationResult(plan.skillName(), plan.scriptId(), plan.params(),
                    ProbeInvocationResult.FAILED, null, false, e.getMessage());
        }
    }
}
