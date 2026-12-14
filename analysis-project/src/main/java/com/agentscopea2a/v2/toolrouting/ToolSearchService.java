/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.v2.toolrouting;

import com.agentscopea2a.v2.skills.SkillTermMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

/**
 * tool_search 检索内核（方案 v3, docs/202612/tool_shortlist语义预路由80-20分层方案.md §3.2/§3.3）。
 *
 * <p>纯 Java 零 LLM：自由检索词 → 查询向量（短超时）→ 对候选池 cosine 排序
 * （tier 升序 → cosine 降序 → priority 降序）→ TopK 紧凑工具卡。
 * <b>无置信门/权重</b>——判定权交还 LLM 看卡自判（v3 关键简化，trace 证明 Java 侧
 * 置信判定不可靠）。
 *
 * <p>候选池唯一来源 = {@code ToolRoutingMetadataRepository.findEnabled()} TTL 快照
 * （与 tool_index 目录 / governance 预热共享同一真相源，结构上不会返回 tool_index 判为
 * 隐藏/目录外的工具）。参数卡复用 {@link UnifiedToolMetadataService}（三源统一解析 +
 * 可用性过滤），与 toolMetaInfo 返回同源一致。
 *
 * <p>fail-closed 契约：只返回已注册启用工具；降级/空结果由调用方（{@code ToolSearchTool}）
 * 按 §3.4 话术引导回 tool_index 或组合计算。
 */
public class ToolSearchService {

    private static final Logger log = LoggerFactory.getLogger(ToolSearchService.class);

    /** 一次检索的结果状态（metrics 分桶 + ToolSearchTool 话术选择）。 */
    public enum Status {
        /** 命中：text = 工具卡 + 指令块。 */
        HIT,
        /** 池无候选（目录内无该指标候选）。 */
        EMPTY,
        /** 语义不可用（无 provider / 熔断 / 预热未完成 / embed 失败）→ 走 tool_index。 */
        DEGRADED,
        /** 检索词为空 → 参数指引。 */
        INVALID_QUERY
    }

    public record SearchOutcome(Status status, String text, int cardCount) {
        public static SearchOutcome of(Status status, String text) {
            return new SearchOutcome(status, text, 0);
        }
    }

    private final Supplier<List<ToolRoutingMetadata>> poolSupplier;
    private final ToolSearchEmbeddingCache embeddingCache;
    private final UnifiedToolMetadataService unifiedToolMetadataService;
    private final ToolRoutingMetrics metrics;
    private final int topK;

    public ToolSearchService(Supplier<List<ToolRoutingMetadata>> poolSupplier,
                             ToolSearchEmbeddingCache embeddingCache,
                             UnifiedToolMetadataService unifiedToolMetadataService,
                             ToolRoutingMetrics metrics,
                             int topK) {
        this.poolSupplier = poolSupplier;
        this.embeddingCache = embeddingCache;
        this.unifiedToolMetadataService = unifiedToolMetadataService;
        this.metrics = metrics == null ? ToolRoutingMetrics.noop() : metrics;
        this.topK = Math.max(1, topK);
    }

