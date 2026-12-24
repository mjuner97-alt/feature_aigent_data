package com.agentscopea2a.v2.qform;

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

import java.util.Arrays;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

/**
 * Python 脚本问数弹窗表单（qform）REST 接口（问数方案 §7/§9）。
 *
 * <p>配置 CRUD（配置广场「Python 脚本问数配置」页）+ 表单选项默认值。
 * 提交不走本 controller——问数走 chat scripts 数组直执行轨（方案 §7.2）。
 *
 * <p>开关 {@code qform.enabled}（默认 false）：关闭时全部接口 404。
 * 写操作 canEditConfig + owner 三段式；读登录用户即可（同 iform 口径）。
 */
@RestController
@RequestMapping("/api/qform")
@CrossOrigin(origins = "*", maxAge = 3600)
public class QFormConfigController {

    private static final Logger log = LoggerFactory.getLogger(QFormConfigController.class);

    private final boolean enabled;
    private final QFormModuleConfigService configService;
    private final QFormOptionsService optionsService;

    public QFormConfigController(
            @Value("${qform.enabled:false}") boolean enabled,
            QFormModuleConfigService configService,
            QFormOptionsService optionsService) {
        this.enabled = enabled;
        this.configService = configService;
        this.optionsService = optionsService;
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "qform 功能未开启");
        }
    }

    // ==================== 模块配置 CRUD（配置广场「Python 脚本问数配置」页） ====================

    /** 全量模块列表（含禁用，配置页用）。 */
    @GetMapping("/modules")
    public List<QFormModuleConfig> listModules() {
        requireEnabled();
        return configService.list();
    }

    /** 聊天页「问数表单」入口下拉：启用模块清单。 */
    @GetMapping("/modules-enabled")
    public List<QFormModuleConfig> listEnabledModules() {
        requireEnabled();
        return configService.listEnabled();
    }

    @GetMapping("/config")
    public QFormModuleConfig getConfig(@RequestParam(name = "moduleKey") String moduleKey) {
        requireEnabled();
        return configService.getByModuleKey(moduleKey)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "问数模块不存在: " + moduleKey));
    }

    @PostMapping("/config")
    public QFormModuleConfig createConfig(@RequestBody QFormModuleConfig input,
                                          @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        return configService.create(input, userId);
    }

    @PutMapping("/config")
    public QFormModuleConfig updateConfig(@RequestParam(name = "id") Long id,
                                          @RequestBody QFormModuleConfig patch,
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

    // ==================== 表单选项与默认值（方案 §7.1） ====================

    /**
     * 选项与默认值（按 userId 算统计维度默认、按已选部门域算下钻选项域）。
     * 下钻选项随 statDim 惰性刷新：前端统计维度变化时带 statDim=部门A,部门B 重拉。
     */
    @GetMapping("/options")
    public QFormOptionsService.QFormOptions options(
            @RequestParam(name = "moduleKey", required = false) String moduleKey,
            @RequestParam(name = "statDim", required = false) String statDim,
            @RequestHeader("X-User-Id") String userId) {
        requireEnabled();
        Set<String> requestedKeys = new HashSet<>();
        if (moduleKey != null && !moduleKey.isBlank()) {
            var module = configService.getByModuleKey(moduleKey)
                    .filter(cfg -> Integer.valueOf(1).equals(cfg.enabled()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "问数模块不存在或未启用: " + moduleKey));
            // 仅发送当前模块实际使用的下钻、快照和特色参数枚举。
            requestedKeys.add("timeRange");
            var features = configService.parseFeatureParams(module.featureParams());
            for (var script : configService.parseMetricScripts(module.metricScripts())) {
                var keys = script.dimensionKeys();
                if (keys == null) continue;
                requestedKeys.add("dimension");
                requestedKeys.add("drillDown");
                for (var feature : features) {
                    String key = keys.get(feature.param());
                    if (key != null) requestedKeys.add(key);
                }
            }
        }
        List<String> statDimParam = statDim == null || statDim.isBlank()
                ? List.of() : Arrays.asList(statDim.split(","));
        log.info("QForm options: user={} moduleKey={} statDim={}", userId, moduleKey, statDimParam);
        return optionsService.options(userId, statDimParam, requestedKeys);
    }
}
