package com.agentscopea2a.v2.skills;

import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository;
import com.agentscopea2a.v2.router.ShapeType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 1A-2c S-9 合并配置面单测 (拍板 C1/④): 词表分立 + binding 声明 + fail-open + 撞词互斥 + 值推导。 */
class S9ShapeConfigTest {

    private static S9ShapeConfig row(String skill, String shape, List<String> words,
                                     String valueParam, String axisParam, boolean supported,
                                     boolean enabled) {
        return new S9ShapeConfig(1L, skill, shape, words, valueParam, axisParam, supported, enabled, null);
    }

    private static S9ShapeConfigService service(Supplier<List<S9ShapeConfig>> rows,
                                                DimensionKeyConfigRepository dimRepo) {
        return new S9ShapeConfigService(rows, dimRepo);
    }

    // ------------------------------------------------------------ 词表 (words)

    @Test
    void wordsFlattenNormalizeAndDedupe() {
        S9ShapeConfigService svc = service(() -> List.of(
                row("s1", "TOP_N", List.of("最高", " TOP-N "), "topN", "dept", true, true),
                row("s2", "COMPARISON", List.of("最高", "对比"), "cmpA", null, true, true),
                row("s3", "RANKING", List.of("停用词"), "x", null, true, false)), null);
        List<com.agentscopea2a.v2.router.S9Lexicon.Word> words = svc.words();
        // normalized 小写 + 去重 + 停用行不收
        assertEquals(List.of("最高", "top-n", "对比"),
                words.stream().map(com.agentscopea2a.v2.router.S9Lexicon.Word::term).toList());
        assertEquals(ShapeType.TOP_N, words.get(0).shapeType());
    }

    @Test
    void invalidShapeTypeRowSkippedFailOpen() {
        S9ShapeConfigService svc = service(() -> List.of(
                row("s1", "NOT_A_SHAPE", List.of("最高"), "topN", null, true, true),
                row("s2", "TREND", List.of("趋势"), "t", null, true, true)), null);
        assertEquals(List.of("趋势"), svc.words().stream()
                .map(com.agentscopea2a.v2.router.S9Lexicon.Word::term).toList());
    }

    @Test
    void readFailureReturnsEmptyWordListFailOpen() {
        Supplier<List<S9ShapeConfig>> broken = () -> { throw new IllegalStateException("db down"); };
        assertTrue(service(broken, null).words().isEmpty());
    }

    // ------------------------------------------------- binding 声明

    @Test
    void bindingMatchesSkillAndShape() {
        S9ShapeConfigService svc = service(() -> List.of(
                row("缺陷密度skill", "TOP_N", List.of("最高"), "topN", "dept", true, true),
                row("缺陷密度skill", "COMPARISON", List.of("对比"), "cmpA", "cmpB", false, true)), null);
        Optional<com.agentscopea2a.v2.router.S9Lexicon.Binding> b =
                svc.binding("缺陷密度skill", ShapeType.TOP_N);
        assertTrue(b.isPresent());
        assertEquals("topN", b.get().valueParam());
        assertEquals("dept", b.get().axisParam());
        assertTrue(b.get().supported());
        // 同 skill 异 shape 未声明 / 声明 supported=false
        assertTrue(svc.binding("别的skill", ShapeType.TOP_N).isEmpty());
        assertTrue(svc.binding("缺陷密度skill", ShapeType.COMPARISON).filter(x -> !x.supported()).isPresent());
    }

    @Test
    void bindingFailureReturnsEmptyFailOpen() {
        Supplier<List<S9ShapeConfig>> broken = () -> { throw new IllegalStateException("db down"); };
        assertTrue(service(broken, null).binding("s", ShapeType.TOP_N).isEmpty());
    }

    // ------------------------------------------------- 撞词互斥 (拍板④)

    @Test
    void distributionTriggerWordCollides() {
        S9ShapeConfigService svc = service(() -> List.of(), null);
        assertEquals(Set.of("分布"), svc.findVocabCollisions(List.of("分布", "最高")));
    }

    @Test
    void dimensionAliasAndVocabFormCollide() {
        DimensionKeyConfigRepository dimRepo = mock(DimensionKeyConfigRepository.class);
        when(dimRepo.findAllEnabled()).thenReturn(List.of(new DimensionKeyConfig(
                1L, "groupName", "组（团队）", true,
                List.of(new DimensionKeyConfig.AliasMapping("各组", "value", "exact")), true, null)));
        S9ShapeConfigService svc = service(() -> List.of(), dimRepo);
        // alias 本体 + 「X维度」形态词都属维度词表 (drillDown 形态词), S-9 不得收
        assertEquals(Set.of("各组", "各组维度"),
                svc.findVocabCollisions(List.of("各组", "各组维度", "最高")));
    }

    // ------------------------------------------------- 值推导 (拍板④)

    @Test
    void countDefaultsToOneWithoutModifier() {
        assertEquals(1, DirectSkillExecutor.deriveS9Count("缺陷密度最高的部门", "缺陷密度最高".length()));
    }

    @Test
    void countParsesArabicAndChineseNumerals() {
        assertEquals(5, DirectSkillExecutor.deriveS9Count("排名前5的部门", "排名".length()));
        assertEquals(10, DirectSkillExecutor.deriveS9Count("排名前10", "排名".length()));
        assertEquals(3, DirectSkillExecutor.deriveS9Count("最高的三个部门", "最高".length()));
        assertEquals(2, DirectSkillExecutor.deriveS9Count("最高的两所学校", "最高".length()));
        assertEquals(1, DirectSkillExecutor.deriveS9Count("缺陷密度排名", "缺陷密度".length()));
    }
}
