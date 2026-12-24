package com.agentscopea2a.v2.qform;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 问数模块配置门面（问数方案 §4/§9）：
 * <ul>
 *   <li>保存期：slotMapping 自动识别（params_schema 惯例参数名，拍板⑤同源直接执行配置）
 *       + 映射/特色化参数对 params_schema 白名单校验 + 脚本存在性校验；</li>
 *   <li>提交归一化（chat scripts 数组轨共用，方案 §7.2）：脚本必须挂在启用模块下，
 *       客户端值仅保留该脚本 slotMapping ∪ featureParams ∪ appliesTo 命中的模块级特色化参数
 *       （不信任客户端参数，同 iform normalizeSubmit 口径）。</li>
 * </ul>
 */
@Service
public class QFormModuleConfigService {

    private static final Logger log = LoggerFactory.getLogger(QFormModuleConfigService.class);

    private final QFormModuleConfigRepository repository;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final AdminRoleService adminRoleService;
    private final ObjectMapper objectMapper;
    private final boolean enabled;

    public QFormModuleConfigService(QFormModuleConfigRepository repository,
                                    ScriptRegistryMapper scriptRegistryMapper,
                                    AdminRoleService adminRoleService,
                                    ObjectMapper objectMapper,
                                    @Value("${qform.enabled:false}") boolean enabled) {
        this.repository = repository;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.adminRoleService = adminRoleService;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
    }

    public List<QFormModuleConfig> list() {
        return repository.findAll();
    }

    public List<QFormModuleConfig> listEnabled() {
        return repository.findEnabled();
    }

    public Optional<QFormModuleConfig> getByModuleKey(String moduleKey) {
        return repository.findByModuleKey(moduleKey);
    }

    // ==================== 类型化视图 ====================

    /** metric_scripts JSON → 指标脚本清单（解析失败抛 IllegalStateException）。 */
    public List<QFormMetricScript> parseMetricScripts(String metricScriptsJson) {
        try {
            return objectMapper.readValue(metricScriptsJson == null || metricScriptsJson.isBlank()
                    ? "[]" : metricScriptsJson, new TypeReference<List<QFormMetricScript>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("问数模块 metric_scripts 解析失败", e);
        }
    }

    /** feature_params JSON → 特色化参数清单（解析失败抛 IllegalStateException）。 */
    public List<QFormFeatureParam> parseFeatureParams(String featureParamsJson) {
        try {
            return objectMapper.readValue(featureParamsJson == null || featureParamsJson.isBlank()
                    ? "[]" : featureParamsJson, new TypeReference<List<QFormFeatureParam>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("问数模块 feature_params 解析失败", e);
        }
    }

    // ==================== 配置 CRUD（canEditConfig + owner 三段式，同 iform） ====================

    public QFormModuleConfig create(QFormModuleConfig input, String userId) {
        requireEditor(userId);
        if (input.moduleKey() == null || input.moduleKey().isBlank()) {
            throw new IllegalArgumentException("moduleKey 不能为空");
        }
        if (input.title() == null || input.title().isBlank()) {
            throw new IllegalArgumentException("title 不能为空");
        }
        if (repository.findByModuleKey(input.moduleKey()).isPresent()) {
            throw new IllegalArgumentException("问数模块已存在: " + input.moduleKey());
        }
        return repository.insert(normalizeAndValidate(input, userId));
    }

    public QFormModuleConfig update(Long id, QFormModuleConfig patch, String userId) {
        QFormModuleConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("问数模块配置不存在: id=" + id));
        requireOwner(existing.createdBy(), userId);
        QFormModuleConfig normalized = normalizeAndValidate(patch, userId);
        return repository.update(id, new QFormModuleConfig(id, existing.moduleKey(),
                patch.title() == null || patch.title().isBlank() ? existing.title() : normalized.title(),
                normalized.metricScripts(), normalized.featureParams(),
                patch.enabled() == null ? existing.enabled() : patch.enabled(),
                existing.createdBy(), null, null));
    }

    public void delete(Long id, String userId) {
        QFormModuleConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("问数模块配置不存在: id=" + id));
        requireOwner(existing.createdBy(), userId);
        repository.deleteById(id);
    }

