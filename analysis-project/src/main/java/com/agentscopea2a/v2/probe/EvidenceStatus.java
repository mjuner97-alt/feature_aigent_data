package com.agentscopea2a.v2.probe;

/**
 * Evidence resultStatus 七态（Doc 2 §17.2/§18 EC-2 证据层；区别于 §17.1 Probe 六态路由层）。
 */
public enum EvidenceStatus {
    SUCCESS,
    /** 部分 Invocation 成功部分未成（轮级聚合态）。 */
    PARTIAL,
    EMPTY,
    FAILED,
    TIMEOUT,
    /** E-3 预算外未执行的 Invocation。 */
    SKIPPED,
    /** E-7 结果超 maxResultChars 被截断（数据仍在，有界）。 */
    TRUNCATED
}
