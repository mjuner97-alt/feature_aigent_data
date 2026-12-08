/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.dimension;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 年末跨年歧义反问纯函数集（docs/202612/年末Q1与1月份版本年份歧义反问方案.md §3）。
 *
 * <p>业务口径（2026-12-07 拍板）：当前年的 12 月份版本第一个火车启动后（含当天）至当年
 * 12/31，裸"1季度"/裸"1月份版本"（句内无显式年份）反问当年 vs 次年；次年 1/1 起
 * 关窗（快照键按"今天"年份取 "{Y}年12月份版本"，跨年自动查不到 → 关窗）；其他
 * 季度/月版默认当年不反问（P6 收窄）；列举/区间形态不反问（P4）；句内有显式年份
 * token（继承轨）豁免（P3）。
 *
 * <p>本类只做纯计算（窗口判定/口语扫描/反问文案/答复解析/问题改写），编排与状态
 * 在 {@code DimensionStateManager}（复用 pendingTimeRange 短路模式）。gauss 不可用/
 * 日历无当年 12 月版行 → 窗口视为关闭，fail-open 退现状。
 */
public final class YearClarifyGate {

    /** 裸季度口语："1季度"/"一季度"/"第1季度"（P6 仅 Q1）。 */
    static final Pattern QUARTER_ORAL = Pattern.compile(
            "(?<![0-9０-９一二三四五六七八九十])第?[1一]季度");

    /**
     * 裸月份版本口语："1月份版本"/"1月份"/"1月版"/"1月"/"一月版"/"一月份"/"一月"
     * （长形态优先；与提取层 EXPLICIT_VERSION/EXPLICIT_MONTH/中文数字轨同源同范围）。
     * 负向后顾防 "11月"/"十一月版" 吃出子串；(?!\s*延后) 同提取层，防延后版标准值前缀。
     */
    static final Pattern VERSION_ORAL = Pattern.compile(
            "(?<![0-9０-９一二三四五六七八九十])(?:1月份版本|1月份|1月版|1月|一月版|一月份|一月)(?!\\s*延后)");

    /** 相对年词视为显式年份指称（"今年1季度" 意图明确，不反问）；与 P3 豁免同组。 */
    static final Pattern RELATIVE_YEAR_WORD =
            Pattern.compile("今年|本年|本年度|去年|上年|上年度|上一年|明年|次年|下年|下年度|下一年");

    /** 一次口语命中：原句 span + 归一口语值（"1季度"/"1月份版本"，供改写与文案）。 */
    public record OralHit(int start, int end, String oral, String standardValue) {}

    private YearClarifyGate() {
    }

    /**
     * 窗口判定 SQL（口径与业务提供的查询完全一致，2026-12-07 P2 改拍板：不走
     * VersionCalendarRepository 快照——其四周火车类型过滤 + 常规投产日非空约束会
     * 把业务只维护"版本计划+火车开始时间"两列的行整行剔除）。年份前缀参数化防注入；
     * GROUP BY 保留以便日志定位触发行。查询落在 chat 热路径上，TTL 缓存在编排层
     * （DimensionStateManager）。执行失败 → 关窗（fail-open 退现状）。
     */
    public static final String DECEMBER_TRAIN_SQL = """
            SELECT 版本计划, MIN(火车开始时间) AS 火车开始时间
            FROM rdc_train_calendar
            WHERE 版本计划 LIKE '%12月份版本'
              AND 版本计划 LIKE ? || '%'
            GROUP BY 版本计划
            """;

