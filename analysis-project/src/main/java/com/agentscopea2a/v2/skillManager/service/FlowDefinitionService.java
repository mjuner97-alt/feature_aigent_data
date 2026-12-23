package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.audit.ResourceChangeAuditService;
import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.agentscopea2a.v2.skillManager.config.SkillFlowProperties;
import com.agentscopea2a.v2.skillManager.dto.FlowMetricReadinessDto;
import com.agentscopea2a.v2.skillManager.dto.FlowValidationDto;
import com.agentscopea2a.v2.skillManager.dto.NotifySettingsDto;
import com.agentscopea2a.v2.skillManager.dto.NotifySettingsUpdateRequest;
import com.agentscopea2a.v2.skillManager.dto.SkillFlowDefinitionRequest;
import com.agentscopea2a.v2.skillManager.dto.SkillFlowDto;
import com.agentscopea2a.v2.skillManager.entity.*;
import com.agentscopea2a.v2.skillManager.mapper.SkillDependencyMetricMapper;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import com.agentscopea2a.v2.skillManager.mapper.SkillMapper;
import com.agentscopea2a.v2.skillManager.notification.NotificationContact;
import com.agentscopea2a.v2.skillManager.notification.NotificationReceivers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.text.Normalizer;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Skill Flow 定义服务:流程(编排)的增删改查、启停与完整性校验。
 *
 * <p>关键规则:</p>
 * <ul>
 *   <li>流程可跨用户查看，写操作仅允许创建人(owner);</li>
 *   <li>启用前必须通过完整性校验(模板变量、skill/指标可用、触发词流程内唯一);</li>
 *   <li>更新采用"整体替换子项":节点、节点指标、触发词全部删掉重插;</li>
 *   <li>触发词做 NFKC 归一化后流程内唯一，跨流程重复时由聊天入口提供候选选择。</li>
 * </ul>
 */
@Service
public class FlowDefinitionService {

    private static final Logger log = LoggerFactory.getLogger(FlowDefinitionService.class);

    @org.springframework.beans.factory.annotation.Autowired
    private TeamReportService teamReports;

    private final SkillFlowMapper flowMapper;
    private final SkillMapper skillMapper;
    private final SkillDependencyMetricMapper metricMapper;
    private final MockOrgService orgService;
    private final Clock clock;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final ObjectMapper objectMapper;
    private final NotificationRecipientService recipientService;
    private final ScriptParamRuleService paramRuleService;
    private final AdminRoleService adminRoleService;
    private final ResourceChangeAuditService auditService;
    private final com.agentscopea2a.v2.skillManager.mapper.LongTaskConfigMapper configMapper;

    public FlowDefinitionService(
        SkillFlowMapper flowMapper,
        SkillMapper skillMapper,
        SkillDependencyMetricMapper metricMapper,
        MockOrgService orgService,
        @Qualifier("skillFlowClock") Clock skillFlowClock,
        ScriptRegistryMapper scriptRegistryMapper,
        ObjectMapper objectMapper,
        NotificationRecipientService recipientService,
        ScriptParamRuleService paramRuleService,
        AdminRoleService adminRoleService,
        ResourceChangeAuditService auditService,
        com.agentscopea2a.v2.skillManager.mapper.LongTaskConfigMapper configMapper
    ) {
        this.flowMapper = flowMapper;
        this.skillMapper = skillMapper;
        this.metricMapper = metricMapper;
        this.orgService = orgService;
        this.clock = skillFlowClock;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.objectMapper = objectMapper;
        this.recipientService = recipientService;
        this.paramRuleService = paramRuleService;
        this.adminRoleService = adminRoleService;
        this.auditService = auditService;
        this.configMapper = configMapper;
    }

    /** 创建流程;code 缺省自动生成,enabled=true 时先做完整性校验。 */
    @Transactional("gaussCustomerTransactionManager")
    public SkillFlowDto create(SkillFlowDefinitionRequest request, String userId) {
        requireUser(userId);
        request = withBackendDefaults(request);
        if (request.typeId() == null) throw new IllegalStateException("FlowTypeRequired: 请先选择已配置的任务类型");
        if (teamReports != null) request = teamReports.prepare(request, null);
        validateBasic(request, null);
        String notifyScheduleRules = resolveNotifyScheduleRules(request, null);
        validateNameConflict(request.name(), null);
        if (Boolean.TRUE.equals(request.enabled())) {
            requireComplete(request, userId, null);
        }
        SkillFlow flow = toFlow(request, userId, null);
        flow.setNotifyScheduleRules(notifyScheduleRules);
        flowMapper.insertFlow(flow);
        if (teamReports != null) teamReports.savePool(flow.getId(), request.teamReport());
        replaceChildren(flow.getId(), request, userId);
        replaceExecutors(flow.getId(), request.executors(), userId);
        if (request.notifySettings() != null) updateNotifySettings(flow.getId(), request.notifySettings(), userId);
        auditService.record(
            "long_task_flow",
            String.valueOf(flow.getId()),
            flow.getName(),
            "create",
            "新增长任务编排",
            userId,
            userId,
            flowChanges(null, request)
        );
        return get(flow.getId(), userId);
    }

