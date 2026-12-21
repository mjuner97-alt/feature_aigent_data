package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import java.util.List;
import java.util.Map;

/** 命中部门后使用的材料分派规则。 */
record PptDepartmentRouting(Map<String, Policy> policies, Map<Integer, String> chapters,
                            Map<String, String> titleSections, Policy defaultPolicy, String defaultBoard) {
    static final PptDepartmentRouting EMPTY = new PptDepartmentRouting(Map.of(), Map.of(), Map.of());

    record Policy(String sectionMode, String handlerSource, List<String> presetHandlers,
                  Map<String, List<String>> boardHandlers) {}

    PptDepartmentRouting(Map<String, Policy> policies, Map<Integer, String> chapters, Map<String, String> titleSections) {
        this(policies, chapters, titleSections, null, null);
    }

    /** 读取指定部门的覆盖策略并回退到材料类型默认方式。 */
    Policy policy(String department) {
        return policies.getOrDefault(department, defaultPolicy);
    }

    /** 判断当前部门是否启用了指定的分派策略。 */
    boolean isEnabled() {
        return defaultPolicy != null || !policies.isEmpty();
    }

    /** 无板块材料使用唯一的默认板块，其余材料按部门选用章节或标题规则。 */
    String section(Policy policy, PptAnomalyMapper.AnalysisSlide slide) {
        if (defaultBoard != null) return defaultBoard;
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
