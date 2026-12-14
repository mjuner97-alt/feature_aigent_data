package com.agentscopea2a.v2.tools;

import com.agentscopea2a.v2.hooks.SkillFixedToolGuardHook;
import com.agentscopea2a.v2.toolrouting.ToolSearchService;
import io.agentscope.core.agent.RuntimeContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ToolSearchTool 护栏单测（方案 v3 §3.4 固定 ID 让位 + 发现预算统一）。
 */
class ToolSearchToolTest {

    @Test
    void fixedSkillIdsYieldWithoutSearchingOrCountingStreak() {
        ToolSearchService service = mock(ToolSearchService.class);
        ToolSearchTool tool = new ToolSearchTool(service, true);
        RuntimeContext ctx = RuntimeContext.empty();
        ctx.put(SkillFixedToolGuardHook.FIXED_IDS_CTX_KEY, new Object());

        Object result = tool.toolSearch(ctx, "缺陷密度");

        assertTrue(String.valueOf(result).contains("已让位"), "固定 ID 武装时返回让位指令");
        verify(service, never()).search(anyString());
        assertNull(ctx.get(ToolIndexTool.DISCOVERY_STREAK_KEY, Integer.class),
                "让位不消耗 discoveryStreak");
    }

    @Test
    void searchCountsTowardSharedDiscoveryStreak() {
        ToolSearchService service = mock(ToolSearchService.class);
        when(service.search(anyString())).thenReturn(
                new ToolSearchService.SearchOutcome(ToolSearchService.Status.HIT, "卡片", 1));
        ToolSearchTool tool = new ToolSearchTool(service, true);
        RuntimeContext ctx = RuntimeContext.empty();

        tool.toolSearch(ctx, "缺陷密度");
        Integer streak = ctx.get(ToolIndexTool.DISCOVERY_STREAK_KEY, Integer.class);
        assertEquals(1, streak);

        // 模拟此前已两次发现调用（与 tool_index 共用同一 key）
        ctx.put(ToolIndexTool.DISCOVERY_STREAK_KEY, ToolIndexTool.MAX_DISCOVERY_STREAK);
        Object result = tool.toolSearch(ctx, "人均");
        assertTrue(String.valueOf(result).contains("禁止继续发现查询"),
                "超过 MAX_DISCOVERY_STREAK 返回 stop directive");
    }

    @Test
    void disabledToolReturnsDefensiveNotice() {
        ToolSearchService service = mock(ToolSearchService.class);
        ToolSearchTool tool = new ToolSearchTool(service, false);
        Object result = tool.toolSearch(RuntimeContext.empty(), "缺陷密度");
        assertNotEquals(null, result);
        assertTrue(String.valueOf(result).contains("未启用"));
        verify(service, never()).search(anyString());
    }

    @Test
    void hitDelegatesToServiceOutcomeText() {
        ToolSearchService service = mock(ToolSearchService.class);
        when(service.search("需求项数量")).thenReturn(
                new ToolSearchService.SearchOutcome(ToolSearchService.Status.HIT, "1. script_exec(...)", 1));
        ToolSearchTool tool = new ToolSearchTool(service, true);
        Object result = tool.toolSearch(RuntimeContext.empty(), "需求项数量");
        assertEquals("1. script_exec(...)", result);
    }
}