    /** 更新流程:仅 owner;code 不能撞其他流程;启用态必须完整;公开流程被修改后自动退出公开。 */
    @Transactional("gaussCustomerTransactionManager")
    public SkillFlowDto update(Long id, SkillFlowDefinitionRequest request, String userId) {
        SkillFlow existing = requireOwner(id, userId);
        if (
            request.typeId() != null && !Objects.equals(request.typeId(), existing.getTypeId())
        ) throw new IllegalStateException("FlowTypeImmutable: 类型保存后不可修改");
        request = withBackendDefaults(request);
        if (teamReports != null) {
            teamReports.lock(id);
            request = teamReports.prepare(request, existing);
        }
        validateBasic(request, id);
        String notifyScheduleRules = resolveNotifyScheduleRules(request, existing.getNotifyScheduleRules());
        validateNameConflict(request.name(), id);
        if (Boolean.TRUE.equals(request.enabled())) {
            requireComplete(request, userId, id);
        } else {
            validateKeywordConflicts(request.triggers(), id);
        }
        // 子表替换前读取旧配置，避免审计中的修改前节点、关键词已被新数据覆盖。
        List<ResourceChangeAuditService.Change> auditChanges = flowChanges(existing, request);
        SkillFlow updated = toFlow(request, existing.getCreatedBy(), existing.getCode());
        updated.setNotifyScheduleRules(notifyScheduleRules);
        updated.setId(id);
        if (request.typeId() == null) updated.setTypeId(existing.getTypeId());
        if (request.teamReport() == null) updated.setTeamReportJson(existing.getTeamReportJson());
        // 通知收件人配置不在编排表单里(toFlow 不会带),整体替换定义时原样保留,由通知设置抽屉独立维护。
        updated.setNotifyReceivers(existing.getNotifyReceivers());
        updated.setNotifyReceiverTriggers(existing.getNotifyReceiverTriggers());
        // 公开流程一旦被创建人修改即自动退出公开(须重新联系开发人员开通),普通更新接口不允许保留该状态。
        boolean wasPublic = Boolean.TRUE.equals(existing.getChatPublic());
        updated.setChatPublic(false);
        flowMapper.updateFlow(updated);
        if (teamReports != null) teamReports.savePool(id, request.teamReport());
        replaceChildren(id, request, userId);
        replaceExecutors(id, request.executors(), existing.getCreatedBy());
        if (request.notifySettings() != null) updateNotifySettings(id, request.notifySettings(), userId);
        if (wasPublic) {
            // TODO 通知开发人员:公开流程已被修改并自动退出公开,需审核后重新开通(接入内部通知系统后实现)。
            log.warn(
                "[Flow] public flow auto-exited public on update: flowId={}, name={}, owner={}",
                id,
                updated.getName(),
                userId
            );
        }
        auditService.record(
            "long_task_flow",
            String.valueOf(id),
            updated.getName(),
            "update",
            "编辑长任务编排",
            userId,
            userId,
            auditChanges
        );
        return get(id, userId);
    }

    /** 配置广场只更新分类和状态，避免全量替换编排及其子表。 */
    @Transactional("gaussCustomerTransactionManager")
    public void updateConfig(Long id, Long typeId, Boolean enabled, String userId) {
        requireUser(userId);
        if (!adminRoleService.isAdminUserId(userId)) {
            throw new IllegalStateException("FlowAccessDenied: only admins may modify long task config");
        }
        SkillFlow flow = requireReadable(id, userId);
        if (typeId == null || enabled == null) throw new IllegalArgumentException("LongTaskConfigFieldsRequired");
        LongTaskType type = configMapper.selectTypeById(typeId);
        if (type == null) throw new IllegalArgumentException("LongTaskTypeNotFound");
        if (!Objects.equals(typeId, flow.getTypeId()) && !Boolean.TRUE.equals(type.getEnabled())) {
            throw new IllegalArgumentException("LongTaskTypeDisabled");
        }
        // 分类调整不重新校验；由停用转为启用时仍需以任务创建人检查完整性。
        if (enabled && !Boolean.TRUE.equals(flow.getEnabled())) {
            requireComplete(toRequest(flow, id), flow.getCreatedBy(), id);
        }
        List<ResourceChangeAuditService.Change> changes = new ArrayList<>();
        addFlowChange(changes, "type_id", "任务类型", flow.getTypeId(), typeId);
        addFlowChange(changes, "enabled", "启用状态", flow.getEnabled(), enabled);
        if (flowMapper.updateFlowConfig(id, typeId, enabled) != 1) {
            throw new IllegalStateException("FlowNotFound: config was not updated; refresh and retry");
        }
        auditService.record("long_task_flow", String.valueOf(id), flow.getName(), "update", "编辑长任务配置",
                userId, userId, changes);
    }

    /** 启用/停用:启用前强制完整性校验(不能启用一个跑不起来的编排)。 */
    @Transactional("gaussCustomerTransactionManager")
    public SkillFlowDto setEnabled(Long id, boolean enabled, String userId) {
        SkillFlow flow = requireOwner(id, userId);
        if (enabled) {
            requireComplete(toRequest(flow, id), userId, id);
        }
        flowMapper.updateFlowEnabled(id, enabled);
        flow.setEnabled(enabled);
        auditService.record(
            "long_task_flow",
            String.valueOf(id),
            flow.getName(),
            "update",
            "更新长任务启用状态",
            userId,
            userId,
            List.of(
                new ResourceChangeAuditService.Change(
                    "field",
                    "",
                    "",
                    "enabled",
                    "启用状态",
                    "update",
                    Boolean.toString(!enabled),
                    Boolean.toString(enabled)
                )
            )
        );
        return toDto(flow);
    }

    /** 软删除流程。 */
    @Transactional("gaussCustomerTransactionManager")
    public void delete(Long id, String userId) {
        SkillFlow existing = requireOwner(id, userId);
        flowMapper.deleteTriggersByFlowId(id);
        flowMapper.deleteExecutorsByFlowId(id);
        flowMapper.softDeleteFlow(id);
        auditService.record(
            "long_task_flow",
            String.valueOf(id),
            existing.getName(),
            "delete",
            "删除长任务编排",
            userId,
            userId,
            List.of(
                new ResourceChangeAuditService.Change(
                    "resource",
                    String.valueOf(id),
                    existing.getName(),
                    "flow",
                    "长任务编排",
                    "delete",
                    existing.getName(),
                    "已删除"
                )
            )
        );
    }

    private List<ResourceChangeAuditService.Change> flowChanges(SkillFlow old, SkillFlowDefinitionRequest n) {
        List<ResourceChangeAuditService.Change> out = new ArrayList<>();
        String beforeSnapshot = old == null ? null : snapshot(toRequest(old, old.getId()));
        String afterSnapshot = snapshot(n);
        if (!Objects.equals(beforeSnapshot, afterSnapshot)) out.add(
            new ResourceChangeAuditService.Change(
                "resource",
                old == null ? "" : String.valueOf(old.getId()),
                n.name(),
                "definition",
                "长任务完整配置",
                old == null ? "create" : "update",
                beforeSnapshot == null ? "" : beforeSnapshot,
                afterSnapshot
            )
        );
        addFlowChange(out, "name", "流程名称", old == null ? null : old.getName(), n.name());
        addFlowChange(out, "description", "描述", old == null ? null : old.getDescription(), n.description());
        addFlowChange(out, "task_question", "任务问题", old == null ? null : old.getTaskQuestion(), n.taskQuestion());
        if (n.typeId() != null) addFlowChange(
            out,
            "type_id",
            "任务类型",
            old == null ? null : old.getTypeId(),
            n.typeId()
        );
        addFlowChange(out, "enabled", "启用状态", old == null ? null : old.getEnabled(), n.enabled());
        return out;
    }

