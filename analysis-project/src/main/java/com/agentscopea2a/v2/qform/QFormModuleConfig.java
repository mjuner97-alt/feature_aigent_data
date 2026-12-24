package com.agentscopea2a.v2.qform;

/**
 * qform_module_config 行（Python 脚本问数弹窗表单方案 §4）：一模块一行，module_key 唯一。
 * metricScripts / featureParams 为原始 JSON 字符串（类型化视图见
 * {@link QFormModuleConfigService#parseMetricScripts} / {@link #parseFeatureParams}），
 * 参数映射不落 params_schema 副本——slotMapping 自动识别 + 保存期白名单校验。
 *
 * @param moduleKey     模块标识，如 quality
 * @param title         模块名，如「质量模块」
 * @param metricScripts 指标脚本清单 JSON（[{scriptId,label,slotMapping,capabilities,featureParams}]）
 * @param featureParams 模块级特色化参数 JSON（[{param,label,control,appliesTo,options}]）
 */
public record QFormModuleConfig(
        Long id,
        String moduleKey,
        String title,
        String metricScripts,
        String featureParams,
        Integer enabled,
        String createdBy,
        String createdAt,
        String updatedAt) {
}
