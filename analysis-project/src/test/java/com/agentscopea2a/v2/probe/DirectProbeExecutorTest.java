package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 1A-4 Direct Probe 单测：六态全分支 + 预算强制（E-3~E-7）+ 域标记卫生（WP-4）。 */
class DirectProbeExecutorTest {

    private final ScriptExecTool scriptExecTool = mock(ScriptExecTool.class);

    private static DirectExecutionPlan plan(String scriptId) {
        return new DirectExecutionPlan(null, "缺陷密度skill", scriptId,
                Map.of("version", "11月版本"));
    }

    private static void succeedOnce(ScriptExecTool tool, String scriptId, String stdout) {
        when(tool.executeStructured(eq(scriptId), any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(0, stdout));
    }

    private static void failOnce(ScriptExecTool tool, String scriptId, int exitCode) {
        when(tool.executeStructured(eq(scriptId), any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(exitCode, "脚本执行失败"));
    }

    // ------------------------------------------------------------ 六态

    @Test
    void progressListenerFiresBeforeEachScriptStartAndSurvivesListenerException() {
        succeedOnce(scriptExecTool, "s1", "|DATA|\n表");
        succeedOnce(scriptExecTool, "s2", "|DATA|\n表");
        List<String> started = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        DirectProbeExecutor.ProbeProgressListener failingThenCollecting =
                new DirectProbeExecutor.ProbeProgressListener() {
                    @Override
                    public void onScriptStart(String skillName, String scriptId) {
                        if (calls.getAndIncrement() == 0) {
                            throw new IllegalStateException("first callback injected failure");
                        }
                        started.add(skillName + "|" + scriptId);
                    }
                };
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1"), plan("s2")), failingThenCollecting);
        assertEquals(ProbeState.PROBE_SUCCESS, r.state(), "监听器异常不影响 Probe 本体");
        // 首次回调异常被兜住, 第二次正常记录 —— 每个脚本执行前都回调
        assertEquals(List.of("缺陷密度skill|s2"), started);
    }

    @Test
    void ng11NoPlansSkipsProbeWithoutAnyInvocation() {
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of());
        assertEquals(ProbeState.PROBE_NO_DIRECT_PLAN, r.state());
        assertTrue(r.results().isEmpty());
        assertFalse(r.invocationLimitReached());
        verifyNoInteractions(scriptExecTool);
    }

    @Test
    void blankScriptIdFormIsUnsupportedWithoutExecution() {
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(new DirectExecutionPlan(null, "趋势skill", " ", Map.of())));
        assertEquals(ProbeState.PROBE_UNSUPPORTED, r.state());
        verifyNoInteractions(scriptExecTool);
    }

