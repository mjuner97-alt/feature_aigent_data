package com.agentscopea2a.v2.qform;

import com.agentscopea2a.v2.dimension.PersonLedgerRepository;
import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionKeyConfig.AliasMapping;
import com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository;
import com.agentscopea2a.v2.iform.IformOptionsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 问数表单选项默认值（问数方案 §5/§7.1，2026/12/21 拍板①⑧）。 */
class QFormOptionsServiceTest {

    private PersonLedgerRepository ledger;
    private IformOptionsService iformOptions;
    private QFormOptionsService service;

    @BeforeEach
    void setUp() {
        ledger = mock(PersonLedgerRepository.class);
        iformOptions = mock(IformOptionsService.class);
        when(iformOptions.versionWindowOptions()).thenReturn(List.of(
                "2026年12月份版本", "2026年11月份版本", "2025年1月份版本"));
        when(iformOptions.quarterWindowOptions()).thenReturn(List.of(
                "2026年4季度", "2026年3季度", "2024年1季度"));
        when(iformOptions.halfYearWindowOptions()).thenReturn(List.of(
                "2026年下半年", "2026年上半年", "2024年上半年"));
        when(iformOptions.yearWindowOptions()).thenReturn(List.of("2026年", "2025年", "2024年"));
        var dictionary = mock(DimensionKeyConfigRepository.class);
        when(dictionary.findAllEnabled()).thenReturn(List.of(new DimensionKeyConfig(
                1L, "timeRange", "时间范围", false, List.of(
                new AliasMapping("本周", "THIS_WEEK"), new AliasMapping("当周", "THIS_WEEK"),
                new AliasMapping("相对时间", "$1"), new AliasMapping("投产前", "AMBIGUOUS:PROD"),
                new AliasMapping("忽略", "block", "regex"), new AliasMapping("今天", "TODAY")), true, null)));
        service = new QFormOptionsService(ledger, iformOptions, dictionary);
    }

    @Test
    void exposesDistinctLiteralDictionaryValuesOnly() {
        assertEquals(List.of("THIS_WEEK", "TODAY"), service.dictionaryValues(java.util.Set.of("timeRange")).get("timeRange"));
        assertTrue(service.dictionaryValues(java.util.Set.of("defectLevel")).isEmpty());
    }

    @Test
    void defaultsIncludeBothStandardAndAdditionalLedgerDepartments() {
        PersonLedgerRepository.PersonLedgerRow row = new PersonLedgerRepository.PersonLedgerRow(
                List.of("杭州开发二部", "产品赋能团队"), List.of(), List.of(), List.of(), "张三", "u1");
        when(ledger.byUserId("u1")).thenReturn(row);
        // 下钻字典按部门域过滤（拍板①：选项域=需求 8 部门）
        when(ledger.dimensionValuesByDepts(eq("统计组"), anyList()))
                .thenReturn(List.of("质量一组", "质量二组"));

        QFormOptionsService.QFormOptions opts = service.options("u1", null);
        assertEquals(List.of("杭州开发二部", "产品赋能团队"), opts.statDimDefault());
        assertEquals(opts.statDimDefault(), opts.defaults().statDim());
        assertTrue(opts.statDimOptions().containsAll(opts.statDimDefault()));
        assertEquals(List.of("质量一组", "质量二组"), opts.drillOptionsByDim().get("统计组"));
        // 默认值矩阵：统计组默认全选；时间默认按版本在建最新
        assertEquals("统计组", opts.defaults().drillDim());
        assertEquals(List.of("质量一组", "质量二组"), opts.defaults().drillValues());
        assertEquals("按版本", opts.defaults().timeType());
        assertEquals("2026年12月份版本", opts.defaults().timeValue());
    }

    @Test
    void nonStandardDepartmentIsSelectedAndOnlyVisibleToItsMember() {
        when(ledger.byUserId("555153205")).thenReturn(new PersonLedgerRepository.PersonLedgerRow(
                List.of(" 产品部 ", "产品部", " "), List.of(), List.of(), List.of(), "测试用户", "555153205"));
        var opts = service.options("555153205", null);
        assertEquals(List.of("产品部"), opts.defaults().statDim());
        assertEquals(1, opts.statDimOptions().stream().filter("产品部"::equals).count());
        verify(ledger).dimensionValuesByDepts("统计组", List.of("产品部"));
        assertEquals(QFormOptionsService.STAT_DIM_OPTIONS, service.options("other", null).statDimOptions());
    }

    @Test
    void statDimParamOverridesDomainForDrillRefresh() {
        when(ledger.byUserId("u1")).thenReturn(null);
        when(ledger.dimensionValuesByDepts(eq("产品线"), anyList())).thenReturn(List.of("车贷"));
        when(ledger.peopleByDepts(anyList())).thenReturn(List.of("张三", "李四"));

        QFormOptionsService.QFormOptions opts = service.options("u1",
                List.of("杭州开发一部", "杭州技术部"));
        verify(ledger).dimensionValuesByDepts("统计组", List.of("杭州开发一部", "杭州技术部"));
        verify(ledger).dimensionValuesByDepts("产品线", List.of("杭州开发一部", "杭州技术部"));
        verify(ledger).dimensionValuesByDepts("应用", List.of("杭州开发一部", "杭州技术部"));
        verify(ledger).peopleByDepts(List.of("杭州开发一部", "杭州技术部"));
        assertEquals(List.of("车贷"), opts.drillOptionsByDim().get("产品线"));
        assertEquals(List.of("张三", "李四"), opts.drillOptionsByDim().get("按人"));
        assertEquals(List.of(), opts.drillOptionsByDim().get("不下钻"));
        // 本人查无 → 默认域空
        assertEquals(List.of(), opts.statDimDefault());
    }

    @Test
    void timeOptionsCoversFourAxesPlusDate() {
        when(ledger.byUserId("u1")).thenReturn(null);
        QFormOptionsService.QFormOptions opts = service.options("u1", null);
        assertTrue(opts.timeOptionsByType().containsKey("按版本"));
        assertTrue(opts.timeOptionsByType().containsKey("按季度"));
        assertTrue(opts.timeOptionsByType().containsKey("按半年"));
        assertTrue(opts.timeOptionsByType().containsKey("按年度"));
        // 按日期无选项（前端日历控件，可见性由 capabilities 收敛）
        assertEquals(List.of(), opts.timeOptionsByType().get("按日期"));
        assertEquals(List.of("2026年下半年", "2026年上半年", "2024年上半年"),
                opts.timeOptionsByType().get("按半年"));
        assertEquals(QFormOptionsService.DRILL_DIM_OPTIONS, opts.drillDimOptions());
    }
}