    /**
     * 保存期归一化（方案 §4.1）：逐指标脚本——slotMapping 空缺时按惯例参数名自动识别，
     * 显式指定/自动识别出的每个 param 必须在该脚本 params_schema 白名单内；
     * 脚本必须在 script_registry 存在；特色化参数 control 枚举 + param 白名单校验。
     * 返回带自动映射的 metric_scripts / feature_params 原样 JSON。
     */
    QFormModuleConfig normalizeAndValidate(QFormModuleConfig input, String userId) {
        List<QFormMetricScript> scripts = parseMetricScripts(input.metricScripts());
        if (scripts.isEmpty()) {
            throw new IllegalArgumentException("问数模块至少配置一个指标脚本");
        }
        List<String> problems = new ArrayList<>();
        Set<String> scriptIdSeen = new HashSet<>();
        List<QFormMetricScript> normalizedScripts = new ArrayList<>();
        for (QFormMetricScript script : scripts) {
            if (script.scriptId() == null || script.scriptId().isBlank()) {
                problems.add("指标脚本缺少 scriptId");
                continue;
            }
            if (!scriptIdSeen.add(script.scriptId())) {
                problems.add("指标脚本重复: " + script.scriptId());
                continue;
            }
            ScriptRegistryEntry registry = scriptRegistryMapper.selectByScriptId(script.scriptId());
            if (registry == null) {
                problems.add("脚本不存在或未启用: " + script.scriptId());
                continue;
            }
            Set<String> allowed = paramNames(registry.getParamsSchema());
            Map<String, Object> mapping = new LinkedHashMap<>();
            Map<String, Object> provided = script.slotMapping() == null ? Map.of() : script.slotMapping();
            for (String slot : QFormMetricScript.SLOT_KEYS) {
                if (QFormMetricScript.SLOT_TIME_TYPE.equals(slot)
                        && provided.get(QFormMetricScript.SLOT_TIME_VALUE) instanceof Map<?, ?>) {
                    continue; // 按时间类型映射到真实参数时，不再自动补 time_type
                }
                Object explicit = provided.get(slot);
                if (explicit instanceof String s && !s.isBlank()) {
                    mapping.put(slot, s.trim());
                } else if (explicit instanceof Map<?, ?> perDim && !perDim.isEmpty()) {
                    // 拍板⑬ (方案A1): drillValues 槽位可按维度分别映射 {统计组: stat_group, ...}
                    mapping.put(slot, perDim);
                } else if (!provided.containsKey(slot)) {
                    // 自动识别（方案 §4.1）：惯例参数名命中即映射，未命中留空（该脚本不消费此槽位）
                    for (String candidate : QFormMetricScript.SLOT_CONVENTION_PARAMS.get(slot)) {
                        if (allowed.contains(candidate)) {
                            mapping.put(slot, candidate);
                            break;
                        }
                    }
                }
                // provided 中显式给 null/blank = 该槽位有意不映射，尊重配置
            }
            for (Map.Entry<String, Object> entry : mapping.entrySet()) {
                for (String param : flattenParams(entry.getValue())) {
                    if (!allowed.contains(param)) {
                        problems.add(script.scriptId() + ": 槽位 " + entry.getKey() + " 的 param '"
                                + param + "' 不在脚本 params_schema 白名单内");
                    }
                }
            }
            for (String fp : script.featureParams() == null ? List.<String>of() : script.featureParams()) {
                if (!allowed.contains(fp)) {
                    problems.add(script.scriptId() + ": 特色化参数 '" + fp
                            + "' 不在脚本 params_schema 白名单内");
                }
            }
            String label = script.label() == null || script.label().isBlank()
                    ? registry.getName() : script.label();
            normalizedScripts.add(new QFormMetricScript(script.scriptId(), label,
                    Map.copyOf(mapping), script.capabilities(), script.featureParams(),
                    script.dimensionKeys(), script.paramTypes()));
        }

        List<QFormFeatureParam> features = parseFeatureParams(input.featureParams());
        Set<String> featureParamSeen = new HashSet<>();
        List<QFormFeatureParam> normalizedFeatures = new ArrayList<>();
        for (QFormFeatureParam fp : features) {
            if (fp.param() == null || fp.param().isBlank()) {
                problems.add("特色化参数缺少 param");
                continue;
            }
            if (!featureParamSeen.add(fp.param())) {
                problems.add("特色化参数重复: " + fp.param());
                continue;
            }
            if (fp.control() == null || !QFormFeatureParam.CONTROLS.contains(fp.control())) {
                problems.add("特色化参数 " + fp.param() + ": control 必须是 "
                        + String.join("/", QFormFeatureParam.CONTROLS) + " 之一");
            }
            // appliesTo 校验：命中的脚本必须在本模块指标清单里
            for (String target : fp.appliesTo() == null ? List.<String>of() : fp.appliesTo()) {
                if (scriptIdSeen.size() > 0 && normalizedScripts.stream()
                        .noneMatch(s -> s.scriptId().equals(target))) {
                    problems.add("特色化参数 " + fp.param() + ": appliesTo 脚本 " + target
                            + " 不在本模块指标清单内");
                }
            }
            normalizedFeatures.add(fp);
        }

        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
        try {
            return new QFormModuleConfig(input.id(), input.moduleKey(),
                    input.title(), objectMapper.writeValueAsString(normalizedScripts),
                    objectMapper.writeValueAsString(normalizedFeatures), input.enabled(),
                    userId, null, null);
        } catch (Exception e) {
            throw new IllegalStateException("问数模块配置序列化失败", e);
        }
    }

