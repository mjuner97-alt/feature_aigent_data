package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.router.CoverageGap;
import com.agentscopea2a.v2.router.ObjectiveCoverage;
import com.agentscopea2a.v2.router.RouteCode;
import com.agentscopea2a.v2.router.RouterDecision;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DimensionExtraction;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Probe 满足度判定器单测（docs/202612 方案 §4）：fail-closed 单向门
 * （任何失败 → UNSURE）+ prompt 组装（残留缺口/状态/规划期指标词）+ 宽容 JSON 解析。
 */
class ProbeSatisfactionJudgeTest {

    private static ProbeInvocationResult executed(String scriptId, String stdout) {
        return new ProbeInvocationResult("端到端周期skill", scriptId, Map.of("quarter", "2026Q4"),
                ProbeInvocationResult.EXECUTED, stdout, false, null);
    }

    private static ProbeOutcome successOutcome() {
        return new ProbeOutcome(ProbeState.PROBE_SUCCESS,
                List.of(executed("s1", "部门|季度|端到端周期\n杭三|2026Q4|45.2")), false);
    }

    private static RouterDecision decisionWithResidual() {
        ObjectiveCoverage coverage = new ObjectiveCoverage(
                com.agentscopea2a.v2.router.CoverageState.PARTIAL,
                List.of(new CoverageGap("SIGNAL_OUT_OF_DIRECT_COVERAGE",
                        "legacy-track candidates mixed in: [legacy_zhouqi_kw]")));
        return new RouterDecision(RouteCode.PROBE_THEN_AGENT, List.of("R-RESIDUAL"),
                coverage, null, List.of(), List.of(),
                com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin.NEW_REQUEST, 12L);
    }

    private static DirectExecutionPlan planWithMetrics(String scriptId) {
        DimensionExtraction extraction = new DimensionExtraction(
                null, null, List.of("杭三"), null, null, null, null, null,
                null, List.of("端到端周期"), "端到端周期skill");
        return new DirectExecutionPlan(extraction, "端到端周期skill", scriptId, Map.of());
    }

    // ------------------------------------------------- 裁决与 fail-closed

