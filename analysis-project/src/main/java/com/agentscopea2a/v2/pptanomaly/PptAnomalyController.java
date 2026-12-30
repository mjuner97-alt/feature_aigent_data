package com.agentscopea2a.v2.pptanomaly;
import com.agentscopea2a.config.datasource.GaussConfig;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptNotificationType;
import com.agentscopea2a.v2.auth.controller.AuthController;
import com.agentscopea2a.v2.auth.entity.DeveloperPlPersonInfo;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Batch;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.FeedbackRequest;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Version;
import org.springframework.http.MediaType;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.Resource;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** 例会材料业务接口，提供权限查询、材料导入、督办人配置、反馈查看及附件下载。 */
@RestController
@RequestMapping("/api/ppt-anomaly")
@CrossOrigin(origins = "*", maxAge = 3600)
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptAnomalyController {
    private final PptAnomalyService service;
    private final PptRuleEngine ruleEngine;
    private final DeveloperPlPersonInfoMapper people;
    private final PptFeedbackNotifier notifier;
    private final PptResultService results;
    private final PptResultWordWriter writer;
    private final PptDetailService details;

    /** 装配材料业务服务、规则引擎及用户部门查询依赖。 */
    public PptAnomalyController(PptAnomalyService service, PptRuleEngine ruleEngine,
                                DeveloperPlPersonInfoMapper people, PptFeedbackNotifier notifier,
                                PptResultService results, PptResultWordWriter writer, PptDetailService details) {
        this.service = service;
        this.ruleEngine = ruleEngine;
        this.people = people;
        this.notifier = notifier;
        this.results = results;
        this.writer = writer;
        this.details = details;
    }

    /** 返回当前用户的部门和可访问材料版本，供反馈页初始化。 */
    @GetMapping("/overview-context")
    public Map<String, Object> overviewContext(@SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        var person = service.ledgerPerson(userId);
        return Map.of("departments", person == null ? List.of() : person.depts(), "versions", service.versionWork(userId));
    }

    /** 按登录人的部门权限查询指定版本的通知记录。 */
    @GetMapping("/versions/{versionId}/notifications")
    public List<PptAnomalyMapper.FeedbackMailRecord> notifications(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.notificationRecords(versionId, service.recordDepartments(userId, canViewAllFeedback(userId)));
    }

    /** 按批次、版本、通知类型和登录人部门权限查询已发送的通知。 */
    @GetMapping("/notifications")
    public PptAnomalyService.SentMailPage sentMailPage(@RequestParam(required = false) Long batchId,
            @RequestParam(required = false) Long versionId,
            @RequestParam(required = false) PptNotificationType notificationType,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "true") boolean includeFilters,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (page < 1 || size < 1 || size > 100 || (batchId != null && batchId < 1)
                || (versionId != null && (batchId == null || versionId < 1))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的通知记录查询参数");
        }
        return service.sentMailPage(batchId, versionId, notificationType, page, size,
                service.recordDepartments(userId, canViewAllFeedback(userId)), includeFilters);
    }

    /** 当前版本的板块负责人分派请求。 */
    public record SectionAssignment(String section, String userId) {}

    /**
     * 按上传时间和用户权限查询反馈记录。
     * @param userId 当前登录账号
     * @param recentWeek 是否仅查询含今天在内的最近七天，省略时兼容原有全量查询
     * @param mineOnly 是否只查询当前账号尚需反馈的事项
     * @return 当前用户可见的反馈记录
     */
    @GetMapping("/feedback-records")
    public List<PptAnomalyService.FeedbackRecord> feedbackRecords(
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId,
            @RequestParam(defaultValue = "false") boolean recentWeek,
            @RequestParam(defaultValue = "false") boolean mineOnly) {
        requireUser(userId);
        return service.feedbackRecords(userId, canViewAllFeedback(userId), recentWeek, mineOnly);
    }

    /** 按反馈事项的可见范围读取原页标题。 */
    @GetMapping("/versions/{versionId}/feedback-original-titles")
    public Map<Integer, String> feedbackOriginalTitles(@PathVariable long versionId,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.originalSlideTitles(versionId,
                service.overview(versionId, department, userId,
                        canViewAllFeedback(userId) || service.isSharedDepartmentNotification(versionId, department)));
    }

    /** 判断当前用户是否具有产品部反馈管理权限。 */
    private boolean canViewAllFeedback(String userId) {
        return isProductDepartmentUser(userId, people);
    }

    /** 仅明确列出的管理部门享有例会材料产品部权限。 */
    static boolean isProductDepartmentUser(String userId, DeveloperPlPersonInfoMapper people) {
        return hasProductAccess(productDepartments(userId, people));
    }

    /** 一次读取登录人的部门，区分材料管理与杭州产品部专属的正文编辑权限。 */
    private static java.util.Set<String> productDepartments(String userId, DeveloperPlPersonInfoMapper people) {
        return people.selectByUserId(userId).stream().map(DeveloperPlPersonInfo::getDepartment)
                .filter(Objects::nonNull).map(String::strip).collect(Collectors.toSet());
    }

    private static boolean hasProductAccess(java.util.Set<String> departments) {
        return departments.contains("杭州产品部") || departments.contains("产品部");
    }

    /** 返回当前用户的材料管理权限、全量配置权限、板块与标题维护权限及可选部门。 */
    @GetMapping("/permissions")
    public Map<String, Object> permissions(@SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        var access = service.configDepartmentAccess(userId);
        // 页面用这些权限展示操作入口，写入接口仍单独校验。
        return Map.of("canManageMaterials", isProductDepartmentUser(userId, people),
                "canManageAllConfigurations", access.allDepartments(),
                "canManageBoardsAndTitles", service.canManageBoardsAndTitles(userId),
                "departments", service.recordDepartments(userId, false),
                "editableDepartments", access.allDepartments() ? service.configDirectoryDepartments() : access.departments());
    }

    /** 校验已登录用户的产品部操作权限。 */
    static void requireProductDepartment(String userId, DeveloperPlPersonInfoMapper people) {
        requireUser(userId);
        if (!isProductDepartmentUser(userId, people)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅产品部用户可操作");
        }
    }

    /** 解析通知链接对应的材料版本和事项。 */
    @GetMapping("/versions/{versionId}/feedback-link")
    public PptAnomalyMapper.LatestFeedbackLink feedbackLink(@PathVariable long versionId,
            @RequestParam(required = false) Long finding,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (finding == null && !canViewAllFeedback(userId)) {
            var person = service.ledgerPerson(userId);
            if (person == null || person.depts().isEmpty() ||
                    (department != null && !person.depts().contains(department))) {
                if (service.isSharedDepartmentNotification(versionId, department)) {
                    return service.originalFeedbackLink(versionId);
                }
                // 删除批次时会同时删除版本和通知记录，先检查版本是否仍存在。
                service.versionFileName(versionId);
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有查看该部门反馈的权限");
            }
        }
        return service.latestFeedbackLink(versionId, finding, userId);
    }

    /** 查询可选择的正式板块名称。 */
    @GetMapping("/versions/{versionId}/sections")
    public List<PptAnomalyMapper.SectionWork> sections(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.sectionWork(versionId);
    }

    /** 由产品部更新当前版本的板块负责人。 */
    @PutMapping("/versions/{versionId}/sections")
    public List<PptAnomalyMapper.SectionWork> assign(@PathVariable long versionId, @RequestBody SectionAssignment body,
                                                     @SessionAttribute(name = AuthController.SESSION_USER, required = false) String editor) {
        requireProductDepartment(editor, people);
        service.assignSection(versionId, body.section(), body.userId(), editor);
        return service.sectionWork(versionId);
    }

    /**
     * 按事项批量返回当前补充说明，避免每位经办人重复鉴权和查询。
     * @param findingId 事项编号
     * @param department 共享通知指定的责任部门，可空
     * @param userId 当前会话账号
     * @return 有权查看的反馈栏，未登录或越权时拒绝访问
     */
    @GetMapping("/findings/{findingId}/feedback-slots")
    public List<PptAnomalyService.CurrentSlot> currentSlots(@PathVariable long findingId,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.currentSlots(findingId, userId,
                canViewAllFeedback(userId) || service.isSharedDepartmentFinding(findingId, department));
    }

    /** 在访问权限范围内读取本次、历史反馈及标题明细链接。 */
    @GetMapping("/findings/{findingId}/feedback-history")
    public PptAnomalyService.FeedbackHistory feedbackHistory(@PathVariable long findingId,
            @RequestParam(required = false) String handler,
            @RequestParam(defaultValue = "false") boolean shared,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        boolean admin = canViewAllFeedback(userId);
        boolean sharedView = !admin && service.isSharedDepartmentFinding(findingId, department);
        var history = service.feedbackHistory(findingId, userId, admin || sharedView, handler, shared);
        return sharedView ? new PptAnomalyService.FeedbackHistory(
                history.current(), null, history.detailLinks(), history.baseRevision(), history.entries(), history.needsReview()) : history;
    }

    /** 根据当前事项、标题关键词及登录用户权限返回可选历史版本及默认稿反馈。 */
    @GetMapping("/findings/{findingId}/feedback-reuse/history")
    public PptAnomalyService.FeedbackReuseHistory feedbackReuseHistory(@PathVariable long findingId,
            @RequestParam(required = false) String keyword,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.feedbackReuseHistory(findingId, keyword, userId);
    }

    /** 根据当前事项、可选版本和标题关键词，返回登录用户可复用的同部门历史反馈。 */
    @GetMapping("/findings/{findingId}/feedback-reuse")
    public List<PptAnomalyService.FeedbackReuseOption> feedbackReuseOptions(@PathVariable long findingId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.feedbackReuseOptions(findingId, keyword, userId, versionId);
    }

    /** 校验复用权限后返回历史反馈预览。 */
    @GetMapping(value = "/findings/{findingId}/feedback-reuse/{sourceId}/preview", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<Resource> feedbackReusePreview(@PathVariable long findingId, @PathVariable long sourceId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                .body(service.feedbackReusePreview(findingId, sourceId, userId));
    }

    /** 在复用权限范围内下载历史反馈附件。 */
    @GetMapping("/findings/{findingId}/feedback-reuse/{sourceId}/attachments/{name}")
    public ResponseEntity<Resource> feedbackReuseAttachment(@PathVariable long findingId, @PathVariable long sourceId,
            @PathVariable String name, @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return feedbackImage(service.feedbackReuseAttachment(findingId, sourceId, name, userId), name);
    }

    /** 查询指定事项与反馈位置的历史修订。 */
    @GetMapping("/findings/{findingId}/feedback-edits")
    public List<PptAnomalyService.FeedbackEdit> feedbackEdits(@PathVariable long findingId,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.feedbackEdits(findingId, userId, canViewAllFeedback(userId)
                || service.isSharedDepartmentFinding(findingId, department));
    }

    /** 批量新增的督办人账号与各账号要负责的部门。 */
    public record FeedbackSupervisorsRequest(List<String> userIds, List<String> supervisorDepartments) {}

    /** 供已登录用户查看各部门的督办人及督办范围。 */
    @GetMapping("/feedback-supervisors")
    public List<PptAnomalyService.FeedbackSupervisor> feedbackSupervisors(
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.feedbackSupervisors();
    }

    /** 在操作者可维护的部门下添加督办关系，并返回更新后的列表。 */
    @PostMapping("/feedback-supervisors")
    public List<PptAnomalyService.FeedbackSupervisor> addFeedbackSupervisors(@RequestBody FeedbackSupervisorsRequest body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        service.addFeedbackSupervisors(body.userIds(), body.supervisorDepartments(), userId);
        return service.feedbackSupervisors();
    }

    /** 原子替换单个督办人的督办部门关系。 */
    @PutMapping("/feedback-supervisors")
    public List<PptAnomalyService.FeedbackSupervisor> updateFeedbackSupervisor(
            @RequestBody FeedbackSupervisorsRequest body,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (body.userIds() == null || body.userIds().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "编辑时至少选择一名督办人");
        }
        service.updateFeedbackSupervisors(body.userIds(), body.supervisorDepartments(), userId);
        return service.feedbackSupervisors();
    }

    /** 删除督办人的全部关系，保留按部门删除参数兼容旧调用。 */
    @DeleteMapping("/feedback-supervisors")
    public List<PptAnomalyService.FeedbackSupervisor> deleteFeedbackSupervisor(@RequestParam("userId") String supervisorId,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (supervisorId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请指定要删除的反馈督办人");
        }
        // 省略部门时由服务校验系统管理员身份和待移除记录的分配状态。
        service.deleteFeedbackSupervisor(supervisorId.strip(), department == null ? null : department.strip(), userId);
        return service.feedbackSupervisors();
    }

    public record FindingAssignmentRequest(Long findingId, int page, String department, List<String> handlers,
            List<String> expectedHandlers) {}

    /** 返回当前版本可分派的页面、部门和人员信息。 */
    @GetMapping("/versions/{versionId}/assignment-options")
    public PptAnomalyService.AssignmentOptions assignmentOptions(@PathVariable long versionId,
            @RequestParam(defaultValue = "false") boolean includeOriginalTitles,
            @RequestParam(required = false) String newFindingDepartment,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (newFindingDepartment != null) {
            return service.manualFindingOptions(versionId, includeOriginalTitles, newFindingDepartment, userId);
        }
        requireProductDepartment(userId, people);
        return service.assignmentOptions(versionId, includeOriginalTitles);
    }

    /** 保存人工调整后的事项归属与经办人。 */
    @PutMapping("/versions/{versionId}/finding-assignment")
    public Map<String, String> adjustFinding(@PathVariable long versionId, @RequestBody FindingAssignmentRequest request,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (request.findingId() != null) requireProductDepartment(userId, people);
        if (service.adjustAssignment(versionId, request.findingId(), request.page(), request.department(),
                request.handlers(), request.expectedHandlers(), userId)) {
            notifier.queueAssignmentNotices();
        }
        return Map.of("status", "SAVED");
    }

    public record FindingHandlersRequest(String expectedDepartment, List<String> expectedHandlers, List<String> handlers) {}

    @GetMapping("/versions/{versionId}/findings/{findingId}/board-handler-sources")
    public Map<String, List<PptAnomalyService.BoardHandlerSourcePerson>> findingBoardHandlerSources(
            @PathVariable long versionId, @PathVariable long findingId, @RequestParam String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.findingBoardHandlerSources(versionId, findingId, department, userId);
    }

    /** 仅更新事项经办人，并触发调整通知处理。 */
    @PutMapping("/versions/{versionId}/findings/{findingId}/handlers")
    public Map<String, String> adjustFindingHandlers(@PathVariable long versionId, @PathVariable long findingId,
            @RequestBody FindingHandlersRequest request,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (service.adjustFindingHandlers(versionId, findingId, request.expectedDepartment(), request.expectedHandlers(),
                request.handlers(), userId)) {
            notifier.queueAssignmentNotices();
        }
        return Map.of("status", "SAVED");
    }

    /** 执行事项删除并保留历史数据。 */
    @DeleteMapping("/versions/{versionId}/findings/{findingId}")
    public Map<String, String> deleteFinding(@PathVariable long versionId, @PathVariable long findingId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        service.deleteFinding(versionId, findingId, userId);
        return Map.of("status", "DELETED");
    }

    /** 按识别序号查询指定版本的事项。 */
    @GetMapping("/versions/{versionId}/findings")
    public List<PptAnomalyModels.Finding> findings(@PathVariable long versionId,
            @RequestParam(required = false) String recordOwner,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (recordOwner != null) {
            if (!userId.equals(recordOwner) && !canViewAllFeedback(userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有查看此反馈记录的权限");
            }
            return service.recordFindings(versionId, recordOwner, userId);
        }
        return service.overview(versionId, null, userId, canViewAllFeedback(userId));
    }

    /** 反馈详情页的本人事项、部门事项和板块联系人目录。 */
    public record FeedbackDirectory(String fileName, String materialMailLabel, boolean archived, List<String> departments,
            List<PptAnomalyModels.Finding> assigned, List<PptAnomalyModels.Finding> departmentFindings,
            List<PptAnomalyModels.Finding> myPending, List<PptAnomalyModels.Finding> myAssigned,
            Map<Integer, String> originalTitles,
            Map<Long, PptAnomalyService.BoardContact> contacts,
            Map<Long, List<PptAnomalyService.FeedbackHandler>> handlers,
            Map<Long, List<PptAnomalyService.FeedbackEditor>> feedbackEditors, boolean canDownloadOriginal,
            boolean departmentViewOnly, LocalDateTime notificationSentAt,
            String viewerId, Map<Long, List<String>> completedHandlers, String titleHandlerMaterialType,
            Map<Long, List<PptDetailService.View>> details, boolean canEditDetails) {}

    /** 汇总反馈记录事项、可见事项、登录人的待反馈事项及板块联系人。 */
    @GetMapping("/versions/{versionId}/feedback-directory")
    public FeedbackDirectory feedbackDirectory(@PathVariable long versionId,
            @RequestParam(required = false) String recordOwner,
            @RequestParam(required = false) String department,
            @RequestParam(defaultValue = "true") boolean includeOriginalTitles,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        var scope = feedbackScope(versionId, recordOwner, department, userId, true);
        return feedbackDirectory(versionId, includeOriginalTitles, userId, recordOwner, scope);
    }

    /** 读取当前账号可见的反馈目录和事项范围。 */
    private FeedbackDirectory feedbackDirectory(long versionId, boolean includeOriginalTitles,
                                                String userId, String recordOwner, FeedbackScope scope) {
        var assigned = scope.assigned();
        var departmentFindings = scope.departmentFindings();
        var handlers = service.feedbackHandlers(versionId, assigned, departmentFindings);
        var completed = service.completedFeedbackHandlers(handlers.keySet());
        var notificationDepartments = scope.departments().isEmpty()
                ? departmentFindings.stream().flatMap(finding -> finding.departments().stream()).distinct().toList()
                : scope.departments();
        var material = service.feedbackMaterial(versionId);
        return new FeedbackDirectory(scope.fileName(), material.mailLabel(), material.archived(),
                scope.departments(), assigned, departmentFindings, scope.myPending().stream()
                        .filter(item -> !completed.getOrDefault(item.id(), List.of())
                                .contains(recordOwner == null ? userId : recordOwner))
                        .toList(), scope.myAssigned(),
                includeOriginalTitles ? service.originalSlideTitles(versionId, departmentFindings) : Map.of(),
                service.feedbackContacts(versionId, assigned, departmentFindings),
                handlers, service.feedbackEditors(versionId, handlers),
                service.canDownloadOriginal(versionId, userId), scope.departmentViewOnly(),
                service.latestAnalysisNotificationAt(versionId, notificationDepartments), userId, completed,
                service.titleHandlerMaterialType(versionId),
                results.directoryDetails(versionId, departmentFindings, scope.detailDepartments()),
                scope.canEditDetails());
    }

    private record FeedbackScope(String fileName, boolean admin, List<String> departments, List<PptAnomalyModels.Finding> assigned,
                                 List<PptAnomalyModels.Finding> departmentFindings,
                                 List<PptAnomalyModels.Finding> myPending, List<PptAnomalyModels.Finding> myAssigned,
                                 boolean departmentViewOnly, boolean canEditDetails, java.util.Set<String> detailDepartments) {}

    /** 计算登录用户、共享部门链接和筛选条件共同允许的反馈范围。 */
    private FeedbackScope feedbackScope(long versionId, String recordOwner, String department, String userId,
                                        boolean allowDepartmentView) {
        requireUser(userId);
        var memberships = productDepartments(userId, people);
        boolean canEditDetails = memberships.contains("杭州产品部");
        boolean canViewAll = hasProductAccess(memberships);
        if (recordOwner != null && !userId.equals(recordOwner) && !canViewAll) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有查看此反馈记录的权限");
        }
        String fileName = service.versionFileName(versionId);
        var person = service.ledgerPerson(recordOwner == null ? userId : recordOwner);
        List<String> departments = person == null ? List.of() : person.depts();
        String ownerId = recordOwner == null ? userId : recordOwner;
        boolean departmentLink = allowDepartmentView && recordOwner == null && !canViewAll
                && service.isSharedDepartmentNotification(versionId, department);
        var findings = departmentLink
                ? service.directoryFindings(versionId, ownerId, userId, false, department)
                : service.directoryFindings(versionId, ownerId, userId, canViewAll);
        var visible = findings.visible();
        var assigned = findings.assigned();
        var visibleDepartments = new LinkedHashSet<>(departments);
        if (!canViewAll) {
            assigned.forEach(item -> visibleDepartments.addAll(item.departments()));
        }
        var assignedIds = assigned.stream().map(PptAnomalyModels.Finding::id).collect(Collectors.toSet());
        var departmentFindings = departmentLink || ((recordOwner == null || department != null) && canViewAll) ? visible
                : visibleDepartments.isEmpty() ? assigned : visible.stream()
                .filter(finding -> assignedIds.contains(finding.id())
                        || finding.departments().stream().anyMatch(visibleDepartments::contains)).toList();
        boolean departmentViewOnly = departmentLink && !canViewAll && !visibleDepartments.contains(department);
        if (department != null) {
            if (!departmentLink && !canViewAll && !visibleDepartments.contains(department)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有查看该部门反馈的权限");
            }
            assigned = assigned.stream().filter(item -> item.departments().contains(department)).toList();
            departmentFindings = departmentFindings.stream().filter(item -> item.departments().contains(department)).toList();
        }
        var myAssignmentIds = findings.myIds();
        var myAssigned = departmentFindings.stream()
                .filter(item -> myAssignmentIds.contains(item.id())).toList();
        var myPending = myAssigned.stream()
                .filter(item -> "PENDING_FEEDBACK".equals(item.status())).toList();
        // 多部门事项的经办权限不能自动扩展到其他部门的 Excel 内容。
        var detailDepartments = new LinkedHashSet<>(departments);
        assigned.stream().filter(item -> item.departments().size() == 1)
                .forEach(item -> detailDepartments.addAll(item.departments()));
        if (department != null) {
            if (departmentLink || canViewAll) detailDepartments.add(department);
            detailDepartments.retainAll(List.of(department));
        }
        return new FeedbackScope(fileName, canViewAll,
                department == null ? List.copyOf(visibleDepartments) : List.of(department), assigned, departmentFindings,
                myPending, myAssigned, departmentViewOnly, canEditDetails,
                canViewAll && department == null ? null : detailDepartments);
    }

    /** 按所选可见范围导出分析 Word，并使用对应部门命名。 */
    @GetMapping("/versions/{versionId}/feedback-directory/word")
    public ResponseEntity<byte[]> exportFeedback(@PathVariable long versionId,
            @RequestParam(required = false) String recordOwner,
            @RequestParam(required = false) String department,
            @RequestParam(defaultValue = "mine") String scope,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        var directory = feedbackScope(versionId, recordOwner, department, userId, false);
        var items = switch (scope) {
            case "mine" -> directory.assigned();
            case "pending" -> directory.myPending();
            case "myAssigned" -> directory.myAssigned();
            case "all" -> directory.departmentFindings();
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的导出范围");
        };
        var ids = items.stream().map(PptAnomalyModels.Finding::id).collect(Collectors.toSet());
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有可导出的反馈事项");
        var report = results.generateFeedbackDirectoryWord(versionId, ids, userId, directory.admin());
        String departmentLabel = department;
        // 无显式部门筛选时，只从已通过访问校验的导出事项提取文件名后缀。
        if (departmentLabel == null || departmentLabel.isBlank()) {
            var departments = items.stream().flatMap(item -> item.departments().stream()).distinct().toList();
            departmentLabel = departments.size() == 1 ? departments.get(0) : "多部门";
        }
        return PptResultController.wordResponse(report, writer, userId, departmentLabel);
    }

    public record FeedbackNotification(List<String> to, List<String> cc) {}

    /** 校验发信人与收件人后，发送带分析附件的手动通知。 */
    @PostMapping("/versions/{versionId}/feedback-directory/notify")
    public ResponseEntity<Void> notifyFeedback(@PathVariable long versionId, @RequestParam(required = false) String recordOwner,
            @RequestParam String department,
            @RequestBody FeedbackNotification request,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (!canViewAllFeedback(userId) && !service.recordDepartments(userId, false).contains(department)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有发送该部门反馈结果的权限");
        }
        var scope = feedbackScope(versionId, recordOwner, department, userId, false);
        if (scope.assigned().isEmpty() && scope.departmentFindings().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有可通知的反馈事项");
        }
        var to = recipientIds(request.to());
        var cc = recipientIds(request.cc()).stream().filter(id -> !to.contains(id)).toList();
        if (to.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择收件人");
        var recipients = java.util.stream.Stream.concat(to.stream(), cc.stream()).toList();
        var known = people.selectByUserIds(recipients).stream().map(DeveloperPlPersonInfo::getUserId)
                .collect(Collectors.toSet());
        if (recipients.stream().anyMatch(id -> !known.contains(id) && service.ledgerPerson(id) == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "名单中有无法识别的人员");
        }
        try {
            boolean originalAttached = notifier.sendManual(versionId, department, to, cc, userId);
            return ResponseEntity.noContent().header("X-Ppt-Original-Attached", Boolean.toString(originalAttached)).build();
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(PptAnomalyController.class)
                    .error("反馈结果通知失败，版本 {}，部门 {}", versionId, department, failure);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "通知发送失败，请重试", failure);
        }
    }

    /** 清理并去重收件人认证号，保留输入顺序。 */
    static List<String> recipientIds(List<String> ids) {
        if (ids == null) return List.of();
        return ids.stream().filter(Objects::nonNull).map(String::strip)
                .filter(id -> !id.isEmpty()).distinct().toList();
    }

    /** 创建例会材料批次并记录上传用户。 */
    @PostMapping("/batches")
    public Batch createBatch(@RequestBody Map<String, String> body,
                             @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.createBatch(body.get("name"), userId);
    }

    /**
     * 按材料管理权限归档或恢复批次，归档时取消待发的自动完成邮件。
     * @param batchId 材料批次主键
     * @param archived 目标归档状态
     * @param userId 当前登录用户
     * @return 保存后的归档状态，权限不足或批次不存在时返回错误
     */
    @PutMapping("/batches/{batchId}/archive")
    public Map<String, Boolean> setBatchArchived(@PathVariable long batchId, @RequestParam boolean archived,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        service.setBatchArchived(batchId, archived);
        return Map.of("archived", archived);
    }

    /** 删除批次及其关联材料、事项和通知数据。 */
    @DeleteMapping("/batches/{batchId}")
    public Map<String, Boolean> deleteBatch(@PathVariable long batchId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        service.deleteBatch(batchId);
        return Map.of("deleted", true);
    }

    /** 查询材料批次列表。 */
    @GetMapping("/batches")
    public List<Batch> batches(
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.listBatches();
    }

    /** 汇总各批次最新版本、文件名称及识别状态。 */
    @GetMapping("/batch-summaries")
    public List<PptAnomalyModels.BatchSummary> batchSummaries(
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.batchSummaries();
    }

    /**
     * 预览材料上传页的催办文案。
     * @param versionId 所选材料版本 ID
     * @param userId 当前会话账号，须具有材料管理权限
     * @return 可编辑的催办文字，无待办时文字为空
     */
    @GetMapping("/versions/{versionId}/feedback-reminder-text")
    public Map<String, String> feedbackReminderText(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return Map.of("text", service.feedbackReminderText(versionId));
    }

    /** 按版本和原行位置修改明细，返回保存的正文。仅杭州产品部登录人可写，内容过期返回冲突。 */
    @PutMapping("/versions/{versionId}/details/line")
    public Map<String, String> editDetail(@PathVariable long versionId, @RequestBody PptDetailService.Edit edit,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) throws java.io.IOException {
        requireUser(userId);
        if (!productDepartments(userId, people).contains("杭州产品部"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅杭州产品部可编辑明细");
        return Map.of("text", details.edit(versionId, edit));
    }

    /** 为已识别版本导入 Excel，按预期修订号和可选确认码返回统计或预检结果，冲突时拒绝写入。 */
    @PostMapping(value = "/versions/{versionId}/details", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public PptDetailService.Result uploadDetails(@PathVariable long versionId, @RequestPart MultipartFile file,
            @RequestParam long revision, @RequestParam(required = false) String confirmation,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) throws java.io.IOException {
        requireUser(userId);
        return details.upload(versionId, userId, file, revision, confirmation);
    }

    /** 向当前版本管理人返回最新成功导入的 Excel 原件，无文件时返回 404。 */
    @GetMapping("/versions/{versionId}/details/file")
    public ResponseEntity<byte[]> downloadDetails(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) throws java.io.IOException {
        requireUser(userId);
        var file = details.download(versionId, userId);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.name(), StandardCharsets.UTF_8).build().toString()).body(file.bytes());
    }

    /** 在当前用户权限范围内下载 PPT 原件。 */
    @GetMapping("/versions/{versionId}/file")
    public ResponseEntity<Resource> download(@PathVariable long versionId, @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        if (!service.canDownloadOriginal(versionId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有下载此 PPT 原件的权限");
        }
        var file = service.originalFile(versionId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.name(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(file.resource());
    }

    /** 接收 PPT 原件并创建批次内的新版本。 */
    @PostMapping(value = "/batches/{batchId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Version upload(@PathVariable long batchId, @RequestPart("file") MultipartFile file,
                          @RequestParam(required = false) String versionName,
                          @RequestParam(required = false) String newsUrl,
                          @RequestParam(required = false) String detailUrl,
                          @RequestParam(defaultValue = "false") boolean cloudDocFeedback,
                          @RequestPart(value = "contactImage", required = false) MultipartFile contactImage,
                          @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.uploadVersion(batchId, file, versionName, userId, newsUrl, detailUrl, contactImage, cloudDocFeedback);
    }

    /** 按版本号倒序查询批次中的材料版本。 */
    @GetMapping("/batches/{batchId}/versions")
    public List<Version> versions(@PathVariable long batchId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.listVersions(batchId);
    }

    /** 按用户权限读取版本事项，并按需筛选部门。 */
    @GetMapping("/versions/{versionId}/departments/{department}/overview")
    public List<PptAnomalyModels.Finding> overview(@PathVariable long versionId, @PathVariable String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.overview(versionId, department, userId);
    }

    /** 读取指定版本和页码的页面元数据。 */
    @GetMapping("/versions/{versionId}/slides/{pageNo}")
    public PptAnomalyModels.Slide slide(@PathVariable long versionId, @PathVariable int pageNo,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.feedbackSlide(versionId, pageNo, userId, canViewAllFeedback(userId));
    }

    /** 接收 JSON 格式的反馈判断与说明并保存。 */
    @PutMapping(value = "/findings/{findingId}/feedback", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> feedback(@PathVariable long findingId, @RequestBody FeedbackRequest request,
                                        @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        String findingStatus = service.saveFeedback(findingId, request, userId);
        return Map.of("status", "SAVED", "findingStatus", findingStatus);
    }

    public record CompleteFeedbackRequest(String baseRevision) {}

    /** 按经办人及当前反馈权限确认完成事项反馈。 */
    @PutMapping("/findings/{findingId}/feedback-completion")
    public Map<String, String> completeFeedback(@PathVariable long findingId, @RequestBody CompleteFeedbackRequest request,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        String status = service.completeFeedback(findingId, request.baseRevision(), userId, canViewAllFeedback(userId));
        return Map.of("findingStatus", status);
    }

    /** 返回权限范围内的 PPT 页面预览图片。 */
    @GetMapping(value = "/versions/{versionId}/slides/{pageNo}/preview", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<Resource> preview(@PathVariable long versionId, @PathVariable int pageNo,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                .body(service.slidePreview(versionId, pageNo, userId, canViewAllFeedback(userId), department));
    }

    /** 接收包含图片附件的反馈提交并保存反馈状态。 */
    @PutMapping(value = "/findings/{findingId}/feedback", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, String> feedbackWithFiles(@PathVariable long findingId,
            @RequestParam String judgement, @RequestParam String explanation,
            @RequestParam(required = false) String baseRevision,
            @RequestParam(required = false) String handler,
            @RequestPart("attachments") List<MultipartFile> attachments,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        String findingStatus = service.saveFeedback(findingId, new FeedbackRequest(judgement, explanation, baseRevision, handler),
                attachments, userId);
        return Map.of("status", "SAVED", "findingStatus", findingStatus);
    }

    /** 保存指定事项的纯文本或表格反馈，可同时标记完成。 */
    @PutMapping(value = "/findings/{findingId}/feedback-save", consumes = MediaType.APPLICATION_JSON_VALUE)
    public PptAnomalyService.FeedbackSaveResult saveFindingFeedbackJson(@PathVariable long findingId,
            @RequestBody byte[] submission,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return service.saveFindingFeedback(findingId, service.readFindingFeedbackSubmission(submission),
                List.of(), userId, canViewAllFeedback(userId));
    }

    /** 保存指定事项的反馈及按栏位顺序提交的附件，可同时标记完成。 */
    @PutMapping(value = "/findings/{findingId}/feedback-save", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public PptAnomalyService.FeedbackSaveResult saveFindingFeedback(@PathVariable long findingId,
            @RequestPart("submission") byte[] submission,
            @RequestPart(value = "attachments", required = false) List<MultipartFile> attachments,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        // 使用应用的 JSON 解析器处理上传字段，兼容已有客户端发送的 JSON 表单部件。
        return service.saveFindingFeedback(findingId, service.readFindingFeedbackSubmission(submission),
                attachments == null ? List.of() : attachments, userId, canViewAllFeedback(userId));
    }

    /** 校验附件与反馈记录的关联及访问权限后读取图片。 */
    @GetMapping("/findings/{findingId}/feedback-attachments/{name}")
    public ResponseEntity<Resource> feedbackAttachment(@PathVariable long findingId, @PathVariable String name,
            @RequestParam(required = false) String department,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireUser(userId);
        return feedbackImage(service.feedbackAttachment(findingId, name, userId, canViewAllFeedback(userId)
                || service.isSharedDepartmentFinding(findingId, department)), name);
    }

    /** 校验反馈附件的版本、事项与访问权限后返回图片。 */
    private ResponseEntity<Resource> feedbackImage(Resource file, String name) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "private, no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(name.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG)
                .body(file);
    }

    /** 校验当前请求具有已认证用户身份。 */
    static void requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录");
        }
    }

    /** 读取已上传版本的页面归属及联系人配置，供导入确认。 */
    @PostMapping("/versions/{versionId}/import-review")
    public PptAnomalyService.ImportReview reviewImport(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.reviewImport(versionId, userId);
    }

    /** 确认页面分派后执行规则识别并返回版本状态。 */
    @PutMapping("/versions/{versionId}/import-review")
    @Transactional(GaussConfig.TX_NAME)
    public Map<String, String> confirmImport(@PathVariable long versionId,
            @RequestBody List<PptAnomalyService.ImportAssignment> assignments,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        service.confirmConfiguredImport(versionId, userId, assignments);
        ruleEngine.analyze(versionId);
        return Map.of("status", "ANALYZED");
    }

    /** 解析上传的 PPT 并返回页面归属预览。 */
    @PostMapping(value = "/imports/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public PptAnomalyService.ImportReview previewImport(@RequestParam(required = false) Long batchId,
            @RequestPart("file") MultipartFile file,
            @RequestPart(value = "previewPdf", required = false) MultipartFile previewPdf,
            @RequestParam(value = "materialType", required = false) String materialType,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.previewImport(batchId, file, previewPdf, materialType);
    }

    /** 按核对页当前标题重新计算指定页的规则命中。 */
    @PostMapping(value = "/imports/preview-recognition", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public PptAnomalyService.ImportRecognitionPreview previewImportRecognition(
            @RequestPart(value = "file", required = false) MultipartFile file,
            @RequestParam(value = "versionId", required = false) Long versionId,
            @RequestParam("pageNo") int pageNo, @RequestParam("title") String title,
            @RequestParam(value = "materialType", required = false) String materialType,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.previewImportRecognition(file, versionId, pageNo, title, userId, materialType);
    }

    /** 导入确认时按需生成高清原页，不保存版本或触发通知。 */
    @PostMapping(value = "/imports/preview-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.IMAGE_PNG_VALUE)
    /** 渲染导入确认页需要显示的 PPT 预览图。 */
    public ResponseEntity<byte[]> previewImportImage(@RequestPart(value = "file", required = false) MultipartFile file,
            @RequestPart(value = "previewPdf", required = false) MultipartFile previewPdf,
            @RequestParam(value = "versionId", required = false) Long versionId,
            @RequestParam("pageNo") int pageNo,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(service.previewImportImage(file, previewPdf, versionId, pageNo, userId));
    }

    /** 材料上传人补传或替换同页数 PDF，立即用于各处页面预览。 */
    @PostMapping(value = "/versions/{versionId}/preview-pdf", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadPreviewPdf(@PathVariable long versionId,
            @RequestPart("previewPdf") MultipartFile previewPdf,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return Map.of("status", "SAVED", "pageCount", service.savePreviewPdf(versionId, previewPdf, userId));
    }

    /** 保存上传原件、确认页面分派并完成识别。 */
    @PostMapping(value = "/imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Transactional(GaussConfig.TX_NAME)
    public Version saveImport(@RequestParam(required = false) Long batchId,
            @RequestParam(required = false) String batchName,
            @RequestParam(required = false) String materialType,
            @RequestParam(required = false) String versionName,
            @RequestPart("file") MultipartFile file,
            @RequestPart(value = "previewPdf", required = false) MultipartFile previewPdf,
            @RequestParam(required = false) String newsUrl,
            @RequestParam(required = false) String detailUrl,
            @RequestParam(defaultValue = "false") boolean cloudDocFeedback,
            @RequestPart(value = "contactImage", required = false) MultipartFile contactImage,
            @RequestPart("assignments") List<PptAnomalyService.ImportAssignment> assignments,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        if (batchId == null) {
            if (batchName == null || batchName.isBlank() || batchName.length() > 255) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入批次名称");
            }
            batchId = service.createBatch(batchName.strip(), userId, materialType).id();
        } else if (materialType != null && !materialType.isBlank()) {
            // A selected type on a later version becomes the batch's current type.
            service.updateBatchMaterialType(batchId, materialType.strip());
        }
        Version version = service.uploadVersion(batchId, file, versionName, userId, newsUrl, detailUrl, contactImage, cloudDocFeedback);
        if (previewPdf != null) service.savePreviewPdf(version.id(), previewPdf, userId);
        service.confirmConfiguredImport(version.id(), userId, assignments);
        ruleEngine.analyze(version.id());
        return new Version(version.id(), version.batchId(), version.versionNo(), version.versionName(),
                version.fileName(), "ANALYZED", version.uploadedAt(), version.uploadedBy(), null, 0);
    }

    /** 确认参数，包含预览修订和操作人勾选重新确认的事项键。 */
    public record ReRecognitionRequest(String revision, List<String> reopenKeys) {}

    /** 计算重识别差异供材料管理人核对。 */
    @PostMapping("/versions/{versionId}/re-recognition/preview")
    public PptReRecognition.Preview previewReRecognition(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.previewReRecognition(versionId, userId);
    }

    /** 校验预览修订并将差异应用到原材料版本。 */
    @PutMapping("/versions/{versionId}/re-recognition")
    public PptReRecognition.Preview confirmReRecognition(@PathVariable long versionId,
            @RequestBody ReRecognitionRequest request,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        return service.confirmReRecognition(versionId, userId, request.revision(), request.reopenKeys());
    }

    /** 按标题和正文部门关键词识别事项、分配经办人并触发通知。 */
    @PostMapping("/versions/{versionId}/analyze")
    public Map<String, Object> analyze(@PathVariable long versionId,
            @SessionAttribute(name = AuthController.SESSION_USER, required = false) String userId) {
        requireProductDepartment(userId, people);
        service.requireVersionManager(versionId, userId);
        try {
            return Map.of("status", "ANALYZED", "findingCount", ruleEngine.analyze(versionId));
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            service.markAnalysisFailed(versionId);
            throw e;
        }
    }
}
