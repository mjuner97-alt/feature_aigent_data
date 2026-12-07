/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.hooks;

import com.agentscopea2a.v2.probe.AgentFallbackContext;
import com.agentscopea2a.v2.probe.ProbeEvidence;
import com.agentscopea2a.v2.probe.ProbeEvidenceBundle;
import com.agentscopea2a.v2.probe.ProbeEvidenceStore;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.hook.RuntimeContextAware;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Evidence-Augmented Agent Fallback 注入（Doc 2 §20/§21；§33 1A-6）。
 *
 * <p>Agent Fallback 轮（PROBE_THEN_AGENT 判定后落穿 LLM 链路）把 Probe 证据 +
 * 覆盖缺口 + 八项输入以 system prompt 块注入，并携带十二职责约束（§21.1）：
 * Goal=完整原始请求（ACX-2/NG-12）、Evidence 仅可复用参考不强制（ACX-1/§19.2 六不得）、
 * 探测结果 ≠ 完整答案（NG-13/AG-1/WC-3）、交付前覆盖验证（职责 11）。
 *
 * <p>无证据（普通 Agent 轮 / AGENT_FALLBACK 无 Probe）→ 零注入（逐字节一致）。
 * 注入失败 catch 不阻塞请求（LastDirectExecContextHook 同纪律）。
 */
public class EvidenceInjectionHook implements Hook, RuntimeContextAware {

    private static final Logger log = LoggerFactory.getLogger(EvidenceInjectionHook.class);

    static final String OPEN_TAG = "\n\n<probe_evidence_context>\n";
    static final String CLOSE_TAG = "</probe_evidence_context>\n";

    private final ProbeEvidenceStore store;
    private final boolean enabled;
    private final com.agentscopea2a.v2.probe.PromptStdoutView.Options promptViewOptions;

    /** Pushed by the framework via {@link RuntimeContextAware} before each call. */
    private volatile RuntimeContext currentContext;

    public EvidenceInjectionHook(ProbeEvidenceStore store, boolean enabled) {
        this(store, enabled, com.agentscopea2a.v2.probe.PromptStdoutView.Options.DISABLED);
    }

    public EvidenceInjectionHook(ProbeEvidenceStore store, boolean enabled,
                                 com.agentscopea2a.v2.probe.PromptStdoutView.Options promptViewOptions) {
        this.store = store;
        this.enabled = enabled;
        this.promptViewOptions = promptViewOptions == null
                ? com.agentscopea2a.v2.probe.PromptStdoutView.Options.DISABLED : promptViewOptions;
    }

    @Override
    public int priority() {
        return -43;
    }

    @Override
    public <T extends HookEvent> Mono<T> onEvent(T event) {
        if (!enabled || !(event instanceof PreCallEvent e)) {
            return Mono.just(event);
        }
        try {
            inject(e);
        } catch (Exception ex) {
            log.warn("EvidenceInjectionHook injection skipped: {}", ex.getMessage());
        }
        return Mono.just(event);
    }

    private void inject(PreCallEvent event) {
        RuntimeContext ctx = currentContext;
        if (ctx == null || store == null) {
            return;
        }
        AgentFallbackContext context = store.peek(ctx.getUserId(), ctx.getSessionId());
        if (context == null) {
            return;
        }
        event.appendSystemContent(render(context, promptViewOptions));
        ProbeEvidenceBundle bundle = context.bundle();
        log.info("EvidenceInjectionHook injected: probeId={} state={} evidenceCount={}",
                bundle.probeId(), bundle.probeState(), bundle.evidences().size());
    }

