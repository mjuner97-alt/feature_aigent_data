package com.agentscopea2a.v2.iform;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Map;

/**
 * iform_form_config.form_schema JSON 的类型化视图（方案 §4.1）：固定 8 槽位。
 * 解析时缺槽位降级为 {@link IformSlotSpec#disabled()}，不炸配置页。
 *
 * <p>compareTimeType（2026/12/16 拍板新增）：对比方式=「对比范围」时的一级轴
 * （按版本/按季度/按年度）提交参数，无独立 UI（级联一级下拉承载）；
 * 未配置该槽位时对比值按统计范围轴过滤（与环比/同比同口径）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IformFormSchema(
        IformSlotSpec metricScope,
        IformSlotSpec statLevel,
        IformSlotSpec statTarget,
        IformSlotSpec statRange,
        IformSlotSpec analyzeRange,
        IformSlotSpec compareType,
        IformSlotSpec compareVersion,
        IformSlotSpec compareTimeType) {

    public static final String[] SLOT_KEYS = {
            "metricScope", "statLevel", "statTarget", "statRange",
            "analyzeRange", "compareType", "compareVersion", "compareTimeType"
    };

    public static IformFormSchema parse(Map<String, IformSlotSpec> raw) {
        return new IformFormSchema(
                slot(raw, "metricScope"),
                slot(raw, "statLevel"),
                slot(raw, "statTarget"),
                slot(raw, "statRange"),
                slot(raw, "analyzeRange"),
                slot(raw, "compareType"),
                slot(raw, "compareVersion"),
                slot(raw, "compareTimeType"));
    }

    private static IformSlotSpec slot(Map<String, IformSlotSpec> raw, String key) {
        IformSlotSpec spec = raw.get(key);
        return spec == null ? IformSlotSpec.disabled() : spec;
    }

    /** 槽位 key → 规格（跳过未启用槽位），保存校验与提交白名单过滤共用。 */
    public Map<String, IformSlotSpec> enabledSlots() {
        java.util.Map<String, IformSlotSpec> out = new java.util.LinkedHashMap<>();
        IformSlotSpec[] specs = {metricScope, statLevel, statTarget, statRange,
                analyzeRange, compareType, compareVersion, compareTimeType};
        for (int i = 0; i < SLOT_KEYS.length; i++) {
            if (specs[i] != null && specs[i].enabled()) {
                out.put(SLOT_KEYS[i], specs[i]);
            }
        }
        return Map.copyOf(out);
    }
}
