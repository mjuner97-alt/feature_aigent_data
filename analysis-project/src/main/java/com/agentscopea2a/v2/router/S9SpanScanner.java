package com.agentscopea2a.v2.router;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * S-9 加工词 span 吞并扫描器（Doc 2 §8.1 拍板⑤）。
 *
 * <p>「最高的那个人」整体吞为一个 S-9 span（加工词+轴指代一体），坐标基于
 * normalized 文本（与 {@link com.agentscopea2a.v2.skills.DimensionSpanScanner} 同基准，
 * span 屏蔽基建复用同一套坐标体系）。吞并优先于指代词解析——span 内的「那个人」
 * 不得被 {@link AnaphoraDetector} 当作指代词。
 *
 * <p>吞并形态 = 加工词 + 可选「的」+ 至多 8 字实体尾巴，遇标点/并列连接词截断。
 */
public class S9SpanScanner {

    /** 尾巴截断集：标点 + 并列连接单字（「以及」由「及」覆盖，宁可短吞不跨支）。 */
    static final String TAIL_STOP = "，。？！、；：,.?!;:和与及";

    /** 「的 + 实体尾巴」吞并段（{0,8} 上限防长句误吞整支）。 */
    static final Pattern SWALLOW_TAIL = Pattern.compile("的[^" + TAIL_STOP + "]{0,8}");

    /** 单个 S-9 命中（含吞并后 span 区间）。 */
    public record S9Hit(String term, ShapeType shapeType, int start, int end) {
    }

    /** 扫描结果：spans 已合并重叠（供残余检查/指代屏蔽/分支切分共用）。 */
    public record ScanResult(List<int[]> spans, List<S9Hit> hits) {
        public ScanResult {
            spans = spans == null ? List.of() : List.copyOf(spans);
            hits = hits == null ? List.of() : List.copyOf(hits);
        }
    }

    /**
     * 扫描 normalized 问题文本中的 S-9 加工词并吞并尾巴。词表空 → 空结果
     * （fail-open：词表读失败时行为回退现状，残余门会因「最高」未消纳而兜底）。
     */
    public ScanResult scan(String normalizedQuestion, List<S9Lexicon.Word> words) {
        if (normalizedQuestion == null || normalizedQuestion.isEmpty()
                || words == null || words.isEmpty()) {
            return new ScanResult(List.of(), List.of());
        }
        List<int[]> raw = new ArrayList<>();
        List<S9Hit> hits = new ArrayList<>();
        for (S9Lexicon.Word word : words) {
            if (word == null || word.term() == null || word.term().isEmpty()) {
                continue;
            }
            int idx = normalizedQuestion.indexOf(word.term());
            while (idx >= 0) {
                int end = swallowTail(normalizedQuestion, idx + word.term().length());
                raw.add(new int[] {idx, end});
                hits.add(new S9Hit(word.term(), word.shapeType(), idx, end));
                idx = normalizedQuestion.indexOf(word.term(), idx + 1);
            }
        }
        return new ScanResult(merge(raw), List.copyOf(hits));
    }

    /** 加工词后缀吞并：紧随「的」时吞并实体尾巴（遇标点/连接词/8 字上限截断）。 */
    private static int swallowTail(String text, int afterWord) {
        if (afterWord >= text.length() || text.charAt(afterWord) != '的') {
            return afterWord;
        }
        Matcher m = SWALLOW_TAIL.matcher(text);
        m.region(afterWord, text.length());
        if (m.lookingAt()) {
            return afterWord + m.end();
        }
        return afterWord;
    }

    /** 重叠区间合并（与 DimensionSpanScanner.merge 同式；router 包不可见故自持）。 */
    public static List<int[]> merge(List<int[]> spans) {
        if (spans.size() <= 1) {
            return List.copyOf(spans);
        }
        List<int[]> sorted = new ArrayList<>(spans);
        sorted.sort(Comparator.comparingInt(s -> s[0]));
        List<int[]> out = new ArrayList<>();
        int start = sorted.get(0)[0];
        int end = sorted.get(0)[1];
        for (int i = 1; i < sorted.size(); i++) {
            int[] s = sorted.get(i);
            if (s[0] <= end) {
                end = Math.max(end, s[1]);
            } else {
                out.add(new int[] {start, end});
                start = s[0];
                end = s[1];
            }
        }
        out.add(new int[] {start, end});
        return out;
    }
}
