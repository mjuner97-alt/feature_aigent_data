package com.agentscopea2a.v2.qform;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 问数模块配置服务（问数方案 §4/§7.2）：slotMapping 自动识别 + params_schema 白名单 + 提交归一化。 */
class QFormModuleConfigServiceTest {

    private QFormModuleConfigRepository repository;
    private ScriptRegistryMapper scriptRegistryMapper;
    private AdminRoleService adminRoleService;
    private QFormModuleConfigService service;

    /** 质量模块整体缺陷密度脚本口径：通用五槽位惯例名齐 + 特色化日期参数。 */
    private static final String PARAMS_SCHEMA_DENSITY = """
            [
              {"name":"stat_targets","type":"string[]","required":true,"description":"统计维度"},
              {"name":"drill_dim","type":"string","required":false,"description":"下钻维度"},
              {"name":"drill_values","type":"string[]","required":false,"description":"下钻范围"},
              {"name":"time_type","type":"string","required":true,"description":"时间维度"},
              {"name":"time_value","type":"string","required":true,"description":"时间范围"},
              {"name":"stat_date","type":"string","required":false,"description":"统计日期"}
            ]""";

    /** 测试检出率口径：无下钻两参数（slotMapping 自动识别留空）。 */
    private static final String PARAMS_SCHEMA_RATE = """
            [
              {"name":"stat_targets","type":"string[]","required":true,"description":"统计维度"},
              {"name":"time_type","type":"string","required":true,"description":"时间维度"},
              {"name":"time_value","type":"string","required":true,"description":"时间范围"}
            ]""";

    private static final String METRIC_SCRIPTS = """
            [
              {"scriptId":"overall_defect_density","label":"整体缺陷密度",
               "capabilities":{"drillToPerson":true,"byDate":true,"byHalfYear":true}},
              {"scriptId":"test_detect_rate","label":"测试检出率"}
            ]""";

    private static final String FEATURE_PARAMS = """
            [
              {"param":"stat_date","label":"统计日期","control":"日期","appliesTo":["overall_defect_density"]}
            ]""";

    @BeforeEach
    void setUp() {
        repository = mock(QFormModuleConfigRepository.class);
        scriptRegistryMapper = mock(ScriptRegistryMapper.class);
        adminRoleService = mock(AdminRoleService.class);
        service = new QFormModuleConfigService(repository, scriptRegistryMapper,
                adminRoleService, new ObjectMapper(), true);
        ScriptRegistryEntry density = new ScriptRegistryEntry();
        density.setScriptId("overall_defect_density");
        density.setName("整体缺陷密度");
        density.setParamsSchema(PARAMS_SCHEMA_DENSITY);
        when(scriptRegistryMapper.selectByScriptId("overall_defect_density")).thenReturn(density);
        ScriptRegistryEntry rate = new ScriptRegistryEntry();
        rate.setScriptId("test_detect_rate");
        rate.setName("测试检出率");
        rate.setParamsSchema(PARAMS_SCHEMA_RATE);
        when(scriptRegistryMapper.selectByScriptId("test_detect_rate")).thenReturn(rate);
        when(adminRoleService.canEditConfig("admin")).thenReturn(true);
        when(adminRoleService.isAdminUserId("admin")).thenReturn(true);
        when(adminRoleService.canEditConfig("rookie")).thenReturn(false);
        when(adminRoleService.isAdminUserId("rookie")).thenReturn(false);
    }

    private QFormModuleConfig input() {
        return new QFormModuleConfig(null, "quality", "质量模块",
                METRIC_SCRIPTS, FEATURE_PARAMS, 1, null, null, null);
    }

