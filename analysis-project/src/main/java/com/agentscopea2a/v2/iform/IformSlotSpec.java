package com.agentscopea2a.v2.iform;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * iform 表单槽位规格（iform 弹窗表单方案 §4.1，2026/12/15 拍板定稿）。
 *
 * <p>固定 7 槽位契约（metricScope/statLevel/statTarget/statRange/analyzeRange/
 * compareType/compareVersion），每槽位声明「是否启用 + 脚本参数名 + 可选固定值」：
 * <ul>
 *   <li>{@code enabled=false} 的槽位不出现在表单上、不传参；</li>
 *   <li>{@code fixed} 非空的槽位（典型为 metricScope）不出现在表单上，提交时按固定值传参；</li>
 *   <li>{@code param} 必须在脚本 params_schema 白名单内（保存期校验）。</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IformSlotSpec(boolean enabled, String param, String fixed) {

    /** 槽位未配置时的默认规格（不启用）。 */
    public static IformSlotSpec disabled() {
        return new IformSlotSpec(false, null, null);
    }

    /** fixed 槽位：不出表单，提交恒传 fixed 值。fixed 显式传空串视为配置错误
     *  （保存期校验拦截「固定值不能为空」），不以空串静默降级为用户填值槽位。 */
    public boolean isFixed() {
        return enabled && fixed != null;
    }

    /** 提交时是否向脚本传参（启用且非 fixed 槽位才由用户填值）。 */
    public boolean carriesUserValue() {
        return enabled && !isFixed();
    }
}
