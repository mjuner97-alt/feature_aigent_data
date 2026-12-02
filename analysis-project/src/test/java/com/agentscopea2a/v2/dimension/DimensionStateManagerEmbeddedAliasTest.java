package com.agentscopea2a.v2.dimension;

import com.agentscopea2a.v2.dimension.DimensionState.PeerDimensionType;
import com.agentscopea2a.v2.dimension.DimensionState.TimeDimensionType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 嵌入小组名内部的 alias 命中抑制："个贷数据开发组"里的"个贷"不应抢注产品线，
 * 也不应压制小组识别（aliasHit 为 true 时小组正则兜底不跑）。
 */
class DimensionStateManagerEmbeddedAliasTest {

    private final DimensionStateManager manager =
            new DimensionStateManager(null, new AliasResolver(DimensionAliasSeed::builtin));

    private DimensionState.PeerDimension analyzePeer(String question) {
        return manager.analyzeQuestionRuleBased(question)
                .getExplicitDimensions()
                .getPeerDimension();
    }

    @Test
    void aliasEmbeddedInLongerTeamNameIsSuppressedAndTeamRegexTakesOver() {
        String question = "人均适应性问题 3季度 个贷数据开发组";
        QuestionAnalysis analysis = manager.analyzeQuestionRuleBased(question);

        DimensionState.PeerDimension peer = analysis.getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷数据开发组"), peer.getValues());

        assertEquals(TimeDimensionType.QUARTER,
                analysis.getExplicitDimensions().getTimeDimension().getType());
        assertEquals(List.of("2026年3季度"),
                analysis.getExplicitDimensions().getTimeDimension().getValues());

        assertEquals(0, analysis.getAliasResolution().resolved().size(),
                "嵌入命中的『个贷』不应出现在同义词解析结果里");
    }

    @Test
    void bareAliasStillResolvesToProductLine() {
        DimensionState.PeerDimension peer = analyzePeer("个贷的需求项有多少");
        assertEquals(PeerDimensionType.PRODUCT_LINE, peer.getType());
        assertEquals(List.of("个人信贷产品线"), peer.getValues());
    }

