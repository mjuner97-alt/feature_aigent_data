package com.agentscopea2a.v2.probe;

/**
 * Probe 预算边界（Doc 2 §14.1 E-3~E-7；§33 1A-4 交付物：配置源声明不硬编码，
 * 默认保守值 D-4）。compact constructor 兜底钳制：配置误填非正值时回落保守默认，
 * 预算永不失效（Exit：预算强制生效）。
 *
 * <p>E-3/E-6 Invocation/ToolCall 数量上限（直执轮一 Plan 一次 script_exec，同一预算）；
 * E-4 执行时间限制（Probe 外层超时，脚本内层 timeout_seconds 之外的第二道有界）；
 * E-5/E-7 数据量/Result Size 限制（超出按 TRUNCATED 处理并落截断标记）。
 */
public record ProbeBudget(int maxInvocations, long timeoutMillis, int maxResultChars) {

    /** D-4 保守默认：至多 2 次 Invocation / 60s / 100K 字符。 */
    public static final ProbeBudget DEFAULT =
            new ProbeBudget(2, 60_000L, 100_000);

    public ProbeBudget {
        if (maxInvocations < 1) {
            maxInvocations = 2;
        }
        if (timeoutMillis <= 0) {
            timeoutMillis = 60_000L;
        }
        if (maxResultChars < 1) {
            maxResultChars = 100_000;
        }
    }
}