    // ==================== 提交归一化（chat scripts 数组轨，方案 §7.2） ====================

    /** 提交归一化结果：脚本 + 展示名 + 白名单过滤后的参数。 */
    public record NormalizedScript(String scriptId, String label, Map<String, Object> params) {}

    /**
     * 逐脚本白名单过滤（不信任客户端参数）：脚本必须挂在启用的问数模块下；
     * 白名单 = 该脚本 slotMapping 参数 ∪ 脚本 featureParams ∪ appliesTo 命中的模块级
     * 特色化参数；clientParams 中不在白名单的键丢弃、null 值丢弃。
     */
    public NormalizedScript normalizeScriptParams(String scriptId, Map<String, Object> clientParams) {
        if (!enabled) {
            throw new IllegalStateException("qform 功能未开启");
        }
        if (scriptId == null || scriptId.isBlank()) {
            throw new IllegalArgumentException("scriptId 不能为空");
        }
        for (QFormModuleConfig module : repository.findEnabled()) {
            List<QFormMetricScript> scripts;
            try {
                scripts = parseMetricScripts(module.metricScripts());
            } catch (Exception e) {
                log.warn("问数模块 {} metric_scripts 解析失败，跳过: {}", module.moduleKey(), e.getMessage());
                continue;
            }
            QFormMetricScript target = scripts.stream()
                    .filter(s -> scriptId.equals(s.scriptId()))
                    .findFirst().orElse(null);
            if (target == null) {
                continue;
            }
            Set<String> whitelist = new LinkedHashSet<>();
            if (target.slotMapping() != null) {
                for (Object value : target.slotMapping().values()) {
                    for (String param : flattenParams(value)) {
                        whitelist.add(param);
                    }
                }
            }
            if (target.featureParams() != null) {
                whitelist.addAll(target.featureParams());
            }
            List<QFormFeatureParam> moduleFeatures;
            try {
                moduleFeatures = parseFeatureParams(module.featureParams());
            } catch (Exception e) {
                log.warn("问数模块 {} feature_params 解析失败，跳过: {}", module.moduleKey(), e.getMessage());
                moduleFeatures = List.of();
            }
            for (QFormFeatureParam fp : moduleFeatures) {
                if (fp.appliesTo(scriptId)) {
                    whitelist.add(fp.param());
                }
            }
            Map<String, Object> filtered = new LinkedHashMap<>();
            if (clientParams != null) {
                for (Map.Entry<String, Object> entry : clientParams.entrySet()) {
                    if (whitelist.contains(entry.getKey()) && entry.getValue() != null) {
                        filtered.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            return new NormalizedScript(scriptId, target.label(), filtered);
        }
        throw new IllegalArgumentException("脚本未配置在启用的问数模块中: " + scriptId);
    }

    // ==================== 私有 ====================

    /** 槽位映射值展开 (拍板⑬): String 直接返回; Map(drillValues 按维度) 取各维度 param 值。 */
    private static List<String> flattenParams(Object value) {
        if (value instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s);
        }
        if (value instanceof Map<?, ?> perDim) {
            return perDim.values().stream()
                    .filter(v -> v instanceof String s && !s.isBlank())
                    .map(v -> (String) v)
                    .toList();
        }
        return List.of();
    }

    private Set<String> paramNames(String paramsSchemaJson) {
        Set<String> out = new HashSet<>();
        try {
            List<?> list = objectMapper.readValue(paramsSchemaJson == null || paramsSchemaJson.isBlank()
                    ? "[]" : paramsSchemaJson, List.class);
            for (Object item : list) {
                if (item instanceof Map<?, ?> map
                        && map.get("name") instanceof String name && !name.isBlank()) {
                    out.add(name);
                }
            }
        } catch (Exception e) {
            log.warn("QFormModuleConfigService params_schema 解析失败: {}", e.getMessage());
        }
        return out;
    }

    private void requireEditor(String userId) {
        if (userId == null || userId.isBlank() || !adminRoleService.canEditConfig(userId)) {
            throw new IllegalStateException("ResourceAccessDenied");
        }
    }

    private void requireOwner(String owner, String userId) {
        if (adminRoleService.isAdminUserId(userId)) {
            return;
        }
        if (!adminRoleService.canEditConfig(userId)
                || owner == null || owner.isBlank()
                || userId == null || userId.isBlank()
                || !owner.trim().equals(userId.trim())) {
            throw new IllegalStateException("ResourceAccessDenied");
        }
    }
}
