package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.config.datasource.GaussConfig;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.v2.pptanomaly.PptDetailWorkbook.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 管理整版明细文件，在事务外解析并在提交前复核版本和有效事项。 */
@Service
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
class PptDetailService {
    private final PptAnomalyMapper db;
    private final PptAnomalyService materials;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Path root;

    PptDetailService(PptAnomalyMapper db, PptAnomalyService materials, ObjectMapper json,
                     @Qualifier(GaussConfig.TX_NAME) PlatformTransactionManager manager) {
        this.db = db;
        this.materials = materials;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
        this.root = materials.materialStorage();
    }

    /** 判断某条旧正文是否仍在同一页面和部门中。 */
    private record Occurrence(int page, String department, String text) {}

    /** 管理员下载的最新原表。 */
    record Original(String name, byte[] bytes) {}
    /** 导入统计、问题样本和本次整版替换的影响。 */
    record Result(int sheets, List<String> skippedSheets, int total, int matched, int unmatched, List<Issue> issues,
                  Map<String, Integer> removed, String confirmation, boolean saved, String message) {}
    /** 已通过事项及部门双重过滤的说明。 */
    record View(String department, List<String> lines) {}

    /** 用页面、部门和组内序号定位原行，原文用于检测打开编辑框后的并发修改。 */
    record Edit(int page, String department, int index, String original, String text) {}

