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

import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.mapper.gauss.SqlRegistryMapper;
import com.agentscopea2a.v2.skills.SkillRoutingMetadata;
import com.agentscopea2a.v2.skills.SkillRoutingMetadataRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * skill 引用 → 检索池来源打标扫描器（方案 v3.1, docs/202612/tool_shortlist语义预路由80-20分层方案.md
 * §3.2 "source 自动补全"，同时落实前案 B2 的注册→路由元数据自动提案闭环）。
 *
 * <p>引用来源（确定性，零人工打标）：
 * <ol>
 * <li>结构化：{@code SkillRoutingMetadata.scriptId}（skill 直连执行轨绑定）——最强信号；</li>
 * <li>正则兜底：workspace 下 skills/{name}/SKILL.md 与 skills-user/{name}/SKILL.md 正文中
 *     {@code scriptId=xxx} / {@code sqlId=xxx} 字面引用（防结构化字段漏记）。</li>
 * </ol>
 *
 * <p>推导规则（幂等 upsert）：
 * <ul>
 * <li>被引用 + 有 tool_route_metadata 行 + source 为空 → 打 {@code 'skill_file_scan'}；</li>
 * <li>被引用 + 无行 + 注册表（script_registry/sql_registry）里有对象 → 生成
 *     <b>enabled=false 提案行</b>（topicTags←skill.topicTags/domainTags，metricTags←keywords
 *     前 N，对齐 B2"绝无自动 enabled=true"），source='skill_file_scan'——管理员在扫描页
 *     逐条审核启用后进检索池 Tier 1；skill 无可用标签 → 跳过并记 MISSING_TAGS（B2 纪律）；</li>
 * <li>已存在 source='manual' 行 → 不改写（人工意图 &gt; 扫描推导）；</li>
 * <li><b>引用解除自动回收</b>：source='skill_file_scan' 的启用行不再被任何 active skill 引用
 *     → 自动 enabled=false 退出检索池、回归隐藏 ID 契约（防幽灵工具）；manual 行不受影响。</li>
 * </ul>
 *
 * <p>source 推导 ≠ 自动启用：enabled 始终由管理页人工控制。
 *
 * <p>触发时机：启动后台扫一次（延迟数秒等 DB 就绪）+ TTL 兜底循环（间隔可配，
 * {@code harness.a2a.tool-search.skill-ref-scan-interval-ms}，默认 10 分钟，≤0 关闭）+
 * 管理端点手动触发（POST /api/tool-routing/scan-skill-refs）。
 */
public class SkillToolReferenceScanner {

    private static final Logger log = LoggerFactory.getLogger(SkillToolReferenceScanner.class);

    static final Pattern SCRIPT_ID_REF =
            Pattern.compile("scriptId\\s*=\\s*[\"']?([A-Za-z0-9_\\-\\u4e00-\\u9fa5]+)");
    static final Pattern SQL_ID_REF =
            Pattern.compile("sqlId\\s*=\\s*[\"']?([A-Za-z0-9_\\-\\u4e00-\\u9fa5]+)");

    static final String SOURCE_SKILL_SCAN = "skill_file_scan";
    static final String SOURCE_MANUAL = "manual";
    static final int PROPOSAL_METRIC_TAGS_MAX = 3;

    private final SkillRoutingMetadataRepository skillRoutingMetadataRepository;
    private final ToolRoutingMetadataRepository routingMetadataRepository;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final SqlRegistryMapper sqlRegistryMapper;
    private final Path workspaceDir;
    private final long scanIntervalMillis;
    private volatile boolean started;

    public SkillToolReferenceScanner(SkillRoutingMetadataRepository skillRoutingMetadataRepository,
                                     ToolRoutingMetadataRepository routingMetadataRepository,
                                     ScriptRegistryMapper scriptRegistryMapper,
                                     SqlRegistryMapper sqlRegistryMapper,
                                     Path workspaceDir,
                                     long scanIntervalMillis) {
        this.skillRoutingMetadataRepository = skillRoutingMetadataRepository;
        this.routingMetadataRepository = routingMetadataRepository;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.sqlRegistryMapper = sqlRegistryMapper;
        this.workspaceDir = workspaceDir;
        this.scanIntervalMillis = scanIntervalMillis;
    }

    @PostConstruct
    void start() {
        if (started) {
            return;
        }
        started = true;
        Thread t = new Thread(this::loop, "skill-tool-reference-scanner");
        t.setDaemon(true);
        t.start();
    }

