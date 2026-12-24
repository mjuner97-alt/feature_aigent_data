package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.v2.config.SkillStorageProperties;
import com.agentscopea2a.v2.skillManager.entity.*;
import com.agentscopea2a.v2.skillManager.mapper.SkillDependencyMetricMapper;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import com.agentscopea2a.v2.skillManager.report.HtmlReportRenderer;
import com.agentscopea2a.v2.skillManager.report.ReportSourceValidator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

/**
 * Skill Flow 执行记录查询服务(读侧):
 * 列表/详情/节点明细/指标就绪情况/通知记录/HTML 报告下载。
 * 执行记录查看不限制创建人(报告链接可被邮件直接打开);变更操作经 {@link #requireOwner} 限制为触发人本人。
 */
@Service
public class FlowQueryService {

    private final SkillFlowMapper mapper;
    private final SkillDependencyMetricMapper metrics;
    private final ObjectMapper json;
    private final FlowSummaryPromptRenderer promptRenderer;
    private final HtmlReportRenderer reportRenderer;
    private final FlowCompletionService completionService;
    private final FlowTemplateEngine templates = new FlowTemplateEngine();
    /** 报告根目录(${skill.job.base-dir}),用于报告文件定位与越权防护。 */
    private final Path reportRoot;

    public FlowQueryService(
        SkillFlowMapper mapper,
        SkillDependencyMetricMapper metrics,
        ObjectMapper json,
        SkillStorageProperties storage,
        FlowSummaryPromptRenderer promptRenderer,
        HtmlReportRenderer reportRenderer,
        FlowCompletionService completionService
    ) {
        this.mapper = mapper;
        this.metrics = metrics;
        this.json = json;
        this.promptRenderer = promptRenderer;
        this.reportRenderer = reportRenderer;
        this.completionService = completionService;
        this.reportRoot = Paths.get(storage.getJobReportDir()).normalize().toAbsolutePath();
    }

    /** 执行列表(仅本人触发),status/createdBy 可选过滤。 */
    public PageDto list(String status, String createdBy, String userId, boolean all, int page, int pageSize) {
        return list(status, createdBy, userId, all, page, pageSize, null);
    }

    public PageDto list(
        String status,
        String createdBy,
        String userId,
        boolean all,
        int page,
        int pageSize,
        String source
    ) {
        return list(status, createdBy, null, userId, all, page, pageSize, source);
    }

    public PageDto list(
        String status,
        String createdBy,
        String keyword,
        String userId,
        boolean all,
        int page,
        int pageSize,
        String source
    ) {
        return list(status, createdBy, keyword, userId, all, page, pageSize, source, null);
    }

    public PageDto list(
        String status,
        String createdBy,
        String keyword,
        String userId,
        boolean all,
        int page,
        int pageSize,
        String source,
        String triggerType
    ) {
        return list(status, createdBy, keyword, userId, all, page, pageSize, source, triggerType, null);
    }

    public PageDto list(
        String status,
        String createdBy,
        String keyword,
        String userId,
        boolean all,
        int page,
        int pageSize,
        String source,
        String triggerType,
        Long typeId
    ) {
        if (typeId != null && source == null) source = "long-task";
        if (triggerType != null && triggerType.isBlank()) triggerType = null;
        if (
            triggerType != null && !java.util.Set.of("MANUAL", "AUTO_METRIC", "CHAT").contains(triggerType)
        ) throw new IllegalArgumentException("Invalid execution trigger type");
        if (triggerType != null && source == null) source = "long-task";
        if (
            source != null && !java.util.Set.of("long-task", "report-template").contains(source)
        ) throw new IllegalArgumentException("Invalid execution source");
        int safePage = Math.max(1, page),
            safeSize = Math.min(100, Math.max(1, pageSize));
        String scopedUser = all ? null : userId;
        boolean groupedLongTask = "long-task".equals(source);
        List<ExecutionListDto> items = (
            groupedLongTask
                ? mapper.selectExecutionGroupsBySource(
                      status,
                      createdBy,
                      keyword,
                      scopedUser,
                      (safePage - 1) * safeSize,
                      safeSize,
                      triggerType,
                      typeId
                  )
                : source == null
                ? mapper.selectExecutions(status, createdBy, keyword, scopedUser, (safePage - 1) * safeSize, safeSize)
                : mapper.selectExecutionsBySource(
                      status,
                      createdBy,
                      keyword,
                      scopedUser,
                      (safePage - 1) * safeSize,
                      safeSize,
                      source,
                      triggerType,
                      typeId
                  )
        )
            .stream()
            .map(this::listDto)
            .toList();
        long total =
            groupedLongTask
                ? mapper.countExecutionGroupsBySource(status, createdBy, keyword, scopedUser, triggerType, typeId)
                : source == null
                ? mapper.countExecutions(status, createdBy, keyword, scopedUser)
                : mapper.countExecutionsBySource(status, createdBy, keyword, scopedUser, source, triggerType, typeId);
        return new PageDto(items, safePage, safeSize, total);
    }

