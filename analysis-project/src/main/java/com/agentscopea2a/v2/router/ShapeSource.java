package com.agentscopea2a.v2.router;

/** 维度/指标信号来源标签（Doc 2 §33 1A-1；PL-4~PL-6 仲裁输入）。 */
public enum ShapeSource {
    /** 原始请求文本命中（selection 层级轨 matchedTerms 口径）。 */
    REQUEST_TEXT,
    /** 当轮 Explicit Extraction 结果（PL-4 主维度信号源）。 */
    EXTRACTION,
    /** Direct Plan / Invocation 参数（PL-7 ③：仅作覆盖证据）。 */
    PLAN,
    /** DimensionState 指代通道（PL-7 ④：仅作指代填值；仅在请求出现指代信号时产生）。 */
    STATE
}
