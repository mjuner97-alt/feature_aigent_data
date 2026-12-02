package com.agentscopea2a.v2.router;

/**
 * 整合信号（Doc 2 §8.1 RequestObjectives.integrations；拍板③ 跨轮通道 {词, 轴, 值}）。
 * S-9 词表命中产出；shapeType 由词表归类；词表单一数据源双消费方共享（§8.1）。
 *
 * @param word      命中的 S-9 加工词（normalized）
 * @param shapeType S-9 词表归类（TOP_N/RANKING/COMPARISON/TREND/...）
 * @param axis      轴参数（paramMapping 可映射的维度键；抽取期可为 null，注入期填值）
 * @param value     值（抽取期可为 null；随追问轮快照走，consumePending 重建时并入）
 */
public record IntegrationSignal(String word, ShapeType shapeType, String axis, String value) {
}