    static String render(AgentFallbackContext context,
                         com.agentscopea2a.v2.probe.PromptStdoutView.Options promptViewOptions) {
        ProbeEvidenceBundle bundle = context.bundle();
        StringBuilder block = new StringBuilder(OPEN_TAG);
        block.append("本轮请求未走直接执行（route=").append(context.routeCode())
                .append(" coverage=").append(context.coverageState()).append("）。\n");
        if (!context.coverageGaps().isEmpty()) {
            block.append("覆盖缺口: ").append(String.join(" | ", context.coverageGaps()))
                    .append('\n');
        }
        block.append("请求形态: ").append(context.requestShapeSummary()).append('\n');
        block.append("直接规划: ").append(context.planSummary()).append('\n');
        block.append("探测执行状态: ").append(bundle.probeState())
                .append(" / 证据聚合: ").append(bundle.aggregateStatus()).append('\n');
        com.agentscopea2a.v2.probe.JudgeResult judge = context.judge();
        if (judge != null && judge.verdict() == com.agentscopea2a.v2.probe.JudgeVerdict.PARTIAL) {
            block.append("<满足度判定 verdict=PARTIAL");
            if (judge.reason() != null && !judge.reason().isBlank()) {
                block.append(" reason=").append(judge.reason());
            }
            block.append(">\n");
            if (!judge.covered().isEmpty()) {
                block.append("已覆盖（引用不重绘）: ")
                        .append(String.join(", ", judge.covered())).append('\n');
            }
            if (!judge.unmet().isEmpty()) {
                block.append("未覆盖（需你补齐）: ")
                        .append(String.join(", ", judge.unmet())).append('\n');
            }
            block.append("</满足度判定>\n");
        }
        block.append("系统已先行探测执行了部分可执行部分（结果仅供参考、可直接引用，")
                .append("不强制复用、不强制重跑，可自行判断是否重新执行）：\n");
        int i = 1;
        for (ProbeEvidence e : bundle.evidences()) {
            block.append("- 探测").append(i++).append(": skill=").append(e.skillName())
                    .append(" script=").append(e.scriptId())
                    .append(" params=").append(e.invocationParameters())
                    .append(" 状态=").append(e.resultStatus())
                    .append(" 覆盖指标=").append(e.objectiveMetrics()).append('\n');
            if (e.resultSummary() != null && !e.resultSummary().isBlank()) {
                // prompt 视图瘦身 (docs/202612 方案 §3.2): HTML→文本视图, 关闭态=原文
                block.append("  结果摘要: ")
                        .append(com.agentscopea2a.v2.probe.PromptStdoutView
                                .toPromptView(e.resultSummary(), promptViewOptions)
                                .replace("\n", "\\n")).append('\n');
            }
            if (e.executionError() != null && !e.executionError().isBlank()) {
                block.append("  错误: ").append(e.executionError().replace("\n", "\\n"))
                        .append('\n');
            }
        }
        if (judge != null && judge.verdict() == com.agentscopea2a.v2.probe.JudgeVerdict.PARTIAL) {
            // 指令层收窄（方案 §6.2）：完整原始请求仍可见（NG-12），仅聚焦未覆盖目标；
            // ACX-1 裁量权保留——判定不可信时可全部重跑。SATISFIED/UNSURE 走下方现状指令。
            block.append("你的任务（完整原始请求 = 用户本轮消息原文；上方满足度判定已给出覆盖对账，")
                    .append("但你对判定可信度有最终裁量——判定不可信时可全部重跑）：\n");
            block.append("1. 已覆盖目标（见满足度判定清单）已由探测执行并渲染给用户，引用不重绘；\n");
            block.append("2. 只补齐未覆盖目标：必要时调用同一脚本多次、不同脚本、或自行分析整合（比较/排名/下钻）；\n");
            block.append("3. 探测结果只是已确定部分的过程数据，不是完整答案——禁止直接把它当作本轮最终回复；\n");
            block.append("4. 交付前验证结果是否覆盖全部目标，无法完成的部分如实声明，不得伪装完整。\n");
        } else {
            block.append("你的任务（完整原始请求 = 用户本轮消息原文，不得只按剩余部分执行）：\n");
            block.append("1. 理解完整原始请求并识别全部目标，不要只看探测已完成的部分；\n");
            block.append("2. 探测结果只是已确定部分的过程数据，不是完整答案——禁止直接把它当作本轮最终回复；\n");
            block.append("3. 需引用已渲染数据时引用不重绘，只输出剩余目标的结论与补充分析；\n");
            block.append("4. 完成探测未覆盖的剩余目标：必要时调用同一脚本多次、不同脚本、或自行分析整合（比较/排名/下钻）；\n");
            block.append("5. 交付前验证结果是否覆盖全部目标，无法完成的部分如实声明，不得伪装完整。\n");
        }
        block.append(CLOSE_TAG);
        return block.toString();
    }

    @Override
    public void setRuntimeContext(RuntimeContext context) {
        this.currentContext = context;
    }
}
