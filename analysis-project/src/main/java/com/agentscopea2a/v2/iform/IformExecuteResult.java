package com.agentscopea2a.v2.iform;

/**
 * /api/iform/execute 返回体：runId 供前端订阅既有
 * /api/script-registry/debug/{runId}/events SSE（方案 §6.2，复用脚本调试通道）。
 */
public record IformExecuteResult(String runId, String scriptId, String status) {
}
