package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.DirectSkillExecutor.PlanOrigin;

import java.util.List;

/**
 * Router B 点主判定输出（Doc 2 §10.4；I-8 决策日志载体）。
 * reasons 全部为 §12 低基数原因码，不含原始请求文本（NG-18）；
 * F-2 十项 / N 表命中明细为逐规则归因入口（CF-5/D-5）。
 */
public record RouterDecision(RouteCode code,
                             List<String> reasonCodes,
                             ObjectiveCoverage coverage,
                             RequestShape shape,
                             List<F2Item> f2Items,
                             List<NegativeHit> negativeHits,
                             PlanOrigin origin,
                             long elapsedMs) {

    public RouterDecision {
        reasonCodes = reasonCodes == null ? List.of() : List.copyOf(reasonCodes);
        f2Items = f2Items == null ? List.of() : List.copyOf(f2Items);
        negativeHits = negativeHits == null ? List.of() : List.copyOf(negativeHits);
    }

    public boolean fastPathAdmitted() {
        return code == RouteCode.DIRECT_FAST_PATH;
    }

    /** F-2 十项准入单项明细（CF-1 三态；basis = 判定依据摘要，不落请求原文）。 */
    public record F2Item(int index, String name, TriState state, String basis) {
    }

    /** §11 负向封闭表命中明细（N-1~N-7；reasonCode 对齐 §12）。 */
    public record NegativeHit(String nCode, String reasonCode, String detail) {
    }
}
