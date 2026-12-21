package com.agentscopea2a.v2.iform;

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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * iform 配置门面（iform 弹窗表单方案 §4/§9）：保存期把 form_schema 各槽位 param
 * 对 script_registry.params_schema 白名单校验（同 SkillRoutingMetadataAdminService
 * 保存期校验口径），写权限走 canEditConfig + owner 三段式。
 */
@Service
public class IformFormConfigService {

    private static final Logger log = LoggerFactory.getLogger(IformFormConfigService.class);

    private final IformFormConfigRepository repository;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final AdminRoleService adminRoleService;
    private final ObjectMapper objectMapper;
    private final boolean enabled;

    public IformFormConfigService(IformFormConfigRepository repository,
                                  ScriptRegistryMapper scriptRegistryMapper,
                                  AdminRoleService adminRoleService,
                                  ObjectMapper objectMapper,
                                  @Value("${iform.enabled:false}") boolean enabled) {
        this.repository = repository;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.adminRoleService = adminRoleService;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
    }

    public List<IformFormConfig> list() {
        return repository.findAll();
    }

    public List<IformFormConfig> listEnabled() {
        return repository.findEnabled();
    }

    public Optional<IformFormConfig> getByScriptId(String scriptId) {
        return repository.findByScriptId(scriptId);
    }

    /**
     * 新增（拍板⑦口径：写权限 canEditConfig；owner=created_by；script_id 唯一）。
     * 保存前解析并校验 form_schema（槽位 param ∈ params_schema 白名单）。
     */
    public IformFormConfig create(IformFormConfig input, String userId) {
        requireEditor(userId);
        if (input.scriptId() == null || input.scriptId().isBlank()) {
            throw new IllegalArgumentException("scriptId 不能为空");
        }
        if (input.title() == null || input.title().isBlank()) {
            throw new IllegalArgumentException("title 不能为空");
        }
        if (repository.findByScriptId(input.scriptId()).isPresent()) {
            throw new IllegalArgumentException("脚本 " + input.scriptId() + " 已存在 iform 配置");
        }
        ScriptRegistryEntry script = requireScript(input.scriptId());
        String normalized = validateAndNormalize(input.formSchema(), script);
        return repository.insert(new IformFormConfig(null, input.scriptId(), input.title(),
                normalized, input.enabled() == null ? 1 : input.enabled(), userId,
                null, null, null, null));
    }