    private String snapshot(Object value) {
        try {
            return ResourceChangeAuditService.truncateForAudit(objectMapper.writeValueAsString(value));
        } catch (JsonProcessingException ex) {
            return "（配置序列化失败：" + ex.getMessage() + "）";
        }
    }

    private static void addFlowChange(
        List<ResourceChangeAuditService.Change> out,
        String field,
        String label,
        Object old,
        Object now
    ) {
        String before = old == null ? "" : String.valueOf(old),
            after = now == null ? "" : String.valueOf(now);
        if (before.isBlank()) before = "";
        if (after.isBlank()) after = "";
        if (Objects.equals(before, after)) return;
        out.add(new ResourceChangeAuditService.Change("field", "", "", field, label, "update", before, after));
    }

    /** 流程列表;筛选语义与独立任务一致,写操作仍由 owner 校验保护。 */
    public List<SkillFlowDto> list(String userId, Boolean enabled, String keyword, String createdBy, boolean all) {
        requireUser(userId);
        return flowMapper
            .selectFlows(all ? null : userId, enabled, trim(keyword), trim(createdBy))
            .stream()
            .map(this::toDto)
            .toList();
    }

    public com.agentscopea2a.v2.skillManager.dto.PageResult<com.agentscopea2a.v2.skillManager.dto.SkillFlowSummaryDto> page(
        String userId,
        Boolean enabled,
        String keyword,
        String createdBy,
        boolean all,
        int page,
        int pageSize,
        Long typeId
    ) {
        requireUser(userId);
        page = com.agentscopea2a.v2.skillManager.dto.PageResult.safePage(page);
        pageSize = com.agentscopea2a.v2.skillManager.dto.PageResult.safeSize(pageSize);
        String owner = all ? null : userId;
        // 创建人筛选支持逗号分隔多个 ID:前端按姓名搜人后把匹配到的 userId 列表传回。
        List<String> createdBys = java.util.Arrays.stream(trim(createdBy).split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .distinct()
            .toList();
        long total = flowMapper.countFlowPage(owner, enabled, trim(keyword), createdBys, typeId);
        var items = flowMapper.selectFlowPage(
            owner,
            enabled,
            trim(keyword),
            createdBys,
            typeId,
            userId,
            (long) (page - 1) * pageSize,
            pageSize
        );
        if (!items.isEmpty()) {
            var batchRows = flowMapper.selectManualBatchSummaries(
                items.stream().map(com.agentscopea2a.v2.skillManager.dto.SkillFlowSummaryDto::getId).toList()
            );
            for (var batch : batchRows)
                for (var item : items)
                    if (item.getId().longValue() == ((Number) batch.get("flow_id")).longValue()) {
                        item.setManualBatchId((String) batch.get("batch_id"));
                        item.setManualBatchTotal(((Number) batch.get("batch_total")).intValue());
                        item.setManualBatchCompleted(((Number) batch.get("batch_completed")).intValue());
                    }
            var rows = flowMapper.selectPageMetricRows(
                items.stream().map(com.agentscopea2a.v2.skillManager.dto.SkillFlowSummaryDto::getId).toList()
            );
            Map<Long, Set<Long>> nodes = new java.util.HashMap<>();
            Map<Long, Set<Long>> metrics = new java.util.HashMap<>();
            for (var row : rows) {
                nodes.computeIfAbsent(row.getFlowId(), ignored -> new HashSet<>()).add(row.getNodeId());
                var effective = metrics.computeIfAbsent(row.getFlowId(), ignored -> new HashSet<>());
                effective.addAll(MetricDependencyIds.parse(row.getDefaultMetricIds()));
            }
            boolean validExecutor = orgService != null && orgService.userExists(userId);
            for (var item : items) {
                item.setCanExecute(item.isCanExecute() && (userId.equals(item.getCreatedBy()) || validExecutor));
                item.setNodeCount(nodes.getOrDefault(item.getId(), Set.of()).size());
                item.setMetricCount(metrics.getOrDefault(item.getId(), Set.of()).size());
            }
        }
        return new com.agentscopea2a.v2.skillManager.dto.PageResult<>(items, page, pageSize, total);
    }

    /** 流程详情。 */
    public SkillFlowDto get(Long id, String userId) {
        return toDto(requireReadable(id, userId));
    }

    // ==================== 通知设置(通知设置抽屉专用,与流程编排表单解耦) ====================

    /** 查询流程通知设置(仅创建人)。读取优先级与发送侧一致:配置存在读关系表,不存在兼容读旧字段;失效收件人不回显。 */
    public NotifySettingsDto getNotifySettings(Long id, String userId) {
        SkillFlow flow = requireOwner(id, userId);
        List<String> receivers = resolveDisplayReceivers(
            NotificationConfig.TARGET_TYPE_SKILL_FLOW,
            id,
            flow.getNotifyReceivers(),
            "AUTO_METRIC"
        );
        List<String> triggers = NotificationReceivers.parse(flow.getNotifyReceiverTriggers());
        return new NotifySettingsDto(
            receivers,
            triggers.isEmpty() ? null : triggers,
            flow.getNotifyEnabled(),
            filterRecipientGroups(
                recipientService.findConfiguredUserIdsByTrigger(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id)
            ),
            orgService.filterExistingUserIds(
                recipientService
                    .findConfiguredUserIds(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id, "AUTO_METRIC", "CC")
                    .orElse(List.of())
            ),
            filterRecipientGroups(
                recipientService.findConfiguredUserIdsByTrigger(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id, "CC")
            )
        );
    }

    /**
     * 更新流程通知设置:收件人名单写入 notification_recipient 关系表(主存储,先建配置再全量替换),
     * 旧逗号字段同步双写(兼容期保留,待旧字段清理后移除);触发类型范围只做值域校验
     * (CHAT/MANUAL/AUTO_METRIC,非人员,不做人员表校验);notifyEnabled 为完成通知开关
     * (null = 不修改),经 updateFlowNotifySettings 落库,保证页面勾选状态保存一致。
     * 发送侧仅在有效 TO 名单为空时使用触发人兜底。
     */
    @Transactional("gaussCustomerTransactionManager")
    public NotifySettingsDto updateNotifySettings(Long id, NotifySettingsUpdateRequest req, String userId) {
        SkillFlow flow = requireOwner(id, userId);
        List<String> receivers = orgService.filterExistingUserIds(req == null ? null : req.notifyReceivers());
        Map<String, List<String>> toGroups = req == null ? null : req.notifyReceiversByTrigger();
        Map<String, List<String>> ccGroups = req == null ? null : req.ccReceiversByTrigger();
        java.util.Set<String> scopes = new java.util.LinkedHashSet<>();
        if (toGroups != null) scopes.addAll(toGroups.keySet());
        if (ccGroups != null) scopes.addAll(ccGroups.keySet());
        if (scopes.isEmpty()) {
            recipientService.replaceRecipients(
                NotificationConfig.TARGET_TYPE_SKILL_FLOW,
                id,
                "DEFAULT",
                receivers,
                req == null || req.ccReceivers() == null
                    ? recipientService
                          .findConfiguredUserIds(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id, "DEFAULT", "CC")
                          .orElse(List.of())
                    : orgService.filterExistingUserIds(req.ccReceivers()),
                userId
            );
        } else {
            for (String scope : scopes) {
                List<String> to =
                    toGroups != null && toGroups.containsKey(scope)
                        ? toGroups.get(scope)
                        : recipientService
                              .findConfiguredUserIds(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id, scope)
                              .orElse(List.of());
                List<String> cc =
                    ccGroups != null && ccGroups.containsKey(scope)
                        ? ccGroups.get(scope)
                        : recipientService
                              .findConfiguredUserIds(NotificationConfig.TARGET_TYPE_SKILL_FLOW, id, scope, "CC")
                              .orElse(List.of());
                recipientService.replaceRecipients(
                    NotificationConfig.TARGET_TYPE_SKILL_FLOW,
                    id,
                    scope,
                    orgService.filterExistingUserIds(to),
                    orgService.filterExistingUserIds(cc),
                    userId
                );
            }
        }
        String triggerScope = NotificationReceivers.toCsv(req == null ? null : req.notifyReceiverTriggers());
        validateTriggerScope(NotificationReceivers.parse(triggerScope));
        flowMapper.updateFlowNotifySettings(
            id,
            NotificationReceivers.toCsv(receivers),
            triggerScope,
            req == null ? null : req.notifyEnabled()
        );
        return getNotifySettings(id, userId);
    }

    private Map<String, List<String>> filterRecipientGroups(Map<String, List<String>> groups) {
        Map<String, List<String>> filtered = new LinkedHashMap<>();
        groups.forEach((scope, ids) -> filtered.put(scope, orgService.filterExistingUserIds(ids)));
        return filtered;
    }

    /**
     * 通知设置展示名单解析(与发送侧同一读取优先级):{@code notification_config} 存在
     * 只读关系表;不存在才兼容读旧逗号字段(记录兼容日志)。再统一剔除人员表已失效的工号。
     */
    private List<String> resolveDisplayReceivers(
        String targetType,
        Long targetId,
        String legacyCsv,
        String triggerType
    ) {
        List<String> userIds = recipientService
            .findConfiguredUserIds(targetType, targetId, triggerType)
            .orElseGet(() -> {
                log.info(
                    "[Flow] notification_config missing for flow {}, " +
                        "display falls back to legacy notify_receivers (compat)",
                    targetId
                );
                return NotificationReceivers.parse(legacyCsv);
            });
        return orgService.filterExistingUserIds(userIds);
    }

    /** 触发类型范围值域校验:仅允许 CHAT/MANUAL/AUTO_METRIC。 */
    private void validateTriggerScope(List<String> triggers) {
        for (String trigger : triggers) {
            if (!"CHAT".equals(trigger) && !"MANUAL".equals(trigger) && !"AUTO_METRIC".equals(trigger)) {
                throw new IllegalArgumentException("NotifyTriggerScopeInvalid: 非法触发类型 " + trigger);
            }
        }
    }

    /** 完整性预检:收集全部错误返回(不抛异常),供编辑器展示。 */
    public FlowValidationDto validate(Long id, String userId) {
        SkillFlow flow = requireOwner(id, userId);
        List<String> errors = validationErrors(toRequest(flow, id), userId, id);
        return new FlowValidationDto(errors.isEmpty(), errors);
    }

    /**
     * 手动执行预检:返回流程全部依赖指标"今日"的就绪状态(含受影响节点)。
     * 前端据此弹"数据未就绪是否执行"确认,未就绪时执行会挂 WAITING_METRICS。
     */
    public List<FlowMetricReadinessDto> metricReadiness(Long id, String userId) {
        SkillFlow flow = requireReadable(id, userId);
        LocalDate dataDate = LocalDate.now(clock);
        // 同一指标按节点编号去重并保留编排顺序，便于前端折叠展示。
        Map<Long, Map<String, String>> affected = new LinkedHashMap<>();
        var nodes = definitionNodes(flow);
        var dependencies = loadNodeDependencies(nodes);
        for (SkillFlowNode node : nodes) {
            String displayName = dependencies.displayName(node);
            for (Long metricId : dependencies.resolve(node).metricIds()) {
                affected.computeIfAbsent(metricId, k -> new LinkedHashMap<>()).put(node.getNodeKey(), displayName);
            }
        }
        if (affected.isEmpty()) return List.of();
        // 批量获取状态，按节点首次引用顺序展示，缺失的指标仍保留。
        var ids = List.copyOf(affected.keySet());
        Map<Long, SkillDependencyMetric> metrics = new LinkedHashMap<>();
        for (var metric : metricMapper.selectByIds(ids)) metrics.put(metric.getId(), metric);
        Map<Long, SkillMetricReadiness> states = new LinkedHashMap<>();
        for (var state : flowMapper.selectMetricPrecheckStates(ids, dataDate)) states.put(state.getMetricId(), state);
        return affected
            .entrySet()
            .stream()
            .map(entry -> {
                SkillDependencyMetric metric = metrics.get(entry.getKey());
                SkillMetricReadiness ready = states.get(entry.getKey());
                return new FlowMetricReadinessDto(
                    entry.getKey(),
                    metric == null ? null : metric.getCode(),
                    metric == null ? null : metric.getName(),
                    ready == null ? "NOT_READY" : ready.getStatus().name(),
                    List.copyOf(entry.getValue().keySet()),
                    entry.getValue(),
                    dataDate,
                    ready != null && ready.getStatus() == MetricReadinessStatus.READY ? ready.getReadyAt() : null
                );
            })
            .toList();
    }

    /** 触发词归一化:NFKC -> 去首尾空白 -> 压缩连续空白 -> 小写,用于路由匹配与唯一性判断。 */
    public static String normalizeKeyword(String keyword) {
        if (keyword == null) return "";
        return Normalizer.normalize(keyword, Normalizer.Form.NFKC)
            .trim()
            .replaceAll("\\s+", " ")
            .toLowerCase(Locale.ROOT);
    }

    /** 基础校验(创建/更新都做):名称、触发词冲突、报告大纲结构。 */
    private void validateBasic(SkillFlowDefinitionRequest request, Long currentFlowId) {
        if (request == null) throw new IllegalStateException("FlowValidationFailed: request is required");
        validateNotificationContacts(request);
        if (trim(request.name()).isEmpty()) throw new IllegalStateException("FlowValidationFailed: name is required");
        List<String> outlineErrors = ReportOutlineValidator.validate(request.reportOutline(), nodeKeysOf(request));
        if (!outlineErrors.isEmpty()) {
            throw new IllegalStateException("FlowOutlineInvalid: " + String.join("; ", outlineErrors));
        }
        validateKeywordConflicts(request.triggers(), currentFlowId);
        // Drafts may remain structurally incomplete, but a saved time window
        // must already have a valid definition and compatible target type.
        for (SkillFlowDefinitionRequest.Node node : request.nodes()) {
            String params = node.scriptParamsJson();
            if (params == null || params.isBlank()) continue;
            if (params.contains("$public") && request.teamReport() == null) throw new IllegalStateException(
                "TeamReportPublicReferenceUnavailable: 历史模式不支持公共参数引用"
            );
            if (paramRuleService == null) {
                try {
                    JsonNode values = objectMapper.readTree(params);
                    if (values != null && values.isObject()) {
                        for (JsonNode value : values) {
                            if (value.isObject() && value.has("$dynamic")) throw new IllegalStateException(
                                "FlowValidationFailed: ScriptParamsInvalid: 动态参数校验服务不可用"
                            );
                        }
                    }
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("FlowValidationFailed: ScriptParamsInvalid: 参数 JSON 格式无效", e);
                }
            } else if (paramRuleService.containsDynamic(params) || params.contains("$public")) {
                List<String> errors = paramRuleService.validateParams(node.scriptId(), params);
                if (!errors.isEmpty()) throw new IllegalStateException(
                    "FlowValidationFailed: 节点 " + node.nodeKey() + "：" + String.join("; ", errors)
                );
            }
        }
    }

    /** 团队报告和普通长任务使用任务级联系人，历史部门对象沿用原校验。 */
    private static void validateNotificationContacts(SkillFlowDefinitionRequest request) {
        if (request.teamReport() != null && "DEPARTMENT".equals(request.teamReport().reportType())) {
            for (var target : request.teamReport().targets()) {
                try {
                    NotificationContact.validate(target.notifyContactName(), target.notifyContactPhone());
                } catch (IllegalStateException e) {
                    String objectName =
                        target.teamName() == null
                            ? Objects.toString(target.departmentName(), request.teamReport().departmentName())
                            : target.teamName();
                    throw new IllegalStateException(objectName + "：" + e.getMessage(), e);
                }
            }
            return;
        }
        NotificationContact.validate(request.notifyContactName(), request.notifyContactPhone());
    }

    private static Set<String> nodeKeysOf(SkillFlowDefinitionRequest request) {
        return request
            .nodes()
            .stream()
            .map(node -> node.nodeKey() == null ? "" : node.nodeKey().trim())
            .filter(key -> !key.isEmpty())
            .collect(java.util.stream.Collectors.toSet());
    }

    /** 完整性校验:任何错误直接抛异常(启用流程的硬门槛)。 */
    private void requireComplete(SkillFlowDefinitionRequest request, String userId, Long currentFlowId) {
        List<String> errors = validationErrors(request, userId, currentFlowId);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("FlowValidationFailed: " + String.join("; ", errors));
        }
    }

