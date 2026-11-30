package com.agentscopea2a.v2.router;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 指代目标轴判定（1A-10 PA-31 方向 A）：指代词后紧跟维度名词 → 轴；裸指代 → null。 */
class AnaphoraDetectorTest {

    private static String axis(String question) {
        return AnaphoraDetector.targetAxis(question,
                AnaphoraDetector.detect(question, List.of()));
    }

    @Test
    void nounAfterPronounMapsToAxis() {
        assertEquals("appName", axis("那个应用的各统计组的缺陷密度"));
        assertEquals("productLine", axis("这个产品线的缺陷密度"));
        assertEquals("groupName", axis("这个组的达标率"));
        assertEquals("groupName", axis("这个统计组的达标率"));
        assertEquals("groupName", axis("这个项目组的缺陷密度"));
        assertEquals("deptName", axis("该部门的人均产出"));
        assertEquals("itemNo", axis("这个需求的生命周期"));
        assertEquals("subItemNo", axis("这个子需求的生命周期"));
        assertEquals("projectNo", axis("这个项目的缺陷数"));
        assertEquals("person", axis("那个人的缺陷数"));
        assertEquals("person", axis("该人员的缺陷数"));
    }

    @Test
    void barePronounOrEntityNameReturnsNull() {
        // 裸指代（「刚才那个的缺陷密度」）与指代后跟实体名（「这个个贷的各统计组」）→ any-STATE 兜底
        assertNull(axis("刚才那个的缺陷密度"));
        assertNull(axis("这个个贷的各统计组的缺陷密度"));
        assertNull(axis("上述指标的问题"));
        assertNull(AnaphoraDetector.targetAxis("这个组的缺陷密度", List.of()),
                "无指代 span → null");
        assertNull(AnaphoraDetector.targetAxis(null, List.of(new int[] {0, 2})));
    }

    @Test
    void pronounInsideShieldedSpanIgnored() {
        // 「最高的那个人」：人 在 S-9/实体 span 内不算指代 → 无 span → null
        List<int[]> shielded = List.of(new int[] {3, 7});
        assertNull(AnaphoraDetector.targetAxis("最高的那个人", AnaphoraDetector.detect("最高的那个人", shielded)));
    }
}
