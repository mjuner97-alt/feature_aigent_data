package com.agentscopea2a.v2.iform;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.registry.service.ScriptDebugService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * Python 脚本分析弹窗表单（iform）REST 接口（iform 弹窗表单方案 §6/§9）。
 *
 * <p>模式 A（独立入口 + 独立执行通道）：不动直接执行链路；执行复用
 * {@link ScriptDebugService}（脚本调试同通道，SSE 事件端点也复用
 * {@code /api/script-registry/debug/{runId}/events}）。
 *
 * <p>开关 {@code iform.enabled}（默认 false）：关闭时全部接口 404。
 * 写操作 canEditConfig + owner 三段式；读/执行登录用户即可（与脚本 debug 同口径）。
 */
@RestController
@RequestMapping("/api/iform")
@CrossOrigin(origins = "*", maxAge = 3600)
public class IformConfigController {

    private static final Logger log = LoggerFactory.getLogger(IformConfigController.class);

    private final boolean enabled;
    private final IformFormConfigService configService;
    private final IformOptionsService optionsService;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final ScriptDebugService scriptDebugService;

    public IformConfigController(
            @Value("${iform.enabled:false}") boolean enabled,
            IformFormConfigService configService,
            IformOptionsService optionsService,
            ScriptRegistryMapper scriptRegistryMapper,
            ScriptDebugService scriptDebugService) {
        this.enabled = enabled;
        this.configService = configService;
        this.optionsService = optionsService;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.scriptDebugService = scriptDebugService;
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "iform 功能未开启");
        }
    }

    // ==================== 配置 CRUD（配置广场「Python 脚本分析配置」页） ====================

    @GetMapping("/configs")
    public List<IformFormConfig> listConfigs() {
        requireEnabled();
        return configService.list();
    }

    /** 聊天页「分析表单」入口下拉：enabled 配置清单。 */
    @GetMapping("/enabled")
    public List<IformFormConfig> listEnabled() {
        requireEnabled();
        return configService.listEnabled();
    }

    @GetMapping("/config")
    public IformFormConfig getConfig(@RequestParam(name = "scriptId") String scriptId) {
        requireEnabled();
        return configService.getByScriptId(scriptId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "该脚本未配置 iform 表单"));
    }

    @PostMapping("/config")
    public IformFormConfig createConfig(@RequestBody IformFormConfig input,
                                        @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        return configService.create(input, userId);
    }

    @PutMapping("/config")
    public IformFormConfig updateConfig(@RequestParam(name = "id") Long id,
                                        @RequestBody IformFormConfig patch,
                                        @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        return configService.update(id, patch, userId);
    }

    @DeleteMapping("/config")
    public void deleteConfig(@RequestParam(name = "id") Long id,
                             @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        configService.delete(id, userId);
    }

    // ==================== 表单选项与默认值（方案 §6.1） ====================

    @GetMapping("/options")
    public IformOptionsService.IformOptions options(
            @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        return optionsService.options(userId);
    }

    /** 对比方式默认值：按选中统计范围的具体值前移（环比=上一档/同比=去年同期）。 */
    @GetMapping("/compare-default")
    public List<String> compareDefault(@RequestParam(name = "compareType") String compareType,
                                       @RequestParam(name = "statRange") String statRange,
                                       @RequestParam(name = "analyzeRange") String analyzeRange) {
        requireEnabled();
        return optionsService.compareDefault(compareType, statRange, analyzeRange);
    }

    /** 统计层级切换时的统计对象默认值（研发部=Q10 全清单；部门/小组/产品线/应用=台账本人归属）。 */
    @GetMapping("/target-default")
    public List<String> targetDefault(@RequestParam(name = "level") String level,
                                      @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        return optionsService.personTargetDefaults(userId, level);
    }

    // ==================== 提交执行（方案 §6.2） ====================

    @PostMapping("/execute")
    public IformExecuteResult execute(@RequestBody IformExecuteRequest request,
                                      @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        if (request == null || request.scriptId() == null || request.scriptId().isBlank()) {
            throw new IllegalArgumentException("scriptId 不能为空");
        }
        IformFormConfig config = configService.getByScriptId(request.scriptId())
                .filter(cfg -> Integer.valueOf(1).equals(cfg.enabled()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "该脚本未配置启用的 iform 表单"));

        // 白名单过滤 + fixed 槽位注入已收敛到 normalizeSubmit（与 chat 直执行轨共用口径）
        Map<String, Object> filtered = configService.normalizeSubmit(request.scriptId(),
                request.params()).params();

        ScriptRegistryEntry script = scriptRegistryMapper.selectByScriptId(request.scriptId());
        if (script == null || script.getId() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "脚本不存在或未启用: " + request.scriptId());
        }
        log.info("Iform execute: user={} scriptId={} params={}", userId, request.scriptId(),
                filtered.keySet());
        ScriptDebugService.DebugRun run = scriptDebugService.start(script.getId(), filtered,
                script.getTimeoutSeconds() == null ? 60 : script.getTimeoutSeconds());
        return new IformExecuteResult(run.runId(), run.scriptId(), run.status());
    }
}
