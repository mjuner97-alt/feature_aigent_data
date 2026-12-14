/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.v2.toolrouting;

import com.agentscopea2a.v2.skills.EmbeddingClient;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * tool_search 专用向量缓存（方案 v3.1，docs/202612/tool_shortlist语义预路由80-20分层方案.md §3.1）。
 *
 * <p>与 {@link com.agentscopea2a.v2.governance.GovernanceEmbeddingCache} 的关系——
 * <b>物理隔离，互不读写</b>：治理检测（Skill-Tool/Tool-Tool 重叠）用的是纯 description
 * 向量；本缓存的 embed 源是 <b>description + topicTags + metricTags 拼接文本</b>（描述质量
 * 参差时，标签文本显著提升"问题 vs 工具"的 cosine 区分度）。两者键都内容寻址，互不干扰；
 * 独立成类的真正理由是预热文本不同（需独立预热循环）+ embed 文本版本独立演进，而非
 * "防污染"。
 *
 * <p>工程纪律沿用 governance 缓存：
 * <ul>
 * <li>键 = (entityId, sha256(拼接文本)) —— 描述/标签变更即新键, 天然免失效; 旧键残留无害,
 *     4096 条上限整体清空兜底。</li>
 * <li>启动后台异步预热 {@code findEnabled()} 全量, 不阻塞启动; 未完成期间 {@link #warm()}
 *     为 false, 调用方降级走 tool_index。</li>
 * <li>单条 embed 失败进负缓存 (TTL 内降级不重试); 不同实体连续失败 3 次熔断 5min。</li>
 * <li>无 embedding provider 时 {@link #semanticAvailable()} 为 false, tool_search 整体降级。</li>
 * </ul>
 *
 * <p>检索词向量走 {@link #queryVector(String, int)}：与工具向量共用同一 breaker/负缓存，
 * 但按拍板 #2 用专用短超时（默认 2000ms）——请求同步路径防端点挂起卡 30s。
 */
public class ToolSearchEmbeddingCache {

    private static final Logger log = LoggerFactory.getLogger(ToolSearchEmbeddingCache.class);

    private static final int MAX_ENTRIES = 4096;
    private static final long FAILURE_TTL_MS = 300_000;
    private static final int OUTAGE_FAILURE_THRESHOLD = 3;
    /** 检索路径默认短超时（拍板 #2）。 */
    private static final int QUERY_TIMEOUT_MS = 2_000;

    private final EmbeddingClient embeddingClient;
    private final ToolRoutingMetadataRepository metadataRepository;
    private final ConcurrentHashMap<String, float[]> vectors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> failures = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long semanticOutageUntil;
    private volatile boolean warm;

    public ToolSearchEmbeddingCache(EmbeddingClient embeddingClient,
                                    ToolRoutingMetadataRepository metadataRepository) {
        this.embeddingClient = embeddingClient;
        this.metadataRepository = metadataRepository;
    }

    @PostConstruct
    void startWarmup() {
        if (embeddingClient == null) {
            warm = true;
            return;
        }
        Thread t = new Thread(this::warmup, "tool-search-embedding-warmup");
        t.setDaemon(true);
        t.start();
    }

    /** 语义信号当前是否可用（provider 已装配且不在熔断窗口）。 */
    public boolean semanticAvailable() {
        return embeddingClient != null && System.currentTimeMillis() >= semanticOutageUntil;
    }

    /** 预热是否完成。无 provider 视为完成（调用方本就不走语义路径）。 */
    public boolean warm() {
        return warm;
    }

    /** 工具卡向量源文本：description + topicTags + metricTags 拼接（v3.1 增厚）。 */
    static String embedText(ToolRoutingMetadata meta) {
        StringBuilder sb = new StringBuilder(meta.description() == null ? "" : meta.description());
        if (!meta.topicTags().isEmpty()) {
            sb.append(" 主题:").append(String.join(",", meta.topicTags()));
        }
        if (!meta.metricTags().isEmpty()) {
            sb.append(" 指标:").append(String.join(",", meta.metricTags()));
        }
        return sb.toString();
    }

    /**
     * 取工具向量（预热未命中时同步 embed 一次——TTL 快照刷新后的新工具走这里, 一次性成本）。
     * 任何失败返回 null, 调用方按降级处理。
     */
    public float[] toolVector(ToolRoutingMetadata meta) {
        if (embeddingClient == null) {
            return null;
        }
        String text = embedText(meta);
        if (text.isBlank()) {
            return null;
        }
        return embedCached("tool|" + meta.toolId() + "|" + meta.toolType().name(), text, 30_000);
    }

    /**
     * 检索词向量：短超时（请求同步路径，拍板 #2）。键按内容寻址（"query|sha256"），
     * run 内同词复用；失败进负缓存 + 共享熔断。
     */
    public float[] queryVector(String normalizedQuery) {
        if (embeddingClient == null) {
            return null;
        }
        if (normalizedQuery == null || normalizedQuery.isBlank()) {
            return null;
        }
        return embedCached("query", normalizedQuery, QUERY_TIMEOUT_MS);
    }

    private float[] embedCached(String entityId, String text, int timeoutMillis) {
        if (System.currentTimeMillis() < semanticOutageUntil) {
            return null;
        }
        String key = entityId + "|" + sha256(text);
        float[] cached = vectors.get(key);
        if (cached != null) {
            return cached;
        }
        Long failedAt = failures.get(key);
        long now = System.currentTimeMillis();
        if (failedAt != null && now - failedAt < FAILURE_TTL_MS) {
            return null;
        }
        float[] vector = embeddingClient.embed(text, timeoutMillis);
        if (vector == null) {
            failures.put(key, now);
            if (consecutiveFailures.incrementAndGet() >= OUTAGE_FAILURE_THRESHOLD) {
                semanticOutageUntil = now + FAILURE_TTL_MS;
                consecutiveFailures.set(0);
                log.warn("ToolSearchEmbeddingCache endpoint outage: degraded to tool_index discovery for {}ms",
                        FAILURE_TTL_MS);
            }
            return null;
        }
        consecutiveFailures.set(0);
        semanticOutageUntil = 0;
        failures.remove(key);
        if (vectors.size() >= MAX_ENTRIES) {
            vectors.clear();
        }
        vectors.put(key, vector);
        return vector;
    }

    /** 包内可见：单测同步预热（生产走 @PostConstruct 后台线程）。 */
    void warmup() {
        int attempted = 0;
        int succeeded = 0;
        try {
            if (metadataRepository != null) {
                List<ToolRoutingMetadata> enabled = metadataRepository.findEnabled();
                for (ToolRoutingMetadata meta : enabled) {
                    attempted++;
                    if (toolVector(meta) != null) {
                        succeeded++;
                    }
                }
            }
            log.info("ToolSearchEmbeddingCache warmup done: {}/{} embedded", succeeded, attempted);
        } catch (Exception e) {
            log.warn("ToolSearchEmbeddingCache warmup failed: {}", e.getMessage());
        } finally {
            if (attempted > 0 && succeeded == 0 && semanticOutageUntil == 0) {
                semanticOutageUntil = System.currentTimeMillis() + FAILURE_TTL_MS;
                log.warn("ToolSearchEmbeddingCache warmup got 0/{}, circuit-break for {}ms",
                        attempted, FAILURE_TTL_MS);
            }
            warm = true;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
