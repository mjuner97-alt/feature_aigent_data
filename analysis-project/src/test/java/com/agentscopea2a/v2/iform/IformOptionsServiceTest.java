package com.agentscopea2a.v2.iform;

import com.agentscopea2a.v2.dimension.PersonLedgerRepository;
import com.agentscopea2a.v2.dimension.VersionCalendarRepository;
import com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** iform 默认值矩阵（iform 弹窗表单方案 §5，2026/12/15 拍板①②③）。 */
class IformOptionsServiceTest {

    private PersonLedgerRepository ledger;
    private VersionCalendarRepository calendar;
    @SuppressWarnings("unchecked")
    private final ObjectProvider<VersionPlanKnowledgeHook> hookProvider =
            (ObjectProvider<VersionPlanKnowledgeHook>) mock(ObjectProvider.class);
    private IformOptionsService service;

    @BeforeEach
    void setUp() {
        ledger = mock(PersonLedgerRepository.class);
        calendar = mock(VersionCalendarRepository.class);
        VersionPlanKnowledgeHook hook = mock(VersionPlanKnowledgeHook.class);
        // 投产时间先后排列：最后一个 = 在建最新版本
        when(hook.currentVersions()).thenReturn(List.of(
                "2026年11月份版本", "2026年12月份版本", "2027年1月份版本"));
        when(hookProvider.getIfAvailable()).thenReturn(hook);
        // 月序回推：锚点 2027年1月份版本 → 往前 24 个月（测试只关心前几个）
        when(calendar.lastVersions(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.eq("2027年1月份版本")))
                .thenAnswer(inv -> {
                    int n = inv.getArgument(0);
                    java.time.LocalDate d = java.time.LocalDate.of(2027, 1, 1);
                    List<String> out = new java.util.ArrayList<>();
                    for (int i = n - 1; i >= 0; i--) {
                        java.time.LocalDate p = d.minusMonths(i);
                        out.add(p.getYear() + "年" + p.getMonthValue() + "月份版本");
                    }
                    return out;
                });
        when(calendar.lastVersions(org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of());
        service = new IformOptionsService(ledger, calendar, hookProvider);
    }

    private void stubLedger(String userId, List<String> depts, List<String> groups,
                            List<String> apps, List<String> productLines) {
        PersonLedgerRepository.PersonLedgerRow row = new PersonLedgerRepository.PersonLedgerRow(
                depts, groups, apps, productLines, "张三", userId);
        when(ledger.byUserId(userId)).thenReturn(row);
    }

    @Test
    void statTargetDefaultsByLevel() {
        stubLedger("555153289", List.of("杭州开发三部"), List.of("数据智能组"),
                List.of("F-demo"), List.of("质量产品线"));

        // 研发部 → 标准部门枚举全清单（不查台账，2026/12/15 改口径）
        List<String> standard = com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver.standardDeptNames();
        assertEquals(standard, service.personTargetDefaults("555153289", "研发部"));
        assertTrue(standard.contains("杭州服务支持部"));
        assertTrue(standard.contains("云计算实验室"));
        assertEquals(List.of("杭州开发三部"), service.personTargetDefaults("555153289", "部门"));
        assertEquals(List.of("数据智能组"), service.personTargetDefaults("555153289", "小组"));
        assertEquals(List.of("质量产品线"), service.personTargetDefaults("555153289", "产品线"));
        assertEquals(List.of("F-demo"), service.personTargetDefaults("555153289", "应用"));
        assertEquals(List.of(), service.personTargetDefaults("555153289", "项目"));
    }

    @Test
    void ledgerMissDegradesToEmptyWithoutBlocking() {
        when(ledger.byUserId("nobody")).thenReturn(null);

        assertEquals(List.of(), service.personTargetDefaults("nobody", "部门"));
        // 研发部字典是静态枚举，台账缺失不退化
        assertEquals(
                com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver.standardDeptNames(),
                service.personTargetDefaults("nobody", "研发部"));
    }

    @Test
    void optionsDefaultsFollowSpec() {
        stubLedger("555153289", List.of("杭州开发三部"), List.of(), List.of(), List.of());
        when(ledger.dimensionTruthDictionary("统计组")).thenReturn(Set.of("数据智能组"));
        when(ledger.dimensionTruthDictionary("产品线")).thenReturn(Set.of("质量产品线"));
        when(ledger.dimensionTruthDictionary("应用")).thenReturn(Set.of("F-demo"));

        IformOptionsService.IformOptions options = service.options("555153289");
        IformOptionsService.IformDefaults defaults = options.defaults();

        // 默认层级=部门，对象=本人所在部门；默认范围=按版本；默认对比=环比
        assertEquals("部门", defaults.statLevel());
        assertEquals(List.of("杭州开发三部"), defaults.statTarget());
        assertEquals("按版本", defaults.statRange());
        assertEquals("环比", defaults.compareType());

        // 在建最新版本/季度/当前年
        assertEquals("2027年1月份版本", defaults.analyzeRangeByRange().get("按版本"));
        assertEquals("2027年1季度", defaults.analyzeRangeByRange().get("按季度"));
        assertTrue(defaults.analyzeRangeByRange().get("按年度").endsWith("年"));

        // 环比默认：在建最新版本/季度往前一档
        assertEquals(List.of("2026年12月份版本"),
                defaults.compareVersionByRule().get("环比").get("按版本"));
        assertEquals(List.of("2026年4季度"),
                defaults.compareVersionByRule().get("环比").get("按季度"));
        // 同比默认：去年同期
        assertEquals(List.of("2026年1月份版本"),
                defaults.compareVersionByRule().get("同比").get("按版本"));

        // 选项：统计对象各层级清单（对比范围二级选项复用统计范围三年窗口，见下）
        assertTrue(options.statTargetByLevel().get("研发部").contains("杭州服务支持部"));
        assertTrue(options.statTargetByLevel().get("部门").contains("杭州技术部"));
        assertTrue(options.statTargetByLevel().get("小组").contains("数据智能组"));
    }

    @Test
    void compareDefaultMatrix() {
        // 环比：上一版本（跨年）/上一季度（Q1→去年Q4）/上一年度
        assertEquals(List.of("2026年12月份版本"),
                service.compareDefault("环比", "按版本", "2027年1月份版本"));
        assertEquals(List.of("2025年4季度"),
                service.compareDefault("环比", "按季度", "2026年1季度"));
        assertEquals(List.of("2025年"),
                service.compareDefault("环比", "按年度", "2026年"));
        // 同比：去年同期
        assertEquals(List.of("2025年12月份版本"),
                service.compareDefault("同比", "按版本", "2026年12月份版本"));
        assertEquals(List.of("2025年4季度"),
                service.compareDefault("同比", "按季度", "2026年4季度"));
        assertEquals(List.of("2025年"),
                service.compareDefault("同比", "按年度", "2026年"));
        // 不对比/对比范围 → 空
        assertEquals(List.of(), service.compareDefault("不对比", "按版本", "2026年12月份版本"));
        assertEquals(List.of(), service.compareDefault("对比范围", "按版本", "2026年12月份版本"));
        // 非法值 → 空（不做方向假设）
        assertEquals(List.of(), service.compareDefault("环比", "按版本", "乱写的值"));
        assertEquals(List.of(), service.compareDefault("同比", "按季度", "乱写的值"));
    }

    @Test
    void versionOptionsSortedDescAndDeduped() {
        IformOptionsService.IformOptions options = service.options("555153289");
        List<String> versions = options.analyzeRangeOptionsByRange().get("按版本");
        // 自然年对齐三年窗口（2026/12/16 拍板）：(最新在建年份-2)年1月份版本 → 最新在建版本
        assertEquals("2027年1月份版本", versions.get(0));
        assertEquals("2026年12月份版本", versions.get(1));
        assertEquals("2025年1月份版本", versions.get(versions.size() - 1));
        assertEquals(25, versions.size());
        assertEquals(versions.size(), Set.copyOf(versions).size());
        // 季度窗口：2025年1季度 → 最新在建版本所在季度 2027年1季度，降序
        List<String> quarters = options.analyzeRangeOptionsByRange().get("按季度");
        assertEquals("2027年1季度", quarters.get(0));
        assertEquals("2026年4季度", quarters.get(1));
        assertEquals("2025年1季度", quarters.get(quarters.size() - 1));
        assertEquals(9, quarters.size());
        // 年度：最新在建年份 2027 往前共 3 年
        List<String> years = options.analyzeRangeOptionsByRange().get("按年度");
        assertEquals(List.of("2027年", "2026年", "2025年"), years);
    }

    @Test
    void compareTypeAssignRenamedToRange() {
        assertEquals("对比范围", IformOptionsService.COMPARE_ASSIGN);
    }

    @Test
    void halfYearWindowOptionsNaturalYearAligned() {
        // qform「按半年」新轴（2026/12/21 拍板⑦）：(最新在建年份-2)年上半年 → 最新在建半年
        // 锚点 2027年1月份版本 → 上半年 → 窗口 2025年上半年..2027年上半年，降序
        List<String> halfYears = service.halfYearWindowOptions();
        assertEquals(List.of("2027年上半年", "2026年下半年", "2026年上半年",
                "2025年下半年", "2025年上半年"), halfYears);
    }
}
