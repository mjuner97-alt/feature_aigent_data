package com.agentscopea2a.v2.skills;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 保底让位 + 组作用域优先级（docs/202612/卡口计划问法误路由达标率skill分析与修复方案.md
 * F1 方案A / F2，2026/12/04 拍板①②）：开关开启的修复语义与关闭的现状行为对照。
 */
class SkillCandidateSelectorFallbackYieldTest {

    private static final String KAKOU_GROUP_L1 =
            "Qi、卡口、Q1-Q4、Q1~Q4、Q1-4、Q1~4、Q1/Q2/Q3/Q4、Q1、Q2、Q2-1、Q2-2、Q3、Q4、准入";

    private static SkillRoutingMetadata levelMeta(String name, List<String> level1, List<String> level2) {
        return new SkillRoutingMetadata(name, name + " 摘要", List.of(), List.of(), List.of(),
                "", true, null, level1, level2, List.of());
    }

    private static SkillKeywordPriorityLine line(String l1, String l2, String l3) {
        return new SkillKeywordPriorityLine(null, l1, l2, l3, null);
    }

    private static SkillCandidateSelector yieldSelector(List<SkillKeywordPriorityLine> lines) {
        return new SkillCandidateSelector(5, 10, () -> lines, null, true);
    }

    /** 卡口组真值复刻（docs/202612 §2 推演表）: 真命中候选 vs 纯保底注入候选。 */
    private static List<SkillRoutingMetadata> kakouGroup() {
        SkillRoutingMetadata kakou = levelMeta("wenshu_qi_kakoujihua",
                List.of("QI", "qi", "Qi", "卡口"), List.of("计划", "时间", "制定", "设置", "维护", "合理"));
        SkillRoutingMetadata dabiaolv = levelMeta("wenshu_qi_wanchenglv_dabiaolv",
                List.of("Qi", "卡口", "Q1", "Q2", "Q3", "Q4", "准入"), List.of("达标率", "通过率", "完成率", "保底"));
        return List.of(kakou, dabiaolv);
    }

    @Test
    void fallbackInjectedCandidateYieldsToRealHitCandidate() {
        // F1 方案A: 「计划/合理」真命中在场, 仅靠「保底」注入的候选让位出池
        SkillCandidateSelection selection = yieldSelector(List.of())
                .selectFromMetadata(kakouGroup(), "杭研2027年1月版卡口计划不合理？");
        assertEquals(List.of("wenshu_qi_kakoujihua"), selection.skillNames());
    }

    @Test
    void fallbackYieldDisabledKeepsInjectedCandidate() {
        // 开关关闭 = 现状行为: 注入候选留池与真命中候选同池竞争 (name 序 kakou 在前)
        SkillCandidateSelection selection = new SkillCandidateSelector(5, 10)
                .selectFromMetadata(kakouGroup(), "杭研2027年1月版卡口计划不合理？");
        assertEquals(List.of("wenshu_qi_kakoujihua", "wenshu_qi_wanchenglv_dabiaolv"), selection.skillNames());
    }

    @Test
    void fallbackInjectedCandidateStillPoolsWhenAlone() {
        // 全池皆保底注入 (保底本命问法, 只说卡口不带 L2 词) → 兜底照常顶上
        SkillCandidateSelection selection = yieldSelector(List.of()).selectFromMetadata(
                List.of(kakouGroup().get(1)), "杭研2027年1月版卡口情况怎么样？");
        assertEquals(List.of("wenshu_qi_wanchenglv_dabiaolv"), selection.skillNames());
    }

    @Test
    void groupScopedRankBlocksCrossGroupLeak() {
        // F2: 「计划」在风险组的位次 r0 不得泄漏进卡口组候选的排序
        List<SkillKeywordPriorityLine> lines = List.of(
                line(KAKOU_GROUP_L1, "其他", null),      // 卡口组 r0
                line(KAKOU_GROUP_L1, "风险高", null),    // 卡口组 r1
                line(KAKOU_GROUP_L1, "计划", null),      // 卡口组 r2
                line("风险、隐患", "计划", null));        // 风险组 r0 (泄漏源)
        SkillRoutingMetadata plan = levelMeta("aaa_plan_skill", List.of("卡口"), List.of("计划"));
        SkillRoutingMetadata risk = levelMeta("zzz_risk_skill", List.of("卡口"), List.of("风险高"));

        // 组作用域: plan=卡口组 r2, risk=卡口组 r1 → risk 前
        SkillCandidateSelection scoped = yieldSelector(lines)
                .selectFromMetadata(List.of(plan, risk), "卡口计划 风险高");
        assertEquals("zzz_risk_skill", scoped.skillNames().get(0));

        // 全局索引 (旧构造器 + 同数据 expand): plan 位次 min(2, 0)=0 < risk 1 → plan 前 (泄漏复现)
        SkillCandidateSelection global = new SkillCandidateSelector(5, 10,
                () -> SkillKeywordPriorityRepository.expand(lines))
                .selectFromMetadata(List.of(plan, risk), "卡口计划 风险高");
        assertEquals("aaa_plan_skill", global.skillNames().get(0));
    }

    @Test
    void ungroupedSkillHasNoPriorityRank() {
        // L1 词不在任何行表组 → 无优先级 (MAX), 不受任意组同名词影响
        List<SkillKeywordPriorityLine> lines = List.of(line("风险、隐患", "保底", null));
        SkillRoutingMetadata loner = levelMeta("aaa_loner_skill", List.of("卡口"), List.of("计划"));
        SkillRoutingMetadata grouped = levelMeta("zzz_grouped_skill", List.of("卡口"), List.of("时间"));

        SkillCandidateSelection selection = yieldSelector(lines)
                .selectFromMetadata(List.of(loner, grouped), "卡口计划 时间");

        // 两者皆无组内位次 (计划/时间 都不在卡口组行表) → 平局落 name, aaa 在前
        assertEquals(List.of("aaa_loner_skill", "zzz_grouped_skill"), selection.skillNames());
    }
}
