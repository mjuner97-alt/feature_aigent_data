package com.agentscopea2a.v2.router;

/** Coverage 四态（Doc 2 §3.3）。 */
public enum CoverageState {
    /** Direct Plan 可确定完整覆盖（仍需满足 §13 全部条件才可 Fast Path）。 */
    COMPLETE,
    /** 存在确定性缺口（可执行 Plan 项存在）→ Probe → Agent。 */
    PARTIAL,
    /** 规则判不了（信号冲突/来源缺失/双分支/残余）→ fail-closed 整体转 Probe/Agent。 */
    UNCERTAIN,
    /** 请求需要的执行形态 Direct Runtime 不支持（无可执行 Plan 项）→ 直接 Agent。 */
    UNSUPPORTED
}