    /**
     * 窗口判定：存在 "{当年}年" 前缀的 12月份版本且其 min(火车开始时间) ≤ 今天 → 开窗。
     * 次年 1/1 起年份前缀切换 → 自动关窗（拍板 P1）。
     */
    public static boolean decemberTrainStarted(JdbcTemplate jdbcTemplate, String year, LocalDate today) {
        if (jdbcTemplate == null || year == null || today == null) {
            return false;
        }
        try {
            List<Map<String, Object>> rows =
                    jdbcTemplate.queryForList(DECEMBER_TRAIN_SQL, year);
            for (Map<String, Object> row : rows) {
                LocalDate start = toLocalDate(row.get("火车开始时间"));
                if (start != null && !today.isBefore(start)) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 火车开始时间宽容解析：date/timestamp 直接转；字符串兼容 "2026-10-17"/"2026/10/17"/带时分秒。 */
    static LocalDate toLocalDate(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime().toLocalDate();
        }
        if (raw instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (raw instanceof LocalDate d) {
            return d;
        }
        if (raw instanceof java.time.LocalDateTime dt) {
            return dt.toLocalDate();
        }
        if (raw instanceof java.time.LocalDate d) {
            return d;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return null;
        }
        String normalized = s.replace('/', '-');
        int space = normalized.indexOf(' ');
        if (space > 0) {
            normalized = normalized.substring(0, space);
        }
        try {
            return LocalDate.parse(normalized);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 裸口语 span 扫描：在原句中定位 1季度/1月份版本 各口语形态，剔与日期 span 重叠的
     * 命中（"1月26日" 的 "1月" 不是版本）。调用方保证句内无显式年份 token（P3 豁免在
     * 编排层判定），故命中即裸。
     */
    public static List<OralHit> scanOralSpans(String q, List<int[]> dateSpans) {
        if (q == null || q.isEmpty()) {
            return List.of();
        }
        List<OralHit> hits = new ArrayList<>();
        collect(q, QUARTER_ORAL, "1季度", dateSpans, hits);
        collect(q, VERSION_ORAL, "1月份版本", dateSpans, hits);
        hits.sort(java.util.Comparator.comparingInt(OralHit::start));
        return hits;
    }

    private static void collect(
            String q, Pattern p, String standardValue, List<int[]> dateSpans, List<OralHit> out) {
        Matcher m = p.matcher(q);
        while (m.find()) {
            int s = m.start();
            int e = m.end();
            boolean inDate = dateSpans != null && dateSpans.stream().anyMatch(sp -> s < sp[1] && e > sp[0]);
            if (!inDate) {
                out.add(new OralHit(s, e, m.group(), standardValue));
            }
        }
    }

    /** 反问文案（方案 §3.3）：单歧义点名口语词；多歧义合并列出，回复按方向统一消解（拍板 P5）。 */
    public static String askPrompt(List<OralHit> hits, int currentYear) {
        Set<String> orals = new LinkedHashSet<>();
        for (OralHit h : hits) {
            orals.add(h.oral());
        }
        StringBuilder sb = new StringBuilder("您说的");
        for (String oral : orals) {
            sb.append("「").append(oral).append("」");
        }
        if (orals.size() == 1) {
            String oral = orals.iterator().next();
            OralHit any = hits.get(0);
            sb.append("是指 ").append(currentYear).append("年").append(any.standardValue())
                    .append("，还是 ").append(currentYear + 1).append("年").append(any.standardValue())
                    .append("？");
        } else {
            sb.append("是指当年（").append(currentYear).append("）还是次年（").append(currentYear + 1).append("）？");
        }
        sb.append("请回复：当年 / 次年（或 1 / 2）");
        return sb.toString();
    }

    /**
     * 答复解析：返回 true=次年 / false=当年 / null=答非所问（调用方丢弃 pending 放行）。
     * 年份字面量优先判（"2027年1季度" 含 "2" 不能误走序号轨），再方向词，最后整句序号。
     */
    public static Boolean resolveReply(String reply, int currentYear) {
        if (reply == null || reply.isBlank()) {
            return null;
        }
        String r = reply.trim();
        if (r.contains(String.valueOf(currentYear + 1))) {
            return Boolean.TRUE;
        }
        if (r.contains(String.valueOf(currentYear))) {
            return Boolean.FALSE;
        }
        if (r.contains("次年") || r.contains("明年") || r.contains("下一年")
                || r.contains("下年度") || r.contains("下年")) {
            return Boolean.TRUE;
        }
        if (r.contains("当年") || r.contains("今年") || r.contains("本年")) {
            return Boolean.FALSE;
        }
        // 整句序号："1"/"2"/"第1个"/"①"（复用反问序号匹配口径，防止 "1月的数据" 误判）
        Matcher m = CLARIFY_INDEX_REPLY.matcher(r);
        if (m.matches()) {
            Integer idx = parseOrdinal(m.group(1));
            if (idx != null) {
                if (idx == 1) return Boolean.FALSE;
                if (idx == 2) return Boolean.TRUE;
            }
        }
        return null;
    }

    /** 序号答复匹配（与 DimensionStateManager.CLARIFY_INDEX_REPLY 同口径）。 */
    private static final Pattern CLARIFY_INDEX_REPLY =
            Pattern.compile("^第?\\s*([0-9０-９一二三四五六七八九十]{1,3})\\s*[个.、,，]?\\s*$");
    private static final String CN_NUMERALS = "一二三四五六七八九十";

    private static Integer parseOrdinal(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.length() == 1) {
            char c = raw.charAt(0);
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            if (c >= '０' && c <= '９') {
                return c - '０';
            }
            int cn = CN_NUMERALS.indexOf(c);
            return cn >= 0 ? cn + 1 : null;
        }
        return null;
    }

    /**
     * 确认轮改写：把每个口语 span 原位替换为 "{targetYear}年" + 标准值
     * （"1季度" → "2027年1季度"）。改写结果自带显式年份前缀，重提取走显式年轨，
     * 天然防反问回环；坐标为原句下标，按 start 升序偏移拼接。
     */
    public static String rewrite(String question, List<OralHit> hits, int targetYear) {
        if (question == null || hits == null || hits.isEmpty()) {
            return question;
        }
        StringBuilder sb = new StringBuilder();
        int last = 0;
        for (OralHit h : hits) {
            if (h.start() < last) {
                continue;
            }
            sb.append(question, last, h.start())
                    .append(targetYear).append("年").append(h.standardValue());
            last = h.end();
        }
        sb.append(question.substring(last));
        return sb.toString();
    }
}
