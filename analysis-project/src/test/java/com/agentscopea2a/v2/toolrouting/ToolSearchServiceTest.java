package com.agentscopea2a.v2.toolrouting;

import com.agentscopea2a.v2.skills.EmbeddingClient;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * tool_search 检索内核单测（方案 v3 §3.2/§3.3）：
 * 排序 tier→cosine→priority、降级/空结果契约、口径渲染、Tier 打标。
 */
class ToolSearchServiceTest {

    /** 确定性 fake：文本哈希映射到固定维度向量（同文本同向量，不同文本正交错开）。 */
    private static EmbeddingClient fakeClient(int dim) {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                float[] v = new float[dim];
                int h = text == null ? 0 : text.hashCode();
                for (int i = 0; i < dim; i++) {
                    v[i] = ((h >> (i % 31)) & 1) == 1 ? 1f : 0f;
                }
                return v;
            }

            @Override
            public int dimension() {
                return dim;
            }
        };
    }

    private static ToolRoutingMetadata meta(String toolId, ToolRoutingToolType type, String description,
                                            List<String> topics, List<String> metrics,
                                            List<String> dimensions, int priority, String caliber, String source) {
        return new ToolRoutingMetadata(toolId, type, description, topics, metrics, dimensions,
                priority, true, LocalDateTime.now(), caliber, source);
    }

    private static ToolSearchEmbeddingCache warmedCache(List<ToolRoutingMetadata> pool) {
        ToolSearchEmbeddingCache cache = new ToolSearchEmbeddingCache(fakeClient(32), null);
        cache.warmup();
        for (ToolRoutingMetadata m : pool) {
            cache.toolVector(m); // 预填工具向量（真实预热路径）
        }
        return cache;
    }

    private static ToolSearchService service(List<ToolRoutingMetadata> pool) {
        return new ToolSearchService(() -> pool, warmedCache(pool), null,
                ToolRoutingMetrics.noop(), 5);
    }

    @Test
    void hitRendersCardWithParamsDirectiveAndCaliber() {
        List<ToolRoutingMetadata> pool = List.of(
                meta("wenshu_weibihuan_free_query", ToolRoutingToolType.SCRIPT,
                        "未闭环/全量问题自由维度统计", List.of("未闭环"), List.of("未闭环问题"),
                        List.of("dev_dept", "version_plan"), 0,
                        "[{\"metric\":\"缺陷密度\",\"formula\":\"已定责问题数/规模*1000\",\"unit\":\"每千人日\"}]",
                        null));
        ToolSearchService.SearchOutcome out = service(pool).search("缺陷密度 部门 版本");
        assertEquals(ToolSearchService.Status.HIT, out.status());
        assertEquals(1, out.cardCount());
        assertTrue(out.text().contains("script_exec(toolId=\"wenshu_weibihuan_free_query\")"));
        assertTrue(out.text().contains("参数: 未知时用 toolMetaInfo"));
        assertTrue(out.text().contains("口径: 缺陷密度 = 已定责问题数/规模*1000（每千人日）"),
                "JSON 口径应展开渲染, 实际: " + out.text());
        assertTrue(out.text().contains("匹配维度: dev_dept, version_plan"));
        assertTrue(out.text().contains("人均缺陷密度=问题总数÷考核人数"), "组合计算许可话术");
        assertTrue(out.text().contains("tool_index 复核"));
    }

    @Test
    void tierOneBeatsHigherPriorityTierTwo() {
        // Tier 1 (skill_file_scan) 向量与 query 不相似(不同 hash), Tier 2 相似 —— tier 仍主排序
        List<ToolRoutingMetadata> pool = List.of(
                meta("tier2_close", ToolRoutingToolType.SCRIPT, "缺陷密度统计",
                        List.of(), List.of(), List.of(), 100, null, null),
                meta("tier1_far", ToolRoutingToolType.SCRIPT, "完全无关的描述",
                        List.of(), List.of(), List.of(), 0, null, "skill_file_scan"));
        ToolSearchService.SearchOutcome out = service(pool).search("缺陷密度统计");
        assertEquals(ToolSearchService.Status.HIT, out.status());
        assertTrue(out.text().indexOf("tier1_far") < out.text().indexOf("tier2_close"),
                "Tier 1 应排在 Tier 2 之前");
    }

    @Test
    void sameTierOrdersByCosineThenPriority() {
        // 三条同 Tier、同 description(同向量) → cosine 相同 → priority 降序, priority 相同按 toolId
        List<ToolRoutingMetadata> pool = List.of(
                meta("b_low_pri", ToolRoutingToolType.SCRIPT, "相同描述", List.of(), List.of(), List.of(), 1, null, null),
                meta("a_high_pri", ToolRoutingToolType.SCRIPT, "相同描述", List.of(), List.of(), List.of(), 9, null, null),
                meta("c_zero_pri", ToolRoutingToolType.SCRIPT, "相同描述", List.of(), List.of(), List.of(), 0, null, null));
        ToolSearchService.SearchOutcome out = service(pool).search("相同描述");
        int iA = out.text().indexOf("a_high_pri");
        int iB = out.text().indexOf("b_low_pri");
        int iC = out.text().indexOf("c_zero_pri");
        assertTrue(iA < iB && iB < iC, "同 cosine 下 priority 降序, 实际: " + out.text());
    }

    @Test
    void emptyPoolReturnsEmptyContractText() {
        ToolSearchService.SearchOutcome out = service(List.of()).search("人均缺陷密度");
        assertEquals(ToolSearchService.Status.EMPTY, out.status());
        assertTrue(out.text().contains("目录内没有与检索词语义匹配的已注册工具"));
        assertTrue(out.text().contains("禁止虚构任何 ID"));
    }

    @Test
    void blankQueryReturnsInvalidQueryGuide() {
        ToolSearchService.SearchOutcome out = service(List.of()).search("   ");
        assertEquals(ToolSearchService.Status.INVALID_QUERY, out.status());
        assertTrue(out.text().contains("指标名 + 维度词"));
    }

    @Test
    void noEmbeddingClientOrNotWarmReturnsDegradedDirective() {
        // 无 provider: warm=true 但 queryVector=null → DEGRADED
        ToolSearchEmbeddingCache noProvider = new ToolSearchEmbeddingCache(null, null);
        noProvider.warmup();
        ToolSearchService s = new ToolSearchService(
                () -> List.of(meta("t", ToolRoutingToolType.SQL, "d", List.of(), List.of(), List.of(), 0, null, null)),
                noProvider, null, ToolRoutingMetrics.noop(), 5);
        ToolSearchService.SearchOutcome out = s.search("缺陷密度");
        assertEquals(ToolSearchService.Status.DEGRADED, out.status());
        assertTrue(out.text().contains("语义检索暂不可用"));
        assertTrue(out.text().contains("tool_index"));
    }

    @Test
    void vectorlessRowsAreNotRenderedEvenIfPoolNonEmpty() {
        // 描述为空 → embedText 空 → 无向量 → 全部跳过 → EMPTY（fail-closed, 不按 priority 撞脸）
        List<ToolRoutingMetadata> pool = List.of(
                meta("no_desc", ToolRoutingToolType.SCRIPT, "", List.of(), List.of(), List.of(), 99, null, null));
        ToolSearchService.SearchOutcome out = service(pool).search("缺陷密度");
        assertEquals(ToolSearchService.Status.EMPTY, out.status());
    }

    @Test
    void rawCaliberTextRendersAsSingleLine() {
        List<ToolRoutingMetadata> pool = List.of(
                meta("plain", ToolRoutingToolType.SQL, "人均适应性问题查询", List.of(), List.of(), List.of(), 0,
                        "人均适应性问题 = 适应性问题数 / 考核人数（个/人）", null));
        ToolSearchService.SearchOutcome out = service(pool).search("人均适应性");
        assertTrue(out.text().contains("口径: 人均适应性问题 = 适应性问题数 / 考核人数（个/人）"));
        assertFalse(out.text().contains("口径: ["));
    }
}
