package com.agentscopea2a.v2.iform;

/**
 * iform_form_config 行（iform 弹窗表单方案 §4）：一表一行的强绑定 script_id 唯一。
 * formSchema 为原始 JSON 字符串（{@link IformFormSchema} 类型化视图），与 script_registry
 * 的 params_schema 分离——参数名白名单保存期校验，不重复存 schema。
 *
 * @param scriptName  列表展示用，join script_registry 得出，落库不存
 * @param scriptDesc  列表展示用，同上
 */
public record IformFormConfig(
        Long id,
        String scriptId,
        String title,
        String formSchema,
        Integer enabled,
        String createdBy,
        String createdAt,
        String updatedAt,
        String scriptName,
        String scriptDesc) {
}