    /** 读取一次团队报告批次下的全部子执行，供批次详情内选择和发送。 */
    public List<ExecutionListDto> batch(Long flowId, String batchId, String userId) {
        if (flowId == null || batchId == null || batchId.isBlank()) {
            throw new IllegalArgumentException("ExecutionBatchRequired");
        }
        List<SkillFlowExecution> rows = mapper.selectObjectBatchList(flowId, batchId);
        if (rows.isEmpty()) throw new IllegalStateException("ExecutionBatchNotFound");
        return rows.stream().map(this::batchListDto).toList();
    }

    /** 执行详情。 */
    public ExecutionDto get(Long id, String userId) {
        SkillFlowExecution execution = readable(id);
        List<SkillFlowNodeExecution> nodes = mapper.selectNodeExecutions(id);
        // 按 ID 读取不含列表 SQL 的聚合字段；详情需从执行快照计算相同口径的进度。
        int total = nodes.size();
        if (nodes.isEmpty() && execution.getFlowId() != null) {
            total = mapper.selectNodesByFlowId(execution.getFlowId()).size();
        }
        execution.setTotalNodeCount(total);
        execution.setCompletedNodeCount(
            (int) nodes
                .stream()
                .filter(node -> node.getStatus() != null && node.getStatus().terminal())
                .count()
        );
        return dto(execution);
    }

    /** 节点执行明细(含每次尝试的 audit 记录)。 */
    public List<NodeDto> nodes(Long id, String userId) {
        SkillFlowExecution execution = readable(id);
        return mapper
            .selectNodeExecutions(id)
            .stream()
            .map(n ->
                new NodeDto(
                    n.getId(),
                    n.getNodeKey(),
                    displayName(n),
                    n.getSkillName(),
                    n.getQuestionTemplateSnapshot(),
                    renderedQuestion(execution, n),
                    Boolean.TRUE.equals(n.getRequired()),
                    n.getStatus().name(),
                    n.getAttemptCount(),
                    n.getMaxAttempts(),
                    n.getErrorCode(),
                    n.getErrorMessage(),
                    hasResult(n),
                    n.getStartedAt(),
                    n.getCompletedAt(),
                    mapper.selectAttempts(n.getId())
                )
            )
            .toList();
    }

    /** 按需将单个成功节点的结果渲染为 HTML，不生成或保存节点报告文件。 */
    public String nodeReport(Long executionId, Long nodeId, String userId) {
        SkillFlowExecution execution = readable(executionId);
        SkillFlowNodeExecution node = mapper.selectNodeExecution(nodeId);
        if (node == null || !Objects.equals(node.getFlowExecutionId(), executionId)) {
            throw new IllegalStateException("FlowNodeReportNotFound: " + nodeId);
        }
        String content = resultText(node);
        if (node.getStatus() != FlowNodeExecutionStatus.SUCCESS || content == null) {
            throw new IllegalStateException("FlowNodeReportNotFound: " + nodeId);
        }
        String title = FlowReportNaming.baseTitle(execution) + " - " + displayName(node);
        return reportRenderer.render(content, title);
    }

