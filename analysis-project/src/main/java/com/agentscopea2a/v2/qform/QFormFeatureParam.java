package com.agentscopea2a.v2.qform;

import java.util.List;

/**
 * 模块级特色化参数（方案 §6.1，拍板⑥）：通用六槽位覆盖不了时的个性化参数。
 *
 * @param param     脚本 params_schema 参数名（保存期白名单校验）
 * @param label     表单展示名
 * @param control   控件类型：单选下拉/多选下拉/文本/日期（拍板⑥四种起步）
 * @param appliesTo 适用的指标脚本 scriptId 清单（空=模块下全部）；提交时只给命中脚本传参
 * @param options   下拉类控件的静态选项（文本/日期控件为空）
 */
public record QFormFeatureParam(
        String param,
        String label,
        String control,
        List<String> appliesTo,
        List<String> options) {

    public static final String CONTROL_SINGLE = "单选下拉";
    public static final String CONTROL_MULTI = "多选下拉";
    public static final String CONTROL_TEXT = "文本";
    public static final String CONTROL_DATE = "日期";

    public static final List<String> CONTROLS =
            List.of(CONTROL_SINGLE, CONTROL_MULTI, CONTROL_TEXT, CONTROL_DATE);

    /** 该特色化参数是否作用于指定脚本（appliesTo 空 = 全部）。 */
    public boolean appliesTo(String scriptId) {
        return appliesTo == null || appliesTo.isEmpty()
                || (scriptId != null && appliesTo.contains(scriptId));
    }
}
