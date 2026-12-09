package com.agentscopea2a.v2.dimension;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 年末年份歧义反问纯函数单测（docs/202612/年末Q1与1月份版本年份歧义反问方案.md §3/§5）：
 * 窗口判定（专用 SQL 口径同业务查询，2026-12-07 P2 改拍板）、裸口语扫描、反问文案、
 * 答复解析、确认轮改写。
 */
class YearClarifyGateTest {

    /** mock 专用 SQL 查询：返回 [版本计划, min火车开始时间] 行列表。 */
    private static JdbcTemplate jdbcReturning(List<Map<String, Object>> rows) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), anyString())).thenReturn(rows);
        return jdbc;
    }

    private static Map<String, Object> row(String version, Object start) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("版本计划", version);
        m.put("火车开始时间", start);
        return m;
    }

    // ==================== 窗口判定（§3.1，专用 SQL） ====================

    @Test
    void windowOpensOnTrainStartDayAndStaysOpenTillYearEnd() {
        JdbcTemplate jdbc = jdbcReturning(List.of(row("2026年12月份版本", "2026-10-17")));
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-10-17")),
                "启动日当天开窗");
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-12-31")));
        assertFalse(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-10-16")),
                "启动日前不开窗");
    }

    @Test
    void yearPrefixParameterized() {
        // 拍板 P1：次年 1/1 起关窗——年份前缀切换为 2027，业务日历查不到该前缀的 12 月版行
        JdbcTemplate jdbc = jdbcReturning(List.of());
        assertFalse(YearClarifyGate.decemberTrainStarted(jdbc, "2027", LocalDate.parse("2027-01-01")));
        jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), eq("2026"))).thenReturn(
                List.of(row("2026年12月份版本", "2026-10-17")));
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-12-07")));
    }

    @Test
    void windowFailOpenOnNoRowOrBadDateOrDbError() {
        assertFalse(YearClarifyGate.decemberTrainStarted(jdbcReturning(List.of()), "2026", LocalDate.parse("2026-11-01")),
                "无行 = 窗口关闭（fail-open）");
        assertFalse(YearClarifyGate.decemberTrainStarted(
                jdbcReturning(List.of(row("2026年12月份版本", "not-a-date"))), "2026", LocalDate.parse("2026-11-01")),
                "日期不可解析该行忽略");
        JdbcTemplate broken = mock(JdbcTemplate.class);
        when(broken.queryForList(anyString(), anyString())).thenThrow(new RuntimeException("db down"));
        assertFalse(YearClarifyGate.decemberTrainStarted(broken, "2026", LocalDate.parse("2026-11-01")),
                "执行失败 = 窗口关闭（fail-open）");
        assertFalse(YearClarifyGate.decemberTrainStarted(null, "2026", LocalDate.parse("2026-11-01")));
    }

    @Test
    void startDateFormatsTolerated() {
        // 业务样例 '2026/10/17' 字符串插入 → 斜杠格式必须可解析
        JdbcTemplate jdbc = jdbcReturning(List.of(row("2026年12月份版本", "2026/10/17")));
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-10-17")));
        jdbc = jdbcReturning(List.of(row("2026年12月份版本", "2026-10-17 08:00:00")));
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-10-17")));
        jdbc = jdbcReturning(List.of(row("2026年12月份版本", Timestamp.valueOf("2026-10-17 08:00:00"))));
        assertTrue(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-10-17")));
        jdbc = jdbcReturning(List.of(row("2026年12月份版本", null)));
        assertFalse(YearClarifyGate.decemberTrainStarted(jdbc, "2026", LocalDate.parse("2026-12-31")));
    }

    // ==================== 裸口语扫描（§3.2） ====================

    @Test
    void quarterOralFormsScanned() {
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("1季度的缺陷数", List.of());
        assertEquals(1, hits.size());
        assertEquals("1季度", hits.get(0).oral());
        assertEquals("1季度", hits.get(0).standardValue());
        assertEquals(1, YearClarifyGate.scanOralSpans("一季度的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("第1季度缺陷数", List.of()).size());
        assertTrue(YearClarifyGate.scanOralSpans("2季度的缺陷数", List.of()).isEmpty(), "非 Q1 不扫出");
        assertTrue(YearClarifyGate.scanOralSpans("1、2季度对比", List.of()).isEmpty(),
                "列举「1、2季度」不含孤立 1季度 口语（P4 列举形态收口在提取产物层）");
    }

    @Test
    void versionOralFormsScanned() {
        assertEquals(1, YearClarifyGate.scanOralSpans("1月份版本的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("1月版的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("1月份的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("1月的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("一月版的缺陷数", List.of()).size());
        assertEquals(1, YearClarifyGate.scanOralSpans("一月份的缺陷数", List.of()).size());
        assertTrue(YearClarifyGate.scanOralSpans("11月份版本的缺陷数", List.of()).isEmpty(), "负向后顾防 11月 子串");
        assertTrue(YearClarifyGate.scanOralSpans("十一月版的缺陷数", List.of()).isEmpty());
        assertTrue(YearClarifyGate.scanOralSpans("2月份版本的缺陷数", List.of()).isEmpty(), "非 1 月版不扫出");
        assertTrue(YearClarifyGate.scanOralSpans("1月延后版的缺陷数", List.of()).isEmpty(), "延后版前缀让位");
    }

    @Test
    void bareDateMonthNotScanned() {
        // "1月26日" 是裸日期 span，其 "1月" 不是版本
        List<YearClarifyGate.OralHit> hits =
                YearClarifyGate.scanOralSpans("1月26日上线的缺陷数", List.of(new int[] {0, 5}));
        assertTrue(hits.isEmpty());
    }

    // ==================== 反问文案 + 答复解析（§3.3/§3.4） ====================

    @Test
    void askPromptSingleNamesBothCandidates() {
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("1季度的缺陷数", List.of());
        String ask = YearClarifyGate.askPrompt(hits, 2026);
        assertTrue(ask.contains("「1季度」"), ask);
        assertTrue(ask.contains("2026年1季度") && ask.contains("2027年1季度"), ask);
        assertTrue(ask.contains("当年 / 次年"), ask);
    }

    @Test
    void askPromptMultiMergesWithDirectionOnly() {
        // 拍板 P5：多歧义合并一条反问，方向统一消解
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("1季度和1月份版本对比", List.of());
        assertEquals(2, hits.size());
        String ask = YearClarifyGate.askPrompt(hits, 2026);
        assertTrue(ask.contains("「1季度」") && ask.contains("「1月份版本」"), ask);
        assertTrue(ask.contains("当年（2026）") && ask.contains("次年（2027）"), ask);
    }

    @Test
    void replyResolutionYearLiteralFirst() {
        // 年份字面量优先判（防 "2027" 含 "2" 误走序号轨）
        assertEquals(Boolean.FALSE, YearClarifyGate.resolveReply("2026年1季度", 2026));
        assertEquals(Boolean.TRUE, YearClarifyGate.resolveReply("2027年1季度", 2026));
        assertEquals(Boolean.FALSE, YearClarifyGate.resolveReply("当年", 2026));
        assertEquals(Boolean.FALSE, YearClarifyGate.resolveReply("今年", 2026));
        assertEquals(Boolean.TRUE, YearClarifyGate.resolveReply("次年", 2026));
        assertEquals(Boolean.TRUE, YearClarifyGate.resolveReply("明年", 2026));
        assertEquals(Boolean.FALSE, YearClarifyGate.resolveReply("1", 2026));
        assertEquals(Boolean.TRUE, YearClarifyGate.resolveReply("2", 2026));
        assertEquals(Boolean.FALSE, YearClarifyGate.resolveReply("第1个", 2026));
    }

    @Test
    void replyUnmatchedReturnsNull() {
        assertNull(YearClarifyGate.resolveReply("1月的数据", 2026), "非整句序号不判（防误路由）");
        assertNull(YearClarifyGate.resolveReply("随便", 2026));
        assertNull(YearClarifyGate.resolveReply("2025年", 2026), "第三种年份答非所问");
        assertNull(YearClarifyGate.resolveReply("", 2026));
        assertNull(YearClarifyGate.resolveReply(null, 2026));
    }

    // ==================== 确认轮改写（§3.4） ====================

    @Test
    void rewriteReplacesOralSpanWithStandardValue() {
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("1季度的缺陷数", List.of());
        assertEquals("2027年1季度的缺陷数", YearClarifyGate.rewrite("1季度的缺陷数", hits, 2027));
    }

    @Test
    void rewriteDropsDiPrefixAndReplacesWholeSpan() {
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("第1季度完成率", List.of());
        assertEquals("2026年1季度完成率", YearClarifyGate.rewrite("第1季度完成率", hits, 2026));
    }

    @Test
    void rewriteMultiHitsInOrder() {
        List<YearClarifyGate.OralHit> hits = YearClarifyGate.scanOralSpans("1季度和1月份版本对比", List.of());
        assertEquals("2027年1季度和2027年1月份版本对比", YearClarifyGate.rewrite("1季度和1月份版本对比", hits, 2027));
    }
}
