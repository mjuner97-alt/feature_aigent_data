package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.entity.ScriptRegistryEntry;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.config.SkillStorageProperties;
import com.agentscopea2a.v2.config.AiChatRuntimeConfigKeys;
import com.agentscopea2a.mapper.gauss.AiChatRuntimeConfigMapper;
import com.agentscopea2a.entity.AiChatRuntimeConfig;
import com.agentscopea2a.v2.skillManager.alert.DependencyMetricAlertRenderer;
import com.agentscopea2a.v2.runner.HarnessA2aRunnerV2;
import com.agentscopea2a.v2.skillManager.entity.*;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import com.agentscopea2a.v2.skillManager.notification.FlowNotificationDispatcher;
import com.agentscopea2a.v2.skillManager.notification.NotificationContact;
import com.agentscopea2a.v2.skillManager.mapper.LongTaskConfigMapper;
import com.agentscopea2a.v2.skillManager.notification.NotificationPayload;
import com.agentscopea2a.v2.skillManager.notification.NotificationReceivers;
import com.agentscopea2a.v2.skillManager.notification.NotificationSender;
import com.agentscopea2a.v2.skillManager.notification.NotifyBodyTemplate;
import com.agentscopea2a.v2.skillManager.report.FlowReportStorage;
import com.agentscopea2a.v2.skillManager.report.HtmlReportRenderer;
import com.agentscopea2a.v2.skillManager.report.LongTaskReportRenderer;
import com.agentscopea2a.v2.skillManager.report.LongTaskReportRenderer.ReportPart;
import com.agentscopea2a.v2.skillManager.report.ReportOutlineComposer;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Skill Flow 收尾服务:流程全部节点到达终态后做两件事——
 * <ol>
 *   <li>{@link #summarize}:用汇总模板把各节点结果交给 AI 生成总结,渲染成自包含 HTML 报告落盘;</li>
 *   <li>{@link #sendInitial} / {@link #resend}:给本次执行的通知对象发完成通知。</li>
 * </ol>
 */
@Service
public class FlowCompletionService {

    /** 是否在未配置自定义大纲的兼容报告中显示节点名称；当前产品要求隐藏。 */
    private static final boolean SHOW_NODE_NAMES_IN_LEGACY_REPORT = false;
    private static final String FAILURE_NOTIFICATION_HEADING = "<h3>长任务执行失败：";

    private static final Logger log = LoggerFactory.getLogger(FlowCompletionService.class);

    /** 汇总 AI 调用最大尝试次数(首次 + 2 次重试),可重试错误(超时/429/5xx 等)按 2s/4s 退避。 */
    private static final int SUMMARY_MAX_ATTEMPTS = 3;

    private final HarnessA2aRunnerV2 runner;
    private final ObjectMapper json;
    private final LongTaskReportRenderer renderer;
    private final SkillFlowMapper mapper;
    /** 脚本开发人员查询为可选依赖，兼容无脚本注册表的历史测试/部署。 */
    private ScriptRegistryMapper scriptRegistryMapper;
    private FlowNotificationDispatcher notificationDispatcher;
    private AiChatRuntimeConfigMapper runtimeConfigMapper;
    private LongTaskConfigMapper longTaskConfigMapper;

    @Autowired
    public void setLongTaskConfigMapper(LongTaskConfigMapper longTaskConfigMapper) {
        this.longTaskConfigMapper = longTaskConfigMapper;
    }

    @Autowired
    public void setRuntimeConfigMapper(AiChatRuntimeConfigMapper runtimeConfigMapper) {
        this.runtimeConfigMapper = runtimeConfigMapper;
    }

    @Autowired
    private TeamReportService teamReports;

    @Autowired
    public void setNotificationDispatcher(FlowNotificationDispatcher dispatcher) {
        this.notificationDispatcher = dispatcher;
    }

    @Autowired(required = false)
    public void setScriptRegistryMapper(ScriptRegistryMapper scriptRegistryMapper) {
        this.scriptRegistryMapper = scriptRegistryMapper;
    }

    private final MockOrgService orgService;
    private final Clock clock;
    private final FlowSummaryPromptRenderer promptRenderer;
    private final FlowReportStorage reportStorage;
    private final ReportOutlineComposer outlineComposer;

    @Value("${harness.a2a.csv-download.base-url:}")
    private String reportBaseUrl;

    /** 报告根目录(${skill.job.base-dir}),报告以 用户目录/flow-{id}-report.html 存放。 */
    private final Path reportRoot;

    @Autowired
    public FlowCompletionService(
        HarnessA2aRunnerV2 runner,
        ObjectMapper json,
        LongTaskReportRenderer renderer,
        SkillFlowMapper mapper,
        NotificationSender sender,
        MockOrgService orgService,
        @Qualifier("skillFlowClock") Clock skillFlowClock,
        SkillStorageProperties storage,
        FlowSummaryPromptRenderer promptRenderer,
        FlowReportStorage reportStorage,
        ReportOutlineComposer outlineComposer
    ) {
        this.runner = runner;
        this.json = json;
        this.renderer = renderer;
        this.mapper = mapper;
        this.orgService = orgService;
        this.clock = skillFlowClock;
        this.promptRenderer = promptRenderer;
        this.reportStorage = reportStorage;
        this.outlineComposer = outlineComposer;
        this.reportRoot = Paths.get(storage.getJobReportDir()).normalize().toAbsolutePath();
    }

    /** Compatibility constructor for existing unit tests and integrations. */
    public FlowCompletionService(
        HarnessA2aRunnerV2 runner,
        ObjectMapper json,
        HtmlReportRenderer renderer,
        SkillFlowMapper mapper,
        NotificationSender sender,
        MockOrgService orgService,
        Clock skillFlowClock,
        SkillStorageProperties storage,
        FlowSummaryPromptRenderer promptRenderer,
        FlowReportStorage reportStorage
    ) {
        this(
            runner,
            json,
            new LongTaskReportRenderer(renderer),
            mapper,
            sender,
            orgService,
            skillFlowClock,
            storage,
            promptRenderer,
            reportStorage,
            null
        );
    }

    /** 汇总结果:summaryJson 入库,reportPath 为报告文件相对路径。 */
    public record Summary(String summaryJson, String reportPath) {}

    /** 按节点配置顺序拼接结果并生成 HTML 报告，不调用汇总模型。 */
    public Summary summarize(SkillFlowExecution flow, List<SkillFlowNodeExecution> nodes) {
        try {
            List<ReportPart> reportParts = orderedReportParts(flow, nodes);
            flow.setRenderedSummaryQuestion(null);
            mapper.updateExecution(flow);
            List<Map<String, String>> results = nodes
                .stream()
                .map(n ->
                    Map.of(
                        "nodeKey",
                        Objects.toString(n.getNodeKey(), ""),
                        "nodeName",
                        n.getNodeName() == null || n.getNodeName().isBlank()
                            ? Objects.toString(n.getSkillName(), "")
                            : n.getNodeName(),
                        "skillName",
                        Objects.toString(n.getSkillName(), ""),
                        "status",
                        n.getStatus() == null ? "UNKNOWN" : n.getStatus().name(),
                        "result",
                        Objects.toString(n.getResultJson(), "")
                    )
                )
                .toList();
            try {
                String renderedReport = renderer.renderWithoutFullscreen(
                    reportParts,
                    flow.getBatchId() == null
                        ? Objects.toString(flow.getFlowName(), "长任务报告")
                        : FlowReportNaming.datedTitle(flow.getFlowName(), flow)
                );
                String reportPath = reportStorage.write(flow.getTriggerUserId(), flow.getId(), renderedReport);
                log.info("Long task HTML report saved: executionId={}, reportPath={}", flow.getId(), reportPath);
                return new Summary(json.writeValueAsString(Map.of("results", results)), reportPath);
            } catch (FlowReportStorage.ReportStorageException e) {
                // 保留已经成功的节点和汇总数据，由调用方根据触发方式决定执行状态。
                // 节点结果仍保存在 summaryJson，释放空间后可通过“重新生成汇总”补建报告。
                log.error(
                    "Flow report persistence failed: code={}, flowId={}, reason={}",
                    e.code(),
                    flow.getId(),
                    e.getMessage(),
                    e
                );
                Map<String, Object> degraded = new LinkedHashMap<>();
                degraded.put("results", results);
                degraded.put(
                    "reportError",
                    Map.of("code", e.code(), "message", Objects.toString(e.getMessage(), "报告写入失败"))
                );
                return new Summary(json.writeValueAsString(degraded), null);
            }
        } catch (Exception e) {
            throw new IllegalStateException(
                "FlowSummaryFailed: " + Objects.toString(e.getMessage(), e.getClass().getSimpleName()),
                e
            );
        }
    }

    private List<ReportPart> orderedReportParts(SkillFlowExecution execution, List<SkillFlowNodeExecution> nodes) {
        if (
            execution != null &&
            execution.getReportOutlineSnapshot() != null &&
            !execution.getReportOutlineSnapshot().isBlank()
        ) {
            List<ReportPart> composed = outlineComposer.compose(
                execution.getReportOutlineSnapshot(),
                nodes,
                execution.getBatchId() == null ? null : FlowReportNaming.datedTitle(execution.getFlowName(), execution)
            );
            if (composed != null) return composed;
        }
        // Definitions are read lazily so old executions (and old rows without an
        // outline) retain the exact legacy summary behavior.
        if (execution != null && execution.getBatchId() == null && execution.getFlowId() != null) {
            try {
                SkillFlow definition = mapper.selectFlowById(execution.getFlowId());
                if (
                    definition != null &&
                    definition.getReportOutline() != null &&
                    !definition.getReportOutline().isBlank()
                ) {
                    List<ReportPart> composed = outlineComposer.compose(definition.getReportOutline(), nodes);
                    if (composed != null) return composed;
                }
            } catch (RuntimeException ignored) {
                log.warn("Invalid report outline for flow {}, falling back to legacy summary", execution.getFlowId());
            }
        }
        List<ReportPart> report = new ArrayList<>();
        for (int index = 0; index < nodes.size(); index++) {
            SkillFlowNodeExecution node = nodes.get(index);
            if (SHOW_NODE_NAMES_IN_LEGACY_REPORT) {
                String nodeName = node.getNodeName() == null || node.getNodeName().isBlank()
                    ? Objects.toString(node.getSkillName(), node.getNodeKey())
                    : node.getNodeName();
                report.add(ReportPart.heading("## " + chineseNumber(index + 1) + "、" + nodeName));
            }
            String content = extractResultText(node.getResultJson());
            if (!content.isBlank()) report.add(ReportPart.node(content));
        }
        return report;
    }

    /** 序号转中文数字(一、二、…、十、十一、…、九十九),报告标题编号用;超出范围回退阿拉伯数字。 */
    private static String chineseNumber(int number) {
        if (number <= 0 || number >= 100) return String.valueOf(number);
        String[] digits = { "", "一", "二", "三", "四", "五", "六", "七", "八", "九" };
        if (number < 10) return digits[number];
        String tens = number / 10 == 1 ? "十" : digits[number / 10] + "十";
        return tens + digits[number % 10];
    }

    /** 节点结果以 {"text": "..."} 保存，报告只渲染 text，避免把内部 JSON 暴露给用户。 */
    private String extractResultText(String resultJson) {
        if (resultJson == null || resultJson.isBlank()) return "无结果";
        try {
            var root = json.readTree(resultJson);
            var text = root == null ? null : root.get("text");
            return text == null || text.isNull() ? resultJson : text.asText();
        } catch (Exception ignored) {
            return resultJson;
        }
    }

    /**
     * 执行完成后的首次通知:所有触发类型均遵守执行快照中的完成通知开关。
     * CHAT 通知对话触发人, MANUAL 通知点击执行的人, AUTO_METRIC 通知流程创建人
     * （三类场景的接收人均已在 triggerUserId 中快照）。自动执行的成功报告与失败告警使用独立的幂等键，
     * 失败后重跑成功可发送一次正式报告。
     */
    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void sendInitial(SkillFlowExecution execution) {
        if (execution.getStatus() == FlowExecutionStatus.CANCELLED) return;
        if (Boolean.TRUE.equals(execution.getScriptRerun()) || Boolean.FALSE.equals(execution.getNotifyEnabledSnapshot())) return;
        boolean automatic = execution.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC;
        boolean automaticSuccess = automatic && execution.getStatus() == FlowExecutionStatus.SUCCESS;
        if (automaticSuccess) {
            SkillFlowExecution current = mapper.selectFlowExecutionForUpdate(execution.getId());
            if (current == null || current.getStatus() != FlowExecutionStatus.SUCCESS || Boolean.TRUE.equals(current.getScriptRerun())) return;
            if (Boolean.TRUE.equals(current.getSkipAutomaticReportEmail())) return;
            execution = current;
        }
        String key = "flow:" + execution.getId() + (automaticSuccess ? ":INITIAL:SUCCESS" : ":INITIAL");
        if (automatic) {
            List<SkillFlowNotification> history = mapper.selectNotifications(execution.getId());
            if (automaticSuccess) key = successNotificationKey(execution, history, key);
            for (SkillFlowNotification notification : history) {
                if (key.equals(notification.getDeliveryKey())) return;
            }
        }
        send(execution, key);
    }

    private static String successNotificationKey(
        SkillFlowExecution execution,
        List<SkillFlowNotification> history,
        String initialKey
    ) {
        if (execution.getStartedAt() == null) return initialKey;
        for (SkillFlowNotification notification : history) {
            if (initialKey.equals(notification.getDeliveryKey()) &&
                (notification.getStatus() == FlowNotificationStatus.FAILED ||
                    notification.getStatus() == FlowNotificationStatus.SIMULATED) &&
                notification.getCreatedAt() != null && notification.getCreatedAt().isBefore(execution.getStartedAt())) {
                return initialKey + ":" + execution.getStartedAt();
            }
        }
        return initialKey;
    }

    /** 正式报告正在投递或已交给邮件网关时，锁定成功的自动执行。 */
    static boolean canRerunUnsentAutomaticExecution(SkillFlowExecution execution, SkillFlowMapper mapper) {
        return execution.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC &&
            execution.getStatus() == FlowExecutionStatus.SUCCESS &&
            mapper.selectNotifications(execution.getId()).stream().noneMatch(FlowCompletionService::locksReportRerun);
    }

    private static boolean locksReportRerun(SkillFlowNotification notification) {
        var status = notification.getStatus();
        if (status != FlowNotificationStatus.PENDING && status != FlowNotificationStatus.SENDING &&
            status != FlowNotificationStatus.ACCEPTED && status != FlowNotificationStatus.SENT) return false;
        String content = notification.getRequestJson();
        // 旧首告和手动补发共用键格式，按失败告警正文识别历史记录。
        return content == null || !content.contains(FAILURE_NOTIFICATION_HEADING);
    }

    /** 手动重发通知:仅终态(且非取消)的执行可用。 */
    public void resend(SkillFlowExecution execution) {
        resend(execution, null);
    }

    public void resend(SkillFlowExecution execution, List<String> confirmedReceivers) {
        resend(execution, confirmedReceivers, null);
    }

    public void resend(
        SkillFlowExecution execution,
        List<String> confirmedReceivers,
        List<String> confirmedCcReceivers
    ) {
        resend(execution, confirmedReceivers, confirmedCcReceivers, null);
    }

    /** Null preserves the execution snapshot; an explicit blank selects the system default. */
    @org.springframework.transaction.annotation.Transactional("gaussCustomerTransactionManager")
    public void resend(
        SkillFlowExecution execution,
        List<String> confirmedReceivers,
        List<String> confirmedCcReceivers,
        String notifyBodyTemplate
    ) {
        if (notifyBodyTemplate != null && notifyBodyTemplate.length() > 2000) {
            throw new IllegalArgumentException("通知邮件正文模板超长（上限 2000 字符）");
        }
        if (execution.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC && execution.getStatus() == FlowExecutionStatus.SUCCESS) {
            SkillFlowExecution current = mapper.selectFlowExecutionForUpdate(execution.getId());
            if (current == null || current.getStatus() != FlowExecutionStatus.SUCCESS) {
                throw new IllegalStateException("执行状态已变化，请刷新后再发送报告");
            }
            execution = current;
        }
        if (!execution.getStatus().terminal() || execution.getStatus() == FlowExecutionStatus.CANCELLED) {
            throw new IllegalStateException("FlowNotificationResendUnavailable: " + execution.getId());
        }
        send(
            execution,
            "flow:" + execution.getId() + ":RESEND:" + UUID.randomUUID(),
            confirmedReceivers,
            confirmedCcReceivers,
            notifyBodyTemplate
        );
    }

    /** 落通知记录 -> 真正发送 -> 回写结果状态;deliveryKey 重复(首次已发过)则直接跳过。 */
    private void send(SkillFlowExecution execution, String key) {
        send(execution, key, null, null, null);
    }

    private void send(
        SkillFlowExecution execution,
        String key,
        List<String> confirmedReceivers,
        List<String> confirmedCcReceivers,
        String notifyBodyTemplate
    ) {
        boolean explicit = confirmedReceivers != null || confirmedCcReceivers != null;
        boolean automaticInitialFailure =
            isFailure(execution) &&
            execution.effectiveTriggerType() == FlowTriggerType.AUTO_METRIC &&
            key.endsWith(":INITIAL");
        // 抄送配置与邮件联系人共用同一份流程定义，避免对同一流程重复查询。
        SkillFlow flow = execution.getFlowId() == null ? null : mapper.selectFlowById(execution.getFlowId());
        List<String> receivers;
        List<String> ccReceivers;
        if (execution.effectiveTriggerType() == FlowTriggerType.MANUAL && key.endsWith(":INITIAL")) {
            // 手动执行只把首次结果交给实际触发人确认，不直接触达配置的业务收件人。
            receivers = filterRecipients(execution, List.of(execution.getTriggerUserId()));
            ccReceivers = List.of();
        } else if (automaticInitialFailure) {
            receivers = receiversFor(execution, true);
            // 按发送时仍有效的任务授权抄送。没有类型配置时也要通知可执行人。
            List<String> cc = new ArrayList<>(defaultFailureCcRecipients(flow));
            if (execution.getFlowId() != null) cc.addAll(mapper.selectExecutorIdsByFlowId(execution.getFlowId()));
            ccReceivers = orgService.filterExistingUserIds(cc);
        } else if (explicit) {
            receivers = filterRecipients(
                execution,
                NotificationReceivers.parse(NotificationReceivers.toCsv(confirmedReceivers))
            );
            if (receivers.isEmpty()) {
                throw new IllegalArgumentException("NotificationRecipientsRequired: 请至少选择一个有效收件人");
            }
            ccReceivers = filterRecipients(
                execution,
                NotificationReceivers.parse(NotificationReceivers.toCsv(confirmedCcReceivers))
            );
        } else {
            receivers = receiversFor(execution, false);
            ccReceivers = inRecipientScope(execution)
                ? filterRecipients(execution, NotificationReceivers.parse(execution.getCcReceiversSnapshot()))
                : List.of();
        }
        ccReceivers = ccReceivers
            .stream()
            .filter(id -> !receivers.contains(id))
            .toList();
        SkillFlowNotification record = SkillFlowNotification.builder()
            .flowExecutionId(execution.getId())
            .deliveryKey(key)
            .status(FlowNotificationStatus.PENDING)
            .recipient(String.join(",", receivers))
            .channel("DEFAULT")
            .build();
        if ((automaticInitialFailure || execution.getBatchId() != null) && receivers.isEmpty()) {
            record.setStatus(FlowNotificationStatus.FAILED);
            record.setErrorMessage(
                automaticInitialFailure
                    ? "通知暂停：没有有效主送人，触发人或失败脚本创建人无法解析或账号无效"
                    : "通知暂停：该执行对象没有有效 TO 收件人，请维护名单后补发"
            );
            mapper.insertNotification(record);
            return;
        }
        String filePath = resolveReportPath(execution);
        log.info(
            "Long task notification requested: executionId={}, recipients={}, reportPath={}",
            execution.getId(),
            receivers,
            execution.getReportPath()
        );
        String contactName = execution.getNotifyContactNameSnapshot();
        String contactPhone = execution.getNotifyContactPhoneSnapshot();
        String creatorId = flow == null ? null : flow.getCreatedBy();
        // 新执行记录为空，历史记录可能保存过创建人 ID；两种情况都必须解析成真实姓名。
        if (
            !NotificationContact.hasCustom(contactName, contactPhone) &&
            (NotificationContact.trimToNull(contactName) == null ||
                (creatorId != null && creatorId.equals(contactName)))
        ) {
            if (creatorId == null) creatorId = execution.getTriggerUserId();
            if (NotificationContact.trimToNull(creatorId) != null) {
                // 只有解析出真实姓名才作为联系人;解析失败保持为空,由发送端走配置表兜底,绝不展示数字 ID。
                String creatorName = orgService.getUserNameMap(List.of(creatorId)).get(creatorId);
                if (NotificationContact.trimToNull(creatorName) != null) {
                    contactName = creatorName;
                }
            }
        }
        List<SkillFlowNodeExecution> failedNodes = isFailure(execution)
            ? mapper.selectNodeExecutions(execution.getId())
            : List.of();
        Map<String, String> scriptOwnerNames = new LinkedHashMap<>();
        if (isFailure(execution) && scriptRegistryMapper != null) {
            List<String> ownerIds = failedNodes
                .stream()
                .filter(n -> n != null && n.getStatus() == FlowNodeExecutionStatus.FAILED)
                .map(SkillFlowNodeExecution::getScriptId)
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .map(id -> scriptRegistryMapper.selectByScriptId(id))
                .filter(Objects::nonNull)
                .map(ScriptRegistryEntry::getCreatedBy)
                .filter(Objects::nonNull)
                .filter(s -> !s.isBlank())
                .distinct()
                .toList();
            Map<String, String> names = orgService.getUserNameMap(ownerIds);
            for (SkillFlowNodeExecution node : failedNodes) {
                if (node == null || node.getScriptId() == null || node.getScriptId().isBlank()) continue;
                ScriptRegistryEntry script = scriptRegistryMapper.selectByScriptId(node.getScriptId().trim());
                if (script == null || script.getCreatedBy() == null || script.getCreatedBy().isBlank()) continue;
                String ownerId = script.getCreatedBy().trim();
                String ownerName = names.get(ownerId);
                scriptOwnerNames.put(
                    node.getScriptId().trim(),
                    ownerName == null || ownerName.isBlank() ? ownerId : ownerName + " (" + ownerId + ")"
                );
            }
        }
        // 失败时可能没有报告文件，直接定位到本次执行的详情抽屉。
        String link = automaticInitialFailure
            ? withReportBaseUrl("/skills/jobs?tab=flow-execution&executionId=" + execution.getId())
            : reportUrl(execution);
        String content = isFailure(execution)
            ? failureNotificationHtml(execution, failedNodes, scriptOwnerNames, automaticInitialFailure ? link : "")
            : notificationHtml(execution, notifyBodyTemplate);
        // 仅自动失败首告在邮件主题中提醒处理，正文和报告名沿用执行快照。
        String subject = FlowReportNaming.notificationTitle(execution);
        if (automaticInitialFailure) subject = "【长任务执行失败，请尽快处理】" + subject;
        notificationDispatcher.enqueue(
            record,
            new NotificationPayload(
                "HTML",
                content,
                filePath,
                reportFileName(execution),
                link,
                execution.getFlowId(),
                subject,
                null,
                null,
                execution.getId(),
                execution.getStatus().name(),
                LocalDateTime.now(clock),
                receivers,
                "FLOW",
                ccReceivers,
                contactName,
                contactPhone,
                isFailure(execution) ? null : execution.getDataDate()
            )
        );
    }

    /** 按长任务类型精确匹配部门/团队报告；不回退到旧的全局抄送名单。 */
    private List<String> defaultFailureCcRecipients(SkillFlow flow) {
        if (runtimeConfigMapper == null || longTaskConfigMapper == null) return List.of();
        if (flow == null || flow.getTypeId() == null) return List.of();
        LongTaskType type = longTaskConfigMapper.selectTypeById(flow.getTypeId());
        if (type == null || type.getName() == null) return List.of();
        String configKey = switch (type.getName().trim()) {
            case "部门报告" -> AiChatRuntimeConfigKeys.LONG_TASK_DEPARTMENT_FAILURE_CC_RECIPIENTS;
            case "团队报告" -> AiChatRuntimeConfigKeys.LONG_TASK_TEAM_FAILURE_CC_RECIPIENTS;
            default -> null;
        };
        if (configKey == null) return List.of();
        AiChatRuntimeConfig config = runtimeConfigMapper.selectByConfigKey(configKey);
        String raw = config == null ? null : config.getConfigValue();
        return DependencyMetricAlertRenderer.parseRecipients(raw);
    }

    /**
     * 解析本次执行的通知收件人:有效 TO 名单为空时才使用触发人兜底;
     * 触发类型在快照配置的范围内(未配置默认仅 AUTO_METRIC)时,使用快照名单
     * 批次报告保留执行快照中已经校验的名单，临时新增人员继续校验。
     */
    private List<String> filterRecipients(SkillFlowExecution execution, List<String> ids) {
        if (execution.getBatchId() != null && teamReports != null) {
            var saved = new ArrayList<>(NotificationReceivers.parse(execution.getNotifyReceiversSnapshot()));
            saved.addAll(NotificationReceivers.parse(execution.getCcReceiversSnapshot()));
            return teamReports.filterReportPeople(ids, saved);
        }
        return orgService.filterExistingUserIds(ids);
    }

    private List<String> receiversFor(SkillFlowExecution execution, boolean autoFailure) {
        // 仅自动触发的首次失败通知使用触发人和失败脚本创建人；
        // 手动发送以及其他触发方式继续使用常规通知配置。
        if (autoFailure) {
            LinkedHashMap<String, Boolean> recipients = new LinkedHashMap<>();
            addRecipient(recipients, execution.getTriggerUserId());
            if (scriptRegistryMapper != null) {
                List<SkillFlowNodeExecution> nodes = mapper.selectNodeExecutions(execution.getId());
                for (SkillFlowNodeExecution node : nodes == null ? List.<SkillFlowNodeExecution>of() : nodes) {
                    if (
                        node.getStatus() != FlowNodeExecutionStatus.FAILED ||
                        node.getScriptId() == null ||
                        node.getScriptId().isBlank()
                    ) continue;
                    ScriptRegistryEntry script = scriptRegistryMapper.selectByScriptId(node.getScriptId().trim());
                    if (script == null || script.getCreatedBy() == null || script.getCreatedBy().isBlank()) {
                        log.warn(
                            "Failed Python node creator could not be resolved: executionId={}, nodeKey={}, scriptId={}",
                            execution.getId(),
                            node.getNodeKey(),
                            node.getScriptId()
                        );
                    } else {
                        addRecipient(recipients, script.getCreatedBy());
                    }
                }
            } else {
                log.warn(
                    "Failed Python node creators cannot be resolved because script registry is unavailable: executionId={}",
                    execution.getId()
                );
            }
            return orgService.filterExistingUserIds(new ArrayList<>(recipients.keySet()));
        }
        List<String> configured = inRecipientScope(execution)
            ? filterRecipients(execution, NotificationReceivers.parse(execution.getNotifyReceiversSnapshot()))
            : List.of();
        return execution.getBatchId() != null
            ? configured
            : NotificationReceivers.withFallback(configured, execution.getTriggerUserId());
    }

    private static void addRecipient(Map<String, Boolean> recipients, String userId) {
        if (userId != null && !userId.isBlank()) recipients.putIfAbsent(userId.trim(), Boolean.TRUE);
    }

    private boolean inRecipientScope(SkillFlowExecution execution) {
        List<String> triggers = NotificationReceivers.parse(execution.getNotifyReceiverTriggersSnapshot());
        FlowTriggerType type = execution.effectiveTriggerType();
        return (
            type == FlowTriggerType.MANUAL ||
            type == FlowTriggerType.CHAT ||
            (triggers.isEmpty()
                ? type == FlowTriggerType.AUTO_METRIC
                : triggers.contains(type == null ? "" : type.name()))
        );
    }

    private static boolean isFailure(SkillFlowExecution execution) {
        return (
            execution.getStatus() == FlowExecutionStatus.FAILED ||
            execution.getStatus() == FlowExecutionStatus.PARTIAL_SUCCESS
        );
    }

    /** Failure mail deliberately bypasses the configurable success template. */
    static String failureNotificationHtml(
        SkillFlowExecution execution,
        List<SkillFlowNodeExecution> nodes,
        Map<String, String> scriptOwnerNames,
        String drawerUrl
    ) {
        String title = escapeHtml(Objects.toString(FlowReportNaming.baseTitle(execution), "长任务"));
        StringBuilder html = new StringBuilder("<html><body>")
            .append(FAILURE_NOTIFICATION_HEADING)
            .append(title)
            .append("</h3>")
            .append("<p>执行 ID：")
            .append(escapeHtml(Objects.toString(execution.getId(), "")))
            .append("；状态：")
            .append(escapeHtml(Objects.toString(execution.getStatus(), "UNKNOWN")))
            .append("</p>")
            .append("<h4>失败节点与脚本信息</h4>")
            .append("<table border=\"1\" cellpadding=\"6\" cellspacing=\"0\"><thead><tr>")
            .append("<th>失败节点</th><th>脚本 ID</th><th>负责人</th></tr></thead><tbody>");
        for (SkillFlowNodeExecution node : nodes == null ? List.<SkillFlowNodeExecution>of() : nodes) {
            if (node == null || node.getStatus() != FlowNodeExecutionStatus.FAILED) continue;
            String name =
                node.getNodeName() == null || node.getNodeName().isBlank()
                    ? Objects.toString(node.getNodeKey(), "未命名节点")
                    : node.getNodeName();
            String scriptId =
                node.getScriptId() == null || node.getScriptId().isBlank() ? "-" : node.getScriptId().trim();
            html.append("<tr><td>")
                .append(escapeHtml(name))
                .append("</td><td>")
                .append(escapeHtml(scriptId))
                .append("</td><td>")
                .append(escapeHtml(scriptOwnerNames.getOrDefault(scriptId, "-")))
                .append("</td></tr>");
        }
        html.append("</tbody></table>");
        if (!drawerUrl.isBlank()) {
            html.append("<p>报告链接：<a href=\"").append(escapeHtml(drawerUrl))
                .append("\">点击查看本次执行报告</a></p>");
        }
        return html.append("</body></html>").toString();
    }

    /** 解析报告绝对路径,并限制在报告根目录内(防路径穿越)。 */
    private String resolveReportPath(SkillFlowExecution execution) {
        if (execution.getReportPath() == null || execution.getReportPath().isBlank()) return "";
        Path path = reportRoot.resolve(execution.getReportPath()).normalize().toAbsolutePath();
        if (!path.startsWith(reportRoot)) throw new IllegalStateException("invalid report path");
        return path.toString();
    }

    /** 长任务通知正文:优先用执行时快照的正文模板({链接} 占位符替换为报告地址),未配置走默认文案。 */
    private String notificationHtml(SkillFlowExecution execution, String notifyBodyTemplate) {
        String url = reportUrl(execution);
        String title = escapeHtml(Objects.toString(FlowReportNaming.notificationTitle(execution), "长任务报告"));
        String defaultHtml;
        if (url.isBlank()) {
            defaultHtml = "<html><body><h3>" + title + "</h3><p>报告地址暂不可用，请登录系统查看。</p></body></html>";
        } else {
            String escapedUrl = escapeHtml(url);
            String reportLabel = "部门研发管理周报";
            if (execution.getBatchId() != null) {
                String team = FlowReportNaming.value(execution, "stat_group");
                reportLabel =
                    team == null
                        ? Objects.toString(FlowReportNaming.value(execution, "dev_dept"), "本部门") + "的部门报告"
                        : team + "团队报告";
            }
            defaultHtml = new StringBuilder("<html><body><p>各位：</p>")
                .append("<p>\u3000\u3000")
                .append(escapeHtml(reportLabel))
                .append("详见：<a href=\"")
                .append(escapedUrl)
                .append("\">")
                .append(title)
                .append("</a>，请关注。</p></body></html>")
                .toString();
        }
        String linkTitle = Objects.toString(FlowReportNaming.notificationTitle(execution), "长任务报告");
        return NotifyBodyTemplate.renderHtml(
            notifyBodyTemplate == null ? execution.getNotifyBodyTemplateSnapshot() : notifyBodyTemplate,
            linkTitle,
            url,
            defaultHtml
        );
    }

    private static boolean isReportProcess(SkillFlowExecution execution) {
        return execution.getFlowId() == null && execution.getReportProcessId() != null;
    }

    private static String reportNotificationTitle(SkillFlowExecution execution) {
        String name = FlowReportNaming.baseTitle(execution);
        if (name == null || name.isBlank()) name = "未命名报告";
        String status = switch (execution.getStatus()) {
            case SUCCESS -> "生成成功";
            case PARTIAL_SUCCESS -> "部分成功";
            case FAILED -> "执行失败";
            default -> "执行结束";
        };
        return "【流程报告】" + name + " · " + status;
    }

    private String summaryText(SkillFlowExecution execution) {
        String summaryJson = execution.getSummaryJson();
        if (summaryJson == null || summaryJson.isBlank()) {
            return "暂无结果";
        }
        try {
            var root = json.readTree(summaryJson);
            var results = root == null ? null : root.get("results");
            if (results != null && results.isArray()) {
                StringBuilder text = new StringBuilder();
                int index = 1;
                for (var result : results) {
                    String resultText = extractResultText(result.path("result").asText(""));
                    if (resultText == null || resultText.isBlank()) continue;
                    text.append("## ")
                        .append(chineseNumber(index++))
                        .append("、")
                        .append(result.path("nodeName").asText(result.path("skillName").asText("节点结果")))
                        .append("\n\n")
                        .append(resultText)
                        .append("\n\n");
                }
                if (!text.isEmpty()) {
                    return text.toString();
                }
            }
        } catch (Exception e) {
            log.warn(
                "Parse flow summary failed for notification: executionId={}, reason={}",
                execution.getId(),
                e.getMessage()
            );
        }
        return summaryJson;
    }

    private static String reportFileName(SkillFlowExecution execution) {
        return execution.getReportPath() == null
            ? ""
            : FlowReportNaming.datedFileName(Paths.get(execution.getReportPath()).getFileName().toString(), execution);
    }

    /** 报告查看链接:/api/skill-flow-executions/{id}/report,端点不限制下载人,邮件点击可直接打开。 */
    private String reportUrl(SkillFlowExecution execution) {
        if (execution.getId() == null) {
            return "";
        }
        return withReportBaseUrl("/api/skill-flow-executions/notification-link?executionId=" + execution.getId());
    }

    /** 报告预览和执行详情均使用邮件接收人可访问的站点地址。 */
    private String withReportBaseUrl(String path) {
        if (reportBaseUrl == null || reportBaseUrl.isBlank()) {
            return path;
        }
        return reportBaseUrl.endsWith("/")
            ? reportBaseUrl.substring(0, reportBaseUrl.length() - 1) + path
            : reportBaseUrl + path;
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 从 AI 事件流提取回答文本:优先取最终结果,否则拼接增量 delta。 */
    private String extract(List<AgentEvent> events) {
        if (events == null) return "";
        for (AgentEvent e : events) {
            if (e instanceof AgentResultEvent r && r.getResult() != null) {
                String t = r.getResult().getTextContent();
                if (t != null && !t.isBlank()) return t;
            }
        }
        StringBuilder b = new StringBuilder();
        for (AgentEvent e : events) {
            if (e instanceof TextBlockDeltaEvent d && d.getDelta() != null) b.append(d.getDelta());
        }
        return b.toString();
    }
}
