package com.agentscopea2a.v2.probe;

import java.util.List;

/**
 * Probe 轮级证据束（1A-5；Agent Fallback 1A-6 的输入载体，一次传递整体消费）。
 *
 * <p>originalRequest = 完整原始请求（Agent Goal 契约 §16：禁只传剩余）；I-8 约束的
 * 是决策日志低基数化，Evidence 是 Agent 过程输入，原文按契约必传。
 */
public record ProbeEvidenceBundle(String probeId,
                                  String requestId,
                                  String originalRequest,
                                  String planOrigin,
                                  /** §17.1 路由层六态。 */
                                  ProbeState probeState,
                                  /** §17.2 证据层聚合七态。 */
                                  EvidenceStatus aggregateStatus,
                                  List<ProbeEvidence> evidences) {

    public ProbeEvidenceBundle {
        evidences = evidences == null ? List.of() : List.copyOf(evidences);
    }
}
