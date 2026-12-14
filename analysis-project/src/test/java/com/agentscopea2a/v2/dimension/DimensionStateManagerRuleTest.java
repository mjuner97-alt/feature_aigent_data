package com.agentscopea2a.v2.dimension;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 规则提取：部门简称/别名必须归一化到 KNOWLEDGE.md 标准名，否则同指纹积累失效。 */
class DimensionStateManagerRuleTest {

    private final DimensionStateManager manager = new DimensionStateManager(null);

    private List<String> extractDepartments(String question) {
        return manager.analyzeQuestionRuleBased(question).getExplicitDimensions().getDepartments();
    }

    private DimensionState.TimeDimension extractTime(String question) {
        return manager.analyzeQuestionRuleBased(question).getExplicitDimensions().getTimeDimension();
    }

    private int currentYear() {
        return java.time.LocalDate.now().getYear();
    }

    @Test
    void standardFullNameStillMatches() {
        assertEquals(List.of("杭州开发五部"), extractDepartments("杭州开发五部4月版的质量"));
        assertEquals(List.of("云计算实验室"), extractDepartments("云计算实验室这个季度怎么样"));
    }

    @Test
    void shortFormsNormalizeToStandardNames() {
        assertEquals(List.of("杭州开发五部"), extractDepartments("杭州五部4月版的质量"));
        assertEquals(List.of("杭州开发一部"), extractDepartments("一部4月份版本质量如何"));
        assertEquals(List.of("杭州开发二部"), extractDepartments("看下二部的缺陷密度"));
        assertEquals(List.of("杭州技术部"), extractDepartments("技术部4月版质量"));
        assertEquals(List.of("杭州服务支持部"), extractDepartments("服务支持部这个版本怎么样"));
        assertEquals(List.of("杭州服务支持部"), extractDepartments("服务支持的缺陷情况"));
        assertEquals(List.of("云计算实验室"), extractDepartments("云计算4月版质量"));
        assertEquals(List.of("云计算实验室"), extractDepartments("实验室的质量怎么样"));
    }

    @Test
    void multipleDepartmentsInOneQuestion() {
        List<String> depts = extractDepartments("一部和二部这个版本哪个质量好");
        assertEquals(2, depts.size());
        assertTrue(depts.contains("杭州开发一部"));
        assertTrue(depts.contains("杭州开发二部"));
    }

    @Test
    void sameDepartmentDifferentSpellingsProduceSameResult() {
        assertEquals(extractDepartments("杭州开发五部4月版的质量"), extractDepartments("杭州五部4月版的质量"));
    }

