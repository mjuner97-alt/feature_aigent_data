package com.agentscopea2a.v2.iform;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** iform 配置服务（iform 弹窗表单方案 §4）：保存期 params_schema 白名单校验 + 权限三段式。 */
class IformFormConfigServiceTest {

    private IformFormConfigRepository repository;
    private ScriptRegistryMapper scriptRegistryMapper;
    private AdminRoleService adminRoleService;
    private IformFormConfigService service;

    private static final String PARAMS_SCHEMA = """
            [
              {"name":"metric","type":"string","required":true,"description":"指标"},
              {"name":"stat_level","type":"string","required":true,"description":"统计层级"},
              {"name":"stat_targets","type":"string[]","required":true,"description":"统计对象"},
              {"name":"time_type","type":"string","required":true,"description":"统计范围"},
              {"name":"time_value","type":"string","required":true,"description":"分析范围"},
              {"name":"compare_type","type":"string","required":false,"description":"对比方式"},
              {"name":"compare_versions","type":"string[]","required":false,"description":"对比版本"},
              {"name":"compare_time_type","type":"string","required":false,"description":"对比范围一级轴"}
            ]""";

    private static final String FORM_SCHEMA = """
            {
              "metricScope": {"enabled": true, "param": "metric", "fixed": "整体缺陷密"},
              "statLevel": {"enabled": true, "param": "stat_level"},
              "statTarget": {"enabled": true, "param": "stat_targets"},
              "statRange": {"enabled": true, "param": "time_type"},
              "analyzeRange": {"enabled": true, "param": "time_value"},
              "compareType": {"enabled": true, "param": "compare_type"},
              "compareVersion": {"enabled": true, "param": "compare_versions"},
              "compareTimeType": {"enabled": true, "param": "compare_time_type"}
            }""";

    @BeforeEach
    void setUp() {
        repository = mock(IformFormConfigRepository.class);
        scriptRegistryMapper = mock(ScriptRegistryMapper.class);
        adminRoleService = mock(AdminRoleService.class);
        service = new IformFormConfigService(repository, scriptRegistryMapper,
                adminRoleService, new ObjectMapper(), true);
        ScriptRegistryEntry script = new ScriptRegistryEntry();
        script.setScriptId("overall_defect_density");
        script.setParamsSchema(PARAMS_SCHEMA);
        script.setEnabled(1);
        when(scriptRegistryMapper.selectByScriptId("overall_defect_density")).thenReturn(script);
        when(adminRoleService.canEditConfig("admin")).thenReturn(true);
        when(adminRoleService.isAdminUserId("admin")).thenReturn(true);
        when(adminRoleService.canEditConfig("rookie")).thenReturn(false);
        when(adminRoleService.isAdminUserId("rookie")).thenReturn(false);
    }

    private IformFormConfig input() {
        return new IformFormConfig(null, "overall_defect_density", "整体缺陷密的分析",
                FORM_SCHEMA, 1, null, null, null, null, null);
    }

    @Test
    void createValidatesSlotsAgainstParamsSchema() {
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.empty());
        when(repository.insert(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> inv.getArgument(0));

        IformFormConfig created = service.create(input(), "admin");

        assertEquals("overall_defect_density", created.scriptId());
        assertEquals("admin", created.createdBy());
        assertEquals(1, created.enabled());
    }

