package com.agentscopea2a.v2.probe;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * ProbeEvidence 单 Invocation 证据（Doc 2 §18 1A-5；EC-1 按代码现实裁剪）。
 *
 * <p>16 概念字段裁剪对照：requestId/originalRequest/planOrigin 上提至轮级
 * {@link ProbeEvidenceBundle}（免逐条重复）；skillId→skillName、invocationId→
 * invocationIndex（同轮序号）；objectiveCoverage→objectiveMetrics（该 Invocation
 * 覆盖的指标词 = plan.extraction.metrics，§8.1 同源数据）；timeoutStatus/truncatedStatus
 * → resultStatus(TRUNCATED/TIMEOUT)+truncated 布尔；structuredResult→resultSummary
 * （stdout 已按 E-7 预算截断，单一有界载体）。
 *
 * <p>EC-3 只读：record 不可变，Agent 与 Router 均不得修改。
 * EC-4/ISO-10：probeDomain 域标记由 compact constructor 强制 true——任何持久化/
 * 展示通道消费 Evidence 时必须核对标记过滤（NG-28），不存在未标记 Evidence。
 */
public record ProbeEvidence(String probeId,
                            String skillName,
                            String scriptId,
                            int invocationIndex,
                            Map<String, Object> invocationParameters,
                            List<String> objectiveMetrics,
                            EvidenceStatus resultStatus,
                            String resultSummary,
                            boolean truncated,
                            String executionError,
                            Instant evidenceTimestamp,
                            boolean probeDomain) {

    public ProbeEvidence {
        // EC-4/ISO-10：域标记不可丢失、不可伪造——无条件强制 true
        probeDomain = true;
        invocationParameters = invocationParameters == null
                ? Map.of() : Map.copyOf(invocationParameters);
        objectiveMetrics = objectiveMetrics == null ? List.of() : List.copyOf(objectiveMetrics);
        evidenceTimestamp = evidenceTimestamp == null ? Instant.now() : evidenceTimestamp;
    }
}
