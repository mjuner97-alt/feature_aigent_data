package com.agentscopea2a.v2.probe;

import java.util.Map;

/**
 * 单 Invocation 执行结果（1A-4 执行层；七态 resultStatus 证据化映射归 1A-5 Evidence）。
 */
public record ProbeInvocationResult(String skillName,
                                    String scriptId,
                                    Map<String, Object> params,
                                    /** EXECUTED / EMPTY / FAILED / TIMEOUT / SKIPPED（E-3 预算）。 */
                                    String status,
                                    /** 提取后的 stdout（E-7 截断后）。 */
                                    String stdout,
                                    /** E-7：结果超 maxResultChars 被截断。 */
                                    boolean truncated,
                                    String error) {

    public static final String EXECUTED = "EXECUTED";
    public static final String EMPTY = "EMPTY";
    public static final String FAILED = "FAILED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String SKIPPED = "SKIPPED";

    public boolean hasData() {
        return EXECUTED.equals(status) && stdout != null && !stdout.isBlank();
    }
}
