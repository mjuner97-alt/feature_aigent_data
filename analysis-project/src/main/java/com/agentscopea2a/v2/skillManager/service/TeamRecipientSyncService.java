package com.agentscopea2a.v2.skillManager.service;

import com.agentscopea2a.v2.auth.service.AdminRoleService;
import com.agentscopea2a.v2.audit.ResourceChangeAuditService;
import com.agentscopea2a.v2.skillManager.mapper.SkillFlowMapper;
import com.agentscopea2a.v2.skillManager.mapper.TeamRecipientSyncMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** 将团队默认名单同步到已有报告对象，确认时校验预览并在同一事务内写入。 */
@Service
public class TeamRecipientSyncService {
    private static final int TASK_PAGE_SIZE = 20;
    private static final int MAX_SELECTED_TASKS = 50;
    private static final int UPDATE_BATCH_SIZE = 200;
    private static final int PREVIEW_PAGE_SIZE = 8;
    private static final TypeReference<List<String>> USER_IDS = new TypeReference<>() {};

    private final TeamRecipientSyncMapper mapper;
    private final SkillFlowMapper flows;
    private final TeamReportService reports;
    private final AdminRoleService admins;
    private final ResourceChangeAuditService audit;
    private final ObjectMapper json;

    /** 注入名单持久化、旧配置迁移、任务权限及变更审计依赖。 */
    public TeamRecipientSyncService(TeamRecipientSyncMapper mapper, SkillFlowMapper flows, TeamReportService reports,
                                   AdminRoleService admins, ResourceChangeAuditService audit, ObjectMapper json) {
        this.mapper = mapper;
        this.flows = flows;
        this.reports = reports;
        this.admins = admins;
        this.audit = audit;
        this.json = json;
    }

    /** 团队按部门加团队名称唯一标识。 */
    public record Team(String department, String team) {}
    /** 查询候选任务的团队范围、搜索词及页码。 */
    public record TaskSearch(List<Team> teams, String keyword, int page) {}
    /** 可同步的任务及该任务命中的团队数。 */
    public record Task(long id, String name, int teamCount) {}
    /** 一页候选及是否还有下一页。 */
    public record TaskPage(List<Task> items, boolean hasMore) {}
    /** 两段同步操作的选择范围，确认时附上预览凭据。 */
    public record Selection(List<Team> teams, List<Long> taskIds, String token) {}
    /** 有序的收件人和抄送人。 */
    public record Recipients(List<String> to, List<String> cc) {}
    /** 对象级预览，包含现有名单、团队名单和存储位置。 */
    public record Target(long taskId, String taskName, String teamId, Team team, Recipients before, Recipients after,
                         boolean legacy) {}
    /** 一页名单差异及本次同步的对象总数、变更数和清空数。 */
    public record Preview(List<Target> targets, Map<String, String> names, String token,
                          int total, int changed, int clears, int page, int pageSize) {}
    /** 确认同步时使用的全量匹配结果及其凭据。 */
    private record Match(List<Target> targets, Map<String, String> names, String token) {}
    /** 已写入的报告对象数。 */
    public record Result(int updated) {}
    /** 参数池名单更新的最小字段集。 */
    public record Update(long flowId, String teamId, String toJson, String ccJson) {}

    /**
     * 分页查询 search 所选团队在 user 可编辑的任务中的覆盖情况。
     * @return 当前页及是否可继续翻页
     */
    public TaskPage tasks(TaskSearch search, String user) {
        var query = query(teams(search.teams()), user);
        if (search.keyword() != null && search.keyword().length() > 200) throw badRequest("任务搜索词过长");
        if (search.keyword() != null && !search.keyword().isBlank())
            query.put("pattern", "%" + search.keyword().trim() + "%");
        var rows = mapper.tasks(query, (Math.max(1L, search.page()) - 1) * TASK_PAGE_SIZE, TASK_PAGE_SIZE + 1);
        return new TaskPage(rows.stream().limit(TASK_PAGE_SIZE)
            .map(row -> new Task(number(row, "flow_id"), value(row, "flow_name"), (int) number(row, "team_count")))
            .toList(), rows.size() > TASK_PAGE_SIZE);
    }

