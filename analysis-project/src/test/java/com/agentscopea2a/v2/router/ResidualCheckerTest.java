package com.agentscopea2a.v2.router;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 残余门噪声词表单测：通用问句助词不触发 fail-closed，discovery 词保留触发。 */
class ResidualCheckerTest {

    @Test
    void quantityInterrogativeHowManyIsNoise() {
        // 2026/12/01 回归实证:「…是多少」的「多少」与 怎么/如何 同属通用问句助词,
        // 不应把收尾问法判成实义残余 fail-closed
        Optional<String> residual = ResidualChecker.check(
                "杭州开发三部个贷应用开发组10月的缺陷密度是多少",
                List.of(new int[] {6, 13}), List.of("缺陷密度", "杭州开发三部", "10月"));
        assertTrue(residual.isEmpty(), "残余应为空, 实际: " + residual);
    }

    @Test
    void discoveryWordWhichStillTriggersResidual() {
        // 设计边界: 哪些/什么属 discovery 语义, 故意不进噪声表 (类注释边界声明)
        Optional<String> residual = ResidualChecker.check(
                "哪些部门缺陷密度最高", List.of(), List.of("缺陷密度"));
        assertTrue(residual.isPresent());
        assertEquals("哪些部门", residual.orElseThrow());
    }

    @Test
    void meaningfulResidualStillTriggers() {
        Optional<String> residual = ResidualChecker.check(
                "杭州三部个贷应用开发组10月的缺陷密度", List.of(), List.of("缺陷密度"));
        // 「个贷应用开发组」未被任何配置面消纳 → 实义残余
        assertTrue(residual.isPresent());
    }
}
