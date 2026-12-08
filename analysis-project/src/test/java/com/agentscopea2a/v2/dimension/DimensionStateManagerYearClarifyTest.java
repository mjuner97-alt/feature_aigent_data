package com.agentscopea2a.v2.dimension;

import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 年末年份歧义反问状态机单测（docs/202612/年末Q1与1月份版本年份歧义反问方案.md §3/§5）：
 * 短路反问登记（窗口开启 + 裸值）、豁免（显式年/相对年词/非歧义值/开关关）、
 * 答复消解改写 + 确认轮防回环、答非所问丢弃。
 */
class DimensionStateManagerYearClarifyTest {

    // 起始取当年 1/1：无论测试运行日落在年内哪一天，窗口恒开启（边界用例在纯函数测试覆盖）
    private static final String VERSION_KEY = LocalDate.now().getYear() + "年12月份版本";
    private static final String VERSION_START = LocalDate.now().getYear() + "-01-01";

    private DimensionStateManager manager;

    /** mock 专用 SQL 查询（窗口判定，口径同业务提供的查询）：返回一行 [版本计划, min火车开始时间]。 */
    private JdbcTemplate jdbcWithStart(String start) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(
                List.of(Map.of("版本计划", VERSION_KEY, "火车开始时间", start)));
        return jdbc;
    }

    @BeforeEach
    void setUp() {
        manager = new DimensionStateManager(null, null, null, null, null,
                () -> jdbcWithStart(VERSION_START), true);
    }

    private RuntimeContext ctx() {
        return RuntimeContext.builder().sessionId("t-yc").userId("u").build();
    }

    // ==================== 短路反问（窗口开启 + 裸值） ====================

    @Test
    void bareQuarterShortCircuitsWithAsk() {
        String ask = manager.startClarificationIfAmbiguous("1季度的缺陷数");
        assertNotNull(ask, "窗口开启 + 裸1季度 应短路反问");
        assertTrue(ask.contains("当年") && ask.contains("次年"), ask);
    }

    @Test
    void bareMonthVersionShortCircuitsWithAsk() {
        String ask = manager.startClarificationIfAmbiguous("1月份版本的缺陷数");
        assertNotNull(ask, "窗口开启 + 裸1月份版本 应短路反问");
        assertTrue(ask.contains(LocalDate.now().getYear() + "年1月份版本"), ask);
    }

    @Test
    void bareShortMonthAlsoAsks() {
        assertNotNull(manager.startClarificationIfAmbiguous("1月延期缺陷数"));
    }

    // ==================== 豁免（P3 显式年/相对年词） ====================

    @Test
    void explicitYearExempt() {
        assertNull(manager.startClarificationIfAmbiguous("2026年1季度的缺陷数"), "显式年份豁免");
        assertNull(manager.startClarificationIfAmbiguous("27年1季度的缺陷数"), "2位年缩写继承轨豁免");
    }

    @Test
    void relativeYearWordExempt() {
        assertNull(manager.startClarificationIfAmbiguous("今年1季度的缺陷数"), "相对年词豁免（P3 同组）");
    }

    // ==================== 非歧义值不反问（P4/P6） ====================

    @Test
    void nonAmbiguousValuesDoNotAsk() {
        assertNull(manager.startClarificationIfAmbiguous("2季度的缺陷数"), "非 Q1 不反问");
        assertNull(manager.startClarificationIfAmbiguous("5月份版本的缺陷数"), "非 1 月版不反问");
        assertNull(manager.startClarificationIfAmbiguous("1、2季度对比"), "列举形态不反问（P4）");
        assertNull(manager.startClarificationIfAmbiguous("1-3月份版本的缺陷数"), "区间形态不反问（P4）");
    }

    @Test
    void switchOffDisablesClarify() {
        DimensionStateManager disabled = new DimensionStateManager(null, null, null, null, null,
                () -> jdbcWithStart(VERSION_START), false);
        assertNull(disabled.startClarificationIfAmbiguous("1季度的缺陷数"), "开关关 = 行为不变");
    }

    @Test
    void calendarUnavailableFailOpen() {
        DimensionStateManager noCalendar = new DimensionStateManager(null, null, null, null, null,
                () -> null, true);
        assertNull(noCalendar.startClarificationIfAmbiguous("1季度的缺陷数"), "日历不可用 fail-open 不反问");
    }

    @Test
    void trainNotStartedNoAsk() {
        // 12月版火车尚未启动（start 在未来）→ 窗口关闭，裸值按现状默认当前年
        DimensionStateManager closed = new DimensionStateManager(null, null, null, null, null,
                () -> jdbcWithStart(LocalDate.now().plusDays(1).toString()), true);
        assertNull(closed.startClarificationIfAmbiguous("1季度的缺陷数"));
    }

    @Test
    void dbFailureFailOpenNoAsk() {
        JdbcTemplate broken = mock(JdbcTemplate.class);
        when(broken.queryForList(anyString(), anyString()))
                .thenThrow(new RuntimeException("gauss down"));
        DimensionStateManager brokenDb = new DimensionStateManager(null, null, null, null, null,
                () -> broken, true);
        assertNull(brokenDb.startClarificationIfAmbiguous("1季度的缺陷数"), "SQL 执行失败 fail-open 不反问");
    }

    // ==================== 答复消解 + 确认轮防回环 ====================

    @Test
    void replyNextYearRewritesAndReExtractsExplicitYear() {
        String original = "1季度的缺陷数";
        assertNotNull(manager.startClarificationIfAmbiguous(original));

        String rewritten = manager.consumeClarification("次年");
        assertEquals(LocalDate.now().getYear() + 1 + "年1季度的缺陷数", rewritten, "答复次年 → 原问题口语位替换为标准值");

        // 确认轮改写文本不得再次短路（防回环：自带显式年份）
        assertNull(manager.startClarificationIfAmbiguous(rewritten));

        // 重提取落显式年份值
        RuntimeContext ctx = ctx();
        DimensionStateManager.ProcessResult r = manager.processQuestionInContext(ctx, rewritten);
        assertEquals(LocalDate.now().getYear() + 1 + "年1季度",
                r.newState().getTimeDimension().getValues().get(0));
    }

    @Test
    void replyCurrentYearResolvesToCurrentYearValue() {
        assertNotNull(manager.startClarificationIfAmbiguous("1月份版本的缺陷数"));
        String rewritten = manager.consumeClarification("当年");
        assertEquals(LocalDate.now().getYear() + "年1月份版本的缺陷数", rewritten);
        RuntimeContext ctx = ctx();
        DimensionStateManager.ProcessResult r = manager.processQuestionInContext(ctx, rewritten);
        assertEquals(DimensionState.TimeDimensionType.VERSION, r.newState().getTimeDimension().getType());
        assertEquals(LocalDate.now().getYear() + "年1月份版本",
                r.newState().getTimeDimension().getValues().get(0));
    }

    @Test
    void replyOrdinalOneAndTwoMapToCurrentAndNextYear() {
        assertNotNull(manager.startClarificationIfAmbiguous("1季度的缺陷数"));
        assertEquals(LocalDate.now().getYear() + "年1季度的缺陷数", manager.consumeClarification("1"));

        assertNotNull(manager.startClarificationIfAmbiguous("1季度的缺陷数"));
        assertEquals(LocalDate.now().getYear() + 1 + "年1季度的缺陷数", manager.consumeClarification("2"));
    }

    @Test
    void missDropsYearPending() {
        assertNotNull(manager.startClarificationIfAmbiguous("1季度的缺陷数"));
        assertNull(manager.consumeClarification("今天天气怎么样"), "答非所问丢弃 pending");
        assertNull(manager.consumeClarification("次年"), "丢弃后不可再次消费");
    }

    // ==================== 与 timeRange 歧义反问的优先序 ====================

    @Test
    void timeRangeAmbiguityTakesPrecedence() {
        // "近3个月的缺陷数" 含 AMBIGUOUS:MONTHS 锚点 → timeRange 反问优先（既有链路顺序不破）
        String ask = manager.startClarificationIfAmbiguous("近3个月的缺陷数");
        assertNotNull(ask);
        assertTrue(ask.contains("历史") && ask.contains("未来"), ask);
    }
}
