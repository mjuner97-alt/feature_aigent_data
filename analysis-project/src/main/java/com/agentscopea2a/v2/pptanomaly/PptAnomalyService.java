package com.agentscopea2a.v2.pptanomaly;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptNotificationType;
import com.agentscopea2a.config.datasource.GaussConfig;

import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Batch;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.FeedbackRequest;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Finding;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Slide;
import com.agentscopea2a.v2.pptanomaly.PptAnomalyModels.Version;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import com.agentscopea2a.v2.auth.entity.DeveloperPlPersonInfo;
import com.agentscopea2a.v2.auth.service.AdminRoleService;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.core.io.FileSystemResource;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Semaphore;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.Locale;

/** 例会材料服务，处理配置权限、部门督办关系、批次导入、页面解析和反馈。 */
@Service
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptAnomalyService {
    /** 汇总各批次最新版本、文件名称及识别状态。 */
    public List<PptAnomalyModels.BatchSummary> batchSummaries() {
        return persistence.batchSummaries();
    }

    /**
     * 按部门生成可复制的催办文字，不发送通知。
     * @param versionId 选中批次的已识别版本 ID
     * @return 每部门一行的文案，无待办时返回空串
     */
    public String feedbackReminderText(long versionId) {
        var counts = persistence.pendingFeedbackCounts(versionId);
        var directory = ledgerPeople(counts.stream().map(PptAnomalyMapper.PendingCount::recipient).toList());
        return formatReminderText(counts, directory);
    }

    /** 保留查询返回的部门与经办人顺序，目录中缺失的人员用账号标识。 */
    static String formatReminderText(List<PptAnomalyMapper.PendingCount> counts, Map<String, DirectoryPerson> directory) {
        var groups = new LinkedHashMap<String, List<PptAnomalyMapper.PendingCount>>();
        for (var count : counts) {
            groups.computeIfAbsent(count.department(), key -> new ArrayList<>()).add(count);
        }
        var lines = new ArrayList<String>();
        groups.forEach((department, rows) -> {
            // 按人次合计，让部门总数与每个人括号内的数量之和一致。
            long total = rows.stream().mapToLong(PptAnomalyMapper.PendingCount::pending).sum();
            var line = new StringBuilder(department).append("有").append(total).append("项待反馈补充");
            for (var row : rows) {
                var person = directory.get(row.recipient().strip());
                line.append(" @").append(person == null ? row.recipient() : person.name().strip())
                        .append("（").append(row.pending()).append("）");
            }
            lines.add(line.toString());
        });
        return String.join("\n", lines);
    }
    /** 读取材料类型的忽略规则。 */
    public List<PptAnomalyMapper.MaterialIgnoreRule> materialIgnoreRules(String materialType) {
        return materialType == null || materialType.isBlank() ? List.of() : persistence.materialIgnoreRules(materialType.strip());
    }
    /** 在同一修改操作中替换材料类型的全部忽略规则。 */
    @Transactional(GaussConfig.TX_NAME)
    public void replaceMaterialIgnoreRules(String materialType, List<PptAnomalyMapper.MaterialIgnoreRule> rules) {
        if (materialType == null || materialType.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "材料类型不能为空");
        persistence.deleteMaterialIgnoreRules(materialType.strip());
        if (rules == null) return;
        for (var rule : rules) if (rule.ruleValue() != null && !rule.ruleValue().isBlank())
            persistence.insertMaterialIgnoreRule(new PptAnomalyMapper.MaterialIgnoreRule(0, materialType.strip(), rule.ruleType(), rule.ruleValue().strip(), rule.ruleScope(), rule.enabled()));
    }
    private final PptAnomalyMapper persistence;
    private final ObjectMapper mapper;
    private final DeveloperPlPersonInfoMapper people;
    private final AdminRoleService adminRoleService;
    private final PptFeedbackNotifier notifier;
    // 带此版本标记的说明保存为 JSON，内容同时包含用户说明和附件文件名索引。
    private static final String ATTACHMENT_PREFIX = "ppt-feedback-files:v1\n";
    private static final String FEEDBACK_HTML_PREFIX = "ppt-feedback-html:v1\n";
    private static final int MAX_FEEDBACK_BYTES = 16 * 1024;
    private static final int MAX_ATTACHMENT_BYTES = 2 * 1024 * 1024;
    // 兼容读取早期写入 data/ppt-anomaly 的原件路径。
    private static final Path LEGACY_STORAGE = Path.of("data/ppt-anomaly").toAbsolutePath().normalize();
    // 统一存储根目录来自通用 workspace，原件、预览和反馈截图使用不同子目录。
    private final Path storageDir;
    private final Semaphore previewRenderer = new Semaphore(1, true);
    private final PptPdfPreview pdfPreviews = new PptPdfPreview();
    private final PptFeedbackLayout feedbackLayout;
    private final PptHandlerInheritance handlerInheritance;
    /** 注入配置持久化、人员台账及系统角色服务，解析材料存储目录。 */
    public PptAnomalyService(PptAnomalyMapper persistence, ObjectMapper mapper, DeveloperPlPersonInfoMapper people,
                             AdminRoleService adminRoleService, PptFeedbackNotifier notifier,
                             @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}/ppt-anomaly") String storageDir) {
        this.persistence = persistence;
        this.mapper = mapper;
        this.feedbackLayout = new PptFeedbackLayout(mapper);
        this.handlerInheritance = new PptHandlerInheritance(persistence, mapper);
        this.people = people;
        this.adminRoleService = adminRoleService;
        this.notifier = notifier;
        this.storageDir = Path.of(storageDir).toAbsolutePath().normalize();
    }

    /** 创建例会材料批次并记录上传用户。 */
    @Transactional(GaussConfig.TX_NAME)
    public Batch createBatch(String name, String userId) {
        return createBatch(name, userId, null);
    }
    /** 校验材料类型与批次名称后登记新批次。 */
    @Transactional(GaussConfig.TX_NAME)
    public Batch createBatch(String name, String userId, String materialType) {
        if (name == null || name.isBlank() || name.strip().length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入批次名称");
        }
        name = name.strip();
        persistence.lockBatchCreation();
        if (persistence.batchNameExists(name)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "批次名称已存在，请更换名称或选择已有批次");
        }
        long id = createBatchKey(name, userId, materialType);
        return new Batch(id, name, userId, LocalDateTime.now());
    }

    /** 写入批次记录并读取数据库生成的主键。 */
    private long createBatchKey(String name, String userId, String materialType) {
        var row = new java.util.HashMap<String,Object>();
        row.put("name", name); row.put("user", userId); row.put("materialType", materialType);
        persistence.createBatch(row);
        return ((Number) row.get("id")).longValue();
    }

    /** 读取例会材料批次列表。 */
    public List<Batch> listBatches() {
        return persistence.batches();
    }
    /** 更新批次当前使用的材料类型。 */
    public void updateBatchMaterialType(long batchId, String materialType) {
        persistence.updateBatchMaterialType(batchId, materialType);
    }

    /** 读取批次已保存的材料类型，供导入预览缺少类型参数时兜底。 */
    private String resolveMaterialType(Long batchId, String materialType) {
        if (materialType != null && !materialType.isBlank()) return materialType.strip();
        return batchId == null ? null : persistence.batchMaterialType(batchId);
    }

    /**
     * 更新整个批次的归档状态，归档时同步撤销待发的自动完成邮件。
     * @param batchId 材料批次主键
     * @param archived true 归档，false 恢复后续自动通知
     * @throws ResponseStatusException 批次不存在时返回 404
     */
    @Transactional(GaussConfig.TX_NAME)
    public void setBatchArchived(long batchId, boolean archived) {
        if (persistence.lockBatch(batchId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "材料批次不存在");
        }
        // 与删除批次采用相同锁顺序，等待反馈入队和发送事务结束，再原子切换状态。
        persistence.lockBatchVersions(batchId);
        persistence.setBatchArchived(batchId, archived);
        if (archived) persistence.cancelBatchCompletionReports(batchId);
    }

    /**
     * 在独立批次事务内归档到期材料并撤销待发完成通知。
     * @param batchId 扫描得到的批次主键
     * @param now 本轮扫描的北京时间
     */
    @Transactional(GaussConfig.TX_NAME)
    public void archiveBatchIfDue(long batchId, LocalDateTime now) {
        // 与人工归档保持同一加锁顺序，避免与上传和发送事务交错。
        if (persistence.lockBatch(batchId) == null) return;
        persistence.lockBatchVersions(batchId);
        if (persistence.archiveBatchIfDue(batchId, now) > 0) {
            persistence.cancelBatchCompletionReports(batchId);
        }
    }

    /** 删除批次及其关联材料、事项和通知数据。 */
    @Transactional(GaussConfig.TX_NAME)
    public void deleteBatch(long batchId) {
        if (persistence.lockBatch(batchId) == null) {
            return;
        }
        persistence.lockBatchVersions(batchId);
        persistence.lockBatchFindings(batchId);
        persistence.deleteBatchFeedbackNotices(batchId);
        persistence.deleteBatchFindingFeedback(batchId);
        persistence.deleteBatchAssignmentChanges(batchId);
        persistence.deleteBatchFindings(batchId);
        persistence.deleteBatchSlides(batchId);
        persistence.deleteBatchMailRecords(batchId);
        persistence.deleteBatchDetailLinks(batchId);
        var detailPaths = persistence.detailPaths(batchId);
        if (!detailPaths.isEmpty()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 仅在批次删除提交后移除原表，回滚时保留文件。 */
                @Override public void afterCommit() {
                    detailPaths.forEach(path -> PptDetailService.remove(storageDir, path));
                }
            });
        }
        persistence.deleteBatchVersions(batchId);
        persistence.deleteBatch(batchId);
    }

    /** 保存 PPT 原件并创建独立版本，事务失败时清理本次写入文件。 */
    @Transactional(GaussConfig.TX_NAME)
    public Version uploadVersion(long batchId, MultipartFile file, String versionName, String userId) {
        return uploadVersion(batchId, file, versionName, userId, null, null, null, false);
    }

    /** 保存本次上传的原稿和通知选项，并创建独立材料版本。 */
    @Transactional(GaussConfig.TX_NAME)
    public Version uploadVersion(long batchId, MultipartFile file, String versionName, String userId,
                                 String newsUrl, String detailUrl, MultipartFile contactImage, boolean cloudDocFeedback) {
        String fileName = pptFileName(file);
        // 创建版本前取得批次锁，避免并发上传分配相同版本号。
        if (persistence.lockBatch(batchId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "材料批次不存在");
        }
        var notificationConfig = persistence.materialNotificationConfig(batchId);
        var fields = notificationConfig == null ? PptNotificationExtras.Fields.NONE
                : PptNotificationExtras.Fields.fromMask(notificationConfig.fields());
        if (cloudDocFeedback && !fields.feedbackAddress()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前材料类型未启用云文档反馈");
        }
        PptNotificationExtras extras;
        try {
            extras = PptNotificationExtras.fromUpload(fields, newsUrl, detailUrl, contactImage);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }
        try {
            byte[] bytes = file.getBytes();
            PptxReader.checkFormat(new java.io.ByteArrayInputStream(bytes));
            String hash = sha256(bytes);
            int max = persistence.maxVersion(batchId);
            int versionNo = max + 1;
            String resolvedName = versionName == null || versionName.isBlank()
                    ? "v" + versionNo : versionName.trim();
            // 原件按批次和版本分目录，随机文件名与用户上传的原始文件名分开保存。
            Path dir = storageDir.resolve("batch-" + batchId).resolve("version-" + versionNo);
            Files.createDirectories(dir);
            Path pptx = dir.resolve(UUID.randomUUID() + ".pptx");
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /** 在事务回滚后清理本次写入的文件。 */
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            Files.deleteIfExists(pptx);
                        } catch (IOException e) {
                            org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class).warn("无法清理上传失败的 PPT 文件 {}", pptx, e);
                        }
                    }
                }
            });
            Files.write(pptx, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
            var uploadedAt = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
            var row = new java.util.HashMap<String,Object>(Map.of("batch", batchId, "number", versionNo,
                    "name", resolvedName, "file", fileName, "path", storageDir.relativize(pptx).toString().replace('\\', '/'),
                    "hash", hash, "user", userId, "uploadedAt", uploadedAt));
            row.put("notificationTypeId", notificationConfig == null ? null : notificationConfig.id());
            row.put("newsUrl", extras.newsUrl());
            row.put("detailUrl", extras.detailUrl());
            row.put("contactImageDataUrl", extras.contactImageDataUrl());
            row.put("cloudDocFeedback", cloudDocFeedback);
            // 数据库记录原始名称、相对路径和内容校验值，文件位于 workspace 持久化目录。
            persistence.createVersion(row);
            // 每次成功上传独立计时，重新识别和编辑反馈均不延长期限。
            persistence.scheduleBatchArchive(batchId, uploadedAt.plusHours(120));
            long versionId = ((Number) row.get("id")).longValue();
            return new Version(versionId, batchId, versionNo, resolvedName, fileName, "UPLOADED", uploadedAt, userId, null, 0);
        } catch (IOException e) {
            throw new IllegalStateException("保存 PPT 失败", e);
        }
    }

    /** 校验上传文件存在、文件名长度及 PPTX 扩展名。 */
    private static String pptFileName(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PPT 文件不能为空");
        String fileName = file.getOriginalFilename();
        if (fileName == null || fileName.length() > 512 || !fileName.toLowerCase(Locale.ROOT).endsWith(".pptx")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择 .pptx 文件");
        }
        return fileName;
    }

    /** 按批次查询历史材料版本。 */
    public List<Version> listVersions(long batchId) {
        return persistence.versions(batchId);
    }

    /** 计算用户可用于查询反馈记录的部门范围。 */
    List<String> recordDepartments(String userId, boolean productDepartment) {
        if (productDepartment) return null;
        var person = ledgerPerson(userId);
        return person == null ? List.of() : person.depts();
    }

    /** 按当前用户允许的部门返回材料通知历史。 */
    List<PptAnomalyMapper.FeedbackMailRecord> notificationRecords(long versionId, List<String> departments) {
        return persistence.feedbackMailRecords(versionId, departments);
    }

    public record SentMail(long id, String batchName, int versionNo, String fileName, String department,
                           String subject, List<String> to, List<String> cc, LocalDateTime sentAt,
                           PptNotificationType notificationType) {}
    public record SentMailPage(List<SentMail> rows, long total, Map<String, String> names,
                               List<PptAnomalyMapper.SentMailFilter> filters) {}

    /** 对可见的已发送通知按批次、版本和类别分页。 */
    SentMailPage sentMailPage(Long batchId, Long versionId, PptNotificationType notificationType, int page, int size,
                              List<String> departments, boolean includeFilters) {
        var rows = persistence.sentMailPage(batchId, versionId, notificationType, departments, size,
                        (long) (page - 1) * size).stream()
                .map(row -> new SentMail(row.id(), row.batchName(), row.versionNo(), row.fileName(), row.department(),
                        row.subject(), readList(row.toUsers()), readList(row.ccUsers()), row.sentAt(), row.notificationType()))
                .toList();
        var ids = rows.stream().flatMap(row -> java.util.stream.Stream.concat(row.to().stream(), row.cc().stream()))
                .filter(Objects::nonNull).distinct().toList();
        var names = new LinkedHashMap<String, String>();
        if (!ids.isEmpty()) {
            people.selectByUserIds(ids).stream().filter(person -> person.getName() != null && !person.getName().isBlank())
                    .forEach(person -> names.putIfAbsent(person.getUserId(), person.getName()));
        }
        return new SentMailPage(rows, persistence.countSentMails(batchId, versionId, notificationType, departments), names,
                includeFilters ? persistence.sentMailFilters(departments) : List.of());
    }

    /** 按当前用户汇总各版本的本人事项及待反馈数量。 */
    public List<PptAnomalyMapper.VersionWork> versionWork(String userId) {
        return persistence.versionWork(userId);
    }

    /** 反馈记录及接收人的姓名与部门展示信息。 */
    public record FeedbackRecord(PptAnomalyMapper.FeedbackRecordRow page, String recipientName, List<String> departments,
                                 String configurableTitle, Map<String, LocalDateTime> analysisNotificationTimes,
                                 LocalDateTime noFeedbackNotifiedAt, boolean pendingForMe) {}

    /**
     * 按材料上传时间筛选反馈任务并补充通知信息。
     * @param userId 当前登录账号
     * @param admin 是否可查看所有部门
     * @param recentWeek 是否限定为北京时间今天及前六天
     * @param mineOnly 是否仅保留本人待反馈事项，包含同一事项的共同经办人
     * @return 权限范围内的反馈记录和部门占位行
     */
    public List<FeedbackRecord> feedbackRecords(String userId, boolean admin, boolean recentWeek, boolean mineOnly) {
        var noticeColumns = persistence.feedbackNoticeColumns();
        var ownDepartments = recordDepartments(userId, admin);
        // 与上传时使用的时区一致，直接比较时间列以便数据库利用索引。
        var since = recentWeek ? LocalDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDate().minusDays(6).atStartOfDay() : null;
        var rows = persistence.feedbackRecords(userId, true, !noticeColumns.isEmpty(),
                noticeColumns.contains("notified_at"), since, mineOnly);
        var assignedDepartmentsByVersion = new HashMap<Long, Set<String>>();
        if (!admin) {
            for (var row : rows) {
                // 已退出的经办关系只用于查看该事项的原反馈，不扩大当前部门可见范围。
                if (row.findingId() != null && userId.equals(row.recipient()) && !"NOT_MATCHED".equals(row.status())) {
                    assignedDepartmentsByVersion.computeIfAbsent(row.versionId(), id -> new HashSet<>())
                            .addAll(readList(row.findingDepartments()));
                }
            }
        }
        var visible = new ArrayList<PptAnomalyMapper.FeedbackRecordRow>();
        for (var row : rows) {
            if (!admin && !userId.equals(row.recipient())) {
                var assignedDepartments = "NOT_MATCHED".equals(row.status()) ? Set.<String>of()
                        : assignedDepartmentsByVersion.getOrDefault(row.versionId(), Set.of());
                var departments = readList(row.findingDepartments()).stream()
                        .filter(name -> ownDepartments.contains(name) || assignedDepartments.contains(name)).toList();
                if (departments.isEmpty()) continue;
                row = new PptAnomalyMapper.FeedbackRecordRow(row.batchId(), row.batchName(), row.versionId(),
                        row.versionNo(), row.fileName(), row.recipient(), row.findingId(), row.pageNo(), row.title(),
                        row.section(), write(departments), row.status(), row.noticeKind(), row.notifiedAt(), row.feedbackAt(),
                        row.recipientCompleted());
            }
            visible.add(row);
        }
        var directory = ledgerPeople(visible.stream().map(PptAnomalyMapper.FeedbackRecordRow::recipient).toList());
        var versionIds = visible.stream().map(PptAnomalyMapper.FeedbackRecordRow::versionId).distinct().toList();
        var notificationTimes = new HashMap<Long, Map<String, PptAnomalyMapper.AnalysisNotificationTime>>();
        for (int start = 0; start < versionIds.size(); start += 500) {
            var batch = versionIds.subList(start, Math.min(start + 500, versionIds.size()));
            for (var time : persistence.analysisNotificationTimes(batch)) {
                notificationTimes.computeIfAbsent(time.versionId(), id -> new HashMap<>()).put(time.department(), time);
            }
        }
        var records = new ArrayList<FeedbackRecord>(visible.size());
        for (var row : visible) {
            var departments = readList(row.findingDepartments());
            var person = row.recipient() == null ? null : directory.get(row.recipient().strip());
            if (departments.isEmpty() && person != null) departments = person.depts();
            String title = row.title() == null ? "" : row.title().strip();
            String configurableTitle = admin && row.findingId() != null ? (title.isBlank() ? "未命名页面" : title) : null;
            // 只有本条反馈记录可见的责任部门可以返回通知时间。
            var available = notificationTimes.getOrDefault(row.versionId(), Map.of());
            var scopedTimes = new HashMap<String, LocalDateTime>();
            LocalDateTime noFeedbackNotifiedAt = null;
            for (String department : departments) {
                var name = department.strip();
                var time = available.get(name);
                if (time != null) {
                    // 仅收到无需反馈通知的部门没有分析结果时间，保留其独立的通知时间。
                    if (time.sentAt() != null) scopedTimes.put(name, time.sentAt());
                    // 配置部门占位行没有事项级送达记录，只采用该部门的无需反馈邮件时间。
                    if (row.findingId() == null) noFeedbackNotifiedAt = time.noFeedbackSentAt();
                }
            }
            // 多人经办时，部门尚未完成不代表当前登录人仍需反馈。
            boolean pendingForMe = userId.equals(row.recipient()) && "PENDING_FEEDBACK".equals(row.status())
                    && !Boolean.TRUE.equals(row.recipientCompleted());
            records.add(new FeedbackRecord(row, person == null ? null : person.name(), departments, configurableTitle,
                    scopedTimes, noFeedbackNotifiedAt, pendingForMe));
        }
        return records;
    }

    /** 解析通知所指事项在最新已识别版本中的对应位置。 */
    public PptAnomalyMapper.LatestFeedbackLink latestFeedbackLink(long versionId, Long findingId, String userId) {
        var link = persistence.latestFeedbackLink(versionId, findingId, userId, isFeedbackManager(userId));
        if (link == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "反馈链接不可用");
        return link;
    }

    /** 汇总指定版本在可见部门内最近一次分析通知的时间。 */
    LocalDateTime latestAnalysisNotificationAt(long versionId, List<String> departments) {
        return departments.isEmpty() ? null : persistence.latestAnalysisNotificationAt(versionId, departments);
    }

    /** 判断部门是否曾收到支持打开共享反馈页的通知。 */
    boolean isSharedDepartmentNotification(long versionId, String department) {
        return department != null && !department.isBlank()
                && persistence.hasSentDepartmentNotification(versionId, department);
    }

    /** 将反馈链接定位到其原始材料版本。 */
    PptAnomalyMapper.LatestFeedbackLink originalFeedbackLink(long versionId) {
        var material = persistence.noticeMaterial(versionId);
        if (material == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "反馈链接不可用");
        return new PptAnomalyMapper.LatestFeedbackLink(versionId, material.versionNo(), null, true);
    }

    /** 统计指定版本各板块的负责人和事项数量。 */
    public List<PptAnomalyMapper.SectionWork> sectionWork(long versionId) {
        return persistence.sectionWork(versionId);
    }

    /** 从当前人员目录查找用户姓名和部门。 */
    record DirectoryPerson(String userId, String name, List<String> depts) {}

    /** 从当前人员台账读取姓名和所有归属部门。 */
    DirectoryPerson ledgerPerson(String userId) {
        if (userId == null || userId.isBlank()) return null;
        return directoryPerson(userId.strip(), people.selectByUserId(userId.strip()));
    }

    /** 从人员目录取得配置和反馈页面需要的人员信息。 */
    Map<String, DirectoryPerson> ledgerPeople(List<String> userIds) {
        var ids = userIds.stream().filter(Objects::nonNull).map(String::strip)
                .filter(id -> !id.isEmpty()).distinct().toList();
        var directory = new HashMap<String, DirectoryPerson>();
        // 控制 IN 参数数量，兼容人员较多的历史材料列表。
        for (int start = 0; start < ids.size(); start += 500) {
            var rowsById = new LinkedHashMap<String, List<DeveloperPlPersonInfo>>();
            for (var row : people.selectByUserIds(ids.subList(start, Math.min(start + 500, ids.size())))) {
                rowsById.computeIfAbsent(row.getUserId(), id -> new ArrayList<>()).add(row);
            }
            rowsById.forEach((id, rows) -> directory.put(id, directoryPerson(id, rows)));
        }
        return directory;
    }

    /** 将人员目录记录转换为配置页面的人员数据。 */
    private DirectoryPerson directoryPerson(String userId, List<DeveloperPlPersonInfo> rows) {
        if (rows.isEmpty()) return null;
        var departments = rows.stream().map(DeveloperPlPersonInfo::getDepartment)
                .filter(department -> department != null && !department.isBlank())
                .map(String::strip).distinct().toList();
        var name = rows.stream().map(DeveloperPlPersonInfo::getName)
                .filter(value -> value != null && !value.isBlank()).findFirst().orElse(userId.strip());
        return new DirectoryPerson(userId.strip(), name, departments);
    }

    /** 联系人组保持规范顺序，兼容历史单人认证号。 */
    static List<String> contactIds(String value) {
        if (value == null) return List.of();
        return java.util.Arrays.stream(value.split(",")).map(String::strip).filter(id -> !id.isEmpty())
                .distinct().sorted().toList();
    }

    /** 解析板块联系人列表并补齐展示名称。 */
    DirectoryPerson contactGroup(String value) {
        return contactGroup(value, this::ledgerPerson);
    }

    /** 为批量读取的联系人组生成用于展示的姓名列表。 */
    Map<String, String> contactGroupNames(List<String> groups) {
        var uniqueGroups = groups.stream().filter(Objects::nonNull).distinct().toList();
        var directory = ledgerPeople(uniqueGroups.stream().flatMap(group -> contactIds(group).stream()).toList());
        Map<String, String> names = new HashMap<>();
        for (String group : uniqueGroups) {
            var contact = contactGroup(group, directory::get);
            if (contact != null) names.put(group, contact.name());
        }
        return names;
    }

    /** 解析板块联系人列表并补齐展示名称。 */
    private DirectoryPerson contactGroup(String value, java.util.function.Function<String, DirectoryPerson> lookup) {
        var members = contactIds(value).stream().map(lookup).filter(Objects::nonNull).toList();
        if (members.isEmpty()) return null;
        return new DirectoryPerson(members.stream().map(DirectoryPerson::userId).collect(java.util.stream.Collectors.joining(",")),
                members.stream().map(DirectoryPerson::name).collect(java.util.stream.Collectors.joining("、")),
                members.stream().flatMap(member -> member.depts().stream()).distinct().toList());
    }

    /** 校验联系人认证号并生成可保存的联系人组。 */
    String requireContactGroup(String value) {
        var ids = contactIds(value);
        String normalized = String.join(",", ids);
        if (ids.isEmpty() || normalized.length() > 2048 || ids.stream().anyMatch(id -> ledgerPerson(id) == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择人员台账中的联系人，联系人总长度不能超过 2048");
        }
        return normalized;
    }

    /** 督办人的账号、姓名、所属部门及被分配的督办部门。 */
    public record FeedbackSupervisor(String userId, String name, List<String> departments,
                                     List<String> supervisorDepartments) {}

    /** 系统管理员和产品部人员可维护全部例会材料配置。 */
    boolean canManageAllConfigurations(String userId) {
        return adminRoleService.isAdminUserId(userId)
                || (userId != null && !userId.isBlank() && PptAnomalyController.isProductDepartmentUser(userId.strip(), people));
    }

    /** 系统管理员和产品部人员可维护板块与标题。 */
    boolean canManageBoardsAndTitles(String userId) {
        PptAnomalyController.requireUser(userId);
        return canManageAllConfigurations(userId);
    }

    /** 校验已登录用户能否写入全局板块和标题配置。 */
    void requireBoardAndTitleMaintenance(String userId) {
        if (!canManageBoardsAndTitles(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅系统管理员或产品部人员可维护板块和标题配置");
        }
    }

    /** 当前用户的部门配置维护权限，管理员的权限覆盖现有的历史部门配置。 */
    record ConfigDepartmentAccess(boolean allDepartments, Set<String> departments) {
        /** 判断非空部门是否在当前用户的维护范围内。 */
        boolean canMaintain(String department) {
            return department != null && !department.isBlank()
                    && (allDepartments || departments.contains(department.strip()));
        }

        /** 拒绝写入当前用户授权范围之外的部门。 */
        void requireMaintenance(String department) {
            if (!canMaintain(department)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有维护该部门配置的权限");
            }
        }
    }

    /** 读取台账中的可选部门，供全量配置页面选择目标部门。 */
    List<String> configDirectoryDepartments() {
        return people.selectAllDepartments().stream().filter(Objects::nonNull)
                .map(String::strip).filter(name -> !name.isEmpty()).distinct().sorted().toList();
    }

    /** 读取当前用户的部门配置权限，供页面和写入校验统一使用。 */
    ConfigDepartmentAccess configDepartmentAccess(String userId) {
        PptAnomalyController.requireUser(userId);
        return configDepartmentAccess(userId, persistence.feedbackSupervisorConfig(false));
    }

    /** 合并人员台账归属和督办部门，可直接使用维护事务中已锁定的配置。 */
    private ConfigDepartmentAccess configDepartmentAccess(String userId, PptAnomalyMapper.FeedbackSupervisorConfig config) {
        // 全量授权也覆盖从台账移除但仍有配置记录的部门。
        if (canManageAllConfigurations(userId)) return new ConfigDepartmentAccess(true, Set.of());
        var departments = new LinkedHashSet<String>();
        var person = ledgerPerson(userId);
        if (person != null) departments.addAll(person.depts());
        // 配置名单中的账号才具有映射内各部门的督办维护权限。
        if (config != null && readList(config.userIds()).contains(userId.strip())) {
            departments.addAll(readSupervisorDepartments(mapper, config.departmentAssignments())
                    .getOrDefault(userId.strip(), List.of()));
        }
        return new ConfigDepartmentAccess(false, departments);
    }

    /** 查询全量督办人配置，并补充人员台账中的姓名及归属部门。 */
    List<FeedbackSupervisor> feedbackSupervisors() {
        var config = persistence.feedbackSupervisorConfig(false);
        if (config == null) return List.of();
        var ids = readList(config.userIds());
        var assignments = readSupervisorDepartments(mapper, config.departmentAssignments());
        var directory = supervisorDirectory(ids);
        return ids.stream().map(id -> {
            var rows = directory.getOrDefault(id, List.of());
            var name = rows.stream().map(DeveloperPlPersonInfo::getName)
                    .filter(value -> value != null && !value.isBlank()).findFirst().orElse(id);
            var departments = rows.stream().map(DeveloperPlPersonInfo::getDepartment)
                    .filter(value -> value != null && !value.isBlank()).map(String::strip).distinct().sorted().toList();
            return new FeedbackSupervisor(id, name, departments, assignments.getOrDefault(id, List.of()));
        }).toList();
    }

    /** 批量读取督办账号的台账记录，保留一人多部门的记录。 */
    private Map<String, List<DeveloperPlPersonInfo>> supervisorDirectory(List<String> ids) {
        if (ids.isEmpty()) return Map.of();
        return people.selectByUserIds(ids).stream().filter(person -> ids.contains(person.getUserId()))
                .collect(java.util.stream.Collectors.groupingBy(DeveloperPlPersonInfo::getUserId));
    }

    /** 为选中账号追加授权部门的督办关系。 */
    @Transactional(GaussConfig.TX_NAME)
    public void addFeedbackSupervisors(List<String> ids, List<String> departments, String editor) {
        var selected = PptAnomalyController.recipientIds(ids);
        if (selected.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要新增的反馈督办人");
        var scopes = PptAnomalyController.recipientIds(departments);
        if (scopes.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择督办部门");
        if (!configDirectoryDepartments().containsAll(scopes)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "督办部门必须是人员台账中的部门");
        }
        var config = lockSupervisorConfig();
        // 使用锁定后的督办关系逐部门授权，再合并名单。
        var access = configDepartmentAccess(editor, config);
        scopes.forEach(access::requireMaintenance);
        requireSupervisorAccounts(selected);
        var merged = new LinkedHashSet<>(readList(config.userIds()));
        merged.addAll(selected);
        var assignments = new LinkedHashMap<>(readSupervisorDepartments(mapper, config.departmentAssignments()));
        var duplicates = selected.stream()
                .filter(id -> assignments.getOrDefault(id, List.of()).stream().anyMatch(scopes::contains))
                .toList();
        if (!duplicates.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "以下督办人已配置该督办部门，请勿重复添加：" + String.join("、", duplicates));
        }
        for (String id : selected) {
            var personDepartments = new LinkedHashSet<>(assignments.getOrDefault(id, List.of()));
            personDepartments.addAll(scopes);
            assignments.put(id, List.copyOf(personDepartments));
        }
        var disabled = readList(config.disabledUserIds()).stream().filter(id -> !selected.contains(id)).toList();
        updateSupervisorConfig(List.copyOf(merged), disabled, assignments, editor);
    }

    /** 原子替换指定部门的督办人关系。 */
    @Transactional(GaussConfig.TX_NAME)
    public void updateFeedbackSupervisors(List<String> ids, List<String> departments, String editor) {
        var selectedIds = PptAnomalyController.recipientIds(ids);
        var scopes = PptAnomalyController.recipientIds(departments);
        if (selectedIds.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择要编辑的反馈督办人");
        }
        if (scopes.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择督办部门");
        }
        if (!configDirectoryDepartments().containsAll(scopes)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "督办部门必须是人员台账中的部门");
        }
        replaceFeedbackSupervisors(selectedIds, scopes, editor);
    }

    /** 校验维护范围后更新部门的组织督办人。 */
    void replaceFeedbackSupervisors(List<String> selectedIds, List<String> scopes, String editor) {
        if (!selectedIds.isEmpty()) requireSupervisorAccounts(selectedIds);
        var config = lockSupervisorConfig();
        var assignments = new LinkedHashMap<>(readSupervisorDepartments(mapper, config.departmentAssignments()));
        var access = configDepartmentAccess(editor, config);
        scopes.forEach(access::requireMaintenance);
        var selected = new ArrayList<>(readList(config.userIds()));
        for (String id : new ArrayList<>(assignments.keySet())) {
            var remaining = assignments.get(id).stream().filter(department -> !scopes.contains(department)).toList();
            if (remaining.isEmpty()) {
                assignments.remove(id);
                selected.remove(id);
            } else {
                assignments.put(id, remaining);
            }
        }
        for (String id : selectedIds) {
            var personDepartments = new LinkedHashSet<>(assignments.getOrDefault(id, List.of()));
            personDepartments.addAll(scopes);
            assignments.put(id, List.copyOf(personDepartments));
            if (!selected.contains(id)) selected.add(id);
        }
        var disabled = readList(config.disabledUserIds()).stream().filter(id -> !selectedIds.contains(id)).toList();
        updateSupervisorConfig(selected, disabled, assignments, editor);
    }
    /** 删除单个部门的督办关系，或由系统管理员清理未分配部门的旧督办人配置。 */
    @Transactional(GaussConfig.TX_NAME)
    public void deleteFeedbackSupervisor(String id, String department, String editor) {
        var config = lockSupervisorConfig();
        var access = configDepartmentAccess(editor, config);
        var selected = new ArrayList<>(readList(config.userIds()));
        var assignments = new LinkedHashMap<>(readSupervisorDepartments(mapper, config.departmentAssignments()));
        var remaining = new ArrayList<>(assignments.getOrDefault(id, List.of()));
        if (department == null) {
            // 未指定部门时直接移除该督办人的全部关系。
            if (remaining.isEmpty()) {
                if (!access.allDepartments()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前督办人没有可删除的配置");
                }
                if (!selected.contains(id)) return;
            } else {
                remaining.forEach(access::requireMaintenance);
            }
            remaining.clear();
        } else {
            access.requireMaintenance(department);
            if (!remaining.remove(department)) return;
        }
        var disabled = readList(config.disabledUserIds());
        // 当前账号的最后一项督办关系被删除时，同步清理名单记录。
        if (remaining.isEmpty()) {
            assignments.remove(id);
            selected.remove(id);
            disabled = disabled.stream().filter(value -> !id.equals(value)).toList();
        } else {
            assignments.put(id, remaining);
        }
        updateSupervisorConfig(selected, disabled, assignments, editor);
    }

    /** 验证选中的督办账号存在于当前人员台账。 */
    private void requireSupervisorAccounts(List<String> selected) {
        var directory = supervisorDirectory(selected);
        var missing = selected.stream().filter(id -> !directory.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "人员台账中找不到以下督办人：" + String.join("、", missing));
        }
    }

    /** 锁定单条督办配置，供事务内的授权校验和关系更新共用。 */
    private PptAnomalyMapper.FeedbackSupervisorConfig lockSupervisorConfig() {
        var config = persistence.feedbackSupervisorConfig(true);
        if (config == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "督办人配置未初始化，请联系管理员");
        }
        return config;
    }

    /** 原子保存督办名单、停用名单及账号和部门的对应关系。 */
    private void updateSupervisorConfig(List<String> ids, List<String> disabled,
                                        Map<String, List<String>> assignments, String editor) {
        persistence.saveFeedbackSupervisors(write(ids), write(disabled), write(assignments), editor);
    }

    /** 将持久化的督办关系读取为账号到部门列表的映射。 */
    static Map<String, List<String>> readSupervisorDepartments(ObjectMapper mapper, String value) {
        if (value == null || value.isBlank()) return Map.of();
        try {
            return mapper.readValue(value, new TypeReference<>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("无法读取反馈督办部门配置", e);
        }
    }

    /** 列出当前用户可读取的报告收件人配置。 */
    List<PptAnomalyMapper.DepartmentReportRecipients> allReportRecipients() {
        return persistence.allReportRecipients();
    }

    /** 读取指定作用域内的报告收件人配置。 */
    PptAnomalyController.FeedbackNotification reportRecipients(String department, Long versionId) {
        var row = persistence.reportRecipients(department, versionId);
        return row == null ? new PptAnomalyController.FeedbackNotification(List.of(), List.of())
                : new PptAnomalyController.FeedbackNotification(readList(row.toJson()), readList(row.ccJson()));
    }

    /** 读取指定作用域内的报告收件人配置。 */
    PptAnomalyController.FeedbackNotification reportRecipients(PptAnomalyMapper.DepartmentReportRecipients row) {
        return new PptAnomalyController.FeedbackNotification(readList(row.toJson()), readList(row.ccJson()));
    }

    /** 把材料类型名称解析为配置作用域。 */
    private long materialScope(String name) {
        Long id = name == null || name.isBlank() ? null : persistence.findMaterialTypeConfigId(name.strip());
        return id == null ? 0 : id;
    }

    /** 从材料版本查找对应的材料类型作用域。 */
    private long versionMaterialScope(long versionId) {
        Long id = persistence.versionMaterialTypeId(versionId);
        return id == null ? 0 : id;
    }

    /** 详情页复用标题名单时沿用上传时的材料类型，空字符串表示默认配置。 */
    String titleHandlerMaterialType(long versionId) {
        Long imported = persistence.importMaterialTypeId(versionId);
        long typeId = imported == null ? versionMaterialScope(versionId) : imported;
        if (typeId == 0) return "";
        return persistence.materialTypeSectionModes().stream()
                .filter(type -> type.id() == typeId && (type.sectionMode() == null || "TITLE".equals(type.sectionMode())))
                .map(PptAnomalyMapper.MaterialTypeMode::name).findFirst().orElse(null);
    }

    /** 判断材料类型是否为章节归属模式，NULL / 'TITLE' 均视为标题预设。 */
    private boolean chapterSectionMode(long typeId) {
        return "CHAPTER".equals(persistence.materialTypeSectionMode(typeId));
    }

    /** 读取已启用章节归属的材料类型中可参与匹配的板块。 */
    private Map<Integer, String> configuredChapterSections(long typeId) {
        var sections = new LinkedHashMap<Integer, String>();
        for (var row : persistence.boardSections(typeId)) {
            if (row.sortNo() != null && row.sortNo() > 0) sections.putIfAbsent(row.sortNo(), row.name());
        }
        return sections;
    }

    /** 无板块材料仅在正式板块唯一时自动落板块，避免对异常历史配置任意取值。 */
    private String singleConfiguredBoard(long typeId) {
        var boards = persistence.boardSections(typeId);
        return boards.size() == 1 ? boards.get(0).name() : null;
    }

    /** 读取当前材料类型的部门规则。板块配置以板块 ID 保存，改名后继续生效。 */
    PptDepartmentRouting departmentRouting(long typeId) {
        var rows = persistence.departmentRouting(typeId);
        // 无板块类型的默认规则只确定板块归属；经办人仍由命中的部门或关键字配置决定。
        var defaultPolicy = "NONE".equals(persistence.materialTypeSectionMode(typeId))
                ? new PptDepartmentRouting.Policy("NONE", "PRESET", List.of(), Map.of()) : null;
        String defaultBoard = defaultPolicy == null ? null : singleConfiguredBoard(typeId);
        if (rows.isEmpty()) {
            return defaultPolicy == null ? PptDepartmentRouting.EMPTY
                    : new PptDepartmentRouting(Map.of(), Map.of(), Map.of(), defaultPolicy, defaultBoard);
        }
        var boardNames = new HashMap<Long, String>();
        var chapters = new LinkedHashMap<Integer, String>();
        for (var board : persistence.routingBoards(typeId)) {
            boardNames.put(board.id(), board.name());
            if (board.sortNo() != null) chapters.putIfAbsent(board.sortNo(), board.name());
        }
        var policies = new LinkedHashMap<String, PptDepartmentRouting.Policy>();
        for (var row : rows) {
            var preset = readList(row.presetHandlers());
            var savedBoards = readRoutingBoards(row.boardHandlers());
            var ids = new ArrayList<>(preset);
            savedBoards.values().forEach(ids::addAll);
            var validIds = ledgerPeople(ids).keySet();
            var boards = new LinkedHashMap<String, List<String>>();
            savedBoards.forEach((id, handlers) -> {
                String name = boardNames.get(id);
                if (name != null) boards.put(name, handlers.stream().filter(validIds::contains).toList());
            });
            policies.put(row.department(), new PptDepartmentRouting.Policy(row.sectionMode(), row.handlerSource(),
                    preset.stream().filter(validIds::contains).toList(), boards));
        }
        var titles = new HashMap<String, String>();
        persistence.titleSections(typeId).forEach(row -> titles.put(row.title(), row.section()));
        return new PptDepartmentRouting(policies, chapters, titles, defaultPolicy, defaultBoard);
    }

    /** 读取部门归属规则当前引用的板块。 */
    private Map<Long, List<String>> readRoutingBoards(String json) {
        try {
            return mapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("无法读取部门板块经办人", e);
        }
    }

    /** 配置页读取已保存的名单，便于维护台账中已失效的人员。 */
    Optional<PptDepartmentRouting.Policy> editableDepartmentRouting(long typeId, String department, Map<String, Long> boardIds) {
        return Optional.ofNullable(editableDepartmentRoutings(typeId, department::equals, boardIds).get(department));
    }

    Map<String, PptDepartmentRouting.Policy> editableDepartmentRoutings(long typeId,
            java.util.function.Predicate<String> visible, Map<String, Long> boardIds) {
        var policies = new LinkedHashMap<String, PptDepartmentRouting.Policy>();
        for (var row : persistence.departmentRouting(typeId)) {
            if (!visible.test(row.department())) continue;
            var saved = readRoutingBoards(row.boardHandlers());
            var boards = new LinkedHashMap<String, List<String>>();
            boardIds.forEach((name, id) -> {
                if (saved.containsKey(id)) boards.put(name, saved.get(id));
            });
            policies.put(row.department(), new PptDepartmentRouting.Policy(row.sectionMode(), row.handlerSource(),
                    readList(row.presetHandlers()), boards));
        }
        return policies;
    }

    /** 校验部门的板块和经办分派设置后保存。 */
    void saveDepartmentRouting(long typeId, String department, String mode, String source, List<String> preset,
                               Map<Long, List<String>> boards) {
        persistence.saveDepartmentRouting(typeId, new PptAnomalyMapper.DepartmentRoutingRow(department, mode,
                source, write(preset), write(boards)));
    }

    /**
     * 章节归属模式的经办人兜底名单（板块名 → 联系人认证号列表），
     * 复用板块联系人配置并按人员台账过滤失效联系人；标题预设模式返回空映射。
     */
    private Map<String, List<String>> chapterSectionContacts(long typeId) {
        if (!chapterSectionMode(typeId)) return Map.of();
        var contacts = new LinkedHashMap<String, List<String>>();
        for (var row : persistence.boardOwners(typeId)) {
            var person = contactGroup(row.owner());
            if (person != null) contacts.put(row.name(), contactIds(person.userId()));
        }
        return contacts;
    }

    /** 将材料类型名称解析为有效配置 ID，缺失时拒绝请求。 */
    long requireMaterialTypeId(String materialType) {
        if (materialType == null || materialType.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择材料类型");
        }
        Long id = persistence.findMaterialTypeConfigId(materialType.strip());
        if (id == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "材料类型不存在");
        return id;
    }

    /** 列出可用于报告通知与归属配置的材料类型。 */
    List<PptAnomalyMapper.SharedConfigType> reportConfigTypes() {
        return persistence.sharedConfigTypes("report-notification");
    }

    /** 保存材料类型与部门组合的报告收件人和抄送人。 */
    @Transactional(GaussConfig.TX_NAME)
    public void saveReportRecipients(String department, String materialType, List<String> materialTypes,
                                     List<String> to, List<String> cc) {
        var configTypes = new PptConfigMaterialTypes(persistence);
        Long original = materialTypes != null && materialType.isBlank() ? null : requireMaterialTypeId(materialType);
        var membership = configTypes.change("report-notification", department, original, materialTypes, this::requireMaterialTypeId);
        if (membership.selected().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择至少一种材料类型");
        }
        if (materialTypes != null) {
            var existingTypes = allReportRecipients().stream().filter(row -> department.equals(row.department()))
                    .map(row -> requireMaterialTypeId(row.materialType())).toList();
            if (original != null && !existingTypes.contains(original)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "报告通知配置不存在");
            }
            if (membership.selected().stream().anyMatch(id -> existingTypes.contains(id) && !membership.previous().contains(id))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "所选材料类型已有该部门的报告通知配置");
            }
        }
        for (long typeId : membership.selected()) {
            persistence.saveReportRecipients(department, typeId, write(to), write(cc));
        }
        for (long typeId : membership.previous()) {
            if (!membership.selected().contains(typeId)) persistence.deleteReportRecipients(department, typeId);
        }
        configTypes.save("report-notification", department, membership);
    }

    /** 删除指定材料类型和部门的报告收件人设置。 */
    @Transactional(GaussConfig.TX_NAME)
    public void deleteReportRecipients(String department, String materialType) {
        var configTypes = new PptConfigMaterialTypes(persistence);
        var membership = configTypes.change("report-notification", department, requireMaterialTypeId(materialType),
                List.of(), this::requireMaterialTypeId);
        for (long typeId : membership.previous()) {
            if (persistence.deleteReportRecipients(department, typeId) == 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "报告通知配置不存在");
            }
        }
        configTypes.save("report-notification", department, membership);
    }

    public record AssignmentOptions(List<PptAnomalyMapper.PageAssignment> pages, List<String> departments,
                                    Map<Integer, String> originalTitles, Map<String, Set<Integer>> occupiedPages) {}

    /** 返回当前版本可分派的页面、部门和人员信息。 */
    public AssignmentOptions assignmentOptions(long versionId, boolean includeOriginalTitles) {
        var departments = new java.util.TreeSet<String>();
        for (var row : persistence.departments()) {
            if (row.department() != null && !row.department().isBlank()) departments.add(row.department());
        }
        var assigned = persistence.assignedPages(versionId);
        for (var row : assigned) departments.addAll(readList(row.departments()));
        people.selectAllDepartments().stream().map(String::strip).filter(department -> !department.isEmpty())
                .forEach(departments::add);
        return assignmentPages(versionId, includeOriginalTitles, List.copyOf(departments), assigned);
    }

    /** 部门成员新增事项时仅需查看页面，并锁定到其有权新增的反馈部门。 */
    AssignmentOptions manualFindingOptions(long versionId, boolean includeOriginalTitles, String department, String editor) {
        String target = assignmentDepartment(department);
        var allowed = isFeedbackManager(editor) ? List.of(target) : recordDepartments(editor, false);
        if (!allowed.contains(target)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能为自己所属的部门新增事项");
        }
        requireAnalyzedForAssignment(persistence.versionStatus(versionId));
        return assignmentPages(versionId, includeOriginalTitles, allowed, persistence.assignedPages(versionId));
    }

    /** 组装分派页面所需的版本页面选项。 */
    private AssignmentOptions assignmentPages(long versionId, boolean includeOriginalTitles, List<String> departments,
                                              List<PptAnomalyMapper.AssignedPage> assigned) {
        var occupied = new HashMap<String, Set<Integer>>();
        var allowed = new HashSet<>(departments);
        for (var row : assigned) {
            // 与保存时的 assignmentExists 一致，旧记录仅在唯一归属时占用该部门页面。
            String owner = row.department();
            if (owner == null) {
                var legacy = readList(row.departments());
                if (legacy.size() != 1) continue;
                owner = legacy.get(0);
            }
            if (allowed.contains(owner)) occupied.computeIfAbsent(owner, key -> new HashSet<>()).add(row.page());
        }
        var pages = persistence.pageAssignments(versionId);
        var originalTitles = includeOriginalTitles
                ? originalSlideTitlesByPage(versionId, pages.stream().map(PptAnomalyMapper.PageAssignment::page).toList())
                : Map.<Integer, String>of();
        return new AssignmentOptions(pages, departments, originalTitles, occupied);
    }

    /** 确定调整后的归属部门。 */
    private String assignmentDepartment(String department) {
        if (department == null || department.isBlank() || department.length() > 255) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择反馈部门");
        }
        return department.strip();
    }

    /** 校验人工事项指定的责任部门。 */
    private void requireManualFindingDepartment(String department, String editor) {
        if (!isFeedbackManager(editor) && !inDepartment(List.of(department), editor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能为自己所属的部门新增事项");
        }
    }

    /** 锁定版本并确认其已完成识别，可执行人工分派。 */
    private void requireAnalyzedForAssignment(String status) {
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        if (!"ANALYZED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成材料识别");
        }
    }

    /**
     * 更新人工分派，按变更情况维护经办人及其反馈。
     * @param versionId 材料版本
     * @param findingId 事项编号，新增时为空
     * @param page 原稿页码
     * @param department 目标责任部门
     * @param handlers 按展示顺序提交的账号
     * @param expectedHandlers 弹窗打开时的有序名单，可为空
     * @param editor 操作人账号
     * @return 是否发生实际分派变化，纯排序无需唤醒通知队列
     * @throws ResponseStatusException 版本、人员或原分派信息已失效
     */
    @Transactional(GaussConfig.TX_NAME)
    public boolean adjustAssignment(long versionId, Long findingId, int page, String department,
                                 List<String> handlers, List<String> expectedHandlers, String editor) {
        String target = assignmentDepartment(department);
        if (findingId == null) requireManualFindingDepartment(target, editor);
        requireAnalyzedForAssignment(persistence.lockVersion(versionId));
        var selected = findingId == null && (handlers == null || handlers.isEmpty())
                ? List.<String>of() : requireHandlers(handlers);
        var existing = findingId == null ? null : persistence.findingAssignment(versionId, findingId);
        if (findingId != null && existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前版本中没有该事项");
        }
        int targetPage = existing == null ? page : existing.page();
        String departments = write(List.of(target));
        var previousDepartments = existing == null ? List.<String>of() : readList(existing.departments());
        String previousDepartment = existing == null ? null : existing.department();
        if (previousDepartment == null && previousDepartments.size() == 1) {
            previousDepartment = previousDepartments.get(0);
        }
        boolean transferred = !target.equals(previousDepartment);
        List<String> previousHandlers = existing == null ? List.of() : persistence.assignmentHandlers(existing.id());
        if (existing == null) {
            if (selected.stream().anyMatch(id -> ledgerPerson(id) == null)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择人员台账中的经办人");
            }
        } else if (selected.stream().anyMatch(id -> (transferred || !previousHandlers.contains(id))
                && !inDepartment(List.of(target), id))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择属于目标部门的经办人");
        }
        if (expectedHandlers != null && (transferred || page != targetPage
                || !expectedHandlers.equals(previousHandlers))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事项归属或经办人已变化，请重新打开后调整");
        }
        if (transferred && persistence.assignmentExists(versionId, targetPage, target, departments,
                findingId == null ? 0 : findingId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该页已有目标部门的事项，请处理现有事项");
        }

        long id;
        int revision;
        if (existing == null) {
            if (persistence.slide(versionId, targetPage) == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前版本中没有该页面");
            }
            id = persistence.createManualFinding(versionId, targetPage, target, departments);
            if (selected.isEmpty()) persistence.findingStatus(id, "UNASSIGNED");
            revision = 0;
        } else {
            id = existing.id();
            if (!transferred && saveOrderOnly(versionId, existing, target, previousHandlers, selected)) return false;
            if (!transferred) rememberCompletedAssignment(id, existing.status(), previousHandlers);
            if (!transferred) preserveFeedbackLayout(id, previousHandlers, selected);
            revision = existing.revision() + (transferred ? 1 : 0);
            String updatedStatus = transferred || "UNASSIGNED".equals(existing.status()) || "PENDING_FEEDBACK".equals(existing.status())
                    ? "PENDING_FEEDBACK" : existing.status();
            persistence.updateFindingAssignment(id, target, departments, revision, updatedStatus);
            if (transferred) {
                persistence.deleteAssignmentHandlers(id);
                persistence.saveHandlerOverride(id, null);
            } else {
                persistence.deleteRemovedAssignmentHandlers(id, selected);
                handlerInheritance.remember(id, existing.handlerOverride(), previousHandlers, selected);
            }
        }
        saveHandlerChange(versionId, id, revision, previousDepartment, target, previousHandlers, selected, editor);
        return true;
    }

    /**
     * 在不改变责任部门的情况下更新经办名单和顺序。
     * @param versionId 材料版本
     * @param findingId 事项编号
     * @param expectedDepartment 打开弹窗时的责任部门
     * @param expectedHandlers 打开弹窗时的有序名单
     * @param handlers 按展示顺序提交的账号
     * @param editor 操作人账号
     * @return 是否发生人员增减，纯排序无需唤醒通知队列
     * @throws ResponseStatusException 无权限、分派已变化或账号无效
     */
    @Transactional(GaussConfig.TX_NAME)
    public boolean adjustFindingHandlers(long versionId, long findingId, String expectedDepartment,
                                      List<String> expectedHandlers, List<String> handlers, String editor) {
        var status = persistence.lockVersion(versionId);
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        if (!"ANALYZED".equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成材料识别");
        }
        var finding = persistence.findingAssignment(versionId, findingId);
        if (finding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前版本中没有该事项");
        var departments = readList(finding.departments());
        if (departments.size() != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先确认该事项的责任部门");
        }
        String department = Objects.requireNonNullElse(finding.department(), departments.get(0));
        requireFindingHandlerEditor(department, editor);
        var previousHandlers = persistence.assignmentHandlers(findingId);
        if (!department.equals(expectedDepartment) || expectedHandlers == null
                || !previousHandlers.equals(expectedHandlers)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事项归属或经办人已变化，请重新打开后调整");
        }
        var selected = requireHandlers(handlers);
        if (saveOrderOnly(versionId, finding, department, previousHandlers, selected)) return false;
        if (selected.stream().anyMatch(id -> !previousHandlers.contains(id) && ledgerPerson(id) == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择人员台账中的经办人");
        }
        preserveFeedbackLayout(findingId, previousHandlers, selected);
        rememberCompletedAssignment(findingId, finding.status(), previousHandlers);
        persistence.prepareFindingHandlerChange(findingId);
        persistence.deleteRemovedAssignmentHandlers(findingId, selected);
        handlerInheritance.remember(findingId, finding.handlerOverride(), previousHandlers, selected);
        saveHandlerChange(versionId, findingId, finding.revision(), department, department, previousHandlers, selected, editor);
        return true;
    }

    private void requireFindingHandlerEditor(String department, String editor) {
        if (!isFeedbackManager(editor) && !inDepartment(List.of(department), editor)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅产品部或责任部门成员可以调整经办人");
        }
    }

    public record BoardHandlerSourcePerson(String userId, String name, String department) {}

    /** 读取当前事项责任部门在本材料类型各板块的可复用名单。 */
    @Transactional(GaussConfig.TX_NAME)
    public Map<String, List<BoardHandlerSourcePerson>> findingBoardHandlerSources(long versionId, long findingId,
                                                                                 String department, String editor) {
        var finding = persistence.findingAssignment(versionId, findingId);
        if (finding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前版本中没有该事项");
        var departments = readList(finding.departments());
        if (departments.size() != 1 || !Objects.equals(department, Objects.requireNonNullElse(finding.department(), departments.get(0)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事项责任部门已变化，请重新打开后调整");
        }
        requireFindingHandlerEditor(department, editor);
        Long importedTypeId = persistence.importMaterialTypeId(versionId);
        long typeId = importedTypeId == null ? versionMaterialScope(versionId) : importedTypeId;
        var policy = chapterSectionMode(typeId) ? departmentRouting(typeId).policy(department) : null;
        var sources = new LinkedHashMap<String, List<String>>();
        if (policy != null && "BOARD".equals(policy.handlerSource())) sources.putAll(policy.boardHandlers());
        versionBoardHandlers(versionId).forEach((board, groups) -> {
            var ids = new LinkedHashSet<>(sources.getOrDefault(board, List.of()));
            ids.addAll(groups.getOrDefault(department, List.of()));
            if (!ids.isEmpty()) sources.put(board, List.copyOf(ids));
        });
        var directory = ledgerPeople(sources.values().stream().flatMap(List::stream).distinct().toList());
        var people = new LinkedHashMap<String, List<BoardHandlerSourcePerson>>();
        sources.forEach((board, ids) -> {
            var members = ids.stream().map(directory::get).filter(Objects::nonNull)
                    .map(person -> new BoardHandlerSourcePerson(person.userId(), person.name(), String.join("、", person.depts())))
                    .toList();
            if (!members.isEmpty()) people.put(board, members);
        });
        return people;
    }

    /** 名单未变时允许待反馈事项重试旧稿漏继承，不产生调人记录或通知；纯排序只更新顺序。 */
    private boolean saveOrderOnly(long versionId, PptAnomalyMapper.FindingAssignment finding, String department,
                                  List<String> previous, List<String> selected) {
        long id = finding.id();
        if (previous.equals(selected)) {
            if (finding.revision() == 0 && "PENDING_FEEDBACK".equals(finding.status()) && !selected.isEmpty()) {
                refillPreviousFeedback(versionId, id, department, selected);
                refreshFeedbackCompletion(id, versionId, department, selected);
            }
            return true;
        }
        if (!Set.copyOf(previous).equals(Set.copyOf(selected))) return false;
        preserveFeedbackLayout(id, previous, selected);
        persistence.saveHandlerOrder(id, selected);
        return true;
    }

    /** 校验人工分派选中的经办人，按提交顺序去重。 */
    private List<String> requireHandlers(List<String> handlers) {
        var selected = handlers == null ? List.<String>of() : handlers.stream()
                .filter(Objects::nonNull).map(String::strip).filter(id -> !id.isEmpty()).distinct().toList();
        if (selected.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请至少选择一位经办人");
        }
        return selected;
    }

    /** 保存经办人变化并登记待发送的调整通知。 */
    private void saveHandlerChange(long versionId, long id, int revision, String previousDepartment, String department,
                                   List<String> previousHandlers, List<String> selected, String editor) {
        if (!selected.isEmpty()) persistence.saveHandlerOrder(id, selected);
        if (Objects.equals(previousDepartment, department)) {
            // 转部门和纯排序不回填，避免引入其他责任范围的反馈。
            if (revision == 0 && !previousHandlers.containsAll(selected)) {
                refillPreviousFeedback(versionId, id, department, selected);
            }
            refreshFeedbackCompletion(id, versionId, department, selected);
        }
        String previous = write(previousHandlers);
        persistence.recordAssignmentChange(id, revision, previousDepartment, department, previous, write(selected), editor);
        String event = UUID.randomUUID().toString();
        for (String handler : selected) {
            if (!previousHandlers.contains(handler)) {
                persistence.enqueueAssignmentNotice(event, versionId, id, handler, previousDepartment, previous);
            }
        }
    }

    /** 在分派变化前保留现有经办人的已完成反馈状态。 */
    private void rememberCompletedAssignment(long id, String status, List<String> handlers) {
        if (PptFeedbackMailTable.isAnalyzed(status)) {
            for (String handler : handlers) recordHandlerFeedbackCompletion(id, handler);
        }
    }

    /** 记录经办人完成的反馈位置与历史版本。 */
    private void recordHandlerFeedbackCompletion(long id, String handler) {
        // 历史负责人可能仍通过事项的 owner_user_id 分派，首次登记时补齐经办人行。
        persistence.addAssignmentHandler(id, handler);
        persistence.markHandlerFeedbackComplete(id, handler);
    }

    /** 按当前经办人和反馈内容重新计算事项完成状态。 */
    private void refreshFeedbackCompletion(long id, long versionId, String department, List<String> handlers) {
        var current = persistence.findingAssignment(versionId, id);
        if (completedFeedbackHandlers(id).containsAll(handlers)) {
            if (!PptFeedbackMailTable.isAnalyzed(current.status())) {
                markFeedbackComplete(id, versionId, List.of(department), persistence.feedbackState(id).judgement());
            }
        } else if (PptFeedbackMailTable.isAnalyzed(current.status())) {
            persistence.findingStatus(id, "PENDING_FEEDBACK");
        }
    }

    /** 读取在当前分派下已完成反馈的经办人。 */
    Map<Long, List<String>> completedFeedbackHandlers(Set<Long> findingIds) {
        var completed = new HashMap<Long, List<String>>();
        if (!findingIds.isEmpty()) {
            for (var row : persistence.completedFeedbackHandlers(findingIds)) {
                completed.computeIfAbsent(row.findingId(), ignored -> new ArrayList<>()).add(row.userId());
            }
        }
        return completed;
    }

    /** 读取在当前分派下已完成反馈的经办人。 */
    private List<String> completedFeedbackHandlers(long findingId) {
        return completedFeedbackHandlers(Set.of(findingId)).getOrDefault(findingId, List.of());
    }

    /** 调整当前经办栏的顺序，历史栏和共享说明保留原位，附件跟随账号。 */
    void preserveFeedbackLayout(long findingId, List<String> previousHandlers, List<String> selected) {
        var state = persistence.feedbackState(findingId);
        if (state == null || state.id() == null) return;
        var slots = feedbackSlots(state, previousHandlers);
        persistence.saveFeedbackLayout(state.id(), feedbackLayout.encode(feedbackLayout.reorder(slots, selected)));
    }

    /** 执行事项删除并保留历史数据。 */
    @Transactional(GaussConfig.TX_NAME)
    public void deleteFinding(long versionId, long findingId, String editor) {
        if (!"ANALYZED".equals(persistence.lockVersion(versionId))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成材料识别");
        }
        var finding = persistence.findingAssignment(versionId, findingId);
        if (finding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "事项不存在或已删除");
        if (persistence.deleteFinding(findingId, editor) > 0) {
            notifier.enqueueAfterDeletion(versionId, readList(finding.departments()));
        }
    }

    /** 按事项板块匹配联系人，兼容历史事项的空板块记录。 */
    Map<Long, BoardContact> feedbackContacts(long versionId, List<Finding> assigned, List<Finding> departmentFindings) {
        var findings = java.util.stream.Stream.concat(assigned.stream(), departmentFindings.stream())
                .distinct().toList();
        if (findings.isEmpty()) return Map.of();
        long typeId = versionMaterialScope(versionId);
        var contacts = importContacts(persistence.boardOwners(typeId), Map.of(), persistence.importOwners(versionId));
        var sections = new java.util.HashMap<String, String>();
        for (var row : persistence.titleSections(typeId)) sections.put(row.title(), row.section());
        var result = new java.util.HashMap<Long, BoardContact>();
        for (var finding : findings) {
            String section = finding.chapter();
            if ((section == null || section.isBlank()) && finding.title() != null) {
                section = sections.getOrDefault(finding.title(), sections.get(unnumberedTitle(finding.title())));
            }
            var contact = contacts.get(section);
            if (contact != null) result.put(finding.id(), new BoardContact(contact.name(), contact.userId()));
        }
        return result;
    }

    /** 板块联系人姓名及认证号。 */
    public record BoardContact(String name, String userId) {}

    public record FeedbackHandler(String name, String userId) {}

    /** 反馈栏位描述。历史栏只读，共享栏用于展示无法拆分的旧说明。 */
    public record FeedbackEditor(String handler, boolean historical, boolean shared) {}

    /** 按保存顺序返回当前经办栏和仍有内容的历史栏。 */
    Map<Long, List<FeedbackEditor>> feedbackEditors(long versionId, Map<Long, List<FeedbackHandler>> handlers) {
        if (handlers.isEmpty()) return Map.of();
        var result = new HashMap<Long, List<FeedbackEditor>>();
        for (var row : persistence.feedbackLayouts(versionId, handlers.keySet())) {
            var assigned = handlers.get(row.findingId());
            List<String> current = assigned.isEmpty() ? List.of("") : assigned.stream().map(FeedbackHandler::userId).toList();
            var slots = feedbackLayout.slots(row.handlerFeedback(), row.explanation(), current);
            var editors = slots.entrySet().stream().filter(entry -> current.contains(entry.getKey())
                    || (entry.getValue() != null && !entry.getValue().isEmpty())).map(entry -> {
                boolean shared = PptFeedbackLayout.SHARED.equals(entry.getKey());
                return new FeedbackEditor(shared ? "" : entry.getKey(), !current.contains(entry.getKey()), shared);
            }).toList();
            result.put(row.findingId(), editors);
        }
        return result;
    }

    /** 先恢复有效的人工分派，再以新稿最终名单校验反馈，避免用旧稿名单覆盖新命中。 */
    void inheritPreviousVersion(long versionId, long previous) {
        var rows = persistence.carryRows(versionId, previous);
        if (rows.isEmpty()) return;
        var handlers = new HashMap<Long, List<String>>();
        for (long version : List.of(previous, versionId)) {
            for (var row : persistence.resultHandlers(version)) {
                handlers.computeIfAbsent(row.findingId(), ignored -> new ArrayList<>()).add(row.userId());
            }
        }
        var matches = PptFeedbackMatcher.manual(persistence, previous, rows, this::readList);
        var occupied = matches.stream().filter(match -> !match.createManual()).map(match -> match.target().findingId())
                .collect(java.util.stream.Collectors.toSet());
        var candidates = PptFeedbackMatcher.candidates(persistence, previous, rows, this::readList,
                occupied, new PptImportSnapshotWriter(persistence, mapper), null);
        handlerInheritance.carry(versionId, previous, candidates, handlers);
        // 经办人分派沿用原规则，反馈和完成状态仅在两稿页面唯一对应时继承。
        var singleSlides = PptFeedbackMatcher.singleFeedbackSlides(previous, rows);
        var feedbackCandidates = candidates.stream().filter(group -> group.uniqueForFeedback(singleSlides)).toList();
        var groups = PptFeedbackMatcher.forHandlers(feedbackCandidates, handlers);
        // 整项待反馈时，仍需继承已提交的个人完成标记，包括只点保存但未填写正文的经办人。
        var pending = rows.stream().filter(row -> row.versionId() == previous)
                .filter(row -> "PENDING_FEEDBACK".equals(row.status()))
                .map(PptAnomalyMapper.CarryRow::findingId).collect(java.util.stream.Collectors.toSet());
        var completed = completedFeedbackHandlers(pending);
        for (var group : groups) mergeAutomatic(group, handlers, completed, null);
        for (var match : matches) {
            var source = match.source();
            var selected = handlers.getOrDefault(source.findingId(), List.of());
            long id;
            if (match.createManual()) {
                id = persistence.createManualFinding(versionId, match.target().pageNo(), source.department(),
                        write(List.of(source.department())));
            } else {
                id = match.target().findingId();
                persistence.deleteAssignmentHandlers(id);
            }
            persistence.keepCarriedManualFinding(id, selected.isEmpty() ? "UNASSIGNED" : "PENDING_FEEDBACK");
            if (!selected.isEmpty()) persistence.saveHandlerOrder(id, selected);
            if (!Objects.equals(source.slideId(), singleSlides.get(match.target().slideId()))) continue;
            boolean complete = PptFeedbackMailTable.isAnalyzed(source.status());
            if (source.feedbackId() != null && (complete || (source.explanation() != null && !source.explanation().isEmpty()))) {
                var slots = feedbackLayout.slots(source.handlerFeedback(), source.explanation(), selected);
                persistence.carryFeedback(id, source.feedbackId(), feedbackLayout.encode(slots));
            }
            var done = complete ? selected : completed.getOrDefault(source.findingId(), List.of());
            for (String handler : done) {
                if (selected.contains(handler)) recordHandlerFeedbackCompletion(id, handler);
            }
            if (complete) persistence.findingStatus(id, source.status());
        }
    }

    /** 在现有分派事务内补齐上一稿可匹配的空栏，同时兼容旧规则漏掉的原经办人。 */
    private void refillPreviousFeedback(long versionId, long id, String department, List<String> selected) {
        Long previous = persistence.previousAnalyzed(versionId);
        if (previous == null || !"ANALYZED".equals(persistence.lockVersion(previous))) return;
        var rows = persistence.refillRows(versionId, previous, id, department);
        // 其他页只提供分页标记，目标必须按事项 ID 定位，不能取新稿首行。
        var target = rows.stream().filter(row -> row.versionId() == versionId && Objects.equals(row.findingId(), id))
                .findFirst().orElse(null);
        if (target == null || target.manual() || !department.equals(target.department())) return;
        var singleSlides = PptFeedbackMatcher.singleFeedbackSlides(previous, rows);
        if (!singleSlides.containsKey(target.slideId())) return;
        // 先用与发布相同的标题及分页规则筛选，再批量读取匹配来源的经办人。
        var candidates = PptFeedbackMatcher.candidates(persistence, previous, rows, this::readList,
                Set.of(), new PptImportSnapshotWriter(persistence, mapper), id).stream()
                .filter(group -> group.uniqueForFeedback(singleSlides)).toList();
        var ids = candidates.stream().flatMap(group -> group.sources().stream())
                .map(PptAnomalyMapper.CarryRow::findingId).collect(java.util.stream.Collectors.toSet());
        if (ids.isEmpty()) return;
        var handlers = new HashMap<Long, List<String>>();
        for (var row : persistence.visibleFindingHandlers(previous, ids)) {
            handlers.computeIfAbsent(row.findingId(), ignored -> new ArrayList<>()).add(row.userId());
        }
        handlers.put(id, selected);
        var groups = PptFeedbackMatcher.forHandlers(candidates, handlers);
        if (groups.isEmpty()) return;
        ids.add(id);
        var completed = completedFeedbackHandlers(ids);
        for (var group : groups) mergeAutomatic(group, handlers, completed, target);
    }

    /** 每位经办人只检查其参与的来源页，分派调整时保留本稿已填和已确认留空的栏位。 */
    private void mergeAutomatic(PptFeedbackMatcher.Group group, Map<Long, List<String>> handlers,
                                Map<Long, List<String>> completed, PptAnomalyMapper.CarryRow refill) {
        var selected = handlers.getOrDefault(group.targets().get(0).findingId(), List.of());
        var merged = refill == null ? new PptFeedbackLayout.Slots()
                : feedbackLayout.slots(refill.handlerFeedback(), refill.explanation(), selected);
        var eligible = new LinkedHashSet<>(selected);
        if (refill != null) {
            eligible.removeAll(completed.getOrDefault(refill.findingId(), List.of()));
            eligible.removeIf(account -> !merged.getOrDefault(account, "").isEmpty() || merged.items.containsKey(account));
        }
        var done = new LinkedHashSet<String>();
        var pending = new HashSet<String>();
        var judgements = new LinkedHashSet<String>();
        var columns = new LinkedHashMap<String, Map<String, PptFeedbackLayout.Item>>();
        for (var source : group.sources()) {
            var assigned = handlers.getOrDefault(source.findingId(), List.of());
            boolean sameTeam = refill == null && Set.copyOf(assigned).equals(eligible);
            if (java.util.Collections.disjoint(assigned, eligible)) continue;
            for (String account : assigned) {
                if (!eligible.contains(account)) continue;
                if (PptFeedbackMailTable.isAnalyzed(source.status())
                        || completed.getOrDefault(source.findingId(), List.of()).contains(account)) done.add(account);
                else pending.add(account);
            }
            String judgement = source.judgement();
            if (judgement == null && PptFeedbackMailTable.isAnalyzed(source.status())) {
                judgement = "ADJUSTED".equals(source.status()) ? "NON_ANOMALY" : "CONFIRMED";
            }
            if (judgement != null) judgements.add(judgement);
            if (source.feedbackId() == null) continue;
            var slots = feedbackLayout.slots(source.handlerFeedback(), source.explanation(),
                    handlers.getOrDefault(source.findingId(), List.of()));
            for (var slot : slots.entrySet()) {
                if (slot.getValue() == null || slot.getValue().isEmpty()) continue;
                String account = slot.getKey();
                // 历史共享说明无法区分作者，仅在首次发布且名单一致时保留原来的展示方式。
                if (!(eligible.contains(account) && assigned.contains(account))
                        && !sameTeam) continue;
                var items = slots.items.get(account);
                if (items == null) {
                    // 旧分栏首次转为条目，以反馈行和原账号区分独立填写的相同内容。
                    String origin = source.feedbackId() + ":" + account;
                    items = List.of(new PptFeedbackLayout.Item(origin, origin, slot.getValue(), judgement,
                            slots.size() == 1 ? source.author() : null, Objects.toString(source.feedbackTime(), null)));
                }
                var unique = columns.computeIfAbsent(account, ignored -> new LinkedHashMap<>());
                for (var item : items) unique.putIfAbsent(item.revision(), item);
            }
        }
        done.removeAll(pending);
        if (refill != null && refill.judgement() != null) judgements.add(refill.judgement());
        // 判断冲突时保留原说明，重新由经办人确认，不能自动消除个人待办。
        if (judgements.size() > 1 || judgements.contains("REVIEW")) done.clear();
        String judgement = judgements.size() > 1 ? "REVIEW" : judgements.stream().findFirst().orElse("CONFIRMED");
        columns.forEach((key, items) -> merged.replaceItems(key, List.copyOf(items.values()), this::combineExplanations));
        var first = group.sources().stream().filter(r -> r.feedbackId() != null).findFirst().orElse(null);
        if (refill != null) {
            // 新快照保留本稿作者和已填内容，整项状态交由调整流程统一重算。
            var ids = List.of(refill.findingId());
            if (!columns.isEmpty() || (!done.isEmpty() && refill.feedbackId() == null && first != null)) {
                var ordered = feedbackLayout.reorder(merged, selected);
                persistence.insertMergedFeedback(ids, refill.feedbackId() == null ? first.feedbackId() : refill.feedbackId(),
                        judgement, combinedFeedback(ordered), feedbackLayout.encode(ordered));
            }
            if (!done.isEmpty()) persistence.completeMergedHandlers(ids, done);
            return;
        }
        // 相同分组的目标经办人顺序可能不同，每种版式只生成一次。
        var byOrder = group.targets().stream().collect(java.util.stream.Collectors.groupingBy(
                row -> handlers.getOrDefault(row.findingId(), List.of())));
        byOrder.forEach((order, targets) -> {
            var ordered = feedbackLayout.reorder(merged, order);
            String explanation = combinedFeedback(ordered);
            String layout = feedbackLayout.encode(ordered);
            var ids = targets.stream().map(PptAnomalyMapper.CarryRow::findingId).toList();
            for (int start = 0; start < ids.size(); start += 500) {
                var batch = ids.subList(start, Math.min(start + 500, ids.size()));
                if (first != null) persistence.insertMergedFeedback(batch, first.feedbackId(), judgement, explanation, layout);
                if (!done.isEmpty()) persistence.completeMergedHandlers(batch, done);
                if (!selected.isEmpty() && done.containsAll(selected)) {
                    persistence.completeMergedFindings(batch, "NON_ANOMALY".equals(judgement) ? "ADJUSTED" : "CONFIRMED");
                }
            }
        });
    }

    /** 按事项返回本版本的经办人快照，兼容只保存了负责人的历史事项。 */
    Map<Long, List<FeedbackHandler>> feedbackHandlers(long versionId, List<Finding> assigned,
            List<Finding> departmentFindings) {
        var findings = java.util.stream.Stream.concat(assigned.stream(), departmentFindings.stream())
                .distinct().toList();
        if (findings.isEmpty()) return Map.of();
        Set<Long> visibleIds = new HashSet<>();
        findings.forEach(finding -> visibleIds.add(finding.id()));
        var recipientIds = new java.util.HashMap<Long, LinkedHashSet<String>>();
        for (var row : persistence.visibleFindingHandlers(versionId, visibleIds)) {
            recipientIds.computeIfAbsent(row.findingId(), id -> new LinkedHashSet<>()).add(row.userId());
        }
        for (var finding : findings) {
            String owner = finding.ownerUserId();
            if (owner != null && !owner.isBlank()) {
                recipientIds.putIfAbsent(finding.id(), new LinkedHashSet<>(List.of(owner)));
            }
        }
        var directory = ledgerPeople(recipientIds.values().stream().flatMap(Set::stream).toList());
        var result = new HashMap<Long, List<FeedbackHandler>>();
        for (var finding : findings) {
            var users = recipientIds.get(finding.id());
            result.put(finding.id(), users == null ? List.of() : users.stream().map(id -> {
                var person = directory.get(id.strip());
                return new FeedbackHandler(person == null ? null : person.name(), id);
            }).toList());
        }
        return result;
    }

    /** 为指定版本的板块分配负责人。 */
    @Transactional(GaussConfig.TX_NAME)
    public void assignSection(long versionId, String section, String userId, String editor) {
        if (section == null || section.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择异常板块");
        }
        var person = contactGroup(requireContactGroup(userId));
        if (!"ANALYZED".equals(persistence.lockVersion(versionId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "已识别的版本不存在");
        }
        requireVersionManager(versionId, editor);
        if (persistence.assignSection(versionId, section, person.userId()) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本板块不存在");
        }
    }

    /** 校验版本存在，并允许上传人及产品部管理版本。 */
    void requireVersionManager(long versionId, String userId) {
        String uploader = persistence.versionUploader(versionId);
        if (uploader == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        if (!Objects.equals(userId, uploader) && !PptAnomalyController.isProductDepartmentUser(userId, people)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅本版本上传人或产品部用户可操作");
        }
    }

    /** 当前反馈、历史反馈和标题明细链接。 */
    public record FeedbackHistory(PptAnomalyMapper.FeedbackNote current, PptAnomalyMapper.FeedbackNote previous,
                                  List<PptAnomalyMapper.TitleDetailLink> detailLinks, String baseRevision,
                                  List<FeedbackEntry> entries, boolean needsReview) {}

    /** 单栏编辑只暴露条目修订和内容，不返回历史来源权限信息。 */
    public record FeedbackEntry(String id, String explanation, String judgement) {}

    public record FeedbackEdit(long id, String changedBy, LocalDateTime changedAt,
                               PptAnomalyMapper.FeedbackNote before, PptAnomalyMapper.FeedbackNote after) {}

    /** 反馈来源的原页标题及预览定位信息。 */
    public record FeedbackReuseSource(long findingId, Integer versionNo, int pageNo, String originalTitle,
                                      String chapter, String department) {}

    /** 历史稿单条反馈及其署名，按登录账号标识是否属于本人。 */
    public record FeedbackReuseOption(FeedbackReuseSource source, int position, String explanation,
                                      String authorName, boolean mine) {}

    /** 弹窗首次加载时一起返回版本选项和上一稿反馈，避免额外的网络往返。 */
    public record FeedbackReuseHistory(List<PptAnomalyMapper.FeedbackReuseVersion> versions,
                                       List<FeedbackReuseOption> options) {}

    /**
     * 打开历史反馈选择器，默认查询最近的已识别稿。
     * @param findingId 当前事项 ID
     * @param keyword 原页标题关键词
     * @param userId 登录用户，用于校验权限及标记本人反馈
     * @return 可选稿件和默认稿件的反馈，没有历史稿时两项均为空
     */
    public FeedbackReuseHistory feedbackReuseHistory(long findingId, String keyword, String userId) {
        requireFeedbackReuseAccess(findingId, userId);
        var versions = persistence.feedbackReuseVersions(findingId);
        return new FeedbackReuseHistory(versions, versions.isEmpty() ? List.of()
                : loadFeedbackReuse(findingId, keyword, userId, versions.get(0).id()));
    }

    /**
     * 按历史稿 PPT 原页标题搜索同部门的可复用反馈。
     *
     * @param findingId 当前编辑的事项 ID
     * @param keyword 原页标题关键词，留空时列出所有可复用反馈
     * @param userId 当前用户 ID，用于校验编辑权限
     * @param versionId 历史版本 ID，为空时沿用上一稿
     * @return 符合查询条件的历史反馈分栏
     */
    public List<FeedbackReuseOption> feedbackReuseOptions(long findingId, String keyword, String userId, Long versionId) {
        requireFeedbackReuseAccess(findingId, userId);
        return loadFeedbackReuse(findingId, keyword, userId, versionId);
    }

    /** 在已校验的事项范围内读取单个历史版本，避免解析其他稿件的 PPT。 */
    private List<FeedbackReuseOption> loadFeedbackReuse(long findingId, String keyword, String userId, Long versionId) {
        String query = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        var rows = persistence.feedbackReuseCandidates(findingId, null, versionId);
        if (rows.isEmpty()) return List.of();
        // 同一版原件只解析一次，按候选页码提取标题。
        var originalTitles = originalSlideTitlesByPage(rows.get(0).versionId(),
                rows.stream().map(PptAnomalyMapper.FeedbackReuseRow::pageNo).distinct().toList());
        // 保留分栏账号，筛选标题后再批量查询姓名，避免逐条查人员台账。
        record Candidate(FeedbackReuseSource source, int position, String explanation, String author) {}
        var candidates = new ArrayList<Candidate>();
        for (var row : rows) {
            String originalTitle = originalTitles.get(row.pageNo());
            if (!query.isEmpty() && (originalTitle == null || !originalTitle.toLowerCase(Locale.ROOT).contains(query))) {
                continue;
            }
            var source = new FeedbackReuseSource(row.findingId(), row.versionNo(), row.pageNo(),
                    originalTitle, row.chapter(), row.department());
            var slots = feedbackReuseSlots(row);
            int position = 0;
            for (var slot : slots.entrySet()) {
                if (slot.getValue() == null || slot.getValue().isEmpty()) continue;
                // 多人分栏的最后保存人不代表其他栏的反馈人，只有旧版单条反馈才用提交人兜底。
                String author = slot.getKey();
                if (PptFeedbackLayout.SHARED.equals(author) || author.isBlank()) {
                    author = row.handlerFeedback() == null || row.handlerFeedback().isBlank() || slots.size() == 1
                            ? row.userId() : null;
                }
                if (slots instanceof PptFeedbackLayout.Slots layout && layout.items.containsKey(slot.getKey())) {
                    for (var item : layout.items.get(slot.getKey()))
                        candidates.add(new Candidate(source, position++, item.explanation(), author));
                } else candidates.add(new Candidate(source, position++, slot.getValue(), author));
            }
        }
        var directory = ledgerPeople(candidates.stream().map(Candidate::author).toList());
        return candidates.stream().map(candidate -> {
            String author = candidate.author();
            var person = directory.get(author);
            String name = author == null || author.isBlank() ? "未记录" : person == null ? author : person.name();
            return new FeedbackReuseOption(candidate.source(), candidate.position(), candidate.explanation(),
                    name, userId.equals(author));
        }).toList();
    }

    /** 仅复用读取兼容空白旧分栏。损坏的分栏不能合并归给最后提交人。 */
    private Map<String, String> feedbackReuseSlots(PptAnomalyMapper.FeedbackReuseRow row) {
        String stored = row.handlerFeedback();
        try {
            return feedbackLayout.slots(stored == null || stored.isBlank() ? null : stored, row.explanation(), List.of());
        } catch (IllegalStateException ex) {
            org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class).warn(
                    "跳过无法解析的历史反馈分栏，版本 {}，事项 {}", row.versionId(), row.findingId());
            return Map.of();
        }
    }

    /** 整理历史反馈说明及可引用的附件。 */
    private List<String> feedbackReuseExplanations(PptAnomalyMapper.FeedbackReuseRow row) {
        return orderedFeedback(feedbackReuseSlots(row));
    }

    /** 校验复用权限后返回历史反馈预览。 */
    public Resource feedbackReusePreview(long findingId, long sourceId, String userId) {
        var source = requireFeedbackReuseSource(findingId, sourceId, userId);
        return renderSlidePreview(source.versionId(), source.pageNo());
    }

    /** 在复用权限范围内下载历史反馈附件。 */
    public Resource feedbackReuseAttachment(long findingId, long sourceId, String name, String userId) {
        var explanations = feedbackReuseExplanations(requireFeedbackReuseSource(findingId, sourceId, userId));
        boolean referenced = explanations.stream().anyMatch(explanation -> feedbackFiles(explanation).contains(name));
        return referencedFeedbackFile(name, referenced);
    }

    /** 确认所选历史反馈来源可被当前用户复用。 */
    private PptAnomalyMapper.FeedbackReuseRow requireFeedbackReuseSource(long findingId, long sourceId, String userId) {
        requireFeedbackReuseAccess(findingId, userId);
        return persistence.feedbackReuseCandidates(findingId, sourceId, null).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "历史反馈不存在"));
    }

    /** 校验源事项与目标事项的反馈复用权限。 */
    private void requireFeedbackReuseAccess(long findingId, String userId) {
        Long versionId = persistence.findingVersionId(findingId);
        var finding = versionId == null ? null : persistence.findingAssignment(versionId, findingId);
        if (finding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        requireFeedbackEditor(findingId, readList(finding.departments()), userId);
        requireAssignedHandlers(findingId);
    }

    /** 在访问权限范围内读取本次、历史反馈及标题明细链接。 */
    @Transactional(GaussConfig.TX_NAME)
    public FeedbackHistory feedbackHistory(long findingId, String userId, boolean admin) {
        return feedbackHistory(findingId, userId, admin, true, null);
    }

    /** 读取当前用户可见的事项反馈历史。 */
    @Transactional(GaussConfig.TX_NAME)
    public FeedbackHistory feedbackHistory(long findingId, String userId, boolean admin, String handler) {
        return feedbackHistory(findingId, userId, admin, true, handler);
    }

    /** 读取指定经办人的反馈栏，或读取旧数据中独立保存的共享说明。 */
    @Transactional(GaussConfig.TX_NAME)
    public FeedbackHistory feedbackHistory(long findingId, String userId, boolean admin, String handler, boolean shared) {
        return feedbackHistory(findingId, userId, admin, true, shared ? PptFeedbackLayout.SHARED : handler);
    }

    /** 当前稿单个反馈栏的正文与并发校验信息，共享说明使用独立标识。 */
    public record CurrentSlot(String handler, boolean shared, PptAnomalyMapper.FeedbackNote current,
                              String baseRevision, List<FeedbackEntry> entries, boolean needsReview) {}

    /**
     * 一次加载可见事项的全部补充说明，不读取上一稿、明细链接，也不申请写锁。
     * @param findingId 当前事项编号
     * @param userId 登录账号
     * @param privileged 已通过管理或共享部门校验
     * @return 当前及历史分栏，按版式排序；无权限或事项不存在时返回 404
     */
    @Transactional(value = GaussConfig.TX_NAME, readOnly = true)
    public List<CurrentSlot> currentSlots(long findingId, String userId, boolean privileged) {
        var owner = persistence.findingOwner(findingId);
        if (owner == null || (!privileged && !canReadFeedback(findingId, owner.userId(), userId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        }
        var state = persistence.feedbackState(findingId);
        if (state == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        var handlers = feedbackHandlerIds(findingId);
        var slots = feedbackSlots(state, handlers);
        var result = new ArrayList<CurrentSlot>();
        slots.forEach((account, value) -> {
            boolean empty = value == null || value.isEmpty();
            if (empty && !handlers.contains(account)) return;
            boolean shared = PptFeedbackLayout.SHARED.equals(account);
            var note = empty ? null : new PptAnomalyMapper.FeedbackNote(state.judgement(), value, state.userId());
            result.add(new CurrentSlot(shared ? "" : account, shared, note, slotRevision(state, account, value),
                    feedbackEntries(slots, account), "REVIEW".equals(state.judgement())));
        });
        return result;
    }

    /** 首屏和冲突核对共用相同条目修订，不暴露历史来源信息。 */
    private List<FeedbackEntry> feedbackEntries(PptFeedbackLayout.Slots slots, String handler) {
        return slots.items.getOrDefault(handler, List.of()).stream()
                .map(item -> new FeedbackEntry(item.revision(), item.explanation(), item.judgement())).toList();
    }

    /** 在访问权限范围内读取本次、历史反馈及标题明细链接。 */
    private FeedbackHistory feedbackHistory(long findingId, String userId, boolean admin, boolean includeLinks, String handler) {
        var owner = persistence.owner(findingId);
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        }
        var departments = readList(persistence.findingDepartments(findingId));
        boolean canReadPrevious = admin || isFeedbackManager(userId)
                || inDepartment(departments, userId) || (departments.isEmpty() && canView(owner.userId(), userId));
        if (!canReadPrevious && !isCurrentHandler(findingId, userId)
                && !inAssignedDepartment(findingId, departments, userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        }
        var state = persistence.feedbackState(findingId);
        var current = state.id() == null ? null
                : new PptAnomalyMapper.FeedbackNote(state.judgement(), state.explanation(), state.userId());
        String revision = feedbackRevision(state);
        List<FeedbackEntry> entries = List.of();
        if (handler != null) {
            var handlers = feedbackHandlerIds(findingId);
            var slots = feedbackSlots(state, handlers);
            // 历史栏可读取；提交时仍会校验该栏是否属于当前经办名单。
            if (!slots.containsKey(handler)) requireFeedbackSlot(handlers, handler);
            String value = slots.get(handler);
            current = value == null || value.isEmpty() ? null
                    : new PptAnomalyMapper.FeedbackNote(state.judgement(), value, state.userId());
            entries = feedbackEntries(slots, handler);
            revision = slotRevision(state, handler, value);
            canReadPrevious = canReadPrevious && handler.equals(handlers.get(0)) && state.id() == null;
        }
        return new FeedbackHistory(current, canReadPrevious ? persistence.previousFeedback(findingId) : null,
                includeLinks ? persistence.findingDetailLinks(findingId) : List.of(), revision, entries, "REVIEW".equals(state.judgement()));
    }

    /** 查询指定事项与反馈位置的历史修订。 */
    @Transactional(GaussConfig.TX_NAME)
    public List<FeedbackEdit> feedbackEdits(long findingId, String userId, boolean admin) {
        var revisions = visibleFeedbackRevisions(findingId, userId, admin);
        var nextByAssignment = new java.util.HashMap<Integer, PptAnomalyMapper.FeedbackNote>();
        var edits = new ArrayList<FeedbackEdit>();
        // 修改记录可能包含跨稿继承的多条修订，批量读取人员台账避免逐条查询拖慢弹窗首屏。
        var directory = ledgerPeople(revisions.stream().map(PptAnomalyMapper.FeedbackRevision::userId).toList());
        for (int i = revisions.size() - 1; i >= 0; i--) {
            var row = revisions.get(i);
            var note = new PptAnomalyMapper.FeedbackNote(row.judgement(), row.explanation(), row.userId());
            var before = nextByAssignment.put(row.assignmentRevision(), note);
            var person = row.userId() == null ? null : directory.get(row.userId().strip());
            String editor = person != null && person.name() != null && !person.name().isBlank()
                    ? person.name() + "（" + row.userId() + "）" : row.userId();
            edits.add(new FeedbackEdit(row.id(), editor, row.createdAt(), before, note));
        }
        Collections.reverse(edits);
        return edits;
    }

    /** 从历史修订中筛出当前用户可见的条目。 */
    private List<PptAnomalyMapper.FeedbackRevision> visibleFeedbackRevisions(long id, String user, boolean admin) {
        var owner = persistence.owner(id);
        if (owner == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        boolean canSeeCurrent = admin || canReadFeedback(id, owner.userId(), user);
        // 旧版迁移或跨稿继承期间可能暂时没有修订行，按空列表处理，不能让查看记录的弹窗因 NPE 失败。
        List<PptAnomalyMapper.FeedbackRevision> stored = persistence.feedbackRevisions(id);
        if (stored == null) stored = List.of();
        var revisions = stored.stream().filter(Objects::nonNull).sorted(
                Comparator.comparingLong(PptAnomalyMapper.FeedbackRevision::id).reversed()).filter(row -> admin
                || (row.active() && canSeeCurrent)
                || (!row.active() && row.department() != null && inDepartment(List.of(row.department()), user)))
                .toList();
        if (!canSeeCurrent && revisions.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        return revisions;
    }

    /** 根据当前反馈位置计算用于并发校验的修订值。 */
    private String feedbackRevision(PptAnomalyMapper.FeedbackState state) {
        return feedbackRevisionPrefix(state) + Objects.requireNonNullElse(state.id(), 0L);
    }

    /** 将重识别修订纳入反馈校验，沿用未重识别事项的旧标识格式。 */
    private String feedbackRevisionPrefix(PptAnomalyMapper.FeedbackState state) {
        String prefix = state.assignmentRevision() + ":";
        return state.recognitionRevision() == 0 ? prefix : prefix + state.recognitionRevision() + ":";
    }

    /** 只读历史保留未分派时的空账号栏。 */
    private List<String> feedbackHandlerIds(long findingId) {
        var handlers = persistence.assignmentHandlers(findingId);
        return handlers.isEmpty() ? List.of("") : handlers;
    }

    /** 写入、完成和复用反馈都必须有实际经办人。 */
    private List<String> requireAssignedHandlers(long findingId) {
        var handlers = persistence.assignmentHandlers(findingId).stream()
                .filter(handler -> handler != null && !handler.isBlank()).toList();
        if (handlers.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前事项尚未分派经办人，请先分派经办人后再填写反馈");
        }
        return handlers;
    }

    /** 校验指定位置仍属于有效的反馈经办人。 */
    private void requireFeedbackSlot(List<String> handlers, String handler) {
        if (!handlers.contains(handler)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "经办人已调整，请重新打开详情");
        }
    }

    /** 组装事项在当前经办关系下的反馈位置。 */
    private PptFeedbackLayout.Slots feedbackSlots(PptAnomalyMapper.FeedbackState state, List<String> handlers) {
        return feedbackLayout.slots(state.handlerFeedback(), state.explanation(), handlers);
    }

    /** 计算单个反馈位置的修订值。 */
    private String slotRevision(PptAnomalyMapper.FeedbackState state, String handler, String value) {
        return feedbackRevisionPrefix(state) + sha256(write(java.util.Arrays.asList(handler, value))
                .getBytes(StandardCharsets.UTF_8));
    }

    /** PPT 原件的文件名及可下载资源。 */
    public record OriginalFile(String name, Resource resource) {}

    /** 读取材料版本的原始文件名。 */
    String versionFileName(long versionId) {
        var file = persistence.file(versionId);
        if (file == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        return file.name();
    }

    /** 一次读取详情页所需的邮件名称和归档状态。 */
    PptAnomalyMapper.NoticeMaterial feedbackMaterial(long versionId) {
        return persistence.noticeMaterial(versionId);
    }

    /** 整份材料下载沿用产品部及本部门经办人的权限。 */
    boolean canDownloadOriginal(long versionId, String userId) {
        if (isFeedbackManager(userId)) return true;
        var assigned = new HashSet<>(persistence.recipientFindingIds(versionId, userId));
        if (assigned.isEmpty()) return false;
        var ownDepartments = recordDepartments(userId, false);
        return persistence.findings(versionId).stream().filter(row -> assigned.contains(row.id()))
                .map(row -> readList(row.departments()))
                .anyMatch(departments -> departments.isEmpty() || departments.stream().anyMatch(ownDepartments::contains));
    }

    /** 解析原件路径并兼容历史目录，限定文件位于受支持的存储范围。 */
    public OriginalFile originalFile(long versionId) {
        return originalFileIfPresent(versionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "原文件不存在"));
    }

    /** 查找当前或历史目录下的原件，版本不存在或存储路径无效时拒绝请求。 */
    java.util.Optional<OriginalFile> originalFileIfPresent(long versionId) {
        var file = persistence.file(versionId);
        if (file == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        Path stored = Path.of(file.path());
        Path path = storageDir.resolve(stored).normalize();
        if (!stored.isAbsolute() && !Files.isRegularFile(path)) {
            Path legacy = stored.toAbsolutePath().normalize();
            if (legacy.startsWith(LEGACY_STORAGE) && Files.isRegularFile(legacy)) path = legacy;
        }
        if (stored.isAbsolute() && path.startsWith(LEGACY_STORAGE) && !path.startsWith(storageDir)) {
            Path migrated = storageDir.resolve(LEGACY_STORAGE.relativize(path));
            if (Files.isRegularFile(migrated)) path = migrated;
        }
        if (!path.startsWith(storageDir) && !path.startsWith(LEGACY_STORAGE)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原文件不存在");
        }
        return Files.isRegularFile(path)
                ? java.util.Optional.of(new OriginalFile(file.name(), new FileSystemResource(path)))
                : java.util.Optional.empty();
    }

    /** 在页面尚未解析或含历史跳过记录时重新提取 PPT 内容。 */
    public void prepareSlides(long versionId) {
        prepareImportSlides(versionId);
    }

    /** 返回是否已从原件重新建页，避免新导入时重复打开 PPT。 */
    private boolean prepareImportSlides(long versionId) {
        if (persistence.slideCount(versionId) > 0 && !persistence.hasSkippedSlides(versionId)) return false;
        try (InputStream input = originalFile(versionId).resource().getInputStream()) {
            parseSlides(versionId, input);
            return true;
        } catch (IOException e) {
            throw new IllegalStateException("解析 PPT 失败", e);
        }
    }

    /** 历史版本可能缺失章节号；直接确认也按原件校准，事务内仅批量写回差异。 */
    private List<PptAnomalyMapper.PageAssignment> refreshOriginalChapters(
            long versionId, List<PptAnomalyMapper.PageAssignment> pages) {
        try (var input = originalFile(versionId).resource().getInputStream(); var show = PptxReader.open(input)) {
            return calibrateChapters(versionId, pages, show, persistence);
        } catch (IOException e) {
            throw new IllegalStateException("读取历史版本原件章节失败", e);
        }
    }

    /** 从同一份原件生成预检数据和批量更新参数，保留用户核对的标题及分派。 */
    static List<PptAnomalyMapper.PageAssignment> calibrateChapters(long versionId,
            List<PptAnomalyMapper.PageAssignment> pages, XMLSlideShow show, PptAnomalyMapper persistence) {
        var changes = new ArrayList<PptAnomalyMapper.PageAssignment>();
        var slides = show.getSlides();
        double height = show.getPageSize().getHeight();
        var result = new ArrayList<PptAnomalyMapper.PageAssignment>(pages.size());
        for (var page : pages) {
            if (page.page() < 1 || page.page() > slides.size()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "原件页码与历史版本不一致，请重新导入");
            }
            Integer chapter = inferSlideHeading(slides.get(page.page() - 1), height, true).chapter();
            if (!Objects.equals(chapter, page.chapterNumber())) {
                page = new PptAnomalyMapper.PageAssignment(page.page(), page.title(), page.section(),
                        page.skipped(), page.mode(), page.excluded(), page.departmentRouted(), chapter);
                changes.add(page);
            }
            result.add(page);
        }
        if (!changes.isEmpty()) persistence.updateSlideChapters(versionId, changes);
        return result;
    }

    /** 将版本识别状态记为失败。 */
    public void markAnalysisFailed(long versionId) {
        persistence.markFailed(versionId);
    }

    /** 导入确认所需页面、板块和各来源联系人信息。 */
    public record ImportReview(List<PptAnomalyMapper.PageAssignment> pages, List<String> sections,
                               List<String> boards, List<PptAnomalyMapper.BoardOwner> boardOwners,
                               List<PptAnomalyMapper.SectionWork> versionOwners,
                               Map<String, String> previousOwners, Map<String, String> contacts,
                               Map<String, String> contactNames, Map<Integer, String> thumbnails,
                               Map<String, List<DirectoryPerson>> titleHandlers,
                               Map<Integer, ImportTitleMatch> titleMatches,
                               Map<Integer, ImportRecognition> recognitionByPage,
                               boolean chapterMode,
                               boolean noBoardMode,
                               Map<Integer, String> chapterSections) {}

    public record ImportBoardHandlerSelection(String department, List<String> userIds, boolean remember) {}

    public record ImportRecognition(String defaultMode, String ruleMode, String ruleName) {}
    public record ImportRecognitionPreview(String defaultMode, ImportRecognition recognition) {}
    public record ImportTitleCandidate(String title, String section, String mode, ImportRecognition recognition) {}
    public record ImportTitleMatch(String originalTitle, List<ImportTitleCandidate> candidates) {}
    /** 导入时对单页板块和联系人的分派选择。 */
    public record ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                   boolean createBoard, boolean rememberOwner, boolean deferOwner,
                                   String title, String recognitionMode, List<String> handlers,
                                   boolean useDefaultRecognition, boolean refreshRecognition,
                                   List<ImportBoardHandlerSelection> boardHandlers, Integer boardSortNo, String pageTitle) {
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                boolean createBoard, boolean rememberOwner, boolean deferOwner,
                                String title, String recognitionMode, List<String> handlers,
                                boolean useDefaultRecognition, boolean refreshRecognition) {
            this(page, section, owner, skip, remember, createBoard, rememberOwner, deferOwner,
                    title, recognitionMode, handlers, useDefaultRecognition, refreshRecognition, null, null, null);
        }
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                boolean createBoard, boolean rememberOwner, boolean deferOwner,
                                String title, String recognitionMode, List<String> handlers, boolean useDefaultRecognition) {
            this(page, section, owner, skip, remember, createBoard, rememberOwner, deferOwner,
                    title, recognitionMode, handlers, useDefaultRecognition, false);
        }
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                boolean createBoard, boolean rememberOwner, boolean deferOwner,
                                String title, String recognitionMode, List<String> handlers) {
            this(page, section, owner, skip, remember, createBoard, rememberOwner, deferOwner,
                    title, recognitionMode, handlers, false);
        }
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                boolean createBoard, boolean rememberOwner, boolean deferOwner,
                                String title, String recognitionMode) {
            this(page, section, owner, skip, remember, createBoard, rememberOwner, deferOwner, title, recognitionMode, null);
        }
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember,
                                boolean createBoard, boolean rememberOwner, boolean deferOwner) {
            this(page, section, owner, skip, remember, createBoard, rememberOwner, deferOwner, null, null);
        }
        /** 构造页面分派请求，兼容简化的归属及联系人输入。 */
        public ImportAssignment(int page, String section, String owner, boolean skip, boolean remember) {
            this(page, section, owner, skip, remember, false, false, false);
        }
    }

    private record ConfirmedTitleRule(String section, String mode) {}

    /** 解析上传的 PPT 并返回页面归属预览。 */
    public ImportReview previewImport(Long batchId, MultipartFile file) {
        return previewImport(batchId, file, (String) null);
    }

    /** 解析 PPT 并返回用于核对分派的导入预览。 */
    public ImportReview previewImport(Long batchId, MultipartFile file, String materialType) {
        pptFileName(file);
        materialType = resolveMaterialType(batchId, materialType);
        long typeId = materialScope(materialType);
        Long previous = batchId == null ? null : persistence.versions(batchId).stream()
                .filter(version -> "ANALYZED".equals(version.status()))
                .findFirst().map(Version::id).orElse(null);
        var previousPages = previousTitlePages(previous);
        String sectionMode = persistence.materialTypeSectionMode(typeId);
        boolean chapterMode = "CHAPTER".equals(sectionMode);
        boolean noBoardMode = "NONE".equals(sectionMode);
        var titles = chapterMode || noBoardMode ? Map.<String, String>of() : importTitleSections(previousPages, typeId);
        var pages = new ArrayList<PptAnomalyMapper.PageAssignment>();
        var originalTitles = new LinkedHashMap<Integer, String>();
        var pageTexts = new LinkedHashMap<Integer, String>();
        var chapters = new HashMap<Integer, Integer>();
        var titleMatches = new LinkedHashMap<Integer, ImportTitleMatch>();
        var recognitionByPage = new LinkedHashMap<Integer, ImportRecognition>();
        var routing = departmentRouting(typeId);
        var routingKeywords = routingKeywords(typeId, routing);
        boolean scanDepartmentPages = routing.defaultPolicy() != null || !routingKeywords.isEmpty();
        var scopedScans = new HashSet<Integer>();
        var candidates = new ArrayList<PptAnomalyMapper.AnalysisSlide>();
        // 章节归属模式预加载板块序号映射，解析不到的页面维持待识别。
        var chapterSections = chapterMode ? configuredChapterSections(typeId) : Map.<Integer, String>of();
        try (InputStream input = file.getInputStream()) {
            parseSlides(typeId, input, previousPages, Map.of(), scanDepartmentPages, chapterSections,
                scanDepartmentPages ? scopedScans : null, chapterMode,
                (page, title, texts, mode, match, recognition, originalTitle, pageText, chapter, chapterSection) -> {
                originalTitles.put(page, originalTitle);
                pageTexts.put(page, pageText);
                if (chapter != null) chapters.put(page, chapter);
                if (match != null) titleMatches.put(page, withTitleSections(match, titles));
                if (recognition != null) recognitionByPage.put(page, recognition);
                // 章节归属只采用当前页的章节号，避免同名页沿用其他章节的板块。
                String section = noBoardMode ? routing.defaultBoard() : chapterMode ? chapterSection
                        : match == null ? titles.getOrDefault(title, titles.get(unnumberedTitle(title)))
                        : titleMatches.get(page).candidates().get(0).section();
                pages.add(new PptAnomalyMapper.PageAssignment(page, title,
                        mode == PageMode.OUT_OF_SCOPE ? null : section, mode == PageMode.OUT_OF_SCOPE, mode.name(), false, false, chapter));
                if (canScanForDepartment(mode)) {
                    candidates.add(new PptAnomalyMapper.AnalysisSlide(page, title, write(texts), section, null, page, chapter));
                }
            });
        } catch (IOException | org.apache.poi.ooxml.POIXMLException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析 PPT，请检查文件格式", e);
        }
        if (pages.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PPT 没有页面");
        var departments = materialType == null || materialType.isBlank()
                ? List.<String>of() : persistence.keywordDepartmentsForMaterialType(materialType);
        Map<String, Set<Integer>> departmentIgnores = new HashMap<>();
        Set<Integer> ignored;
        if (departments.isEmpty()) {
            ignored = PptMaterialIgnoreRule.ignoredPages(pages, originalTitles, pageTexts, chapters, materialIgnoreRules(materialType));
        } else {
            ignored = new HashSet<>(originalTitles.keySet());
            effectiveDepartmentIgnoreRules(materialType, departments).forEach((department, rules) -> {
                var skipped = PptMaterialIgnoreRule.ignoredPages(pages, originalTitles, pageTexts, chapters, rules);
                departmentIgnores.put(department, skipped);
                ignored.retainAll(skipped);
            });
        }
        var auto = new PptImportSnapshotWriter(persistence, mapper)
                .automaticallyRoutedPages(candidates, routingKeywords, departmentIgnores, routing);
        var routedPages = pages.stream().map(page -> {
            if (chapterMode && page.section() == null) {
                return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), null,
                        page.skipped(), page.mode(), page.excluded(), false, page.chapterNumber());
            }
            if (auto.contains(page.page())) {
                return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), page.section(), false,
                        page.mode(), false, true, page.chapterNumber());
            }
            if (scopedScans.contains(page.page())) {
                return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), null, true, "OUT_OF_SCOPE", false, false, page.chapterNumber());
            }
            return page;
        }).toList();
        return importReview(typeId, PptMaterialIgnoreRule.markSkipped(routedPages, ignored),
                List.of(), List.of(), previous, titleMatches, recognitionByPage);
    }

    /** 使用核对页填写的标题和原始页内容，重新计算单页的规则命中。 */
    public ImportRecognitionPreview previewImportRecognition(MultipartFile file, Long versionId,
                                                              int pageNo, String title, String userId, String materialType) {
        if ((file == null) == (versionId == null) || pageNo < 1 || title == null || title.isBlank() || title.strip().length() > 512) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择一个 PPT 来源并提供有效的标题和页码");
        }
        if (file != null) pptFileName(file);
        else requireVersionManager(versionId, userId);
        long typeId = versionId == null ? materialScope(materialType) : versionMaterialScope(versionId);
        try (InputStream input = file != null ? file.getInputStream() : originalFile(versionId).resource().getInputStream();
             XMLSlideShow show = PptxReader.open(input)) {
            if (pageNo > show.getSlides().size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PPT 页面不存在");
            }
            var configuredTitles = new HashSet<String>();
            var dictionary = new PageDictionary(PageMode.OUT_OF_SCOPE, configuredPageRules(configuredTitles, typeId));
            String name = title.strip();
            String matched = matchingTitle(name, configuredTitles);
            if (matched != null) name = matched;
            var result = resolvePageRule(dictionary, persistence.scanRules(typeId), name, pageNo,
                    pageFeatureText(show.getSlides().get(pageNo - 1)), configuredTitles.contains(name));
            return new ImportRecognitionPreview(result.defaultRule().mode().name(), result.recognition());
        } catch (IOException | org.apache.poi.ooxml.POIXMLException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法解析 PPT，请检查文件格式", e);
        }
    }

    /** 收集导入页面对应标题的已有板块配置。 */
    private Map<String, String> importTitleSections(List<PptAnomalyMapper.PageAssignment> previousPages, long typeId) {
        var titles = new java.util.HashMap<String, String>();
        previousPages.forEach(page -> titles.putIfAbsent(page.title(), page.section()));
        for (var mapping : persistence.titleSections(typeId)) titles.put(mapping.title(), mapping.section());
        return titles;
    }

    /** 读取材料类型作用域内已经配置的标题。 */
    private Set<String> configuredTitleNames(long typeId) {
        var names = new HashSet<String>();
        persistence.scopes(typeId).forEach(scope -> names.add(scope.name()));
        persistence.titleSections(typeId).forEach(mapping -> names.add(mapping.title()));
        return names;
    }

    /** 将确认后的标题归属合并到页面预览。 */
    private static ImportTitleMatch withTitleSections(ImportTitleMatch match, Map<String, String> sections) {
        return new ImportTitleMatch(match.originalTitle(), match.candidates().stream()
                .map(candidate -> new ImportTitleCandidate(candidate.title(),
                        sections.getOrDefault(candidate.title(), sections.get(unnumberedTitle(candidate.title()))),
                        candidate.mode(), candidate.recognition())).toList());
    }

    /** 读取上一版材料中可用于对照的页面标题。 */
    private List<PptAnomalyMapper.PageAssignment> previousTitlePages(Long previousId) {
        if (previousId == null) return List.of();
        return persistence.pageAssignments(previousId).stream()
                .filter(page -> !page.skipped() && page.title() != null && !page.title().isBlank())
                .toList();
    }

    /** 读取已上传版本的页面归属及联系人配置，供导入确认。 */
    @Transactional(GaussConfig.TX_NAME)
    public ImportReview reviewImport(long versionId, String userId) {
        lockImport(versionId, userId);
        long typeId = versionMaterialScope(versionId);
        String sectionMode = persistence.materialTypeSectionMode(typeId);
        boolean chapterMode = "CHAPTER".equals(sectionMode);
        boolean noBoardMode = "NONE".equals(sectionMode);
        prepareSlides(versionId);
        if (!chapterMode && !noBoardMode) persistence.snapshotSections(versionId);
        Long previous = persistence.previousAnalyzed(versionId);
        Map<String, String> previousSections = new java.util.HashMap<>();
        var previousPages = previousTitlePages(previous);
        previousPages.forEach(page -> previousSections.putIfAbsent(page.title(), page.section()));
        String defaultBoard = noBoardMode ? singleConfiguredBoard(typeId) : null;
        var pages = persistence.pageAssignments(versionId).stream().map(page -> {
            if (noBoardMode) {
                return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), page.excluded() ? null : defaultBoard, page.skipped(),
                        page.mode(), page.excluded(), page.departmentRouted());
            }
            if (chapterMode || page.departmentRouted() || page.skipped() || page.section() != null) return page;
            return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), previousSections.get(page.title()),
                    false, page.mode(), page.excluded());
        }).toList();
        var titleMatches = new LinkedHashMap<Integer, ImportTitleMatch>();
        var recognitionByPage = new LinkedHashMap<Integer, ImportRecognition>();
        var savedTitles = new HashMap<Integer, String>();
        var parsedChapters = new HashMap<Integer, Integer>();
        pages.forEach(page -> savedTitles.put(page.page(), page.title()));
        var titles = chapterMode || noBoardMode ? Map.<String, String>of() : importTitleSections(previousPages, typeId);
        var chapterSections = chapterMode ? configuredChapterSections(typeId) : Map.<Integer, String>of();
        try (InputStream input = originalFile(versionId).resource().getInputStream()) {
            // 旧的待确认版本可能已经按标题预填板块，章节模式重新从原件校准。
            parseSlides(typeId, input, previousPages, Map.of(), false, chapterSections, null, chapterMode, (page, title, texts, mode, match, recognition, originalTitle, pageText, chapter, chapterSection) -> {
                if (chapterMode) parsedChapters.put(page, chapter);
                if (match != null) titleMatches.put(page, withTitleSections(match, titles));
                if (recognition != null && title.equals(savedTitles.get(page))) recognitionByPage.put(page, recognition);
            });
            if (chapterMode) {
                pages = pages.stream().map(page -> {
                    if (!parsedChapters.containsKey(page.page())) return page;
                    Integer chapter = parsedChapters.get(page.page());
                    String section = chapter == null ? null : chapterSections.get(chapter);
                    return new PptAnomalyMapper.PageAssignment(page.page(), page.title(), section, page.skipped(),
                            page.mode(), page.excluded(), section != null && page.departmentRouted(), chapter);
                }).toList();
            }
        } catch (ResponseStatusException e) {
            if (e.getStatusCode() != HttpStatus.NOT_FOUND) throw e;
        } catch (IOException e) {
            throw new IllegalStateException("读取 PPT 标题候选失败", e);
        }
        return importReview(typeId, pages, persistence.importSections(versionId),
                persistence.importOwners(versionId), previous, titleMatches, recognitionByPage);
    }

    /** 组合页面、板块和联系人信息，生成导入确认数据。 */
    private ImportReview importReview(long typeId, List<PptAnomalyMapper.PageAssignment> pages, List<String> sections,
                                      List<PptAnomalyMapper.SectionWork> versionOwners, Long previousId,
                                      Map<Integer, ImportTitleMatch> titleMatches, Map<Integer, ImportRecognition> recognitionByPage) {
        var boardOwners = persistence.boardOwners(typeId);
        var priorOwners = previousOwners(persistence, previousId);
        Map<String, String> contacts = new LinkedHashMap<>();
        Map<String, String> contactNames = new LinkedHashMap<>();
        importContacts(boardOwners, priorOwners, versionOwners).forEach((section, person) -> {
            contacts.put(section, person.userId());
            contactNames.put(person.userId(), person.name());
        });
        String sectionMode = persistence.materialTypeSectionMode(typeId);
        boolean chapterMode = "CHAPTER".equals(sectionMode);
        boolean noBoardMode = "NONE".equals(sectionMode);
        List<String> boards = noBoardMode ? List.of() : chapterMode
                ? persistence.boardSections(typeId).stream().map(PptAnomalyMapper.BoardSection::name).toList()
                : persistence.sections(typeId);
        return new ImportReview(pages, sections, boards, boardOwners, versionOwners, priorOwners,
                contacts, contactNames, Map.of(), chapterMode || noBoardMode ? Map.of() : configuredTitleHandlers(typeId),
                titleMatches, recognitionByPage, chapterMode, noBoardMode,
                chapterMode ? configuredChapterSections(typeId) : Map.of());
    }

    private Map<String, Map<String, List<String>>> versionBoardHandlers(long versionId) {
        String json = persistence.importBoardHandlers(versionId);
        if (json == null) return Map.of();
        try {
            Map<String, Map<String, List<String>>> boards = mapper.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
            var ids = boards.values().stream().flatMap(departments -> departments.values().stream())
                    .flatMap(List::stream).distinct().toList();
            var valid = ledgerPeople(ids).keySet();
            boards.values().forEach(departments -> departments.replaceAll((name, people) ->
                    people.stream().filter(valid::contains).toList()));
            return boards;
        } catch (IOException e) {
            throw new IllegalStateException("无法读取版本板块经办人", e);
        }
    }

    /** 批量读取材料标题预设的经办人。 */
    Map<String, List<DirectoryPerson>> configuredTitleHandlers(long typeId) {
        var byTitle = new LinkedHashMap<String, Map<String, DirectoryPerson>>();
        // 即使没有经办人也保留配置标题，避免去序号后混用其他标题的经办人。
        for (String title : configuredTitleNames(typeId)) byTitle.put(title, new LinkedHashMap<>());
        var directory = new java.util.HashMap<String, java.util.Optional<DirectoryPerson>>();
        for (var handler : persistence.titleHandlers(typeId)) {
            var person = directory.computeIfAbsent(handler.userId(), id -> java.util.Optional.ofNullable(ledgerPerson(id)));
            if (person.isEmpty() || !person.get().depts().contains(handler.department())) continue;
            String title = byTitle.containsKey(handler.title()) ? handler.title() : unnumberedTitle(handler.title());
            var assigned = new DirectoryPerson(handler.userId(), person.get().name(), List.of(handler.department()));
            byTitle.computeIfAbsent(title, key -> new LinkedHashMap<>()).merge(handler.userId(), assigned,
                    (first, next) -> new DirectoryPerson(first.userId(), first.name(),
                            java.util.stream.Stream.concat(first.depts().stream(), next.depts().stream()).distinct().toList()));
        }
        Map<String, List<DirectoryPerson>> result = new LinkedHashMap<>();
        byTitle.forEach((title, people) -> result.put(title, List.copyOf(people.values())));
        return result;
    }

    /** 合并默认、历史及当前版本联系人，按后续来源覆盖已有值。 */
    private Map<String, DirectoryPerson> importContacts(List<PptAnomalyMapper.BoardOwner> defaults, Map<String, String> prior,
                                               List<PptAnomalyMapper.SectionWork> version) {
        var contacts = new java.util.HashMap<String, DirectoryPerson>();
        prior.forEach((section, owner) -> addImportContact(contacts, section, owner));
        defaults.forEach(row -> addImportContact(contacts, row.name(), row.owner()));
        version.forEach(row -> addImportContact(contacts, row.section(), row.ownerUserId()));
        return contacts;
    }

    /** 将人员目录中有效的联系人加入板块映射。 */
    private void addImportContact(Map<String, DirectoryPerson> contacts, String section, String userId) {
        var person = contactGroup(userId);
        if (person != null) contacts.put(section, person);
    }

    /** 汇总上一已识别版本的板块负责人，排除存在歧义的归属。 */
    static java.util.Map<String, String> previousOwners(PptAnomalyMapper persistence, Long previousId) {
        var owners = new java.util.HashMap<String, String>();
        var ambiguous = new java.util.HashSet<String>();
        if (previousId != null) {
            for (var row : persistence.sectionWork(previousId)) {
                if (row.ownerUserId() == null || owners.putIfAbsent(row.section(), row.ownerUserId()) != null) {
                    ambiguous.add(row.section());
                }
            }
            for (var row : persistence.importOwners(previousId)) {
                if (!row.ownerUserId().isBlank()) owners.putIfAbsent(row.section(), row.ownerUserId());
            }
            ambiguous.forEach(owners::remove);
        }
        return owners;
    }

    /** 校验并保存导入页面归属和联系人分配。 */
    @Transactional(GaussConfig.TX_NAME)
    public void confirmImport(long versionId, String userId, List<ImportAssignment> assignments) {
        confirmImport(versionId, userId, assignments, false);
    }

    /** 使用配置确认流程校验页面归属并固化本版本联系人。 */
    @Transactional(GaussConfig.TX_NAME)
    public void confirmConfiguredImport(long versionId, String userId, List<ImportAssignment> assignments) {
        confirmImport(versionId, userId, assignments, true);
    }

    /** 校验导入权限并保存本次页面归属、人员快照及可维护的全局默认配置。 */
    private void confirmImport(long versionId, String userId, List<ImportAssignment> assignments, boolean configuredImport) {
        lockImport(versionId, userId);
        long typeId = versionMaterialScope(versionId);
        boolean syncBoardHandlers = configuredImport && assignments.stream().filter(Objects::nonNull)
                .filter(assignment -> !assignment.skip() && assignment.boardHandlers() != null)
                .flatMap(assignment -> assignment.boardHandlers().stream())
                .anyMatch(selection -> selection != null && selection.remember());
        // 部门配置流程先锁督办人配置，再锁材料类型，导入沿用相同顺序。
        var boardHandlerAccess = syncBoardHandlers
                ? configDepartmentAccess(userId, persistence.feedbackSupervisorConfig(true)) : null;
        // 默认配置维护与参数配置使用同一把材料类型锁。
        boolean maintainDefaults = canManageBoardsAndTitles(userId);
        if (maintainDefaults && typeId != 0 && !persistence.lockConfigMaterialTypes().contains(typeId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "材料类型配置已变更，请重试");
        }
        String sectionMode = persistence.materialTypeSectionMode(typeId);
        boolean chapterMode = "CHAPTER".equals(sectionMode);
        boolean noBoardMode = "NONE".equals(sectionMode);
        var newBoards = new HashSet<String>();
        for (var assignment : assignments) {
            if (assignment == null || !assignment.createBoard()) continue;
            if (!configuredImport || chapterMode || noBoardMode) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅标题预设材料可在导入时新建板块");
            }
            if (!maintainDefaults) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有权限新建板块");
            }
            String name = assignment.section() == null ? "" : assignment.section().trim();
            if (assignment.skip() || name.isBlank() || name.length() > 512) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请为待识别页面填写有效的板块名称");
            }
            newBoards.add(name);
        }
        if (!maintainDefaults && assignments.stream().filter(Objects::nonNull)
                .anyMatch(a -> a.remember() || a.rememberOwner())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有权限保存默认板块和标题配置");
        }
        boolean rebuilt = prepareImportSlides(versionId);
        if (!chapterMode && !noBoardMode) persistence.snapshotSections(versionId);
        var pending = new java.util.LinkedHashMap<Integer, PptAnomalyMapper.PageAssignment>();
        var pages = persistence.pageAssignments(versionId);
        if (configuredImport && chapterMode && !rebuilt) {
            pages = refreshOriginalChapters(versionId, pages);
        }
        if (configuredImport) PptImportSnapshotWriter.validateReviewTitles(pages, assignments, chapterMode);
        if (configuredImport && pages.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PPT 没有页面");
        }
        for (var page : pages) {
            if (!page.skipped()) pending.put(page.page(), page);
        }
        var pagesByNumber = new java.util.HashMap<Integer, PptAnomalyMapper.PageAssignment>();
        pages.forEach(page -> pagesByNumber.put(page.page(), page));
        for (var conflicted : pages) {
            if (!"RULE_CONFLICT".equals(conflicted.mode())) continue;
            boolean resolved = configuredImport && assignments.stream().anyMatch(a -> a != null
                    && a.page() == conflicted.page() && (a.skip() || a.recognitionMode() != null
                    && CONFIGURABLE_PAGE_MODES.contains(a.recognitionMode())));
            if (!resolved) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "第 " + conflicted.page() + " 页命中多条扫描规则，请选择识别范围或跳过");
        }
        var corrections = new LinkedHashMap<Integer, ImportAssignment>();
        var owners = new java.util.HashMap<String, String>();
        var boardOwners = configuredImport ? persistence.boardOwners(typeId) : List.<PptAnomalyMapper.BoardOwner>of();
        Map<String, DirectoryPerson> contacts = configuredImport
                ? importContacts(boardOwners, previousOwners(persistence, persistence.previousAnalyzed(versionId)),
                        persistence.importOwners(versionId))
                : Map.of();
        var boards = new HashSet<>(chapterMode
                ? persistence.boardSections(typeId).stream().map(PptAnomalyMapper.BoardSection::name).toList()
                : persistence.sections(typeId));
        // 在材料类型锁内检查重名，并用同一份板块集合校验这批页面。全批校验通过后再写入新板块。
        if (newBoards.stream().anyMatch(boards::contains)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "板块已存在，请刷新后选择已有板块");
        }
        boards.addAll(newBoards);
        var defaultOwners = new java.util.HashSet<String>();
        Map<String, ConfirmedTitleRule> confirmedTitles = new LinkedHashMap<>();
        Set<String> conflictingTitles = new HashSet<>();
        Map<String, Set<String>> handlerUpdates = new java.util.TreeMap<>();
        Map<String, Map<String, List<String>>> versionBoardHandlers = new LinkedHashMap<>();
        Map<String, Map<String, List<String>>> defaultBoardHandlers = new LinkedHashMap<>();
        var routing = chapterMode ? departmentRouting(typeId) : PptDepartmentRouting.EMPTY;
        var boardHandlerDepartments = new HashSet<String>();
        if (chapterMode) {
            persistence.routingKeywords(typeId).forEach(row -> boardHandlerDepartments.add(row.department()));
            boardHandlerDepartments.addAll(routing.policies().keySet());
        }
        Set<String> usedTitles = new java.util.TreeSet<>();
        var configuredTitles = configuredImport ? configuredTitleNames(typeId) : Set.<String>of();
        Set<String> usedSections = new HashSet<>();
        String defaultBoard = noBoardMode ? singleConfiguredBoard(typeId) : null;
        for (var assignment : assignments) {
            boolean corrected = configuredImport && assignment != null && assignment.recognitionMode() != null;
            var page = assignment == null ? null : corrected
                    ? pagesByNumber.get(assignment.page()) : pending.get(assignment.page());
            if (assignment != null && page != null) {
                pagesByNumber.remove(assignment.page());
                pending.remove(assignment.page());
            }
            if (page == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "页面归属已变化，请刷新后确认");
            if (assignment.createBoard() && page.departmentRouted()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "按部门分派的页面无需新建板块");
            }
            if (corrected) {
                if ((assignment.pageTitle() != null && assignment.pageTitle().strip().length() > 512)
                        || assignment.title() == null || assignment.title().strip().length() > 512
                        || !CONFIGURABLE_PAGE_MODES.contains(assignment.recognitionMode())) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "页面标题或识别范围无效");
                }
                if (!assignment.skip() && (page.skipped() || (noBoardMode && !page.departmentRouted())
                        || assignment.useDefaultRecognition() || assignment.refreshRecognition()
                        || (assignment.pageTitle() != null && !Objects.equals(page.title(), assignment.pageTitle().strip()))
                        || !Objects.equals(page.title(), assignment.title().strip())
                        || !Objects.equals(page.mode(), assignment.recognitionMode()))) {
                    corrections.put(page.page(), assignment);
                }
            }
            String section = assignment.skip() || assignment.section() == null || assignment.section().isBlank()
                    ? null : assignment.section().trim();
            String owner = assignment.skip() ? null : assignment.deferOwner() ? "" : assignment.owner();
            if (configuredImport && (noBoardMode || (!chapterMode && page.departmentRouted() && section == null))) {
                if (section != null || owner != null || assignment.remember() || assignment.rememberOwner()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "按部门分派的页面无需设置板块和联系人");
                }
                persistence.setPageAssignment(versionId, page.page(), assignment.skip() ? null : defaultBoard, null, assignment.skip());
                if (corrected && assignment.skip()) {
                    persistence.updatePageRecognition(versionId, page.page(), Objects.requireNonNullElse(assignment.pageTitle(), assignment.title()).strip(),
                            write(List.of()), assignment.recognitionMode());
                }
                continue;
            }
            if (owner != null && !owner.isBlank()) owner = String.join(",", contactIds(owner));
            if (configuredImport) {
                if (!corrected && page.section() != null) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "已匹配页面的板块与联系人不能修改，请重新打开配置");
                }
                var contact = section == null ? null : contacts.get(section);
                // 标题预设仍沿用已有联系人，新增联系人统一在参数配置维护。
                if (!chapterMode && (assignment.rememberOwner() || (contact == null && owner != null))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请在参数配置中维护板块联系人");
                }
                if (contact != null) {
                    if (owner != null && !contact.userId().equals(owner)) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "板块已有联系人，请重新打开配置");
                    }
                    owner = contact.userId();
                }
            }
            if (configuredImport && assignment.skip() && !corrected) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请为每个待识别页面配置板块");
            }
            if (!assignment.skip() && (section == null || section.isBlank() || section.length() > 512)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择板块或填写新板块名称");
            }
            if (configuredImport && !assignment.skip()) {
                usedSections.add(section);
                String pageTitle = corrected ? assignment.title() : page.title();
                String title = importTitleKey(pageTitle, configuredTitles);
                if (!title.isBlank()) {
                    usedTitles.add(title);
                    if (!chapterMode && assignment.handlers() != null) {
                        var ids = handlerUpdates.computeIfAbsent(title, key -> new java.util.TreeSet<>());
                        assignment.handlers().stream().filter(Objects::nonNull)
                                .map(String::strip).filter(id -> !id.isEmpty()).forEach(ids::add);
                    }
                }
                if (assignment.boardHandlers() != null && !assignment.boardHandlers().isEmpty()) {
                    if (!chapterMode || !boards.contains(section)) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择章节归属材料的板块");
                    }
                    for (var selection : assignment.boardHandlers()) {
                        if (selection == null || !boardHandlerDepartments.contains(selection.department())) {
                            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择可用的责任部门");
                        }
                        var policy = routing.policy(selection.department());
                        if (policy != null && !"BOARD".equals(policy.handlerSource())) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "部门经办人规则已变化，请重新核对");
                        }
                        var ids = PptAnomalyController.recipientIds(selection.userIds());
                        if (ids.isEmpty()) continue;
                        mergeBoardHandlers(versionBoardHandlers, section, selection.department(), ids);
                        if (selection.remember()) {
                            boardHandlerAccess.requireMaintenance(selection.department());
                            if (policy == null) {
                                throw new ResponseStatusException(HttpStatus.CONFLICT, "请先为该部门配置板块经办人兜底规则");
                            }
                            mergeBoardHandlers(defaultBoardHandlers, selection.department(), section, ids);
                        }
                    }
                }
            }
            if ((configuredImport || chapterMode) && !assignment.skip() && !boards.contains(section)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择参数配置中已有的板块");
            }
            if (!corrected && page.section() != null && (!page.section().equals(section) || assignment.remember())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "页面归属已变化，请刷新后确认");
            }
            if (assignment.rememberOwner()) {
                if (owner == null || owner.isBlank() || !boards.contains(section)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择正式板块和板块联系人");
                }
                defaultOwners.add(section);
            }
            if (owner != null) {
                if (!assignment.deferOwner()) owner = requireContactGroup(owner);
                String existing = owners.putIfAbsent(section, owner);
                if (existing != null && !existing.equals(owner)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "同一板块的联系人名单必须一致");
                }
            }
            persistence.setPageAssignment(versionId, page.page(), section, owner, assignment.skip());
            // 版本内分派已保存，只有具备维护权限时才收集全局默认标题设置。
            if (!chapterMode && maintainDefaults && corrected && !assignment.skip() && boards.contains(section)) {
                String title = importTitleKey(assignment.title(), configuredTitles);
                if (!title.isBlank()) {
                    var rule = new ConfirmedTitleRule(section, assignment.recognitionMode());
                    var previousRule = confirmedTitles.putIfAbsent(title, rule);
                    if (previousRule != null && !previousRule.equals(rule)) conflictingTitles.add(title);
                }
            }
            if (corrected && assignment.skip()) {
                persistence.updatePageRecognition(versionId, page.page(), Objects.requireNonNullElse(assignment.pageTitle(), assignment.title()).strip(),
                        write(List.of()), assignment.recognitionMode());
            }
            if (!assignment.skip() && assignment.remember()) {
                if (chapterMode) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "章节归属材料不支持保存默认标题归属");
                }
                if (!boards.contains(section)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "只有正式板块可以保存默认标题归属");
                }
                String selectedTitle = corrected ? assignment.title() : page.title();
                String title = importTitleKey(selectedTitle, configuredTitles);
                if (title.isBlank()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无标题页面不能设为默认映射");
                }
                persistence.rememberSection(title, section, typeId);
                if (!section.equals(persistence.rememberedSection(title, typeId))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "该标题已有其他默认映射，请刷新后确认");
                }
            }
        }
        if (!corrections.isEmpty()) {
            try (InputStream input = originalFile(versionId).resource().getInputStream()) {
                parseSlides(typeId, input, previousTitlePages(persistence.previousAnalyzed(versionId)), corrections, true, Map.of(),
                        (page, title, texts, mode, match, recognition, originalTitle, pageText, chapter, chapterSection) -> {
                            persistence.updatePageRecognition(versionId, page, title, write(texts), mode.name());
                            // 规则冲突修正后，纳入无板块材料的部门扫描。
                            if (noBoardMode && canScanForDepartment(mode)) {
                                persistence.saveSlideRouting(versionId, page, chapter, true);
                            }
                        });
            } catch (IOException e) {
                throw new IllegalStateException("重新提取 PPT 页面失败", e);
            }
        }
        if (!noBoardMode && pending.values().stream().anyMatch(page -> chapterMode ? !boards.contains(page.section())
                : page.section() == null && !page.departmentRouted())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请确认所有待归属页面");
        }
        if (configuredImport) {
            for (var page : pending.values()) {
                if (noBoardMode || page.departmentRouted()) continue;
                usedSections.add(page.section());
                if (page.title() != null && !unnumberedTitle(page.title()).isBlank()) {
                    usedTitles.add(importTitleKey(page.title(), configuredTitles));
                }
                var contact = contacts.get(page.section());
                String owner = owners.getOrDefault(page.section(), contact == null ? null : contact.userId());
                if (owner != null) owners.putIfAbsent(page.section(), owner);
                persistence.setPageAssignment(versionId, page.page(), page.section(), owner, false);
            }
        }
        // 章节归属仍允许有维护权限的用户在导入时补齐默认联系人。
        if (configuredImport && chapterMode && maintainDefaults) {
            var configuredOwners = new HashSet<String>();
            for (var boardOwner : boardOwners) {
                if (contactGroup(boardOwner.owner()) != null) configuredOwners.add(boardOwner.name());
            }
            for (String section : usedSections) {
                String owner = owners.get(section);
                if (!configuredOwners.contains(section) && owner != null && !owner.isBlank()) defaultOwners.add(section);
            }
        }
        for (String board : newBoards) persistence.ensureBoard(board, typeId);
        var sharedBoards = maintainDefaults && !defaultOwners.isEmpty()
                ? persistence.sharedConfigTypes("board") : List.<PptAnomalyMapper.SharedConfigType>of();
        for (String board : defaultOwners) {
            for (long member : PptConfigMaterialTypes.memberIds(sharedBoards, board, typeId)) {
                persistence.rememberBoardOwner(board, owners.get(board), member);
            }
        }
        var sharedTitles = maintainDefaults && (!confirmedTitles.isEmpty() || !handlerUpdates.isEmpty())
                ? persistence.sharedConfigTypes("title") : List.<PptAnomalyMapper.SharedConfigType>of();
        for (var entry : confirmedTitles.entrySet()) {
            String title = entry.getKey();
            if (conflictingTitles.contains(title)) continue;
            String section = entry.getValue().section();
            var members = PptConfigMaterialTypes.memberIds(sharedTitles, title, typeId);
            boolean updateScope = persistence.scanRules(typeId).stream()
                    .noneMatch(rule -> importTitleKey(rule.title(), configuredTitles).equals(title));
            for (long member : members) {
                persistence.rememberSection(title, section, member);
                if (updateScope) persistence.rememberScope(title, entry.getValue().mode(), member);
            }
        }
        for (var entry : handlerUpdates.entrySet()) {
            // 写入默认经办人时与配置页共用标题锁。
            var members = PptConfigMaterialTypes.memberIds(sharedTitles, entry.getKey(), typeId);
            if (maintainDefaults) {
                for (long member : members) persistence.lockConfiguredTitle(entry.getKey(), member);
            }
            for (String id : entry.getValue()) {
                var person = ledgerPerson(id);
                if (person == null || person.depts().isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有所属部门的标题经办人：" + entry.getKey());
                }
                if (maintainDefaults) {
                    // 即使本次没有命中该部门，也记住上传时确认的标题经办人。
                    for (long member : members) {
                        for (String department : person.depts()) {
                            persistence.insertTitleHandler(entry.getKey(), department, person.userId(), member);
                        }
                    }
                }
            }
        }
        if (configuredImport) {
            // 导入页提交的标题经办人是该标题的完整兜底名单。
            var effectiveHandlers = new LinkedHashMap<>(configuredTitleHandlers(typeId));
            for (var entry : handlerUpdates.entrySet()) {
                effectiveHandlers.put(entry.getKey(), entry.getValue().stream().map(this::ledgerPerson).toList());
            }
            // 识别快照按完整标题取人，预设配置继续使用原有配置键。
            var presets = new HashMap<>(effectiveHandlers);
            for (var a : assignments) {
                if (a.skip() || a.pageTitle() == null || a.title() == null) continue;
                String key = importTitleKey(a.title(), configuredTitles);
                if (presets.containsKey(key)) effectiveHandlers.put(a.pageTitle().strip(), presets.get(key));
            }
            var keywordHandlers = configuredDepartmentKeywordHandlers(versionId);
            var departments = keywordHandlers.keySet().stream().map(PptAnomalyMapper.DepartmentMapping::department)
                    .distinct().toList();
            if (chapterMode) {
                var ids = versionBoardHandlers.values().stream().flatMap(departmentsByBoard -> departmentsByBoard.values().stream())
                        .flatMap(List::stream).distinct().toList();
                if (!ledgerPeople(ids).keySet().containsAll(ids)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择人员台账中的经办人");
                }
                if (!defaultBoardHandlers.isEmpty()) saveDefaultBoardHandlers(typeId, defaultBoardHandlers);
                persistence.saveImportBoardHandlers(versionId, write(versionBoardHandlers));
            }
            var sectionContacts = chapterMode ? chapterSectionContacts(typeId) : Map.<String, List<String>>of();
            new PptImportSnapshotWriter(persistence, mapper).save(versionId, effectiveHandlers, keywordHandlers,
                    departmentIgnoredPages(versionId, departments), chapterMode, sectionContacts, departmentRouting(typeId),
                    versionBoardHandlers);
        }
    }

    private static void mergeBoardHandlers(Map<String, Map<String, List<String>>> target, String key,
                                           String scope, List<String> ids) {
        target.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).merge(scope, ids,
                (existing, added) -> java.util.stream.Stream.concat(existing.stream(), added.stream()).distinct().toList());
    }

    private void saveDefaultBoardHandlers(long typeId, Map<String, Map<String, List<String>>> additions) {
        var boardIds = new LinkedHashMap<String, Long>();
        persistence.routingBoards(typeId).forEach(board -> boardIds.put(board.name(), board.id()));
        var rules = editableDepartmentRoutings(typeId, additions::containsKey, boardIds);
        additions.forEach((department, boards) -> {
            if (!boardIds.keySet().containsAll(boards.keySet())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "板块配置已变化，请重新核对");
            }
            var rule = rules.get(department);
            if (rule == null || !"BOARD".equals(rule.handlerSource())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "部门经办人规则已变化，请重新核对");
            }
            var combined = new LinkedHashMap<Long, List<String>>();
            boardIds.forEach((name, id) -> {
                var ids = new LinkedHashSet<>(rule.boardHandlers().getOrDefault(name, List.of()));
                ids.addAll(boards.getOrDefault(name, List.of()));
                if (!ids.isEmpty()) combined.put(id, List.copyOf(ids));
            });
            saveDepartmentRouting(typeId, department, rule.sectionMode(), rule.handlerSource(), rule.presetHandlers(), combined);
        });
    }

    /** 按当前配置预览最新已识别版本的差异，只读取识别和反馈数据。 */
    @Transactional(GaussConfig.TX_NAME)
    public PptReRecognition.Preview previewReRecognition(long versionId, String userId) {
        return reRecognize(versionId, userId, null, Set.of());
    }

    /** 按用户已核对的修订应用差异，并处理勾选了重新确认的已完成事项。 */
    @Transactional(GaussConfig.TX_NAME)
    public PptReRecognition.Preview confirmReRecognition(long versionId, String userId, String revision, List<String> reopenKeys) {
        if (revision == null || revision.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先预览重新识别结果");
        }
        return reRecognize(versionId, userId, revision, reopenKeys == null ? Set.of() : new HashSet<>(reopenKeys));
    }

    /** 预览和提交共用识别口径；提交时在锁内重新计算并校验。 */
    private PptReRecognition.Preview reRecognize(long versionId, String userId, String revision, Set<String> reopenKeys) {
        requireVersionManager(versionId, userId);
        // 先锁批次，再锁版本；批次锁协调版本发布，版本锁协调反馈提交和分派。
        Long batchId = persistence.versionBatchId(versionId);
        if (batchId == null || persistence.lockBatch(batchId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "材料批次不存在");
        }
        if (!"ANALYZED".equals(persistence.lockVersion(versionId)) || !persistence.isLatestAnalyzedVersion(versionId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请对本批次最新的已识别版本操作");
        }
        if (persistence.slideCount(versionId) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该版本缺少已提取的页面，无法重新识别");
        }
        var writer = new PptImportSnapshotWriter(persistence, mapper);
        var keywordHandlers = configuredDepartmentKeywordHandlers(versionId);
        var departments = keywordHandlers.keySet().stream().map(PptAnomalyMapper.DepartmentMapping::department).distinct().toList();
        // 重识别复用本版本核对时追加的板块经办人。
        long typeId = versionMaterialScope(versionId);
        boolean chapterMode = chapterSectionMode(typeId);
        var sectionContacts = chapterMode ? chapterSectionContacts(typeId) : Map.<String, List<String>>of();
        var routing = departmentRouting(typeId);
        var matches = writer.recognize(persistence.reRecognitionSlides(versionId), configuredTitleHandlers(typeId),
                keywordHandlers, departmentIgnoredPages(versionId, departments), chapterMode, sectionContacts, routing,
                chapterMode ? versionBoardHandlers(versionId) : Map.of());
        var existing = persistence.reRecognitionFindings(versionId);
        var plan = PptReRecognition.compare(existing, matches, handlerInheritance, routing);
        // 原事项包含最新反馈和分派修订，预览后发生的改动会使旧标识失效。
        String currentRevision = PptImportSnapshotWriter.fingerprint(write(List.of(versionId, existing, matches)));
        var preview = new PptReRecognition.Preview(currentRevision, plan.changes(), plan.unchanged());
        if (revision == null) return preview;
        if (!currentRevision.equals(revision)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "识别配置或反馈已变化，请刷新预览后确认");
        }
        var reopenable = new HashSet<>(plan.changes().stream().filter(PptReRecognition.Change::canReopen)
                .map(PptReRecognition.Change::key).toList());
        if (!reopenable.containsAll(reopenKeys)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "只能将本次新增经办人的已完成事项设为待确认");
        }
        applyReRecognition(versionId, userId, writer, plan, reopenKeys, routing);
        return preview;
    }

    /** 原地更新可应用的差异，保留原事项主键和关联反馈。 */
    private void applyReRecognition(long versionId, String userId, PptImportSnapshotWriter writer,
                                    PptReRecognition.Plan plan, Set<String> reopenKeys, PptDepartmentRouting routing) {
        // 已退出和人工删除的事项仍占用原序号，新事项从全量最大序号之后追加。
        int nextSequence = persistence.maxFindingSequence(versionId);
        boolean notify = false;
        for (var entry : plan.entries()) {
            var change = entry.change();
            var finding = entry.existing();
            var match = entry.match();
            switch (change.action()) {
                case ADD -> {
                    writer.insert(versionId, ++nextSequence, match);
                    notify |= !match.handlers().isEmpty();
                }
                case REMOVE -> persistence.archiveReRecognitionFinding(finding.id());
                case RESTORE_MANUAL -> persistence.restoreManualFinding(finding.id(),
                        finding.handlers().isEmpty() ? "UNASSIGNED" : "PENDING_FEEDBACK");
                case SECTION -> persistence.updateRecognizedFindingSection(finding.id(), match.section());
                case UPDATE, RESTORE, ASSIGN -> {
                    if (routing.policy(match.department()) != null && !Objects.equals(finding.section(), match.section())) {
                        persistence.updateRecognizedFindingSection(finding.id(), match.section());
                    }
                    var selected = new LinkedHashSet<>(finding.handlers());
                    selected.addAll(change.addedHandlers());
                    if (!change.addedHandlers().isEmpty()) {
                        rememberCompletedAssignment(finding.id(), finding.status(), finding.handlers());
                        preserveFeedbackLayout(finding.id(), finding.handlers(), List.copyOf(selected));
                        for (String handler : change.addedHandlers()) persistence.addAssignmentHandler(finding.id(), handler);
                    }
                    if (change.action() == PptReRecognition.Action.ASSIGN && !reopenKeys.contains(change.key())) {
                        if ("UNASSIGNED".equals(finding.status())
                                || (selected.size() > 1 && !change.addedHandlers().isEmpty())) {
                            persistence.findingStatus(finding.id(), "PENDING_FEEDBACK");
                        }
                    } else {
                        persistence.resetHandlerFeedbackCompletion(finding.id());
                        persistence.updateReRecognitionFinding(finding.id(), match.keywordLabel(), write(match.sortedKeywords()),
                                match.evidenceText(), match.fingerprint(),
                                selected.isEmpty() ? "UNASSIGNED" : "PENDING_FEEDBACK");
                    }
                    notify |= !change.addedHandlers().isEmpty();
                }
                case REVIEW -> { }
            }
        }
        // 提交成功后再让通知任务读取结果，沿用现有待反馈通知的去重规则。
        if (notify) notifier.notifyVersionAfterCommit(versionId);
        var applied = plan.changes().stream().filter(change -> change.action() != PptReRecognition.Action.REVIEW)
                .collect(java.util.stream.Collectors.groupingBy(PptReRecognition.Change::action, java.util.stream.Collectors.counting()));
        if (!applied.isEmpty()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class)
                            .info("材料重新识别已提交，版本 {}，操作人 {}，变更 {}", versionId, userId, applied);
                }
            });
        }
    }

    /** 计算各部门按当前规则应忽略的页面。 */
    private Map<String, Set<Integer>> departmentIgnoredPages(long versionId, List<String> departments) {
        if (departments.isEmpty()) return Map.of();
        var materialType = resolveMaterialType(persistence.versionBatchId(versionId), null);
        long typeId = materialScope(materialType);
        var rulesByDepartment = effectiveDepartmentIgnoreRules(materialType, departments);
        if (rulesByDepartment.values().stream().noneMatch(rules -> rules.stream().anyMatch(PptAnomalyMapper.IgnoreRule::enabled))) {
            return Map.of();
        }

        var originalTitles = new HashMap<Integer, String>();
        var pageTexts = new HashMap<Integer, String>();
        var chapters = new HashMap<Integer, Integer>();
        // 使用原始 PPT 的全页文本及全部页码，跳过的章节首页仍参与判断章节边界。
        try (InputStream input = originalFile(versionId).resource().getInputStream()) {
            parseSlides(typeId, input, previousTitlePages(persistence.previousAnalyzed(versionId)), Map.of(), false, Map.of(),
                    (page, title, texts, mode, match, recognition, originalTitle, pageText, chapter, chapterSection) -> {
                        originalTitles.put(page, originalTitle);
                        pageTexts.put(page, pageText);
                        if (chapter != null) chapters.put(page, chapter);
                    });
        } catch (IOException e) {
            throw new IllegalStateException("读取部门忽略规则所需的 PPT 原始内容失败", e);
        }
        var pages = persistence.pageAssignments(versionId);
        Map<String, Set<Integer>> ignored = new HashMap<>();
        rulesByDepartment.forEach((department, rules) -> ignored.put(department,
                PptMaterialIgnoreRule.ignoredPages(pages, originalTitles, pageTexts, chapters, rules)));
        return ignored;
    }

    /** 组装指定材料类型下各部门的独立配置。 */
    List<PptKeywordConfigController.ScopedDepartmentSettings> scopedDepartmentSettings() {
        var rows = persistence.scopedDepartmentSettings(null);
        var people = ledgerPeople(rows.stream().flatMap(row -> readList(row.supervisorIds()).stream()).toList());
        return rows.stream().map(row -> new PptKeywordConfigController.ScopedDepartmentSettings(
                row.materialType(), row.department(), readList(row.supervisorIds()).stream()
                        .map(id -> people.getOrDefault(id, new DirectoryPerson(id, id, List.of()))).toList(),
                new PptKeywordConfigController.DepartmentIgnoreSettings(row.customRules(), readDepartmentRules(row)),
                row.keywordHandlers(), row.feedbackUrl(), row.supervisorNotification())).toList();
    }

    /** 解析部门忽略规则存储内容。 */
    private List<PptAnomalyMapper.DepartmentIgnoreRule> readDepartmentRules(PptAnomalyMapper.ScopedDepartmentSettings row) {
        if (!row.customRules()) return List.of();
        try {
            return mapper.readValue(row.ignoreRules(), new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("读取部门忽略规则失败", e);
        }
    }

    /** 保存材料类型与部门组合下的督办人、规则和反馈地址。 */
    void saveScopedDepartmentSettings(long typeId, String name, List<String> ids, boolean custom,
            List<PptAnomalyMapper.DepartmentIgnoreRule> rules, String feedbackUrl, boolean updateFeedbackUrl) {
        persistence.saveScopedDepartmentSettings(typeId, new PptAnomalyMapper.ScopedDepartmentSettings(
                null, name, write(ids), custom, write(rules), false, feedbackUrl, true), updateFeedbackUrl);
    }

    /** 合成材料类型默认规则和该部门的覆盖规则。 */
    Map<String, List<? extends PptAnomalyMapper.IgnoreRule>> effectiveDepartmentIgnoreRules(String materialType,
                                                                                          List<String> departments) {
        var defaults = materialIgnoreRules(materialType);
        long typeId = materialScope(materialType);
        var scoped = typeId == 0 ? Map.<String, PptAnomalyMapper.ScopedDepartmentSettings>of()
                : persistence.scopedDepartmentSettings(typeId).stream().collect(java.util.stream.Collectors.toMap(
                    PptAnomalyMapper.ScopedDepartmentSettings::department, row -> row));
        Map<String, List<? extends PptAnomalyMapper.IgnoreRule>> effective = new LinkedHashMap<>();
        for (String department : departments) {
            var settings = scoped.get(department);
            var departmentRules = settings == null ? List.<PptAnomalyMapper.DepartmentIgnoreRule>of() : readDepartmentRules(settings);
            if (departmentRules.isEmpty()) {
                effective.put(department, defaults);
                continue;
            }
            var combinedRules = new ArrayList<PptAnomalyMapper.IgnoreRule>(defaults);
            combinedRules.addAll(departmentRules);
            effective.put(department, combinedRules);
        }
        return effective;
    }

    /** 读取启用关键字分派的部门及对应经办人。 */
    private Map<PptAnomalyMapper.DepartmentMapping, List<String>> configuredDepartmentKeywordHandlers(long versionId) {
        var assignments = persistence.analysisDepartmentKeywords(versionId);
        var directory = ledgerPeople(assignments.stream().map(PptAnomalyMapper.DepartmentKeywordHandler::userId)
                .filter(Objects::nonNull).toList());
        Map<PptAnomalyMapper.DepartmentMapping, List<String>> result = new LinkedHashMap<>();
        for (var assignment : assignments) {
            var mapping = new PptAnomalyMapper.DepartmentMapping(assignment.keyword(), assignment.department());
            var handlers = result.computeIfAbsent(mapping, key -> new ArrayList<>());
            if (assignment.userId() != null && directory.containsKey(assignment.userId())) {
                handlers.add(assignment.userId());
            }
        }
        return result;
    }

    /** 归一化导入标题，以便与已有配置比较。 */
    private static String importTitleKey(String title, Set<String> configuredTitles) {
        if (title == null) return "";
        String value = title.strip();
        return configuredTitles.contains(value) ? value : unnumberedTitle(value);
    }

    /** 锁定未完成识别的版本并校验版本管理权限。 */
    private void lockImport(long versionId, String userId) {
        String status = persistence.lockVersion(versionId);
        if (status == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        requireVersionManager(versionId, userId);
        if ("ANALYZED".equals(status)) throw new ResponseStatusException(HttpStatus.CONFLICT, "版本已识别");
    }

    /** 按用户权限读取版本事项，并按需筛选部门。 */
    public List<Finding> overview(long versionId, String department, String userId) {
        return overview(versionId, department, userId, false);
    }

    /** 按用户权限读取版本事项，并按需筛选部门。 */
    public List<Finding> overview(long versionId, String department, String userId, boolean admin) {
        boolean uploader = userId != null && userId.equals(persistence.versionUploader(versionId));
        // 事项经办关系取本版本快照，后续修改标题配置不会替换已分派的经办人。
        Set<Long> mine = new HashSet<>(persistence.recipientFindingIds(versionId, userId));
        var ownDepartments = recordDepartments(userId, false);
        var assignedDepartments = admin || mine.isEmpty() ? Set.<String>of() : assignedDepartments(versionId, userId);
        boolean manager = admin || isFeedbackManager(userId);
        List<Finding> all = persistence.findings(versionId).stream()
                .filter(row -> admin || mine.contains(row.id())
                        || canSeeFinding(row, userId, uploader, ownDepartments, assignedDepartments))
                .map(row -> finding(row, ownDepartments, manager, mine.contains(row.id()))).toList();
        if (department == null || department.isBlank()) return all;
        return all.stream().filter(f -> f.departments().contains(department)).toList();
    }

    record DirectoryFindings(List<Finding> visible, List<Finding> assigned, Set<Long> myIds) {}

    /** 反馈目录的可见事项和经办事项复用同一份版本数据。 */
    DirectoryFindings directoryFindings(long versionId, String ownerId, String userId, boolean admin) {
        return directoryFindings(versionId, ownerId, userId, admin, null);
    }

    /** 读取反馈目录事项并计算当前用户自己的分派范围。 */
    DirectoryFindings directoryFindings(long versionId, String ownerId, String userId, boolean admin, String linkedDepartment) {
        Set<Long> mine = new HashSet<>(persistence.recipientFindingIds(versionId, userId));
        Set<Long> assigned = userId.equals(ownerId) ? mine : new HashSet<>(persistence.recipientFindingIds(versionId, ownerId));
        var ownDepartments = recordDepartments(userId, false);
        var assignedDepartments = admin || mine.isEmpty() ? Set.<String>of() : assignedDepartments(versionId, userId);
        boolean manager = isFeedbackManager(userId);
        boolean uploader = !admin && userId.equals(persistence.versionUploader(versionId));
        var visible = new ArrayList<Finding>();
        var ownerFindings = new ArrayList<Finding>();
        var rows = persistence.findings(versionId).stream()
                .sorted(Comparator.comparingInt(PptAnomalyMapper.FindingRow::page)
                        .thenComparingInt(PptAnomalyMapper.FindingRow::sequence))
                .toList();
        for (var row : rows) {
            boolean myFinding = mine.contains(row.id());
            if (admin || myFinding || (linkedDepartment != null && readList(row.departments()).contains(linkedDepartment))
                    || canSeeFinding(row, userId, uploader, ownDepartments, assignedDepartments)) {
                visible.add(finding(row, ownDepartments, admin || manager, myFinding));
            }
            if (assigned.contains(row.id())) {
                ownerFindings.add(finding(row, ownDepartments, manager, myFinding));
            }
        }
        return new DirectoryFindings(visible, ownerFindings, mine);
    }

    /** 读取指定经办人的事项，并标明当前用户是否可编辑。 */
    public List<Finding> recordFindings(long versionId, String recordOwner, String userId) {
        Set<Long> assigned = new HashSet<>(persistence.recipientFindingIds(versionId, recordOwner));
        var mine = userId.equals(recordOwner) ? assigned : new HashSet<>(persistence.recipientFindingIds(versionId, userId));
        var ownDepartments = recordDepartments(userId, false);
        boolean manager = isFeedbackManager(userId);
        return persistence.findings(versionId).stream()
                .filter(row -> assigned.contains(row.id()))
                .map(row -> finding(row, ownDepartments, manager, mine.contains(row.id())))
                .toList();
    }

    /** 依据事项经办关系及部门可见范围判断反馈读取权限。 */
    private boolean canReadFeedback(long findingId, String owner, String userId) {
        if (isCurrentHandler(findingId, userId) || isFeedbackManager(userId)) return true;
        List<String> departments = readList(persistence.findingDepartments(findingId));
        return departments.isEmpty() ? canView(owner, userId)
                : inDepartment(departments, userId) || inAssignedDepartment(findingId, departments, userId);
    }

    /** 根据管理权限、部门归属和经办关系判断反馈可见性。 */
    boolean canReadFeedback(long findingId, String userId) {
        var finding = persistence.findingOwner(findingId);
        return finding != null && canReadFeedback(findingId, finding.userId(), userId);
    }

    /** 判断事项是否属于共享链接所指定的责任部门。 */
    boolean isSharedDepartmentFinding(long findingId, String department) {
        if (department == null || department.isBlank()
                || !readList(persistence.findingDepartments(findingId)).contains(department)) return false;
        Long versionId = persistence.findingVersionId(findingId);
        return versionId != null && isSharedDepartmentNotification(versionId, department);
    }

    /** 按事项部门、负责人和上传人关系判断可见性。 */
    private boolean canSeeFinding(PptAnomalyMapper.FindingRow row, String userId, boolean uploader,
                                  List<String> ownDepartments, Set<String> assignedDepartments) {
        List<String> departments = readList(row.departments());
        if (!departments.isEmpty()) {
            return departments.stream().anyMatch(name -> ownDepartments.contains(name) || assignedDepartments.contains(name));
        }
        return (row.owner() == null && uploader) || canView(row.owner(), userId);
    }

    /** 归集当前用户在该材料版本涉及的责任部门。 */
    private Set<String> assignedDepartments(long versionId, String userId) {
        var departments = new HashSet<String>();
        for (String json : persistence.recipientFindingDepartments(versionId, userId)) {
            departments.addAll(readList(json));
        }
        return departments;
    }

    /** 跨部门经办关系仅授予同一版本内责任部门的当前反馈读取权限。 */
    private boolean inAssignedDepartment(long findingId, List<String> departments, String userId) {
        if (departments.isEmpty() || userId == null) return false;
        Long versionId = persistence.findingVersionId(findingId);
        return versionId != null && departments.stream().anyMatch(assignedDepartments(versionId, userId)::contains);
    }

    /** 判断用户所在部门是否与事项部门相交。 */
    private boolean inDepartment(List<String> departments, String userId) {
        var person = ledgerPerson(userId);
        return person != null && departments.stream().anyMatch(person.depts()::contains);
    }

    /** 判断当前会话是否具备管理材料反馈的角色。 */
    private boolean isFeedbackManager(String userId) {
        return userId != null && PptAnomalyController.isProductDepartmentUser(userId, people);
    }

    /** 核对用户是否为当前仍有效的事项经办人。 */
    private boolean isCurrentHandler(long findingId, String userId) {
        return userId != null && persistence.isFindingRecipient(findingId, userId);
    }

    /** 判断当前用户与负责人是否为同一人或属于相同部门。 */
    private boolean canView(String ownerId, String userId) {
        if (userId == null || ownerId == null) return false;
        if (userId.equals(ownerId)) return true;
        var viewer = ledgerPerson(userId);
        var owner = ledgerPerson(ownerId);
        return viewer != null && owner != null && owner.depts().stream().anyMatch(viewer.depts()::contains);
    }

    /** 确认当前用户可见页面事项后返回页面元数据。 */
    public Slide feedbackSlide(long versionId, int pageNo, String userId, boolean admin) {
        return feedbackSlide(versionId, pageNo, userId, admin, null);
    }

    /** 按反馈页面的访问条件读取关联 PPT 页面。 */
    private Slide feedbackSlide(long versionId, int pageNo, String userId, boolean admin, String department) {
        boolean uploader = userId != null && userId.equals(persistence.versionUploader(versionId));
        Set<Long> mine = new HashSet<>(persistence.recipientFindingIds(versionId, userId));
        var ownDepartments = admin ? List.<String>of() : recordDepartments(userId, false);
        var assignedDepartments = admin || mine.isEmpty() ? Set.<String>of() : assignedDepartments(versionId, userId);
        if (persistence.findingsOnPage(versionId, pageNo).stream()
                .noneMatch(row -> admin || mine.contains(row.id()) || Objects.equals(row.owner(), userId)
                            || (department != null && !department.isBlank() && readList(row.departments()).contains(department))
                            || canSeeFinding(row, userId, uploader, ownDepartments, assignedDepartments))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "页面不存在");
        }
        return slide(versionId, pageNo);
    }

    /** 校验预览权限并按需生成和缓存 PPT 页面图片。 */
    public Resource slidePreview(long versionId, int pageNo, String userId) {
        return slidePreview(versionId, pageNo, userId, false);
    }

    /** 校验预览权限并按需生成和缓存 PPT 页面图片。 */
    public Resource slidePreview(long versionId, int pageNo, String userId, boolean admin) {
        return slidePreview(versionId, pageNo, userId, admin, null);
    }

    /** 校验页面预览权限并返回可用的预览资源。 */
    Resource slidePreview(long versionId, int pageNo, String userId, boolean admin, String department) {
        String sharedDepartment = !admin && isSharedDepartmentNotification(versionId, department) ? department : null;
        feedbackSlide(versionId, pageNo, userId, admin, sharedDepartment);
        return renderSlidePreview(versionId, pageNo);
    }

    /** 供已校验页面权限或已锁定并核验分派收件人的调用方读取原页，避免邮件重复查询页面归属。 */
    Resource renderSlidePreview(long versionId, int pageNo) {
        Path original = originalPptPath(versionId);
        // 预览图片按版本及页码缓存，首次访问时才渲染原始 PPT。
        Path target = storageDir.resolve("previews-v2").resolve(Long.toString(versionId)).resolve(pageNo + ".png");
        if (!Files.isRegularFile(pdfPreviews.pdfPath(original)) && Files.isRegularFile(target))
            return new FileSystemResource(target);
        if (!previewRenderer.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预览正在生成，请稍后重试");
        }
        try {
            Path pdfPreview = pdfPreviews.cachedPreview(original, pageNo);
            if (pdfPreview != null) return new FileSystemResource(pdfPreview);
            if (!Files.isRegularFile(target)) renderPreview(versionId, pageNo, target);
            return new FileSystemResource(target);
        } catch (LinkageError e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "原页预览暂时不可用", e);
        } catch (IOException | RuntimeException e) {
            if (e instanceof ResponseStatusException status) throw status;
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "无法生成 PPT 预览", e);
        } finally {
            previewRenderer.release();
        }
    }

    /** 原件路径已由 originalFile 校验存储范围。 */
    Map<Integer, String> originalSlideTitles(long versionId, List<Finding> findings) {
        return originalSlideTitlesByPage(versionId, findings.stream().map(Finding::pageNo).distinct().toList());
    }

    /** 根据原稿提取各页标题，供反馈目录展示。 */
    Map<Integer, String> originalSlideTitlesByPage(long versionId, List<Integer> pageNumbers) {
        if (pageNumbers.isEmpty()) return Map.of();
        Map<Integer, String> titles = new LinkedHashMap<>();
        try (var input = originalFile(versionId).resource().getInputStream()) {
            readOriginalTitles(input, pageNumbers, titles, versionId);
        } catch (IOException | ResponseStatusException e) {
            org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class)
                    .debug("Could not read original slide titles for version {}", versionId, e);
        }
        return titles;
    }

    /** 仅对原稿解析容错，保留已提取的标题，其余页面由调用方使用已保存的标题。 */
    private void readOriginalTitles(InputStream input, List<Integer> pageNumbers, Map<Integer, String> titles,
                                    long versionId) {
        try (var show = PptxReader.open(input)) {
            var slides = show.getSlides();
            for (int page : pageNumbers) {
                if (page > 0 && page <= slides.size()) {
                    titles.computeIfAbsent(page, number ->
                            inferSlideTitle(slides.get(number - 1), show.getPageSize().getHeight(), Set.of()));
                }
            }
        } catch (IOException | RuntimeException e) {
            // POI 读取异常形状或损坏的文件结构时也可能抛出非 POIXMLException 的运行时异常。
            org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class)
                    .warn("Could not parse original slide titles for version {}", versionId, e);
        }
    }

    /** 解析且验证原稿在材料存储目录下的位置。 */
    private Path originalPptPath(long versionId) {
        try {
            return originalFile(versionId).resource().getFile().toPath();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原文件不存在", e);
        }
    }

    /** 给已保存版本关联配套 PDF；只更改预览来源，不重新识别或通知。 */
    public int savePreviewPdf(long versionId, MultipartFile pdf, String userId) {
        String uploader = persistence.versionUploader(versionId);
        if (uploader == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        if (!Objects.equals(userId, uploader)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请由本版本上传人操作");
        }
        if (!previewRenderer.tryAcquire())
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "正在生成预览，请稍后重试");
        try {
            Path original = originalPptPath(versionId);
            int pages;
            try (var input = Files.newInputStream(original); var show = PptxReader.open(input)) {
                pages = show.getSlides().size();
            }
            byte[] bytes = pdfPreviews.validate(pdf, pages);
            Path source = pdfPreviews.pdfPath(original);
            boolean created = !Files.exists(source);
            pdfPreviews.save(original, bytes);
            if (created && TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) {
                            try {
                                Files.deleteIfExists(source);
                            } catch (IOException e) {
                                org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class)
                                        .warn("无法清理导入失败的预览 PDF {}", source, e);
                            }
                        }
                    }
                });
            }
            return pages;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "无法保存预览 PDF", e);
        } finally {
            previewRenderer.release();
        }
    }

    /** 导入前验证配套 PDF 与所解析的 PPT 页数一致。 */
    public ImportReview previewImport(Long batchId, MultipartFile file, MultipartFile pdf) {
        return previewImport(batchId, file, pdf, null);
    }

    /** 解析 PPT 并返回用于核对分派的导入预览。 */
    public ImportReview previewImport(Long batchId, MultipartFile file, MultipartFile pdf, String materialType) {
        var review = previewImport(batchId, file, materialType);
        if (pdf != null) {
            if (!previewRenderer.tryAcquire())
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "正在生成预览，请稍后重试");
            try {
                pdfPreviews.validate(pdf, review.pages().size());
            } finally {
                previewRenderer.release();
            }
        }
        return review;
    }

    /** 使用 PPT 原件渲染指定页并保存 PNG 预览。 */
    private void renderPreview(long versionId, int pageNo, Path target) throws IOException {
        try (InputStream input = originalFile(versionId).resource().getInputStream();
             XMLSlideShow show = PptxReader.open(input)) {
            if (pageNo < 1 || pageNo > show.getSlides().size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "页面不存在");
            }
            var image = renderSlide(show.getSlides().get(pageNo - 1), show.getPageSize(), 1440, 1000);
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), "preview-", ".tmp");
            try {
                if (!ImageIO.write(image, "png", temp.toFile())) throw new IOException("PNG encoder unavailable");
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    /** POI 默认回退到原字体，Arial 等字体缺少中文字形时需明确指定备用字体。 */
    static String previewFallbackFont() {
        return PreviewFont.FAMILY;
    }

    private static class PreviewFont {
        static final String FAMILY = findFamily();

        private static String findFamily() {
            var available = java.util.Set.of(java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getAvailableFontFamilyNames());
            for (String family : List.of("Noto Sans CJK SC", "Microsoft YaHei", "SimSun", "WenQuanYi Zen Hei")) {
                if (available.contains(family) && new java.awt.Font(family, java.awt.Font.PLAIN, 12)
                        .canDisplayUpTo("中文例会材料") == -1) return family;
            }
            for (String family : available) {
                if (new java.awt.Font(family, java.awt.Font.PLAIN, 12).canDisplayUpTo("中文例会材料") == -1)
                    return family;
            }
            return java.awt.Font.SANS_SERIF;
        }
    }

    /** 对预览页中需渲染的文本应用可用字体。 */
    private static void applyPreviewFonts(List<XSLFShape> shapes) {
        for (var shape : shapes) {
            if (shape instanceof XSLFGroupShape group) applyPreviewFonts(group.getShapes());
            if (shape instanceof XSLFTable table) {
                for (var row : table.getRows()) for (var cell : row.getCells()) applyPreviewTextFont(cell);
            } else if (shape instanceof XSLFTextShape text) applyPreviewTextFont(text);
        }
    }

    /** 为单个文本对象应用预览字体设置。 */
    private static void applyPreviewTextFont(XSLFTextShape text) {
        for (var paragraph : text.getTextParagraphs()) for (var run : paragraph.getTextRuns()) {
            String content = run.getRawText();
            if (content == null || content.isBlank()) continue;
            for (var group : org.apache.poi.common.usermodel.fonts.FontGroup.values()) {
                String family = run.getFontFamily(group);
                if (family == null || new java.awt.Font(family, 0, 12).canDisplayUpTo(content) != -1)
                    run.setFontFamily(previewFallbackFont(), group);
            }
        }
    }

    /** 将 PPT 页渲染为预览图像。 */
    static BufferedImage renderSlide(XSLFSlide slide, java.awt.Dimension size, int width, int height) {
        double scale = Math.min((double) width / size.width, (double) height / size.height);
        var image = new BufferedImage(Math.max(1, (int) Math.ceil(size.width * scale)),
                Math.max(1, (int) Math.ceil(size.height * scale)), BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(org.apache.poi.sl.draw.Drawable.FONT_FALLBACK,
                    Map.of("*", previewFallbackFont()));
            graphics.scale(scale, scale);
            applyPreviewFonts(slide.getShapes());
            slide.draw(graphics);
        } finally {
            graphics.dispose();
        }
        return image;
    }

    /** 导入确认按需渲染当前页，清晰原图同时用于页面展示和查看大图。 */
    public byte[] previewImportImage(MultipartFile file, Long versionId, int pageNo, String userId) {
        return previewImportImage(file, null, versionId, pageNo, userId);
    }

    /** 有配套 PDF 时优先渲染 PDF；无 PDF 时兼容原有 POI 预览。 */
    public byte[] previewImportImage(MultipartFile file, MultipartFile pdf, Long versionId, int pageNo, String userId) {
        if ((file == null) == (versionId == null) || pageNo < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择一个 PPT 来源和有效页码");
        }
        if (file != null) pptFileName(file);
        else requireVersionManager(versionId, userId);
        if (!previewRenderer.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "正在生成预览，请稍后重试");
        }
        try (InputStream input = file != null ? file.getInputStream() : originalFile(versionId).resource().getInputStream();
                XMLSlideShow show = PptxReader.open(input)) {
            if (pageNo > show.getSlides().size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PPT 页面不存在");
            }
            if (pdf != null) return pdfPreviews.renderPng(pdfPreviews.validate(pdf, show.getSlides().size()), pageNo);
            if (versionId != null) {
                Path cached = pdfPreviews.cachedPreview(originalPptPath(versionId), pageNo);
                if (cached != null) return Files.readAllBytes(cached);
            }
            var image = renderSlide(show.getSlides().get(pageNo - 1), show.getPageSize(), 1440, 1000);
            var output = new java.io.ByteArrayOutputStream();
            if (!ImageIO.write(image, "png", output)) throw new IOException("PNG encoder unavailable");
            return output.toByteArray();
        } catch (LinkageError e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "原页预览暂时不可用，可继续确认并识别", e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法生成原页预览，请检查 PPT 文件", e);
        } finally {
            previewRenderer.release();
        }
    }

    /** 读取指定版本和页码的页面元数据。 */
    public Slide slide(long versionId, int pageNo) {
        Slide result = persistence.slide(versionId, pageNo);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "页面不存在");
        return result;
    }

    /** 校验经办权限和反馈内容，保存说明及图片关联。 */
    @Transactional(GaussConfig.TX_NAME)
    public String saveFeedback(long findingId, FeedbackRequest request, String userId) {
        return saveFeedback(findingId, request, List.of(), userId);
    }

    /** 校验用户能够编辑指定事项或所选经办位置。 */
    private void requireFeedbackEditor(long findingId, List<String> departments, String userId) {
        if (!canEditDepartmentFeedback(departments, userId) && !isCurrentHandler(findingId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅产品部、责任部门成员或当前经办人可以编辑反馈");
        }
    }

    /** 判断当前用户是否可以在责任部门范围内修改反馈。 */
    private boolean canEditDepartmentFeedback(List<String> departments, String userId) {
        return isFeedbackManager(userId) || inDepartment(departments, userId);
    }

    /** 持有版本锁时读取最新反馈，仅更新本次提交的经办人分栏。 */
    @Transactional(GaussConfig.TX_NAME)
    public String saveFeedback(long findingId, FeedbackRequest request, List<MultipartFile> attachments, String userId) {
        Long versionId = persistence.findingVersionId(findingId);
        String versionStatus = versionId == null ? null : persistence.lockVersion(versionId);
        var finding = versionStatus == null ? null : persistence.findingAssignment(versionId, findingId);
        if (finding == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "异常不存在");
        var departments = readList(finding.departments());
        requireFeedbackEditor(findingId, departments, userId);
        var handlers = requireAssignedHandlers(findingId);
        var state = persistence.feedbackState(findingId);
        String handler = request.handler() == null ? handlers.get(0) : request.handler();
        requireFeedbackSlot(handlers, handler);
        var slots = feedbackSlots(state, handlers);
        String previousValue = slots.get(handler);
        boolean confirmed = "CONFIRMED".equalsIgnoreCase(request.judgement());
        if (!confirmed && !"NON_ANOMALY".equalsIgnoreCase(request.judgement())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择确认异常或调整为非异常");
        }
        String explanation = prepareFeedbackExplanation(findingId, state, request.explanation(), attachments);
        String judgement = confirmed ? "CONFIRMED" : "NON_ANOMALY";
        if (!explanation.equals(previousValue) || !judgement.equals(state.judgement())) {
            updateEntry(slots, handler, null, explanation, judgement, userId);
            persistence.feedback(findingId, judgement, "[]", combinedFeedback(slots), userId, feedbackLayout.encode(slots));
        }
        return finding.status();
    }

    /** 已继承的多条反馈必须按修订定位，防止旧客户端把整栏覆盖成一条。 */
    private void updateEntry(PptFeedbackLayout.Slots slots, String account, String revision,
                             String value, String judgement, String user) {
        var items = new ArrayList<>(slots.items.getOrDefault(account, List.of()));
        if (items.isEmpty() && revision == null) {
            slots.put(account, value);
            slots.items.remove(account);
            return;
        }
        int index = -1;
        for (int i = 0; i < items.size(); i++) {
            if (revision == null ? items.size() == 1 : revision.equals(items.get(i).revision())) index = i;
        }
        if (index < 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "反馈条目已变更，请刷新后选择条目");
        var before = items.get(index);
        if (value.equals(before.explanation())) return;
        if (value.isEmpty()) items.remove(index);
        else items.set(index, new PptFeedbackLayout.Item(before.origin(), UUID.randomUUID().toString(),
                value, judgement, user, LocalDateTime.now().toString()));
        slots.replaceItems(account, items, this::combineExplanations);
    }

    /** 规范化反馈说明并处理其引用内容。 */
    private String prepareFeedbackExplanation(long findingId, PptAnomalyMapper.FeedbackState state,
                                              String submitted, List<MultipartFile> attachments) {
        String explanation = submitted == null ? "" : submitted;
        if (explanation.getBytes(StandardCharsets.UTF_8).length > MAX_FEEDBACK_BYTES
                || explanation.startsWith(ATTACHMENT_PREFIX)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "补充说明格式不正确或超过 16 KB");
        }
        if (!attachments.isEmpty()) {
            var reusable = new LinkedHashSet<>(feedbackFiles(state.explanation()));
            var previous = persistence.previousFeedback(findingId);
            if (previous != null) reusable.addAll(feedbackFiles(previous.explanation()));
            explanation = storeAttachments(explanation, attachments, reusable);
        }
        return attachments.isEmpty() && isEmptyFeedbackExplanation(explanation) ? "" : explanation;
    }

    public record FeedbackSaveResult(String findingStatus, List<String> completedHandlers) {}

    /** 将请求正文或附件表单中的 UTF-8 数据统一解析为反馈请求，错误格式返回 400。 */
    PptAnomalyModels.SaveFindingFeedbackRequest readFindingFeedbackSubmission(byte[] submission) {
        try {
            var request = mapper.readValue(submission, PptAnomalyModels.SaveFindingFeedbackRequest.class);
            if (request != null) return request;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "反馈提交格式无效", e);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "反馈提交格式无效");
    }

    /** 逐栏保存反馈和附件，在同一事务登记所提交栏位对应的经办人已完成。 */
    @Transactional(GaussConfig.TX_NAME)
    public FeedbackSaveResult saveFindingFeedback(long findingId, PptAnomalyModels.SaveFindingFeedbackRequest request,
                                      List<MultipartFile> attachments, String userId, boolean admin) {
        if (request.drafts() == null || request.drafts().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "没有需要保存的反馈");
        }
        Long versionId = persistence.findingVersionId(findingId);
        String versionStatus = versionId == null ? null : persistence.lockVersion(versionId);
        var finding = versionStatus == null ? null : persistence.findingAssignment(versionId, findingId);
        if (finding == null || (request.complete() && !admin && !canReadFeedback(findingId, userId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "事项不存在");
        }
        if (!"ANALYZED".equals(versionStatus)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成材料识别");
        }
        var departments = readList(finding.departments());
        requireFeedbackEditor(findingId, departments, userId);
        var handlers = requireAssignedHandlers(findingId);
        var state = persistence.feedbackState(findingId);
        if (request.drafts().size() != 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请逐个经办人保存反馈");
        }
        var slots = feedbackSlots(state, handlers);
        var changedHandlers = new HashSet<String>();
        int offset = 0;
        for (var draft : request.drafts()) {
            if (draft == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "反馈栏位不正确");
            }
            requireFeedbackSlot(handlers, draft.handler());
            boolean ownFeedback = userId.equals(draft.handler());
            if (!ownFeedback && !canEditDepartmentFeedback(departments, userId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请保存本人的反馈");
            }
            // 编辑器从反馈历史接口读取分栏修订，其他栏位的更新不构成本栏冲突。
            String revision = slotRevision(state, draft.handler(), slots.get(draft.handler()));
            if (!revision.equals(draft.baseRevision())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "反馈内容已更新，请核对后再保存");
            }
            int count = draft.attachmentCount();
            if (!changedHandlers.add(draft.handler()) || count < 0 || count > attachments.size() - offset
                    || (draft.explanation() == null && (!ownFeedback || count != 0))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "反馈栏位或截图数量不正确");
            }
            offset += count;
        }
        if (offset != attachments.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "反馈截图数量不正确");
        }

        String judgement = Objects.requireNonNullElse(state.judgement(), "CONFIRMED");
        String decision = request.drafts().get(0).decision();
        if ("REVIEW".equals(judgement)) {
            if (!"NON_ANOMALY".equals(decision) && !"CONFIRMED".equals(decision))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "来源判断不一致，请先确认异常判断");
            judgement = decision;
        } else if (decision != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "其他经办人已确认判断，请刷新");
        }
        var original = new LinkedHashMap<>(slots);
        offset = 0;
        for (var draft : request.drafts()) {
            int end = offset + draft.attachmentCount();
            if (draft.explanation() != null) {
                String value = prepareFeedbackExplanation(findingId, state, draft.explanation(), attachments.subList(offset, end));
                updateEntry(slots, draft.handler(), draft.entryId(), value, judgement, userId);
            }
            offset = end;
        }
        if (decision != null || !slots.equals(original)) {
            persistence.feedback(findingId, judgement, "[]", combinedFeedback(slots), userId, feedbackLayout.encode(slots));
        }
        boolean alreadyComplete = PptFeedbackMailTable.isAnalyzed(finding.status());
        if (!alreadyComplete) {
            recordHandlerFeedbackCompletion(findingId, request.drafts().get(0).handler());
        }
        var completed = alreadyComplete ? handlers : completedFeedbackHandlers(findingId);
        String status = finding.status();
        if (!alreadyComplete && completed.containsAll(handlers)) {
            status = markFeedbackComplete(findingId, versionId, departments, judgement);
        }
        return new FeedbackSaveResult(status, completed);
    }

    /** 按经办人及当前反馈权限确认完成事项反馈。 */
    @Transactional(GaussConfig.TX_NAME)
    public String completeFeedback(long findingId, String baseRevision, String userId, boolean admin) {
        Long versionId = persistence.findingVersionId(findingId);
        String versionStatus = versionId == null ? null : persistence.lockVersion(versionId);
        var finding = versionStatus == null ? null : persistence.findingAssignment(versionId, findingId);
        if (finding == null || (!admin && !canReadFeedback(findingId, userId))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "事项不存在");
        }
        if (!"ANALYZED".equals(versionStatus)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成材料识别");
        }
        if (requireAssignedHandlers(findingId).size() > 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请由各经办人分别保存反馈");
        }
        if (PptFeedbackMailTable.isAnalyzed(finding.status())) return finding.status();
        var state = persistence.feedbackState(findingId);
        if (!feedbackRevision(state).equals(baseRevision)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "反馈内容已更新，请重新确认");
        }
        return markFeedbackComplete(findingId, versionId, readList(finding.departments()), state.judgement());
    }

    /** 更新经办反馈完成标记并同步事项状态。 */
    private String markFeedbackComplete(long findingId, long versionId, List<String> departments, String judgement) {
        if ("REVIEW".equals(judgement)) throw new ResponseStatusException(HttpStatus.CONFLICT, "请先核对来源异常判断");
        String nextStatus = "NON_ANOMALY".equals(judgement) ? "ADJUSTED" : "CONFIRMED";
        persistence.findingStatus(findingId, nextStatus);
        notifier.enqueueCompletedDepartments(versionId, departments);
        return nextStatus;
    }

    /** 整理同一事项下各经办位置的反馈顺序。 */
    private List<String> orderedFeedback(Map<String, String> slots) {
        return slots.values().stream().filter(value -> value != null && !value.isEmpty()).toList();
    }

    /** 还原反馈分栏的显示顺序及每栏对应的经办人账号。 */
    Map<String, String> feedbackExplanationSlots(String handlerFeedback, String explanation, List<String> handlers) {
        var order = handlers.isEmpty() ? List.of("") : handlers;
        return feedbackLayout.slots(handlerFeedback, explanation, order);
    }

    /** 保留汇总、通知和旧客户端使用的说明格式，并重排各分栏的截图索引。 */
    private String combinedFeedback(Map<String, String> slots) {
        return combineExplanations(orderedFeedback(slots));
    }

    /** 合并同一栏或同一事项下的多段富文本，重编号引用的截图。 */
    private String combineExplanations(List<String> explanations) {
        if (explanations.size() < 2) return explanations.isEmpty() ? "" : explanations.get(0);
        var files = new ArrayList<String>();
        var body = org.jsoup.Jsoup.parseBodyFragment("").body();
        for (int i = 0; i < explanations.size(); i++) {
            String value = explanations.get(i);
            var section = body.appendElement("div");
            section.appendElement("p").text((i + 1) + ".");
            List<String> images = List.of();
            if (value.startsWith(ATTACHMENT_PREFIX)) {
                try {
                    var content = mapper.readValue(value.substring(ATTACHMENT_PREFIX.length()), FeedbackFiles.class);
                    value = content.explanation();
                    images = content.files();
                } catch (IOException e) {
                    throw new IllegalStateException("无法读取反馈截图索引", e);
                }
            }
            var referencedImages = new HashSet<Integer>();
            if (value.startsWith(FEEDBACK_HTML_PREFIX)) {
                var content = org.jsoup.Jsoup.parseBodyFragment(value.substring(FEEDBACK_HTML_PREFIX.length())).body();
                for (var image : content.select("img[data-feedback-image]")) {
                    String slot = image.attr("data-feedback-image");
                    if (slot.matches("[0-9]{1,8}") && Integer.parseInt(slot) < images.size()) {
                        referencedImages.add(Integer.parseInt(slot));
                        image.attr("data-feedback-image", String.valueOf(files.size() + Integer.parseInt(slot)));
                    } else {
                        image.remove();
                    }
                }
                section.appendChildren(content.childNodesCopy());
            } else if (!value.isEmpty()) {
                section.appendElement("p").text(value).attr("style", "white-space: pre-wrap");
            }
            // 旧纯文本说明的截图没有行内索引，仍须紧跟原条目，不能集中到整栏末尾。
            for (int index = 0; index < images.size(); index++) {
                if (!referencedImages.contains(index)) section.appendElement("img")
                        .attr("data-feedback-image", String.valueOf(files.size() + index));
            }
            files.addAll(images);
        }
        String explanation = FEEDBACK_HTML_PREFIX + body.html();
        return files.isEmpty() ? explanation : ATTACHMENT_PREFIX + write(new FeedbackFiles(explanation, files));
    }

    /** 识别缺少有效内容的反馈说明。 */
    private static boolean isEmptyFeedbackExplanation(String explanation) {
        String text = explanation.startsWith(FEEDBACK_HTML_PREFIX)
                ? org.jsoup.Jsoup.parseBodyFragment(explanation.substring(FEEDBACK_HTML_PREFIX.length())).body().text()
                : explanation;
        return text.codePoints().allMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                || cp == 0x200B || cp == 0xFEFF);
    }

    /** 反馈说明与上传图片文件名索引的存储载荷。 */
    public record FeedbackFiles(String explanation, List<String> files) {}

    /** 保存 PNG 或 JPEG 截图，将反馈说明与附件名封装为 JSON。 */
    private String storeAttachments(String explanation, List<MultipartFile> attachments, Set<String> reusable) {
        if (attachments.size() > 3) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每项反馈最多上传 3 张截图");
        }
        // 截图使用 UUID 文件名存放，反馈记录只保存这些文件名的引用。
        Path directory = storageDir.resolve("feedback");
        List<String> names = new ArrayList<>();
        List<Path> written = new ArrayList<>();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /** 在事务回滚后清理本次写入的文件。 */
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                for (Path file : written) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException e) {
                        org.slf4j.LoggerFactory.getLogger(PptAnomalyService.class).warn("无法清理未保存的反馈附件 {}", file, e);
                    }
                }
            }
        });
        try {
            Files.createDirectories(directory);
            for (MultipartFile attachment : attachments) {
                if (attachment.isEmpty() || attachment.getSize() > MAX_ATTACHMENT_BYTES) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每张截图须在 2 MB 以内");
                }
                byte[] bytes = attachment.getBytes();
                // 图片后缀根据文件头确定，读取附件时还会核对该文件与反馈记录的关联。
                String extension = imageExtension(bytes);
                String reused = null;
                for (String candidate : reusable) {
                    Path file = directory.resolve(candidate);
                    if (candidate.endsWith(extension) && Files.isRegularFile(file) && Files.size(file) == bytes.length
                            && java.util.Arrays.equals(bytes, Files.readAllBytes(file))) {
                        reused = candidate;
                        break;
                    }
                }
                if (reused != null) {
                    names.add(reused);
                    continue;
                }
                String name = UUID.randomUUID() + extension;
                Path file = directory.resolve(name);
                try (var output = Files.newOutputStream(file, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                    written.add(file);
                    output.write(bytes);
                }
                names.add(name);
                reusable.add(name);
            }
            return ATTACHMENT_PREFIX + mapper.writeValueAsString(new FeedbackFiles(explanation, names));
        } catch (IOException e) {
            throw new IllegalStateException("保存反馈附件失败", e);
        }
    }

    /** 依据文件头识别 PNG 或 JPEG 图片类型。 */
    private String imageExtension(byte[] bytes) {
        byte[] png = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        if (bytes.length > 8 && java.util.Arrays.equals(bytes, 0, 8, png, 0, 8)) return ".png";
        if (bytes.length > 3 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xd8
                && bytes[2] == (byte) 0xff) return ".jpg";
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "截图须为 PNG、JPG 或 JPEG");
    }

    /** 校验附件与反馈记录的关联及访问权限后读取图片。 */
    @Transactional(GaussConfig.TX_NAME)
    public Resource feedbackAttachment(long findingId, String name, String userId) {
        return feedbackAttachment(findingId, name, userId, false);
    }

    /** 校验附件与反馈记录的关联及访问权限后读取图片。 */
    @Transactional(GaussConfig.TX_NAME)
    public Resource feedbackAttachment(long findingId, String name, String userId, boolean admin) {
        if (!name.matches("[0-9a-f-]{36}\\.(png|jpg)")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "附件不存在");
        }
        var revisions = visibleFeedbackRevisions(findingId, userId, admin);
        boolean referenced = revisions.stream().anyMatch(row -> feedbackFiles(row.explanation()).contains(name));
        if (!referenced) {
            var history = feedbackHistory(findingId, userId, admin, false, null);
            referenced = history.previous() != null && feedbackFiles(history.previous().explanation()).contains(name);
        }
        return referencedFeedbackFile(name, referenced);
    }

    /** 读取反馈内容明确引用且允许访问的附件。 */
    private Resource referencedFeedbackFile(String name, boolean referenced) {
        if (!referenced) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "附件不存在");
        Path file = storageDir.resolve("feedback").resolve(name);
        if (!Files.isRegularFile(file)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "附件不存在");
        }
        return new FileSystemResource(file);
    }

    /** 从反馈说明中的附件索引判断指定图片是否属于该次反馈。 */
    private List<String> feedbackFiles(String explanation) {
        if (explanation == null || !explanation.startsWith(ATTACHMENT_PREFIX)) return List.of();
        try {
            return mapper.readValue(explanation.substring(ATTACHMENT_PREFIX.length()), FeedbackFiles.class)
                    .files().stream().filter(name -> name != null && name.matches("[0-9a-f-]{36}\\.(png|jpg)")).toList();
        } catch (IOException e) {
            throw new IllegalStateException("无法读取反馈附件引用", e);
        }
    }

    /** 将持久化事项转换为页面数据，并计算当前用户的可编辑标记。 */
    private Finding finding(PptAnomalyMapper.FindingRow row, List<String> ownDepartments, boolean manager, boolean assigned) {
        var departments = readList(row.departments());
        boolean managesDepartment = manager || departments.stream().anyMatch(ownDepartments::contains);
        return new Finding(row.id(), row.sequence(), row.page(), row.title(), row.chapter(), row.text(), row.keyword(),
                departments, row.owner(), row.status(), row.relation(), managesDepartment || assigned,
                managesDepartment && departments.size() == 1);
    }

    /** 按数据库配置提取页面正文及指定表格内容。 */
    private void parseSlides(long versionId, InputStream input) throws IOException {
        long typeId = versionMaterialScope(versionId);
        boolean chapterMode = chapterSectionMode(typeId);
        var chapterSections = chapterMode ? configuredChapterSections(typeId) : Map.<Integer, String>of();
        var routing = departmentRouting(typeId);
        var keywords = routingKeywords(typeId, routing);
        boolean scanDepartmentPages = routing.defaultPolicy() != null || !keywords.isEmpty();
        var scopedScans = new HashSet<Integer>();
        var pages = new ArrayList<PptAnomalyMapper.PageAssignment>();
        var candidates = new ArrayList<PptAnomalyMapper.AnalysisSlide>();
        var originalTitles = new HashMap<Integer, String>();
        var pageTexts = new HashMap<Integer, String>();
        var chapters = new HashMap<Integer, Integer>();
        parseSlides(typeId, input, previousTitlePages(persistence.previousAnalyzed(versionId)), Map.of(), true, chapterSections,
                scanDepartmentPages ? scopedScans : null, chapterMode,
                (page, title, texts, mode, match, recognition, originalTitle, pageText, chapter, chapterSection) -> {
                    persistence.createSlide(versionId, page, title, write(texts), "UNAVAILABLE", mode.name());
                    String section = chapterSection != null ? chapterSection : routing.defaultBoard();
                    if (chapterSection != null || (section != null && canScanForDepartment(mode))) {
                        persistence.updateSlideSection(versionId, page, section);
                    }
                    if (chapter != null) chapters.put(page, chapter);
                    if (scanDepartmentPages) {
                        originalTitles.put(page, originalTitle);
                        pageTexts.put(page, pageText);
                        pages.add(new PptAnomalyMapper.PageAssignment(page, title, section, false, mode.name(), false));
                        if (canScanForDepartment(mode)) {
                            candidates.add(new PptAnomalyMapper.AnalysisSlide(page, title, write(texts), section,
                                    null, page, chapter));
                        }
                    }
                });
        var ignored = new HashMap<String, Set<Integer>>();
        if (!keywords.isEmpty()) {
            var departments = keywords.keySet().stream().map(PptAnomalyMapper.DepartmentMapping::department).distinct().toList();
            var material = resolveMaterialType(persistence.versionBatchId(versionId), null);
            effectiveDepartmentIgnoreRules(material, departments).forEach((department, rules) -> ignored.put(department,
                    PptMaterialIgnoreRule.ignoredPages(pages, originalTitles, pageTexts, chapters, rules)));
        }
        var auto = new PptImportSnapshotWriter(persistence, mapper)
                .automaticallyRoutedPages(candidates, keywords, ignored, routing);
        if (chapterMode) {
            // 命中部门规则不能代替章节材料的页面板块确认。
            var routedWithBoard = new HashSet<>(auto);
            candidates.stream().filter(page -> page.section() == null)
                    .forEach(page -> routedWithBoard.remove(page.pageNo()));
            auto = routedWithBoard;
        }
        for (var page : candidates) {
            if (scopedScans.contains(page.pageNo()) && !auto.contains(page.pageNo())) {
                persistence.updatePageRecognition(versionId, page.pageNo(), page.title(), write(List.of()),
                        PageMode.OUT_OF_SCOPE.name());
            }
        }
        var metadataPages = new HashSet<>(chapters.keySet());
        for (var candidate : candidates) metadataPages.add(candidate.pageNo());
        for (int page : metadataPages) {
            persistence.saveSlideRouting(versionId, page, chapters.get(page), auto.contains(page));
        }
    }

    /** 预判页面是否可以按部门自动归属时只使用关键词，两种识别共用相同的部门匹配。 */
    private Map<PptAnomalyMapper.DepartmentMapping, List<String>> routingKeywords(long typeId, PptDepartmentRouting routing) {
        if (!routing.isEnabled()) return Map.of();
        var keywords = new LinkedHashMap<PptAnomalyMapper.DepartmentMapping, List<String>>();
        persistence.routingKeywords(typeId).forEach(mapping -> keywords.put(mapping, List.of()));
        return keywords;
    }

    /** 判断该页面是否应纳入指定部门的关键字扫描。 */
    private static boolean canScanForDepartment(PageMode mode) {
        return mode != PageMode.OUT_OF_SCOPE && mode != PageMode.NO_SCAN && mode != PageMode.RULE_CONFLICT;
    }

    /** 单页解析结果的回调入口，供预览和持久化复用提取逻辑。 */
    @FunctionalInterface
    private interface ParsedPageConsumer {
        /** 接收单页解析结果，交由调用方保存或构造导入预览；chapterSection 为章节归属命中的板块名。 */
        void accept(int page, String title, List<String> texts, PageMode mode, ImportTitleMatch titleMatch,
                    ImportRecognition recognition, String originalTitle, String pageText, Integer chapter,
                    String chapterSection);
    }

    /** 合并默认识别设置与已配置的页面匹配规则。 */
    private List<PageRule> configuredPageRules(Set<String> configuredTitles, long typeId) {
        List<PageRule> configuredRules = new ArrayList<>();
        for (var entry : persistence.scopes(typeId)) {
            configuredTitles.add(entry.name());
            configuredRules.add(new PageRule(entry.name(), null, PageMode.fromConfig(entry.target()),
                    entry.upperLimitRatio(), entry.firstRow(), entry.lastRow()));
        }
        for (var mapping : persistence.titleSections(typeId)) {
            if (configuredTitles.add(mapping.title())) {
                configuredRules.add(new PageRule(mapping.title(), null, PageMode.FULL, null, null, null));
            }
        }
        return configuredRules;
    }

    /** 提取用于标题匹配与规则识别的页面特征文本。 */
    private static String pageFeatureText(XSLFSlide slide) {
        var features = new ArrayList<String>();
        collectGroupedPageText(slide.getShapes(), features, true);
        return String.join("\n", features);
    }

    /** 按数据库配置提取页面正文，chapterSections 为章节归属模式的“章节序号 → 板块名”映射，标题预设模式传空映射。 */
    private void parseSlides(long typeId, InputStream input, List<PptAnomalyMapper.PageAssignment> previousPages,
                             Map<Integer, ImportAssignment> corrections, boolean extractTexts,
                             Map<Integer, String> chapterSections,
                             ParsedPageConsumer consumer) throws IOException {
        parseSlides(typeId, input, previousPages, corrections, extractTexts, chapterSections, null, false, consumer);
    }

    /** 读取 PPT 页并提取标题、正文及表格等识别输入。 */
    private void parseSlides(long typeId, InputStream input, List<PptAnomalyMapper.PageAssignment> previousPages,
                             Map<Integer, ImportAssignment> corrections, boolean extractTexts,
                             Map<Integer, String> chapterSections, Set<Integer> scopedScans, boolean chapterMode,
                             ParsedPageConsumer consumer) throws IOException {
        var scanRules = persistence.scanRules(typeId);
        var configuredTitles = new HashSet<String>();
        var configuredRules = configuredPageRules(configuredTitles, typeId);
        var titlesForContainment = Set.copyOf(configuredTitles);
        for (var page : previousPages) {
            if (matchingTitle(page.title(), configuredTitles) == null) {
                configuredTitles.add(page.title());
                configuredRules.add(new PageRule(page.title(), null, PageMode.fromConfig(page.mode()), null, null, null));
            }
        }
        var dictionary = new PageDictionary(PageMode.OUT_OF_SCOPE, configuredRules);
        try (XMLSlideShow show = PptxReader.open(input)) {
            int page = 0;
            for (XSLFSlide slide : show.getSlides()) {
                page++;
                var correction = corrections.get(page);
                if (!corrections.isEmpty() && correction == null) continue;
                var heading = inferSlideHeading(slide, show.getPageSize().getHeight(), chapterMode);
                String originalTitle = heading.title();
                String pageText = pageFeatureText(slide);
                // 章节归属判定：章节序号命中板块映射时按该板块归属，标题预设模式映射为空不参与。
                String chapterSection = heading.chapter() == null ? null : chapterSections.get(heading.chapter());
                if (correction == null && isContentsTitle(originalTitle)) {
                    consumer.accept(page, "目录", List.of(), PageMode.OUT_OF_SCOPE, null, null, originalTitle, pageText, heading.chapter(), chapterSection);
                    continue;
                }
                String titleText = correction == null ? originalTitle : correction.title().strip();
                String matchedTitle = matchingTitle(titleText, configuredTitles);
                var fuzzyTitles = correction == null && matchedTitle == null
                        ? containingTitles(originalTitle, titlesForContainment) : List.<String>of();
                String ruleTitle = matchedTitle != null ? matchedTitle
                        : fuzzyTitles.isEmpty() ? titleText : fuzzyTitles.get(0);
                String normalizedTitle = importTitleKey(correction == null ? ruleTitle : titleText, titlesForContainment);
                // 自动提取的纯章节编号没有可保留的后缀，归一化后仍用原编号显示。
                String title = correction == null && chapterMode && normalizedTitle.isBlank()
                        && DOTTED_CHAPTER_NUMBER.matcher(originalTitle).matches() ? originalTitle : normalizedTitle;
                var resolution = resolvePageRule(dictionary, scanRules, ruleTitle, page, pageText,
                        titlesForContainment.contains(ruleTitle));
                PageRule rule = resolution.rule();
                ImportRecognition recognition = resolution.recognition();
                ImportTitleMatch titleMatch = null;
                if (!fuzzyTitles.isEmpty()) {
                    var candidates = new ArrayList<ImportTitleCandidate>();
                    candidates.add(new ImportTitleCandidate(ruleTitle, null, rule.mode().name(), recognition));
                    for (String alternate : fuzzyTitles.subList(1, fuzzyTitles.size())) {
                        var result = resolvePageRule(dictionary, scanRules, alternate, page, pageText, true);
                        candidates.add(new ImportTitleCandidate(alternate, null, result.rule().mode().name(), result.recognition()));
                    }
                    titleMatch = new ImportTitleMatch(originalTitle, candidates);
                }
                // 预设可能去掉章节号或分页后缀，保留完整页标题供确认和继承使用。
                if (correction == null && titleMatch == null && !originalTitle.equals(title) && !title.isBlank()) {
                    titleMatch = new ImportTitleMatch(originalTitle,
                            List.of(new ImportTitleCandidate(title, null, rule.mode().name(), recognition)));
                }
                if (correction != null) {
                    title = correction.pageTitle() == null ? titleText : correction.pageTitle().strip();
                    PageMode selectedMode = PageMode.valueOf(correction.recognitionMode());
                    PageRule configuredRule = correction.useDefaultRecognition() ? resolution.defaultRule() : rule;
                    rule = configuredRule.mode() == selectedMode ? configuredRule
                            : new PageRule(title, page, selectedMode, null, null, null);
                }
                // 章节归属模式：标题未命中且默认待识别时，章节号命中板块则升级为整页识别。
                if (chapterSection != null && rule.mode() == PageMode.OUT_OF_SCOPE) {
                    rule = new PageRule(rule.title(), rule.page(), PageMode.FULL, null, null, null);
                }
                if (scopedScans != null && rule.mode() == PageMode.OUT_OF_SCOPE) {
                    scopedScans.add(page);
                    rule = new PageRule(rule.title(), rule.page(), PageMode.FULL, null, null, null);
                }
                if (!extractTexts || rule.mode() == PageMode.OUT_OF_SCOPE || rule.mode() == PageMode.NO_SCAN
                        || rule.mode() == PageMode.RULE_CONFLICT) {
                    consumer.accept(page, title, List.of(), rule.mode(), titleMatch, recognition, originalTitle, pageText, heading.chapter(), chapterSection);
                    continue;
                }
                List<String> texts = new ArrayList<>();
                // 用配置标题分派经办人，同时保留原始标题中的部门关键词。
                String normalizedOriginal = normalizedTitle(originalTitle);
                String normalizedMatch = normalizedTitle(title);
                boolean preserveOriginal = !normalizedMatch.isEmpty() && !normalizedOriginal.equals(normalizedMatch)
                        && normalizedOriginal.contains(normalizedMatch);
                if (rule.mode() == PageMode.TEXT_ONLY || rule.mode() == PageMode.TEXT_AND_FIRST_TABLE) {
                    collectGroupedPageText(slide.getShapes(), texts, false);
                    removeBodyTitle(texts, originalTitle);
                    if (rule.mode() == PageMode.TEXT_AND_FIRST_TABLE) {
                        var tables = new ArrayList<PositionedTable>();
                        collectTables(slide.getShapes(), new AffineTransform(), tables);
                        tables.stream().min(Comparator.comparingDouble(PositionedTable::y)
                                        .thenComparingDouble(PositionedTable::x))
                                .ifPresent(first -> appendTableRows(first.table(), 1, Integer.MAX_VALUE, texts));
                    }
                    if (preserveOriginal) texts.add(0, originalTitle);
                    consumer.accept(page, title, texts, rule.mode(), titleMatch, recognition, originalTitle, pageText, heading.chapter(), chapterSection);
                    continue;
                }
                boolean titleConsumed = false;
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFGroupShape group && rule.mode() != PageMode.UPPER_TABLE_ONLY) {
                        collectGroupedPageText(group.getShapes(), texts, rule.mode() == PageMode.FULL);
                    }
                    if (shape instanceof XSLFTextShape textShape && rule.mode() != PageMode.UPPER_TABLE_ONLY) {
                        String text = textShape.getText();
                        if (text == null || text.isBlank()) continue;
                        if (!titleConsumed && originalTitle.equals(text.strip())) {
                            titleConsumed = true;
                            continue;
                        }
                        texts.add(text.trim());
                    }
                    if (shape instanceof XSLFTable table) {
                        // 表格顶部位置决定是否落入识别区域，起止行配置决定提取其中哪些行。
                        if (rule.mode() == PageMode.UPPER_TABLE_ONLY
                                && table.getAnchor().getY() >= show.getPageSize().getHeight() * rule.upperLimitRatio()) continue;
                        appendTableRows(table, rule.firstRow(), rule.lastRow(), texts);
                    }
                }
                if (preserveOriginal && !texts.contains(originalTitle)) texts.add(0, originalTitle);
                consumer.accept(page, title, texts, rule.mode(), titleMatch, recognition, originalTitle, pageText, heading.chapter(), chapterSection);
            }
        }
    }

    /** 全页扫描包含组合形状中的文本和表格，保留原文用于反馈事项溯源。 */
    private static void collectGroupedPageText(List<XSLFShape> shapes, List<String> texts, boolean includeTables) {
        for (var shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                collectGroupedPageText(group.getShapes(), texts, includeTables);
            } else if (shape instanceof XSLFTextShape text && text.getText() != null && !text.getText().isBlank()) {
                texts.add(text.getText().trim());
            } else if (includeTables && shape instanceof XSLFTable table) {
                appendTableRows(table, 1, Integer.MAX_VALUE, texts);
            }
        }
    }

    /** 按行提取 PPT 表格内容，供页面分析使用。 */
    private static void appendTableRows(XSLFTable table, int firstRow, int lastRow, List<String> texts) {
        var rows = table.getRows();
        for (int row = firstRow - 1; row < Math.min(rows.size(), lastRow); row++) {
            texts.add(rows.get(row).getCells().stream().map(cell -> cell.getText() == null ? "" : cell.getText().trim())
                    .collect(java.util.stream.Collectors.joining(" | ")));
        }
    }

    /** 排除标题行，同时保留与标题共用文本框的正文。 */
    private static void removeBodyTitle(List<String> texts, String title) {
        if (title.isBlank()) return;
        for (int index = 0; index < texts.size(); index++) {
            String[] lines = texts.get(index).split("\\R", 2);
            if (!title.equals(lines[0].replaceFirst("^[\\p{javaWhitespace}\\p{Zs}\\ufeff]+", "").strip())) continue;
            if (lines.length == 1 || lines[1].isBlank()) texts.remove(index);
            else texts.set(index, lines[1].strip());
            return;
        }
    }

    private record PositionedTable(XSLFTable table, double x, double y) {}

    /** 将组合形状内表格的坐标转换到页面坐标系，按位置选择第一个表格。 */
    private static void collectTables(List<XSLFShape> shapes, AffineTransform toSlide, List<PositionedTable> tables) {
        for (var shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                var outer = group.getAnchor();
                var inner = group.getInteriorAnchor();
                var childToSlide = new AffineTransform(toSlide);
                childToSlide.translate(outer.getX(), outer.getY());
                childToSlide.scale(inner.getWidth() > 0 ? outer.getWidth() / inner.getWidth() : 1,
                        inner.getHeight() > 0 ? outer.getHeight() / inner.getHeight() : 1);
                childToSlide.translate(-inner.getX(), -inner.getY());
                collectTables(group.getShapes(), childToSlide, tables);
            } else if (shape instanceof XSLFTable table) {
                var anchor = table.getAnchor();
                var topLeft = toSlide.transform(new Point2D.Double(anchor.getX(), anchor.getY()), null);
                tables.add(new PositionedTable(table, topLeft.getX(), topLeft.getY()));
            }
        }
    }

    /** 识别可能表示目录页的标题。 */
    private static boolean isContentsTitle(String text) {
        String compact = text.replaceAll("[\\p{javaWhitespace}\\p{Zs}]", "");
        return "目录".equals(compact);
    }

    /** 导入时提取的页首标题与章节序号，章节序号无法识别时为空。 */
    record SlideHeading(String title, Integer chapter) {}

    /** 记录标题候选的位置和字形，用于区分同一行中的独立编号与正文标题。 */
    private record TitleCandidate(String text, double x, double y, double centerY, double fontSize,
                                  boolean placeholder, boolean numberOnly) {
        double score(double slideHeight) {
            return fontSize - y / slideHeight * 30 + (placeholder ? 30 : 0);
        }
    }

    // 页眉说明可能跨行，前缀只匹配可选的中英文左括号，不要求首行出现右括号。
    private static final java.util.regex.Pattern HEADER_NOTE_PREFIX = java.util.regex.Pattern.compile(
            "(?i)[（(]?[\\s\\p{Zs}]*(?:AI[\\s\\p{Zs}]*生成|终稿[\\s\\p{Zs}]*(?:提交[\\s\\p{Zs}]*)?时间)");
    private static final java.util.regex.Pattern NUMBERED_HEADING = java.util.regex.Pattern.compile(
            "^[0-9]+(?:[\\p{javaWhitespace}\\p{Zs}]*[-－–—.．][\\p{javaWhitespace}\\p{Zs}]*[0-9]+)+[\\p{javaWhitespace}\\p{Zs}]*[^\\d\\s].*$");
    private static final java.util.regex.Pattern DOTTED_CHAPTER_NUMBER = java.util.regex.Pattern.compile(
            "[0-9０-９]{1,3}(?:[\\p{Zs}\\t]*[.．][\\p{Zs}\\t]*[0-9０-９]+)+");

    /** 按视觉位置优先提取页首第一行，同一行内再优先编号标题及标题占位符。 */
    static String inferSlideTitle(XSLFSlide slide, double slideHeight, Set<String> configuredTitles) {
        return inferSlideHeading(slide, slideHeight, false).title();
    }

    /** 从页内文本候选推断标题及章节号，启用章节归属时接受纯点分编号。 */
    static SlideHeading inferSlideHeading(XSLFSlide slide, double slideHeight, boolean allowDottedChapter) {
        List<TitleCandidate> candidates = new ArrayList<>();
        List<TitleCandidate> chapterNumbers = new ArrayList<>();
        collectTitleCandidates(slide.getShapes(), new AffineTransform(), slideHeight, allowDottedChapter,
                candidates, chapterNumbers);
        if (candidates.isEmpty()) return new SlideHeading("", null);
        var first = candidates.stream().min(Comparator.comparingDouble(TitleCandidate::y)).orElseThrow();
        // 编号可能与标题分框，不能让位置更低的大字号正文抢走页首标题。
        double rowTolerance = Math.max(3, slideHeight * 0.015);
        var firstRow = candidates.stream().filter(candidate -> candidate.y() <= first.y() + rowTolerance
                || first.numberOnly() && chapterNumberBesideTitle(first, candidate, rowTolerance)).toList();
        var numbered = firstRow.stream()
                .filter(candidate -> !candidate.numberOnly() && NUMBERED_HEADING.matcher(candidate.text()).matches())
                .min(java.util.Comparator.comparingDouble(TitleCandidate::y));
        var title = numbered.orElseGet(() -> firstRow.stream()
                .max(Comparator.comparing((TitleCandidate candidate) -> !candidate.numberOnly())
                        .thenComparingDouble(candidate -> candidate.score(slideHeight))
                        .thenComparingDouble(candidate -> -candidate.y()))
                .orElseThrow());
        Integer chapter = allowDottedChapter ? PptMaterialIgnoreRule.reviewChapter(title.text())
                : PptMaterialIgnoreRule.chapterNumber(title.text());
        if (chapter == null) {
            // 编号可以是组合图形里独立的艺术字，只从页首标题同一行左侧补读。
            chapter = chapterNumbers.stream()
                    .filter(number -> chapterNumberBesideTitle(number, title, rowTolerance))
                    .max(Comparator.comparingDouble(TitleCandidate::x))
                    .map(number -> PptMaterialIgnoreRule.chapterNumber(number.text()))
                    .orElse(null);
        }
        return new SlideHeading(title.text(), chapter);
    }

    /** 识别标题左侧的独立编号，两框高度不同时允许按纵向中心对齐。 */
    private static boolean chapterNumberBesideTitle(TitleCandidate number, TitleCandidate title, double tolerance) {
        return number.x() < title.x() && (Math.abs(number.y() - title.y()) <= tolerance
                || Math.abs(number.centerY() - title.centerY()) <= tolerance);
    }

    /** 从可参与识别的页面元素收集标题候选。 */
    private static void collectTitleCandidates(List<XSLFShape> shapes, AffineTransform position,
                                               double slideHeight, boolean allowDottedChapter,
                                               List<TitleCandidate> candidates,
                                               List<TitleCandidate> chapterNumbers) {
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                var outer = group.getAnchor();
                var inner = group.getInteriorAnchor();
                if (inner.getHeight() <= 0) continue;
                var childPosition = new AffineTransform(position);
                childPosition.translate(outer.getX(), outer.getY());
                childPosition.scale(inner.getWidth() > 0 ? outer.getWidth() / inner.getWidth() : 1,
                        outer.getHeight() / inner.getHeight());
                childPosition.translate(-inner.getX(), -inner.getY());
                collectTitleCandidates(group.getShapes(), childPosition, slideHeight, allowDottedChapter,
                        candidates, chapterNumbers);
            } else if (shape instanceof XSLFTextShape textShape && textShape.getText() != null) {
                var anchor = textShape.getAnchor();
                var origin = position.transform(new Point2D.Double(anchor.getX(), anchor.getY()), null);
                double centerY = position.transform(new Point2D.Double(anchor.getX(), anchor.getCenterY()), null).getY();
                double y = origin.getY();
                if (y < 0 || y >= slideHeight / 2) continue;
                String text = textShape.getText().replaceFirst("^[\\p{javaWhitespace}\\p{Zs}\\ufeff]+", "");
                String[] lines = text.split("\\R", 2);
                String firstLine = lines[0].strip();
                // 在确定最靠上的标题行之前排除页眉说明，避免它遮住下方的章节标题。
                if (HEADER_NOTE_PREFIX.matcher(firstLine).lookingAt()) continue;
                // 同一标题框可能先写编号再换行写标题，合并两行以保留编号后的文字。
                if (lines.length > 1 && (DOTTED_CHAPTER_NUMBER.matcher(firstLine).matches()
                        || allowDottedChapter && PptMaterialIgnoreRule.isStandaloneChapterNumber(firstLine))) {
                    String nextLine = lines[1].stripLeading().split("\\R", 2)[0].strip();
                    if (!nextLine.isEmpty()) firstLine += " " + nextLine;
                }
                if (PptMaterialIgnoreRule.isStandaloneChapterNumber(firstLine)) {
                    chapterNumbers.add(new TitleCandidate(firstLine, origin.getX(), y, centerY, 0, false, true));
                    continue;
                }
                boolean numbered = NUMBERED_HEADING.matcher(firstLine).matches();
                // 点分编号有时就是页首标题，也可为同一行右侧的标题补充章节号。
                boolean dottedChapter = allowDottedChapter && DOTTED_CHAPTER_NUMBER.matcher(firstLine).matches();
                if (dottedChapter) chapterNumbers.add(new TitleCandidate(firstLine, origin.getX(), y, centerY, 0, false, true));
                text = firstLine;
                if (text.isBlank() || (!numbered && text.length() > 160)
                        || (!dottedChapter && text.matches("[\\d\\s./年月日-]+"))) continue;
                var type = textShape.getTextType();
                boolean placeholder = type == org.apache.poi.sl.usermodel.Placeholder.TITLE
                        || type == org.apache.poi.sl.usermodel.Placeholder.CENTERED_TITLE;
                double fontSize = 0;
                for (var paragraph : textShape.getTextParagraphs()) {
                    for (var run : paragraph.getTextRuns()) {
                        Double size = run.getFontSize();
                        if (size != null) fontSize = Math.max(fontSize, size * Math.abs(position.getScaleY()));
                    }
                }
                candidates.add(new TitleCandidate(text, origin.getX(), y, centerY, fontSize == 0 ? 18 : fontSize,
                        placeholder, dottedChapter));
            }
        }
    }

    /** 原样匹配优先，版式写法不同则使用唯一匹配的配置标题。 */
    private static String matchingTitle(String text, Set<String> configuredTitles) {
        if (text == null || text.isBlank()) return null;
        if (configuredTitles.contains(text)) return text;
        if (configuredTitles.contains(unnumberedTitle(text))) return unnumberedTitle(text);
        String key = normalizedTitle(text);
        if (key.isEmpty()) return null;
        var matches = configuredTitles.stream().filter(title -> normalizedTitle(title).equals(key)).limit(2).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    /** 只按已配置的标题查找包含匹配，优先展示更具体的标题。 */
    private static List<String> containingTitles(String text, Set<String> configuredTitles) {
        String key = normalizedTitle(text);
        if (key.isEmpty()) return List.of();
        return configuredTitles.stream().map(title -> Map.entry(title, normalizedTitle(title)))
                .filter(entry -> !entry.getValue().isEmpty() && key.contains(entry.getValue()))
                .sorted(Comparator.<Map.Entry<String, String>>comparingInt(entry -> entry.getValue().length())
                        .reversed().thenComparing(Map.Entry::getKey))
                .map(Map.Entry::getKey).toList();
    }

    private record PageRecognition(PageRule defaultRule, PageRule rule, ImportRecognition recognition) {}

    /** 根据页面识别选择确定本次采用的规则。 */
    private static PageRecognition resolvePageRule(PageDictionary dictionary, List<PptScanRule> scanRules,
                                                   String title, int page, String pageText, boolean configured) {
        var defaultRule = dictionary.ruleFor(title, page);
        var titleRules = PptScanRule.forTitle(scanRules, title, configured);
        if (titleRules.isEmpty()) return new PageRecognition(defaultRule, defaultRule, null);
        var matches = titleRules.stream().filter(rule -> rule.matches(pageText)).toList();
        PageRule rule = defaultRule;
        String ruleName = null;
        if (matches.size() > 1) {
            rule = new PageRule(title, null, PageMode.RULE_CONFLICT, null, null, null);
        } else if (!matches.isEmpty()) {
            var selected = matches.get(0);
            rule = new PageRule(title, null, PageMode.fromConfig(selected.mode()), selected.upperLimitRatio(),
                    selected.firstRow(), selected.lastRow());
            ruleName = selected.name();
        }
        return new PageRecognition(defaultRule, rule, new ImportRecognition(defaultRule.mode().name(),
                rule.mode().name(), ruleName));
    }

    /** 统一标题比较使用的文本形式。 */
    private static String normalizedTitle(String text) {
        String normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).strip();
        return unnumberedTitle(normalized)
                .replaceFirst("^[一二三四五六七八九十百零]+[.、]\\s*", "")
                .replaceAll("[\\p{javaWhitespace}\\p{Zs}]", "");
    }

    static final Set<String> CONFIGURABLE_PAGE_MODES = Set.of(
            "FULL", "TEXT_ONLY", "TEXT_AND_FIRST_TABLE", "UPPER_TABLE_ONLY", "NO_SCAN");

    /** 材料页面支持的识别范围及导入状态。 */
    private enum PageMode {
        FULL, TEXT_ONLY, TEXT_AND_FIRST_TABLE, UPPER_TABLE_ONLY, OUT_OF_SCOPE, NO_SCAN, RULE_CONFLICT;

        /** 将配置模式转换为解析枚举，兼容历史跳过及人工复核模式。 */
        static PageMode fromConfig(String mode) {
            return "SKIP".equals(mode) || "REVIEW".equals(mode) ? FULL : valueOf(mode);
        }
    }

    /** 去除标题前的数字层级序号及首尾空白，供配置和版本匹配。 */
    static String unnumberedTitle(String title) {
        return title.replaceFirst(
                "^[\\p{javaWhitespace}\\p{Zs}\\ufeff]*(?:[一二三四五六七八九十百零]+[.．、]\\s*|[0-9]+(([-－–—.．][\\p{javaWhitespace}\\p{Zs}]*[0-9]+)+[.．、\\p{javaWhitespace}　]*|[.．、\\p{javaWhitespace}　]+))", "")
                .strip();
    }

    /** 本次解析使用的默认模式及数据库标题规则集合。 */
    private record PageDictionary(PageMode defaultMode, List<PageRule> pages) {
        /** 校验默认解析模式并保存不可变的规则快照。 */
        PageDictionary {
            Objects.requireNonNull(defaultMode, "defaultMode");
            pages = List.copyOf(pages);
        }

        /** 优先匹配完整标题，再匹配去序号标题，最终使用默认解析模式。 */
        PageRule ruleFor(String title, int page) {
            return pages.stream().filter(rule -> rule.matches(title, page)).findFirst()
                    .or(() -> pages.stream().filter(rule -> rule.matches(unnumberedTitle(title), page)).findFirst())
                    .orElseGet(() -> new PageRule(null, null, defaultMode, null, null, null));
        }
    }

    /** 单个标题或页码对应的解析方式、表格区域和行范围。 */
    private record PageRule(String title, Integer page, PageMode mode, Double upperLimitRatio,
                            Integer firstRow, Integer lastRow) {
        /** 校验页面规则的解析模式、表格区域比例及起止行范围。 */
        PageRule {
            Objects.requireNonNull(mode, "mode");
            upperLimitRatio = upperLimitRatio == null ? 0.5 : upperLimitRatio;
            firstRow = firstRow == null ? 1 : firstRow;
            lastRow = lastRow == null ? Integer.MAX_VALUE : lastRow;
            if (firstRow < 1 || lastRow < firstRow || !Double.isFinite(upperLimitRatio)
                    || upperLimitRatio <= 0 || upperLimitRatio > 1 || (page != null && page < 1)) {
                throw new IllegalArgumentException("无效的 PPT 页面字典规则: " + title);
            }
        }

        /** 判断解析规则的标题和可选页码是否匹配当前页面。 */
        boolean matches(String slideTitle, int pageNumber) {
            return (title != null || page != null) && (title == null || title.equals(slideTitle))
                    && (page == null || page == pageNumber);
        }
    }


    /** 将对象序列化为 JSON，序列化失败时抛出业务运行异常。 */
    private String write(Object value) { try { return mapper.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException(e); } }
    Path materialStorage() {
        return storageDir;
    }

    /** 目录和权限判断需要非空列表，历史 JSON 中的 null 不能作为部门或人员参与匹配。 */
    List<String> readList(String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            List<String> values = mapper.readValue(value, new TypeReference<>() {});
            if (values == null) return List.of();
            // 保留正常列表的顺序和可修改性，避免为每条事项重复创建列表。
            values.removeIf(Objects::isNull);
            return values;
        } catch (IOException e) {
            return List.of();
        }
    }
    /** 计算内容的 SHA-256 指纹。 */
    private static String sha256(byte[] bytes) { try { byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes); StringBuilder b = new StringBuilder(); for (byte x : digest) b.append(String.format("%02x", x)); return b.toString(); } catch (Exception e) { throw new IllegalStateException(e); } }
    /** 提取并规范化安全文件名，空名称使用默认值。 */
    private static String safeName(String value, String fallback) { String name = value == null || value.isBlank() ? fallback : Path.of(value).getFileName().toString(); return name.replaceAll("[^\\p{L}\\p{N}._-]", "_"); }
}
