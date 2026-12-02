package com.agentscopea2a.v2.probe;

/**
 * Probe 域标记（Doc 2 §16 WP-4）：执行入口打 probe=true 域标记贯穿整条链路；
 * 台账写点入口统一查标记执行 SKIP/ISOLATE/KEEP 行为，禁止逐点散写 if-probe。
 *
 * <p>标记必须成对 enter/exit（try/finally），泄漏检查见 DirectProbeExecutorTest
 * （WP-4 卫生断言：probe 结束后标记必须复位）。
 */
public final class ProbeDomainMarkers {

    private static final ThreadLocal<Boolean> PROBE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private ProbeDomainMarkers() {
    }

    public static void enter() {
        PROBE.set(Boolean.TRUE);
    }

    public static void exit() {
        PROBE.set(Boolean.FALSE);
    }

    public static boolean isActive() {
        return Boolean.TRUE.equals(PROBE.get());
    }
}
