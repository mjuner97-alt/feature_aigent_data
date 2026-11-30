package com.agentscopea2a.v2.dimension;

import com.agentscopea2a.v2.dimension.DimensionState.PeerDimensionType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CR-04 方案1 单测（2026-11-30 拍板）：S3 组名 token 真值对账 + 头部时间词剥离
 * + 未命中反问消歧。真值域 = 台账 统计组 distinct ∪ alias TEAM 标准名；
 * 真值不可用 fail-open 不闸；生产真叫「最近XX组」的组受整 token 命中保护。
 */
class DimensionStateManagerTeamTruthTest {

    private static final Set<String> TRUTH = Set.of("国库组", "质量保障组");

    private static DimensionStateManager managerWithTruth(Set<String> truth) {
        return new DimensionStateManager(null, new AliasResolver(() -> List.of()),
                null, null, () -> truth);
    }

    // ------------------------------------------------ 剥头单元

    @Test
    void stripHeadTimeWordsBasics() {
        assertEquals("国库组", DimensionStateManager.stripHeadTimeWords("最近国库组"));
        assertEquals("质量保障组", DimensionStateManager.stripHeadTimeWords("去年质量保障组"));
        assertEquals("国库组", DimensionStateManager.stripHeadTimeWords("最近上国库组"),
                "连续多词剥头");
        assertNull(DimensionStateManager.stripHeadTimeWords("国库组"), "无头部时间词不剥");
        assertNull(DimensionStateManager.stripHeadTimeWords("最近组"), "余部不足 2 字不剥");
        assertNull(DimensionStateManager.stripHeadTimeWords("最近个贷"), "不以组结尾不剥");
    }

    // ------------------------------------------------ 真值对账

    @Test
    void headTimeWordStrippedWhenRemainderHitsTruth() {
        DimensionStateManager m = managerWithTruth(TRUTH);
        var peer = m.analyzeQuestionRuleBased("最近国库组的缺陷情况")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("国库组"), peer.getValues(), "组=余部，剥离词留在问题文本交时间层");
        assertNull(m.analyzeQuestionRuleBased("最近国库组的缺陷情况")
                        .getExplicitDimensions().getAny("unknownTeamToken"),
                "剥头命中不置 unknownTeamToken 旗标");
    }

    @Test
    void directTruthHitKeptAsIs() {
        DimensionStateManager m = managerWithTruth(TRUTH);
        var peer = m.analyzeQuestionRuleBased("国库组的缺陷情况")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(List.of("国库组"), peer.getValues());
    }

    @Test
    void realGroupNamedWithTimeWordNotStripped() {
        DimensionStateManager m = managerWithTruth(Set.of("最近国库组", "国库组"));
        var peer = m.analyzeQuestionRuleBased("最近国库组的缺陷情况")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(List.of("最近国库组"), peer.getValues(),
                "整 token 真值命中优先（生产真叫「最近XX组」的组不受剥头影响）");
    }

    @Test
    void failOpenWhenTruthUnavailable() {
        DimensionStateManager legacy = new DimensionStateManager(null);
        var analysis = legacy.analyzeQuestionRuleBased("最近国库组的缺陷情况");
        assertEquals(List.of("最近国库组"),
                analysis.getExplicitDimensions().getPeerDimension().getValues(),
                "真值不可用 fail-open：原样收值");
        assertNull(analysis.getExplicitDimensions().getAny("unknownTeamToken"), "不置旗标");
        assertNull(legacy.startClarificationIfAmbiguous("最近国库组的缺陷情况"), "不反问");
    }

    @Test
    void aliasStandardNamesJoinTruthDomain() {
        // 台账为空但 alias 配了 TEAM 标准名 → 剥头后按 alias 标准名命中
        DimensionStateManager m = new DimensionStateManager(null,
                new AliasResolver(() -> List.of(new DimensionAlias(
                        1L, PeerDimensionType.TEAM, "国库小组", "国库组", null, true, null))),
                null, null, () -> Set.of());
        var peer = m.analyzeQuestionRuleBased("最近国库组的缺陷情况")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(List.of("国库组"), peer.getValues());
    }

    @Test
    void unknownTokenWithoutTimeHeadPassesThrough() {
        // 「个贷数据开发组」类复合真组名不在台账/alias：无时间词头 → 不反问，
        // 维持「未登记真组名靠工具层 deptGroupCheck 兜底」既有哲学（嵌入消解回归保护）
        DimensionStateManager m = managerWithTruth(TRUTH);
        String question = "个贷数据开发组的缺陷密度";
        assertEquals(List.of("个贷数据开发组"),
                m.analyzeQuestionRuleBased(question)
                        .getExplicitDimensions().getPeerDimension().getValues());
        assertNull(m.startClarificationIfAmbiguous(question), "无时间词头不反问");
    }

    // ------------------------------------------------ 反问消歧

    @Test
    void unknownTokenClarifiesAndConsumeRewritesQuestion() {
        DimensionStateManager m = managerWithTruth(TRUTH);
        String question = "最近风控组的缺陷情况";
        assertEquals(List.of("最近风控组"),
                m.analyzeQuestionRuleBased(question)
                        .getExplicitDimensions().getPeerDimension().getValues(),
                "整 token 与剥头余部均未命中 → 按原 token 收值");

        String text = m.startClarificationIfAmbiguous(question);
        assertTrue(text != null && text.contains("未匹配到已知统计组"), "反问文本");
        assertTrue(text.contains("国库组") && text.contains("质量保障组"), "候选列表");

        var pending = m.getCurrentState().getPendingClarification();
        assertEquals(PeerDimensionType.TEAM, pending.getDimension());
        assertEquals("最近风控组", pending.getAlias());
        assertEquals(question, pending.getOriginalQuestion());

        String resolved = m.consumeClarification("1");
        assertEquals("国库组的缺陷情况", resolved, "token 位置替换为选定标准名");
        assertEquals(PeerDimensionType.TEAM, m.getCurrentState().getPeerDimension().getType());
        assertEquals(List.of("国库组"), m.getCurrentState().getPeerDimension().getValues());
        assertNull(m.getCurrentState().getPendingClarification(), "命中后清除 pending");
    }

    @Test
    void clarifySkippedWhenCandidatesTooMany() {
        Set<String> big = new java.util.HashSet<>();
        for (int i = 1; i <= 51; i++) {
            big.add("测试组" + i);
        }
        DimensionStateManager m = managerWithTruth(big);
        assertNull(m.startClarificationIfAmbiguous("最近神秘组的缺陷情况"),
                "候选超上限不反问，按普通问题放行");
        assertNull(m.getCurrentState() == null
                ? null : m.getCurrentState().getPendingClarification());
    }
}
