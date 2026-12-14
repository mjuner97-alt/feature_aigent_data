package com.agentscopea2a.v2.toolrouting;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.mapper.gauss.SqlRegistryMapper;
import com.agentscopea2a.v2.skills.SkillRoutingMetadata;
import com.agentscopea2a.v2.skills.SkillRoutingMetadataRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SkillToolReferenceScanner 单测（P1'，方案 §3.2 v3.1 + 前案 B2 提案闭环）：
 * source 打标 / manual 不改写 / enabled=false 提案 / MISSING_TAGS 跳过 / 引用解除回收 / 正则兜底。
 */
class SkillToolReferenceScannerTest {

    private final SkillRoutingMetadataRepository skillRepo = mock(SkillRoutingMetadataRepository.class);
    private final ToolRoutingMetadataRepository routingRepo = mock(ToolRoutingMetadataRepository.class);
    private final ScriptRegistryMapper scriptMapper = mock(ScriptRegistryMapper.class);
    private final SqlRegistryMapper sqlMapper = mock(SqlRegistryMapper.class);
    /** 捕获 upsert 写入的最新行（upsert 语义：同键覆盖）。 */
    private final Map<String, ToolRoutingMetadata> written = new ConcurrentHashMap<>();

    private SkillToolReferenceScanner scanner(Path workspaceDir) {
        SkillToolReferenceScanner scanner = new SkillToolReferenceScanner(skillRepo, routingRepo,
                scriptMapper, sqlMapper, workspaceDir, 0);
        when(routingRepo.upsert(any(ToolRoutingMetadata.class))).thenAnswer(inv -> {
            ToolRoutingMetadata m = inv.getArgument(0);
            written.put(m.toolId() + "|" + m.toolType().name(), m);
            return true;
        });
        return scanner;
    }

    private static SkillRoutingMetadata skill(String name, String scriptId,
                                              List<String> topics, List<String> domainTags, List<String> keywords) {
        return skillFull(name, scriptId, topics, domainTags, keywords);
    }

    private static SkillRoutingMetadata skillFull(String name, String scriptId,
                                                  List<String> topics, List<String> domainTags, List<String> keywords) {
        return new SkillRoutingMetadata(name, "s", keywords, domainTags, topics, "", true,
                LocalDateTime.now(), List.of(), List.of(), List.of(), scriptId, null);
    }

    private static ToolRoutingMetadata row(String toolId, boolean enabled, String source) {
        return new ToolRoutingMetadata(toolId, ToolRoutingToolType.SCRIPT, "desc",
                List.of("主题"), List.of("指标"), List.of(), 0, enabled, LocalDateTime.now(), null, source);
    }

    @Test
    void referencedScriptWithoutRowCreatesDisabledProposalWithSkillTags() {
        when(skillRepo.findActive()).thenReturn(List.of(
                skillFull("wenshu", "wenshu_weibihuan_free_query",
                        List.of("未闭环"), List.of(), List.of("未闭环问题", "需求项", "部门", "版本"))));
        when(routingRepo.findAll()).thenReturn(List.of());
        when(scriptMapper.selectByScriptId("wenshu_weibihuan_free_query"))
                .thenReturn(ScriptRegistryEntry.builder()
                        .scriptId("wenshu_weibihuan_free_query").name("未闭环统计").description("未闭环自由维度统计").build());

        SkillToolReferenceScanner.ScanSummary summary = scanner(null).scanOnce();

        assertEquals(1, summary.proposalsCreated());
        ToolRoutingMetadata saved = written.get("wenshu_weibihuan_free_query|SCRIPT");
        assertEquals(false, saved.enabled(), "提案绝不自动 enabled=true（B2 纪律）");
        assertEquals("skill_file_scan", saved.source());
        assertEquals(List.of("未闭环"), saved.topicTags());
        assertEquals(List.of("未闭环问题", "需求项", "部门"), saved.metricTags(), "keywords 前 3");
        assertTrue(saved.description().contains("skill 引用提案"));
        assertEquals(0, summary.proposalsSkippedMissingTags());
    }

    @Test
    void referencedScriptWithoutTagsSkipsProposalAsMissingTags() {
        when(skillRepo.findActive()).thenReturn(List.of(
                skillFull("baretail", "bare_tool", List.of(), List.of(), List.of())));
        when(routingRepo.findAll()).thenReturn(List.of());
        when(scriptMapper.selectByScriptId("bare_tool"))
                .thenReturn(ScriptRegistryEntry.builder().scriptId("bare_tool").name("n").description("d").build());

        SkillToolReferenceScanner.ScanSummary summary = scanner(null).scanOnce();

        assertEquals(0, summary.proposalsCreated());
        assertEquals(1, summary.proposalsSkippedMissingTags(), "MISSING_TAGS 禁止进提案（B2）");
        assertTrue(written.isEmpty());
    }