    @Test
    void multipleVersionsCollected() {
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("一部和二部4月版和5月版的质量对比");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of(y + "年4月份版本", y + "年5月份版本"), time.getValues());
    }

    @Test
    void multipleFullVersionsCollected() {
        DimensionState.TimeDimension time = extractTime("2026年4月份版本和2026年5月份版本哪个好");
        assertEquals(
                List.of("2026年4月份版本", "2026年5月份版本"), time.getValues());
    }

    @Test
    void multipleQuartersCollectedWithAliases() {
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("一季度和二季度的缺陷情况");
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of(y + "年1季度", y + "年2季度"), time.getValues());
    }

    @Test
    void bareQTokenIsNotQuarter() {
        // 裸 Q1-Q4 是 QI卡口 指标值, 季度解析不再认 (2026-10-22), 无词表时不产出季度
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("Q1和二季度的缺陷情况");
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of(y + "年2季度"), time.getValues());
    }

    @Test
    void quarterShortAndFullDedupe() {
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime(y + "年1季度和1季度质量");
        assertEquals(List.of(y + "年1季度"), time.getValues());
    }

    @Test
    void versionBeatsQuarterWhenBothMentioned() {
        // 「2026年4季度11月份版本」: 版本/季度并存时版本优先 (互不换算方案 R4 的提取层前提),
        // 季度不进 TimeDimension → 双时间键脚本只传版本 (2026年11月份版本)
        DimensionState.TimeDimension time = extractTime("2026年4季度11月份版本 达标率多少");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("2026年11月份版本"), time.getValues());
    }

    @Test
    void yearPrefixOverridesCurrentYear() {
        DimensionState.TimeDimension time = extractTime("2025年4月的质量怎么样");
        assertEquals(List.of("2025年4月份版本"), time.getValues());
    }

    @Test
    void twoDigitYearQuarterOverridesCurrentYear() {
        // 2026-11-17 bug："杭州三部27年1季度积压" 年份前缀只认4位年，"1季度" 落入
        // "无年份→补当前年" 变 2026年1季度；2位缩写归一 20YY（同词表锚点口径）
        DimensionState.TimeDimension time = extractTime("杭州三部27年1季度积压");
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of("2027年1季度"), time.getValues());
    }

    @Test
    void twoDigitYearVersionOverridesCurrentYear() {
        DimensionState.TimeDimension time = extractTime("产赋卡口不达标27年1月版");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("2027年1月份版本"), time.getValues());
    }

    @Test
    void twoDigitYearSharedSuffixAndRange() {
        DimensionState.TimeDimension shared = extractTime("27年3和4季度缺陷对比");
        assertEquals(List.of("2027年3季度", "2027年4季度"), shared.getValues());
        DimensionState.TimeDimension range = extractTime("27年1-2季度达标率");
        assertEquals(List.of("2027年1季度", "2027年2季度"), range.getValues());
        DimensionState.TimeDimension delayed = extractTime("27年10月延后版的积压");
        assertEquals(List.of("2027年10月延后版"), delayed.getValues());
    }

    @Test
    void versionWithoutYearPrefixFallsBackToCurrentYear() {
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("4月份版本的质量");
        assertEquals(List.of(y + "年4月份版本"), time.getValues());
    }

    @Test
    void monthSuffixWithoutVersionWordStillDetected() {
        // "9月份"（无"版本"后缀）也要识别为版本计划，否则反问确认轮整块维度上下文丢失
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("金融产品定价与估值系统的缺陷密度9月份");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of(y + "年9月份版本"), time.getValues());
    }

    @Test
    void monthSuffixAndFullVersionDedupeToSameFingerprint() {
        String y = String.valueOf(currentYear());
        assertEquals(extractTime("9月份的质量"), extractTime("9月份版本的质量"));
    }

    @Test
    void bareMonthDetectedAsVersion() {
        // "9月"（不带"份"）同样识别为版本计划
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("风险组的缺陷密度9月");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of(y + "年9月份版本"), time.getValues());
    }

    // ==================== 口语值方案 §3.2 字面归一 ====================

    @Test
    void cnNumMonthVersionNormalized() {
        // "十月版"/"十一月份" 归一为标准月度版本
        String y = String.valueOf(currentYear());
        assertEquals(extractTime("十月版的达标率"), extractTime(y + "年10月份版本的达标率"));
        assertEquals(extractTime("十一月份缺陷"), extractTime(y + "年11月份版本缺陷"));
        DimensionState.TimeDimension time = extractTime("2026年三月的质量");
        assertEquals(List.of("2026年3月份版本"), time.getValues());
    }

    @Test
    void compactYyyymmNormalized() {
        // "202610版本"/"202610" → 2026年10月份版本
        assertEquals(List.of("2026年10月份版本"), extractTime("202610版本的达标率").getValues());
        assertEquals(List.of("2026年10月份版本"), extractTime("202610的缺陷").getValues());
        assertEquals(extractTime("202610版本"), extractTime("10月份版本"));
    }

    @Test
    void compactYyyymmWordBoundaryNoFalseHit() {
        // F-202610 (应用编码) / 2026103 (长数字) 不得误伤
        assertTrue(extractTime("F-202610的缺陷密度") == null);
        assertTrue(extractTime("编号2026103的质量") == null);
    }

    @Test
    void delayedVersionNormalized() {
        // "10月延后"/"2026年10月延后版" → 延后版标准值（与月份版本同级的独立版本值）
        assertEquals(List.of(currentYear() + "年10月延后版"), extractTime("10月延后的达标率").getValues());
        assertEquals(List.of("2026年10月延后版"), extractTime("2026年10月延后版缺陷").getValues());
        // 不得同时产出普通月份版本
        assertEquals(1, extractTime("10月延后的达标率").getValues().size());
    }

    @Test
    void lastNVersionsProduceAnchor() {
        // 近 N 个版本 → LAST:{n}V 锚点（执行期经日历展开）；
        // 2026-11-17 换轨：裸"近N个月"归 timeRange（AMBIGUOUS:MONTHS），不再产版本锚点
        assertEquals(List.of("LAST:3V"), extractTime("近3个版本的达标率").getValues());
        assertNull(extractTime("最近6个月的缺陷"));
        // 连写形态仍归版本键（拍板⑷）
        assertEquals(List.of("LAST:3V"), extractTime("近3个月版本的达标率").getValues());
        assertEquals(List.of("LAST:3V"), extractTime("近3个月个版本的达标率").getValues());
    }

    @Test
    void nearNMonthsKeepsTimeLevel() {
        // 套路C 防回归：裸"近3个月"已归 timeRange 轨，detectLevel 须认 LAST_N_MONTHS，
        // 否则 level 漏判 → inheritDimensions 短路整轮维度丢失
        assertNull(extractTime("近3个月的缺陷"));
        assertEquals(QuestionAnalysis.QuestionLevel.TIME,
                new DimensionStateManager(null).analyzeQuestionRuleBased("近3个月的缺陷").getLevel());
    }

    @Test
    void hangzhouOneCharAbbreviationsNormalize() {
        // 口语值方案 §3.2：杭一/杭二部 极简形
        assertEquals(List.of("杭州开发一部"), extractDepartments("杭一4月版的质量"));
        assertEquals(List.of("杭州开发二部"), extractDepartments("杭二部的缺陷密度"));
        assertEquals(List.of("杭州开发五部"), extractDepartments("杭五怎么样"));
    }

    // ==================== 内置键词表合并（口语值方案 §3.2） ====================

    private DimensionStateManager managerWithVocab(DimensionKeyConfig... rows) {
        List<DimensionKeyConfig> rowList = List.of(rows);
        return new DimensionStateManager(null, null, null, () -> rowList);
    }

    @Test
    void vocabAliasMergesAnchorsAndDeptValues() {
        DimensionStateManager manager = managerWithVocab(
                new DimensionKeyConfig(1L, "versionPlan", "版本计划", true, List.of(
                        new DimensionKeyConfig.AliasMapping("今年以来", "YEAR_V"),
                        new DimensionKeyConfig.AliasMapping("延后版", "DELAYED")), true, null),
                new DimensionKeyConfig(2L, "deptName", "部门", true, List.of(
                        new DimensionKeyConfig.AliasMapping("杭开一", "杭州开发一部")), true, null));

        var analysis = manager.analyzeQuestionRuleBased("今年以来杭开一的达标率");
        // 词表命中只看维度值; level 判定 dept 分支先于 TIME, 同时命中时归 DEPARTMENT
        assertEquals(QuestionAnalysis.QuestionLevel.DEPARTMENT, analysis.getLevel());
        assertEquals(List.of("YEAR_V"), analysis.getExplicitDimensions().getTimeDimension().getValues());
        assertEquals(List.of("杭州开发一部"), analysis.getExplicitDimensions().getDepartments());

        // 裸词"延后版"（DELAYED 锚点）仅走词表
        var delayed = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan", "版本计划", true,
                List.of(new DimensionKeyConfig.AliasMapping("延后版", "DELAYED")), true, null))
                .analyzeQuestionRuleBased("延后版的达标率");
        assertEquals(List.of("DELAYED"), delayed.getExplicitDimensions().getTimeDimension().getValues());
    }

    @Test
    void vocabQuarterAliasMergesIntoQuarterDimension() {
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(3L, "vestQuarter",
                "季度", true, List.of(new DimensionKeyConfig.AliasMapping("当季", "THIS_Q")), true, null));

        var analysis = manager.analyzeQuestionRuleBased("当季的达标率");
        assertEquals(DimensionState.TimeDimensionType.QUARTER,
                analysis.getExplicitDimensions().getTimeDimension().getType());
        assertEquals(List.of("THIS_Q"),
                analysis.getExplicitDimensions().getTimeDimension().getValues());
    }

    // ==================== 季度全季口语词 Q_ALL（季度全季口语词Q_ALL锚点方案.md §3.2/§3.3） ====================

    private static final List<DimensionKeyConfig.AliasMapping> Q_ALL_ALIASES = List.of(
            new DimensionKeyConfig.AliasMapping("各个季度", "Q_ALL"),
            new DimensionKeyConfig.AliasMapping("各季度", "Q_ALL"),
            new DimensionKeyConfig.AliasMapping("全年四个季度", "Q_ALL"),
            new DimensionKeyConfig.AliasMapping("四个季度", "Q_ALL"));

    private DimensionStateManager qAllManager() {
        return managerWithVocab(new DimensionKeyConfig(3L, "vestQuarter",
                "季度", true, Q_ALL_ALIASES, true, null));
    }

    @Test
    void quarterAllVocabHitsInheritNearestPrecedingYear() {
        DimensionStateManager manager = qAllManager();

        // 拍板 A-1 就近继承：年份与 alias 之间隔着部门词+空格也继承
        var analysis = manager.analyzeQuestionRuleBased("杭州一部2026年 四个季度的检出率");
        var time = analysis.getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of("Q_ALL@2026"), time.getValues());

        // 紧邻年份
        assertEquals(List.of("Q_ALL@2027"),
                manager.analyzeQuestionRuleBased("2027年各季度的达标率")
                        .getExplicitDimensions().getTimeDimension().getValues());

        // 2 位年归一 2000+yy（与词表 @yyyy 升级同口径）
        assertEquals(List.of("Q_ALL@2025"),
                manager.analyzeQuestionRuleBased("25年各个季度的缺陷数")
                        .getExplicitDimensions().getTimeDimension().getValues());

        // 无年份 token → 裸锚点，执行期 anchorYear 落当前年
        assertEquals(List.of("Q_ALL"),
                manager.analyzeQuestionRuleBased("各个季度的达标率")
                        .getExplicitDimensions().getTimeDimension().getValues());
    }

    @Test
    void quarterAllNegationPrefixGuardSkipsRollingSemantics() {
        DimensionStateManager manager = qAllManager();

        // 拍板 B-1：「近/最近/过去/前 + 四个季度」是滚动近4季语义，护栏跳过
        // —— 不产出 Q_ALL、不屏蔽 span，走既有缺省口径（与现状一致）
        assertNull(manager.analyzeQuestionRuleBased("近四个季度的达标率")
                .getExplicitDimensions().getTimeDimension());
        assertNull(manager.analyzeQuestionRuleBased("最近四个季度的研发周期")
                .getExplicitDimensions().getTimeDimension());
        assertNull(manager.analyzeQuestionRuleBased("过去四个季度的缺陷密度")
                .getExplicitDimensions().getTimeDimension());
        assertNull(manager.analyzeQuestionRuleBased("前四个季度的达标率")
                .getExplicitDimensions().getTimeDimension());
    }

    @Test
    void quarterAllCoexistsWithExplicitQuarterAndDedups() {
        DimensionStateManager manager = qAllManager();

        // 正则轨显式季度 + 词表轨 Q_ALL 并存（regex 先收、vocab 后并，保序）
        assertEquals(List.of("2026年1季度", "Q_ALL@2026"),
                manager.analyzeQuestionRuleBased("2026年1季度和各个季度的对比")
                        .getExplicitDimensions().getTimeDimension().getValues());

        // 「全年四个季度」长 alias 与裸「四个季度」同值去重
        assertEquals(List.of("Q_ALL@2026"),
                manager.analyzeQuestionRuleBased("2026年全年四个季度的检出率")
                        .getExplicitDimensions().getTimeDimension().getValues());
    }

    @Test
    void quarterAllDoesNotTriggerQuantifierNarrowing() {
        // 季度×版本量词收窄（时间识别批量缺陷修复方案 §2）：Q_ALL 非标准季度形态
        // quarterToMonthVersions 为空 → 收窄不触发，量词锚点 YEAR_V 不剥；
        // 版本轨存在时季度按既有败者抑制让位（TimeDimension 落 VERSION）
        DimensionStateManager manager = managerWithVocab(
                new DimensionKeyConfig(1L, "versionPlan", "版本计划", true,
                        List.of(new DimensionKeyConfig.AliasMapping("各版本", "YEAR_V")), true, null),
                new DimensionKeyConfig(3L, "vestQuarter", "季度", true, Q_ALL_ALIASES, true, null));
        var time = manager.analyzeQuestionRuleBased("2026年各个季度各版本的达标率")
                .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("YEAR_V"), time.getValues());
    }

    @Test
    void quarterAllStripsSameYearVersionYearAnchor() {
        // 内网 12/11 bug：「今年四个季度」的"今年"→YEAR_V 词表锚点与 Q_ALL 同年共存，
        // 修复前按"版本胜"败者抑制把季度整轮丢掉（vestQuarter=[] → 落全年 12 版口径）；
        // 修复后同年非量词年锚点让位，季度粒度胜出（裸 Q_ALL 执行期落当前年）
        DimensionStateManager manager = managerWithVocab(
                new DimensionKeyConfig(1L, "versionPlan", "版本计划", true,
                        List.of(new DimensionKeyConfig.AliasMapping("今年", "YEAR_V")), true, null),
                new DimensionKeyConfig(3L, "vestQuarter", "季度", true, Q_ALL_ALIASES, true, null));
        var time = manager.analyzeQuestionRuleBased("杭州三部今年四个季度的缺陷密度")
                .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of("Q_ALL"), time.getValues());
    }

    @Test
    void quarterAllStripsQualifiedYearAnchorOfSameYear() {
        // 正则轨年锚点（"2026年度"→YEAR_V@2026）与 Q_ALL@2026 同年也让位
        DimensionStateManager manager = qAllManager();
        var time = manager.analyzeQuestionRuleBased("2026年度四个季度的达标率")
                .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of("Q_ALL@2026"), time.getValues());
    }

    @Test
    void quarterAllKeepsCrossYearAnchor() {
        // 跨年不剥：YEAR_V@2025 与 Q_ALL@2026 并存 → 版本胜败者抑制（既有口径），季度不抢
        DimensionStateManager manager = qAllManager();
        var time = manager.analyzeQuestionRuleBased("2025年度2026年四个季度的对比")
                .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("YEAR_V@2025"), time.getValues());
    }

    @Test
    void vocabHitInsideDateRangeSpanIsShielded() {
        // "10月1日到10月15日" 是 timeRange 绝对日期区间 span，词表 alias "1月" 不得在区间内误收
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan",
                "版本计划", true, List.of(new DimensionKeyConfig.AliasMapping("1月", "YEAR_V")), true, null));

        var values = manager.analyzeQuestionRuleBased("10月1日到10月15日的缺陷数")
                .getExplicitDimensions().getTimeDimension();
        assertTrue(values == null || !values.getValues().contains("YEAR_V"));
    }

    @Test
    void vocabDictionaryFailureFallsBackToPureRegex() {
        DimensionStateManager manager = new DimensionStateManager(null, null, null, () -> {
            throw new RuntimeException("db down");
        });
        assertEquals(List.of("杭州开发一部"), extractDepartments("杭一4月版的质量"));
        // 与词表关闭的纯正则结果一致
        assertEquals(extractDepartments("杭一4月版的质量"),
                manager.analyzeQuestionRuleBased("杭一4月版的质量").getExplicitDimensions().getDepartments());
    }

    @Test
    void yearPrefixedHalfYearAliasUpgradesToQualifiedAnchor() {
        // "25年上半年" → HALF_V:1@2025（词表 alias"上半年"命中时检测紧邻年份前缀），
        // 不再落当前年的裸 HALF_V:1；"2025年各月" 同理 → YEAR_V@2025
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan",
                "版本计划", true, List.of(
                        new DimensionKeyConfig.AliasMapping("上半年", "HALF_V:1"),
                        new DimensionKeyConfig.AliasMapping("各月", "YEAR_V")), true, null));

        var half = manager.analyzeQuestionRuleBased("杭二25年上半年数据")
                .getExplicitDimensions().getTimeDimension();
        assertTrue(half.getValues().contains("HALF_V:1@2025"));
        assertFalse(half.getValues().contains("HALF_V:1"));

        var half4 = manager.analyzeQuestionRuleBased("2025年上半年数据")
                .getExplicitDimensions().getTimeDimension();
        assertTrue(half4.getValues().contains("HALF_V:1@2025"));

        var year = manager.analyzeQuestionRuleBased("杭一2025年各月达标率")
                .getExplicitDimensions().getTimeDimension();
        assertTrue(year.getValues().contains("YEAR_V@2025"));

        // 无年份前缀仍是裸锚点
        var bare = manager.analyzeQuestionRuleBased("上半年数据")
                .getExplicitDimensions().getTimeDimension();
        assertTrue(bare.getValues().contains("HALF_V:1"));
    }

    @Test
    void annualYearExpressionProducesQualifiedYearAnchor() {
        // "25年度/2025年度" → YEAR_V@2025（年度转版本计划锚点方案.md 拍板①：必须带年份才触发），
        // 执行期展开该年 12 个月版本；裸"年度/本年度"不触发（落 R3 默认在建版本口径）
        var two = extractTime("杭二 25年度的完成率");
        assertNotNull(two);
        assertEquals(DimensionState.TimeDimensionType.VERSION, two.getType());
        assertTrue(two.getValues().contains("YEAR_V@2025"));
        assertFalse(two.getValues().contains("YEAR_V"));

        var four = extractTime("杭二2025年度的完成率");
        assertTrue(four.getValues().contains("YEAR_V@2025"));

        assertNull(extractTime("杭二年度的完成率"));
        assertNull(extractTime("杭二本年度完成率"));
    }

    @Test
    void nonWhitelistKeyAliasesNeverMergeIntoBuiltinDimensions() {
        // 动态键 (如 qGate) 词表 value 不进内置维度，保持双轨隔离
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(9L, "qGate",
                "卡口", false, List.of(new DimensionKeyConfig.AliasMapping("卡口", "Q1")), true, null));
        var analysis = manager.analyzeQuestionRuleBased("卡口达标率");
        assertTrue(analysis.getExplicitDimensions().getTimeDimension() == null);
        assertTrue(analysis.getExplicitDimensions().getDepartments() == null);
    }

    // ==================== §5.1 粒度词守卫（人员台账维度方案） ====================

    private DimensionState.PeerDimension extractPeer(String question) {
        return manager.analyzeQuestionRuleBased(question)
                .getExplicitDimensions().getPeerDimension();
    }

    @Test
    void granularitySuffixAfterDeptAndTimeIsNotTeam() {
        // 内网实证 (2026-10-22): "杭州三部10月版各组" 曾被原文回退整段吞成组名 → stat_group 查空集
        var peer = extractPeer("杭州三部10月版各组、各产品线Qi各卡口完成率是多少？");
        assertTrue(peer == null);
        // 部门照常提取，层级归 DEPARTMENT 而非 PEER（下钻分组由 drillDown 动态键承接）
        assertEquals(List.of("杭州开发三部"),
                extractDepartments("杭州三部10月版各组、各产品线Qi各卡口完成率是多少？"));
        assertEquals(QuestionAnalysis.QuestionLevel.DEPARTMENT,
                manager.analyzeQuestionRuleBased("杭州三部10月版各组、各产品线Qi各卡口完成率是多少？")
                        .getLevel());
    }

    @Test
    void bareGranularityTeamWordsProduceNoPeer() {
        assertTrue(extractPeer("各个组的缺陷密度") == null);
        assertTrue(extractPeer("每个组的达标率") == null);
        assertTrue(extractPeer("杭州三部各组的缺陷数") == null);
        assertEquals(List.of("杭州开发三部"), extractDepartments("杭州三部各组的缺陷数"));
    }

    @Test
    void granularityProductLineWordsProduceNoPeer() {
        assertTrue(extractPeer("各个产品线的达标率") == null);
        assertTrue(extractPeer("每个产品线的缺陷数") == null);
        assertTrue(extractPeer("杭州三部10月版各个产品线的达标率") == null);
    }

    @Test
    void realTeamNamesStillExtracted() {
        assertEquals(DimensionState.PeerDimensionType.TEAM, extractPeer("数据智能组的缺陷数").getType());
        assertEquals(List.of("数据智能组"), extractPeer("数据智能组的缺陷数").getValues());
        // "个人住房组各人" = 组过滤 + 按人分组（双绑合法），组名不因 "各" 字后缀丢失
        assertEquals(List.of("个人住房组"), extractPeer("个人住房组各人的缺陷数").getValues());
        assertEquals(QuestionAnalysis.QuestionLevel.PEER,
                manager.analyzeQuestionRuleBased("数据智能组的缺陷数").getLevel());
    }

    @Test
    void teamWithTimePrefixStillExtracted() {
        // 真组名含时间片段：时间 span 屏蔽后露出的 "攻关组" 照常产出（非粒度前导字）
        assertEquals(List.of("攻关组"), extractPeer("10月攻关组的缺陷数").getValues());
    }

    @Test
    void rawFallbackStillExtractsTeamWhenMaskedTooShort() {
        // 屏蔽后 <2 字符无法命中 → 原文回退取 "10月三组"；露出尾部 "三组" 非粒度词，守卫不误伤
        assertEquals(List.of("10月三组"), extractPeer("10月三组的缺陷数").getValues());
    }

    @Test
    void granularityWordBeforeRealTeamStillFindsTeam() {
        // 粒度词候选跳过后继续找（顿号分隔），真组名不丢
        assertEquals(List.of("数据智能组"), extractPeer("各个组、数据智能组的缺陷数").getValues());
    }

    @Test
    void myDeptPrefixWithGranularityTailIsNotTeam() {
        // E2E 实证 (2026-10-22, userId=880000035): "我部10月版各组" —— "我部"不被 EXPLICIT_DEPT
        // 屏蔽，时间屏蔽后原文回退整段吞成组名垃圾值；首字守卫（各/每/按开头）拦不住，
        // 靠尾缀守卫（紧贴 组/产品线 的字 ∈ {各,每,按}）拒绝。
        assertTrue(extractPeer("我部10月版各组、Qi各卡口完成率是多少？") == null);
        assertTrue(extractPeer("我部各组的缺陷数") == null);
        assertTrue(extractPeer("我部各产品线的达标率") == null);
        assertTrue(extractPeer("我部每个组的达标率") == null);
        // "我部" 本身不产出部门维度（需统一认证号 enrich），无垃圾值
        assertNull(extractDepartments("我部各组的缺陷数"));
    }

    @Test
    void realTeamAfterMyDeptStillExtracted() {
        // 尾缀守卫不误伤："我部" 后（顿号分隔）的真组名照常提取
        assertEquals(List.of("数据智能组"), extractPeer("我部、数据智能组的缺陷数对比").getValues());
    }

    @Test
    void drillDownVocabStemsBlockGarbageTeamTokens() {
        // §5.1 第五层（词表反哺）：drillDown 词表粒度词自动成为对应内置键候选值的
        // contains 屏蔽词——"具体到各统计组"（粒度字在词中间，首字/尾缀守卫拦不住）
        // 含词干 "统计组" 被拒。E2E 实证 2026-10-22。
        var drillDown = new DimensionKeyConfig(1L, "drillDown", "下钻维度", false,
                List.of(new DimensionKeyConfig.AliasMapping("各组", "组维度"),
                        new DimensionKeyConfig.AliasMapping("统计组", "组维度"),
                        new DimensionKeyConfig.AliasMapping("各个产品线", "产品线维度"),
                        new DimensionKeyConfig.AliasMapping("杭研", "杭研维度")),
                true, null);
        var m = new DimensionStateManager(null, null, null, () -> List.of(drillDown));

        // 词干反哺拒垃圾组值，层级归 DEPARTMENT（杭州三部照常提取）
        var analysis = m.analyzeQuestionRuleBased("杭州三部下半年需求项周期数据，具体到各统计组");
        assertTrue(analysis.getExplicitDimensions().getPeerDimension() == null);
        assertEquals(List.of("杭州开发三部"), analysis.getExplicitDimensions().getDepartments());
        assertEquals(QuestionAnalysis.QuestionLevel.DEPARTMENT, analysis.getLevel());

        // 词表里配置的 "各组" 同时屏蔽 "我部10月版各组" 型尾缀拼接（首字"我"守卫拦不住的变体）
        assertTrue(m.analyzeQuestionRuleBased("我部10月版各组的数据")
                .getExplicitDimensions().getPeerDimension() == null);

        // "杭研维度" 不映射内置键，词表行存在不误伤真组名
        assertEquals(List.of("数据智能组"),
                m.analyzeQuestionRuleBased("数据智能组的缺陷数").getExplicitDimensions().getPeerDimension().getValues());
        assertEquals(List.of("个人住房组"),
                m.analyzeQuestionRuleBased("个人住房组各人的缺陷数").getExplicitDimensions().getPeerDimension().getValues());
    }

    // ==================== §5.1 第六层 block 屏蔽（我X方案 §9） ====================

    /** §9 基线 block seed 行（与 DimensionKeyConfigRepository.REGEX_SEEDS 同源: 裸 我 单字）。 */
    private static DimensionKeyConfig.AliasMapping blockSeed() {
        return new DimensionKeyConfig.AliasMapping("我", "block",
                DimensionKeyConfig.AliasMapping.TYPE_REGEX);
    }

    @Test
    void blockEntryRejectsPronounTeamTokens() {
        // E2E 实证 (2026-10-26, userId=88000003): "我的组10月的数据" 曾产出
        // groupName=["我的组","移动展业组"] 双值 → 脚本 exit=-1; block 正则命中即拒收
        var m = managerWithVocab(
                new DimensionKeyConfig(2L, "groupName", "组（团队）", true, List.of(blockSeed()), true, null),
                new DimensionKeyConfig(4L, "productLine", "产品线", true, List.of(blockSeed()), true, null));

        assertTrue(m.analyzeQuestionRuleBased("我的组10月的数据").getExplicitDimensions().getPeerDimension() == null);
        assertTrue(m.analyzeQuestionRuleBased("我的小组10月的数据").getExplicitDimensions().getPeerDimension() == null);
        assertTrue(m.analyzeQuestionRuleBased("我们组10月的数据").getExplicitDimensions().getPeerDimension() == null);
        assertTrue(m.analyzeQuestionRuleBased("我的产品线10月的数据").getExplicitDimensions().getPeerDimension() == null);
    }

    @Test
    void blockEntrySkipsCandidateButKeepsRealTeam() {
        // 拒收 = skip-and-continue (同粒度词守卫语义): 垃圾候选跳过后真组名照常收
        var m = managerWithVocab(new DimensionKeyConfig(2L, "groupName", "组（团队）", true,
                List.of(blockSeed()), true, null));

        assertEquals(List.of("数据智能组"),
                m.analyzeQuestionRuleBased("我的组、数据智能组的缺陷数")
                        .getExplicitDimensions().getPeerDimension().getValues());
        // 真组名不含 我 → 不误伤
        assertEquals(List.of("移动展业组"),
                m.analyzeQuestionRuleBased("移动展业组的达标率")
                        .getExplicitDimensions().getPeerDimension().getValues());
    }

    @Test
    void blockEntrySuppressesExplicitHitForReanchorSuppression() {
        // R2 重锚抑制联动: hasExplicitTeamHit("我的组达标率") 曾为 true → 台账注入的
        // 组维度被显式命中抑制; block 生效后显式命中归 false, 注入值不再被挤出
        var m = managerWithVocab(
                new DimensionKeyConfig(2L, "groupName", "组（团队）", true, List.of(blockSeed()), true, null),
                new DimensionKeyConfig(4L, "productLine", "产品线", true, List.of(blockSeed()), true, null));

        assertFalse(m.hasExplicitTeamHit("我的组达标率"));
        assertFalse(m.hasExplicitProductLineHit("我的产品线达标率"));
        // 真组名/真产品线显式命中不受影响
        assertTrue(m.hasExplicitTeamHit("数据智能组达标率"));
        assertTrue(m.hasExplicitProductLineHit("数据产品线达标率"));
    }

    @Test
    void noBlockConfigKeepsLegacyBehavior() {
        // fail-open 基线: 目标键行无 block 条目 (或字典缺失) → 守卫关闭, 行为与历史一致
        var m = managerWithVocab(new DimensionKeyConfig(2L, "groupName", "组（团队）", true,
                List.of(new DimensionKeyConfig.AliasMapping("移动展业组", "移动展业组")), true, null));

        var peer = m.analyzeQuestionRuleBased("我的组10月的数据").getExplicitDimensions().getPeerDimension();
        assertTrue(peer != null && peer.getValues().contains("我的组"));
    }

    @Test
    void bareDateNotParsedAsVersion() {
        // "10月26日"（M月与D日紧接）是截止日，不是 10 月份版本
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time =
                extractTime("杭州三部11月版、12月版10月26日到期Q2不达标情况");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of(y + "年11月份版本", y + "年12月份版本"), time.getValues());
    }

    @Test
    void bareDateAloneYieldsNoVersion() {
        assertNull(extractTime("10月26日到期的需求有哪些"));
    }

    @Test
    void dateRangeNotParsedAsVersion() {
        assertNull(extractTime("10月1日到10月15日的缺陷数"));
    }

    @Test
    void mixedOmittedRangeShieldedFromVersion() {
        // docs/202611/混合省略日期区间解析修复方案.md：左段"9月28"（无日）+ 右段重复月
        // 须整体进日期屏蔽 span，"9月" 不得被 EXPLICIT_VERSION 吃成 2026年9月份版本
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime(
                "杭州开发三部，10、11月版本，9月28-9月30日之间QI卡口到期的，但还有指标未达标的");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of(y + "年10月份版本", y + "年11月份版本"), time.getValues());
        assertEquals(List.of("杭州开发三部"), extractDepartments(
                "杭州开发三部，10、11月版本，9月28-9月30日之间QI卡口到期的"));

        // 右段省月形态同样屏蔽
        DimensionState.TimeDimension omitMonth = extractTime("10月版各组，9月28-30日之前到期的需求");
        assertEquals(List.of(y + "年10月份版本"), omitMonth.getValues());
    }

    // ==================== 时间识别批量缺陷修复（docs/202612/时间识别批量缺陷修复方案.md） ====================

    @Test
    void quarterAliasWithYearPrefixUsesPrefixYear() {
        // §4 拍板前缺陷："2027年一季度" alias 轨硬编码当前年 → 2026年1季度
        DimensionState.TimeDimension time = extractTime("2027年一季度杭州技术部重点项目周期");
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertEquals(List.of("2027年1季度"), time.getValues());

        // 2位年缩写同样带年前缀
        assertEquals(List.of("2027年2季度"), extractTime("27年二季度达标率").getValues());
    }

    @Test
    void quarterAliasInheritsNearestPrecedingYear() {
        // §3 继承轨：alias 无年份前缀但句中另有显式年份 token
        DimensionState.TimeDimension time = extractTime("27年1季度开始一季度的问题复盘");
        assertEquals(DimensionState.TimeDimensionType.QUARTER, time.getType());
        assertTrue(time.getValues().contains("2027年1季度"));
        assertFalse(time.getValues().contains(currentYear() + "年1季度"));
    }

    @Test
    void monthRangeInheritsNearestPrecedingYear() {
        // §3 拍板③全句最近前驱："27年1季度1-3月版" 的月份区间继承 "27年"，
        // 不再落当前年；季度被 VERSION>QUARTER 压制（互不换算拍板前提不变）
        DimensionState.TimeDimension time = extractTime("27年1季度1-3月版个贷产品线需求项产出");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("2027年1月份版本", "2027年2月份版本", "2027年3月份版本"),
                time.getValues());

        // 多年份句子取最近前驱："26年12月版和27年1月版" 各自带年不受影响；
        // "25年11月版和12月版" 尾段继承 2025（原先误落当前年）
        assertEquals(List.of("2026年12月份版本", "2027年1月份版本"),
                extractTime("26年12月版和27年1月版的对比").getValues());
        assertEquals(List.of("2025年11月份版本", "2025年12月份版本"),
                extractTime("25年11月版和12月版的对比").getValues());
    }

    @Test
    void fromToBookendRangeExpandsMiddleMonths() {
        // §5 拍板前缺陷："从1月版开始到12月版" 区间形态不命中，退化为端点单收
        DimensionState.TimeDimension time = extractTime("个贷2026年从1月版开始到12月版，插队需求占比");
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        List<String> expected = new java.util.ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            expected.add("2026年" + i + "月份版本");
        }
        assertEquals(expected, time.getValues());

        // 无年份两端带版形态 + 继承轨
        assertEquals(expected.stream().map(v -> v.replace("2026", String.valueOf(currentYear()))).toList(),
                extractTime("1月版到12月版的缺陷对比").getValues());
    }

    @Test
    void bookendRangeDoesNotSwallowDatesOrCrossYear() {
        // 第二端 (?!N月D日) 守卫："3月版到5月26日" 是日期形态，5月26日 进日期屏蔽
        String y = String.valueOf(currentYear());
        DimensionState.TimeDimension time = extractTime("3月版到5月26日之间的需求");
        assertEquals(List.of(y + "年3月份版本"), time.getValues());

        // 跨年两端带年仍由 RANGE_VERSION_MONTH 先收（11/04 跨年拍板不破）
        DimensionState.TimeDimension cross = extractTime("2026年11月到2027年2月的缺陷数");
        assertEquals(List.of("2026年11月份版本", "2026年12月份版本",
                "2027年1月份版本", "2027年2月份版本"), cross.getValues());
    }

    @Test
    void quantifierWithQuarterNarrowsToQuarterVersions() {
        // §2 拍板②直接修："26年4季度各版本" 量词语义收窄为该季度 3 个月版本，
        // 不再落当前年 12 版；季度按 VERSION>QUARTER 压制不单出
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan",
                "版本计划", true, List.of(
                        new DimensionKeyConfig.AliasMapping("各版本", "YEAR_V"),
                        new DimensionKeyConfig.AliasMapping("每个版本", "YEAR_V")), true, null));

        DimensionState.TimeDimension time =
                manager.analyzeQuestionRuleBased("杭州三部26年4季度各版本跨部门流转的问题数")
                        .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertEquals(List.of("2026年10月份版本", "2026年11月份版本", "2026年12月份版本"),
                time.getValues());
    }

    @Test
    void quantifierAnchorWithYearStaysQualified() {
        // §1："26年每个版本" → YEAR_V@2026（紧邻年份限定），不再走在建版本兜底
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan",
                "版本计划", true, List.of(
                        new DimensionKeyConfig.AliasMapping("各版本", "YEAR_V"),
                        new DimensionKeyConfig.AliasMapping("每个版本", "YEAR_V")), true, null));

        DimensionState.TimeDimension time =
                manager.analyzeQuestionRuleBased("杭州三部个贷对客渠道组26年每个版本的代码提交节奏")
                        .getExplicitDimensions().getTimeDimension();
        assertEquals(DimensionState.TimeDimensionType.VERSION, time.getType());
        assertTrue(time.getValues().contains("YEAR_V@2026"));
        assertFalse(time.getValues().contains("YEAR_V"));
    }

    @Test
    void nonQuantifierYearAnchorDoesNotNarrow() {
        // §2 边界：裸"今年以来/全年"与季度共存不触发收窄（10/21 互不换算拍板不破）
        DimensionStateManager manager = managerWithVocab(new DimensionKeyConfig(1L, "versionPlan",
                "版本计划", true, List.of(
                        new DimensionKeyConfig.AliasMapping("今年以来", "YEAR_V")), true, null));

        DimensionState.TimeDimension time =
                manager.analyzeQuestionRuleBased("26年4季度今年以来达标率")
                        .getExplicitDimensions().getTimeDimension();
        assertEquals(List.of("YEAR_V"), time.getValues());
    }
}