    /** 该次执行依赖的指标就绪情况:哪些指标就绪/未就绪、分别影响哪些节点。 */
    public List<MetricDto> readiness(Long id, String userId) {
        SkillFlowExecution e = readable(id);
        // 指标 -> 受影响节点列表
        Map<Long, List<String>> affected = new LinkedHashMap<>();
        for (SkillFlowNode node : mapper.selectNodesByFlowId(e.getFlowId())) {
            for (Long metricId : mapper.selectMetricIdsByNodeId(node.getId())) {
                affected.computeIfAbsent(metricId, k -> new ArrayList<>()).add(node.getNodeKey());
            }
        }
        return affected
            .entrySet()
            .stream()
            .map(entry -> {
                SkillDependencyMetric metric = metrics.selectById(entry.getKey());
                SkillMetricReadiness ready = mapper.selectMetricReadiness(entry.getKey(), e.getDataDate());
                return new MetricDto(
                    entry.getKey(),
                    metric == null ? null : metric.getCode(),
                    metric == null ? null : metric.getName(),
                    ready == null ? "NOT_READY" : ready.getStatus().name(),
                    ready == null ? null : ready.getReadyAt(),
                    entry.getValue()
                );
            })
            .toList();
    }

    /** 该次执行的通知发送记录。 */
    public List<SkillFlowNotification> notifications(Long id, String userId) {
        readable(id);
        return mapper.selectNotifications(id);
    }

    /** 报告内容与下载文件名(文件名随流程名称,供 Content-Disposition 使用)。 */
    public record ReportDownload(Resource resource, String downloadName) {}

    /** 读取 HTML 报告；不限制下载人（报告链接可被邮件直接打开）；终态执行的文件丢失时，使用已落库的节点结果即时重建。 */
    public synchronized ReportDownload report(Long id, String userId) {
        SkillFlowExecution e = readable(id);
        requireReportContent(e);
        Path report = resolveReportPath(e);
        if (report == null || !Files.isRegularFile(report)) {
            if (!e.getStatus().terminal()) {
                throw new IllegalStateException("FlowReportNotFound: " + id);
            }
            FlowCompletionService.Summary summary = completionService.summarize(
                e,
                mapper.selectNodeExecutions(e.getId())
            );
            e.setSummaryJson(summary.summaryJson());
            e.setReportPath(summary.reportPath());
            mapper.updateExecution(e);
            report = resolveReportPath(e);
        }
        if (report == null || !Files.isRegularFile(report)) {
            throw new IllegalStateException("FlowReportNotFound: " + id);
        }
        return new ReportDownload(new FileSystemResource(report), downloadName(e));
    }

    /** 历史报告和新生成的报告共用过滤规则，空结果不进入通用文件补建分支。 */
    private void requireReportContent(SkillFlowExecution execution) {
        var partial = completionService.preparePartialReport(execution);
        if (partial != null && !partial.available()) throw new IllegalStateException("暂无可预览的报告内容");
    }

