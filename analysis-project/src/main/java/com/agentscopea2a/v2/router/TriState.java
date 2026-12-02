package com.agentscopea2a.v2.router;

/** F-2 十项准入检查单的三态结果（CF-1）；UNRESOLVED 按 FAIL 处理（CF-4 fail-closed）。 */
public enum TriState {
    PASS,
    FAIL,
    UNRESOLVED
}
