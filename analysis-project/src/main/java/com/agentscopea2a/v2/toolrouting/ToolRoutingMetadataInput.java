package com.agentscopea2a.v2.toolrouting;

import java.util.List;

/** Editable routing fields. Execution definitions remain in their authoritative registries. */
public record ToolRoutingMetadataInput(
        ToolRoutingToolType toolType,
        String description,
        List<String> topicTags,
        List<String> metricTags,
        List<String> dimensionTags,
        int priority,
        boolean enabled,
        /** 指标口径（可选，B6：仅口径易歧义的特殊指标填写；空=不渲染，动态知识兜底）。 */
        String metricCaliber,
        /** 池来源（可选：'manual'/'skill_file_scan'；空=未打标。SkillToolReferenceScanner 程序化维护，人工一般不填）。 */
        String source) {

    /** 7 参兼容构造器（B6 前的签名）：metricCaliber/source 置 null，存量调用点零改动。 */
    public ToolRoutingMetadataInput(ToolRoutingToolType toolType, String description, List<String> topicTags,
                                    List<String> metricTags, List<String> dimensionTags,
                                    int priority, boolean enabled) {
        this(toolType, description, topicTags, metricTags, dimensionTags, priority, enabled, null, null);
    }
}
