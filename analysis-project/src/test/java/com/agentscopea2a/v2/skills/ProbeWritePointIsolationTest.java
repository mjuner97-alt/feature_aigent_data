package com.agentscopea2a.v2.skills;

import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.probe.DirectProbeExecutor;
import com.agentscopea2a.v2.probe.ProbeBudget;
import com.agentscopea2a.v2.probe.ProbeDomainMarkers;
import com.agentscopea2a.v2.probe.ProbeOutcome;
import com.agentscopea2a.v2.probe.ProbeState;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP-5 状态指纹断言夹具 (Doc 2 §16 WP-5；§33 1A-7)：
 * Probe 全 6 态各执行一遍，执行前后对 WP-1 台账全部 SKIP/ISOLATE 类写点
 * （lastExecStore / candidateExecStore / pending / confirmedPersons）做状态 diff，
 * 除 KEEP 类外必须零变化；新增 Probe Golden 用例复用本夹具。
 */
class ProbeWritePointIsolationTest {

    private final ScriptExecTool scriptExecTool = mock(ScriptExecTool.class);

    private DirectSkillExecutor newExecutor() {
        @SuppressWarnings("unchecked")
        ObjectProvider<com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook> hookProvider =
                mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository> keyRepoProvider =
                mock(ObjectProvider.class);
        return new DirectSkillExecutor(
                Mockito.mock(SkillRoutingMetadataRepository.class),
                new SkillCandidateSelector(5, 10),
                Mockito.mock(SkillUsageResolver.class),
                Mockito.mock(SkillIndexRepository.class),
                Mockito.mock(ScriptRegistryMapper.class),
                Mockito.mock(DimensionStateManager.class),
                hookProvider, keyRepoProvider,
                new ObjectMapper(), true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> store(DirectSkillExecutor executor, String field)
            throws Exception {
        Field f = DirectSkillExecutor.class.getDeclaredField(field);
        f.setAccessible(true);
        return (Map<String, Object>) f.get(executor);
    }

    private static void seedState(DirectSkillExecutor executor) throws Exception {
        long now = System.currentTimeMillis();
        DirectSkillExecutor.LastDirectExec committed = new DirectSkillExecutor.LastDirectExec(
                "杭州开发一部 7月达标率", "dept_skill", "script_a",
                Map.of("dept", "杭州开发一部"), "S1 committed", now);
        DirectSkillExecutor.LastDirectExec candidate = new DirectSkillExecutor.LastDirectExec(
                "杭州开发二部 7月达标率", "dept_skill", "script_a",
                Map.of("dept", "杭州开发二部"), null, now);
        DirectSkillExecutor.PendingDirectExec pending = new DirectSkillExecutor.PendingDirectExec(
                "dept_skill", "script_a", Map.of("dept", "deptName"), List.of(),
                Map.of("version", "2026年7月份版本"), List.of("dept"), now, List.of());
        store(executor, "lastExecStore").put("alice:conv-1", committed);
        store(executor, "candidateExecStore").put("alice:conv-1", candidate);
        store(executor, "pending").put("alice:conv-1", pending);
        store(executor, "confirmedPersons").put("alice:conv-1", new ConcurrentHashMap<>(Map.of()));
    }

    private static void assertUnchanged(DirectSkillExecutor executor,
                                        Map<String, Map<String, Object>> before) throws Exception {
        for (Map.Entry<String, Map<String, Object>> e : before.entrySet()) {
            assertEquals(e.getValue(), store(executor, e.getKey()),
                    "WP-5: SKIP/ISOLATE 类写点状态指纹必须零变化 field=" + e.getKey());
        }
    }

    private Map<String, Map<String, Object>> capture(DirectSkillExecutor executor) throws Exception {
        Map<String, Map<String, Object>> snapshot = new HashMap<>();
        for (String field : List.of("lastExecStore", "candidateExecStore", "pending",
                "confirmedPersons")) {
            snapshot.put(field, new HashMap<>(store(executor, field)));
        }
        return snapshot;
    }

    private static DirectExecutionPlan plan(String scriptId) {
        return new DirectExecutionPlan(null, "缺陷密度skill", scriptId,
                Map.of("version", "11月版本"));
    }

    private void runState(String stateName, ProbeBudget budget, java.util.function.Function<
            DirectProbeExecutor, ProbeOutcome> scenario, ProbeState expected) throws Exception {
        DirectSkillExecutor executor = newExecutor();
        seedState(executor);
        Map<String, Map<String, Object>> before = capture(executor);

        ProbeOutcome outcome = scenario.apply(new DirectProbeExecutor(scriptExecTool, budget));
        assertEquals(expected, outcome.state(), "state=" + stateName);
        assertUnchanged(executor, before);
        assertFalse(ProbeDomainMarkers.isActive(), "域标记必须复位 (WP-4 贯通)");
    }

    @Test
    void wp5AllSixProbeStatesLeaveExecutorWritePointsZeroDiff() throws Exception {
        // SUCCESS / EMPTY / FAILED / TIMEOUT / NO_DIRECT_PLAN / UNSUPPORTED
        when(scriptExecTool.executeStructured(Mockito.eq("s_success"), Mockito.any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(0, "|DATA|\n密度表"));
        when(scriptExecTool.executeStructured(Mockito.eq("s_empty"), Mockito.any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(0, "  "));
        when(scriptExecTool.executeStructured(Mockito.eq("s_failed"), Mockito.any()))
                .thenReturn(new ScriptExecTool.ScriptExecution(1, "脚本执行失败"));
        when(scriptExecTool.executeStructured(Mockito.eq("s_timeout"), Mockito.any()))
                .thenAnswer(inv -> {
                    Thread.sleep(300);
                    return new ScriptExecTool.ScriptExecution(0, "|DATA|");
                });

        runState("SUCCESS", ProbeBudget.DEFAULT,
                p -> p.probe(List.of(plan("s_success"))), ProbeState.PROBE_SUCCESS);
        runState("EMPTY", ProbeBudget.DEFAULT,
                p -> p.probe(List.of(plan("s_empty"))), ProbeState.PROBE_EMPTY_RESULT);
        runState("FAILED", ProbeBudget.DEFAULT,
                p -> p.probe(List.of(plan("s_failed"))), ProbeState.PROBE_EXECUTION_FAILED);
        runState("TIMEOUT", new ProbeBudget(2, 100, 100_000),
                p -> p.probe(List.of(plan("s_timeout"))), ProbeState.PROBE_TIMEOUT);
        runState("NO_DIRECT_PLAN", ProbeBudget.DEFAULT,
                p -> p.probe(List.of()), ProbeState.PROBE_NO_DIRECT_PLAN);
        runState("UNSUPPORTED", ProbeBudget.DEFAULT,
                p -> p.probe(List.of(new DirectExecutionPlan(null, "趋势skill", " ", Map.of()))),
                ProbeState.PROBE_UNSUPPORTED);
    }
}
