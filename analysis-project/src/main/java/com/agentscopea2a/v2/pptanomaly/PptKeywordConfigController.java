package com.agentscopea2a.v2.pptanomaly;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.v2.auth.controller.AuthController;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import org.springframework.dao.DuplicateKeyException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Comparator;
import java.time.LocalDateTime;
import com.agentscopea2a.config.datasource.GaussConfig;
import org.springframework.transaction.annotation.Transactional;
import org.apache.ibatis.annotations.AutomapConstructor;
import java.util.Set;

/** 例会材料配置接口，提供材料类型、板块、标题和部门关键字的查询及维护。查询要求登录，写入按配置类别校验。 */
@RestController
@RequestMapping("/api/ppt-anomaly/keyword-config")
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptKeywordConfigController {
    private static final Set<String> KINDS = Set.of("material-type", "department", "scope", "section", "contact");
    private static final Set<String> MODES = PptAnomalyService.CONFIGURABLE_PAGE_MODES;
    private static final String KEYWORD_HEADER = "匹配关键字";
    private static final String LEGACY_KEYWORD_HEADER = "匹配关键词";
    private static final String DEPARTMENT_HEADER = "部门";
    private static final String HANDLER_IDS_HEADER = "经办人统一认证号";
    private static final int HANDLER_ID_LIMIT = 128;
    private static final int CONFIG_NAME_LIMIT = 512;
    private static final String MATERIAL_TYPE_IN_USE = "该材料类型仍被部门关键字引用。请到「部门关键字配置」调整关联后再删除。";
    private static final int CONFIG_TARGET_LIMIT = 2048;
    private final PptAnomalyMapper persistence;
    private final PptConfigMaterialTypes configTypes;
    private final DeveloperPlPersonInfoMapper people;
    private final PptFeedbackNotifier notifier;
    private final PptAnomalyService service;

    /** 装配标题配置、部门权限及通知补发依赖。 */
    public PptKeywordConfigController(PptAnomalyMapper persistence, DeveloperPlPersonInfoMapper people,
                                      PptFeedbackNotifier notifier, PptAnomalyService service) {
        this.persistence = persistence;
        this.configTypes = new PptConfigMaterialTypes(persistence);
        this.people = people;
        this.notifier = notifier;
        this.service = service;
    }

    /** 配置读取对所有登录用户开放。 */
    @ModelAttribute
    public void requireUser(@SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        PptAnomalyController.requireUser(userId);
    }

    /** 配置记录及其识别范围参数和维护时间。 */
    public record Entry(Long id, String name, String target, Double upperLimitRatio, Integer firstRow, Integer lastRow,
                        LocalDateTime createdAt, LocalDateTime updatedAt, List<String> handlerUserIds,
                        List<String> materialTypes) {
        @AutomapConstructor
        public Entry(Long id, String name, String target, Double upperLimitRatio, Integer firstRow, Integer lastRow,
                     LocalDateTime createdAt, LocalDateTime updatedAt) {
            this(id, name, target, upperLimitRatio, firstRow, lastRow, createdAt, updatedAt, null, null);
        }
        /** 构造配置记录，兼容包含或省略维护时间的输入。 */
        public Entry(Long id, String name, String target, Double upperLimitRatio, Integer firstRow, Integer lastRow) {
            this(id, name, target, upperLimitRatio, firstRow, lastRow, null, null);
        }
    }
    /** 配置记录的分页结果。 */
    public record Page(List<Entry> items, long total, List<PptAnomalyMapper.MaterialReminderSettings> reminderSettings,
                       Map<Long, List<PptAnomalyMapper.ReminderWindow>> reminderWindows,
                       Map<Long, List<Handler>> departmentHandlers, Map<Long, String> sectionModes,
                       Map<Long, PptNotificationExtras.Fields> notificationFields) {}
    /** 标题及其板块、解析模式和联系人组合信息。 */
    public record TitleRow(String name, Entry section, Entry scope, Entry contact, String ownerName, String materialType, List<String> materialTypes) {}
    /** 标题配置的分页查询结果。 */
    public record TitlePage(List<TitleRow> items, long total) {}

    /** 返回标题关联配置的最近更新时间，用于列表倒序展示。 */
    private static LocalDateTime titleUpdatedAt(TitleRow row) {
        var sectionTime = row.section() == null ? null : row.section().updatedAt();
        var scopeTime = row.scope() == null ? null : row.scope().updatedAt();
        if (sectionTime == null) return scopeTime;
        if (scopeTime == null) return sectionTime;
        return sectionTime.isAfter(scopeTime) ? sectionTime : scopeTime;
    }
    /** 标题名称、板块、解析规则及联系人维护请求。 */
    public record TitleEdit(String originalName, String name, String section, String scope, String owner,
                            Double upperLimitRatio, Integer firstRow, Integer lastRow, List<String> handlerUserIds,
                            List<PptScanRule> scanRules, String materialType, List<String> materialTypes) {}
    public record RecognitionSettings(String scope, Double upperLimitRatio, Integer firstRow, Integer lastRow,
                                      List<PptScanRule> scanRules) {}
    /** 经办人的部门、姓名及认证号展示数据。 */
    public record Handler(String department, String name, String userId) {}
    /** 一个标题明细分组及其链接集合。 */
    public record Detail(String name, List<DetailLink> links) {}
    /** 标题明细下的一条链接名称及 HTTP 地址。 */
    public record DetailLink(String name, String url) {}

    /** 读取已配置标题的扫描规则，供查看和编辑页面使用。 */
    @GetMapping("/scan-rules")
    public List<PptScanRule> scanRules(@RequestParam(defaultValue = "") String materialType, @RequestParam String title) {
        long typeId = scopeId(materialType);
        requireConfiguredTitle(title, typeId);
        return rulesForTitle(title, typeId);
    }

    public record ReminderSettings(boolean enabled, String cutoff, int intervalMinutes, Integer weeklyStartMinute,
                                   Integer weeklyEndMinute, Boolean notificationEnabled,
                                   List<PptAnomalyMapper.ReminderWindow> windows) {}

    /** 材料类型支持的板块归属模式：标题预设（默认）与章节归属。 */
    static final Set<String> SECTION_MODES = Set.of("TITLE", "CHAPTER", "NONE");

    public record MaterialTypeEdit(String name, ReminderSettings reminder, List<PptAnomalyMapper.MaterialIgnoreRule> ignoreRules,
                                   String sectionMode, PptNotificationExtras.Fields notificationFields) {}
    public record NotificationSwitches(Boolean enabled, Boolean notificationEnabled) {}

    /** 返回材料反馈的提醒时间、周期及开关配置。 */
    @GetMapping("/material-types/{id}/feedback-reminder-settings")
    public ReminderSettings feedbackReminderSettings(@PathVariable long id) {
        var settings = persistence.feedbackReminderSettings(id);
        if (settings == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "材料类型不存在");
        return new ReminderSettings(settings.enabled(), settings.cutoff(), settings.intervalMinutes(),
                settings.weeklyStartMinute(), settings.weeklyEndMinute(), settings.notificationEnabled(),
                reminderWindows(List.of(id)).getOrDefault(id, List.of()));
    }

    /** 校验并保存提醒配置。 */
    @PutMapping("/material-types/{id}/feedback-reminder-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveFeedbackReminderSettings(@PathVariable long id,
            @RequestBody ReminderSettings settings,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite("material-type", id, null, editor);
        saveReminderSettings(id, settings);
    }

    /** 更新材料类型的自动通知和逾期提醒开关。 */
    @PatchMapping("/material-types/{id}/feedback-reminder-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateNotificationSwitches(@PathVariable long id, @RequestBody NotificationSwitches switches,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite("material-type", id, null, editor);
        if (switches.enabled() == null && switches.notificationEnabled() == null) throw bad("请选择要修改的通知开关");
        requireRow(persistence.updateNotificationSwitches(id, switches.enabled(), switches.notificationEnabled()));
    }

    /** 创建材料类型以及对应的通知与识别配置。 */
    @PostMapping("/material-types")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void createMaterialType(@RequestBody MaterialTypeEdit body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        saveMaterialType(null, body, editor);
    }

    /** 编辑材料类型及其通知、提醒和识别配置。 */
    @PutMapping("/material-types/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void updateMaterialType(@PathVariable long id, @RequestBody MaterialTypeEdit body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        saveMaterialType(id, body, editor);
    }

    /** 在材料类型写入过程中同步保存其关联配置。 */
    private void saveMaterialType(Long id, MaterialTypeEdit body, String editor) {
        requireConfigWrite("material-type", id, null, editor);
        String name = required(body.name(), CONFIG_NAME_LIMIT);
        save("material-type", id, new Entry(id, name, name, null, null, null));
        long typeId = id == null ? persistence.materialTypeConfigId(name) : id;
        // 板块归属模式：标题预设写回 NULL，存量材料类型零回填。
        String sectionMode = body.sectionMode() == null || body.sectionMode().isBlank()
                ? "TITLE" : body.sectionMode().strip().toUpperCase(Locale.ROOT);
        if (!SECTION_MODES.contains(sectionMode)) throw bad("板块归属模式无效");
        if (id != null && "NONE".equals(sectionMode)) {
            // save() 已锁定当前材料类型，与新增板块的校验互斥。
            PptConfigMaterialTypes.requireSingleBoard(persistence.sections(typeId), List.of());
        }
        saveReminderSettings(typeId, body.reminder());
        requireRow(persistence.updateMaterialTypeSectionMode(typeId, "TITLE".equals(sectionMode) ? null : sectionMode));
        if (body.notificationFields() != null) {
            requireRow(persistence.updateMaterialTypeNotificationFields(typeId, body.notificationFields().mask()));
        }
        if (body.ignoreRules() != null) service.replaceMaterialIgnoreRules(name, body.ignoreRules());
    }

    /** 读取全部材料类型的板块归属模式，供板块配置的章节序号维护使用。 */
    @GetMapping("/material-types/section-modes")
    public Map<String, String> materialTypeSectionModes() {
        var modes = new LinkedHashMap<String, String>();
        for (var row : persistence.materialTypeSectionModes()) {
            modes.put(row.name(), displaySectionMode(row.sectionMode()));
        }
        return modes;
    }

    /** 将缺省的板块归属模式转换为前端显示值。 */
    private static String displaySectionMode(String storedMode) {
        return storedMode != null && SECTION_MODES.contains(storedMode) ? storedMode : "TITLE";
    }

    /** 读取材料类型可用的逾期提醒时段。 */
    private Map<Long, List<PptAnomalyMapper.ReminderWindow>> reminderWindows(List<Long> ids) {
        if (ids.isEmpty()) return Map.of();
        Map<Long, List<PptAnomalyMapper.ReminderWindow>> result = new HashMap<>();
        for (var row : persistence.materialReminderWindows(ids)) {
            result.computeIfAbsent(row.configId(), key -> new ArrayList<>()).add(row.window());
        }
        return result;
    }

    /** 持久化提醒开关、间隔和各提醒时段。 */
    private void saveReminderSettings(long id, ReminderSettings settings) {
        if (settings == null) throw bad("请填写提醒设置");
        if (settings.cutoff() == null || !settings.cutoff().matches("([01][0-9]|2[0-3]):[0-5][0-9]")
                || !java.time.LocalTime.parse(settings.cutoff()).isAfter(java.time.LocalTime.of(10, 0))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "提醒截止时间须为 10:01 至 23:59");
        }
        if (settings.intervalMinutes() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "提醒间隔须为正整数分钟");
        }
        Integer start = settings.weeklyStartMinute();
        Integer end = settings.weeklyEndMinute();
        if ((start != null || end != null)
                && (start == null || end == null || start < 0 || start >= 10080
                    || end < 0 || end >= 10080)) {
            throw bad("请选择有效的通知开始和结束时间");
        }
        if (start != null && start >= end) throw bad("开始时间必须早于结束时间");
        var windows = settings.windows();
        if (windows != null) validateReminderWindows(windows);
        requireRow(persistence.updateFeedbackReminderSettings(id, new PptAnomalyMapper.FeedbackReminderSettings(
                settings.enabled(), settings.cutoff(), settings.intervalMinutes(), start, end, settings.notificationEnabled())));
        if (windows != null) {
            persistence.deleteReminderWindows(id);
            if (!windows.isEmpty()) persistence.insertReminderWindows(id, windows);
        }
    }

    /** 校验提醒时段的边界和重叠情况。 */
    private static void validateReminderWindows(List<PptAnomalyMapper.ReminderWindow> windows) {
        for (var window : windows) {
            if (window == null || window.startMinute() == null || window.endMinute() == null) {
                throw bad("请填写完整逾期提醒时段");
            }
            int start = window.startMinute();
            int end = window.endMinute();
            int limit = window.daily() ? 1440 : 10080;
            if (start < 0 || start >= limit || end < 0 || end >= limit) {
                throw bad("请选择有效的通知开始和结束时间");
            }
            if (start >= end) throw bad("开始时间必须早于结束时间");
            if (window.daily() != windows.get(0).daily()) throw bad("请选择统一的逾期提醒周期");
        }
        var sorted = windows.stream().sorted(Comparator.comparingInt(PptAnomalyMapper.ReminderWindow::startMinute)).toList();
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).startMinute() < sorted.get(i - 1).endMinute()) throw bad("逾期提醒时段不能重叠，请调整后再保存");
        }
    }

    /** 读取材料类型的忽略规则。 */
    @GetMapping("/material-types/{materialType}/ignore-rules")
    public List<PptAnomalyMapper.MaterialIgnoreRule> materialIgnoreRules(@PathVariable String materialType) {
        return service.materialIgnoreRules(materialType);
    }

    /** 校验并替换指定材料类型的忽略规则。 */
    @PutMapping("/material-types/{materialType}/ignore-rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void saveMaterialIgnoreRules(@PathVariable String materialType,
            @RequestBody List<PptAnomalyMapper.MaterialIgnoreRule> rules,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        if (!service.canManageAllConfigurations(editor)) PptAnomalyController.requireProductDepartment(editor, people);
        service.replaceMaterialIgnoreRules(materialType, rules);
    }

    public record DepartmentIgnoreSettings(boolean custom, List<PptAnomalyMapper.DepartmentIgnoreRule> rules) {}
    public record DepartmentSettings(List<String> supervisorIds, DepartmentIgnoreSettings ignoreSettings, String feedbackUrl) {}
    public record DepartmentPreferences(List<String> customRules, List<String> keywordHandlers) {}
    public record KeywordHandlerSwitch(boolean enabled) {}

    /** 读取部门的关键字经办人开关与忽略规则偏好。 */
    @GetMapping("/departments/preferences")
    public DepartmentPreferences departmentPreferences() {
        return new DepartmentPreferences(persistence.departmentIgnoreRuleOverrides(), persistence.keywordHandlerDepartments());
    }

    /** 设置部门是否采用关键字经办人分派。 */
    @PatchMapping("/departments/keyword-handlers")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void setDepartmentKeywordHandlers(@RequestParam String department, @RequestBody KeywordHandlerSwitch setting,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        if (setting.enabled()) persistence.enableDepartmentKeywordHandlers(name);
        else persistence.disableDepartmentKeywordHandlers(name);
    }

    /** 保存部门配置编辑器提交的维护内容。 */
    @PutMapping("/departments/settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveDepartmentSettings(@RequestParam String department, @RequestBody DepartmentSettings settings,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        var selected = PptAnomalyController.recipientIds(settings.supervisorIds());
        if (!selected.isEmpty() && !service.configDirectoryDepartments().contains(name)) {
            throw bad("督办部门必须是人员台账中的部门");
        }
        service.replaceFeedbackSupervisors(selected, List.of(name), editor);
        replaceDepartmentIgnoreRules(name, settings.ignoreSettings());
    }

    /** 删除部门的自定义设置。 */
    @DeleteMapping("/departments/settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void deleteDepartmentSettings(@RequestParam String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        service.replaceFeedbackSupervisors(List.of(), List.of(name), editor);
        persistence.deleteDepartmentIgnoreRules(name);
        persistence.disableDepartmentKeywordHandlers(name);
    }

    /** 部门配置行及其督办人、忽略规则和关键字经办人开关。 */
    public record ScopedDepartmentSettings(String materialType, String department,
            List<PptAnomalyService.DirectoryPerson> supervisors, DepartmentIgnoreSettings ignoreSettings,
            boolean keywordHandlers, String feedbackUrl, boolean supervisorNotification) {}

    /** 组装指定材料类型下各部门的独立配置。 */
    @GetMapping("/departments/material-settings")
    public List<ScopedDepartmentSettings> scopedDepartmentSettings() {
        return service.scopedDepartmentSettings();
    }

    /** 保存材料类型与部门组合下的督办人、规则和反馈地址。 */
    @PutMapping("/departments/material-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveScopedDepartmentSettings(@RequestParam String materialType, @RequestParam String department,
            @RequestBody DepartmentSettings settings,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        var ids = PptAnomalyController.recipientIds(settings.supervisorIds());
        if (!ids.isEmpty() && !service.configDirectoryDepartments().contains(name)) {
            throw bad("督办部门必须是人员台账中的部门");
        }
        if (!service.ledgerPeople(ids).keySet().containsAll(ids)) throw bad("请选择人员台账中的督办人");
        var rules = normalizeDepartmentIgnoreRules(name, settings.ignoreSettings());
        String feedbackUrl = null;
        boolean updateFeedbackUrl = settings.feedbackUrl() != null;
        if (updateFeedbackUrl) {
            if (!PptNotificationExtras.Fields.fromMask(persistence.materialTypeNotificationFields(typeId)).feedbackAddress()) {
                throw bad("请先在材料类型配置中勾选云文档反馈地址");
            }
            try {
                feedbackUrl = PptMaterialDetailUrls.normalize(settings.feedbackUrl(), "云文档反馈地址");
            } catch (IllegalArgumentException e) {
                throw bad(e.getMessage());
            }
        }
        service.saveScopedDepartmentSettings(typeId, name, ids, settings.ignoreSettings().custom(), rules,
                feedbackUrl, updateFeedbackUrl);
    }

    /** 更新一个材料类型下该部门的关键字经办人开关。 */
    @PatchMapping("/departments/material-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void switchScopedDepartmentKeywordHandlers(@RequestParam String materialType, @RequestParam String department,
            @RequestBody KeywordHandlerSwitch setting,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        requireRow(persistence.switchScopedDepartmentKeywordHandlers(typeId, name, setting.enabled()));
    }

    /** 部门是否接收逾期催复邮件，独立于经办人分配设置。 */
    public record SupervisorNotificationSwitch(boolean enabled) {}

    /**
     * 保存部门催办通知开关，成功返回 204，权限不足或配置不存在时拒绝更新。
     * @param materialType 材料类型名称
     * @param department 部门名称
     * @param setting 是否允许该部门接收催办通知
     * @param editor 当前登录的维护人
     */
    @PatchMapping("/departments/material-settings/supervisor-notification")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void switchSupervisorNotification(@RequestParam String materialType, @RequestParam String department,
            @RequestBody SupervisorNotificationSwitch setting,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        requireRow(persistence.switchSupervisorNotification(typeId, name, setting.enabled()));
    }

    /** 删除指定材料类型与部门组合的设置。 */
    @DeleteMapping("/departments/material-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void deleteScopedDepartmentSettings(@RequestParam String materialType, @RequestParam String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        requireRow(persistence.deleteScopedDepartmentSettings(typeId, name));
    }

    /** 锁定材料类型的部门配置维护范围。 */
    private String lockDepartmentSettings(String department, String editor) {
        String name = required(department, CONFIG_NAME_LIMIT);
        // 与督办人编辑共用配置行锁，保证部门权限校验和写入使用同一版本的督办关系。
        persistence.feedbackSupervisorConfig(true);
        service.configDepartmentAccess(editor).requireMaintenance(name);
        return name;
    }

    /** 板块配置页按材料类型及部门维护归属和兜底人员。 */
    public record DepartmentRoutingEdit(String sectionMode, String handlerSource, List<String> presetHandlers,
                                        Map<String, List<String>> boardHandlers) {}

    public record BoardHandlerPerson(String userId, String name, String department, List<String> personDepartments,
                                     boolean active) {}
    public record BoardHandlerList(String handlerSource, boolean switchesSource, List<BoardHandlerPerson> handlers) {}
    public record BoardHandlerGroup(String department, BoardHandlerList list) {}
    public record BoardHandlerEdit(String userId, boolean add, String handlerSource, boolean switchSource,
                                   List<String> userIds) {
        public BoardHandlerEdit(String userId, boolean add, String handlerSource, boolean switchSource) {
            this(userId, add, handlerSource, switchSource, null);
        }
    }

    private record BoardHandlerScope(String board, String defaultMode, Map<String, Long> boardIds) {
        BoardHandlerContext context(PptDepartmentRouting.Policy rule) {
            String defaultSource = "NONE".equals(defaultMode) ? "PRESET" : "BOARD";
            var active = rule == null ? new PptDepartmentRouting.Policy(defaultMode, defaultSource, List.of(), Map.of()) : rule;
            String source = "TITLE".equals(active.sectionMode()) || "TITLE".equals(active.handlerSource()) ? "TITLE"
                    : "NONE".equals(active.sectionMode()) ? "PRESET" : defaultSource;
            return new BoardHandlerContext(board, active, source, boardIds);
        }
    }

    private record BoardHandlerContext(String board, PptDepartmentRouting.Policy rule, String source,
                                       Map<String, Long> boardIds) {
        List<String> handlerIds() {
            return switch (source) {
                case "PRESET" -> rule.presetHandlers();
                case "BOARD" -> rule.boardHandlers().getOrDefault(board, List.of());
                default -> List.of();
            };
        }

        boolean switchesSource() {
            return !"TITLE".equals(source) && !source.equals(rule.handlerSource());
        }
    }

    /** 汇总当前用户可维护部门的板块经办人。 */
    @GetMapping(value = "/boards/handlers", params = "!department")
    public List<BoardHandlerGroup> boardHandlerGroups(@RequestParam String materialType, @RequestParam String board,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        var access = service.configDepartmentAccess(editor);
        long typeId = service.requireMaterialTypeId(materialType);
        var scope = boardHandlerScope(typeId, board);
        var rules = service.editableDepartmentRoutings(typeId, access::canMaintain, scope.boardIds());
        var departments = new java.util.TreeSet<>(access.departments());
        if (access.allDepartments()) departments.addAll(service.configDirectoryDepartments());
        departments.addAll(rules.keySet());
        var contexts = new LinkedHashMap<String, BoardHandlerContext>();
        departments.stream().filter(access::canMaintain).forEach(name -> contexts.put(name, scope.context(rules.get(name))));
        var ids = contexts.values().stream().flatMap(context -> context.handlerIds().stream()).distinct().toList();
        var directory = service.ledgerPeople(ids);
        return contexts.entrySet().stream().map(entry -> new BoardHandlerGroup(entry.getKey(),
                boardHandlerList(entry.getValue(), entry.getKey(), directory))).toList();
    }

    @GetMapping(value = "/boards/handlers", params = "department")
    public BoardHandlerList boardHandlers(@RequestParam String materialType, @RequestParam String board,
            @RequestParam String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = required(department, CONFIG_NAME_LIMIT);
        service.configDepartmentAccess(editor).requireMaintenance(name);
        return boardHandlerList(boardHandlerContext(service.requireMaterialTypeId(materialType), board, name), name);
    }

    /** 在部门规则锁内批量新增或单个移除经办人，保留其他板块的名单。 */
    @PatchMapping("/boards/handlers")
    @Transactional(GaussConfig.TX_NAME)
    public BoardHandlerList updateBoardHandler(@RequestParam String materialType, @RequestParam String board,
            @RequestParam String department, @RequestBody BoardHandlerEdit setting,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        var context = boardHandlerContext(typeId, board, name);
        String source = context.source();
        if ("TITLE".equals(source)) throw bad("当前部门使用标题规则，请到标题配置维护经办人");
        if (!source.equals(setting.handlerSource()) || (context.switchesSource() && !setting.switchSource())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "部门经办人规则已变化，请刷新列表后重试");
        }
        var ids = new ArrayList<>(context.handlerIds());
        if (setting.userIds() != null) {
            if (!setting.add() || setting.userId() != null || setting.userIds().isEmpty()) throw bad("请选择要新增的经办人");
            var requested = setting.userIds().stream().map(id -> required(id, HANDLER_ID_LIMIT)).distinct().toList();
            if (!service.ledgerPeople(requested).keySet().containsAll(requested)) throw bad("请选择人员台账中的经办人");
            requested.stream().filter(id -> !ids.contains(id)).forEach(ids::add);
        } else if (setting.add()) {
            String userId = required(setting.userId(), HANDLER_ID_LIMIT);
            if (service.ledgerPerson(userId) == null) throw bad("请选择人员台账中的经办人");
            if (!ids.contains(userId)) ids.add(userId);
        } else if (!ids.remove(required(setting.userId(), HANDLER_ID_LIMIT))) {
            return boardHandlerList(context, name);
        }
        var boards = new LinkedHashMap<>(context.rule().boardHandlers());
        if ("BOARD".equals(source)) boards.put(context.board(), ids);
        var boardHandlers = new LinkedHashMap<Long, List<String>>();
        if ("BOARD".equals(source)) {
            context.boardIds().forEach((boardName, id) -> {
                var handlers = boards.getOrDefault(boardName, List.of());
                if (!handlers.isEmpty()) boardHandlers.put(id, handlers);
            });
        }
        var preset = "PRESET".equals(source) ? ids : List.<String>of();
        service.saveDepartmentRouting(typeId, name, context.rule().sectionMode(), source, preset, boardHandlers);
        return boardHandlerList(new BoardHandlerContext(context.board(),
                new PptDepartmentRouting.Policy(context.rule().sectionMode(), source, preset, boards),
                source, context.boardIds()), name);
    }

    private BoardHandlerContext boardHandlerContext(long typeId, String board, String department) {
        var scope = boardHandlerScope(typeId, board);
        return scope.context(service.editableDepartmentRouting(typeId, department, scope.boardIds()).orElse(null));
    }

    private BoardHandlerScope boardHandlerScope(long typeId, String board) {
        String boardName = required(board, CONFIG_NAME_LIMIT);
        String defaultMode = persistence.materialTypeSectionMode(typeId);
        if (!"CHAPTER".equals(defaultMode) && !"NONE".equals(defaultMode)) {
            throw bad("该材料类型的经办人由标题配置维护");
        }
        var boardIds = new LinkedHashMap<String, Long>();
        persistence.routingBoards(typeId).forEach(row -> boardIds.put(row.name(), row.id()));
        if (!boardIds.containsKey(boardName)) throw bad("该材料类型下的板块不存在：" + boardName);
        return new BoardHandlerScope(boardName, defaultMode, boardIds);
    }

    private BoardHandlerList boardHandlerList(BoardHandlerContext context, String department) {
        return boardHandlerList(context, department, service.ledgerPeople(context.handlerIds()));
    }

    private BoardHandlerList boardHandlerList(BoardHandlerContext context, String department,
            Map<String, PptAnomalyService.DirectoryPerson> directory) {
        var handlers = context.handlerIds().stream().map(id -> {
            var person = directory.get(id);
            return new BoardHandlerPerson(id, person == null ? id : person.name(), department,
                    person == null ? List.of() : person.depts(), person != null);
        }).toList();
        return new BoardHandlerList(context.source(), context.switchesSource(), handlers);
    }

    /** 读取部门的板块归属和经办分派规则。 */
    @GetMapping("/boards/department-routing")
    public org.springframework.http.ResponseEntity<DepartmentRoutingEdit> departmentRouting(
            @RequestParam(name = "materialType") String materialType,
            @RequestParam(name = "department") String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = required(department, CONFIG_NAME_LIMIT);
        service.configDepartmentAccess(editor).requireMaintenance(name);
        long typeId = service.requireMaterialTypeId(materialType);
        var rule = service.departmentRouting(typeId).policies().get(name);
        return rule == null ? org.springframework.http.ResponseEntity.noContent().build()
                : org.springframework.http.ResponseEntity.ok(new DepartmentRoutingEdit(rule.sectionMode(), rule.handlerSource(),
                        rule.presetHandlers(), rule.boardHandlers()));
    }

    /** 校验部门的板块和经办分派设置后保存。 */
    @PutMapping("/boards/department-routing")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveDepartmentRouting(@RequestParam(name = "materialType") String materialType,
            @RequestParam(name = "department") String department, @RequestBody DepartmentRoutingEdit setting,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        long typeId = editScopeId(materialType, true);
        String mode = required(setting.sectionMode(), 16);
        String source = required(setting.handlerSource(), 16);
        if (!SECTION_MODES.contains(mode) || !Set.of("TITLE", "BOARD", "PRESET").contains(source)) {
            throw bad("请选择有效的板块归属和经办人兜底方式");
        }
        if ("BOARD".equals(source) && !"CHAPTER".equals(mode)) {
            throw bad("板块经办人仅适用于按章节归属");
        }
        var presets = "PRESET".equals(source) ? PptAnomalyController.recipientIds(setting.presetHandlers()) : List.<String>of();
        var boards = new LinkedHashMap<Long, List<String>>();
        if ("BOARD".equals(source) && setting.boardHandlers() != null) {
            var boardIds = new HashMap<String, Long>();
            persistence.routingBoards(typeId).forEach(board -> boardIds.put(board.name(), board.id()));
            setting.boardHandlers().forEach((board, ids) -> {
                Long id = boardIds.get(board);
                if (id == null) throw bad("该材料类型下的板块不存在：" + board);
                var handlers = PptAnomalyController.recipientIds(ids);
                if (!handlers.isEmpty()) boards.put(id, handlers);
            });
        }
        var ids = new java.util.LinkedHashSet<>(presets);
        boards.values().forEach(ids::addAll);
        if (!service.ledgerPeople(List.copyOf(ids)).keySet().containsAll(ids)) {
            throw bad("请选择人员台账中的经办人");
        }
        service.saveDepartmentRouting(typeId, name, mode, source, presets, boards);
    }

    /** 删除部门覆盖规则，使其重新采用材料类型默认设置。 */
    @DeleteMapping("/boards/department-routing")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void deleteDepartmentRouting(@RequestParam(name = "materialType") String materialType,
            @RequestParam(name = "department") String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        String name = lockDepartmentSettings(department, editor);
        persistence.deleteDepartmentRouting(editScopeId(materialType, true), name);
    }

    /** 返回部门的忽略规则和覆盖状态。 */
    @GetMapping("/departments/ignore-rules")
    public DepartmentIgnoreSettings departmentIgnoreRules(@RequestParam String department) {
        var configured = persistence.departmentIgnoreRules(List.of(required(department, CONFIG_NAME_LIMIT)));
        return new DepartmentIgnoreSettings(!configured.isEmpty(), configured.stream()
                .filter(rule -> !"OVERRIDE".equals(rule.ruleType())).toList());
    }

    /** 保存部门主动启用的忽略规则覆盖。 */
    @PutMapping("/departments/ignore-rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveDepartmentIgnoreRules(@RequestParam String department,
            @RequestBody DepartmentIgnoreSettings settings,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        replaceDepartmentIgnoreRules(lockDepartmentSettings(department, editor), settings);
    }

    /** 替换部门的旧覆盖规则或恢复类型默认规则。 */
    private void replaceDepartmentIgnoreRules(String name, DepartmentIgnoreSettings settings) {
        var normalized = normalizeDepartmentIgnoreRules(name, settings);
        persistence.deleteDepartmentIgnoreRules(name);
        if (settings.custom() && normalized.isEmpty()) {
            persistence.insertDepartmentIgnoreRule(new PptAnomalyMapper.DepartmentIgnoreRule(name, "OVERRIDE", "CUSTOM", "PAGE", false));
        }
        normalized.forEach(persistence::insertDepartmentIgnoreRule);
    }

    /** 统一规则输入格式并去重，供部门设置保存。 */
    private List<PptAnomalyMapper.DepartmentIgnoreRule> normalizeDepartmentIgnoreRules(String name, DepartmentIgnoreSettings settings) {
        if (settings == null) throw bad("请填写部门忽略规则配置");
        var rules = settings.custom() && settings.rules() != null ? settings.rules() : List.<PptAnomalyMapper.DepartmentIgnoreRule>of();
        var normalized = rules.stream().map(rule -> {
            if (rule == null) throw bad("请填写有效的部门忽略规则");
            String value = required(rule.ruleValue(), CONFIG_NAME_LIMIT);
            if ("KEYWORD".equals(rule.ruleType()) && "PAGE".equals(rule.ruleScope())) {
                return new PptAnomalyMapper.DepartmentIgnoreRule(name, "KEYWORD", value, "PAGE", rule.enabled());
            }
            if ("CHAPTER".equals(rule.ruleType())
                    && ("SECTION".equals(rule.ruleScope()) || "PAGE".equals(rule.ruleScope()))) {
                try {
                    int chapter = Integer.parseInt(value);
                    if (chapter > 0) {
                        return new PptAnomalyMapper.DepartmentIgnoreRule(name, "CHAPTER", String.valueOf(chapter),
                                rule.ruleScope(), rule.enabled());
                    }
                } catch (NumberFormatException ignored) {
                    // 使用统一的章节编号错误提示。
                }
                throw bad("章节编号须为正整数");
            }
            throw bad("请选择关键字跳过整页或章节编号跳过整章");
        }).toList();
        if (normalized.stream().map(rule -> List.of(rule.ruleType(), rule.ruleValue(), rule.ruleScope())).distinct().count()
                != normalized.size()) throw bad("部门忽略规则重复");
        return normalized;
    }

    /** 读取核对页标题的识别设置，未配置的标题从整页识别开始。 */
    @GetMapping("/recognition-settings")
    public RecognitionSettings recognitionSettings(@RequestParam(defaultValue = "") String materialType, @RequestParam String title) {
        long typeId = scopeId(materialType);
        String name = required(title, CONFIG_NAME_LIMIT);
        Entry scope = scopedEntries("scope", typeId).get(name);
        var rules = rulesForTitle(name, typeId);
        return scope == null || !MODES.contains(scope.target()) ? new RecognitionSettings("FULL", null, null, null, rules)
                : new RecognitionSettings(scope.target(), scope.upperLimitRatio(), scope.firstRow(), scope.lastRow(), rules);
    }

    /** 保存标题的识别设置，板块及经办人仍由各自的维护入口处理。 */
    @PutMapping("/recognition-settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveRecognitionSettings(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestBody RecognitionSettings body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        service.requireBoardAndTitleMaintenance(editor);
        long typeId = scopeId(materialType);
        String name = required(title, CONFIG_NAME_LIMIT);
        var rules = validateScanRules(name, body.scanRules());
        for (long member : configTypes.lockMembers("title", name, typeId)) {
            persistence.lockConfiguredTitle(name, member);
            Entry scope = scopedEntries("scope", member).get(name);
            saveScoped(member, "scope", scope == null ? null : scope.id(), new Entry(null, name, body.scope(),
                    body.upperLimitRatio(), body.firstRow(), body.lastRow()));
            replaceScanRules(name, rules, member);
        }
    }

    /** 按材料类型和标题读取有效的识别扫描规则。 */
    private List<PptScanRule> rulesForTitle(String title, long typeId) {
        return PptScanRule.forTitle(persistence.scanRules(typeId), title, true);
    }

    /** 校验维护权限并整体替换标题的扫描规则。 */
    @PutMapping("/scan-rules")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveScanRules(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestBody List<PptScanRule> rules,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        // 锁住标题后再替换规则，使校验和保存对应同一条标题配置。
        for (long member : configTypes.lockMembers("title", title, typeId)) {
            requireRow(persistence.lockConfiguredTitle(title, member).size());
            replaceScanRules(title, validateScanRules(title, rules), member);
        }
    }

    /** 在同一保存操作中替换指定标题的扫描规则。 */
    private void replaceScanRules(String title, List<PptScanRule> rules, long typeId) {
        persistence.deleteScanRules(title, typeId);
        rules.forEach(rule -> persistence.insertScanRule(rule, typeId));
    }

    /** 校验标题扫描规则的类型和参数。 */
    private static List<PptScanRule> validateScanRules(String title, List<PptScanRule> rules) {
        if (rules == null || rules.size() > 50) throw bad("每个标题最多配置 50 条规则");
        var names = new java.util.HashSet<String>();
        var conditions = new java.util.HashSet<String>();
        var validated = new java.util.ArrayList<PptScanRule>();
        for (var rule : rules) {
            if (rule == null || rule.mode() == null || !MODES.contains(rule.mode())) throw bad("扫描方式无效");
            String name = required(rule.name(), 255);
            String keywords = required(rule.keywords(), 8192);
            if (!names.add(name)) throw bad("规则名称不能重复");
            String key = keywords.lines().map(String::strip).filter(v -> !v.isEmpty())
                    .map(v -> v.replaceAll("[\\p{javaWhitespace}\\p{Zs}]+", "").toLowerCase(Locale.ROOT))
                    .distinct().sorted().collect(java.util.stream.Collectors.joining("\n"));
            if (key.isEmpty() || !conditions.add(key)) throw bad("关键字条件为空或重复");
            boolean upper = "UPPER_TABLE_ONLY".equals(rule.mode());
            Double ratio = upper ? rule.upperLimitRatio() : null;
            Integer first = upper ? rule.firstRow() : null;
            Integer last = upper ? rule.lastRow() : null;
            if (ratio != null && (!Double.isFinite(ratio) || ratio <= 0 || ratio > 1)
                    || first != null && first < 1 || last != null && last < (first == null ? 1 : first)) {
                throw bad("表格范围无效");
            }
            validated.add(new PptScanRule(title, name, keywords, rule.mode(), ratio, first, last));
        }
        return validated;
    }

    /** 查询指定标题下配置的明细分组及链接。 */
    @GetMapping("/title-details")
    public List<PptAnomalyMapper.TitleDetailLink> titleDetails(@RequestParam(defaultValue = "") String materialType, @RequestParam String title) {
        long typeId = scopeId(materialType);
        requireConfiguredTitle(title, typeId);
        return persistence.titleDetailLinks(title, typeId);
    }

    /** 校验维护权限、明细名称和 HTTP 链接后整体保存标题明细配置。 */
    @PutMapping("/title-details")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveTitleDetails(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestBody List<Detail> details,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        for (long member : configTypes.lockMembers("title", title, typeId)) {
            requireRow(persistence.lockConfiguredTitle(title, member).size());
            persistence.deleteTitleDetailLinks(title, member);
            for (int detailNo = 0; detailNo < details.size(); detailNo++) {
                var detail = details.get(detailNo);
                if (detail == null || detail.links() == null || detail.links().isEmpty()) {
                    throw bad("每组明细至少需要一个链接");
                }
                String detailName = required(detail.name(), 255);
                for (int linkNo = 0; linkNo < detail.links().size(); linkNo++) {
                    var link = detail.links().get(linkNo);
                    if (link == null) throw bad("请填写链接名称和地址");
                    String url = required(link.url(), 2048);
                    java.net.URI uri;
                    try {
                        uri = java.net.URI.create(url);
                    } catch (IllegalArgumentException e) {
                        throw bad("请填写有效的 HTTP 或 HTTPS 地址");
                    }
                    if (uri.getHost() == null || uri.getRawUserInfo() != null
                            || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                        throw bad("请填写有效的 HTTP 或 HTTPS 地址");
                    }
                    persistence.insertTitleDetailLink(title, linkNo, new PptAnomalyMapper.TitleDetailLink(
                            detailNo, detailName, required(link.name(), 255), url), member);
                }
            }
        }
    }

    /** 读取标题、部门与经办人的配置关系。 */
    @GetMapping("/title-handlers")
    public List<Handler> titleHandlers(@RequestParam(defaultValue = "") String materialType, @RequestParam String title) {
        long typeId = scopeId(materialType);
        requireConfiguredTitle(title, typeId);
        return readTitleHandlers(title, typeId);
    }

    /** 读取标题经办配置并补充当前人员姓名。 */
    private List<Handler> readTitleHandlers(String title, long typeId) {
        return persistence.titleHandlers(typeId).stream().filter(handler -> title.equals(handler.title()))
                .map(handler -> {
                    var person = service.ledgerPerson(handler.userId());
                    return new Handler(handler.department(), person == null ? handler.userId() : person.name(), handler.userId());
                }).toList();
    }

    /** 整体替换默认标题经办人，新名单用于后续导入。 */
    @PutMapping("/title-handlers")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveTitleHandlers(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestBody List<String> userIds,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        for (long member : configTypes.lockMembers("title", title, typeId)) {
            requireRow(persistence.lockConfiguredTitle(title, member).size());
            replaceTitleHandlers(title, userIds, member);
        }
    }

    /** 校验并替换标题的预设经办人。 */
    private void replaceTitleHandlers(String title, List<String> userIds, long typeId) {
        var people = userIds.stream().distinct().map(service::ledgerPerson).toList();
        if (people.stream().anyMatch(person -> person == null || person.depts().isEmpty())) {
            throw bad("请选择带有部门的经办人");
        }
        // 默认配置与版本快照隔离，历史事项只能通过版本分派入口调整。
        persistence.deleteTitleHandlers(title, typeId);
        for (var person : people) {
            for (String department : person.depts()) {
                persistence.insertTitleHandler(title, department, person.userId(), typeId);
            }
        }
    }

    /** 为标题补充默认经办人，新名单用于后续导入。 */
    @PostMapping("/title-handlers")
    @Transactional(GaussConfig.TX_NAME)
    public List<Handler> addTitleHandler(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestParam String userId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        for (long member : configTypes.lockMembers("title", title, typeId)) {
            requireRow(persistence.lockConfiguredTitle(title, member).size());
            var person = service.ledgerPerson(userId);
            if (person == null || person.depts().isEmpty()) throw bad("请选择带有部门的经办人");
            persistence.deleteTitleHandler(title, person.userId(), member);
            for (String department : person.depts()) {
                persistence.insertTitleHandler(title, department, person.userId(), member);
            }
        }
        return readTitleHandlers(title, typeId);
    }

    /** 查询可供复用经办人配置的标题。 */
    @GetMapping("/title-handler-sources")
    public List<String> titleHandlerSources(@RequestParam(defaultValue = "") String materialType) {
        long typeId = scopeId(materialType);
        var titles = new java.util.HashSet<>(scopedEntries("section", typeId).keySet());
        titles.addAll(scopedEntries("scope", typeId).keySet());
        return persistence.titleHandlers(typeId).stream().map(PptAnomalyMapper.TitleHandler::title)
                .filter(titles::contains).distinct().sorted().toList();
    }

    public record ReuseHandlers(String sourceTitle) {}

    /** 将来源标题的默认经办人追加到当前标题。 */
    @PostMapping("/title-handlers/reuse")
    @Transactional(GaussConfig.TX_NAME)
    public List<Handler> reuseTitleHandlers(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestBody ReuseHandlers body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        String source = required(body.sourceTitle(), 512);
        if (title.equals(source)) throw bad("请选择其他标题");
        var members = configTypes.lockMembers("title", title, typeId);
        requireRow(persistence.lockConfiguredTitle(source, typeId).size());
        for (long member : members) requireRow(persistence.lockConfiguredTitle(title, member).size());
        var ids = persistence.titleHandlers(typeId).stream().filter(handler -> source.equals(handler.title()))
                .map(PptAnomalyMapper.TitleHandler::userId).distinct().toList();
        if (ids.isEmpty()) throw bad("来源标题尚未配置经办人");
        for (String id : ids) {
            var person = service.ledgerPerson(id);
            if (person == null || person.depts().isEmpty()) throw bad("来源标题包含无效经办人，请先更新来源配置");
            for (long member : members) {
                for (String department : person.depts()) persistence.insertTitleHandler(title, department, person.userId(), member);
            }
        }
        return readTitleHandlers(title, typeId);
    }

    /** 移除指定标题下的默认经办人关系。 */
    @DeleteMapping("/title-handlers")
    @Transactional(GaussConfig.TX_NAME)
    public List<Handler> removeTitleHandler(@RequestParam(defaultValue = "") String materialType, @RequestParam String title, @RequestParam String userId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        long typeId = scopeId(materialType);
        service.requireBoardAndTitleMaintenance(editor);
        for (long member : configTypes.lockMembers("title", title, typeId)) {
            requireRow(persistence.lockConfiguredTitle(title, member).size());
            persistence.deleteTitleHandler(title, required(userId, 255), member);
        }
        return readTitleHandlers(title, typeId);
    }

    /** 校验标题存在于标题归属或解析范围配置中。 */
    private void requireConfiguredTitle(String title, long typeId) {
        if (!scopedEntries("section", typeId).containsKey(title) && !scopedEntries("scope", typeId).containsKey(title)) requireRow(0);
    }

    /** 整体维护标题名称、板块、解析范围及关联配置。 */
    @PostMapping("/titles")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveTitle(@RequestBody TitleEdit body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        service.requireBoardAndTitleMaintenance(editor);
        String original = body.originalName();
        Long originalType = original == null ? null : scopeId(body.materialType());
        var membership = configMembership("title", original, originalType, body.materialType(), body.materialTypes());
        String name = required(body.name(), 512);
        String section = required(body.section(), 512);
        if (membership.selected().stream().anyMatch(typeId -> !persistence.sections(typeId).contains(section))) {
            throw bad("所属板块必须适用于所选的全部材料类型");
        }
        var rules = body.scanRules() == null ? null : validateScanRules(name, body.scanRules());
        var existingRules = originalType == null ? List.<PptScanRule>of() : rulesForTitle(original, originalType);
        var existingHandlers = originalType == null ? List.<PptAnomalyMapper.TitleHandler>of()
                : persistence.titleHandlers(originalType).stream().filter(handler -> original.equals(handler.title())).toList();
        var existingDetails = originalType == null ? List.<PptAnomalyMapper.TitleDetailLink>of()
                : persistence.titleDetailLinks(original, originalType);
        for (long typeId : membership.selected()) {
            boolean existing = membership.previous().contains(typeId);
            saveTitle(typeId, existing ? original : null, name, section, body, rules);
            if (!existing && originalType != null) {
                for (var handler : existingHandlers) {
                    persistence.insertTitleHandler(name, handler.department(), handler.userId(), typeId);
                }
                int previousDetail = -1;
                int linkNo = 0;
                for (var detail : existingDetails) {
                    if (detail.detailNo() != previousDetail) {
                        previousDetail = detail.detailNo();
                        linkNo = 0;
                    }
                    persistence.insertTitleDetailLink(name, linkNo++, detail, typeId);
                }
                if (rules == null) replaceScanRules(name, validateScanRules(name, existingRules), typeId);
            }
        }
        for (long typeId : membership.previous()) {
            if (!membership.selected().contains(typeId)) deleteTitle(original, typeId);
        }
        configTypes.save("title", name, membership);
    }

    /** 保存标题名称、所属板块和识别配置。 */
    private void saveTitle(long typeId, String original, String name, String section, TitleEdit body, List<PptScanRule> rules) {
        if (original != null) requireRow(persistence.lockConfiguredTitle(original, typeId).size());
        Entry oldSection = scopedEntries("section", typeId).get(original == null ? name : original);
        Entry oldScope = scopedEntries("scope", typeId).get(original == null ? name : original);
        if (!name.equals(original) && (scopedEntries("section", typeId).containsKey(name) || scopedEntries("scope", typeId).containsKey(name))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有相同的页面标题");
        }
        if (original != null && oldSection == null && oldScope == null) requireRow(0);
        saveScoped(typeId, "section", oldSection == null ? null : oldSection.id(), new Entry(null, name, section, null, null, null));
        saveScoped(typeId, "scope", oldScope == null ? null : oldScope.id(),
                new Entry(null, name, body.scope(), body.upperLimitRatio(), body.firstRow(), body.lastRow()));
        if (original == null) {
            replaceTitleHandlers(name, body.handlerUserIds() == null ? List.of() : body.handlerUserIds(), typeId);
        } else if (!name.equals(original)) {
            persistence.renameTitleHandlers(original, name, typeId);
            persistence.renameTitleDetailLinks(original, name, typeId);
            if (rules == null) persistence.renameScanRules(original, name, typeId);
            else persistence.deleteScanRules(original, typeId);
        }
        if (rules != null) replaceScanRules(name, rules, typeId);
    }

    /** 删除标题及其解析、经办人和明细链接配置。 */
    @DeleteMapping("/titles")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void deleteTitle(@RequestParam(defaultValue = "") String materialType, @RequestParam String name,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        service.requireBoardAndTitleMaintenance(editor);
        var membership = configTypes.change("title", name, scopeId(materialType), List.of(), service::requireMaterialTypeId);
        for (long typeId : membership.previous()) deleteTitle(name, typeId);
        configTypes.save("title", name, membership);
    }

    /** 删除当前材料类型作用域下的标题配置及关联规则。 */
    private void deleteTitle(String name, long typeId) {
        requireRow(persistence.lockConfiguredTitle(name, typeId).size());
        Entry section = scopedEntries("section", typeId).get(name);
        Entry scope = scopedEntries("scope", typeId).get(name);
        if (section == null && scope == null) requireRow(0);
        if (section != null) requireRow(persistence.deleteConfig("section", section.id()));
        if (scope != null) requireRow(persistence.deleteConfig("scope", scope.id()));
        persistence.deleteTitleHandlers(name, typeId);
        persistence.deleteTitleDetailLinks(name, typeId);
        persistence.deleteScanRules(name, typeId);
    }

    /** 分页组合标题归属、解析规则及联系人信息。 */
    @GetMapping("/titles")
    public TitlePage titles(@RequestParam(defaultValue = "") String keyword,
                            @RequestParam(defaultValue = "") String target,
                            @RequestParam(defaultValue = "1") int page,
                            @RequestParam(defaultValue = "20") int size,
                            @RequestParam(defaultValue = "") String materialType) {
        if (page < 1 || size < 1 || size > 100) throw bad("分页参数无效");
        String term = keyword.trim().toLowerCase(Locale.ROOT);
        var links = persistence.sharedConfigTypes("title");
        var matches = configScopes(materialType).entrySet().stream()
                .flatMap(scope -> titleRows(scope.getValue(), scope.getKey()).stream())
                .map(row -> new TitleRow(row.name(), row.section(), row.scope(), row.contact(), null,
                        row.materialType(), PptConfigMaterialTypes.visibleTypes(links, row.name(), row.materialType())))
                .filter(row -> !materialType.isBlank() || row.materialTypes().isEmpty()
                        || row.materialType().equals(row.materialTypes().get(0)))
                .filter(row -> row.name().toLowerCase(Locale.ROOT).contains(term)
                        || row.section() != null && row.section().target().toLowerCase(Locale.ROOT).contains(term))
                .filter(row -> target.isEmpty() || target.equals(row.scope() == null || !MODES.contains(row.scope().target())
                        ? "FULL" : row.scope().target()))
                .sorted(Comparator.comparing(PptKeywordConfigController::titleUpdatedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(TitleRow::name))
                .toList();
        var pageRows = matches.stream().skip(((long) page - 1) * size).limit(size).toList();
        var ownerNames = service.contactGroupNames(pageRows.stream().map(TitleRow::contact)
                .filter(java.util.Objects::nonNull).map(Entry::target).toList());
        var items = pageRows.stream().map(row -> new TitleRow(row.name(), row.section(), row.scope(), row.contact(),
                row.contact() == null ? null : ownerNames.get(row.contact().target()), row.materialType(), row.materialTypes())).toList();
        return new TitlePage(items, matches.size());
    }

    /** 组装标题配置列表中的板块、范围及经办人数据。 */
    private List<TitleRow> titleRows(long typeId, String materialType) {
        var sections = scopedEntries("section", typeId);
        var scopes = scopedEntries("scope", typeId);
        var contacts = scopedEntries("contact", typeId);
        var names = new java.util.LinkedHashSet<>(sections.keySet());
        names.addAll(scopes.keySet());
        return names.stream().map(name -> {
            Entry section = sections.get(name);
            Entry contact = section == null ? null : contacts.get(section.target());
            return new TitleRow(name, section, scopes.get(name), contact, null, materialType, List.of());
        }).toList();
    }

    /** 解析配置查询需要覆盖的材料类型作用域。 */
    private Map<String, Long> configScopes(String materialType) {
        if (materialType != null && !materialType.isBlank()) {
            return Map.of(materialType, scopeId(materialType));
        }
        Map<String, Long> scopes = new LinkedHashMap<>();
        entriesByName("material-type").forEach((name, entry) -> scopes.put(name, entry.id()));
        if (scopes.isEmpty() || persistence.hasUntypedMaterialBatches()) scopes.put("", 0L);
        return scopes;
    }

    /** 将请求中的材料类型解析为作用域 ID。 */
    private long scopeId(String materialType) {
        return materialType == null || materialType.isBlank() ? 0 : service.requireMaterialTypeId(materialType);
    }

    /** 校验编辑目标并解析其原有材料类型作用域。 */
    private long editScopeId(String materialType, boolean create) {
        long typeId = create ? service.requireMaterialTypeId(materialType) : scopeId(materialType);
        if (typeId != 0 && persistence.lockMaterialTypeName(typeId) == null) throw bad("材料类型不存在");
        return typeId;
    }

    /** 按材料类型作用域读取指定类别的配置项。 */
    private Map<String, Entry> scopedEntries(String kind, long typeId) {
        if (typeId == 0) return entriesByName(kind);
        Map<String, Entry> entries = new LinkedHashMap<>();
        persistence.scopedConfigs(kind, typeId).forEach(entry -> entries.put(entry.name(), entry));
        return entries;
    }

    /** 按名称索引指定类别的配置记录。 */
    private Map<String, Entry> entriesByName(String kind) {
        Map<String, Entry> entries = new LinkedHashMap<>();
        persistence.configs(kind, "", "", Integer.MAX_VALUE, 0).forEach(entry -> entries.put(entry.name(), entry));
        return entries;
    }

    /** 分页读取当前配置类别的数据。 */
    @GetMapping("/{kind}")
    public Page list(@PathVariable String kind, @RequestParam(defaultValue = "") String keyword,
                     @RequestParam(defaultValue = "") String target, @RequestParam(defaultValue = "1") int page,
                     @RequestParam(defaultValue = "20") int size,
                     @RequestParam(defaultValue = "") String materialType) {
        checkKind(kind);
        if (page < 1 || size < 1 || size > 100) throw bad("分页参数无效");
        String typeFilter = "department".equals(kind) ? materialType.strip() : "";
        long total = persistence.filteredConfigCount(kind, keyword, target, typeFilter);
        var items = persistence.filteredConfigs(kind, keyword, target, typeFilter, size, ((long) page - 1) * size);
        if ("department".equals(kind) && !items.isEmpty()) {
            var typesByKeyword = new HashMap<Long, List<String>>();
            for (var type : persistence.departmentKeywordMaterialTypes(items.stream().map(Entry::id).toList())) {
                typesByKeyword.computeIfAbsent(type.configId(), key -> new ArrayList<>()).add(type.name());
            }
            items = items.stream().map(item -> new Entry(item.id(), item.name(), item.target(),
                    item.upperLimitRatio(), item.firstRow(), item.lastRow(), item.createdAt(), item.updatedAt(),
                    null, typesByKeyword.getOrDefault(item.id(), List.of()))).toList();
        }
        var reminderSettings = "material-type".equals(kind) && !items.isEmpty()
                ? persistence.materialReminderSettings(items.stream().map(Entry::id).toList())
                : List.<PptAnomalyMapper.MaterialReminderSettings>of();
        var sectionModes = new HashMap<Long, String>();
        var notificationFields = new HashMap<Long, PptNotificationExtras.Fields>();
        if ("material-type".equals(kind) && !items.isEmpty()) {
            var itemIds = items.stream().map(Entry::id).collect(java.util.stream.Collectors.toSet());
            for (var row : persistence.materialTypeSectionModes()) {
                if (!itemIds.contains(row.id())) continue;
                sectionModes.put(row.id(), displaySectionMode(row.sectionMode()));
                notificationFields.put(row.id(), PptNotificationExtras.Fields.fromMask(row.notificationFields()));
            }
        }
        return new Page(items, total, reminderSettings,
                reminderWindows(reminderSettings.stream().map(PptAnomalyMapper.MaterialReminderSettings::id).toList()),
                "department".equals(kind) && !items.isEmpty() ? departmentHandlers(items) : Map.of(),
                sectionModes, notificationFields);
    }

    /** 批量组装部门关键字已配置的经办人。 */
    private Map<Long, List<Handler>> departmentHandlers(List<Entry> items) {
        var assignments = persistence.departmentKeywordHandlers(items.stream().map(Entry::id).toList());
        var directory = service.ledgerPeople(assignments.stream().map(PptAnomalyMapper.DepartmentKeywordHandler::userId).toList());
        Map<Long, List<Handler>> result = new HashMap<>();
        for (var assignment : assignments) {
            var person = directory.get(assignment.userId());
            result.computeIfAbsent(assignment.configId(), key -> new ArrayList<>()).add(new Handler(
                    assignment.department(), person == null ? assignment.userId() : person.name(), assignment.userId()));
        }
        return result;
    }

    /** 查询可选择的正式板块名称。 */
    @GetMapping("/sections")
    public List<String> sections() {
        return persistence.sections(0);
    }

    /** 可选板块、默认联系人、章节序号及关联标题数量。 */
    public record SectionOption(String name, String owner, String ownerName, long titleCount, String materialType,
                                List<String> materialTypes, Integer sortNo, Integer sharedSortNo) {}
    /** 板块名称、联系人、章节序号及新增标记。 */
    public record BoardEdit(String name, String owner, boolean create, String originalName, String materialType,
                            List<String> materialTypes, Integer sortNo) {}

    /** 汇总板块联系人及关联标题数量，供板块配置页面使用。 */
    @GetMapping("/section-options")
    public List<SectionOption> sectionOptions(@RequestParam(defaultValue = "") String materialType,
                                               @RequestParam(defaultValue = "false") boolean legacy) {
        if (legacy) return withBoardOwnerNames(boardRows(0, ""));
        var links = persistence.sharedConfigTypes("board");
        var scopes = configScopes(materialType);
        var scopedBoards = scopes.entrySet().stream()
                .flatMap(scope -> boardRows(scope.getValue(), scope.getKey()).stream()).toList();
        var countsByName = scopedBoards.stream().collect(java.util.stream.Collectors.groupingBy(SectionOption::name));
        var visibleBoards = scopedBoards.stream()
                .map(row -> {
                    var types = PptConfigMaterialTypes.visibleTypes(links, row.name(), row.materialType());
                    long titleCount = types.size() <= 1 || !materialType.isBlank() ? row.titleCount()
                            : countsByName.get(row.name()).stream().filter(board -> types.contains(board.materialType()))
                            .mapToLong(SectionOption::titleCount).sum();
                    Integer sharedSortNo = row.sortNo() == null && types.size() > 1
                            ? sharedBoardSortNo(links, row.name(), scopes.get(row.materialType())) : null;
                    return new SectionOption(row.name(), row.owner(), null, titleCount, row.materialType(), types,
                            row.sortNo(), sharedSortNo);
                })
                .filter(row -> !materialType.isBlank() || row.materialTypes().isEmpty()
                        || row.materialType().equals(row.materialTypes().get(0))).toList();
        return withBoardOwnerNames(visibleBoards);
    }

    /** 编辑共享板块时，允许从支持章节序号的成员读取原值。 */
    private Integer sharedBoardSortNo(List<PptAnomalyMapper.SharedConfigType> links, String name, long typeId) {
        return PptConfigMaterialTypes.memberIds(links, name, typeId).stream()
                .filter(member -> member != typeId && !"NONE".equals(persistence.materialTypeSectionMode(member)))
                .flatMap(member -> persistence.boardSections(member).stream())
                .filter(board -> board.name().equals(name) && board.sortNo() != null)
                .map(PptAnomalyMapper.BoardSection::sortNo)
                .findFirst().orElse(null);
    }

    /** 补齐板块配置列表里联系人认证号对应的显示名称。 */
    private List<SectionOption> withBoardOwnerNames(List<SectionOption> boards) {
        var ownerNames = service.contactGroupNames(boards.stream().map(SectionOption::owner).toList());
        return boards.stream().map(row -> new SectionOption(row.name(), row.owner(), ownerNames.get(row.owner()),
                row.titleCount(), row.materialType(), row.materialTypes(), row.sortNo(), row.sharedSortNo())).toList();
    }

    /** 读取材料类型范围内的板块、名称及联系人。 */
    private List<SectionOption> boardRows(long typeId, String materialType) {
        var contacts = scopedEntries("contact", typeId);
        var sortNos = new HashMap<String, Integer>();
        if (!"NONE".equals(persistence.materialTypeSectionMode(typeId))) {
            for (var row : persistence.boardSections(typeId)) {
                if (row.sortNo() != null) sortNos.put(row.name(), row.sortNo());
            }
        }
        var titleCounts = scopedEntries("section", typeId).values().stream().collect(
                java.util.stream.Collectors.groupingBy(Entry::target, java.util.stream.Collectors.counting()));
        return persistence.sections(typeId).stream().map(name -> {
            var contact = contacts.get(name);
            String owner = contact == null ? null : contact.target();
            return new SectionOption(name, owner, null, titleCounts.getOrDefault(name, 0L), materialType, List.of(),
                    sortNos.get(name), null);
        }).toList();
    }

    /** 创建或更新正式板块及其默认联系人，章节归属类型还需维护章节序号。 */
    @PostMapping("/boards")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void saveBoard(@RequestBody BoardEdit body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        service.requireBoardAndTitleMaintenance(editor);
        String name = required(body.name(), 512);
        String original = body.create() || body.originalName() == null ? name : required(body.originalName(), 512);
        var membership = configMembership("board", original, body.create() ? null : scopeId(body.materialType()),
                body.materialType(), body.materialTypes());
        boolean hasOwner = body.owner() != null && !body.owner().isBlank();
        if (!hasOwner && membership.selected().stream().anyMatch(typeId ->
                "TITLE".equals(displaySectionMode(persistence.materialTypeSectionMode(typeId))))) {
            throw bad("请选择板块联系人");
        }
        String owners = hasOwner ? service.requireContactGroup(body.owner()) : null;
        if (!original.equals(name)) requireSharedTitlesCanFollowBoard(original, membership);
        // 先按类型校验章节序号，再统一写入，保证校验与保存使用同一份板块行锁。
        validateBoardSortNo(membership.selected(), original, body.sortNo());
        for (long typeId : membership.selected()) {
            saveBoard(typeId, !membership.previous().contains(typeId), original, name, owners, body.sortNo());
        }
        for (long typeId : membership.previous()) {
            if (!membership.selected().contains(typeId)) deleteBoard(original, typeId);
        }
        configTypes.save("board", name, membership);
    }

    /** 校验章节序号：正整数、章节归属类型必填、同材料类型内唯一。包内可见供单元测试复用。 */
    void validateBoardSortNo(List<Long> typeIds, String original, Integer sortNo) {
        for (long typeId : typeIds) {
            String mode = persistence.materialTypeSectionMode(typeId);
            if ("NONE".equals(mode)) continue;
            if (sortNo == null) {
                if ("CHAPTER".equals(mode)) throw bad("章节归属材料类型的板块必须填写章节序号");
                continue;
            }
            if (sortNo < 1) throw bad("章节序号须为正整数");
            // 锁住类型内全部板块行，避免并发保存时唯一性校验失效。
            persistence.lockBoardSections(typeId);
            var taken = persistence.boardSections(typeId).stream()
                    .filter(row -> sortNo.equals(row.sortNo()) && !row.name().equals(original))
                    .toList();
            if (!taken.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "章节序号 " + sortNo + " 已被板块「" + taken.get(0).name() + "」使用");
            }
        }
    }

    /** 校验共享标题是否可以随板块更新归属。 */
    private void requireSharedTitlesCanFollowBoard(String original, PptConfigMaterialTypes.Membership board) {
        var titleGroups = persistence.sharedConfigTypes("title");
        var renamed = board.previous().stream().filter(board.selected()::contains).toList();
        for (long typeId : renamed) {
            var titles = scopedEntries("section", typeId).values().stream().filter(title -> original.equals(title.target()))
                    .map(Entry::name).collect(java.util.stream.Collectors.toSet());
            var groups = titleGroups.stream().filter(link -> link.typeId() == typeId && titles.contains(link.name()))
                    .map(PptAnomalyMapper.SharedConfigType::groupId).collect(java.util.stream.Collectors.toSet());
            if (titleGroups.stream().anyMatch(link -> groups.contains(link.groupId()) && !renamed.contains(link.typeId()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "共享标题还引用其他材料类型下的同名板块，请先调整标题归属");
            }
        }
    }

    /** 计算共享配置编辑涉及的原材料类型和目标材料类型。 */
    private PptConfigMaterialTypes.Membership configMembership(String kind, String name, Long originalType,
                                                               String materialType, List<String> selected) {
        if (selected == null && originalType == null) selected = java.util.Collections.singletonList(materialType);
        var membership = configTypes.change(kind, name, originalType, selected, service::requireMaterialTypeId);
        if (membership.selected().isEmpty()) throw bad("请选择至少一种材料类型");
        return membership;
    }

    /** 保存板块、联系人与不同归属模式下的章节序号。 */
    private void saveBoard(long typeId, boolean create, String original, String name, String owners, Integer sortNo) {
        var names = persistence.sections(typeId);
        if ((create || !original.equals(name)) && names.contains(name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "板块已存在");
        }
        if (!create && !names.contains(original)) requireRow(0);
        // 共享板块新增的每个材料类型都需要独立满足数量限制。
        boolean keywordOnly = "NONE".equals(persistence.materialTypeSectionMode(typeId));
        if (create && keywordOnly) {
            PptConfigMaterialTypes.requireSingleBoard(names, List.of(name));
        }
        var contact = create ? null : scopedEntries("contact", typeId).get(original);
        if (create) {
            try {
                persistence.createScopedConfig("board", new Entry(null, name, name, null, null, null), typeId);
            } catch (DuplicateKeyException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "板块已存在");
            }
        } else {
            persistence.ensureBoard(original, typeId);
            if (!original.equals(name)) {
                var board = scopedEntries("board", typeId).get(original);
                requireRow(persistence.updateConfig("board", new Entry(board.id(), name, name, null, null, null)));
                for (var entry : scopedEntries("section", typeId).values()) {
                    if (original.equals(entry.target())) {
                        requireRow(persistence.updateConfig("section", new Entry(entry.id(), entry.name(), name,
                                entry.upperLimitRatio(), entry.firstRow(), entry.lastRow())));
                    }
                }
                if (contact != null && owners != null) {
                    requireRow(persistence.updateConfig("contact", new Entry(contact.id(), name, owners, null, null, null)));
                }
            }
        }
        if (owners != null) {
            saveScoped(typeId, "contact", contact == null ? null : contact.id(), new Entry(null, name, owners, null, null, null));
        } else if (contact != null) {
            requireRow(persistence.deleteConfig("contact", contact.id()));
        }
        requireRow(persistence.updateBoardSortNo(typeId, name, keywordOnly ? null : sortNo));
    }

    /** 删除未关联标题的板块及其默认联系人配置。 */
    @DeleteMapping("/boards")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void deleteBoard(@RequestParam(defaultValue = "") String materialType, @RequestParam String name,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        service.requireBoardAndTitleMaintenance(editor);
        String boardName = required(name, 512);
        var membership = configTypes.change("board", boardName, scopeId(materialType), List.of(), service::requireMaterialTypeId);
        for (long typeId : membership.previous()) deleteBoard(boardName, typeId);
        configTypes.save("board", boardName, membership);
    }

    /** 在校验板块仍未被使用后删除其配置。 */
    private void deleteBoard(String boardName, long typeId) {
        if (!persistence.sections(typeId).contains(boardName)) requireRow(0);
        if (scopedEntries("section", typeId).values().stream().anyMatch(entry -> boardName.equals(entry.target()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该板块仍有关联标题，请先调整标题所属板块后再删除");
        }
        var board = scopedEntries("board", typeId).get(boardName);
        var contact = scopedEntries("contact", typeId).get(boardName);
        if (board != null) requireRow(persistence.deleteConfig("board", board.id()));
        if (contact != null) requireRow(persistence.deleteConfig("contact", contact.id()));
    }

    /** 返回人员台账中的默认候选项。 */
    @GetMapping("/people")
    public List<Map<String, String>> people() {
        return searchPeople("", "");
    }

    /** 从当前人员台账按姓名、认证号和可选部门查询联系人。 */
    @GetMapping("/people/search")
    public List<Map<String, String>> searchPeople(@RequestParam(defaultValue = "") String keyword,
                                                  @RequestParam(defaultValue = "") String department) {
        return people.searchPptPeople(keyword.strip(), department.strip()).stream().map(person -> Map.of(
                "userId", person.getUserId(),
                "name", person.getName() == null || person.getName().isBlank() ? person.getUserId() : person.getName(),
                "department", person.getDepartment() == null ? "" : person.getDepartment())).toList();
    }

    /** 返回部门关键字批量导入所用的模板。 */
    @GetMapping("/department/template")
    public ResponseEntity<byte[]> departmentTemplate() throws IOException {
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("部门关键字");
            var textStyle = workbook.createCellStyle();
            textStyle.setDataFormat(workbook.createDataFormat().getFormat("@"));
            for (int column = 0; column < 4; column++) {
                sheet.setDefaultColumnStyle(column, textStyle);
                sheet.setColumnWidth(column, (column >= 2 ? 44 : 28) * 256);
            }
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue(KEYWORD_HEADER);
            header.createCell(1).setCellValue(DEPARTMENT_HEADER);
            header.createCell(2).setCellValue(HANDLER_IDS_HEADER);
            header.createCell(3).setCellValue("材料类型");
            workbook.write(output);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename("部门关键字导入模板.xlsx", StandardCharsets.UTF_8).build().toString())
                    .body(output.toByteArray());
        }
    }

    /** 整表校验关键字、经办人及各行部门权限后，在同一事务内新增配置和人员关系。 */
    @PostMapping(value = "/department/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional(GaussConfig.TX_NAME)
    public Map<String, Integer> importDepartmentKeywords(@RequestParam(value = "file", required = false) MultipartFile file,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        Map<Integer, Entry> entries = readDepartmentKeywords(file);
        var access = service.configDepartmentAccess(editor);
        // 任一行越权时拒绝整批导入，确保后续插入只涉及授权部门。
        entries.values().forEach(entry -> access.requireMaintenance(entry.target()));
        var handlerIds = entries.values().stream().flatMap(entry -> entry.handlerUserIds().stream()).distinct().toList();
        var directory = service.ledgerPeople(handlerIds);
        entries.forEach((rowNumber, entry) -> {
            for (String userId : entry.handlerUserIds()) {
                if (!directory.containsKey(userId)) {
                    throw bad("第 " + rowNumber + " 行：人员台账中未找到经办人统一认证号「" + userId + "」");
                }
            }
        });
        Map<String, Entry> materialTypes = entriesByName("material-type");
        Map<Integer, List<Long>> typeIdsByRow = new HashMap<>();
        entries.forEach((rowNumber, entry) -> {
            var names = entry.materialTypes() == null ? List.copyOf(materialTypes.keySet()) : entry.materialTypes().stream()
                    .flatMap(line -> materialTypes.containsKey(line) ? java.util.stream.Stream.of(line)
                            : Arrays.stream(line.split("[,，]", -1)).map(String::strip))
                    .toList();
            typeIdsByRow.put(rowNumber, resolveKeywordMaterialTypes(names, materialTypes, "第 " + rowNumber + " 行："));
        });
        lockMaterialTypes(typeIdsByRow.values().stream().flatMap(List::stream).distinct().toList());
        for (var row : entries.entrySet()) {
            var entry = row.getValue();
            var typeIds = typeIdsByRow.get(row.getKey());
            requireUniqueKeyword(null, entry.name(), typeIds, "第 " + row.getKey() + " 行：");
            long id = createDepartmentKeyword(entry.name(), entry.target());
            saveDepartmentKeywordHandlers(id, entry.handlerUserIds());
            saveDepartmentKeywordMaterialTypes(id, typeIds);
        }
        return Map.of("imported", entries.size());
    }

    /** 解析导入文件中的部门关键字与关联配置。 */
    private static Map<Integer, Entry> readDepartmentKeywords(MultipartFile file) {
        if (file == null || file.isEmpty()) throw bad("请选择包含部门关键字的 Excel 文件");
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase(Locale.ROOT).matches(".*\\.xlsx?")) {
            throw bad("请选择 .xlsx 或 .xls 文件");
        }
        Map<Integer, Entry> entries = new LinkedHashMap<>();
        var formatter = new DataFormatter(Locale.ROOT);
        try (var input = file.getInputStream(); var workbook = WorkbookFactory.create(input)) {
            if (workbook.getNumberOfSheets() == 0) throw bad("Excel 中没有工作表");
            var sheet = workbook.getSheetAt(0);
            var header = sheet.getRow(0);
            String keywordHeader = header == null ? "" : importCell(header, 0, formatter);
            if ((!KEYWORD_HEADER.equals(keywordHeader) && !LEGACY_KEYWORD_HEADER.equals(keywordHeader))
                    || !DEPARTMENT_HEADER.equals(importCell(header, 1, formatter))) {
                throw bad("第 1 行：请使用模板表头「匹配关键字」「部门」");
            }
            String handlerHeader = importCell(header, 2, formatter);
            if (!handlerHeader.isBlank() && !HANDLER_IDS_HEADER.equals(handlerHeader)) {
                throw bad("第 1 行：第三列表头应为「" + HANDLER_IDS_HEADER + "」");
            }
            String materialTypeHeader = importCell(header, 3, formatter);
            if (!materialTypeHeader.isBlank() && !"材料类型".equals(materialTypeHeader)) {
                throw bad("第 1 行：第四列表头应为「材料类型」");
            }
            for (Row row : sheet) {
                int rowNumber = row.getRowNum() + 1;
                if (rowNumber == 1) continue;
                String keyword = importCell(row, 0, formatter);
                String department = importCell(row, 1, formatter);
                String handlers = importCell(row, 2, formatter);
                String types = importCell(row, 3, formatter);
                if (keyword.isBlank() && department.isBlank() && handlers.isBlank() && types.isBlank()) continue;
                if (handlerHeader.isBlank() && !handlers.isBlank()) {
                    throw bad("第 " + rowNumber + " 行：填写经办人时，请在第三列添加表头「" + HANDLER_IDS_HEADER + "」");
                }
                if (materialTypeHeader.isBlank() && !types.isBlank()) {
                    throw bad("第 " + rowNumber + " 行：填写材料类型时，请在第四列添加表头「材料类型」");
                }
                requireImportValue(keyword, KEYWORD_HEADER, CONFIG_NAME_LIMIT, rowNumber);
                requireImportValue(department, DEPARTMENT_HEADER, CONFIG_TARGET_LIMIT, rowNumber);
                var handlerIds = Arrays.stream(handlers.split("[,，]")).map(String::strip)
                        .filter(userId -> !userId.isEmpty()).distinct().toList();
                for (String userId : handlerIds) requireImportValue(userId, HANDLER_IDS_HEADER, HANDLER_ID_LIMIT, rowNumber);
                var materialTypes = materialTypeHeader.isBlank() ? null
                        : types.lines().map(String::strip).filter(type -> !type.isEmpty()).toList();
                entries.put(rowNumber, new Entry(null, keyword, department, null, null, null, null, null,
                        handlerIds, materialTypes));
            }
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw bad("无法读取 Excel，请检查文件格式、文件是否损坏或加密");
        }
        if (entries.isEmpty()) throw bad("Excel 中没有可导入的部门关键字");
        return entries;
    }

    /** 按预期格式读取导入表中的单元格内容。 */
    private static String importCell(Row row, int column, DataFormatter formatter) {
        var cell = row.getCell(column);
        if (cell != null && (cell.getCellType() == CellType.FORMULA || cell.getCellType() == CellType.ERROR)) {
            String label = switch (column) {
                case 0 -> KEYWORD_HEADER;
                case 1 -> DEPARTMENT_HEADER;
                case 2 -> HANDLER_IDS_HEADER;
                default -> "材料类型";
            };
            throw bad("第 " + (row.getRowNum() + 1) + " 行：" + label + "请填写值，单元格中有公式或错误");
        }
        return formatter.formatCellValue(cell).trim();
    }

    /** 校验导入行的必填字段并保留错误行信息。 */
    private static void requireImportValue(String value, String label, int limit, int row) {
        if (value.isBlank()) throw bad("第 " + row + " 行：请填写" + label);
        if (value.length() > limit) throw bad("第 " + row + " 行：" + label + "不能超过 " + limit + " 个字符");
    }

    /** 按目标部门或配置类别校验权限并新增记录。 */
    @PostMapping("/{kind}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void create(@PathVariable String kind, @RequestBody Entry body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite(kind, null, body, editor);
        save(kind, null, body);
    }

    /** 校验写入权限并更新记录，部门关键字换部门时校验新旧归属。 */
    @PutMapping("/{kind}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void update(@PathVariable String kind, @PathVariable long id, @RequestBody Entry body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite(kind, id, body, editor);
        requireIndependentConfig(kind, id);
        save(kind, id, body);
    }

    /** 按已有记录的归属或类别校验权限后删除配置。 */
    @DeleteMapping("/{kind}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(GaussConfig.TX_NAME)
    public void delete(@PathVariable String kind, @PathVariable long id,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite(kind, id, null, editor);
        if ("contact".equals(kind)) throw bad("板块联系人必须保留，请更换联系人");
        requireIndependentConfig(kind, id);
        if ("material-type".equals(kind) && persistence.lockMaterialTypeName(id) != null
                && persistence.hasDepartmentKeywordsForMaterialType(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, MATERIAL_TYPE_IN_USE);
        }
        if ("material-type".equals(kind) && persistence.hasScopedMaterialSettings(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该材料类型仍有板块、标题、报告通知或部门配置。请先清理相关配置。");
        }
        requireRow(persistence.deleteConfig(kind, id));
    }

    /** 阻止会破坏共享关联的单项配置操作。 */
    private void requireIndependentConfig(String kind, long id) {
        if (!Set.of("section", "scope", "contact").contains(kind)) return;
        persistence.lockConfigMaterialTypes();
        if (persistence.isSharedConfigEntry(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请在板块配置或标题配置中维护共享配置");
        }
    }

    /** 检查仍引用指定材料类型的部门关键字。 */
    @GetMapping("/material-types/{id}/department-keyword-references")
    public Map<String, Boolean> materialTypeKeywordReferences(@PathVariable long id,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireConfigWrite("material-type", id, null, editor);
        return Map.of("referenced", persistence.hasDepartmentKeywordsForMaterialType(id));
    }

    /** 集中校验通用新增、更新和删除入口的权限。 */
    private void requireConfigWrite(String kind, Long id, Entry body, String editor) {
        checkKind(kind);
        switch (kind) {
            case "material-type" -> {
                // 材料类型是共享配置，系统管理员也有全量维护权限。
                if (!service.canManageAllConfigurations(editor)) PptAnomalyController.requireProductDepartment(editor, people);
            }
            case "department" -> {
                var access = service.configDepartmentAccess(editor);
                if (id != null) {
                    // 更新和删除均以数据库归属为准，并在写入事务中锁定该记录。
                    String currentDepartment = persistence.lockDepartmentKeywordTarget(id);
                    requireRow(currentDepartment == null ? 0 : 1);
                    access.requireMaintenance(currentDepartment);
                }
                // 新增及更新均校验提交的目标部门，覆盖跨部门调整归属的场景。
                if (body != null) access.requireMaintenance(required(body.target(), CONFIG_TARGET_LIMIT));
            }
            default -> service.requireBoardAndTitleMaintenance(editor);
        }
    }

    /** 统一校验配置名称、目标值和解析范围后写入数据库。 */
    private void save(String kind, Long id, Entry body) {
        saveScoped(0, kind, id, body);
    }

    /** 在已解析的材料类型作用域下新增或更新配置。 */
    private void saveScoped(long typeId, String kind, Long id, Entry body) {
        checkKind(kind);
        String name = required(body.name(), CONFIG_NAME_LIMIT);
        // 材料类型只维护名称，复用配置表的必填目标字段保存同一名称。
        String target = "material-type".equals(kind) ? name : required(body.target(), CONFIG_TARGET_LIMIT);
        if ("scope".equals(kind) && !MODES.contains(target)) throw bad("识别范围无效");
        if ("contact".equals(kind)) {
            if (!persistence.sections(typeId).contains(name)) throw bad("请选择已有板块");
            if (id != null) {
                var contact = scopedEntries(kind, typeId).get(name);
                if (contact == null || !id.equals(contact.id())) throw bad("联系人只能在原板块内更换");
            }
            target = service.requireContactGroup(target);
        }
        boolean upper = "scope".equals(kind) && "UPPER_TABLE_ONLY".equals(target);
        Double ratio = upper ? body.upperLimitRatio() : null;
        Integer first = upper ? body.firstRow() : null;
        Integer last = upper ? body.lastRow() : null;
        if ((ratio != null && (!Double.isFinite(ratio) || ratio <= 0 || ratio > 1))
                || (first != null && first < 1) || (last != null && last < (first == null ? 1 : first))) {
            throw bad("表格范围无效");
        }
        List<String> handlerIds = null;
        if ("department".equals(kind) && body.handlerUserIds() != null) {
            handlerIds = body.handlerUserIds().stream().map(value -> required(value, HANDLER_ID_LIMIT)).distinct().toList();
            var directory = service.ledgerPeople(handlerIds);
            if (!directory.keySet().containsAll(handlerIds)) throw bad("请选择人员台账中的经办人");
        }
        List<Long> materialTypeIds = null;
        if ("department".equals(kind) && (id == null || body.materialTypes() != null)) {
            var materialTypes = body.materialTypes() == null ? List.<String>of() : body.materialTypes();
            materialTypeIds = resolveKeywordMaterialTypes(materialTypes,
                    materialTypes.isEmpty() ? Map.of() : entriesByName("material-type"), "");
        }
        if ("department".equals(kind)) {
            var effectiveTypes = materialTypeIds != null ? materialTypeIds
                    : persistence.departmentKeywordMaterialTypes(List.of(id)).stream()
                            .map(type -> service.requireMaterialTypeId(type.name())).toList();
            lockMaterialTypes(effectiveTypes);
            requireUniqueKeyword(id, name, effectiveTypes, "");
            long keywordId = id == null ? createDepartmentKeyword(name, target) : id;
            if (id != null) requireRow(persistence.updateConfig(kind, new Entry(id, name, target, null, null, null)));
            if (handlerIds != null) saveDepartmentKeywordHandlers(keywordId, handlerIds);
            if (materialTypeIds != null) saveDepartmentKeywordMaterialTypes(keywordId, materialTypeIds);
            return;
        }
        try {
            Entry entry = new Entry(id, name, target, ratio, first, last);
            if (id == null) {
                if (typeId == 0) persistence.createConfig(kind, entry);
                else persistence.createScopedConfig(kind, entry, typeId);
            }
            else {
                String previousType = "material-type".equals(kind) ? persistence.lockMaterialTypeName(id) : null;
                requireRow(persistence.updateConfig(kind, entry));
                if (previousType != null && !previousType.equals(name)) {
                    persistence.renameBatchMaterialType(previousType, name);
                    persistence.renameMaterialIgnoreRules(previousType, name);
                }
            }
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有相同的配置键");
        }
    }

    /** 创建部门关键字并保存其材料类型及经办人关联。 */
    private long createDepartmentKeyword(String name, String target) {
        Map<String, Object> row = new HashMap<>();
        row.put("name", name);
        row.put("target", target);
        requireRow(persistence.createDepartmentKeyword(row));
        return ((Number) row.get("id")).longValue();
    }

    /** 按固定顺序锁定材料类型，防止关键字配置并发冲突。 */
    private void lockMaterialTypes(List<Long> typeIds) {
        for (long typeId : typeIds.stream().distinct().sorted().toList()) {
            if (persistence.lockMaterialTypeName(typeId) == null) throw bad("材料类型不存在");
        }
    }

    /** 校验当前范围内是否出现相同的关键字配置。 */
    private void requireUniqueKeyword(Long id, String name, List<Long> typeIds, String prefix) {
        if (!typeIds.isEmpty() && persistence.hasOverlappingDepartmentKeyword(id, name, typeIds)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, prefix + "所选材料类型已有相同的匹配关键字");
        }
    }

    /** 保存部门关键字配置的经办人顺序。 */
    private void saveDepartmentKeywordHandlers(long id, List<String> handlerIds) {
        persistence.deleteDepartmentKeywordHandlers(id);
        if (!handlerIds.isEmpty()) persistence.insertDepartmentKeywordHandlers(id, handlerIds);
    }

    /** 校验并解析部门关键字关联的材料类型。 */
    private static List<Long> resolveKeywordMaterialTypes(List<String> names, Map<String, Entry> configuredTypes,
                                                           String messagePrefix) {
        if (names.isEmpty()) throw bad(messagePrefix + "请选择至少一种材料类型");
        return names.stream().map(name -> {
            if (name == null || name.isBlank()) throw bad(messagePrefix + "请填写材料类型名称");
            String typeName = name.strip();
            Entry type = configuredTypes.get(typeName);
            if (type == null) throw bad(messagePrefix + "未配置材料类型「" + typeName + "」");
            return type.id();
        }).distinct().toList();
    }

    /** 替换部门关键字与材料类型之间的关联。 */
    private void saveDepartmentKeywordMaterialTypes(long id, List<Long> typeIds) {
        persistence.deleteDepartmentKeywordMaterialTypes(id);
        if (!typeIds.isEmpty()) persistence.insertDepartmentKeywordMaterialTypes(id, typeIds);
    }

    /** 校验配置类别处于当前支持范围。 */
    private static void checkKind(String kind) {
        if (!KINDS.contains(kind)) throw bad("配置类型无效");
    }

    /** 规范化必填字符串并校验长度。 */
    private static String required(String value, int length) {
        if (value == null || value.isBlank() || value.trim().length() > length) throw bad("配置内容为空或超出长度限制");
        return value.trim();
    }

    /** 确认目标记录存在或更新成功。 */
    private static void requireRow(int count) {
        if (count == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "配置不存在");
    }

    /** 构造参数校验失败的 HTTP 400 异常。 */
    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