    public SearchOutcome search(String query) {
        String normalized = SkillTermMatcher.normalize(query);
        if (normalized.isEmpty()) {
            metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_EMPTY);
            return SearchOutcome.of(Status.INVALID_QUERY, INVALID_QUERY_TEXT);
        }
        if (embeddingCache == null || !embeddingCache.semanticAvailable() || !embeddingCache.warm()) {
            metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_DEGRADED);
            return SearchOutcome.of(Status.DEGRADED, DEGRADED_TEXT);
        }
        float[] queryVector = embeddingCache.queryVector(normalized);
        if (queryVector == null) {
            metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_DEGRADED);
            return SearchOutcome.of(Status.DEGRADED, DEGRADED_TEXT);
        }

        List<ToolRoutingMetadata> pool = poolSupplier == null ? List.of() : poolSupplier.get();
        if (pool.isEmpty()) {
            metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_EMPTY);
            return SearchOutcome.of(Status.EMPTY, emptyResultText());
        }

        // rank = tier Asc, cosine Desc, priority Desc, toolId（无置信门：排序后交模型自判）
        record Scored(ToolRoutingMetadata meta, float cosine, int tier) {}
        List<Scored> scored = new ArrayList<>(pool.size());
        for (ToolRoutingMetadata meta : pool) {
            float[] vec = embeddingCache.toolVector(meta);
            scored.add(new Scored(meta, vec == null ? -1f : cosine(queryVector, vec),
                    "skill_file_scan".equals(meta.source()) ? 0 : 1));
        }
        scored.sort(Comparator
                .comparingInt(Scored::tier)
                .thenComparing((Scored s) -> s.cosine, Comparator.reverseOrder())
                .thenComparing((Scored s) -> s.meta().priority(), Comparator.reverseOrder())
                .thenComparing((Scored s) -> s.meta().toolId()));

        StringBuilder sb = new StringBuilder();
        int rendered = 0;
        for (Scored s : scored) {
            if (rendered >= topK) {
                break;
            }
            // -1 = 无向量（embed 失败/空描述），不进卡（避免纯 priority 撞脸）
            if (s.cosine() < 0f) {
                continue;
            }
            String card = renderCard(s.meta(), rendered + 1);
            if (card == null) {
                continue; // 权威注册源查不到/不可用 → 跳过取下一位
            }
            sb.append(card);
            rendered++;
        }
        if (rendered == 0) {
            metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_EMPTY);
            return SearchOutcome.of(Status.EMPTY, emptyResultText());
        }
        sb.append(INSTRUCTION_TEXT);
        metrics.searchRequest(ToolRoutingMetrics.SEARCH_RESULT_HIT);
        metrics.searchReturned(rendered);
        log.info("ToolSearchService: query='{}' rendered {} card(s) from pool {}", query, rendered, pool.size());
        return new SearchOutcome(Status.HIT, sb.toString(), rendered);
    }

    /**
     * 单张工具卡；返回 null = 该工具在权威注册源不可用（UnifiedToolMetadataService 可用性
     * 过滤未过）或解析失败，跳过。卡内容与 toolMetaInfo 返回同源一致（§3.3）。
     */
    private String renderCard(ToolRoutingMetadata meta, int index) {
        List<ToolParameterMetadata> params = null;
        String description = meta.description();
        if (unifiedToolMetadataService != null) {
            try {
                ToolMetadataResponse resp = unifiedToolMetadataService.find(meta.toolId());
                params = resp.parameters();
                if (resp.description() != null && !resp.description().isBlank()) {
                    description = resp.description();
                }
            } catch (Exception e) {
                log.debug("ToolSearchService: tool {} unavailable via unified metadata: {}",
                        meta.toolId(), e.getMessage());
                return null;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(index).append(". ").append(executorFor(meta.toolType()))
                .append("(toolId=\"").append(meta.toolId()).append("\")\n");
        sb.append("   说明: ").append(description == null || description.isBlank() ? "(无描述)" : description.trim()).append('\n');
        if (params != null && !params.isEmpty()) {
            sb.append("   参数: ");
            List<String> parts = new ArrayList<>();
            for (ToolParameterMetadata p : params) {
                parts.add(p.name() + (p.required() ? "(必填)" : "(可选)")
                        + (p.description() == null || p.description().isBlank() ? "" : ": " + p.description()));
            }
            sb.append(String.join("; ", parts)).append('\n');
        } else {
            sb.append("   参数: 未知时用 toolMetaInfo(toolId=\"").append(meta.toolId()).append("\") 查询\n");
        }
        if (meta.metricCaliber() != null) {
            sb.append("   口径: ").append(renderCaliber(meta.metricCaliber())).append('\n');
        }
        if (!meta.dimensionTags().isEmpty()) {
            sb.append("   匹配维度: ").append(String.join(", ", meta.dimensionTags())).append('\n');
        }
        return sb.toString();
    }

    /** 口径渲染：JSON 数组（multi-metric）逐条展开；非 JSON 文本原样一行。 */
    private static String renderCaliber(String caliber) {
        String trimmed = caliber.trim();
        if (trimmed.startsWith("[")) {
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                List<java.util.Map<String, Object>> entries = mapper.readValue(trimmed,
                        new com.fasterxml.jackson.core.type.TypeReference<List<java.util.Map<String, Object>>>() { });
                List<String> lines = new ArrayList<>();
                for (java.util.Map<String, Object> e : entries) {
                    StringBuilder one = new StringBuilder();
                    Object metric = e.get("metric");
                    Object formula = e.get("formula");
                    Object unit = e.get("unit");
                    Object note = e.get("note");
                    if (metric != null) {
                        one.append(metric);
                    }
                    if (formula != null) {
                        one.append(metric == null ? "" : " = ").append(formula);
                    }
                    if (unit != null) {
                        one.append("（").append(unit).append("）");
                    }
                    if (note != null) {
                        one.append(" 注:").append(note);
                    }
                    if (!one.isEmpty()) {
                        lines.add(one.toString());
                    }
                }
                if (!lines.isEmpty()) {
                    return String.join("；", lines);
                }
            } catch (Exception e) {
                log.debug("ToolSearchService: caliber JSON parse failed, rendering raw: {}", e.getMessage());
            }
        }
        return trimmed;
    }

    private static String executorFor(ToolRoutingToolType type) {
        return switch (type) {
            case SQL -> "sql_registry_exec";
            case SCRIPT -> "script_exec";
            case API -> "router_tool";
        };
    }

    private static float cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return -1f;
        }
        float dot = 0f;
        float na = 0f;
        float nb = 0f;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0f || nb == 0f) {
            return -1f;
        }
        return dot / (float) (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static String emptyResultText() {
        return "🔍 检索完成：目录内没有与检索词语义匹配的已注册工具。\n"
                + "指令: 若该指标可由目录内分项指标组合得到（如 人均缺陷密度=问题总数÷考核人数），"
                + "分别用 tool_search 检索各分项、执行后用 arith 组合计算，答复中注明计算口径；\n"
                + "不可组合时用 <tool_metric_catalog> 规范标签调 tool_index 复核，复核仍无 → "
                + "回复用户「当前不支持该指标查询，建议业务方补充注册该指标」。\n"
                + "禁止虚构任何 ID，禁止拿目录外指标名直接猜工具。";
    }

    static final String DEGRADED_TEXT =
            "⚠️ 语义检索暂不可用（embedding 服务未配置或暂不可达）。请走 tool_index 规范标签发现："
                    + "先按 <tool_metric_catalog> 选 topicTags，再按 availableMetricTags 选 metricTags。"
                    + "目录外指标按现行终局契约处理。";

    static final String INVALID_QUERY_TEXT =
            "⚠️ 检索词为空。请按「指标名 + 维度词」组织检索词后重试，"
                    + "如\"缺陷密度 部门 版本\"、\"需求项数量 未闭环\"。";

    static final String INSTRUCTION_TEXT =
            "\n指令: 候选满足即直接执行（参数卡内含全量参数定义，无需再调 toolMetaInfo）；均不满足时，"
                    + "若该指标可由目录内分项指标组合得到（如 人均缺陷密度=问题总数÷考核人数），分别检索各分项、"
                    + "执行后用 arith 组合计算，答复中注明计算口径；不可组合时用 <tool_metric_catalog> 规范标签"
                    + "调 tool_index 复核，复核仍无 → 回复用户「当前不支持该指标查询，建议业务方补充注册该指标」。\n"
                    + "禁止虚构任何 ID，禁止拿目录外指标名直接猜工具。skill 正文指定的固定 toolId/sqlId/scriptId "
                    + "不在本工具返回范围。\n";
}