    private void loop() {
        try {
            Thread.sleep(8_000); // 等 DB 连接池/仓库就绪
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        do {
            try {
                scanOnce();
            } catch (Exception e) {
                log.warn("SkillToolReferenceScanner: scan failed (will retry next interval): {}", e.getMessage());
            }
            if (scanIntervalMillis <= 0) {
                return;
            }
            try {
                Thread.sleep(scanIntervalMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        } while (true);
    }

    /** 扫描摘要（管理端点返回用）。 */
    public record ScanSummary(int referencedSkills, int stamped, int proposalsCreated,
                              int proposalsSkippedMissingTags, int recycled) {
        @Override
        public String toString() {
            return "referencedSkills=" + referencedSkills + ", stamped=" + stamped
                    + ", proposalsCreated=" + proposalsCreated
                    + ", proposalsSkippedMissingTags=" + proposalsSkippedMissingTags
                    + ", recycled=" + recycled;
        }
    }

    /**
     * 执行一次扫描（幂等）。返回摘要。
     */
    public synchronized ScanSummary scanOnce() {
        // 1. 收集引用：结构化 scriptId + workspace 正文正则兜底
        Map<String, SkillRoutingMetadata> referencedBy = new LinkedHashMap<>();
        for (SkillRoutingMetadata skill : skillRoutingMetadataRepository.findActive()) {
            if (skill == null || skill.skillName() == null) {
                continue;
            }
            if (skill.scriptId() != null && !skill.scriptId().isBlank()) {
                referencedBy.putIfAbsent(skill.scriptId().trim(), skill);
            }
        }
        for (Map.Entry<String, String> e : workspaceSkillBodies().entrySet()) {
            SkillRoutingMetadata pseudo = pseudoSkill(e.getKey());
            for (String id : extractReferencedIds(e.getValue())) {
                referencedBy.putIfAbsent(id, pseudo);
            }
        }

        // 2. 装配动作
        int stamped = 0;
        int proposals = 0;
        int missingTags = 0;
        List<ToolRoutingMetadata> all = routingMetadataRepository.findAll();
        Map<String, List<ToolRoutingMetadata>> rowsByToolId = new LinkedHashMap<>();
        for (ToolRoutingMetadata row : all) {
            rowsByToolId.computeIfAbsent(row.toolId(), k -> new ArrayList<>()).add(row);
        }

        for (Map.Entry<String, SkillRoutingMetadata> ref : referencedBy.entrySet()) {
            String toolId = ref.getKey();
            SkillRoutingMetadata skill = ref.getValue();
            List<ToolRoutingMetadata> rows = rowsByToolId.getOrDefault(toolId, List.of());
            if (rows.isEmpty()) {
                // 无行：查注册表，生成 enabled=false 提案（B2 闭环）
                String description = registryDescription(toolId);
                if (description == null) {
                    continue; // 连注册表都没有 → 不是可注册资产，跳过（可能只是正文提及的未注册脚本）
                }
                List<String> topics = skill.topicTags() == null || skill.topicTags().isEmpty()
                        ? skill.domainTags() : skill.topicTags();
                List<String> metrics = skill.keywords() == null ? List.of()
                        : skill.keywords().stream().limit(PROPOSAL_METRIC_TAGS_MAX).toList();
                if (topics == null || topics.isEmpty() || metrics == null || metrics.isEmpty()) {
                    missingTags++;
                    log.info("SkillToolReferenceScanner: {} referenced by skill '{}' but MISSING_TAGS, proposal skipped",
                            toolId, skill.skillName());
                    continue;
                }
                ToolRoutingMetadata proposal = new ToolRoutingMetadata(toolId, registryType(toolId),
                        description + " [skill 引用提案 by " + skill.skillName() + "]",
                        topics, metrics, List.of(), 0, false, LocalDateTime.now(), null, SOURCE_SKILL_SCAN);
                if (routingMetadataRepository.upsert(proposal)) {
                    proposals++;
                    log.info("SkillToolReferenceScanner: proposal created (enabled=false) for {} from skill '{}'",
                            toolId, skill.skillName());
                }
                continue;
            }
            for (ToolRoutingMetadata row : rows) {
                if (SOURCE_MANUAL.equals(row.source())) {
                    continue; // 人工意图 > 扫描推导
                }
                if (row.source() == null) {
                    ToolRoutingMetadata stampedRow = new ToolRoutingMetadata(row.toolId(), row.toolType(),
                            row.description(), row.topicTags(), row.metricTags(), row.dimensionTags(),
                            row.priority(), row.enabled(), row.updatedAt(), row.metricCaliber(), SOURCE_SKILL_SCAN);
                    if (routingMetadataRepository.upsert(stampedRow)) {
                        stamped++;
                    }
                }
            }
        }

        // 3. 引用解除自动回收：source='skill_file_scan' 且 enabled=true 且不再被引用 → 停用
        int recycled = 0;
        for (ToolRoutingMetadata row : all) {
            if (SOURCE_SKILL_SCAN.equals(row.source()) && row.enabled() && !referencedBy.containsKey(row.toolId())) {
                ToolRoutingMetadata disabled = new ToolRoutingMetadata(row.toolId(), row.toolType(),
                        row.description(), row.topicTags(), row.metricTags(), row.dimensionTags(),
                        row.priority(), false, row.updatedAt(), row.metricCaliber(), row.source());
                if (routingMetadataRepository.upsert(disabled)) {
                    recycled++;
                    log.info("SkillToolReferenceScanner: recycled {} (skill reference removed) -> enabled=false",
                            row.toolId());
                }
            }
        }

        ScanSummary summary = new ScanSummary(referencedBy.size(), stamped, proposals, missingTags, recycled);
        log.info("SkillToolReferenceScanner: scan done [{}]", summary);
        return summary;
    }

    /** workspace 下 skills/ 与 skills-user/ 各 SKILL.md 的正文（fail-open：IO 失败返回空表）。 */
    private Map<String, String> workspaceSkillBodies() {
        Map<String, String> bodies = new LinkedHashMap<>();
        if (workspaceDir == null || !Files.isDirectory(workspaceDir)) {
            return bodies;
        }
        for (String sub : new String[] {"skills", "skills-user"}) {
            Path dir = workspaceDir.resolve(sub);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> entries = Files.list(dir)) {
                entries.filter(Files::isDirectory).forEach(skillDir -> {
                    Path md = skillDir.resolve("SKILL.md");
                    if (Files.isRegularFile(md)) {
                        try {
                            bodies.putIfAbsent(skillDir.getFileName().toString(),
                                    Files.readString(md, StandardCharsets.UTF_8));
                        } catch (IOException e) {
                            log.debug("SkillToolReferenceScanner: read {} failed: {}", md, e.getMessage());
                        }
                    }
                });
            } catch (IOException e) {
                log.debug("SkillToolReferenceScanner: list {} failed: {}", dir, e.getMessage());
            }
        }
        return bodies;
    }

    static Set<String> extractReferencedIds(String body) {
        Set<String> ids = new LinkedHashSet<>();
        if (body == null || body.isEmpty()) {
            return ids;
        }
        Matcher m = SCRIPT_ID_REF.matcher(body);
        while (m.find()) {
            ids.add(m.group(1));
        }
        m = SQL_ID_REF.matcher(body);
        while (m.find()) {
            ids.add(m.group(1));
        }
        return ids;
    }

    /** 正文引用无 skill 元数据 → 伪 skill（无标签，提案会因 MISSING_TAGS 跳过，仅参与打标/回收判定）。 */
    private static SkillRoutingMetadata pseudoSkill(String name) {
        return new SkillRoutingMetadata(name, "", List.of(), List.of(), List.of(), "", true, LocalDateTime.now());
    }

    private String registryDescription(String toolId) {
        try {
            if (scriptRegistryMapper != null) {
                var entry = scriptRegistryMapper.selectByScriptId(toolId);
                if (entry != null) {
                    return entry.getDescription() == null || entry.getDescription().isBlank()
                            ? entry.getName() : entry.getDescription();
                }
            }
        } catch (Exception ignored) {
            // registry unavailable
        }
        try {
            if (sqlRegistryMapper != null) {
                var entry = sqlRegistryMapper.selectBySqlId(toolId);
                if (entry != null) {
                    return entry.getDescription() == null || entry.getDescription().isBlank()
                            ? entry.getName() : entry.getDescription();
                }
            }
        } catch (Exception ignored) {
            // registry unavailable
        }
        return null;
    }

    private ToolRoutingToolType registryType(String toolId) {
        try {
            if (scriptRegistryMapper != null && scriptRegistryMapper.selectByScriptId(toolId) != null) {
                return ToolRoutingToolType.SCRIPT;
            }
        } catch (Exception ignored) {
            // fall through
        }
        return ToolRoutingToolType.SQL;
    }
}
