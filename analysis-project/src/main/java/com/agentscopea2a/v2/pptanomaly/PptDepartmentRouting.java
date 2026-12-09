package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import java.util.List;
import java.util.Map;

/** 命中部门后使用的材料分派规则。 */
record PptDepartmentRouting(Map<String, Policy> policies, Map<Integer, String> chapters,
                            Map<String, String> titleSections, Policy defaultPolicy) {
    static final PptDepartmentRouting EMPTY = new PptDepartmentRouting(Map.of(), Map.of(), Map.of());

    record Policy(String sectionMode, String handlerSource, List<String> presetHandlers,
                  Map<String, List<String>> boardHandlers) {}

    PptDepartmentRouting(Map<String, Policy> policies, Map<Integer, String> chapters, Map<String, String> titleSections) {
        this(policies, chapters, titleSections, null);
    }

    /** 读取指定部门的覆盖策略并回退到材料类型默认方式。 */
    Policy policy(String department) {
        return policies.getOrDefault(department, defaultPolicy);
    }

    /** 判断当前部门是否启用了指定的分派策略。 */
    boolean isEnabled() {
        return defaultPolicy != null || !policies.isEmpty();
    }

    /** 归属为无板块的事项使用空板块，章节与标题分别只查找各自的配置。 */
    String section(Policy policy, PptAnomalyMapper.AnalysisSlide slide) {
        return switch (policy.sectionMode()) {
            case "NONE" -> null;
            case "CHAPTER" -> {
                Integer chapter = slide.chapterNumber() != null ? slide.chapterNumber()
                        : PptMaterialIgnoreRule.chapterNumber(slide.title());
                yield chapter == null ? null : chapters.get(chapter);
            }
            default -> {
                String title = slide.title() == null ? "" : slide.title();
                yield titleSections.getOrDefault(title,
                        titleSections.getOrDefault(PptAnomalyService.unnumberedTitle(title), slide.section()));
            }
        };
    }
}