    public String readFlowReportSource(Long id, String userId) {
        SkillFlowExecution e = requireOwner(id, userId);
        requireReportContent(e);
        Path report = resolveReportPath(e);
        if (report == null || !Files.isRegularFile(report)) throw new IllegalStateException(
            "FlowReportNotFound: " + id
        );
        try {
            return Files.readString(report, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("ReportReadFailed: 无法读取报告内容", ex);
        }
    }

    public String updateFlowReportSource(Long id, String userId, String html) {
        SkillFlowExecution e = requireOwner(id, userId);
        ReportSourceValidator.validate(html);
        Path report = resolveReportPath(e);
        if (report == null || !Files.isRegularFile(report)) throw new IllegalStateException(
            "FlowReportNotFound: " + id
        );
        Path tmp = null;
        try {
            tmp = Files.createTempFile(report.getParent(), report.getFileName().toString() + ".", ".edit.tmp");
            Files.writeString(tmp, html, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, report, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(tmp, report, StandardCopyOption.REPLACE_EXISTING);
            }
            return Files.readString(report, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("ReportWriteFailed: 无法保存报告", ex);
        } finally {
            if (tmp != null) try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {}
        }
    }

    /** 下载文件名: {流程名称}-flow-report.html; 剔除文件系统非法字符并限长,避免超长响应头。 */
    private static String downloadName(SkillFlowExecution e) {
        String safe = Objects.toString(FlowReportNaming.baseTitle(e), "")
            .replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "")
            .trim();
        if (safe.isEmpty()) return FlowReportNaming.datedFileName("flow-report.html", e);
        if (safe.length() > 80) safe = safe.substring(0, 80);
        return FlowReportNaming.datedFileName(safe + "-flow-report.html", e);
    }

    /** 解析报告路径，并强制限制在当前执行用户目录内，防止路径穿越。 */
    private Path resolveReportPath(SkillFlowExecution e) {
        if (e.getReportPath() == null || e.getReportPath().isBlank()) return null;
        Path expectedUserRoot = reportRoot.resolve(e.getTriggerUserId()).normalize();
        Path report = reportRoot.resolve(e.getReportPath()).normalize().toAbsolutePath();
        return report.startsWith(expectedUserRoot) ? report : null;
    }

    /** 取执行记录(仅校验存在性;查看不限制创建人,变更操作另经 requireOwner 校验)。 */
    private SkillFlowExecution readable(Long id) {
        SkillFlowExecution e = mapper.selectFlowExecutionById(id);
        if (e == null) throw new IllegalStateException("FlowExecutionNotFound: " + id);
        return e;
    }

    /** Mutating actions remain restricted to the user who triggered the execution. */
    public SkillFlowExecution requireOwner(Long id, String userId) {
        SkillFlowExecution e = readable(id);
        if (!Objects.equals(userId, e.getTriggerUserId())) throw new IllegalStateException("FlowAccessDenied: " + id);
        return e;
    }

    private ExecutionDto dto(SkillFlowExecution e) {
        return new ExecutionDto(
            e.getId(),
            e.getFlowId(),
            FlowReportNaming.baseTitle(e),
            e.getFlowCode(),
            e.getStatus().name(),
            e.effectiveTriggerType() == null ? null : e.effectiveTriggerType().name(),
            e.getTriggerUserId(),
            e.getOriginalQuestion(),
            e.getDataDate(),
            e.getRequiredMetricCount(),
            e.getReadyMetricCount(),
            e.getTotalNodeCount() == null ? 0 : e.getTotalNodeCount(),
            e.getCompletedNodeCount() == null ? 0 : e.getCompletedNodeCount(),
            e.getSummaryQuestionTemplateSnapshot(),
            null,
            readJson(e.getSummaryJson()),
            e.getReportPath(),
            e.getCreatedAt(),
            e.getStartedAt(),
            e.getCompletedAt(),
            e.getActiveDurationSeconds(),
            e.getTypeId(),
            e.getBatchId(),
            FlowReportNaming.value(e, "report_type"),
            FlowReportNaming.value(e, "dev_dept"),
            FlowReportNaming.value(e, "stat_group"),
            e.getBatchId() == null ? null : e.getFlowName(),
            FlowCompletionService.canRerunUnsentAutomaticExecution(e, mapper)
        );
    }

    private ExecutionListDto listDto(SkillFlowExecution e) {
        return new ExecutionListDto(
            e.getId(),
            e.getFlowId(),
            e.getBatchId() != null && "团队报告".equals(FlowReportNaming.value(e, "report_type"))
                ? e.getFlowName()
                : FlowReportNaming.baseTitle(e),
            e.getFlowCode(),
            e.getStatus().name(),
            e.effectiveTriggerType() == null ? null : e.effectiveTriggerType().name(),
            e.getTriggerUserId(),
            e.getDataDate(),
            e.getRequiredMetricCount(),
            e.getReadyMetricCount(),
            e.getTotalNodeCount() == null ? 0 : e.getTotalNodeCount(),
            e.getCompletedNodeCount() == null ? 0 : e.getCompletedNodeCount(),
            e.getReportPath(),
            e.getCreatedAt(),
            e.getStartedAt(),
            e.getCompletedAt(),
            e.getActiveDurationSeconds(),
            e.getTypeId(),
            e.getBatchId(),
            FlowReportNaming.value(e, "report_type"),
            FlowReportNaming.value(e, "dev_dept"),
            FlowReportNaming.value(e, "stat_group"),
            e.getBatchId() == null ? null : e.getFlowName()
        );
    }

    private ExecutionListDto batchListDto(SkillFlowExecution e) {
        return new ExecutionListDto(
            e.getId(),
            e.getFlowId(),
            FlowReportNaming.baseTitle(e),
            e.getFlowCode(),
            e.getStatus().name(),
            e.effectiveTriggerType() == null ? null : e.effectiveTriggerType().name(),
            e.getTriggerUserId(),
            e.getDataDate(),
            e.getRequiredMetricCount(),
            e.getReadyMetricCount(),
            e.getTotalNodeCount() == null ? 0 : e.getTotalNodeCount(),
            e.getCompletedNodeCount() == null ? 0 : e.getCompletedNodeCount(),
            e.getReportPath(),
            e.getCreatedAt(),
            e.getStartedAt(),
            e.getCompletedAt(),
            e.getActiveDurationSeconds(),
            e.getTypeId(),
            e.getBatchId(),
            FlowReportNaming.value(e, "report_type"),
            FlowReportNaming.value(e, "dev_dept"),
            FlowReportNaming.value(e, "stat_group"),
            e.getFlowName()
        );
    }

    /**
     * 实际汇总提问:优先取落库值(汇总阶段渲染持久化);
     * 老数据没有落库值时,终态执行按节点结果现场重渲染一次,变量缺失等渲染失败返回 null。
     */
    private String renderedSummaryQuestion(SkillFlowExecution execution, List<SkillFlowNodeExecution> nodes) {
        if (execution.getRenderedSummaryQuestion() != null) return execution.getRenderedSummaryQuestion();
        if (!execution.getStatus().terminal()) return null; // 未到汇总阶段,尚无实际提问
        try {
            return promptRenderer.render(execution, nodes);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 节点实际提问:优先取落库值(尝试完成时持久化);
     * 历史数据/尚未执行的节点没有落库值时,按快照模板现场渲染(与执行时格式一致),渲染失败返回 null。
     */
    private String renderedQuestion(SkillFlowExecution execution, SkillFlowNodeExecution node) {
        if (node.getRenderedQuestion() != null) return node.getRenderedQuestion();
        try {
            String rendered = templates.render(
                node.getQuestionTemplateSnapshot(),
                new FlowTemplateEngine.Context(
                    FlowTemplateEngine.withPublic(
                        execution,
                        Map.of(
                            "server_date",
                            execution.getDataDate().toString(),
                            "original_question",
                            Objects.toString(execution.getOriginalQuestion(), ""),
                            "flow_name",
                            execution.getFlowName(),
                            "skill_name",
                            Objects.toString(node.getSkillName(), "")
                        )
                    )
                )
            );
            return FlowCoordinator.buildPrompt(node, rendered);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Object readJson(String value) {
        if (value == null) return null;
        try {
            return json.readValue(value, new TypeReference<>() {});
        } catch (Exception ignored) {
            return value;
        }
    }

    private boolean hasResult(SkillFlowNodeExecution node) {
        return node.getStatus() == FlowNodeExecutionStatus.SUCCESS && resultText(node) != null;
    }

    private String resultText(SkillFlowNodeExecution node) {
        if (node.getResultJson() == null || node.getResultJson().isBlank()) return null;
        try {
            var text = json.readTree(node.getResultJson()).get("text");
            return text != null && text.isTextual() && !text.textValue().isBlank() ? text.textValue() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String displayName(SkillFlowNodeExecution node) {
        if (node.getNodeName() != null && !node.getNodeName().isBlank()) return node.getNodeName();
        if (node.getScriptId() != null && !node.getScriptId().isBlank()) return node.getScriptId();
        return node.getSkillName();
    }

    /** 执行记录列表/详情返回体。activeDurationSeconds 为所有尝试审计耗时之和(秒),无尝试记录时为 null。 */
    public record ExecutionDto(
        Long id,
        Long flowId,
        String flowName,
        String flowCode,
        String status,
        String triggerType,
        String triggerUserId,
        String originalQuestion,
        LocalDate dataDate,
        Integer requiredMetricCount,
        Integer readyMetricCount,
        Integer totalNodeCount,
        Integer completedNodeCount,
        String summaryQuestionTemplateSnapshot,
        String renderedSummaryQuestion,
        Object summaryJson,
        String reportPath,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime completedAt,
        Long activeDurationSeconds,
        Long typeId,
        String batchId,
        String reportType,
        String departmentName,
        String teamName,
        String sourceFlowName,
        boolean canRerunUnsent
    ) {
        public ExecutionDto(
            Long id,
            Long flowId,
            String flowName,
            String flowCode,
            String status,
            String triggerType,
            String triggerUserId,
            String originalQuestion,
            LocalDate dataDate,
            Integer requiredMetricCount,
            Integer readyMetricCount,
            Integer totalNodeCount,
            Integer completedNodeCount,
            String summaryQuestionTemplateSnapshot,
            String renderedSummaryQuestion,
            Object summaryJson,
            String reportPath,
            LocalDateTime createdAt,
            LocalDateTime startedAt,
            LocalDateTime completedAt,
            Long activeDurationSeconds
        ) {
            this(
                id,
                flowId,
                flowName,
                flowCode,
                status,
                triggerType,
                triggerUserId,
                originalQuestion,
                dataDate,
                requiredMetricCount,
                readyMetricCount,
                totalNodeCount,
                completedNodeCount,
                summaryQuestionTemplateSnapshot,
                renderedSummaryQuestion,
                summaryJson,
                reportPath,
                createdAt,
                startedAt,
                completedAt,
                activeDurationSeconds,
                null,
                null,
                null,
                null,
                null,
                null,
                false
            );
        }
    }

    public record ExecutionListDto(
        Long id,
        Long flowId,
        String flowName,
        String flowCode,
        String status,
        String triggerType,
        String triggerUserId,
        LocalDate dataDate,
        Integer requiredMetricCount,
        Integer readyMetricCount,
        Integer totalNodeCount,
        Integer completedNodeCount,
        String reportPath,
        LocalDateTime createdAt,
        LocalDateTime startedAt,
        LocalDateTime completedAt,
        Long activeDurationSeconds,
        Long typeId,
        String batchId,
        String reportType,
        String departmentName,
        String teamName,
        String sourceFlowName
    ) {
        public ExecutionListDto(
            Long id,
            Long flowId,
            String flowName,
            String flowCode,
            String status,
            String triggerType,
            String triggerUserId,
            LocalDate dataDate,
            Integer requiredMetricCount,
            Integer readyMetricCount,
            Integer totalNodeCount,
            Integer completedNodeCount,
            String reportPath,
            LocalDateTime createdAt,
            LocalDateTime startedAt,
            LocalDateTime completedAt,
            Long activeDurationSeconds
        ) {
            this(
                id,
                flowId,
                flowName,
                flowCode,
                status,
                triggerType,
                triggerUserId,
                dataDate,
                requiredMetricCount,
                readyMetricCount,
                totalNodeCount,
                completedNodeCount,
                reportPath,
                createdAt,
                startedAt,
                completedAt,
                activeDurationSeconds,
                null,
                null,
                null,
                null,
                null,
                null
            );
        }
    }

    public record PageDto(List<ExecutionListDto> items, int page, int pageSize, long total) {}

    /** 节点执行明细返回体(attempts 为每次尝试的审计记录;节点全并行,无依赖)。 */
    public record NodeDto(
        Long id,
        String nodeKey,
        String nodeName,
        String skillName,
        String questionTemplateSnapshot,
        String renderedQuestion,
        boolean required,
        String status,
        Integer attemptCount,
        Integer maxAttempts,
        String errorCode,
        String errorMessage,
        boolean hasResult,
        LocalDateTime startedAt,
        LocalDateTime completedAt,
        List<SkillFlowNodeAttempt> attempts
    ) {}

    /** 指标就绪返回体:affectedSkills 为依赖该指标的节点 key 列表。 */
    public record MetricDto(
        Long metricId,
        String metricCode,
        String metricName,
        String status,
        LocalDateTime readyAt,
        List<String> affectedSkills
    ) {}
}
