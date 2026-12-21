package com.agentscopea2a.v2.iform;

import java.util.Map;

/** /api/iform/execute 请求体（方案 §6.2）。 */
public record IformExecuteRequest(String scriptId, Map<String, Object> params) {
}
