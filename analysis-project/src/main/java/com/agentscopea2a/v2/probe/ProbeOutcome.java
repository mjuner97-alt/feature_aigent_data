package com.agentscopea2a.v2.probe;

import java.util.List;

/**
 * Probe 轮结果（PB-1 非提交性：Probe Success ≠ Request Success；§17.1 六态 +
 * Partial Coverage 记录）。渲染/持久化通道消费方必须遵守 ISO-10（携带 Probe 域标记过滤）。
 */
public record ProbeOutcome(ProbeState state,
                           List<ProbeInvocationResult> results,
                           /** E-3：eligible Invocation 数超出预算，未执行的以 SKIPPED 记录。 */
                           boolean invocationLimitReached) {

    public ProbeOutcome {
        results = results == null ? List.of() : List.copyOf(results);
    }
}
