package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.config.datasource.GaussConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 例会反馈结果汇总服务，按材料页组织识别事项、经办人及最新反馈。 */
@Service
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptResultService {
    private final PptAnomalyMapper persistence;
    private final PptAnomalyService service;
    private final ObjectMapper mapper;

    /** 装配汇总查询、用户目录及反馈 JSON 解析依赖。 */
    public PptResultService(PptAnomalyMapper persistence, PptAnomalyService service, ObjectMapper mapper) {
        this.persistence = persistence;
        this.service = service;
        this.mapper = mapper;
    }

    /** 结果汇总中展示的经办人认证号、姓名和所属部门。 */
    public record Handler(String userId, String name, List<String> departments) {}
    /** Word 导出使用的反馈署名和说明。 */
    public record Feedback(String label, String explanation) {}
    /** 汇总中的单条事项、经办人和反馈内容。 */
    public record Item(long findingId, List<String> departments, List<Handler> handlers,
                       String sourceText, String judgement, String explanation, String status,
                       @com.fasterxml.jackson.annotation.JsonIgnore List<Feedback> feedbackEntries) {}
    /** 单个材料页的经办人和反馈事项集合。 */
    public record Page(int pageNo, String title, List<Handler> handlers, List<Item> items) {}
    /** 指定材料版本按页面组织的反馈汇总结果。 */
    public record Report(long batchId, String batchName, long versionId, int versionNo,
                         String fileName, List<Page> pages,
                         @com.fasterxml.jackson.annotation.JsonIgnore boolean currentHandlersOnly, String versionName) {
        public Report(long batchId, String batchName, long versionId, int versionNo, String fileName, List<Page> pages) {
            this(batchId, batchName, versionId, versionNo, fileName, pages, false, null);
        }
    }

    /** 选择批次的目标已识别版本，按页组织事项、经办人和最新反馈。 */
    public Report generate(long batchId, Long versionId) {
        return generate(batchId, versionId, null, false);
    }

    /** 对传入的事项集合应用读取权限后生成版本报告。 */
    @Transactional(GaussConfig.TX_NAME)
    public Report generateVisible(long versionId, Set<Long> findingIds, String userId, boolean admin) {
        return generateVisible(versionId, findingIds, userId, admin, false);
    }

    /** 详情页的 Word 仅包含当前经办人的反馈分栏。 */
    @Transactional(GaussConfig.TX_NAME)
    public Report generateFeedbackDirectoryWord(long versionId, Set<Long> findingIds, String userId, boolean admin) {
        return generateVisible(versionId, findingIds, userId, admin, true);
    }

    /** 对传入的事项集合应用读取权限后生成版本报告。 */
    private Report generateVisible(long versionId, Set<Long> findingIds, String userId, boolean admin,
                                   boolean currentHandlersOnly) {
        if (persistence.lockVersion(versionId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        }
        Long batchId = persistence.versionBatchId(versionId);
        if (batchId == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        var allowed = new java.util.HashSet<>(findingIds);
        if (!admin) allowed.removeIf(id -> !service.canReadFeedback(id, userId));
        if (allowed.isEmpty()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "没有可导出的反馈事项");
        return generate(batchId, versionId, allowed, currentHandlersOnly);
    }

    /** 无需反馈的部门只生成带材料名称和版本信息的说明页，不读取其他部门的事项。 */
    Report emptyDepartmentReport(long versionId) {
        Long batchId = persistence.versionBatchId(versionId);
        if (batchId == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "版本不存在");
        return generate(batchId, versionId, Set.of(), true);
    }

    /** 按目标版本汇总页面、事项、经办人和反馈结果。 */
    private Report generate(long batchId, Long versionId, Set<Long> findingIds, boolean currentHandlersOnly) {
        String batchName = persistence.reportBatchName(batchId);
        if (batchName == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "材料批次不存在");
        // 未指定版本时选择批次中版本号最大的已识别版本。
        var version = persistence.versions(batchId).stream()
                .filter(row -> "ANALYZED".equals(row.status()) && (versionId == null || row.id() == versionId))
                .max(Comparator.comparingInt(PptAnomalyModels.Version::versionNo))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "该批次暂无已完成识别的版本"));
        if (findingIds != null && findingIds.isEmpty()) {
            return new Report(batchId, batchName, version.id(), version.versionNo(), version.fileName(),
                    List.of(), currentHandlersOnly, version.versionName());
        }
        var people = new HashMap<String, Handler>();
        Map<Long, List<Handler>> handlers = new HashMap<>();
        for (var row : persistence.resultHandlers(version.id())) {
            if (findingIds != null && !findingIds.contains(row.findingId())) continue;
            handlers.computeIfAbsent(row.findingId(), key -> new ArrayList<>())
                    .add(people.computeIfAbsent(row.userId(), this::handler));
        }
        var byPage = new TreeMap<Integer, List<PptAnomalyMapper.FindingRow>>();
        persistence.findings(version.id()).stream()
                .filter(row -> findingIds == null || findingIds.contains(row.id()))
                .sorted(Comparator.comparingInt(PptAnomalyMapper.FindingRow::sequence)
                        .thenComparingLong(PptAnomalyMapper.FindingRow::id))
                .forEach(row -> byPage.computeIfAbsent(row.page(), key -> new ArrayList<>()).add(row));
        Map<Long, PptAnomalyMapper.ResultFeedback> feedback = new HashMap<>();
        if (!byPage.isEmpty()) {
            for (var note : persistence.resultFeedback(version.id(), findingIds)) {
                feedback.put(note.findingId(), note);
            }
        }
        // 多人事项可能只有部分经办人已确认，批量读取完成标记，避免将已确认的空说明标为待补充。
        var pendingIds = byPage.values().stream().flatMap(List::stream)
                .filter(row -> "PENDING_FEEDBACK".equals(row.status()))
                .map(PptAnomalyMapper.FindingRow::id).collect(java.util.stream.Collectors.toSet());
        var completed = service.completedFeedbackHandlers(pendingIds);
        List<Page> pages = new ArrayList<>();
        for (var entry : byPage.entrySet()) {
            var pageHandlers = new LinkedHashSet<Handler>();
            List<Item> items = new ArrayList<>();
            for (var row : entry.getValue()) {
                var assigned = handlers.getOrDefault(row.id(), row.owner() == null || row.owner().isBlank()
                        ? List.of() : List.of(people.computeIfAbsent(row.owner(), this::handler)));
                // 每条事项采用最新反馈，附件索引保留在说明载荷中交给导出器解析。
                var note = feedback.get(row.id());
                pageHandlers.addAll(assigned);
                items.add(new Item(row.id(), departments(row.departments()), List.copyOf(assigned), row.text(),
                        note == null ? null : note.judgement(), note == null ? null : note.explanation(), row.status(),
                        feedbackEntries(note, assigned, people, currentHandlersOnly, row.status(),
                                completed.getOrDefault(row.id(), List.of()))));
            }
            pages.add(new Page(entry.getKey(), entry.getValue().get(0).title(), List.copyOf(pageHandlers), List.copyOf(items)));
        }
        return new Report(batchId, batchName, version.id(), version.versionNo(), version.fileName(),
                List.copyOf(pages), currentHandlersOnly, version.versionName());
    }

    /** 对目录已授权事项按 ID 返回明细，避免在多个反馈列表中重复传输。 */
    Map<Long, List<PptDetailService.View>> directoryDetails(long id, List<PptAnomalyModels.Finding> findings,
                                                           Set<String> allowed) {
        if (findings.isEmpty()) return Map.of();
        var index = PptDetailService.index(mapper, persistence.detailContent(id));
        var result = new HashMap<Long, List<PptDetailService.View>>();
        for (var item : findings) {
            var groups = PptDetailService.visible(index, item.pageNo(), item.title(), item.departments(), allowed);
            if (!groups.isEmpty()) result.put(item.id(), groups);
        }
        return result;
    }

    /** 仅手动导出调用，按报告内的有效事项合并同页部门。 */
    Map<Integer, List<PptDetailService.View>> wordDetails(Report report, Set<String> allowed) {
        var index = PptDetailService.index(mapper, persistence.detailContent(report.versionId()));
        var result = new HashMap<Integer, List<PptDetailService.View>>();
        for (var page : report.pages()) {
            var departments = page.items().stream().flatMap(item -> item.departments().stream()).toList();
            var groups = PptDetailService.visible(index, page.pageNo(), page.title(), departments, allowed);
            if (!groups.isEmpty()) result.put(page.pageNo(), groups);
        }
        return result;
    }

    /** 保留原反馈顺序，仅为当前经办人的空栏补上个人反馈状态。 */
    private List<Feedback> feedbackEntries(PptAnomalyMapper.ResultFeedback note, List<Handler> assigned,
                                           Map<String, Handler> people, boolean currentHandlersOnly,
                                           String status, List<String> completed) {
        var currentHandlers = assigned.stream().map(Handler::userId).toList();
        var slots = service.feedbackExplanationSlots(note == null ? null : note.handlerFeedback(),
                note == null ? null : note.explanation(), currentHandlers);
        return slots.entrySet().stream()
                .filter(slot -> !currentHandlersOnly || currentHandlers.contains(slot.getKey()))
                .filter(slot -> currentHandlers.contains(slot.getKey())
                        || (slot.getValue() != null && !slot.getValue().isBlank()))
                .map(slot -> {
                    String label = switch (slot.getKey()) {
                        case PptFeedbackLayout.SHARED -> "共享说明";
                        case "" -> "未分派";
                        default -> people.computeIfAbsent(slot.getKey(), this::handler).name();
                    };
                    String explanation = slot.getValue();
                    if (explanation == null || explanation.isBlank()) {
                        explanation = PptFeedbackMailTable.isAnalyzed(status) || completed.contains(slot.getKey())
                                ? "已反馈，未填写说明" : "待补充";
                    }
                    return new Feedback(label, explanation);
                }).toList();
    }

    /** 从人员目录补充经办人的姓名和所属部门。 */
    private Handler handler(String userId) {
        var person = service.ledgerPerson(userId);
        return new Handler(userId, person == null || person.name() == null ? userId : person.name(),
                person == null || person.depts() == null ? List.of() : person.depts());
    }

    /** 将数据库保存的部门 JSON 解析为汇总展示列表。 */
    private List<String> departments(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            List<String> values = mapper.readValue(json, new TypeReference<List<String>>() {});
            return values == null ? List.of() : values.stream().filter(java.util.Objects::nonNull).distinct().toList();
        } catch (IOException e) {
            // 事项已完成可见性筛选，异常的展示字段不应阻断其他事项的导出。
            return List.of();
        }
    }
}
