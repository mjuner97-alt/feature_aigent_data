package com.agentscopea2a.v2.router;

import java.util.List;

/**
 * Request Shape 提取结果（Doc 2 §3.1 逻辑模型的代码化，§3.2 五视角合并载体）。
 * 请求侧视角（Metric Shape / Relationship Shape / Objective Shape / 守卫门）在此；
 * Direct Plan Coverage Shape 由 {@link ObjectiveCoverageCalculator} 对账产出。
 *
 * @param normalizedQuestion      normalized 问题文本（span 坐标基准，决策日志留档）
 * @param objectives              目标信号（§8.1 收窄：metrics + integrations）
 * @param metricShape             M-4 枚举信号
 * @param relationshipShape       §7.1 A–E + UNCERTAIN（PL-6：四路 max()，空来源≠简单票）
 * @param dimensionSignals        请求侧维度信号（①文本②抽取④指代，PL-2 输入）
 * @param anaphoraPresent         请求文本出现指代信号（S-9 span 吞并优先，span 内指代词不计）
 * @param compoundBranchConflict  同 skill 双分支门触发（PA-32，R1 fail-fast）→ UNCERTAIN
 * @param shapeConflictReason     双分支门触发原因（决策日志 I-8）
 * @param unconsumedResidual      未消纳残余门触发（拍板 B，PA-33）→ fail-closed
 * @param residualSnippet         残余实义片段（≥2 字，决策日志留档）
 * @param anaphoraTargetAxis      指代目标轴（PA-31 方向 A：指代词后紧跟维度名词时为该轴，
 *                                裸指代为 null）；CF-3 据此按轴对账，null 走 any-STATE 兜底
 */
public record RequestShape(
        String normalizedQuestion,
        RequestObjectives objectives,
        MetricShape metricShape,
        RelationshipShape relationshipShape,
        List<DimensionSignal> dimensionSignals,
        boolean anaphoraPresent,
        boolean compoundBranchConflict,
        String shapeConflictReason,
        boolean unconsumedResidual,
        String residualSnippet,
        String anaphoraTargetAxis) {

    public RequestShape {
        dimensionSignals = dimensionSignals == null ? List.of() : List.copyOf(dimensionSignals);
    }

    /** 旧 10 参形态（裸指代语义，anaphoraTargetAxis=null），存量测试/调用点兼容。 */
    public RequestShape(String normalizedQuestion,
                        RequestObjectives objectives,
                        MetricShape metricShape,
                        RelationshipShape relationshipShape,
                        List<DimensionSignal> dimensionSignals,
                        boolean anaphoraPresent,
                        boolean compoundBranchConflict,
                        String shapeConflictReason,
                        boolean unconsumedResidual,
                        String residualSnippet) {
        this(normalizedQuestion, objectives, metricShape, relationshipShape, dimensionSignals,
                anaphoraPresent, compoundBranchConflict, shapeConflictReason,
                unconsumedResidual, residualSnippet, null);
    }
}