    /** 收集全部完整性错误:汇总模板、触发词(skill 可用性/唯一性)、节点(skill/模板/重试次数/指标/nodeKey)。 */
    private List<String> validationErrors(SkillFlowDefinitionRequest request, String userId, Long currentFlowId) {
        List<String> errors = new ArrayList<>();
        try {
            validateNotificationContacts(request);
        } catch (IllegalStateException e) {
            errors.add(e.getMessage());
        }
        if (request.nodes().isEmpty()) errors.add("flow must define at least one node");
        if (request.triggers().isEmpty()) errors.add("flow must define at least one trigger");

        Set<String> normalizedKeywords = new HashSet<>();
        for (SkillFlowDefinitionRequest.Trigger trigger : request.triggers()) {
            String normalized = normalizeKeyword(trigger.keyword());
            if (normalized.isEmpty()) errors.add("trigger keyword must not be blank");
            if (!normalizedKeywords.add(normalized)) errors.add("duplicate trigger keyword: " + normalized);
        }

        Set<String> nodeKeys = new HashSet<>();
        boolean hasPython = false,
            hasLegacy = false;
        for (SkillFlowDefinitionRequest.Node node : request.nodes()) {
            String nodeKey = trim(node.nodeKey());
            if (nodeKey.isEmpty()) errors.add("node key must not be blank");
            else if (!nodeKeys.add(nodeKey)) errors.add("duplicate node key: " + nodeKey);
            String type =
                node.nodeType() == null || node.nodeType().isBlank()
                    ? "skill"
                    : node.nodeType().toLowerCase(Locale.ROOT);
            boolean python = "python".equals(type);
            boolean legacy = !python && ("skill".equals(type) || node.nodeType() == null || node.nodeType().isBlank());
            hasPython |= python;
            hasLegacy |= legacy;
            if (python) {
                if (node.skillId() != null) errors.add("PythonNodeMustNotBindSkill: " + nodeKey);
                if (trim(node.scriptId()).isEmpty()) errors.add("PythonScriptRequired: " + nodeKey);
                else {
                    ScriptRegistryEntry script = scriptRegistryMapper.selectByScriptId(node.scriptId());
                    if (script == null || !Integer.valueOf(1).equals(script.getEnabled())) errors.add(
                        "ScriptUnavailable: " + node.scriptId()
                    );
                }
                if (node.scriptParamsJson() != null && !node.scriptParamsJson().isBlank()) {
                    try {
                        objectMapper.readTree(node.scriptParamsJson());
                    } catch (Exception e) {
                        errors.add("MalformedScriptParamsJson: " + nodeKey);
                    }
                    // 校验节点自带的动态时间配置及其参数类型，拒绝旧预设标记。
                    errors.addAll(paramRuleService.validateParams(node.scriptId(), node.scriptParamsJson()));
                }
            } else if (legacy) {
                if (node.skillId() == null || !skillMapper.selectSkillAvailableForUser(node.skillId(), userId)) {
                    errors.add("SkillUnavailable: skill is not available to user: " + node.skillId());
                }
            } else errors.add("UnsupportedNodeType: " + node.nodeType());
            // Python 节点按脚本+参数执行,问题模板选填;只有旧 Skill 节点必须填(它就是 Skill 的输入)
            if (!python && trim(node.questionTemplate()).isEmpty()) errors.add(
                "node question must not be blank: " + nodeKey
            );
            if (node.maxAttempts() != null && node.maxAttempts() < 1) errors.add("maxAttempts must be positive");
        }
        if (hasPython && hasLegacy) errors.add(
            "MixedNodeTypesUnsupported: Python and legacy Skill nodes cannot be combined"
        );
        errors.addAll(ReportOutlineValidator.validate(request.reportOutline(), nodeKeysOf(request)));
        return errors;
    }

