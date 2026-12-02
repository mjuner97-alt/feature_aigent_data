package com.agentscopea2a.v2.router;

import java.util.List;

/**
 * 结构化维度信号（Doc 2 §5 B-4：键、标准值、来源引用；§3.4 PL-2 四路来源标签）。
 * 覆盖 ①请求文本 ②当轮 Explicit Extraction ④指代通道 三路请求侧信号；
 * ③ Plan/Invocation 参数不建模为此形态（Plan 条目自带，Step 2 对账直接读）。
 *
 * @param dimKey   维度键（内置键名 / 动态键名 / 状态通道轴名）
 * @param values   标准值列表（空 = 键命中但无值，如纯下钻词）
 * @param source   来源标签（PL-4~PL-6 仲裁输入；EXTRACTION 为主源，STATE 仅指代）
 * @param anaphora 是否经指代通道解析（PL-5：只允许填值，不参与 shape 复杂度判定）
 */
public record DimensionSignal(String dimKey, List<String> values, ShapeSource source, boolean anaphora) {

    public DimensionSignal {
        values = values == null ? List.of() : List.copyOf(values);
    }
}