    /**
     * 读取 user 在 selection 范围内第 page 页的名单差异，不写入配置。
     * @return 当前页、全量统计及用于检测预览过期的凭据
     */
    @Transactional(value = "gaussCustomerTransactionManager", readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Preview preview(Selection selection, String user, int page) {
        var match = readMatch(teams(selection.teams()), taskIds(selection.taskIds()), user);
        if (selection.token() != null && !match.token().equals(selection.token())) throw stale();
        var targets = match.targets();
        int total = targets.size();
        int current = Math.max(1, Math.min(page, (total - 1) / PREVIEW_PAGE_SIZE + 1));
        int offset = (current - 1) * PREVIEW_PAGE_SIZE;
        var items = targets.subList(offset, Math.min(total, offset + PREVIEW_PAGE_SIZE));
        var names = new HashMap<String, String>();
        for (var target : items) {
            for (var lists : List.of(target.before(), target.after())) {
                lists.to().forEach(id -> addName(names, match.names(), id));
                lists.cc().forEach(id -> addName(names, match.names(), id));
            }
        }
        int changed = 0;
        int clears = 0;
        for (var target : targets) {
            if (!target.before().equals(target.after())) changed++;
            if ((!target.before().to().isEmpty() && target.after().to().isEmpty()) ||
                (!target.before().cc().isEmpty() && target.after().cc().isEmpty())) clears++;
        }
        return new Preview(items, names, match.token(), total, changed, clears, current, PREVIEW_PAGE_SIZE);
    }

    /**
     * 校验 user 的编辑权限与 selection 的预览凭据，再原子更新选中对象的名单。
     * @return 更新的对象数
     * @throws ResponseStatusException 配置或权限发生变化时返回冲突
     */
    @Transactional("gaussCustomerTransactionManager")
    public Result apply(Selection selection, String user) {
        var selectedTeams = teams(selection.teams());
        var ids = taskIds(selection.taskIds());
        if (selection.token() == null || selection.token().isBlank()) throw badRequest("请先预览名单差异");
        if (mapper.lockFlows(ids).size() != ids.size()) throw stale();
        var preview = readMatch(selectedTeams, ids, user);
        if (!preview.token().equals(selection.token())) throw stale();

        var changed = preview.targets().stream().filter(t -> !t.before().equals(t.after())).toList();
        if (changed.isEmpty()) return new Result(0);
        changed.stream().filter(Target::legacy).map(Target::taskId).distinct()
            .forEach(id -> reports.materialize(flows.selectFlowById(id)));
        // 限制单条 SQL 的参数量，所有写入仍在同一事务中，任何批次失败都回滚。
        for (int offset = 0; offset < changed.size(); offset += UPDATE_BATCH_SIZE) {
            var updates = changed.subList(offset, Math.min(changed.size(), offset + UPDATE_BATCH_SIZE)).stream()
                .map(t -> new Update(t.taskId(), t.teamId(), reports.write(t.after().to()), reports.write(t.after().cc())))
                .toList();
            if (mapper.updateRecipients(updates) != updates.size()) throw stale();
        }
        recordAudit(changed, user);
        return new Result(changed.size());
    }

    /** 分别批量加载来源与目标，避免每个报告对象单独查询。 */
    private Match readMatch(List<Team> teams, List<Long> ids, String user) {
        var query = query(teams, user);
        query.put("ids", ids);
        var rows = mapper.targets(query);

        Map<Team, Recipients> defaults = new HashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        for (var row : mapper.sources((String) query.get("teamsJson"))) {
            var team = new Team(value(row, "dev_dept"), value(row, "stat_group"));
            var lists = defaults.computeIfAbsent(team, ignored -> new Recipients(new ArrayList<>(), new ArrayList<>()));
            String userId = value(row, "user_id").trim();
            if (userId.isEmpty()) continue;
            ("TO".equals(value(row, "recipient_type")) ? lists.to() : lists.cc()).add(userId);
            String name = value(row, "user_name");
            if (!name.isBlank()) names.putIfAbsent(userId, name);
        }
        if (defaults.size() != teams.size()) throw stale();
        defaults.replaceAll((team, lists) -> {
            var to = new LinkedHashSet<>(lists.to());
            return new Recipients(List.copyOf(to), lists.cc().stream().distinct().filter(id -> !to.contains(id)).toList());
        });

        var targets = rows.stream().map(row -> {
            var team = new Team(value(row, "department"), value(row, "team"));
            var before = new Recipients(readIds(row.get("to_receivers_json")), readIds(row.get("cc_receivers_json")));
            return new Target(number(row, "flow_id"), value(row, "flow_name"), value(row, "team_id"),
                team, before, defaults.get(team), Boolean.TRUE.equals(row.get("legacy")));
        }).toList();
        if (targets.stream().map(Target::taskId).distinct().count() != ids.size()) throw stale();
        return new Match(targets, names, token(teams, ids, targets));
    }

    private static void addName(Map<String, String> pageNames, Map<String, String> names, String id) {
        String name = names.get(id);
        if (name != null) pageNames.put(id, name);
    }

    /** 审计沿用长任务资源类型，事务提交后记录每个任务的名单变更。 */
    private void recordAudit(List<Target> changed, String user) {
        for (var entry : changed.stream().collect(Collectors.groupingBy(Target::taskId)).entrySet()) {
            var targets = entry.getValue();
            var changes = new ArrayList<ResourceChangeAuditService.Change>();
            for (var target : targets) {
                addAudit(changes, target, "to", "收件人", target.before().to(), target.after().to());
                addAudit(changes, target, "cc", "抄送人", target.before().cc(), target.after().cc());
            }
            audit.record("long_task_flow", entry.getKey().toString(), targets.get(0).taskName(),
                "update", "同步团队通知名单", user, user, changes);
        }
    }

    private void addAudit(List<ResourceChangeAuditService.Change> changes, Target target, String field,
                          String label, List<String> before, List<String> after) {
        if (!before.equals(after)) changes.add(new ResourceChangeAuditService.Change("team", target.teamId(),
            target.team().department() + " / " + target.team().team(), field, label, "update",
            reports.write(before), reports.write(after)));
    }

    private Map<String, Object> query(List<Team> teams, String user) {
        if (user == null || user.isBlank()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        return new HashMap<>(Map.of("teamsJson", reports.write(teams), "user", user, "admin", admins.isAdminUserId(user)));
    }

    private List<Team> teams(List<Team> teams) {
        if (teams == null || teams.isEmpty() ||
            teams.stream().anyMatch(t -> t == null || invalidName(t.department()) || invalidName(t.team())))
            throw badRequest("请选择已配置的团队");
        return teams.stream().distinct().sorted(Comparator.comparing(Team::department).thenComparing(Team::team)).toList();
    }

    private static boolean invalidName(String value) {
        return value == null || value.isBlank() || value.length() > 200;
    }

    private List<Long> taskIds(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_SELECTED_TASKS || ids.stream().anyMatch(id -> id == null || id <= 0))
            throw badRequest("请选择 1 至 50 个团队报告任务");
        return ids.stream().distinct().sorted().toList();
    }

    private List<String> readIds(Object raw) {
        if (raw == null) return List.of();
        try {
            return Objects.requireNonNullElse(json.readValue(raw.toString(), USER_IDS), List.of());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("报告对象名单无法解析", ex);
        }
    }

    /** 绑定选择范围和有序名单，确认时重新计算，避免覆盖预览后发生的变更。 */
    private String token(List<Team> teams, List<Long> ids, List<Target> targets) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // 分页只传当前页，凭据仍覆盖全量结果；直接计算摘要，避免再分配一份完整 JSON。
            json.writeValue(new DigestOutputStream(OutputStream.nullOutputStream(), digest), List.of(teams, ids, targets));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static long number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private static String value(Map<String, Object> row, String field) {
        return Objects.toString(row.get(field), "");
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "团队、任务或名单已变更，请刷新选择后重新预览");
    }
}
