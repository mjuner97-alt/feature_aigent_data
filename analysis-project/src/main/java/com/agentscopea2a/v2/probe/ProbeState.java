package com.agentscopea2a.v2.probe;

/** Probe 六态（Doc 2 §17.1 路由层；全部为正常分支，不计入运行时异常率 H7）。 */
public enum ProbeState {
    /** Probe 执行成功且结果完整未截断 → Evidence 交付 Agent。 */
    PROBE_SUCCESS,
    /** 执行成功但结果为空 → Evidence（EMPTY）交付 Agent。 */
    PROBE_EMPTY_RESULT,
    /** 执行失败 → Evidence（FAILED）交付 Agent；不阻断 Agent Fallback（ISO-8）。 */
    PROBE_EXECUTION_FAILED,
    /** 无 eligible Invocation → 跳过 Probe 直接 Agent（PE-1，NG-11）。 */
    PROBE_NO_DIRECT_PLAN,
    /** 目标执行形态不支持 Probe → 跳过 Probe 直接 Agent。 */
    PROBE_UNSUPPORTED,
    /** 超时 → Evidence（TIMEOUT）交付 Agent（E-4）。 */
    PROBE_TIMEOUT
}