    @Test
    void tailAlignedSuffixAliasInsideTeamTokenIsKept() {
        // "应用平台组"延伸到小组 token 末尾 ⇒ 仍指该组，alias 提供标准名
        DimensionState.PeerDimension peer = analyzePeer("FMBM应用平台组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("杭州二部FMBM应用平台组"), peer.getValues());
    }

    @Test
    void domainWordEmbeddedInTeamNameYieldsTeamNotProductLine() {
        // "财政"嵌在"代理财政业务开发组"内部 ⇒ 小组，而非产品线"代理财政"
        DimensionState.PeerDimension peer = analyzePeer("代理财政业务开发组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("代理财政业务开发组"), peer.getValues());
    }

    @Test
    void exactTeamAliasSpanIsNotSuppressed() {
        // alias 与小组 span 完全相等（"个贷消费组"本身就是 alias）⇒ 保留标准名
        DimensionState.PeerDimension peer = analyzePeer("个贷消费组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷消费场景组"), peer.getValues());
    }

    @Test
    void noTeamTokenMeansNoSuppression() {
        DimensionState.PeerDimension peer = analyzePeer("个贷和票据的缺陷密度对比");
        assertEquals(PeerDimensionType.PRODUCT_LINE, peer.getType());
        assertEquals(List.of("个人信贷产品线", "票据产品线"), peer.getValues());
    }

    @Test
    void aliasFollowedByBareZuSuffixIsKept() {
        // "军队"后紧跟单个"组"字 = "别名+组"口语写法（触发词机制），不能当嵌入抑制
        DimensionState.PeerDimension peer = analyzePeer("军队组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("特种业务组"), peer.getValues());
    }

    @Test
    void teamAliasStandardNameContainedInTeamTokenIsKept() {
        // "同业"→"同业客户组" 是组名 token"杭州开发三部同业客户组"的后缀子串 ⇒ 保留，出标准名+映射行
        String question = "杭州开发三部同业客户组10月版本和11月版本有几个问题号";
        QuestionAnalysis analysis = manager.analyzeQuestionRuleBased(question);

        DimensionState.PeerDimension peer = analysis.getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("同业客户组"), peer.getValues());
        assertEquals(List.of("杭州开发三部"), analysis.getExplicitDimensions().getDepartments());

        assertEquals(1, analysis.getAliasResolution().resolved().size());
        assertEquals("同业", analysis.getAliasResolution().resolved().get(0).alias());
        assertEquals("同业客户组", analysis.getAliasResolution().resolved().get(0).standardName());
    }

    @Test
    void teamAliasUnrelatedToTeamTokenIsSuppressed() {
        // "分行"→"杭州服务支持部分行平台服务创新组"与 token"分行业务组"互不包含 ⇒ 抑制，防错绑
        DimensionState.PeerDimension peer = analyzePeer("分行业务组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("分行业务组"), peer.getValues());
    }

    @Test
    void fullStandardTeamNameStillNormalizesThroughAlias() {
        // 全称里嵌的"分行"：token==标准名 ⇒ 保留并归一化
        DimensionState.PeerDimension peer =
                analyzePeer("杭州服务支持部分行平台服务创新组的需求项有多少");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("杭州服务支持部分行平台服务创新组"), peer.getValues());
    }

    @Test
    void suppressedEmbeddedAmbiguityDoesNotTriggerClarification() {
        String question = "个贷数据开发组的缺陷密度";
        assertNull(manager.startClarificationIfAmbiguous(question), "嵌入小组名的命中已抑制，不应触发反问");
        assertEquals(List.of("个贷数据开发组"), analyzePeer(question).getValues());
    }

    @Test
    void teamAliasAfterDeptPrefixInsideTeamTokenIsKept() {
        // "杭州开发三部同业客户组" = 部门前缀 + 组名本体；"同业"起就是组名，
        // alias 提供标准组名"同业客户组"，不能让小组正则把带部门前缀的原文当组名
        String question = "杭州开发三部同业客户组10月版本和11月版本有几个问题号";
        QuestionAnalysis analysis = manager.analyzeQuestionRuleBased(question);

        DimensionState.PeerDimension peer = analysis.getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("同业客户组"), peer.getValues());

        assertEquals(1, analysis.getAliasResolution().resolved().size(),
                "部门前缀后的 TEAM 命中应保留在同义词解析结果里");
        assertEquals(List.of("杭州开发三部"),
                analysis.getExplicitDimensions().getDepartments(),
                "部门前缀应同时归入部门维度");
    }

