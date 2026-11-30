package com.agentscopea2a.v2.router;

import java.util.List;
import java.util.Optional;

/**
 * params_schema 只读访问口（IN-6 确定性配置源）。实现方包装 parseSchema 既有解析，
 * Router 不解析 JSON（单一真相源仍在直接执行轨）。
 *
 * <p>fail-closed 约定（R-IN-2）：读取失败/脚本无 schema → Optional.empty()，
 * 调用方按 UNCERTAIN 处理，不得当作「无参数」简单票。
 */
public interface SchemaProvider {

    /** 指定脚本的 params_schema 元素列表；不可得时返回 empty。 */
    Optional<List<ParamInfo>> schemaFor(String scriptId);
}
