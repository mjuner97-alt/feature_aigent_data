package com.agentscopea2a.v2.qform;

import java.util.List;
import java.util.Map;

/**
 * 问数模块下的单个指标脚本（方案 §4.1）。
 *
 * @param slotMapping  通用槽位→该脚本 params_schema 参数名映射；key ∈
 *                     statDim/drillDim/drillValues/timeType/timeValue；value 为 null/缺失
 *                     表示该脚本不消费此槽位（该参数 required=false 不传）。
 *                     拍板⑬ (方案A1): drillValues 槽位值可为 Map（维度→参数名，如
 *                     {统计组: stat_group, 产品线: product_line, 应用: app}），按当前下钻
 *                     维度取对应参数；String = 所有维度共用同一参数。timeValue 按五种时间类型映射，timeType 仅兼容历史配置。
 * @param dimensionKeys 脚本参数名到标准维度键，用于字典选项和下钻值转换
 * @param paramTypes 脚本参数类型，区分字符串和数组
 * @param capabilities 脚本能力开关（拍板②/⑦）：drillToPerson（下钻到人）/ byDate（按日期）
 *                     / byHalfYear（按半年轴）；缺省均 false
 * @param featureParams 该脚本私有的特色化参数名清单（模块级特色化参数见模块 JSON appliesTo）
 */
public record QFormMetricScript(
        String scriptId,
        String label,
        Map<String, Object> slotMapping,
        Map<String, Boolean> capabilities,
        List<String> featureParams,
        Map<String, String> dimensionKeys,
        Map<String, String> paramTypes) {

    public static final String SLOT_STAT_DIM = "statDim";
    public static final String SLOT_DRILL_DIM = "drillDim";
    public static final String SLOT_DRILL_VALUES = "drillValues";
    public static final String SLOT_TIME_TYPE = "timeType";
    public static final String SLOT_TIME_VALUE = "timeValue";

    /** 全部通用槽位 key（自动识别顺序即声明序）。 */
    public static final List<String> SLOT_KEYS =
            List.of(SLOT_STAT_DIM, SLOT_DRILL_DIM, SLOT_DRILL_VALUES, SLOT_TIME_TYPE, SLOT_TIME_VALUE);

    /** 槽位惯例参数名（方案 §4.1 自动识别口径：params_schema 存在该名即自动映射）。 */
    public static final Map<String, List<String>> SLOT_CONVENTION_PARAMS = Map.of(
            SLOT_STAT_DIM, List.of("stat_targets"),
            SLOT_DRILL_DIM, List.of("drill_dim"),
            SLOT_DRILL_VALUES, List.of("drill_values"),
            SLOT_TIME_TYPE, List.of("time_type"),
            SLOT_TIME_VALUE, List.of("time_value"));

    public boolean capability(String key) {
        return capabilities != null && Boolean.TRUE.equals(capabilities.get(key));
    }
}