    @Test
    void successWithDataMapsToProbeSuccess() {
        succeedOnce(scriptExecTool, "s1", "|DATA|\n密度表");
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_SUCCESS, r.state());
        assertEquals(ProbeInvocationResult.EXECUTED, r.results().get(0).status());
        assertTrue(r.results().get(0).hasData());
        verify(scriptExecTool, times(1)).executeStructured(eq("s1"), any());
    }

    @Test
    void mixedSuccessAndFailureAggregatesToSuccessWithPerInvocationStatus() {
        succeedOnce(scriptExecTool, "s1", "|DATA|\n表A");
        failOnce(scriptExecTool, "s2", 1);
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1"), plan("s2")));
        // 有数据 = PROBE_SUCCESS（Partial Coverage 由 Evidence 层 1A-5 记录）
        assertEquals(ProbeState.PROBE_SUCCESS, r.state());
        assertEquals(ProbeInvocationResult.EXECUTED, r.results().get(0).status());
        assertEquals(ProbeInvocationResult.FAILED, r.results().get(1).status());
    }

    @Test
    void successWithBlankStdoutMapsToEmptyResult() {
        succeedOnce(scriptExecTool, "s1", "");
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_EMPTY_RESULT, r.state());
        assertEquals(ProbeInvocationResult.EMPTY, r.results().get(0).status());
    }

    @Test
    void allExecutionsFailedMapsToExecutionFailed() {
        failOnce(scriptExecTool, "s1", 2);
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_EXECUTION_FAILED, r.state());
        assertEquals(ProbeInvocationResult.FAILED, r.results().get(0).status());
        assertTrue(r.results().get(0).error().contains("exit=2"));
    }

    @Test
    void invocationOverOuterBudgetMapsToTimeout() {
        // E-4：Probe 外层超时（脚本内层 timeout_seconds 之外的第二道有界）
        when(scriptExecTool.executeStructured(anyString(), any())).thenAnswer(inv -> {
            Thread.sleep(1500);
            return new ScriptExecTool.ScriptExecution(0, "|DATA|");
        });
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool,
                new ProbeBudget(2, 200, 100_000)).probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_TIMEOUT, r.state());
        assertEquals(ProbeInvocationResult.TIMEOUT, r.results().get(0).status());
    }

    @Test
    void timeoutPriorityOverFailureWhenNoData() {
        when(scriptExecTool.executeStructured(eq("s1"), any())).thenAnswer(inv -> {
            Thread.sleep(1500);
            return new ScriptExecTool.ScriptExecution(0, "|DATA|");
        });
        failOnce(scriptExecTool, "s2", 1);
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool,
                new ProbeBudget(2, 200, 100_000)).probe(List.of(plan("s1"), plan("s2")));
        assertEquals(ProbeState.PROBE_TIMEOUT, r.state(), "无数据时 TIMEOUT 优先于 FAILED");
    }

    // ------------------------------------------------------------ 预算强制

    @Test
    void e3InvocationBudgetSkipsBeyondCapAndFlagsLimit() {
        succeedOnce(scriptExecTool, "s1", "|DATA|A");
        succeedOnce(scriptExecTool, "s2", "|DATA|B");
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool,
                new ProbeBudget(1, 60_000L, 100_000))
                .probe(List.of(plan("s1"), plan("s2")));
        assertEquals(ProbeState.PROBE_SUCCESS, r.state());
        assertTrue(r.invocationLimitReached());
        assertEquals(2, r.results().size());
        assertEquals(ProbeInvocationResult.EXECUTED, r.results().get(0).status());
        assertEquals(ProbeInvocationResult.SKIPPED, r.results().get(1).status());
        verify(scriptExecTool, times(1)).executeStructured(anyString(), any());
    }

    @Test
    void e7ResultOverMaxCharsIsTruncated() {
        succeedOnce(scriptExecTool, "s1", "x".repeat(500));
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool,
                new ProbeBudget(2, 60_000L, 100)).probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_SUCCESS, r.state());
        ProbeInvocationResult result = r.results().get(0);
        assertTrue(result.truncated());
        assertEquals(100, result.stdout().length());
    }

    @Test
    void budgetInvalidValuesFallBackToConservativeDefaults() {
        ProbeBudget b = new ProbeBudget(0, -1, 0);
        assertEquals(2, b.maxInvocations());
        assertEquals(60_000L, b.timeoutMillis());
        assertEquals(100_000, b.maxResultChars());
    }

    // ------------------------------------------------------------ WP-4 域标记卫生

    @Test
    void probeDomainMarkerActiveDuringExecutionAndResetAfter() {
        AtomicInteger markerDuring = new AtomicInteger();
        when(scriptExecTool.executeStructured(anyString(), any())).thenAnswer(inv -> {
            markerDuring.set(ProbeDomainMarkers.isActive() ? 1 : 0);
            return new ScriptExecTool.ScriptExecution(0, "|DATA|");
        });
        ProbeOutcome r = new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(plan("s1")));
        assertEquals(ProbeState.PROBE_SUCCESS, r.state());
        assertEquals(1, markerDuring.get(), "WP-4: 执行链路全程 probe=true 域标记");
        assertFalse(ProbeDomainMarkers.isActive(), "WP-4 卫生: probe 结束标记必须复位");
    }

    @Test
    void skipAndUnsupportedPathsNeverRaiseDomainMarker() {
        new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT).probe(List.of());
        new DirectProbeExecutor(scriptExecTool, ProbeBudget.DEFAULT)
                .probe(List.of(new DirectExecutionPlan(null, "趋势skill", " ", Map.of())));
        assertFalse(ProbeDomainMarkers.isActive());
        verifyNoInteractions(scriptExecTool);
    }
}
