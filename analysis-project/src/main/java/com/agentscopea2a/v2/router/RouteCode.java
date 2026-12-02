package com.agentscopea2a.v2.router;

/** §10 路由终态：Fast 原路径零开销照跑 / Probe 实弹一次后让位 Agent / Agent 完整兜底。 */
public enum RouteCode {
    /** 既有 Direct 执行原路径（F-1 契约：路由层零行为改动）。 */
    DIRECT_FAST_PATH,
    /** 至多一次实弹 Probe + PR-1 渲染，失败/不足则让位 Agent（携带 Evidence）。 */
    PROBE_THEN_AGENT,
    /** Coverage=UNSUPPORTED / 无可执行 Plan / P0 异常且无 Probe 可用。 */
    AGENT_FALLBACK
}
