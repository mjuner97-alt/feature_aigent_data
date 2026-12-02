package com.agentscopea2a.v2.router;

import java.util.List;

/**
 * 请求侧目标结构体（Doc 2 §8.1 收窄拍板：仅两字段；Router 只读，单轮生命周期）。
 * 维度信号不在此建模（Plan 条目自带 extraction/params 作证据，拍板②）。
 * 指标信号 = 层级关键词命中口径（拍板④：保底注入词 firstMentionPos=MAX_VALUE 已过滤）。
 */
public record RequestObjectives(List<MetricSignal> metrics, List<IntegrationSignal> integrations) {

    public RequestObjectives {
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        integrations = integrations == null ? List.of() : List.copyOf(integrations);
    }

    public static RequestObjectives empty() {
        return new RequestObjectives(List.of(), List.of());
    }
}