    /** 触发词冲突硬校验：仅限制同流程内重复，允许不同流程复用关键词。 */
    private void validateKeywordConflicts(List<SkillFlowDefinitionRequest.Trigger> triggers, Long currentFlowId) {
        Set<String> seen = new HashSet<>();
        for (SkillFlowDefinitionRequest.Trigger trigger : triggers) {
            String normalized = normalizeKeyword(trigger.keyword());
            if (normalized.isEmpty()) continue;
            if (!seen.add(normalized)) {
                throw new IllegalStateException("FlowKeywordConflict: duplicate keyword in flow");
            }
        }
    }

    private void validateNameConflict(String name, Long currentFlowId) {
        SkillFlow owner = flowMapper.selectFlowByName(trim(name));
        if (owner != null && !Objects.equals(owner.getId(), currentFlowId)) {
            throw new IllegalStateException("FlowNameConflict: flow name already exists");
        }
    }

    /** 整体替换子项:先删旧节点/节点指标/触发词,再按请求重插。 */
    private void replaceChildren(Long flowId, SkillFlowDefinitionRequest request, String userId) {
        flowMapper.deleteNodeMetricsByFlowId(flowId);
        flowMapper.deleteNodesByFlowId(flowId);
        flowMapper.deleteTriggersByFlowId(flowId);
        for (SkillFlowDefinitionRequest.Node item : request.nodes()) {
            SkillFlowNode node = SkillFlowNode.builder()
                .flowId(flowId)
                .nodeKey(trim(item.nodeKey()))
                .nodeName(trim(item.nodeName()))
                .nodeType(item.nodeType())
                .scriptId(trim(item.scriptId()))
                .scriptParamsJson(
                    paramRuleService == null
                        ? item.scriptParamsJson()
                        : paramRuleService.prepareForSave(trim(item.scriptId()), item.scriptParamsJson())
                )
                .skillId(item.skillId())
                .questionTemplate(trim(item.questionTemplate()))
                .metricOverrideConfigured(false)
                .dependsOnJson("[]")
                .required(item.required() == null || item.required())
                .maxAttempts(SkillFlowProperties.NODE_MAX_ATTEMPTS)
                .sortOrder(item.sortOrder() == null ? 0 : item.sortOrder())
                .build();
            flowMapper.insertNode(node);
        }
        for (SkillFlowDefinitionRequest.Trigger item : request.triggers()) {
            flowMapper.insertTrigger(
                SkillFlowTrigger.builder()
                    .flowId(flowId)
                    .keyword(trim(item.keyword()))
                    .normalizedKeyword(normalizeKeyword(item.keyword()))
                    .priority(item.priority() == null ? 0 : item.priority())
                    .enabled(item.enabled() == null || item.enabled())
                    .createdBy(userId)
                    .build()
            );
        }
    }