    public IformFormConfig update(Long id, IformFormConfig patch, String userId) {
        IformFormConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("iform 配置不存在: id=" + id));
        requireOwner(existing.createdBy(), userId);
        ScriptRegistryEntry script = requireScript(existing.scriptId());
        String normalized = validateAndNormalize(patch.formSchema(), script);
        return repository.update(id, new IformFormConfig(id, existing.scriptId(),
                patch.title() == null || patch.title().isBlank() ? existing.title() : patch.title(),
                normalized,
                patch.enabled() == null ? existing.enabled() : patch.enabled(),
                existing.createdBy(), null, null, null, null));
    }

    public void delete(Long id, String userId) {
        IformFormConfig existing = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("iform 配置不存在: id=" + id));
        requireOwner(existing.createdBy(), userId);
        repository.deleteById(id);
    }

    /** form_schema JSON → 类型化视图（controller execute 与保存校验共用）。 */
    public IformFormSchema parseFormSchema(String formSchemaJson) {
        try {
            Map<String, IformSlotSpec> raw = objectMapper.readValue(
                    formSchemaJson == null || formSchemaJson.isBlank()
                            ? "{}" : formSchemaJson, new TypeReference<>() {});
            return IformFormSchema.parse(raw);
        } catch (Exception e) {
            throw new IllegalStateException("iform form_schema 解析失败", e);
        }
    }

    /**
     * 解析 form_schema JSON 并校验：合法 JSON 对象；启用槽位 param 必须在脚本
     * params_schema 白名单内；fixed 槽位 fixed 值非空。返回原样 JSON（结构合法即透传）。
     */
    public String validateAndNormalize(String formSchemaJson, ScriptRegistryEntry script) {
        Map<String, IformSlotSpec> raw;
        try {
            raw = objectMapper.readValue(formSchemaJson == null || formSchemaJson.isBlank()
                    ? "{}" : formSchemaJson, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("form_schema 不是合法 JSON 对象: " + e.getMessage());
        }
        IformFormSchema schema = IformFormSchema.parse(raw);
        Set<String> allowed = paramNames(script.getParamsSchema());
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, IformSlotSpec> entry : schema.enabledSlots().entrySet()) {
            IformSlotSpec spec = entry.getValue();
            if (spec.param() == null || spec.param().isBlank()) {
                problems.add(entry.getKey() + ": 启用槽位缺少 param");
            } else if (!allowed.contains(spec.param())) {
                problems.add(entry.getKey() + ": param '" + spec.param()
                        + "' 不在脚本 params_schema 白名单内");
            }
            if (spec.isFixed() && (spec.fixed() == null || spec.fixed().isBlank())) {
                problems.add(entry.getKey() + ": fixed 槽位固定值不能为空");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
        return formSchemaJson == null || formSchemaJson.isBlank() ? "{}" : formSchemaJson;
    }

    /** 提交白名单过滤（execute 用）：仅保留启用槽位 param 集合。 */
    public Set<String> submitParamWhitelist(String formSchemaJson) {
        Set<String> out = new HashSet<>();
        for (IformSlotSpec spec : parseFormSchema(formSchemaJson).enabledSlots().values()) {
            if (spec.param() != null && !spec.param().isBlank()) {
                out.add(spec.param());
            }
        }
        return out;
    }

    /** 提交归一化结果：iform 配置 + 过滤/注入后的参数。 */
    public record NormalizedSubmit(IformFormConfig config, Map<String, Object> params) {}

    /**
     * 提交归一化（IformConfigController.execute 与 chat 直执行轨共用，2026/12/15 方案A）：
     * iform.enabled gate → scriptId 必须配置了启用的表单 → 客户端值仅保留启用槽位 param 名
     * （不信任客户端参数）→ fixed 槽位恒按配置值注入。
     */
    public NormalizedSubmit normalizeSubmit(String scriptId, Map<String, Object> clientParams) {
        if (!enabled) {
            throw new IllegalStateException("iform 功能未开启");
        }
        if (scriptId == null || scriptId.isBlank()) {
            throw new IllegalArgumentException("scriptId 不能为空");
        }
        IformFormConfig config = getByScriptId(scriptId)
                .filter(cfg -> Integer.valueOf(1).equals(cfg.enabled()))
                .orElseThrow(() -> new IllegalArgumentException("该脚本未配置启用的 iform 表单: " + scriptId));
        IformFormSchema schema = parseFormSchema(config.formSchema());
        Set<String> whitelist = submitParamWhitelist(config.formSchema());
        Map<String, Object> filtered = new LinkedHashMap<>();
        Map<String, Object> params = clientParams == null ? Map.of() : clientParams;
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            if (whitelist.contains(entry.getKey()) && entry.getValue() != null) {
                filtered.put(entry.getKey(), entry.getValue());
            }
        }
        for (IformSlotSpec spec : schema.enabledSlots().values()) {
            if (spec.isFixed() && spec.param() != null) {
                filtered.put(spec.param(), spec.fixed());
            }
        }
        return new NormalizedSubmit(config, filtered);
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
            log.warn("IformFormConfigService params_schema 解析失败: {}", e.getMessage());
        }
        return out;
    }

    private ScriptRegistryEntry requireScript(String scriptId) {
        ScriptRegistryEntry script = scriptRegistryMapper.selectByScriptId(scriptId);
        if (script == null) {
            throw new IllegalArgumentException("脚本不存在或未启用: " + scriptId);
        }
        return script;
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