    @Test
    void createRejectsParamOutsideSchemaWhitelist() {
        String badSchema = FORM_SCHEMA.replace("\"param\": \"metric\"", "\"param\": \"not_exist\"");
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.empty());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.create(new IformFormConfig(null, "overall_defect_density", "标题",
                        badSchema, 1, null, null, null, null, null), "admin"));
        assertTrue(ex.getMessage().contains("不在脚本 params_schema 白名单内"));
    }

    @Test
    void createRejectsFixedSlotWithBlankValue() {
        String badSchema = FORM_SCHEMA.replace("\"fixed\": \"整体缺陷密\"", "\"fixed\": \"\"");
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.empty());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.create(new IformFormConfig(null, "overall_defect_density", "标题",
                        badSchema, 1, null, null, null, null, null), "admin"));
        assertTrue(ex.getMessage().contains("固定值不能为空"));
    }

    @Test
    void createRejectsDuplicateScriptIdAndMissingScript() {
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.of(input()));
        assertThrows(IllegalArgumentException.class, () -> service.create(input(), "admin"));

        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.empty());
        when(scriptRegistryMapper.selectByScriptId(anyString())).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.create(input(), "admin"));
    }

    @Test
    void createRejectsNonEditor() {
        assertThrows(IllegalStateException.class, () -> service.create(input(), "rookie"));
        assertThrows(IllegalStateException.class, () -> service.create(input(), null));
    }

    @Test
    void updateRejectsNonOwnerNonAdmin() {
        IformFormConfig existing = new IformFormConfig(7L, "overall_defect_density", "标题",
                FORM_SCHEMA, 1, "someone-else", null, null, null, null);
        when(repository.findById(7L)).thenReturn(Optional.of(existing));

        assertThrows(IllegalStateException.class,
                () -> service.update(7L, input(), "rookie"));
    }

    @Test
    void submitParamWhitelistOnlyEnabledSlots() {
        var whitelist = service.submitParamWhitelist(FORM_SCHEMA);
        assertTrue(whitelist.contains("metric"));
        assertTrue(whitelist.contains("stat_targets"));
        assertTrue(whitelist.contains("compare_time_type"));
        assertEquals(8, whitelist.size());

        var narrowed = service.submitParamWhitelist(FORM_SCHEMA
                .replace("\"compareVersion\": {\"enabled\": true", "\"compareVersion\": {\"enabled\": false"));
        assertFalse(narrowed.contains("compare_versions"));
    }

    @Test
    void parseFormSchemaDegradesMissingSlotsToDisabled() {
        IformFormSchema schema = service.parseFormSchema(
                "{\"metricScope\": {\"enabled\": true, \"param\": \"metric\", \"fixed\": \"整体缺陷密\"}}");
        assertTrue(schema.metricScope().enabled());
        assertFalse(schema.statLevel().enabled());
        assertFalse(schema.compareVersion().enabled());
    }

    // ==================== normalizeSubmit（chat 直执行轨共用口径） ====================

    @Test
    void normalizeSubmitRejectsWhenDisabled() {
        IformFormConfigService disabled = new IformFormConfigService(repository, scriptRegistryMapper,
                adminRoleService, new ObjectMapper(), false);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> disabled.normalizeSubmit("overall_defect_density", java.util.Map.of()));
        assertTrue(ex.getMessage().contains("iform 功能未开启"));
    }

    @Test
    void normalizeSubmitWhitelistFiltersAndInjectsFixed() {
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.of(input()));

        var sub = service.normalizeSubmit("overall_defect_density", java.util.Map.of(
                "stat_level", "部门",
                "stat_targets", java.util.List.of("杭州开发一部"),
                "compare_time_type", "按季度",
                "hacked_param", "should-drop"));

        assertEquals("整体缺陷密的分析", sub.config().title());
        assertEquals("部门", sub.params().get("stat_level"));
        assertEquals(java.util.List.of("杭州开发一部"), sub.params().get("stat_targets"));
        // 对比范围跨轴参数 (2026/12/16 拍板) 经白名单透传
        assertEquals("按季度", sub.params().get("compare_time_type"));
        assertFalse(sub.params().containsKey("hacked_param"));
        // fixed 槽位恒按配置注入
        assertEquals("整体缺陷密", sub.params().get("metric"));
    }

    @Test
    void normalizeSubmitRejectsMissingOrDisabledConfig() {
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.empty());
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> service.normalizeSubmit("overall_defect_density", java.util.Map.of()));
        assertTrue(missing.getMessage().contains("未配置启用的 iform 表单"));

        IformFormConfig off = new IformFormConfig(1L, "overall_defect_density", "标题",
                FORM_SCHEMA, 0, null, null, null, null, null);
        when(repository.findByScriptId("overall_defect_density")).thenReturn(Optional.of(off));
        assertThrows(IllegalArgumentException.class,
                () -> service.normalizeSubmit("overall_defect_density", java.util.Map.of()));
    }
}
