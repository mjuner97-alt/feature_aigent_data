package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 共用材料类型与部门的页面、章节忽略规则。 */
final class PptMaterialIgnoreRule {
    private static final String CHAPTER_DASHES = "\\-－–—‑";
    private static final Pattern CHAPTER = Pattern.compile(
            "^\\s*(?:第\\s*)?([0-9０-９]+|[一二三四五六七八九十百零]+)(?:章)?(?:[.．、"
                    + CHAPTER_DASHES + "\\s]|$)");
    private static final Pattern STANDALONE_NUMBER = Pattern.compile(
            "[0-9０-９]{1,3}(?:[\\p{Zs}\\t]*[" + CHAPTER_DASHES + "][\\p{Zs}\\t]*[0-9０-９]+)+");

    // 与 PptBatchPage 的 chapterPrefix 同步。普通数字限三位，保留“2024 年报”等正文。
    static final Pattern REVIEW_PREFIX = Pattern.compile(
            "^(?:第\\s*([0-9０-９一二三四五六七八九十百零]+)\\s*章|([一二三四五六七八九十百零]+)(?=[.．、：:\\s]|$)|([0-9０-９]{1,3})(?:(?:\\s*[-－–—‑.．]\\s*[0-9０-９]+)+|(?=[.．、：:\\s]|$)))[.．、：:\\s]*", Pattern.UNICODE_CHARACTER_CLASS);

    /** 仅章节归属模式使用，与核对时去掉的前缀共享一级编号捕获规则。 */
    static Integer reviewChapter(String title) {
        var match = REVIEW_PREFIX.matcher(title);
        if (!match.find()) return null;
        for (int i = 1; i <= match.groupCount(); i++) {
            if (match.group(i) != null) return parseChapter(match.group(i));
        }
        return null;
    }

    private PptMaterialIgnoreRule() {}

    /** 根据忽略规则标记不参与识别的页面。 */
    static List<PptAnomalyMapper.PageAssignment> markSkipped(List<PptAnomalyMapper.PageAssignment> pages,
                                                            Set<Integer> ignored) {
        if (ignored.isEmpty()) return pages;
        return pages.stream().map(page -> ignored.contains(page.page())
                ? new PptAnomalyMapper.PageAssignment(page.page(), page.title(), page.section(), true,
                        "NO_SCAN", page.excluded(), false, page.chapterNumber()) : page).toList();
    }

    /** 计算当前忽略规则覆盖的页面集合。 */
    static Set<Integer> ignoredPages(List<PptAnomalyMapper.PageAssignment> pages, Map<Integer, String> originalTitles,
                                     Map<Integer, String> pageTexts, Map<Integer, Integer> chapters,
                                     List<? extends PptAnomalyMapper.IgnoreRule> rules) {
        if (rules == null || rules.isEmpty()) return Set.of();
        Set<Integer> result = new HashSet<>();
        boolean skipSection = false;
        for (var page : pages) {
            String originalTitle = originalTitles.getOrDefault(page.page(), "");
            String pageText = pageTexts.getOrDefault(page.page(), "");
            Integer chapter = chapters.get(page.page());
            if (chapter != null) {
                skipSection = rules.stream().anyMatch(rule -> rule.enabled() && "CHAPTER".equals(rule.ruleType())
                        && "SECTION".equals(rule.ruleScope()) && matchesChapter(rule.ruleValue(), chapter));
            }
            boolean ignored = skipSection || rules.stream()
                    .anyMatch(rule -> matchesPage(rule, page.title(), originalTitle, pageText, chapter));
            if (ignored) result.add(page.page());
        }
        return result;
    }

    /** 判断页面内容是否命中忽略规则。 */
    private static boolean matchesPage(PptAnomalyMapper.IgnoreRule rule, String title,
                                       String originalTitle, String pageText, Integer chapter) {
        if (!rule.enabled()) return false;
        if ("KEYWORD".equals(rule.ruleType())) {
            String keyword = rule.ruleValue();
            return "PAGE".equals(rule.ruleScope()) && keyword != null && !keyword.isBlank()
                    && ((title != null && title.contains(keyword))
                        || originalTitle.contains(keyword) || pageText.contains(keyword));
        }
        if (!"CHAPTER".equals(rule.ruleType())) return false;
        return "PAGE".equals(rule.ruleScope()) && matchesChapter(rule.ruleValue(), chapter);
    }

    /** 判断页面的章节编号是否命中规则。 */
    private static boolean matchesChapter(String value, Integer chapter) {
        try { return chapter != null && Integer.parseInt(value) == chapter; }
        catch (NumberFormatException e) { return false; }
    }

    /** 识别仅包含章节编号的规则输入。 */
    static boolean isStandaloneChapterNumber(String text) {
        return STANDALONE_NUMBER.matcher(text).matches();
    }

    /** 提取可用于归属或忽略规则的章节编号。 */
    static Integer chapterNumber(String title) {
        if (title == null) return null;
        var match = CHAPTER.matcher(title);
        if (!match.find()) return null;
        return parseChapter(match.group(1));
    }

    private static Integer parseChapter(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException e) { return chineseNumber(value); }
    }

    /** 将章节文本中的中文数字转换为序号。 */
    private static Integer chineseNumber(String value) {
        int total = 0, current = 0;
        for (char c : value.toCharArray()) {
            int digit = "零一二三四五六七八九".indexOf(c);
            if (digit >= 0) current = digit;
            else if (c == '十') { total += current == 0 ? 10 : current * 10; current = 0; }
            else if (c == '百') { total += (current == 0 ? 1 : current) * 100; current = 0; }
        }
        return total + current;
    }
}
