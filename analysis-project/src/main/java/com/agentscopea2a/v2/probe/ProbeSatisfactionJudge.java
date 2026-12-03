package com.agentscopea2a.v2.probe;

import com.agentscopea2a.v2.router.CoverageGap;
import com.agentscopea2a.v2.router.RouterDecision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Probe 满足度判定器（docs/202612/残留门Probe满足度判定终局化方案.md §4）。
 *
 * <p>PROBE_SUCCESS 轮探测渲染后的一次性 LLM 裁决：已执行结果是否已满足原始请求。
 * SATISFIED = 终局（J-1 判定终局化）；PARTIAL = 落 Agent 仅补缺口；其余一切
 * （UNSURE/超时/异常/输出不可解析/verdict 非法）= fail-closed 回现状（§4.3 单向门：
 * 判定器只能省一轮或标注缺口，永远不能把该答的答丢）。
 *
 * <p>至多一次（PB-2 精神，调用点唯一）；无状态单轮调用；stdout 截断沿用
 * ProbeBudget.maxResultChars，本类不再放大输入。
 */
public class ProbeSatisfactionJudge {

    private static final Logger log = LoggerFactory.getLogger(ProbeSatisfactionJudge.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 判定模型调用客户端（config 层用 OpenAIChatModel 适配；测试桩直给）。 */
    @FunctionalInterface
    public interface JudgeChatClient {
        String call(String prompt);
    }

    private final JudgeChatClient client;
    private final long timeoutMillis;
    private final PromptStdoutView.Options promptViewOptions;

    public ProbeSatisfactionJudge(JudgeChatClient client, long timeoutMillis) {
        this(client, timeoutMillis, PromptStdoutView.Options.DISABLED);
    }

    public ProbeSatisfactionJudge(JudgeChatClient client, long timeoutMillis,
                                  PromptStdoutView.Options promptViewOptions) {
        this.client = client;
        this.timeoutMillis = timeoutMillis <= 0 ? 30_000L : timeoutMillis;
        this.promptViewOptions = promptViewOptions == null
                ? PromptStdoutView.Options.DISABLED : promptViewOptions;
    }

    public long timeoutMillis() {
        return timeoutMillis;
    }

    /**
     * 一次判定（任何失败 → UNSURE fail-closed，不抛异常）。
     * 输入 = 原始问题 + 探测明细（per-invocation stdout/状态/规划期指标词）+ 路由缺口。
     */
    public JudgeResult judge(String question, ProbeOutcome outcome, RouterDecision decision,
                             List<com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan> plans) {
        try {
            String prompt = buildPrompt(question, outcome, decision, plans);
            String raw = CompletableFuture.supplyAsync(() -> client.call(prompt))
                    .get(timeoutMillis, TimeUnit.MILLISECONDS);
            JudgeResult result = parse(raw);
            log.info("satisfaction-judge: verdict={} covered={} unmet={} reason={}",
                    result.verdict(), result.covered(), result.unmet(), result.reason());
            return result;
        } catch (TimeoutException te) {
            log.warn("satisfaction-judge: timeout after {}ms, fail-closed UNSURE", timeoutMillis);
            return JudgeResult.unsure("judge timeout after " + timeoutMillis + "ms");
        } catch (Exception e) {
            log.warn("satisfaction-judge: failed ({}), fail-closed UNSURE", e.getMessage());
            return JudgeResult.unsure("judge failed: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- prompt

    String buildPrompt(String question, ProbeOutcome outcome, RouterDecision decision,
                       List<com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan> plans) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("你是数据分析结果的满足度判定器。判定已执行的数据结果是否覆盖了用户的全部需求。\n");
        sb.append("规则：\n");
        sb.append("1. 先从原始问题穷举全部需求点（指标/维度/部门/时间范围/比较关系），")
                .append("再逐点在结果数据中找显式对应，找不到显式数据对应的需求点一律算未覆盖；\n");
        sb.append("2. \"路由未消纳残余\"中列出的词是重点核对对象——必须在结果数据中找到对应，否则算未覆盖；\n");
        sb.append("3. 执行状态非 EXECUTED 的探测结果不能作为任何需求点的覆盖依据；\n");
        sb.append("4. 拿不准输出 UNSURE，宁可多跑一轮也不误判完成。\n");
        sb.append("只输出 JSON（不要输出其他文字）：\n");
        sb.append("{\"verdict\":\"SATISFIED|PARTIAL|UNSURE\",\"covered\":[\"...\"],")
                .append("\"unmet\":[\"...\"],\"reason\":\"一句话归因\"}\n\n");
        sb.append("原始问题：\n").append(question == null ? "" : question).append('\n');

        sb.append("\n路由缺口（路由层为什么不确定）：\n");
        boolean anyGap = false;
        if (decision != null) {
            if (decision.shape() != null && decision.shape().unconsumedResidual()
                    && decision.shape().residualSnippet() != null
                    && !decision.shape().residualSnippet().isBlank()) {
                sb.append("- 路由未消纳残余: ").append(decision.shape().residualSnippet()).append('\n');
                anyGap = true;
            }
            if (decision.coverage() != null && decision.coverage().gaps() != null) {
                for (CoverageGap gap : decision.coverage().gaps()) {
                    sb.append("- ").append(gap.code())
                            .append(gap.detail() == null ? "" : ": " + gap.detail()).append('\n');
                    anyGap = true;
                }
            }
        }
        if (!anyGap) {
            sb.append("- 无\n");
        }

        sb.append("\n探测执行明细（共 ").append(outcome == null || outcome.results() == null
                ? 0 : outcome.results().size()).append(" 次调用）：\n");
        List<ProbeInvocationResult> results = outcome == null ? List.of() : outcome.results();
        int i = 1;
        for (ProbeInvocationResult r : results) {
            sb.append("- 探测").append(i++).append(": skill=").append(r.skillName())
                    .append(" script=").append(r.scriptId())
                    .append(" params=").append(r.params())
                    .append(" 状态=").append(r.status()).append('\n');
            List<String> metrics = ProbeEvidenceMapper.coveredMetrics(plans, r);
            if (!metrics.isEmpty()) {
                sb.append("  规划期提取指标: ").append(String.join(", ", metrics)).append('\n');
            }
            if (r.stdout() != null && !r.stdout().isBlank()) {
                // prompt 视图瘦身 (docs/202612 方案 §3.2): 与注入侧同一视图, 保证一致
                sb.append("  结果数据:\n```text\n")
                        .append(PromptStdoutView.toPromptView(r.stdout(), promptViewOptions))
                        .append("\n```\n");
            } else if (r.error() != null && !r.error().isBlank()) {
                sb.append("  错误: ").append(r.error()).append('\n');
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- parse

    /** 宽容解析：剥代码围栏/前后缀，取首个 {...} 块；verdict 非法 → UNSURE。 */
    JudgeResult parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return JudgeResult.unsure("judge returned empty output");
        }
        String text = raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return JudgeResult.unsure("judge output has no JSON object");
        }
        JsonNode node;
        try {
            node = JSON.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            return JudgeResult.unsure("judge JSON parse failed: " + e.getMessage());
        }
        String verdictRaw = node.path("verdict").asText("");
        JudgeVerdict verdict;
        try {
            verdict = JudgeVerdict.valueOf(verdictRaw.trim().toUpperCase());
        } catch (Exception e) {
            return JudgeResult.unsure("judge verdict invalid: " + verdictRaw);
        }
        return new JudgeResult(verdict, stringList(node, "covered"), stringList(node, "unmet"),
                node.path("reason").asText(""));
    }

    private static List<String> stringList(JsonNode node, String field) {
        Set<String> out = new LinkedHashSet<>();
        JsonNode arr = node.path(field);
        if (arr.isArray()) {
            arr.forEach(n -> {
                String s = n.asText("").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            });
        }
        return new ArrayList<>(out);
    }
}
