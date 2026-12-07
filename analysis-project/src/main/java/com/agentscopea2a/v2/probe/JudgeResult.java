package com.agentscopea2a.v2.probe;

import java.util.List;

/**
 * 满足度判定结果（方案 §4.3）。covered/unmet 为需求点短语（非原始请求文本，
 * 对齐 NG-18 决策日志低基数纪律）。
 */
public record JudgeResult(JudgeVerdict verdict,
                          List<String> covered,
                          List<String> unmet,
                          String reason) {

    public JudgeResult {
        covered = covered == null ? List.of() : List.copyOf(covered);
        unmet = unmet == null ? List.of() : List.copyOf(unmet);
    }

    public static JudgeResult unsure(String reason) {
        return new JudgeResult(JudgeVerdict.UNSURE, List.of(), List.of(), reason);
    }
}
