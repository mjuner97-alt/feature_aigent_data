package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.DimensionSpanScanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 指代信号检测器（Doc 2 §3.4 PL-4：DimensionState 指代消解专用通道的查询开关）。
 * 请求文本出现指代词 → Router 才允许查询 DimensionState（无指代信号时历史轮残留值
 * 不得进入判定视野）；S-9 span 吞并优先——span 内指代词（「最高的那个人」）不算指代。
 *
 * <p>指代词为通用语言层（非业务目录，不违反 I-2）。坐标基于 normalized 文本。
 */
public final class AnaphoraDetector {

    /** 指代词表（normalized 文本匹配；长词在前防子串抢先命中）。 */
    static final String[] PRONOUNS = {
            "上一个", "刚才那个", "刚才", "上述", "前面那个", "前面",
            "那个", "这个", "该"
    };

    /**
     * 指代词后紧跟的维度指称名词 → 目标轴（1A-10 PA-31 方向 A：泛指指代双门穿透收口）。
     * 长词在前防子串抢先（项目组→组、子需求→需求、人员→人、统计组→组）。
     */
    private static final String[][] TARGET_NOUNS = {
            {"项目组", "groupName"}, {"统计组", "groupName"}, {"产品线", "productLine"},
            {"子需求", "subItemNo"}, {"子条目", "subItemNo"}, {"需求项", "itemNo"},
            {"应用", "appName"}, {"部门", "deptName"},
            {"需求", "itemNo"}, {"项目", "projectNo"},
            {"人员", "person"}, {"人", "person"}, {"组", "groupName"},
    };

    private AnaphoraDetector() {
    }

    /**
     * 指代目标轴（方向 A）：最左指代词后紧跟维度指称名词（「那个应用」「这个产品线」）
     * → 该名词对应轴；裸指代（后接实体名或无名词）→ null 走 any-STATE 兜底。
     */
    public static String targetAxis(String normalizedQuestion, List<int[]> anaphoraSpans) {
        if (normalizedQuestion == null || normalizedQuestion.isEmpty()
                || anaphoraSpans == null || anaphoraSpans.isEmpty()) {
            return null;
        }
        int[] first = anaphoraSpans.stream()
                .min(Comparator.comparingInt(s -> s[0]))
                .orElse(null);
        if (first == null || first[1] >= normalizedQuestion.length()) {
            return null;
        }
        String suffix = normalizedQuestion.substring(first[1]);
        for (String[] noun : TARGET_NOUNS) {
            if (suffix.startsWith(noun[0])) {
                return noun[1];
            }
        }
        return null;
    }

    /**
     * 检测 shielded spans（维度实体/时间/S-9 吞并）之外的指代词。
     *
     * @return 指代词 span 列表 [start,end)；空列表 = 无指代信号
     */
    public static List<int[]> detect(String normalizedQuestion, List<int[]> shieldedSpans) {
        if (normalizedQuestion == null || normalizedQuestion.isEmpty()) {
            return List.of();
        }
        List<int[]> spans = new ArrayList<>();
        for (String pronoun : PRONOUNS) {
            int idx = normalizedQuestion.indexOf(pronoun);
            while (idx >= 0) {
                int end = idx + pronoun.length();
                if (!DimensionSpanScanner.inSpans(idx, end, shieldedSpans)) {
                    spans.add(new int[] {idx, end});
                }
                idx = normalizedQuestion.indexOf(pronoun, idx + 1);
            }
        }
        return spans;
    }
}
