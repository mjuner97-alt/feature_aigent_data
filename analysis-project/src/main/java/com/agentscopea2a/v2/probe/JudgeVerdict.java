package com.agentscopea2a.v2.probe;

/**
 * Probe 满足度判定裁决（docs/202612/残留门Probe满足度判定终局化方案.md §4.3）。
 *
 * <p>SATISFIED = 终局（J-1 判定终局化，唯一捷径）；PARTIAL = 落 Agent 仅补缺口；
 * UNSURE = fail-closed 回现状（含判定器自身失败）。
 */
public enum JudgeVerdict {
    SATISFIED,
    PARTIAL,
    UNSURE
}
