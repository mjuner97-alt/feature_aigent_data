/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.v2.tools;

import com.agentscopea2a.v2.hooks.SkillFixedToolGuardHook;
import com.agentscopea2a.v2.toolrouting.ToolSearchService;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L1 语义检索工具（方案 v3, docs/202612/tool_shortlist语义预路由80-20分层方案.md）：
 * LLM 发起、检索词=指标词+维度词、Java 向量排序直出已注册工具卡。tool_index 的召回加速器，
 * 不是终审——目录外终判权仍在 tool_index unknown-tag 门。
 *
 * <p>护栏：
 * <ol>
 *   <li><b>固定 ID 让位（v3.1）</b>：skill 正文固定 ID 武装时（{@code FIXED_IDS_CTX_KEY}），
 *       skill 正文是权威执行路径——直接返回让位指令，不执行检索、不计 streak
 *       （{@link SkillFixedToolGuardHook} 的 DISCOVERY_TOOLS 亦含本工具名兜底）。</li>
 *   <li><b>发现预算统一</b>：与 tool_index 共用 {@link ToolIndexTool#DISCOVERY_STREAK_KEY}
 *       计数（防 tool_search/tool_index 交替绕过熔断），超限返回同一 stop directive。</li>
 *   <li>embedding 不可用 → 降级指令走 tool_index（字节安全回退）。</li>
 * </ol>
 *
 * <p>开关 {@code harness.a2a.tool-search.enabled}（默认 false）：OFF 时本 bean 不装配、
 * 不注册到任何 agent，行为与现状字节一致。
 */
public class ToolSearchTool {

    private static final Logger log = LoggerFactory.getLogger(ToolSearchTool.class);

    private final ToolSearchService searchService;
    private final boolean enabled;

    public ToolSearchTool(ToolSearchService searchService, boolean enabled) {
        this.searchService = searchService;
        this.enabled = enabled;
    }

    @Tool(name = "tool_search",
            description = "按语义检索已注册可执行工具（SQL/API/Python脚本）。输入检索词=指标名+维度词，"
                    + "如\"缺陷密度 部门 版本\"、\"需求项数量 未闭环\"。语义模糊或不确定目录标签时优先用本工具；"
                    + "返回候选均为已注册启用工具且附全量参数定义，可直接执行。"
                    + "检索无结果 = 目录内无该指标候选：禁止虚构 ID，按返回指令组合计算或走 tool_index 规范标签复核。"
                    + "skill 正文指定的固定 toolId/sqlId/scriptId 不在本工具返回范围。")
    public Object toolSearch(
            RuntimeContext runtimeContext,
            @ToolParam(name = "query", description = "必填：指标名+维度词组成的检索词") String query) {
        if (!enabled) {
            // 开关关闭时本工具不应被注册；防御性返回（不消耗任何预算）。
            return "tool_search 未启用，请走 tool_index 规范标签发现。";
        }
        // 1) 固定 ID 让位（v3.1）：skill 正文已权威指定执行工具 → 不检索、不计数
        if (runtimeContext != null
                && runtimeContext.get(SkillFixedToolGuardHook.FIXED_IDS_CTX_KEY, Object.class) != null) {
            log.info("ToolSearchTool: fixed skill IDs armed, yielding (no search, no streak)");
            return "⚠️ tool_search 已让位：当前请求已加载 Skill 且其正文固定了执行工具，"
                    + "请直接按 skill 正文步骤使用固定 toolId/sqlId/scriptId 执行（参数按正文原样传递）。"
                    + "若固定 ID 执行失败，如实向用户报告失败原因，不要改猜其他 ID。";
        }
        // 2) 发现预算统一：与 tool_index 共用 discoveryStreak（防交替绕过熔断）
        int streak = 1;
        if (runtimeContext != null) {
            Integer current = runtimeContext.get(ToolIndexTool.DISCOVERY_STREAK_KEY, Integer.class);
            streak = (current == null ? 0 : current) + 1;
            runtimeContext.put(ToolIndexTool.DISCOVERY_STREAK_KEY, streak);
        }
        if (streak > ToolIndexTool.MAX_DISCOVERY_STREAK) {
            return "⛔ 已连续 " + streak + " 次发现类调用（tool_search/tool_index）且期间未调用任何执行工具。"
                    + "禁止继续发现查询。\n若此前已获得候选工具，立即选定 toolId 并调用执行器 "
                    + "(router_tool / sql_registry_exec / script_exec)；"
                    + "若用户请求的指标不在目录内，立即停止所有工具调用，"
                    + "直接回复用户：「当前不支持该指标查询，建议业务方补充注册该指标」。\n";
        }
        // 3) 检索
        ToolSearchService.SearchOutcome outcome = searchService.search(query);
        log.info("ToolSearchTool: query='{}' -> {} (streak={})", query, outcome.status(), streak);
        return outcome.text();
    }
}