    /** 把库里的流程定义还原成请求对象(启用校验复用同一套逻辑)。 */
    private SkillFlowDefinitionRequest toRequest(SkillFlow flow, Long flowId) {
        List<SkillFlowDefinitionRequest.Node> nodes = definitionNodes(flow)
            .stream()
            .map(node ->
                new SkillFlowDefinitionRequest.Node(
                    node.getNodeKey(),
                    node.getNodeName(),
                    node.getNodeType(),
                    node.getSkillId(),
                    node.getScriptId(),
                    node.getScriptParamsJson(),
                    node.getQuestionTemplate(),
                    List.of(),
                    false,
                    node.getRequired(),
                    node.getMaxAttempts(),
                    node.getSortOrder()
                )
            )
            .toList();
        List<SkillFlowDefinitionRequest.Trigger> triggers = flowMapper
            .selectTriggersByFlowId(flowId)
            .stream()
            .map(trigger ->
                new SkillFlowDefinitionRequest.Trigger(
                    trigger.getKeyword(),
                    trigger.getPriority(),
                    trigger.getEnabled()
                )
            )
            .toList();
        return new SkillFlowDefinitionRequest(
            flow.getCode(),
            flow.getName(),
            flow.getDescription(),
            flow.getTaskQuestion(),
            flow.getSummaryQuestionTemplate(),
            flow.getEnabled(),
            flow.getScheduleRules(),
            SkillFlowProperties.WORKER_COUNT,
            flow.getNotifyEnabled(),
            triggers,
            nodes,
            parseStoredOutline(flow),
            null,
            flow.getNotifyContactName(),
            flow.getNotifyContactPhone(),
            flow.getNotifyBodyTemplate(),
            null,
            flow.getAutoTriggerEnabled(),
            flow.getTypeId(),
            teamReports == null ? null : teamReports.config(flow),
            flow.getNotifyScheduleRules()
        );
    }