    @Test
    void shortDeptPrefixBeforeTeamAliasIsAlsoKept() {
        // 部门简称"三部"同样识别为部门前缀
        DimensionState.PeerDimension peer = analyzePeer("三部同业客户组的缺陷密度");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("同业客户组"), peer.getValues());
    }

    @Test
    void productLineAliasAfterDeptPrefixIsStillSuppressed() {
        // 非 TEAM 维度命中即使跟在部门名后也保持抑制（"个贷"是产品线别名修饰前缀）；
        // §13.4 起部门前缀由 span 屏蔽剥离，组名不再携带部门前缀
        DimensionState.PeerDimension peer = analyzePeer("杭州开发三部个贷数据开发组的缺陷密度");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷数据开发组"), peer.getValues());
    }

    @Test
    void deptPrefixPlusFullLengthTeamAliasIsKept() {
        // 2026/12/01 回归实证: token=「杭州开发三部个贷应用开发组」, alias=「个贷应用开发组」
        // 全长命中 token 尾部且标准名「个贷产品应用开发组」与 token 互不包含 ——
        // tailEmbedded 判定曾误当嵌入抑制 → 组名丢失 → 残余门 fail-closed 转 Probe。
        // 剥前导部门后 alias 全长命中 = 整组名命中, 豁免。
        DimensionStateManager managerWithAlias = new DimensionStateManager(null,
                new AliasResolver(() -> List.of(
                        new DimensionAlias(1L, PeerDimensionType.TEAM,
                                "个贷应用开发组", "个贷产品应用开发组", null, true, null))));
        DimensionState.PeerDimension peer = managerWithAlias
                .analyzeQuestionRuleBased("杭州开发三部个贷应用开发组10月的缺陷密度")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷产品应用开发组"), peer.getValues());
    }

    @Test
    void shortTailAliasWithDeptPrefixAndUnrelatedStandardIsStillSuppressed() {
        // 反例守住: 尾部短 alias（标准名与 token 无包含关系）依旧抑制 ——
        // 防止豁免把「渠道中台组」内的「中台组」这类真尾嵌入放行
        DimensionStateManager managerWithAlias = new DimensionStateManager(null,
                new AliasResolver(() -> List.of(
                        new DimensionAlias(1L, PeerDimensionType.TEAM,
                                "中台组", "杭州二部金融市场中台组", null, true, null))));
        DimensionState.PeerDimension peer = managerWithAlias
                .analyzeQuestionRuleBased("杭州二部渠道中台组的缺陷密度")
                .getExplicitDimensions().getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("渠道中台组"), peer.getValues(),
                "真尾嵌入仍应抑制, 回退组名正则值");
    }

    @Test
    void aliasHitBeforeGranularityQuantifierSuffixSurvives() {
        // 机制A（维度值台账真值校验方案 §3）：「车贷、房贷两个组的风险」EXPLICIT_TEAM 把
        // 「房贷两个组」抓成组名 token，嵌在内的「房贷」命中互不包含被抑制 → 双值丢一
        // （E2E 实证 2026-10-26）。token 尾巴是数量粒度短语时豁免抑制，两个 TEAM 命中均保留。
        AliasResolver resolver = new AliasResolver(() -> List.of(
                new DimensionAlias(1L, PeerDimensionType.TEAM, "车贷", "个贷汽车场景建设组", null, true, null),
                new DimensionAlias(2L, PeerDimensionType.TEAM, "房贷", "个贷住房场景建设组", null, true, null)));
        DimensionStateManager quantifierManager = new DimensionStateManager(null, resolver);

        DimensionState.PeerDimension peer = quantifierManager
                .analyzeQuestionRuleBased("车贷、房贷两个组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷汽车场景建设组", "个贷住房场景建设组"), peer.getValues());

        // 回归：数量后缀豁免不放松真嵌入抑制（"个贷数据开发组"的"个贷"仍被抑制，小组正则接管）
        assertEquals(List.of("个贷数据开发组"), analyzePeer("个贷数据开发组的缺陷密度").getValues());
    }

    @Test
    void andJoinedGroupEnumerationKeepsBothAliases() {
        // 「三部车贷组和房贷组的风险」EXPLICIT_TEAM 贪婪吞出整段 token「三部车贷组和房贷组」
        // （顿号版因"、"不在字符类外天然切两段），首个 alias「车贷」后缀带"组和房贷组"
        // 被误判嵌入抑制 → 只剩房贷（内网 2026-11-02 实证）。连接词拆子 token 后两值均保留。
        AliasResolver resolver = new AliasResolver(() -> List.of(
                new DimensionAlias(1L, PeerDimensionType.TEAM, "车贷", "个贷汽车场景建设组", null, true, null),
                new DimensionAlias(2L, PeerDimensionType.TEAM, "房贷", "个贷住房场景建设组", null, true, null)));
        DimensionStateManager andManager = new DimensionStateManager(null, resolver);

        DimensionState.PeerDimension peer = andManager
                .analyzeQuestionRuleBased("三部车贷组和房贷组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷汽车场景建设组", "个贷住房场景建设组"), peer.getValues());

        // 反序同构：「房贷组和车贷组」头部命中在整段判定下同样会被误杀
        DimensionState.PeerDimension reversed = andManager
                .analyzeQuestionRuleBased("三部房贷组和车贷组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(List.of("个贷住房场景建设组", "个贷汽车场景建设组"), reversed.getValues());
    }

    @Test
    void juxtaposedGroupNamesWithoutConnectorKeepsBothAliases() {
        // 零连接词紧邻列举：「三部车贷组房贷组的风险」——人眼判据是两个「组」字即两个组；
        // EXPLICIT_TEAM 同样整段吞成一个 token，首个 alias 触发嵌入抑制误杀（§5.1 待实施项）。
        // token 含 ≥2 个「组」字按「组」字边界拆子 token，两值均保留。
        AliasResolver resolver = new AliasResolver(() -> List.of(
                new DimensionAlias(1L, PeerDimensionType.TEAM, "车贷", "个贷汽车场景建设组", null, true, null),
                new DimensionAlias(2L, PeerDimensionType.TEAM, "房贷", "个贷住房场景建设组", null, true, null)));
        DimensionStateManager tightManager = new DimensionStateManager(null, resolver);

        DimensionState.PeerDimension peer = tightManager
                .analyzeQuestionRuleBased("三部车贷组房贷组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷汽车场景建设组", "个贷住房场景建设组"), peer.getValues());

        // alias 自带「组」尾（内置词表「车贷组」形态）在紧邻列举下同样保留，不被整段抑制
        DimensionState.PeerDimension builtinPeer = manager
                .analyzeQuestionRuleBased("车贷组房贷组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(List.of("个贷汽车场景建设组"), builtinPeer.getValues());

        // 回归：单「组」token 不拆——「个贷数据开发组」的真嵌入抑制照旧（组正则接管）
        assertEquals(List.of("个贷数据开发组"), analyzePeer("个贷数据开发组的缺陷密度").getValues());
    }

    @Test
    void skillNamePrefixDoesNotHijackAliasPeerWithFakeAppCodes() {
        // E2E 2026-10-27 实证：「使用 q2_1_dual_time_demo skill 车贷、房贷两个组的风险」
        // 裸应用码正则把 skill 名拆成 F-DUAL/F-TIME/F-DEMO/F-SKILL 假码, APPLICATION
        // 单类型槽位把 alias 的 TEAM 双值整个挤掉 → 提取全空。裸码让位 alias 命中 +
        // 下划线相邻字母段不再是裸码。
        AliasResolver resolver = new AliasResolver(() -> List.of(
                new DimensionAlias(1L, PeerDimensionType.TEAM, "车贷", "个贷汽车场景建设组", null, true, null),
                new DimensionAlias(2L, PeerDimensionType.TEAM, "房贷", "个贷住房场景建设组", null, true, null)));
        DimensionStateManager prefixedManager = new DimensionStateManager(null, resolver);

        DimensionState.PeerDimension peer = prefixedManager
                .analyzeQuestionRuleBased("使用 q2_1_dual_time_demo skill 车贷、房贷两个组的风险")
                .getExplicitDimensions()
                .getPeerDimension();
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("个贷汽车场景建设组", "个贷住房场景建设组"), peer.getValues());
    }

    @Test
    void underscoreJoinedIdentifierSegmentsAreNotBareAppCodes() {
        // "q2_1_dual_time_demo" 下划线相邻字母段 (dual/time/demo) 不补 F-; "FPA4季度"
        // 数字紧邻回归不破坏
        assertNull(analyzePeer("q2_1_dual_time_demo 的达标率"));
        assertEquals(List.of("F-FPA"), analyzePeer("FPA4季度需求项的平均生命周期").getValues());
    }

    @Test
    void tailEmbeddedShortAliasInsideLongerTeamTokenIsSuppressed() {
        // 1A-10 CR-10: 「渠道中台组」内的「中台组」(尾嵌入, end==token 末端) 曾因
        // end<span 守卫逃逸抑制 → 误带标准名「杭州二部金融市场中台组」双值。
        // 抑制后台账轨 team token 照常出 渠道中台组。
        String question = "渠道中台组的缺陷密度";
        DimensionState.PeerDimension peer = analyzePeer(question);
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("渠道中台组"), peer.getValues());
        assertEquals(0, manager.analyzeQuestionRuleBased(question)
                        .getAliasResolution().resolved().size(),
                "尾嵌入的『中台组』不应产出标准名");
    }

    @Test
    void tailEmbeddedAliasWithStandardContainingTokenIsKept() {
        // 尾嵌入豁免的另一面: 「金融市场交易报价组」内「交易报价组」尾嵌入, 但
        // standard「杭州二部金融市场交易报价组」包含整个 token ⇒ 保留并归一化。
        DimensionState.PeerDimension peer = analyzePeer("金融市场交易报价组的缺陷密度");
        assertEquals(PeerDimensionType.TEAM, peer.getType());
        assertEquals(List.of("杭州二部金融市场交易报价组"), peer.getValues());
    }
}