    @Test
    void referencedRowWithNullSourceGetsStampedManualRowUntouched() {
        when(skillRepo.findActive()).thenReturn(List.of(skill("s1", "tool_a", List.of(), List.of(), List.of())));
        when(routingRepo.findAll()).thenReturn(List.of(
                row("tool_a", true, null),       // 应打标
                row("tool_b", true, "manual"))); // manual 不改写，且 tool_b 未被引用也不回收
        when(scriptMapper.selectByScriptId("tool_a"))
                .thenReturn(ScriptRegistryEntry.builder().scriptId("tool_a").name("n").description("d").build());

        SkillToolReferenceScanner.ScanSummary summary = scanner(null).scanOnce();

        assertEquals(1, summary.stamped());
        assertEquals("skill_file_scan", written.get("tool_a|SCRIPT").source());
        assertTrue(written.get("tool_a|SCRIPT").enabled());
        assertFalse(written.containsKey("tool_b|SCRIPT"), "manual 行零改动");
        assertEquals(0, summary.recycled());
    }

    @Test
    void unreferencedSkillScanRowIsRecycledToDisabled() {
        when(skillRepo.findActive()).thenReturn(List.of(skill("s1", "tool_a", List.of(), List.of(), List.of())));
        when(routingRepo.findAll()).thenReturn(List.of(
                row("tool_a", true, null),
                row("ghost_tool", true, "skill_file_scan"))); // 引用已解除 → 回收
        when(scriptMapper.selectByScriptId("tool_a"))
                .thenReturn(ScriptRegistryEntry.builder().scriptId("tool_a").name("n").description("d").build());

        SkillToolReferenceScanner.ScanSummary summary = scanner(null).scanOnce();

        assertEquals(1, summary.recycled());
        ToolRoutingMetadata ghost = written.get("ghost_tool|SCRIPT");
        assertFalse(ghost.enabled(), "引用解除自动回收: enabled=false 退出检索池");
        assertEquals("skill_file_scan", ghost.source(), "回收保留 source 标，便于重新引用时识别");
    }

    @Test
    void regexFallbackPicksScriptIdFromBodyFiles(@TempDir Path workspace) throws Exception {
        Path skillDir = workspace.resolve("skills").resolve("mytool");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"),
                "执行 script_exec(scriptId=\"my_regex_tool\", params=...)");
        when(skillRepo.findActive()).thenReturn(List.of());
        when(routingRepo.findAll()).thenReturn(List.of(row("my_regex_tool", true, null)));
        when(scriptMapper.selectByScriptId("my_regex_tool"))
                .thenReturn(ScriptRegistryEntry.builder().scriptId("my_regex_tool").name("n").description("d").build());

        SkillToolReferenceScanner.ScanSummary summary = scanner(workspace).scanOnce();

        assertEquals(1, summary.stamped(), "正则兜底命中 SKILL.md 正文引用");
        assertEquals("skill_file_scan", written.get("my_regex_tool|SCRIPT").source());
    }

    @Test
    void proposalFallsBackToDomainTagsWhenTopicTagsEmpty() {
        when(skillRepo.findActive()).thenReturn(List.of(
                skillFull("wenshu2", "wenshu_sql_only", List.of(), List.of("质量管理"), List.of("在途问题"))));
        when(routingRepo.findAll()).thenReturn(List.of());
        when(sqlMapper.selectBySqlId("wenshu_sql_only"))
                .thenReturn(com.agentscopea2a.entity.SqlRegistryEntry.builder()
                        .sqlId("wenshu_sql_only").name("n").description("d").build());
        when(scriptMapper.selectByScriptId("wenshu_sql_only")).thenReturn(null);

        SkillToolReferenceScanner.ScanSummary summary = scanner(null).scanOnce();

        assertEquals(1, summary.proposalsCreated());
        ToolRoutingMetadata saved = written.get("wenshu_sql_only|SQL");
        assertEquals(List.of("质量管理"), saved.topicTags(), "topicTags 空时回退 domainTags");
        assertEquals(ToolRoutingToolType.SQL, saved.toolType());
        assertNull(saved.metricCaliber());
    }
}