    /** 组装返回 DTO,附带 skill 名称与指标名称等展示信息。 */
    private SkillFlowDto toDto(SkillFlow flow) {
        List<SkillFlowDto.Trigger> triggers =
            flow.getId() == null
                ? List.of()
                : flowMapper
                      .selectTriggersByFlowId(flow.getId())
                      .stream()
                      .map(item ->
                          new SkillFlowDto.Trigger(
                              item.getId(),
                              item.getKeyword(),
                              item.getPriority(),
                              item.getEnabled()
                          )
                      )
                      .toList();
        List<SkillFlowNode> definitionNodes = flow.getId() == null ? List.of() : definitionNodes(flow);
        var dependencies = loadNodeDependencies(definitionNodes);
        List<SkillFlowDto.Node> nodes = definitionNodes
                      .stream()
                      .map(node -> {
                          Skill skill = dependencies.skills().get(node.getSkillId());
                          List<Long> metricIds = List.of();
                          List<String> metricNames = List.of();
                          var resolved = dependencies.resolve(node);
                          String skillName = skill == null ? null : skill.getName();
                          return new SkillFlowDto.Node(
                              node.getId(),
                              node.getNodeKey(),
                              resolveNodeDisplayName(node.getNodeName(), skillName),
                              node.getNodeType(),
                              node.getSkillId(),
                              node.getScriptId(),
                              node.getScriptParamsJson(),
                              skillName,
                              node.getQuestionTemplate(),
                              metricIds,
                              metricNames,
                              resolved.metricIds(),
                              resolved.source().name(),
                              false,
                              node.getRequired(),
                              node.getMaxAttempts(),
                              node.getSortOrder()
                          );
                      })
                      .toList();
        return new SkillFlowDto(
            flow.getId(),
            flow.getCode(),
            flow.getName(),
            flow.getDescription(),
            flow.getTaskQuestion(),
            flow.getSummaryQuestionTemplate(),
            flow.getEnabled(),
            flow.getScheduleRules(),
            SkillFlowProperties.WORKER_COUNT,
            flow.getNotifyEnabled(),
            Boolean.TRUE.equals(flow.getChatPublic()),
            triggers,
            nodes,
            parseOutlineObject(flow),
            flow.getCreatedBy(),
            flow.getCreatedAt(),
            flow.getUpdatedAt(),
            flow.getDeletedAt() != null,
            flow.getNotifyContactName(),
            flow.getNotifyContactPhone(),
            flow.getNotifyBodyTemplate(),
            displayExecutors(flow),
            flow.getAutoTriggerEnabled(),
            flow.getTypeId(),
            flow.getPriority(),
            teamReports == null ? null : teamReports.config(flow),
            flow.getNotifyScheduleRules()
        );
    }

    /** 旧客户端不传名单时保留授权；显式空数组清空授权。创建人天然可执行，不入关系表。 */
    private void replaceExecutors(Long flowId, List<String> requested, String ownerId) {
        if (requested == null) return;
        List<String> normalized = requested
            .stream()
            .filter(Objects::nonNull)
            .map(String::trim)
            .filter(id -> !id.isEmpty() && !id.equals(ownerId))
            .distinct()
            .toList();
        List<String> valid = orgService.filterExistingUserIds(normalized);
        flowMapper.deleteExecutorsByFlowId(flowId);
        for (String id : valid) flowMapper.insertExecutor(flowId, id);
    }

    /** 人员失效时不继续回显为可执行人；实际执行入口仍会再次校验。 */
    private List<String> displayExecutors(SkillFlow flow) {
        if (flow.getId() == null) return List.of();
        List<String> ids = flowMapper.selectExecutorIdsByFlowId(flow.getId());
        if (ids == null || ids.isEmpty()) return List.of();
        return orgService
            .filterExistingUserIds(ids)
            .stream()
            .filter(id -> !id.equals(flow.getCreatedBy()))
            .toList();
    }

    /** 详情与预检共用本次请求的依赖，避免逐节点查询。 */
    private record NodeDependencies(Map<Long, Skill> skills, Map<String, ScriptRegistryEntry> scripts) {
        /** 优先展示编排中的自定义名称，未填写时复用批量加载的脚本或技能名称。 */
        private String displayName(SkillFlowNode node) {
            String fallback;
            if (node.getScriptId() != null && !node.getScriptId().isBlank()) {
                var script = scripts.get(node.getScriptId().trim());
                fallback = script == null ? null : script.getName();
            } else {
                var skill = skills.get(node.getSkillId());
                fallback = skill == null ? null : skill.getName();
            }
            return Objects.toString(resolveNodeDisplayName(node.getNodeName(), fallback), "").trim();
        }

        private MetricDependencyResolver.Resolution resolve(SkillFlowNode node) {
            String defaults;
            if (node.getScriptId() != null && !node.getScriptId().isBlank()) {
                var script = scripts.get(node.getScriptId().trim());
                defaults = script == null ? null : script.getDefaultMetricIds();
            } else {
                var skill = skills.get(node.getSkillId());
                defaults = skill == null ? null : skill.getDefaultMetricIds();
            }
            return MetricDependencyResolver.resolve(false, List.of(), MetricDependencyIds.parse(defaults));
        }
    }

    /** 相同脚本或技能被多个节点引用时，只加载一次默认指标配置。 */
    private NodeDependencies loadNodeDependencies(List<SkillFlowNode> definitionNodes) {
        List<Long> skillIds = definitionNodes.stream().map(SkillFlowNode::getSkillId)
            .filter(Objects::nonNull).distinct().toList();
        Map<Long, Skill> skillsById = new LinkedHashMap<>();
        if (!skillIds.isEmpty()) {
            for (Skill skill : skillMapper.selectByIds(skillIds)) skillsById.put(skill.getId(), skill);
        }
        List<String> scriptIds = definitionNodes.stream().map(SkillFlowNode::getScriptId)
            .filter(Objects::nonNull).filter(id -> !id.isBlank()).map(String::trim).distinct().toList();
        Map<String, ScriptRegistryEntry> scriptsById = new LinkedHashMap<>();
        if (!scriptIds.isEmpty()) {
            for (ScriptRegistryEntry script : scriptRegistryMapper.selectByScriptIds(scriptIds)) {
                scriptsById.put(script.getScriptId(), script);
            }
        }
        return new NodeDependencies(skillsById, scriptsById);
    }

