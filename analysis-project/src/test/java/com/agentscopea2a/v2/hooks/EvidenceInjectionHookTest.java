package com.agentscopea2a.v2.hooks;

import com.agentscopea2a.v2.probe.AgentFallbackContext;
import com.agentscopea2a.v2.probe.EvidenceStatus;
import com.agentscopea2a.v2.probe.ProbeEvidence;
import com.agentscopea2a.v2.probe.ProbeEvidenceBundle;
import com.agentscopea2a.v2.probe.ProbeEvidenceStore;
import com.agentscopea2a.v2.probe.ProbeState;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.PreCallEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Evidence-Augmented Agent Fallback 注入（Doc 2 §20/§21；§33 1A-6）：
 * 证据存在时注入 &lt;probe_evidence_context&gt; 八项块 + NG-12/NG-13 约束句；
 * 无证据 / 关闭 / 无 RuntimeContext 均零注入；注入失败不阻塞请求。
 */
class EvidenceInjectionHookTest {

    private final PreCallEvent event = mock(PreCallEvent.class);

    private static RuntimeContext context(String userId, String sessionId) {
        return RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
    }

    private static AgentFallbackContext fallbackContext() {
        ProbeEvidence ok = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of("dept", "杭州开发一部", "version", "11月版本"),
                List.of("缺陷密度"), EvidenceStatus.SUCCESS,
                "部门|缺陷密度\n杭州开发一部|3.1", false, null, null, false);
        ProbeEvidence failed = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                2, Map.of("dept", "杭州开发二部"), List.of("缺陷密度"),
                EvidenceStatus.FAILED, null, false, "exit=1", null, false);
        ProbeEvidenceBundle bundle = new ProbeEvidenceBundle("probe-1", "req-1",
                "两个部门缺陷密度对比", PlanOrigin.NEW_REQUEST.name(),
                ProbeState.PROBE_SUCCESS, EvidenceStatus.PARTIAL,
                List.of(ok, failed));
        return new AgentFallbackContext(bundle, "PROBE_THEN_AGENT", "PARTIAL",
                List.of("DRILL_DOWN_UNEXPRESSED: 未表达下钻"),
                "metricShape=SINGLE_METRIC relationship=C_MULTI_PEER",
                "skill=缺陷密度skill script=script_a params={dept=杭州开发一部}");
    }

    private String injectAndCapture(ProbeEvidenceStore store, boolean enabled) {
        EvidenceInjectionHook hook = new EvidenceInjectionHook(store, enabled);
        hook.setRuntimeContext(context("alice", "conv-1"));
        Mono<PreCallEvent> out = hook.onEvent(event);
        assertEquals(event, out.block());
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(event).appendSystemContent(captor.capture());
        return captor.getValue();
    }

    @Test
    void injectsEvidenceBlockWithAllEightInputs() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", fallbackContext());

        String injected = injectAndCapture(store, true);

        assertTrue(injected.startsWith("\n\n<probe_evidence_context>\n"));
        assertTrue(injected.trim().endsWith("</probe_evidence_context>"));
        // 8-1 原始请求（NG-12 冻结：完整原文，禁只传剩余）
        assertTrue(injected.contains("完整原始请求 = 用户本轮消息原文，不得只按剩余部分执行"));
        assertTrue(injected.contains("理解完整原始请求并识别全部目标"));
        // 8-4 请求形态 / 8-5 Direct Plan
        assertTrue(injected.contains("请求形态: metricShape=SINGLE_METRIC relationship=C_MULTI_PEER"));
        assertTrue(injected.contains("直接规划: skill=缺陷密度skill script=script_a"));
        // 8-7 Probe 六态 / 8-6 证据逐条 / 8-8 覆盖缺口
        assertTrue(injected.contains("探测执行状态: PROBE_SUCCESS / 证据聚合: PARTIAL"));
        assertTrue(injected.contains("覆盖缺口: DRILL_DOWN_UNEXPRESSED: 未表达下钻"));
        assertTrue(injected.contains("探测1: skill=缺陷密度skill script=script_a"));
        assertTrue(injected.contains("params={"));
        assertTrue(injected.contains("dept=杭州开发一部"));
        assertTrue(injected.contains("version=11月版本"));
        assertTrue(injected.contains("状态=SUCCESS"));
        assertTrue(injected.contains("覆盖指标=[缺陷密度]"));
        assertTrue(injected.contains("结果摘要: 部门|缺陷密度\\n杭州开发一部|3.1"));
        assertTrue(injected.contains("错误: exit=1"));
        // NG-13/AG-1/WC-3：探测结果 ≠ 完整答案
        assertTrue(injected.contains("探测结果只是已确定部分的过程数据"));
        assertTrue(injected.contains("禁止直接把它当作本轮最终回复"));
        assertTrue(injected.contains("引用已渲染数据时引用不重绘"));
        assertTrue(injected.contains("完成探测未覆盖的剩余目标"));
        assertTrue(injected.contains("交付前验证结果是否覆盖全部目标"));
        assertTrue(injected.contains("无法完成的部分如实声明，不得伪装完整"));
        // ACX-1：证据仅供参考不强制
        assertTrue(injected.contains("结果仅供参考、可直接引用"));
        assertTrue(injected.contains("不强制复用、不强制重跑"));
    }

    @Test
    void noEvidenceInjectsNothing() {
        EvidenceInjectionHook hook = new EvidenceInjectionHook(new ProbeEvidenceStore(), true);
        hook.setRuntimeContext(context("alice", "conv-1"));

        assertEquals(event, hook.onEvent(event).block());

        verify(event, never()).appendSystemContent(anyString());
    }

    @Test
    void missingRuntimeContextInjectsNothing() {
        EvidenceInjectionHook hook = new EvidenceInjectionHook(new ProbeEvidenceStore(), true);

        hook.onEvent(event).block();

        verifyNoInteractions(event);
    }

    @Test
    void disabledHookShortCircuits() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", fallbackContext());
        EvidenceInjectionHook hook = new EvidenceInjectionHook(store, false);
        hook.setRuntimeContext(context("alice", "conv-1"));

        assertEquals(event, hook.onEvent(event).block());

        verify(event, never()).appendSystemContent(anyString());
    }

    @Test
    void storeFailureDegradesSilently() {
        ProbeEvidenceStore failing = new ProbeEvidenceStore() {
            @Override
            public AgentFallbackContext peek(String userId, String conversationId) {
                throw new RuntimeException("boom");
            }
        };
        EvidenceInjectionHook hook = new EvidenceInjectionHook(failing, true);
        hook.setRuntimeContext(context("alice", "conv-1"));

        assertEquals(event, hook.onEvent(event).block());

        verify(event, never()).appendSystemContent(anyString());
    }

    @Test
    void emptyGapsOmitGapLine() {
        ProbeEvidence ok = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of(), List.of("缺陷密度"), EvidenceStatus.SUCCESS, "3.1",
                false, null, null, false);
        ProbeEvidenceBundle bundle = new ProbeEvidenceBundle("probe-1", "req-1",
                "缺陷密度", PlanOrigin.NEW_REQUEST.name(), ProbeState.PROBE_SUCCESS,
                EvidenceStatus.SUCCESS, List.of(ok));
        AgentFallbackContext ctx = new AgentFallbackContext(bundle, "PROBE_THEN_AGENT",
                "PARTIAL", List.of(), "metricShape=SINGLE_METRIC", "n/a");
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", ctx);

        String injected = injectAndCapture(store, true);

        assertFalse(injected.contains("覆盖缺口"));
    }

    @Test
    void partialJudgeInjectsVerdictSectionAndNarrowedInstructions() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", fallbackContext().withJudge(
                new com.agentscopea2a.v2.probe.JudgeResult(
                        com.agentscopea2a.v2.probe.JudgeVerdict.PARTIAL,
                        List.of("缺陷密度@杭州开发一部"),
                        List.of("缺陷密度@杭州开发二部"),
                        "二部脚本执行失败")));

        String injected = injectAndCapture(store, true);

        // 判定段（方案 §6.2）
        assertTrue(injected.contains("<满足度判定 verdict=PARTIAL reason=二部脚本执行失败>"));
        assertTrue(injected.contains("已覆盖（引用不重绘）: 缺陷密度@杭州开发一部"));
        assertTrue(injected.contains("未覆盖（需你补齐）: 缺陷密度@杭州开发二部"));
        assertTrue(injected.contains("</满足度判定>"));
        // 指令层收窄：聚焦未覆盖 + ACX-1 裁量权保留 + NG-12 完整原始请求不丢
        assertTrue(injected.contains("只补齐未覆盖目标"));
        assertTrue(injected.contains("判定不可信时可全部重跑"));
        assertTrue(injected.contains("完整原始请求 = 用户本轮消息原文"));
        assertFalse(injected.contains("理解完整原始请求并识别全部目标"));
    }

    @Test
    void unsureJudgeKeepsBaselineInstructionsVerbatim() {
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", fallbackContext().withJudge(
                com.agentscopea2a.v2.probe.JudgeResult.unsure("judge timeout")));

        String injected = injectAndCapture(store, true);

        // UNSURE：无判定段，指令块逐字节现状
        assertFalse(injected.contains("<满足度判定"));
        assertTrue(injected.contains("理解完整原始请求并识别全部目标"));
        assertTrue(injected.contains("完成探测未覆盖的剩余目标"));
    }

    @Test
    void satisfiedJudgeNeverReachesAgentInjection() {
        // SATISFIED 在 stream 层终局（J-1），证据束即便残留也不应出现 PARTIAL 指令分支
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", fallbackContext().withJudge(
                new com.agentscopea2a.v2.probe.JudgeResult(
                        com.agentscopea2a.v2.probe.JudgeVerdict.SATISFIED,
                        List.of("全部目标"), List.of(), "全部需求点均有显式数据")));

        String injected = injectAndCapture(store, true);

        assertFalse(injected.contains("<满足度判定"));
        assertTrue(injected.contains("理解完整原始请求并识别全部目标"));
    }

    // ------------------------------------------------- prompt 视图瘦身 (docs/202612)

    @Test
    void promptViewDisabledKeepsRawHtmlSummary() {
        ProbeEvidence ok = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of("dept", "杭州开发一部"), List.of("缺陷密度"), EvidenceStatus.SUCCESS,
                "<table><tr><th>部门</th><th>缺陷密度</th></tr>"
                        + "<tr><td>杭州开发一部</td><td>3.1</td></tr></table>",
                false, null, null, false);
        ProbeEvidenceBundle bundle = new ProbeEvidenceBundle("probe-1", "req-1",
                "缺陷密度", PlanOrigin.NEW_REQUEST.name(), ProbeState.PROBE_SUCCESS,
                EvidenceStatus.SUCCESS, List.of(ok));
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", new AgentFallbackContext(bundle, "PROBE_THEN_AGENT",
                "PARTIAL", List.of(), "metricShape=SINGLE_METRIC", "n/a"));

        String injected = injectAndCapture(store, true);

        // 开关关闭（2 参构造）= 现状逐字节：HTML 原样进 prompt
        assertTrue(injected.contains("结果摘要: <table><tr><th>部门</th>"));
    }

    @Test
    void promptViewEnabledConvertsHtmlSummaryToPipeTable() {
        ProbeEvidence ok = new ProbeEvidence("probe-1", "缺陷密度skill", "script_a",
                1, Map.of("dept", "杭州开发一部"), List.of("缺陷密度"), EvidenceStatus.SUCCESS,
                "<div class=\"unified-table\"><table><thead><tr><th>部门</th><th>缺陷密度</th>"
                        + "</tr></thead><tbody><tr><td>杭州开发一部</td><td>3.1</td></tr>"
                        + "</tbody></table></div>\n📥 <!DOCTYPE html><html><body>"
                        + "<a href=\"http://127.0.0.1/dl/r.csv\">r.csv</a></body></html>",
                false, null, null, false);
        ProbeEvidenceBundle bundle = new ProbeEvidenceBundle("probe-1", "req-1",
                "缺陷密度", PlanOrigin.NEW_REQUEST.name(), ProbeState.PROBE_SUCCESS,
                EvidenceStatus.SUCCESS, List.of(ok));
        ProbeEvidenceStore store = new ProbeEvidenceStore();
        store.put("alice", "conv-1", new AgentFallbackContext(bundle, "PROBE_THEN_AGENT",
                "PARTIAL", List.of(), "metricShape=SINGLE_METRIC", "n/a"));
        EvidenceInjectionHook hook = new EvidenceInjectionHook(store, true,
                com.agentscopea2a.v2.probe.PromptStdoutView.Options.DEFAULT);
        hook.setRuntimeContext(context("alice", "conv-1"));
        hook.onEvent(event).block();
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(event).appendSystemContent(captor.capture());
        String injected = captor.getValue();

        // 开关开启：表格转管道行（render 内 \n→\\n 与现状同款），HTML 标记与下载链接剥离
        assertTrue(injected.contains(
                "结果摘要: | 部门 | 缺陷密度 |\\n| --- | --- |\\n| 杭州开发一部 | 3.1 |"));
        assertFalse(injected.contains("<table"));
        assertFalse(injected.contains("<div"));
        assertFalse(injected.contains("📥"));
        assertFalse(injected.contains("href"));
    }
}