    @Test
    void createAutoDetectsSlotMappingFromConventions() {
        when(repository.findByModuleKey("quality")).thenReturn(Optional.empty());
        when(repository.insert(any())).thenAnswer(inv -> inv.getArgument(0));

        QFormModuleConfig created = service.create(input(), "admin");
        List<QFormMetricScript> scripts = service.parseMetricScripts(created.metricScripts());
        assertEquals(2, scripts.size());
        Map<String, Object> density = scripts.get(0).slotMapping();
        assertEquals("stat_targets", density.get(QFormMetricScript.SLOT_STAT_DIM));
        assertEquals("drill_dim", density.get(QFormMetricScript.SLOT_DRILL_DIM));
        assertEquals("drill_values", density.get(QFormMetricScript.SLOT_DRILL_VALUES));
        assertEquals("time_type", density.get(QFormMetricScript.SLOT_TIME_TYPE));
        assertEquals("time_value", density.get(QFormMetricScript.SLOT_TIME_VALUE));
        // 测试检出率 params_schema 无下钻参数 → 自动识别留空（该脚本不消费此槽位）
        Map<String, Object> rate = scripts.get(1).slotMapping();
        assertEquals("stat_targets", rate.get(QFormMetricScript.SLOT_STAT_DIM));
        assertNull(rate.get(QFormMetricScript.SLOT_DRILL_DIM));
        assertNull(rate.get(QFormMetricScript.SLOT_DRILL_VALUES));
        // label 缺省取 script_registry.name；能力缺省 false
        assertEquals("测试检出率", scripts.get(1).label());
        assertFalse(scripts.get(1).capability("drillToPerson"));
        assertEquals("整体缺陷密度", scripts.get(0).label());
        assertTrue(scripts.get(0).capability("drillToPerson"));
    }

    @Test
    void periodBindingsAndFeatureTypesSurviveSaveAndSubmission() {
        ScriptRegistryEntry entry = new ScriptRegistryEntry();
        entry.setScriptId("quality");
        entry.setParamsSchema("""
                [{"name":"quarterPlan","type":"array"},{"name":"yearPlan","type":"array"},
                 {"name":"halfYearPlan","type":"array"},{"name":"timeRange","type":"array"},
                 {"name":"perName","type":"string"},{"name":"dimension","type":"array"}]""");
        when(scriptRegistryMapper.selectByScriptId("quality")).thenReturn(entry);
        when(repository.insert(any())).thenAnswer(inv -> inv.getArgument(0));
        var created = service.create(new QFormModuleConfig(null, "quality", "质量模块", """
                [{"scriptId":"quality","slotMapping":{"drillDim":"dimension","drillValues":{"按人":"perName"},
                "timeValue":{"按季度":"quarterPlan","按半年":"halfYearPlan","按年度":"yearPlan","按日期":"timeRange"}},
                "dimensionKeys":{"perName":"perNo","yearPlan":"YearPlan","halfYearPlan":"YearPlan"},
                "paramTypes":{"perName":"string","dimension":"array"}}]""", "[]", 1, null, null, null), "admin");
        var metric = service.parseMetricScripts(created.metricScripts()).get(0);
        assertFalse(metric.slotMapping().containsKey("timeType"));
        assertEquals("perNo", metric.dimensionKeys().get("perName"));
        assertEquals("array", metric.paramTypes().get("dimension"));
        when(repository.findEnabled()).thenReturn(List.of(created));
        Map<String, Object> params = Map.of("quarterPlan", List.of("2026年4季度"), "timeRange", List.of("TODAY"),
                "dimension", List.of("人员"), "perName", "001,002", "vestQuarter", "错误参数");
        var result = service.normalizeScriptParams("quality", params).params();
        assertEquals(4, result.size());
        assertEquals(List.of("TODAY"), result.get("timeRange"));
        assertEquals("001,002", result.get("perName"));
        assertFalse(result.containsKey("vestQuarter"));
    }