    private String resolveNotifyScheduleRules(SkillFlowDefinitionRequest request, String existing) {
        String rules = request.notifyScheduleRules() == null ? existing : request.notifyScheduleRules();
        if (rules == null || rules.isBlank()) return null;
        JsonNode days;
        try {
            days = objectMapper.readTree(rules);
            // 历史执行规则也可能以星期为键保存，首次回填后继续兼容。
            if (rules.length() > 256 || (!days.isArray() && !days.isObject())) {
                throw new IllegalStateException("FlowValidationFailed: 自动邮件通知规则格式不正确");
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("FlowValidationFailed: 自动邮件通知规则格式不正确", e);
        }
        if (days.isEmpty()) return null;
        Set<String> selectedDays = new HashSet<>();
        if (days.isObject()) {
            days.fields().forEachRemaining(field -> {
                if (field.getValue().isArray()) selectedDays.add(field.getKey());
            });
        } else {
            for (JsonNode day : days) {
                if (day.isTextual()) selectedDays.add(day.textValue());
            }
        }
        int validDays = 0;
        for (DayOfWeek day : DayOfWeek.values()) {
            String key = day.name().substring(0, 3);
            if (!selectedDays.contains(key)) continue;
            validDays++;
            if (!SkillJobService.runsOn(request.scheduleRules(), day)) {
                throw new IllegalStateException("FlowValidationFailed: 自动邮件通知规则只能选择自动触发规则内的日期");
            }
        }
        if (validDays != days.size()) throw new IllegalStateException("FlowValidationFailed: 自动邮件通知规则格式不正确");
        return rules;
    }

    private SkillFlow toFlow(SkillFlowDefinitionRequest request, String createdBy, String existingCode) {
        String code = trim(existingCode).isEmpty() ? "flow-" + UUID.randomUUID() : existingCode;
        // 更新时允许省略类型编号；创建时须提前指定已配置的类型。
        return SkillFlow.builder()
            .teamReportJson(teamReports == null ? null : teamReports.header(request.teamReport()))
            .typeId(request.typeId() == null ? 1L : request.typeId())
            .code(code)
            .name(trim(request.name()))
            .description(request.description())
            .taskQuestion(trim(request.taskQuestion()))
            .summaryQuestionTemplate(request.summaryQuestionTemplate())
            .reportOutline(serializeOutline(request.reportOutline()))
            .scheduleRules(request.scheduleRules())
            .autoTriggerEnabled(Boolean.TRUE.equals(request.autoTriggerEnabled()))
            .enabled(Boolean.TRUE.equals(request.enabled()))
            .maxParallelism(SkillFlowProperties.WORKER_COUNT)
            .notifyEnabled(request.notifyEnabled() == null || request.notifyEnabled())
            .notifyContactName(request.notifyContactName())
            .notifyContactPhone(request.notifyContactPhone())
            .notifyBodyTemplate(request.notifyBodyTemplate())
            .createdBy(createdBy)
            .build();
    }

    /** 大纲序列化:未配置(空 items)存 null;序列化失败或超长(20000 字符)按配置错误抛出。 */
    private String serializeOutline(SkillFlowDefinitionRequest.ReportOutline outline) {
        if (outline == null || outline.items().isEmpty()) return null;
        try {
            String jsonText = objectMapper.writeValueAsString(outline);
            if (jsonText.length() > 20000) {
                throw new IllegalStateException("FlowOutlineInvalid: 报告大纲 JSON 超长(上限 20000 字符)");
            }
            return jsonText;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("FlowOutlineInvalid: 报告大纲序列化失败", e);
        }
    }

    /** 解析库里的大纲 JSON;为空或解析失败(老数据/坏数据)返回 null,视为未配置。 */
    private SkillFlowDefinitionRequest.ReportOutline parseStoredOutline(SkillFlow flow) {
        String stored = flow.getReportOutline();
        if (stored == null || stored.isBlank()) return null;
        try {
            return objectMapper.readValue(stored, SkillFlowDefinitionRequest.ReportOutline.class);
        } catch (Exception e) {
            log.warn(
                "[Flow] parse report outline failed, fallback to legacy report: flowId={}, reason={}",
                flow.getId(),
                e.getMessage()
            );
            return null;
        }
    }

    /** DTO 返回的大纲:解析为通用对象(Map/List),空或解析失败返回 null。 */
    private Object parseOutlineObject(SkillFlow flow) {
        String stored = flow.getReportOutline();
        if (stored == null || stored.isBlank()) return null;
        try {
            return objectMapper.readValue(stored, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    static String resolveNodeDisplayName(String nodeName, String skillName) {
        return nodeName == null || nodeName.trim().isEmpty() ? skillName : nodeName.trim();
    }

    private SkillFlowDefinitionRequest withBackendDefaults(SkillFlowDefinitionRequest request) {
        return request;
    }

    /** Read access requires a user and an existing flow, regardless of its creator. */
    private SkillFlow requireReadable(Long id, String userId) {
        requireUser(userId);
        SkillFlow flow = flowMapper.selectFlowById(id);
        if (flow == null) throw new IllegalStateException("FlowNotFound: flow does not exist");
        return flow;
    }

    /** 写操作允许创建人或被授权的可执行人。 */
    private SkillFlow requireOwner(Long id, String userId) {
        SkillFlow flow = requireReadable(id, userId);
        if (
            !adminRoleService.isAdminUserId(userId) &&
            !userId.equals(flow.getCreatedBy()) &&
            !flowMapper.selectExecutorIdsByFlowId(id).contains(userId)
        ) {
            throw new IllegalStateException(
                "FlowAccessDenied: only the owner or an authorized executor may modify this flow"
            );
        }
        return flow;
    }

    private void requireUser(String userId) {
        if (userId == null || userId.isBlank()) throw new IllegalStateException(
            "FlowAccessDenied: user id is required"
        );
    }

    private String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private List<SkillFlowNode> definitionNodes(SkillFlow flow) {
        return flow.getTeamReportJson() == null
            ? flowMapper.selectNodesByFlowId(flow.getId())
            : flowMapper.selectObjectNodesByFlowId(flow.getId());
    }
}