    @Test
    void satisfiedVerdictPassesThrough() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(
                p -> "{\"verdict\":\"SATISFIED\",\"covered\":[\"端到端周期@杭三@2026Q4\"],"
                        + "\"unmet\":[],\"reason\":\"全部需求点均有显式数据\"}", 5000);
        JudgeResult r = judge.judge("杭三2026年4季度端到端周期", successOutcome(),
                decisionWithResidual(), List.of(planWithMetrics("s1")));
        assertEquals(JudgeVerdict.SATISFIED, r.verdict());
        assertEquals(List.of("端到端周期@杭三@2026Q4"), r.covered());
        assertTrue(r.unmet().isEmpty());
    }

    @Test
    void clientThrowsFailsClosedToUnsure() {
        AtomicInteger calls = new AtomicInteger();
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> {
            calls.incrementAndGet();
            throw new RuntimeException("boom");
        }, 5000);
        JudgeResult r = judge.judge("q", successOutcome(), null, List.of());
        assertEquals(JudgeVerdict.UNSURE, r.verdict());
        assertEquals(1, calls.get());
        assertTrue(r.reason().contains("boom"));
    }

    @Test
    void timeoutFailsClosedToUnsure() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ignored) {
            }
            return "{\"verdict\":\"SATISFIED\"}";
        }, 150);
        JudgeResult r = judge.judge("q", successOutcome(), null, List.of());
        assertEquals(JudgeVerdict.UNSURE, r.verdict());
        assertTrue(r.reason().contains("timeout"));
    }

    // ------------------------------------------------- 宽容解析

    @Test
    void parseToleratesCodeFenceAndProse() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "好的，判定如下：\n```json\n"
                + "{\"verdict\":\"partial\",\"covered\":[\"a\"],\"unmet\":[\"b\",\"b\"],\"reason\":\"缺\"}"
                + "\n```", 5000);
        JudgeResult r = judge.judge("q", successOutcome(), null, List.of());
        assertEquals(JudgeVerdict.PARTIAL, r.verdict());
        assertEquals(List.of("a"), r.covered());
        assertEquals(List.of("b"), r.unmet());
    }

    @Test
    void parseInvalidVerdictFailsClosed() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(
                p -> "{\"verdict\":\"MAYBE\"}", 5000);
        assertEquals(JudgeVerdict.UNSURE, judge.judge("q", successOutcome(), null, List.of()).verdict());
    }

    @Test
    void parseGarbageFailsClosed() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "我无法判定", 5000);
        JudgeResult r = judge.judge("q", successOutcome(), null, List.of());
        assertEquals(JudgeVerdict.UNSURE, r.verdict());
        assertTrue(r.reason().contains("no JSON"));
    }

    @Test
    void parseBlankFailsClosed() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "  ", 5000);
        assertEquals(JudgeVerdict.UNSURE, judge.judge("q", successOutcome(), null, List.of()).verdict());
    }

    // ------------------------------------------------- prompt 组装

    @Test
    void promptCarriesQuestionResidualGapsStatusesAndMetrics() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "", 5000);
        String prompt = judge.buildPrompt("杭三2026年4季度端到端周期和加班时长的缺陷密度",
                successOutcome(), decisionWithResidual(), List.of(planWithMetrics("s1")));
        assertTrue(prompt.contains("原始问题：\n杭三2026年4季度端到端周期和加班时长的缺陷密度"));
        // 路由缺口：残余实义片段 + 覆盖缺口
        assertTrue(prompt.contains("路由未消纳残余"));
        assertTrue(prompt.contains("SIGNAL_OUT_OF_DIRECT_COVERAGE"));
        // 探测明细：状态 + 规划期指标词 + stdout
        assertTrue(prompt.contains("状态=EXECUTED"));
        assertTrue(prompt.contains("规划期提取指标: 端到端周期"));
        assertTrue(prompt.contains("杭三|2026Q4|45.2"));
        // 四条硬约束 + JSON 输出契约
        assertTrue(prompt.contains("找不到显式数据对应的需求点一律算未覆盖"));
        assertTrue(prompt.contains("拿不准输出 UNSURE"));
        assertTrue(prompt.contains("\"verdict\":\"SATISFIED|PARTIAL|UNSURE\""));
    }

    @Test
    void promptOmitsFailedResultDataAsCoverageBasis() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "", 5000);
        ProbeOutcome outcome = new ProbeOutcome(ProbeState.PROBE_EXECUTION_FAILED,
                List.of(new ProbeInvocationResult("skill", "s1", Map.of(),
                        ProbeInvocationResult.FAILED, null, false, "exit=1")), false);
        String prompt = judge.buildPrompt("q", outcome, null, List.of());
        assertTrue(prompt.contains("状态=FAILED"));
        assertTrue(prompt.contains("错误: exit=1"));
    }

    // ------------------------------------------------- prompt 视图瘦身 (docs/202612)

    @Test
    void promptViewEnabledConvertsHtmlStdoutInFence() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "", 5000,
                PromptStdoutView.Options.DEFAULT);
        ProbeOutcome outcome = new ProbeOutcome(ProbeState.PROBE_SUCCESS,
                List.of(executed("s1",
                        "<div class=\"unified-table\"><table><thead><tr><th>部门</th>"
                                + "<th>端到端周期</th></tr></thead><tbody><tr><td>杭三</td>"
                                + "<td>45.2</td></tr></tbody></table>")), false);
        String prompt = judge.buildPrompt("q", outcome, null, List.of(planWithMetrics("s1")));
        assertTrue(prompt.contains("| 部门 | 端到端周期 |"));
        assertTrue(prompt.contains("| 杭三 | 45.2 |"));
        assertFalse(prompt.contains("<table"));
        assertFalse(prompt.contains("<div"));
    }

    @Test
    void promptViewDisabledKeepsRawStdoutInFence() {
        ProbeSatisfactionJudge judge = new ProbeSatisfactionJudge(p -> "", 5000);
        ProbeOutcome outcome = new ProbeOutcome(ProbeState.PROBE_SUCCESS,
                List.of(executed("s1", "<table><tr><td>杭三</td><td>45.2</td></tr></table>")),
                false);
        String prompt = judge.buildPrompt("q", outcome, null, List.of());
        assertTrue(prompt.contains("<table><tr><td>杭三</td><td>45.2</td></tr></table>"));
    }
}
