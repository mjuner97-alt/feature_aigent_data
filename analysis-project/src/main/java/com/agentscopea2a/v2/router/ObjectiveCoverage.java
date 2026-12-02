package com.agentscopea2a.v2.router;

import java.util.List;

/**
 * Objective Coverage 对账结果（Doc 2 §8.1 三步对账 + §3.3 四态映射）。
 */
public record ObjectiveCoverage(CoverageState state, List<CoverageGap> gaps) {

    public ObjectiveCoverage {
        gaps = gaps == null ? List.of() : List.copyOf(gaps);
    }
}
