package com.agentscopea2a.v2.probe;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话级 Probe 证据暂存（1A-6；stream 服务缝内 put，EvidenceInjectionHook 在
 * Agent PreCallEvent 读取）。单轮生命周期 + TTL 双保险：put 覆盖旧轮、
 * clear 由挂接层在轮末调用（1A-8），TTL 兜底防泄漏（ISO-10：证据不过轮存活）。
 */
public class ProbeEvidenceStore {

    private static final Logger log = LoggerFactory.getLogger(ProbeEvidenceStore.class);

    /** 兜底 TTL（毫秒）：Agent 轮最长耗时上限之外的安全余量。 */
    static final long DEFAULT_TTL_MS = 10 * 60_000L;

    private record Entry(AgentFallbackContext context, long createdAt) {
        boolean expired(long ttl) {
            return System.currentTimeMillis() - createdAt > ttl;
        }
    }

    private final ConcurrentHashMap<String, Entry> store = new ConcurrentHashMap<>();
    private final long ttlMillis;

    public ProbeEvidenceStore() {
        this(DEFAULT_TTL_MS);
    }

    public ProbeEvidenceStore(long ttlMillis) {
        this.ttlMillis = ttlMillis <= 0 ? DEFAULT_TTL_MS : ttlMillis;
    }

    private static String key(String userId, String conversationId) {
        return userId + ":" + conversationId;
    }

    public void put(String userId, String conversationId, AgentFallbackContext context) {
        if (context == null || conversationId == null || conversationId.isBlank()) {
            return;
        }
        store.put(key(userId, conversationId), new Entry(context, System.currentTimeMillis()));
    }

    /** 非破坏读取（ReAct 多次模型调用都注入）；过期视为无证据。 */
    public AgentFallbackContext peek(String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        Entry entry = store.get(key(userId, conversationId));
        if (entry == null) {
            return null;
        }
        if (entry.expired(ttlMillis)) {
            store.remove(key(userId, conversationId));
            return null;
        }
        return entry.context();
    }

    /** 轮末清理（挂接层 cleanup 调用，1A-8）；fail-open。 */
    public void clear(String userId, String conversationId) {
        if (conversationId == null) {
            return;
        }
        store.remove(key(userId, conversationId));
    }

    public int size() {
        return store.size();
    }
}
