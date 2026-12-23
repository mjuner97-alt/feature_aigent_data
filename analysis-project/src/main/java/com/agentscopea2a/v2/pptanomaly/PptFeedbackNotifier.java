package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.config.datasource.GaussConfig;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptNotificationType;
import com.agentscopea2a.v2.skillManager.notification.NotificationPayload;
import com.agentscopea2a.v2.skillManager.notification.NotificationSender;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.stream.Collectors;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/** 例会材料异步通知服务，按版本及部门汇总通知并通过事务记录去重。 */
@Component
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptFeedbackNotifier {
    private static final String CHINA_ZONE = "Asia/Shanghai";
    private static final ZoneId CHINA = ZoneId.of(CHINA_ZONE);
    private static final DateTimeFormatter FEEDBACK_DEADLINE_FORMAT = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm");
    private static final Logger log = LoggerFactory.getLogger(PptFeedbackNotifier.class);
    /** 与长任务报告一样保存在 workspace 下，由业务模块指定目录。 */
    private static final java.nio.file.Path LOCAL_HTML_DIRECTORY =
            java.nio.file.Path.of("/workspace/ppt-anomaly/notification-html");
    private final PptAnomalyMapper persistence;
    private final NotificationSender sender;
    private final ObjectProvider<PptReportMailFiles> reportMailFiles;
    private final ObjectMapper json;
    private final DeveloperPlPersonInfoMapper people;
    private final TransactionTemplate transaction;
    private final String baseUrl;
    private final AtomicBoolean noticeScanQueued = new AtomicBoolean();
    // 通知一律异步发送：识别接口的事务提交后只排队，不阻塞请求线程。
    private final ExecutorService dispatcher = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ppt-feedback-notifier");
        thread.setDaemon(true);
        return thread;
    });

    /** 装配统一发送器及独立事务模板，初始化通知访问地址。 */
    public PptFeedbackNotifier(PptAnomalyMapper persistence, NotificationSender sender, ObjectMapper json, DeveloperPlPersonInfoMapper people,
                               ObjectProvider<PptReportMailFiles> reportMailFiles,
                               @Qualifier(GaussConfig.TX_NAME) PlatformTransactionManager transactionManager,
                               @Value("${harness.a2a.csv-download.base-url:http://localhost:${server.port:8080}${server.servlet.context-path:}}") String baseUrl) {
        this.persistence = persistence;
        this.sender = sender;
        this.reportMailFiles = reportMailFiles;
        this.json = json;
        this.people = people;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "");
    }

    /** 关闭通知异步执行器，释放应用线程资源。 */
    @PreDestroy
    void shutdown() {
        dispatcher.shutdownNow();
    }

    /** 查询指定版本生效的自动通知总开关。 */
    private boolean automaticNotificationsEnabled(long versionId) {
        return persistence.materialNotificationsEnabled(versionId);
    }

    /** 发送前复查材料类型和部门两层催复开关，以及北京时间提醒时段。 */
    private boolean overdueReminderAllowed(long versionId, String department) {
        var now = LocalDateTime.now(CHINA);
        return persistence.materialOverdueReminderAllowed(versionId, department, now, weekMinute(now));
    }

    /** 在业务事务提交后排队发送指定版本通知，并保留本次请求地址。 */
    void notifyVersionAfterCommit(long versionId) {
        // 在请求线程获取地址快照，异步线程及事务提交回调使用同一地址。
        String notificationBaseUrl = requestBaseUrl();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 在业务事务提交后将通知加入异步队列。 */
                @Override
                public void afterCommit() {
                    queue(versionId, notificationBaseUrl);
                }
            });
            return;
        }
        queue(versionId, notificationBaseUrl);
    }

    /** 控制器在保存事务完成后唤醒；定时扫描保证重启后仍可处理持久化任务。 */
    void queueAssignmentNotices() {
        dispatcher.execute(this::dispatchAssignmentNotices);
    }

    /** 扫描因未发送或上次失败而仍待处理的分析通知。 */
    private void dispatchInitialNotices() {
        try {
            for (long versionId : persistence.pendingInitialNoticeVersions()) {
                dispatch(versionId, baseUrl);
            }
        } catch (RuntimeException e) {
            log.warn("例会材料待反馈通知扫描失败", e);
        }
    }

    /** 由持有版本锁的反馈事务登记已完成部门，提交后再发送。 */
    void enqueueCompletedDepartments(long versionId, List<String> departments) {
        enqueueDepartmentReports(versionId, departments, false);
    }

    /** 删除可能让原责任部门的剩余事项全部完成，或变为无需反馈。 */
    void enqueueAfterDeletion(long versionId, List<String> departments) {
        enqueueDepartmentReports(versionId, departments, true);
    }

    private void enqueueDepartmentReports(long versionId, List<String> departments, boolean includeEmpty) {
        if (departments.isEmpty() || !automaticNotificationsEnabled(versionId)) return;
        var findings = persistence.findingDepartmentStatuses(versionId);
        var emptyDepartments = new java.util.ArrayList<String>();
        boolean queued = false;
        for (String department : new java.util.LinkedHashSet<>(departments)) {
            var items = findings.stream().filter(item -> belongsToDepartment(item.departments(), department)).toList();
            if (items.isEmpty()) {
                if (includeEmpty) emptyDepartments.add(department);
            } else if (items.stream().allMatch(item -> PptFeedbackMailTable.isAnalyzed(item.status()))) {
                queued |= persistence.enqueueCompletionReport(versionId, department, LocalDateTime.now(CHINA)) > 0;
            }
        }
        if (!emptyDepartments.isEmpty()) {
            emptyDepartments.retainAll(persistence.configuredFeedbackDepartments(versionId));
            if (!emptyDepartments.isEmpty()) {
                queued |= persistence.enqueueNoFeedbackNotices(versionId, emptyDepartments) > 0;
            }
        }
        if (queued) queueReportsAfterCommit();
    }

    /** 仅在版本首次发布时为实际涉及且已配置督办人的部门登记邮件。 */
    void enqueueSupervisorReports(long versionId) {
        var departments = new java.util.LinkedHashSet<String>();
        for (var finding : persistence.findingDepartmentStatuses(versionId)) {
            departments.addAll(findingDepartments(finding.departments()));
        }
        boolean queued = false;
        for (var department : departments) {
            var settings = persistence.supervisorReportSettings(versionId, department);
            if (settings != null && !supervisorIds(settings.supervisorIds()).isEmpty()) {
                queued |= persistence.enqueueSupervisorReport(versionId, department) > 0;
            }
        }
        if (queued) queueReportsAfterCommit();
    }

    /** 版本发布时登记该材料类型配置中没有反馈事项的部门。 */
    void enqueueNoFeedbackNotices(long versionId) {
        var configured = persistence.configuredFeedbackDepartments(versionId);
        if (configured.isEmpty()) return;
        var involved = persistence.findingDepartmentStatuses(versionId).stream()
                .flatMap(finding -> findingDepartments(finding.departments()).stream()).collect(Collectors.toSet());
        var departments = configured.stream().filter(department -> !involved.contains(department)).distinct().toList();
        if (!departments.isEmpty() && persistence.enqueueNoFeedbackNotices(versionId, departments) > 0) {
            queueReportsAfterCommit();
        }
    }

    /** 等待业务事务提交后再唤醒报告发送线程。 */
    private void queueReportsAfterCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                dispatcher.execute(PptFeedbackNotifier.this::dispatchReports);
            }
        });
    }

    /** 逐条处理持久化报告队列，单封失败留待重试。 */
    void dispatchReports() {
        List<PptAnomalyMapper.PendingReport> reports;
        try {
            reports = persistence.pendingReports();
        } catch (RuntimeException e) {
            log.warn("例会材料报告通知扫描失败", e);
            return;
        }
        for (var report : reports) {
            try {
                transaction.executeWithoutResult(status -> sendReport(report));
            } catch (RuntimeException e) {
                log.warn("例会材料报告通知发送失败，版本 {}，部门 {}", report.versionId(), report.department(), e);
            }
        }
    }

    /** 取得版本锁并复查队列状态后按报告类型发送。 */
    private void sendReport(PptAnomalyMapper.PendingReport report) {
        if (!"ANALYZED".equals(persistence.lockVersion(report.versionId())) || !persistence.reportPending(report.id())) return;
        switch (report.notificationType()) {
            case SUPERVISOR_REPORT -> sendSupervisorReport(report);
            case COMPLETION_REPORT -> sendCompletionReport(report);
            case NO_FEEDBACK_REQUIRED -> sendNoFeedbackNotice(report);
            default -> throw new IllegalStateException("未知的报告队列类型：" + report.notificationType());
        }
    }

    /** 按报告配置发送零事项邮件。缺少主送名单或原稿时保留任务，避免发送不完整邮件。 */
    private void sendNoFeedbackNotice(PptAnomalyMapper.PendingReport report) {
        long version = report.versionId();
        String department = report.department();
        if (!automaticNotificationsEnabled(version)) return;
        // 发布后可能人工新增事项，发送前在版本锁内确认仍为零事项。
        if (!persistence.configuredFeedbackDepartments(version).contains(department)
                || persistence.findingDepartmentStatuses(version).stream()
                        .anyMatch(finding -> belongsToDepartment(finding.departments(), department))) {
            persistence.cancelReport(report.id());
            return;
        }
        var configured = persistence.reportRecipients(department, version);
        var to = configured == null ? List.<String>of() : configuredRecipients(configured.toJson());
        if (to.isEmpty()) return;
        var cc = configuredRecipients(configured.ccJson()).stream().filter(id -> !to.contains(id)).toList();
        var material = persistence.noticeMaterial(version);
        String subject = initialNoticeSubject(material, department, 0);
        String body = noFeedbackNoticeBody(material, department, persistence.versionNotificationContent(version, department));
        var files = reportMailFiles.getObject().prepare(version, department, Set.of(), null);
        var payload = new NotificationPayload("HTML", body, null, null, null, null, subject,
                null, null, version, "SUCCESS", LocalDateTime.now(CHINA), to, "METRIC", cc);
        sender.sendWithFiles(payload, files, LOCAL_HTML_DIRECTORY);
        persistence.markReportSent(report.id(), subject, body, recipientJson(to), recipientJson(cc), LocalDateTime.now(CHINA));
    }

    /** 生成零事项邮件正文，显示收件部门名称并按已启用字段附上链接。 */
    static String noFeedbackNoticeBody(PptAnomalyMapper.NoticeMaterial material, String department,
                                       PptAnomalyMapper.VersionNotificationContent content) {
        String body = "<p>各位好：</p><p style=\"text-indent:2em;\">本期《"
                + HtmlUtils.htmlEscape(PptAnalysisNaming.materialName(material.fileName()))
                + "》暂不涉及" + HtmlUtils.htmlEscape(department) + "的关注事项。</p>";
        if (content == null) return body;
        var fields = PptNotificationExtras.Fields.fromMask(content.fields());
        return body + new PptNotificationExtras(content.newsUrl(), content.detailUrl(), null)
                .html(new PptNotificationExtras.Fields(false, fields.newsAddress(), fields.detailAddress(), false));
    }

    /** 校验部门事项都已反馈后发送完成报告。 */
    private void sendCompletionReport(PptAnomalyMapper.PendingReport report) {
        long version = report.versionId();
        String department = report.department();
        if (!automaticNotificationsEnabled(version)) return;
        var saved = persistence.reportRecipients(department, report.versionId());
        var to = saved == null ? List.<String>of() : configuredRecipients(saved.toJson());
        var analysis = departmentAnalysis(version, department, true);
        if (analysis.findingCount() == 0 || analysis.pendingCount() > 0 || to.isEmpty()) {
            persistence.cancelReport(report.id());
            return;
        }
        var cc = configuredRecipients(saved.ccJson()).stream().filter(id -> !to.contains(id)).toList();
        var material = persistence.noticeMaterial(version);
        // 在版本锁内复核归档状态，不影响手动通知和其他邮件。
        // 定时扫描可能尚未处理刚到期的批次，发送时同步核对期限。
        if (material.archived() || (material.autoArchiveAt() != null
                && LocalDateTime.now(CHINA).isAfter(material.autoArchiveAt()))) {
            persistence.cancelReport(report.id());
            return;
        }
        String label = material.mailLabel();
        String url = link(version, department, baseUrl);
        String subject = reportSubject(material, department, analysis.findingCount(), analysis.pendingCount());
        if (!automaticNotificationsEnabled(version)) return;
        var reportFiles = reportMailFiles.getObject().prepare(version, department, analysis.findingIds(), null);
        String body = reportBody(version, label, department, url, analysis);
        var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                null, null, version, "SUCCESS", LocalDateTime.now(CHINA), to, "METRIC", cc);
        sender.sendWithFiles(payload, reportFiles, LOCAL_HTML_DIRECTORY);
        var sentAt = LocalDateTime.now(CHINA);
        persistence.markReportSent(report.id(), subject, body, recipientJson(to), recipientJson(cc), sentAt);
    }

    /** 按收件部门生成 Word 和 PPT 附件并发送组织督办通知。 */
    private void sendSupervisorReport(PptAnomalyMapper.PendingReport report) {
        long version = report.versionId();
        String department = report.department();
        var settings = persistence.supervisorReportSettings(version, department);
        var to = settings == null ? List.<String>of() : supervisorIds(settings.supervisorIds());
        if (to.isEmpty()) {
            persistence.cancelReport(report.id());
            return;
        }
        var analysis = departmentAnalysis(version, department, false);
        if (analysis.findingCount() == 0) {
            persistence.cancelReport(report.id());
            return;
        }
        var material = persistence.noticeMaterial(version);
        String label = PptAnalysisNaming.label(material.fileName(), material.versionName(), material.versionNo());
        String subject = "【组织督办】" + label + "分析稿 · " + department;
        String url = link(version, department, baseUrl);
        String body = supervisorReportBody(label, department, analysis.findingCount(), url, settings.feedbackUrl());
        var files = reportMailFiles.getObject().prepare(version, department, analysis.findingIds(), null);
        var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                null, null, version, "SUCCESS", LocalDateTime.now(CHINA), to, "METRIC", List.of());
        sender.sendWithFiles(payload, files, LOCAL_HTML_DIRECTORY);
        persistence.markReportSent(report.id(), subject, body, recipientJson(to), "[]", LocalDateTime.now(CHINA));
    }

    /** 生成督办邮件正文，附上对应版本的分析入口及部门配置的云文档反馈入口。 */
    static String supervisorReportBody(String label, String department, long count, String analysisUrl, String feedbackUrl) {
        return "<p>各位好：</p><p style=\"text-indent:2em;\">" + HtmlUtils.htmlEscape(label)
                + " 已完成材料分解，本次涉及" + HtmlUtils.htmlEscape(department) + "关注事项共 " + count + " 项。</p>"
                + "<p>请<a href=\"" + HtmlUtils.htmlEscape(analysisUrl) + "\">点击链接</a>查看分析结果"
                + cloudFeedbackEnding(feedbackUrl) + "</p>";
    }

    /** 解析已保存的报告收件人认证号。 */
    private List<String> configuredRecipients(String stored) {
        try {
            return PptAnomalyController.recipientIds(json.readValue(stored,
                    new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取报告通知名单", e);
        }
    }

    /** 扫描经办调整事件并发送仍适用的通知。 */
    void dispatchAssignmentNotices() {
        try {
            for (var notice : persistence.pendingAssignmentNotices()) {
                // 单个版本缺少原件或生成分析稿失败时，回滚该事件并继续处理其他通知。
                try {
                    sendAssignmentNotice(notice);
                } catch (RuntimeException e) {
                    log.warn("例会事项分派通知处理失败，事项 {}", notice.findingId(), e);
                }
            }
        } catch (RuntimeException e) {
            log.warn("例会事项分派通知扫描失败", e);
        }
    }

    /** 锁定调整事件并校验收件人仍是当前经办人后发送。 */
    void sendAssignmentNotice(PptAnomalyMapper.AssignmentNotice candidate) {
        transaction.executeWithoutResult(status -> {
            // 与归属修改、删除使用相同锁顺序，避免发送已移除人员或已删除事项的通知。
            if (!"ANALYZED".equals(persistence.lockVersion(candidate.versionId()))) return;
            var notice = persistence.lockAssignmentNotice(candidate.eventId(), candidate.recipient());
            if (notice == null) return;
            var finding = persistence.findingAssignment(notice.versionId(), notice.findingId());
            if (finding == null || !persistence.assignmentHandlers(notice.findingId()).contains(notice.recipient())) {
                persistence.finishAssignmentNotice(notice.eventId(), notice.recipient(), "CANCELLED");
                return;
            }
            String url = baseUrl + "/ppt-anomaly/overview#version=" + notice.versionId()
                    + "&finding=" + notice.findingId() + "&exact=1";
            var material = persistence.noticeMaterial(notice.versionId());
            boolean analyzed = PptFeedbackMailTable.isAnalyzed(finding.status());
            if (!automaticNotificationsEnabled(notice.versionId())) return;
            String subject = (notice.manualCreation() ? "【新增分析事项】" : "【分析经办人调整】")
                    + "《" + material.mailLabel() + "》"
                    + (analyzed ? "已反馈事项的通知" : "待分析事项的通知");
            List<String> to = List.of(notice.recipient());
            String department = notice.department() == null ? notice.previousDepartment() : notice.department();
            List<String> cc = List.of();
            // 历史分派可能只有原部门，不能用旧部门生成新经办人的分析稿。
            var currentDepartments = findingDepartments(finding.departments());
            String scope = notice.department() != null && currentDepartments.contains(notice.department()) ? notice.department()
                    : currentDepartments.size() == 1 ? currentDepartments.get(0) : null;
            var ids = scope == null ? Set.of(notice.findingId()) : persistence.findings(notice.versionId()).stream()
                    .filter(row -> belongsToDepartment(row.departments(), scope))
                    .map(PptAnomalyMapper.FindingRow::id).collect(Collectors.toSet());
            var attachments = reportMailFiles.getObject();
            var files = attachments.prepare(notice.versionId(),
                    scope == null ? "当前事项" : scope, ids, null);
            // Word 生成时已缓存原页，正文只取当前事项对应的一张图。
            String body = assignmentBody(notice, url, analyzed)
                    + attachments.inlineSlide(notice.versionId(), finding.page())
                    + feedbackFooter(notice.versionId(), department);
            var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                    null, null, notice.versionId(), "SUCCESS", LocalDateTime.now(CHINA),
                    to, "METRIC", cc);
            try {
                sender.sendWithFiles(payload, files, LOCAL_HTML_DIRECTORY);
            } catch (RuntimeException e) {
                persistence.finishAssignmentNotice(notice.eventId(), notice.recipient(), "FAILED");
                log.warn("例会事项分派通知发送失败，事项 {}", notice.findingId(), e);
                return;
            }
            var sentAt = LocalDateTime.now(CHINA);
            if (!analyzed) {
                persistence.markFeedbackNotified(List.of(notice.findingId()), sentAt, feedbackDeadline(sentAt, 1));
            }
            persistence.recordFeedbackMail(notice.versionId(), department, subject, body,
                    recipientJson(to), recipientJson(cc), "SYSTEM", PptNotificationType.ASSIGNMENT_CHANGE, sentAt);
            persistence.finishAssignmentNotice(notice.eventId(), notice.recipient(), "SENT");
        });
    }

    /** 区分手动新增和后续调整，已反馈事项只提示查看结果。 */
    private String assignmentBody(PptAnomalyMapper.AssignmentNotice notice, String url, boolean analyzed) {
        String intro = "您有一条新增的分析事项";
        if (!notice.manualCreation()) {
            intro = "您被指定为一条事项的经办人";
            var handlers = previousAssignmentHandlers(notice.previousHandlers());
            if (!handlers.isEmpty()) {
                intro += "（原经办人：" + HtmlUtils.htmlEscape(previousAssignmentLabel(handlers)) + "）";
            }
        }
        String link = "<a href=\"" + HtmlUtils.htmlEscape(url) + "\">查看事项</a>";
        String action = analyzed ? "。该事项已反馈，您可以" + link + "及反馈结果。"
                : "，请于1个小时内" + link + "并反馈分析结果。";
        return "<p>您好：</p><p style=\"text-indent:2em;\">" + intro + action + "</p>";
    }

    /** 解析调整前的经办人快照。 */
    private List<String> previousAssignmentHandlers(String storedHandlers) {
        if (storedHandlers == null) return List.of();
        try {
            return json.readValue(storedHandlers, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取分派通知的原经办人", e);
        }
    }

    /** 批量读取原经办人姓名，人员台账缺失时显示账号。 */
    private String previousAssignmentLabel(List<String> handlers) {
        var names = new LinkedHashMap<String, String>();
        for (var person : people.selectByUserIds(handlers)) {
            if (person.getName() != null && !person.getName().isBlank()) {
                names.putIfAbsent(person.getUserId(), person.getName());
            }
        }
        return handlers.stream().map(id -> names.getOrDefault(id, id)).collect(Collectors.joining("、"));
    }

    /** 优先采用当前请求的浏览器访问来源及上下文路径。 */
    private String requestBaseUrl() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            UriComponentsBuilder address = ServletUriComponentsBuilder.fromRequestUri(request)
                    .replacePath(request.getContextPath()).replaceQuery(null);
            // 浏览器来源用于保留外部访问协议和端口，适配前后端代理访问。
            String origin = request.getHeader("Origin");
            if (origin != null && (origin.startsWith("http://") || origin.startsWith("https://"))) {
                address = UriComponentsBuilder.fromOriginHeader(origin).path(request.getContextPath());
            }
            return address.build().toUriString().replaceAll("/+$", "");
        }
        return baseUrl;
    }

    /** 将版本和访问地址快照提交到通知执行器。 */
    private void queue(long versionId, String notificationBaseUrl) {
        dispatcher.execute(() -> dispatch(versionId, notificationBaseUrl));
    }

    /** 查询未发送事项并按版本及部门分组处理。 */
    private void dispatch(long versionId, String notificationBaseUrl) {
        List<PptAnomalyMapper.FeedbackNotice> notices;
        try {
            if (!automaticNotificationsEnabled(versionId)) return;
            notices = persistence.feedbackNotices(versionId);
        } catch (RuntimeException e) {
            log.warn("例会材料通知查询失败，版本 {}", versionId, e);
            return;
        }
        for (var group : groupByDepartment(notices).values()) {
            sendGroup(group, notificationBaseUrl);
        }
    }

    /** 同一版本的待反馈事项按部门汇总。 */
    private Map<String, List<PptAnomalyMapper.FeedbackNotice>> groupByDepartment(List<PptAnomalyMapper.FeedbackNotice> notices) {
        var groups = new LinkedHashMap<String, List<PptAnomalyMapper.FeedbackNotice>>();
        for (var notice : notices) {
            // 部门汇总键包含版本，每个部门独立生成通知。
            String key = notice.versionId() + "|" + departmentOf(notice);
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(notice);
        }
        return groups;
    }

    /** 在独立事务和版本锁保护下登记并发送一份部门通知。 */
    private void sendGroup(List<PptAnomalyMapper.FeedbackNotice> group, String notificationBaseUrl) {
        var first = group.get(0);
        try {
            transaction.executeWithoutResult(status -> {
                if (!"ANALYZED".equals(persistence.lockVersion(first.versionId()))) return;
                if (!automaticNotificationsEnabled(first.versionId())) return;
                // 取得版本锁后重新查询，避免并发检查使用已发送的候选记录。
                var current = persistence.feedbackNotices(first.versionId()).stream()
                        .filter(notice -> "PENDING".equals(notice.kind()))
                        .filter(notice -> departmentOf(first).equals(departmentOf(notice))).toList();
                if (current.isEmpty()) return;
                var material = persistence.noticeMaterial(first.versionId());
                boolean firstVersion = material.versionNo() == 1;
                String department = departmentOf(first);
                var analysis = departmentAnalysis(first.versionId(), department, false);
                String subject = initialNoticeSubject(material, department, analysis.findingCount());
                String url = link(first.versionId(), department, notificationBaseUrl);
                var sentAt = LocalDateTime.now(CHINA);
                String deadline = feedbackDeadline(sentAt, 2).format(firstVersion
                        ? FEEDBACK_DEADLINE_FORMAT : DateTimeFormatter.ofPattern("HH:mm"));
                String body = analysisNoticeBody(first.versionId(), department, url, deadline, firstVersion, analysis);
                List<PptAnomalyMapper.FeedbackNotice> firstTime = new ArrayList<>();
                for (var notice : current) {
                    if (persistence.recordSimulatedNotice(notice, subject, body, null) > 0) {
                        firstTime.add(notice);
                    }
                }
                if (!firstTime.isEmpty()) {
                    if (!automaticNotificationsEnabled(first.versionId())) {
                        status.setRollbackOnly();
                        return;
                    }
                    var notificationType = firstVersion ? PptNotificationType.INITIAL_ANALYSIS : PptNotificationType.REANALYSIS;
                    send(firstTime, subject, body, url, sentAt, notificationType, analysis.findingIds());
                }
            });
        } catch (RuntimeException e) {
            log.warn("例会材料通知发送失败，版本 {}，部门 {}",
                    first.versionId(), departmentOf(first), e);
        }
    }

    /** 生成分析待反馈通知，按上传选项拼接部门云文档链接。 */
    private String analysisNoticeBody(long versionId, String department, String url, String deadline, boolean firstVersion,
                                      DepartmentAnalysis analysis) {
        var content = persistence.versionNotificationContent(versionId, department);
        String cloudDocUrl = content != null && content.cloudDocFeedback()
                && PptNotificationExtras.Fields.fromMask(content.fields()).feedbackAddress() ? content.feedbackUrl() : null;
        return "<p>本期材料涉及到" + HtmlUtils.htmlEscape(department)
                + "关注事项共" + analysis.findingCount() + "项，请于" + deadline
                + "内<a href=\"" + HtmlUtils.htmlEscape(url) + "\">点击链接</a>反馈分析结果" + cloudFeedbackEnding(cloudDocUrl)
                + (firstVersion ? "" : "如已完成分析，请确认本次材料变更是否需要调整反馈内容。")
                + "</p>" + analysis.attachedTable() + feedbackFooter(versionId, department, content);
    }

    /** 有云文档地址时追加反馈入口，地址留空时只结束当前句。 */
    private static String cloudFeedbackEnding(String cloudDocUrl) {
        return cloudDocUrl == null || cloudDocUrl.isBlank() ? "。"
                : "，或通过云文档反馈（<a href=\"" + HtmlUtils.htmlEscape(cloudDocUrl) + "\">云文档链接</a>）。";
    }

    /** 将收件人列表序列化为邮件历史的存储格式。 */
    private String recipientJson(List<String> recipients) {
        return writeJson(recipients);
    }

    /** 统一编码发送记录中的 JSON 字段。 */
    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存邮件收件人记录", e);
        }
    }

    /** 准备通知请求并调用统一发送器执行发送。 */
    private void send(List<PptAnomalyMapper.FeedbackNotice> group, String subject, String body, String url,
                      LocalDateTime sentAt, PptNotificationType notificationType, Set<Long> departmentIds) {
        group = group.stream().filter(notice -> "PENDING".equals(notice.kind())).toList();
        if (group.isEmpty()) return;
        var first = group.get(0);
        // 同一经办人可能负责多条事项，发送前将接收人认证号去重。
        List<String> recipients = group.stream().map(PptAnomalyMapper.FeedbackNotice::recipient).distinct().toList();
        List<String> cc = supervisors(first.versionId(), departmentOf(first), recipients);
        var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                null, null, first.versionId(), "SUCCESS", sentAt, recipients, "METRIC", cc);
        // 无明确部门的历史数据只附本次通知涉及的事项。
        var ids = departmentIds.isEmpty() ? group.stream().map(PptAnomalyMapper.FeedbackNotice::findingId)
                .collect(Collectors.toSet()) : departmentIds;
        var files = reportMailFiles.getObject().prepare(first.versionId(), departmentOf(first), ids, null);
        sender.sendWithFiles(payload, files, LOCAL_HTML_DIRECTORY);
        var deliveredAt = LocalDateTime.now(CHINA);
        persistence.markFeedbackNotified(group.stream().map(PptAnomalyMapper.FeedbackNotice::findingId).distinct().toList(),
                deliveredAt, feedbackDeadline(sentAt, 2));
        persistence.recordFeedbackMail(first.versionId(), departmentOf(first), subject, body,
                recipientJson(recipients), recipientJson(cc), "SYSTEM", notificationType, deliveredAt);
    }

    /** 读取收件部门的组织督办人并排除已在主送名单中的人员。 */
    private List<String> supervisors(long versionId, String department, List<String> recipients) {
        return supervisorIds(persistence.scopedSupervisorIds(versionId, department)).stream()
                .filter(id -> !recipients.contains(id)).toList();
    }

    /** 解析并去重组织督办人认证号。 */
    private List<String> supervisorIds(String scoped) {
        if (scoped == null) return List.of();
        try {
            List<String> ids = json.readValue(scoped, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            return ids == null ? List.of() : ids.stream().filter(id -> id != null && !id.isBlank()).distinct().toList();
        } catch (java.io.IOException e) {
            log.warn("无法读取材料类型督办人名单", e);
            return List.of();
        }
    }

    /** 拼装该版本的通知附加信息与督办联系人展示。 */
    private String feedbackFooter(long versionId, String department) {
        return feedbackFooter(versionId, department, persistence.versionNotificationContent(versionId, department));
    }

    /** 拼装该版本的通知附加信息与督办联系人展示。 */
    private String feedbackFooter(long versionId, String department, PptAnomalyMapper.VersionNotificationContent content) {
        String extras = content == null ? "" : new PptNotificationExtras(content.newsUrl(), content.detailUrl(), content.contactImageDataUrl())
                .html(PptNotificationExtras.Fields.fromMask(content.fields()));
        var ids = supervisors(versionId, department, List.of());
        if (ids.isEmpty()) return extras;
        Map<String, String> names = new LinkedHashMap<>();
        for (var person : people.selectByUserIds(ids)) {
            if (person.getName() != null && !person.getName().isBlank()) {
                names.putIfAbsent(person.getUserId(), person.getName().strip());
            }
        }
        String contacts = ids.stream().map(names::get).filter(java.util.Objects::nonNull)
                .collect(Collectors.joining("、"));
        return contacts.isEmpty() ? extras : extras + "<p>联系人：" + HtmlUtils.htmlEscape(contacts) + "</p>";
    }

    /** 以发送时间计算反馈截止时刻。 */
    private static LocalDateTime feedbackDeadline(LocalDateTime sentAt, int hours) {
        return sentAt.plusHours(hours).withSecond(0).withNano(0);
    }

    /** 把北京时间转换为一周内的分钟序号。 */
    private static int weekMinute(LocalDateTime time) {
        return (time.getDayOfWeek().getValue() - 1) * 1440 + time.getHour() * 60 + time.getMinute();
    }

    /** 按部门事项总数与稿件阶段生成上传后的邮件主题。 */
    static String initialNoticeSubject(PptAnomalyMapper.NoticeMaterial material, String department, int count) {
        // 上传通知只列涉及总数，同一阶段再次上传时保留“更新”提示。
        String subject = analysisPrefix(count, 0) + subjectSuffix(material, department, material.hasEarlierSameStage());
        return count > 0 ? subject + "-V" + material.versionNo() + "稿分析事项通知" : subject;
    }

    /** 统一各材料类型的稿件阶段、原始材料名和收件部门格式。 */
    private static String subjectSuffix(PptAnomalyMapper.NoticeMaterial material, String department, boolean update) {
        String stage = PptAnalysisNaming.stage(material.versionName(), material.versionNo());
        return "（" + stage + (update ? "材料更新）" : "材料分析）")
                + PptAnalysisNaming.materialName(material.fileName()) + "-" + department;
    }

    /** 催复仅统计本次截止时间分组内去重后的逾期事项。 */
    static String reminderSubject(PptAnomalyMapper.NoticeMaterial material, String department, int overdue) {
        return "【催复，存在" + overdue + "项待分析反馈】" + subjectSuffix(material, department, false);
    }

    /** 按北京时间每分钟检查待发送通知和到期提醒。 */
    @Scheduled(cron = "0 * * * * *", zone = CHINA_ZONE)
    public void scanScheduledNotifications() {
        if (!noticeScanQueued.compareAndSet(false, true)) return;
        dispatcher.execute(() -> {
            try {
                dispatchInitialNotices();
                dispatchAssignmentNotices();
                dispatchReports();
                var now = LocalDateTime.now(CHINA);
                for (var scope : persistence.dueFeedbackReminderScopes(now, weekMinute(now))) {
                    try {
                        sendFeedbackReminders(scope);
                    } catch (RuntimeException e) {
                        log.warn("例会反馈逾期提醒处理失败，版本 {}，部门 {}", scope.versionId(), scope.department(), e);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("例会反馈逾期提醒扫描失败", e);
            } finally {
                noticeScanQueued.set(false);
            }
        });
    }

    /** 复查逾期条件，汇总该部门应催复的事项与经办人。 */
    private void sendFeedbackReminders(PptAnomalyMapper.ReminderScope scope) {
        transaction.executeWithoutResult(status -> {
            if (!"ANALYZED".equals(persistence.lockVersion(scope.versionId()))) return;
            var now = LocalDateTime.now(CHINA);
            var due = persistence.dueFeedbackReminders(scope, now, weekMinute(now));
            if (due.isEmpty()) return;
            var material = persistence.noticeMaterial(scope.versionId());
            var byDeadline = due.stream().collect(Collectors.groupingBy(
                    PptAnomalyMapper.FeedbackReminder::deadline, LinkedHashMap::new, Collectors.toList()));
            // 同一部门可能有多个截止时间，在版本锁内只生成一次 Word。
            var analysis = departmentAnalysis(scope.versionId(), scope.department(), false);
            var ids = analysis.findingIds().isEmpty() ? due.stream().map(PptAnomalyMapper.FeedbackReminder::findingId)
                    .collect(Collectors.toSet()) : analysis.findingIds();
            var files = reportMailFiles.getObject().prepare(scope.versionId(), scope.department(), ids, null);
            byDeadline.values().forEach(group -> sendReminder(scope.versionId(), material, scope.department(),
                    group, analysis, files));
        });
    }

    /** 发送一组部门逾期提醒并记录实际送达结果。 */
    private void sendReminder(long version, PptAnomalyMapper.NoticeMaterial material, String department,
                              List<PptAnomalyMapper.FeedbackReminder> group, DepartmentAnalysis analysis,
                              List<NotificationSender.MailFile> files) {
        var findings = new LinkedHashMap<Long, PptAnomalyMapper.FeedbackReminder>();
        group.forEach(item -> findings.putIfAbsent(item.findingId(), item));
        List<Long> ids = List.copyOf(findings.keySet());
        var to = group.stream().map(PptAnomalyMapper.FeedbackReminder::recipient).distinct().toList();
        var cc = supervisors(version, department, to);
        String url = link(version, department, baseUrl);
        String subject = reminderSubject(material, department, ids.size());
        var now = LocalDateTime.now(CHINA);
        String body = reminderBody(version, department, ids.size(), url, group.get(0).deadline(), now, analysis);
        var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                null, null, version, "SUCCESS", LocalDateTime.now(CHINA), to, "METRIC", cc);
        LocalDateTime sentAt = null;
        if (!overdueReminderAllowed(version, department)) return;
        try {
            sender.sendWithFiles(payload, files, LOCAL_HTML_DIRECTORY);
            sentAt = LocalDateTime.now(CHINA);
        } catch (RuntimeException e) {
            log.warn("例会反馈逾期提醒发送失败，版本 {}，部门 {}", version, department, e);
        }
        if (sentAt != null) persistence.markFeedbackReminded(ids, sentAt);
        persistence.recordFeedbackReminder(version, department, subject, body, recipientJson(to), recipientJson(cc),
                writeJson(ids), sentAt == null ? "FAILED" : "SENT", sentAt);
    }

    /** 复用部门分析稿与原稿附件发送手动通知。 */
    boolean sendManual(long versionId, String department, List<String> to, List<String> cc, String operator) {
        String url = link(versionId, department, requestBaseUrl());
        return Boolean.TRUE.equals(transaction.execute(status -> {
            if (!"ANALYZED".equals(persistence.lockVersion(versionId))) {
                throw new IllegalStateException("材料未完成识别");
            }
            var analysis = departmentAnalysis(versionId, department, true);
            var material = persistence.noticeMaterial(versionId);
            String subject = reportSubject(material, department, analysis.findingCount(), analysis.pendingCount());
            var reportFiles = reportMailFiles.getObject().prepare(versionId, department, analysis.findingIds(), operator);
            String body = reportBody(versionId, material.mailLabel(), department, url, analysis);
            var payload = new NotificationPayload("HTML", body, null, null, url, null, subject,
                    null, null, versionId, "SUCCESS", LocalDateTime.now(), to, "MANUAL", cc);
            // 结果通知独立记录，不能充当待反馈通知的送达凭据。
            sender.sendWithFiles(payload, reportFiles, LOCAL_HTML_DIRECTORY);
            var sentAt = LocalDateTime.now(CHINA);
            persistence.recordFeedbackMail(versionId, department, subject, body,
                    recipientJson(to), recipientJson(cc), operator, PptNotificationType.MANUAL_REPORT, sentAt);
            return true;
        }));
    }

    /** 手动通知和自动完成报告使用同一部门进度，不沿用上传时的“更新”提示。 */
    static String reportSubject(PptAnomalyMapper.NoticeMaterial material, String department, int total, long pending) {
        return analysisPrefix(total, pending) + subjectSuffix(material, department, false);
    }

    /** 无事项和已完成时都省略待反馈数量。 */
    private static String analysisPrefix(int total, long pending) {
        if (total == 0) return "【暂不涉及我部内容】";
        return "【涉及我部内容" + total + "个" + (pending > 0 ? "，存在" + pending + "项待分析反馈" : "") + "】";
    }

    /** 组装结果报告正文、事项表和必要的附件说明。 */
    private String reportBody(long version, String materialLabel, String department, String url,
                              DepartmentAnalysis analysis) {
        return "<p>各位好：</p><p style=\"text-indent:2em;\">《" + HtmlUtils.htmlEscape(materialLabel)
                + "》材料分析如下，本期材料涉及到部门关注事项共" + analysis.findingCount()
                + "项，请<a href=\"" + HtmlUtils.htmlEscape(url) + "\">点击链接</a>参阅。</p>"
                + analysis.attachedTable() + feedbackFooter(version, department);
    }

    /** 按部门生成包含截止时间与待反馈数量的催复正文。 */
    private String reminderBody(long version, String department, int pending, String url,
                                LocalDateTime deadline, LocalDateTime now, DepartmentAnalysis analysis) {
        return "<p>本期材料涉及到" + HtmlUtils.htmlEscape(department) + "共" + analysis.findingCount()
                + "项，要求于" + deadline.format(FEEDBACK_DEADLINE_FORMAT)
                + "内<a href=\"" + HtmlUtils.htmlEscape(url) + "\">点击链接</a>反馈分析结果，截至目前"
                + (now.isAfter(deadline) ? "（已逾期）" : "")
                + "，仍存在" + pending + "项待分析反馈，请尽快处理。</p>"
                + analysis.table() + feedbackFooter(version, department);
    }

    /** 收集同一版本同一部门的事项、经办人及邮件表格。 */
    private DepartmentAnalysis departmentAnalysis(long version, String department, boolean hideCompletedPendingColumn) {
        var findings = persistence.findings(version).stream()
                .filter(item -> belongsToDepartment(item.departments(), department)).toList();
        var ids = findings.stream().map(PptAnomalyMapper.FindingRow::id).collect(Collectors.toSet());
        var handlers = persistence.resultHandlers(version).stream().filter(item -> ids.contains(item.findingId())).toList();
        var userIds = handlers.stream().map(PptAnomalyMapper.ResultHandler::userId)
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        var names = new LinkedHashMap<String, String>();
        if (!userIds.isEmpty()) {
            for (var person : people.selectByUserIds(userIds)) {
                if (person.getName() != null && !person.getName().isBlank()) names.putIfAbsent(person.getUserId(), person.getName());
            }
        }
        long pendingCount = findings.stream().filter(item -> !PptFeedbackMailTable.isAnalyzed(item.status()))
                .map(PptAnomalyMapper.FindingRow::id).distinct().count();
        return new DepartmentAnalysis(ids, pendingCount,
                PptFeedbackMailTable.render(findings, handlers, names, !hideCompletedPendingColumn || pendingCount > 0));
    }

    private record DepartmentAnalysis(Set<Long> findingIds, long pendingCount, String table) {
        int findingCount() {
            return findingIds.size();
        }
        String attachedTable() {
            return "<p>附关注事项分析情况：</p>" + table;
        }
    }

    /** 判断事项的责任部门列表是否包含该部门。 */
    private boolean belongsToDepartment(String departments, String department) {
        return findingDepartments(departments).contains(department);
    }

    /** 解析事项持久化的责任部门列表并去除空白项。 */
    private List<String> findingDepartments(String departments) {
        if (departments == null) return List.of();
        try {
            List<String> names = json.readValue(departments, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            return names == null ? List.of() : names.stream().filter(name -> name != null && !name.isBlank()).toList();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取事项部门，不能生成通知数量", e);
        }
    }

    /** 链接保留来源版本及收件部门，详情页固定到通知对应版本，避免新版本改变事项数量。 */
    private String link(long versionId, String department, String notificationBaseUrl) {
        return notificationBaseUrl + "/ppt-anomaly/overview?department="
                + java.net.URLEncoder.encode(department, java.nio.charset.StandardCharsets.UTF_8)
                + "#version=" + versionId + "&exact=1&scope=all";
    }

    /** 规范化通知部门名称，历史空归属使用默认名称。 */
    private String departmentOf(PptAnomalyMapper.FeedbackNotice notice) {
        return notice.department() == null || notice.department().isBlank()
                ? "未分配部门" : notice.department().strip();
    }
}
