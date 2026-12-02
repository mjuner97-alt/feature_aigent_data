package com.agentscopea2a.v2.router;

import java.util.List;
import java.util.Optional;

/**
 * S-9 合并配置面访问口（2026-11-26 拍板 C1：原 S-8/S-9 两表合一，新建独立 table）。
 * 单一数据源双消费方（Doc 2 §8.1）：Router 只读判决 + 直接执行轨 param assembly 注入
 * 共用同一实例，禁止两处各养一份词表。
 *
 * <p>词表分立（拍板④）：只收结果加工词（最高/排名/前N/对比/趋势），
 * 不收维度展开词（归既有 drillDown/dimension 词表管）；保存时与后者撞词互斥。
 */
public interface S9Lexicon {

    /** 加工词条（term 为 normalized 形态）。 */
    record Word(String term, ShapeType shapeType) {
    }

    /**
     * params_binding 声明（值参数 + 轴参数）。
     *
     * @param valueParam 承接 topN/最大值取值的值参数名
     * @param axisParam  轴参数名（paramMapping 可映射到加工所跨维度键）
     * @param supported  该 skill×shape 组合是否声明支持（false = 不承载 → 缺口）
     */
    record Binding(String valueParam, String axisParam, boolean supported) {
    }

    /** 全量加工词表（normalized；读失败/空表 → 空列表，fail-open，行为回退现状）。 */
    List<Word> words();

    /**
     * 指定 skill × shape 的能力绑定声明。
     * empty = 未声明（CF-2：没配 → fail-closed 不支持 → CV-2 PARTIAL，
     * 原因码 CAPABILITY_UNDECLARED，宁可多走 Probe，不统一拒绝）。
     */
    Optional<Binding> binding(String skillName, ShapeType shapeType);
}
