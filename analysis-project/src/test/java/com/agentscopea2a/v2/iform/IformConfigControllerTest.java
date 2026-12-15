package com.agentscopea2a.v2.iform;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.registry.service.ScriptDebugService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** iform 接口（iform 弹窗表单方案 §6/§9）：开关 404 + 提交白名单过滤 + fixed 注入。 */
class IformConfigControllerTest {

    private static final String FORM_SCHEMA = """
            {
              "metricScope": {"enabled": true, "param": "metric", "fixed": "整体缺陷密"},
              "statLevel": {"enabled": true, "param": "stat_level"},
              "statTarget": {"enabled": true, "param": "stat_targets"},
              "statRange": {"enabled": true, "param": "time_type"},
              "analyzeRange": {"enabled": true, "param": "time_value"},
              "compareType": {"enabled": true, "param": "compare_type"},
              "compareVersion": {"enabled": true, "param": "compare_versions"}
            }""";

    private IformFormConfigService configService;
    private ScriptRegistryMapper scriptRegistryMapper;
    private ScriptDebugService scriptDebugService;
    private IformConfigController controller;
    private IformConfigController disabledController;

    @BeforeEach
    void setUp() {
        configService = mock(IformFormConfigService.class);
        IformOptionsService optionsService = mock(IformOptionsService.class);
        scriptRegistryMapper = mock(ScriptRegistryMapper.class);
        scriptDebugService = mock(ScriptDebugService.class);
        controller = new IformConfigController(true, configService, optionsService,
                scriptRegistryMapper, scriptDebugService);
        disabledController = new IformConfigController(false, configService, optionsService,
                scriptRegistryMapper, scriptDebugService);
    }

    @Test
    void disabledFlagReturns404OnEveryEndpoint() {
        assertThrows(ResponseStatusException.class, () -> disabledController.listConfigs());
        assertThrows(ResponseStatusException.class, () -> disabledController.listEnabled());
        assertThrows(ResponseStatusException.class, () -> disabledController.getConfig("x"));
        assertThrows(ResponseStatusException.class, () -> disabledController.options("u"));
        assertThrows(ResponseStatusException.class, () -> disabledController.execute(
                new IformExecuteRequest("x", Map.of()), "u"));
        try {
            disabledController.createConfig(new IformFormConfig(null, "x", "t", "{}", 1,
                    null, null, null, null, null), "u");
        } catch (ResponseStatusException ex) {
            assertEquals(404, ex.getStatusCode().value());
            return;
        }
        throw new AssertionError("expected 404");
    }

    @Test
    void executeFiltersWhitelistAndInjectsFixed() throws Exception {
        IformFormConfig config = new IformFormConfig(1L, "overall_defect_density", "整体缺陷密的分析",
                FORM_SCHEMA, 1, "admin", null, null, null, null);
        when(configService.getByScriptId("overall_defect_density")).thenReturn(Optional.of(config));
        // normalizeSubmit 走真实归一化逻辑（白名单过滤 + fixed 注入在 service 内）
        IformFormConfigRepository realRepo = mock(IformFormConfigRepository.class);
        when(realRepo.findByScriptId("overall_defect_density")).thenReturn(Optional.of(config));
        IformFormConfigService realService = new IformFormConfigService(realRepo, scriptRegistryMapper,
                mock(com.agentscopea2a.v2.auth.service.AdminRoleService.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), true);
        when(configService.normalizeSubmit(eq("overall_defect_density"), any()))
                .thenAnswer(inv -> realService.normalizeSubmit(inv.getArgument(0), inv.getArgument(1)));
        ScriptRegistryEntry script = new ScriptRegistryEntry();
        script.setId(9L);
        script.setScriptId("overall_defect_density");
        script.setTimeoutSeconds(60);
        when(scriptRegistryMapper.selectByScriptId("overall_defect_density")).thenReturn(script);
        ScriptDebugService.DebugRun run = new ScriptDebugService.DebugRun(
                "run-1", "overall_defect_density", "RUNNING", "", "", null, null,
                null, null, null);
        when(scriptDebugService.start(eq(9L), any(), anyInt())).thenReturn(run);

        Map<String, Object> clientParams = new HashMap<>();
        clientParams.put("stat_level", "部门");
        clientParams.put("stat_targets", List.of("杭州开发三部"));
        clientParams.put("time_type", "按版本");
        clientParams.put("time_value", "2026年12月份版本");
        clientParams.put("compare_type", "环比");
        clientParams.put("compare_versions", List.of("2026年11月份版本"));
        clientParams.put("hacked_param", "should-be-dropped");

        IformExecuteResult result = controller.execute(
                new IformExecuteRequest("overall_defect_density", clientParams), "555153289");

        assertEquals("run-1", result.runId());
        org.mockito.ArgumentCaptor<Map<String, Object>> captor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(scriptDebugService).start(eq(9L), captor.capture(), eq(60));
        Map<String, Object> sent = captor.getValue();
        // fixed 槽位（metricScope）按配置固定值覆盖传参
        assertEquals("整体缺陷密", sent.get("metric"));
        // 白名单外参数被过滤
        assertTrue(!sent.containsKey("hacked_param"));
        assertEquals("部门", sent.get("stat_level"));
        assertEquals(List.of("杭州开发三部"), sent.get("stat_targets"));
    }

    @Test
    void executeRejectsMissingOrDisabledConfig() {
        when(configService.getByScriptId("no_form")).thenReturn(Optional.empty());
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.execute(new IformExecuteRequest("no_form", Map.of()), "u"));
        assertEquals(404, ex.getStatusCode().value());

        when(configService.getByScriptId("off")).thenReturn(Optional.of(new IformFormConfig(
                1L, "off", "t", FORM_SCHEMA, 0, "admin", null, null, null, null)));
        assertThrows(ResponseStatusException.class,
                () -> controller.execute(new IformExecuteRequest("off", Map.of()), "u"));
    }

    @Test
    void compareDefaultDelegatesToOptionsService() {
        IformOptionsService optionsService = mock(IformOptionsService.class);
        IformConfigController c = new IformConfigController(true, configService, optionsService,
                scriptRegistryMapper, scriptDebugService);
        when(optionsService.compareDefault("环比", "按版本", "2027年1月份版本"))
                .thenReturn(List.of("2026年12月份版本"));
        assertEquals(List.of("2026年12月份版本"),
                c.compareDefault("环比", "按版本", "2027年1月份版本"));
    }

    /** 测试内直接复用真实解析逻辑构造 IformFormSchema。 */
    private static IformFormSchema parseSchema(String json) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.Map<String, IformSlotSpec> raw = mapper.readValue(json,
                new com.fasterxml.jackson.core.type.TypeReference<>() {});
        return IformFormSchema.parse(raw);
    }
}
