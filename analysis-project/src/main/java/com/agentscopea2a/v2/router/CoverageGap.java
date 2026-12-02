package com.agentscopea2a.v2.router;

/**
 * 覆盖缺口明细（Doc 2 §8.1 三步对账输出；原因码对齐 §12 既有码，不新造）。
 *
 * @param code   §12 原因码（如 MULTI_METRIC_PARTIAL_COVERAGE / UNCONSUMED_RESIDUAL）
 * @param detail 人读明细（决策日志 I-8 留档）
 */
public record CoverageGap(String code, String detail) {
}
