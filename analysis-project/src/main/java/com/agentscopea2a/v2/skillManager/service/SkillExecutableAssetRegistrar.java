/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.entity.SqlRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.mapper.gauss.SqlRegistryMapper;
import com.agentscopea2a.v2.config.SkillStorageProperties;
import com.agentscopea2a.v2.skillManager.entity.SkillFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.agentscopea2a.v2.security.StoragePaths;

/**
 * B1 EXECUTABLE 增量注册管道（前案 §4-B1 + 本方案 P2'）：skill 引用 PYTHON/SQL 文件时，
 * 自动在 script_registry / sql_registry 创建对应资产，使其进入
 * {@code SkillToolReferenceScanner} 的提案视野（enabled=false 提案 → 管理页审核启用 →
 * tool_search 检索池 Tier 1）。
 *
 * <p>ID 规范：{@code skill_<skillName>_<sanitized_file_name>}（扩展名剥离）。
 *
 * <p>纪律：
 * <ul>
 * <li>幂等：同 ID 已注册则跳过（引用幂等 + 注册幂等双保险）；</li>
 * <li>params_schema 提取失败注册为空 schema，由扫描页 MISSING_PARAMS_SCHEMA 问题码提示
 *     （沿用 scan 服务问题码风格）；</li>
 * <li>只写注册表，<b>不写 tool_route_metadata</b>——路由提案由 SkillToolReferenceScanner
 *     统一生成（enabled=false），启用仍走管理页人工审核；</li>
 * <li>注册失败不阻断引用添加（best-effort，日志留痕）。</li>
 * </ul>
 */
@Service
public class SkillExecutableAssetRegistrar {

    private static final Logger log = LoggerFactory.getLogger(SkillExecutableAssetRegistrar.class);

    private final ScriptRegistryMapper scriptRegistryMapper;
    private final SqlRegistryMapper sqlRegistryMapper;
    private final SkillStorageProperties storageProperties;

    public SkillExecutableAssetRegistrar(ScriptRegistryMapper scriptRegistryMapper,
                                         SqlRegistryMapper sqlRegistryMapper,
                                         SkillStorageProperties storageProperties) {
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.sqlRegistryMapper = sqlRegistryMapper;
        this.storageProperties = storageProperties;
    }

    /** 注册结果（管理/日志可读）。 */
    public record Result(String assetId, String status, String detail) {
        static Result skip(String id, String detail) { return new Result(id, "SKIPPED", detail); }
        static Result created(String id, String detail) { return new Result(id, "CREATED", detail); }
        static Result failed(String id, String detail) { return new Result(id, "FAILED", detail); }
    }

    /**
     * 为 skill 引用的 PYTHON/SQL 文件注册资产（幂等）。非 PYTHON/SQL 返回 null（无需注册）。
     * 由 {@code SkillManageService.addFileReference} 在引用落库后调用（best-effort）。
     */
    public Result registerIfExecutable(String skillName, SkillFile file) {
        if (file == null || file.getFileType() == null) {
            return null;
        }
        String assetId = null;
        try {
            assetId = assetId(skillName, file.getFilename());
            switch (file.getFileType()) {
                case "PYTHON" -> {
                    StoragePaths.skillFile(storageProperties.getScriptDir(), file);
                    if (scriptRegistryMapper.selectByScriptId(assetId) != null) {
                        return Result.skip(assetId, "script_registry 已存在");
                    }
                    ScriptRegistryEntry entry = ScriptRegistryEntry.builder()
                            .scriptId(assetId)
                            .name(file.getFilename())
                            .description("B1 EXECUTABLE 注册 (skill=" + skillName + ")")
                            .scriptPath(file.getStoragePath())
                            .paramsSchema("[]") // B1: 提取失败注册空 schema, 扫描页 MISSING_PARAMS_SCHEMA 提示
                            .build();
                    scriptRegistryMapper.insert(entry);
                    log.info("SkillExecutableAssetRegistrar: script registered {} (skill={}, path={})",
                            assetId, skillName, file.getStoragePath());
                    return Result.created(assetId, "script_registry");
                }
                case "SQL" -> {
                    if (sqlRegistryMapper.selectBySqlId(assetId) != null) {
                        return Result.skip(assetId, "sql_registry 已存在");
                    }
                    String template = readFileContent(file);
                    SqlRegistryEntry entry = SqlRegistryEntry.builder()
                            .sqlId(assetId)
                            .name(file.getFilename())
                            .description("B1 EXECUTABLE 注册 (skill=" + skillName + ")")
                            .sqlTemplate(template == null ? "" : template)
                            // 数据主库在服务器 gauss; 参数定义空 schema 同 PYTHON 纪律
                            .datasource("gauss")
                            .paramsSchema("[]")
                            .build();
                    sqlRegistryMapper.insert(entry);
                    log.info("SkillExecutableAssetRegistrar: sql registered {} (skill={}, template={} chars)",
                            assetId, skillName, template == null ? 0 : template.length());
                    return Result.created(assetId, "sql_registry");
                }
                default -> {
                    return null;
                }
            }
        } catch (Exception e) {
            log.warn("SkillExecutableAssetRegistrar: register failed asset={} file={}: {}",
                    assetId, file.getFilename(), e.getMessage());
            return Result.failed(assetId, "资产注册失败");
        }
    }

    static String assetId(String skillName, String filename) {
        String name = skillName == null ? "unnamed" : skillName.trim().toLowerCase();
        String base = filename == null ? "file" : filename;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        String sanitized = (name + "_" + base).replaceAll("[^a-z0-9_]", "_");
        while (sanitized.contains("__")) {
            sanitized = sanitized.replace("__", "_");
        }
        return sanitized;
    }

    private String readFileContent(SkillFile file) {
        Path path = StoragePaths.skillFile(storageProperties.getScriptDir(), file);
        try {
            if (Files.isRegularFile(path)) {
                return Files.readString(path, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            log.debug("SkillExecutableAssetRegistrar: read sql file {} failed: {}",
                    file.getStoragePath(), e.getMessage());
        }
        return null;
    }
}
