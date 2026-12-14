package com.agentscopea2a.v2.toolrouting;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;

/** Routing summary for one SQL, API, or Python script. */
public record ToolRoutingMetadata(
        String toolId,
        ToolRoutingToolType toolType,
        String description,
        List<String> topicTags,
        List<String> metricTags,
        List<String> dimensionTags,
        int priority,
        boolean enabled,
        LocalDateTime updatedAt,
        /** 指标口径（可选，tool_search 工具卡独立一行渲染；空=不渲染，由动态知识兜底）。 */
        String metricCaliber,
        /** 池来源打标（可选：'manual'=人工注册 / 'skill_file_scan'=skill 引用扫描，P1' SkillToolReferenceScanner 写入；空=Tier 2）。 */
        String source) {

    public ToolRoutingMetadata {
        if (toolId == null || toolId.isBlank()) {
            throw new IllegalArgumentException("toolId 不能为空");
        }
        if (toolType == null) {
            throw new IllegalArgumentException("toolType 不能为空");
        }
        description = description == null ? "" : description;
        topicTags = normalizeTags(topicTags);
        metricTags = normalizeTags(metricTags);
        dimensionTags = normalizeTags(dimensionTags);
        metricCaliber = metricCaliber == null || metricCaliber.isBlank() ? null : metricCaliber.trim();
        source = source == null || source.isBlank() ? null : source.trim();
    }

    /**
     * 9 参兼容构造器（metric_caliber/source 引入前的签名）：metricCaliber/source 置 null。
     * 存量调用点（治理/目录/扫描页/测试）零改动。
     */
    public ToolRoutingMetadata(String toolId, ToolRoutingToolType toolType, String description,
                               List<String> topicTags, List<String> metricTags, List<String> dimensionTags,
                               int priority, boolean enabled, LocalDateTime updatedAt) {
        this(toolId, toolType, description, topicTags, metricTags, dimensionTags,
                priority, enabled, updatedAt, null, null);
    }

    private static List<String> normalizeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String tag : tags) {
            if (tag != null && !tag.trim().isEmpty()) {
                normalized.add(tag.trim());
            }
        }
        return List.copyOf(normalized);
    }
}