    /** 仅更新仍关联有效事项的正文，保留 Excel 行号、原件和上传信息。 */
    String edit(long id, Edit edit) throws IOException {
        if (edit.text() == null || edit.text().isBlank() || edit.text().length() > 10000)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "明细不能为空且不能超过 10000 字");
        var file = db.detailFile(id);
        if (file == null || !"ANALYZED".equals(file.status())) throw conflict();
        var groups = read(json, db.detailContent(id));
        var group = groups.stream().filter(g -> g.page() == edit.page() && g.department().equals(edit.department()))
                .findFirst().orElseThrow(PptDetailService::conflict);
        if (edit.index() < 0 || edit.index() >= group.lines().size()) throw conflict();
        var line = group.lines().get(edit.index());
        if (!line.text().equals(edit.original()) || db.detailTargets(id).stream().noneMatch(t ->
                t.page() == group.page() && group.title().equals(PptImportSnapshotWriter.titleKey(t.title()))
                        && materials.readList(t.departments()).contains(group.department()))) throw conflict();
        String text = edit.text().strip();
        group.lines().set(edit.index(), new Line(line.row(), text));
        // 与整版 Excel 替换共用修订号，避免读改写覆盖同时保存的其他行。
        if (db.updateDetailContent(id, file.revision(), json.writeValueAsString(groups)) != 1) throw conflict();
        return text;
    }

    Original download(long id, String user) throws IOException {
        materials.requireVersionManager(id, user);
        var file = db.detailFile(id);
        if (file == null || file.path() == null || !Files.isRegularFile(resolve(root, file.path())))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "此版本没有可下载的明细原表");
        return new Original(file.name(), Files.readAllBytes(resolve(root, file.path())));
    }

    /** 预检与确认都重新解析上传内容，确认码绑定文件、目标版本、修订号和匹配结果。 */
    Result upload(long id, String user, MultipartFile file, long revision, String confirmation) throws IOException {
        materials.requireVersionManager(id, user);
        var old = db.detailFile(id);
        if (old == null || !"ANALYZED".equals(old.status()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先完成材料识别");
        if (revision != old.revision()) throw conflict();
        String name = Objects.toString(file.getOriginalFilename(), "").replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        if (file.isEmpty() || file.getSize() > 10 * 1024 * 1024 || name.length() > 255
                || !name.matches("(?i)[^\\p{Cntrl}]+\\.xlsx?"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请上传不超过 10 MB 的 .xlsx 或 .xls 文件");
        var departments = db.configuredFeedbackDepartments(id);
        if (departments.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前材料类型尚未配置部门，请先在参数配置中维护部门配置");
        byte[] bytes = file.getBytes();
        var targets = db.detailTargets(id);
        var parser = new PptDetailWorkbook(targets.stream().map(t ->
                new Target(t.page(), t.title(), materials.readList(t.departments()))).toList(),
                departments);
        boolean xlsx = name.toLowerCase(Locale.ROOT).endsWith(".xlsx");
        var parsed = parser.parse(bytes, xlsx);
        var removed = new LinkedHashMap<String, Integer>();
        String token = null;
        boolean save = false;
        String message;
        // 只有有效部门模板中的空正文才允许预检清空，不能把全跳过的工作簿当成清空请求。
        if (parsed.sheets() == parsed.skippedSheets().size()) {
            message = "未找到与当前材料类型配置部门匹配的有效工作表，未保存。请检查工作表名称和内容";
        } else if (parsed.matched() == 0 && (parsed.total() > 0 || revision == 0)) {
            message = parsed.total() == 0 ? "无有效明细，未保存" : "全部未匹配，未保存，请检查版本、工作表及页码或标题";
        } else {
            if (revision > 0) {
                // 按正文出现次数抵扣，重复行减少也应计入移除条数。
                var counts = new HashMap<Occurrence, Integer>();
                for (var g : parsed.groups()) for (var line : g.lines())
                    counts.merge(new Occurrence(g.page(), g.department(), line.text()), 1, Integer::sum);
                for (var g : read(json, db.detailContent(id))) for (var line : g.lines())
                    if (counts.merge(new Occurrence(g.page(), g.department(), line.text()), -1, Integer::sum) < 0)
                        removed.merge(g.department(), 1, Integer::sum);
                token = fingerprint(bytes, json.writeValueAsBytes(List.of(id, revision, user, name, departments, targets, parsed, removed)));
            }
            if (token != null && !token.equals(confirmation)) {
                message = parsed.total() == 0 ? "确认后将清空全部明细" : "请核对替换范围并确认覆盖";
            } else {
                persist(id, revision, old.path(), name, bytes, json.writeValueAsString(parsed.groups()), user, targets, departments, xlsx);
                save = true;
                token = null;
                message = parsed.total() == 0 ? "已清空明细" : "明细导入成功";
            }
        }
        return new Result(parsed.sheets(), parsed.skippedSheets(), parsed.total(), parsed.matched(), parsed.total() - parsed.matched(),
                parsed.issues(), removed, token, save, message);
    }

    private static String fingerprint(byte[] bytes, byte[] context) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes);
            return HexFormat.of().formatHex(digest.digest(context));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 新文件独立写入，避免失败或并发写入时破坏旧原件。 */
    private void persist(long id, long revision, String previous, String name, byte[] bytes, String content,
                         String user, List<PptAnomalyMapper.DetailTarget> targets, List<String> departments, boolean xlsx) throws IOException {
        String path = "details/" + id + "/" + UUID.randomUUID() + (xlsx ? ".xlsx" : ".xls");
        Path target = resolve(root, path);
        Files.createDirectories(target.getParent());
        try {
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW);
            tx.executeWithoutResult(status -> {
                // 与事项调整共用版本锁，避免解析期间变更的分派被直接确认。
                if (!"ANALYZED".equals(db.lockVersion(id)) || !targets.equals(db.detailTargets(id))
                        || !departments.equals(db.configuredFeedbackDepartments(id))
                        || db.replaceDetails(id, revision, name, path, content, user) != 1) throw conflict();
            });
        } catch (RuntimeException | IOException e) {
            remove(root, path);
            throw e;
        }
        if (previous != null) remove(root, previous);
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "版本明细、事项或部门配置已变更，请刷新后重新核对");
    }

    private static Path resolve(Path root, String path) {
        Path result = root.resolve(path).normalize();
        if (!result.startsWith(root.resolve("details"))) throw new IllegalArgumentException("无效明细路径");
        return result;
    }

    static void remove(Path root, String path) {
        try {
            Files.deleteIfExists(resolve(root, path));
        } catch (IOException | RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(PptDetailService.class).warn("未能清理明细原表 {}", path, e);
        }
    }

    private static List<Group> read(ObjectMapper json, String content) {
        if (content == null || content.isBlank()) return List.of();
        try {
            return json.readValue(content, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("版本明细读取失败", e);
        }
    }

    /** 每次展示仅建立一次索引。按当前事项部门顺序去重，标题变更后不复用旧组。 */
    static Map<Key, Group> index(ObjectMapper json, String content) {
        var index = new HashMap<Key, Group>();
        for (var group : read(json, content)) index.put(new Key(group.page(), group.department()), group);
        return index;
    }

    /** null 范围仅用于已授权的全部门视图，空集合不返回任何正文。 */
    static List<View> visible(Map<Key, Group> index, int page, String title, Collection<String> departments,
                              Set<String> allowed) {
        if (index.isEmpty()) return List.of();
        var result = new ArrayList<View>();
        for (String dept : new LinkedHashSet<>(departments)) {
            if (allowed != null && !allowed.contains(dept)) continue;
            var group = index.get(new Key(page, dept));
            if (group != null && group.title().equals(PptImportSnapshotWriter.titleKey(title)))
                result.add(new View(dept, group.lines().stream().map(Line::text).toList()));
        }
        return result;
    }
}
