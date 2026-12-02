package com.agentscopea2a.v2.router;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 未消纳残余门（Doc 2 §8.1 Step 1 四道门之 3，2026-11-25 拍板 B）。
 *
 * <p>span 剥离完成后（维度实体 spans + 时间 spans + S-9 吞并 spans + 命中指标词 +
 * drillDown/dimension 展开词 + 指代词 + 通用噪音停用词均已消纳），残余文本去标点/
 * 停用词后仍存在实义片段（≥2 连续字）→ 判定请求中存在词表体系消化不了的内容
 * → fail-closed 转 Probe/Agent。
 *
 * <p>噪音停用词为通用语言层（怎么/如何/看看/帮我等 + 指代词），非业务维度/指标目录，
 * 不违反 I-2（Doc 2 §8.1 边界声明）。哪些/什么不属噪音——discovery 语义未被配置面
 * 消纳时残余门故意触发（fail-closed）。
 *
 * <p>已知边界（灰度归因，非本门职责）：已配词被裹长变形（「缺陷密度率」⊃「缺陷密度」）
 * 归词表匹配边界。
 */
public final class ResidualChecker {

    /** 多字噪音停用词（含指代词——指代经 PL-4 状态通道消纳，不算残余）。 */
    static final String[] NOISE_STOPWORDS = {
            "怎么", "如何", "怎样", "看看", "帮我", "请问", "谢谢", "麻烦", "一下", "给我",
            "那个", "这个", "刚才", "上述", "前面", "上一个", "多少"
    };

    /** 单字功能词（打断伪残余连串：并列词/助词/口语动词；指标词已先行剥离不受影响）。 */
    static final String NOISE_SINGLE_CHARS = "的了是在里中和与对按从到跟都也就还呢吧吗啊帮看查想要给我下各每为及或请";

    private ResidualChecker() {
    }

    /**
     * 残余检查。
     *
     * @param normalizedQuestion normalized 问题文本
     * @param consumedSpans      已消纳 span 集（实体/时间/S-9 吞并，坐标 normalized）
     * @param stripTerms         已消纳词（normalized；命中指标词 + drillDown/dimension 展开词）
     * @return 第一个残余实义片段（≥2 字）；无残余 → empty
     */
    public static Optional<String> check(String normalizedQuestion,
                                         List<int[]> consumedSpans,
                                         List<String> stripTerms) {
        if (normalizedQuestion == null || normalizedQuestion.isEmpty()) {
            return Optional.empty();
        }
        int len = normalizedQuestion.length();
        boolean[] masked = new boolean[len];
        for (int[] span : consumedSpans) {
            for (int i = Math.max(0, span[0]); i < Math.min(len, span[1]); i++) {
                masked[i] = true;
            }
        }
        if (stripTerms != null) {
            for (String term : stripTerms) {
                if (term == null || term.isEmpty()) {
                    continue;
                }
                int idx = normalizedQuestion.indexOf(term);
                while (idx >= 0) {
                    for (int i = idx; i < Math.min(len, idx + term.length()); i++) {
                        masked[i] = true;
                    }
                    idx = normalizedQuestion.indexOf(term, idx + 1);
                }
            }
        }
        for (String stop : NOISE_STOPWORDS) {
            int idx = normalizedQuestion.indexOf(stop);
            while (idx >= 0) {
                for (int i = idx; i < Math.min(len, idx + stop.length()); i++) {
                    masked[i] = true;
                }
                idx = normalizedQuestion.indexOf(stop, idx + 1);
            }
        }
        for (int i = 0; i < len; i++) {
            char c = normalizedQuestion.charAt(i);
            if (!isContentChar(c) || NOISE_SINGLE_CHARS.indexOf(c) >= 0) {
                masked[i] = true;
            }
        }
        // 剩余未掩码字符按连续段聚合；段内再剔噪音词后 ≥2 字 = 实义残余
        List<String> runs = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < len; i++) {
            if (!masked[i]) {
                current.append(normalizedQuestion.charAt(i));
            } else if (current.length() > 0) {
                runs.add(current.toString());
                current.setLength(0);
            }
        }
        if (current.length() > 0) {
            runs.add(current.toString());
        }
        for (String run : runs) {
            String cleaned = stripNoise(run);
            if (cleaned.length() >= 2) {
                return Optional.of(cleaned);
            }
        }
        return Optional.empty();
    }

    /** 段内剔除残留噪音停用词/单字功能词（掩码阶段已剔大部分，此处兜底段内夹杂）。 */
    private static String stripNoise(String run) {
        String out = run;
        for (String stop : NOISE_STOPWORDS) {
            out = out.replace(stop, "");
        }
        StringBuilder sb = new StringBuilder(out.length());
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (NOISE_SINGLE_CHARS.indexOf(c) < 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 实义字符：CJK 或字母数字（normalized 文本无其他字符类需保留）。 */
    private static boolean isContentChar(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF) || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }
}