    @Test
    void createRejectsUnknownScriptOrParam() {
        when(repository.findByModuleKey("quality")).thenReturn(Optional.empty());
        // 脚本不存在
        QFormModuleConfig badScript = new QFormModuleConfig(null, "quality", "质量模块",
                "[{\"scriptId\":\"nope\"}]", "[]", 1, null, null, null);
        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
                () -> service.create(badScript, "admin"));
        assertTrue(e1.getMessage().contains("脚本不存在或未启用: nope"));
        // 映射参数不在白名单
        QFormModuleConfig badParam = new QFormModuleConfig(null, "quality", "质量模块",
                """
                        [{"scriptId":"test_detect_rate","slotMapping":{"drillDim":"drill_dim"}}]""",
                "[]", 1, null, null, null);
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                () -> service.create(badParam, "admin"));
        assertTrue(e2.getMessage().contains("不在脚本 params_schema 白名单内"));
    }

    @Test
    void createRejectsDuplicateScriptAndBadFeatureControl() {
        when(repository.findByModuleKey("quality")).thenReturn(Optional.empty());
        QFormModuleConfig dup = new QFormModuleConfig(null, "quality", "质量模块",
                """
                        [{"scriptId":"test_detect_rate"},{"scriptId":"test_detect_rate"}]""",
                "[]", 1, null, null, null);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.create(dup, "admin")).getMessage().contains("指标脚本重复"));
        QFormModuleConfig badControl = new QFormModuleConfig(null, "quality", "质量模块",
                "[{\"scriptId\":\"test_detect_rate\"}]",
                """
                        [{"param":"time_value","label":"x","control":"颜色选择"}]""",
                1, null, null, null);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> service.create(badControl, "admin")).getMessage().contains("control 必须是"));
        // 非编辑者拒绝
        assertThrows(IllegalStateException.class, () -> service.create(input(), "rookie"));
    }

    @Test
    void normalizeScriptParamsFiltersByMappingAndFeatures() {
        // 存量配置模拟真实保存流程：normalizeAndValidate 已自动填 slotMapping
        QFormModuleConfig normalized = service.normalizeAndValidate(input(), "admin");
        QFormModuleConfig stored = new QFormModuleConfig(1L, normalized.moduleKey(),
                normalized.title(), normalized.metricScripts(), normalized.featureParams(),
                1, "admin", null, null);
        when(repository.findEnabled()).thenReturn(List.of(stored));

        QFormModuleConfigService.NormalizedScript norm = service.normalizeScriptParams(
                "overall_defect_density",
                Map.of("stat_targets", List.of("杭州开发二部"),
                        "drill_values", List.of("质量一组", "张三"),
                        "time_type", "按版本", "time_value", "2026年12月份版本",
                        "stat_date", "2026-12-21",
                        "hacked_param", "drop-me"));
        assertEquals("整体缺陷密度", norm.label());
        // 白名单 = 槽位映射 ∪ 脚本 featureParams ∪ appliesTo 命中的模块级特色化参数
        assertEquals(List.of("杭州开发二部"), norm.params().get("stat_targets"));
        assertEquals(List.of("质量一组", "张三"), norm.params().get("drill_values"));
        assertEquals("2026-12-21", norm.params().get("stat_date"));
        assertFalse(norm.params().containsKey("hacked_param"));
        assertFalse(norm.params().containsKey("drill_dim"));

        // 不支持到人的脚本：模块级特色化参数 appliesTo 不命中 → stat_date 被剥掉
        QFormModuleConfigService.NormalizedScript rate = service.normalizeScriptParams(
                "test_detect_rate", Map.of("stat_targets", List.of("杭州开发二部"),
                        "time_type", "按版本", "time_value", "2026年12月份版本",
                        "stat_date", "2026-12-21"));
        assertFalse(rate.params().containsKey("stat_date"));
        assertEquals("测试检出率", rate.label());
    }

    @Test
    void normalizeScriptParamsRejectsUnknownScriptAndDisabledGate() {
        QFormModuleConfig stored = new QFormModuleConfig(1L, "quality", "质量模块",
                METRIC_SCRIPTS, FEATURE_PARAMS, 1, "admin", null, null);
        when(repository.findEnabled()).thenReturn(List.of(stored));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.normalizeScriptParams("nope", Map.of()));
        assertTrue(e.getMessage().contains("脚本未配置在启用的问数模块中: nope"));

        QFormModuleConfigService offService = new QFormModuleConfigService(repository,
                scriptRegistryMapper, adminRoleService, new ObjectMapper(), false);
        assertThrows(IllegalStateException.class,
                () -> offService.normalizeScriptParams("overall_defect_density", Map.of()));
    }

    @Test
    void createSerializesNormalizedScriptsAndKeepsFeatureParams() {
        when(repository.findByModuleKey("quality")).thenReturn(Optional.empty());
        when(repository.insert(any())).thenAnswer(inv -> inv.getArgument(0));
        ArgumentCaptor<QFormModuleConfig> captor = ArgumentCaptor.forClass(QFormModuleConfig.class);
        service.create(input(), "admin");
        org.mockito.Mockito.verify(repository).insert(captor.capture());
        assertEquals("quality", captor.getValue().moduleKey());
        assertEquals("admin", captor.getValue().createdBy());
        // feature_params 原样保留
        List<QFormFeatureParam> fps = service.parseFeatureParams(captor.getValue().featureParams());
        assertEquals(1, fps.size());
        assertEquals("stat_date", fps.get(0).param());
    }
}
