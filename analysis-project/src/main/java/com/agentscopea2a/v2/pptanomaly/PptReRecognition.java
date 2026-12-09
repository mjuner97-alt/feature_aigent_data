package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.v2.pptanomaly.PptImportSnapshotWriter.RecognizedFinding;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

/** 按页和责任部门比对同一材料版本的重识别结果，生成供预览和确认使用的差异。 */
public final class PptReRecognition {
    private PptReRecognition() {}

    /** 预览动作。REVIEW 仅提示人工核对，其余动作可在确认后写入数据库。 */
    public enum Action { ADD, UPDATE, REMOVE, RESTORE, RESTORE_MANUAL, ASSIGN, SECTION, REVIEW }

    /** 页面展示的一条差异，包含原命中、本次命中和新增经办人。 */
    public record Change(String key, Action action, int pageNo, String title, String department,
                         String previousKeywords, String keywords, String previousSourceText, String sourceText,
                         List<String> addedHandlers, boolean canReopen, String reason) {}

    /** 重识别预览，修订标识用于校验提交时看到的是否仍为同一份差异。 */
    public record Preview(String revision, List<Change> changes, int unchanged) {}

    /** 参与比对的原事项快照，包含反馈修订、经办关系和继承的人工分派。 */
    public record Existing(long id, int pageNo, String title, String department, String keywords,
                           String sourceText, String fingerprint, String status, int assignmentRevision,
                           String handlerIds, Long feedbackId, Long assignmentChangeId, String transferredFrom,
                           int recognitionRevision, boolean manualCreation, String recognizedKeywords, String handlerOverride,
                           String section) {
        boolean archived() { return "NOT_MATCHED".equals(status); }
        boolean manuallyAdded() { return manualCreation || (fingerprint != null && fingerprint.startsWith("manual:")); }
        /** 人工补录、删除或转派过的事项需要人工核对。 */
        boolean protectedByUser() {
            return assignmentRevision > 0 || "DELETED".equals(status) || manuallyAdded();
        }
        List<String> handlers() {
            return splitIds(handlerIds);
        }
        List<String> previousDepartments() {
            return splitIds(transferredFrom);
        }
        private static List<String> splitIds(String joined) {
            // Mapper 使用 ASCII 单元分隔符拼接账号和部门，保留名称中的常用标点。
            return joined == null ? List.of() : List.of(joined.split("\u001f"));
        }
    }

    private record Key(int page, String department) {
        String display() { return page + ":" + department; }
    }

    record Planned(Change change, Existing existing, RecognizedFinding match) {}

    record Plan(List<Planned> entries, int unchanged) {
        List<Change> changes() { return entries.stream().map(Planned::change).toList(); }
    }

    /** 计算事项新增、更新、退出、恢复及经办人追加，保留识别冲突供人工核对。 */
    static Plan compare(List<Existing> existing, List<RecognizedFinding> matches, PptHandlerInheritance handlerInheritance,
                        PptDepartmentRouting routing) {
        var original = new TreeMap<Key, List<Existing>>(Comparator.comparingInt(Key::page).thenComparing(Key::department));
        var protectedKeys = new HashSet<Key>();
        var ambiguousPages = new HashSet<Integer>();
        for (var item : existing) {
            var key = new Key(item.pageNo(), Objects.requireNonNullElse(item.department(), ""));
            original.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
            // 转派来源或当前归属不明时，整页交由人工核对；有历史归属时保护曾转出的部门。
            if (item.department() == null || (item.assignmentRevision() > 0 && item.previousDepartments().isEmpty())) {
                ambiguousPages.add(item.pageNo());
            }
            for (String department : item.previousDepartments()) protectedKeys.add(new Key(item.pageNo(), department));
        }
        var recognized = new java.util.HashMap<Key, RecognizedFinding>();
        for (var match : matches) {
            var key = new Key(match.pageNo(), match.department());
            recognized.put(key, match);
            original.computeIfAbsent(key, ignored -> new ArrayList<>());
        }
        var entries = new ArrayList<Planned>();
        int unchanged = 0;
        for (var entry : original.entrySet()) {
            var key = entry.getKey();
            var old = entry.getValue();
            var match = recognized.get(key);
            var item = old.isEmpty() ? null : old.get(0);
            // 唯一的人工新增事项独立于关键词结果。旧流程误移出的记录恢复原主键和反馈。
            if (old.size() == 1 && item.manuallyAdded() && !"DELETED".equals(item.status())
                    && !protectedKeys.contains(key) && !ambiguousPages.contains(key.page())) {
                if (item.archived()) {
                    entries.add(change(key, Action.RESTORE_MANUAL, item, null, List.of(), "恢复此前移出清单的人工新增事项"));
                } else if (match == null) {
                    unchanged++;
                } else {
                    entries.add(change(key, Action.REVIEW, item, match, List.of(), "该页已有人工新增事项，已保留原分派和反馈"));
                }
                continue;
            }
            if (old.size() > 1 || protectedKeys.contains(key) || ambiguousPages.contains(key.page())
                    || (item != null && item.protectedByUser())) {
                if (match != null || old.stream().anyMatch(row -> !"DELETED".equals(row.status()) && !row.archived())) {
                    entries.add(change(key, Action.REVIEW, item, match, List.of(), "该页部门存在人工调整或无法唯一匹配，请核对原事项"));
                }
            } else if (item == null) {
                entries.add(change(key, Action.ADD, null, match, match.handlers(), null));
            } else if (match == null) {
                if (!item.archived()) entries.add(change(key, Action.REMOVE, item, null, List.of(), null));
            } else {
                var additions = additionalHandlers(item, match, handlerInheritance);
                if (item.archived()) {
                    entries.add(change(key, Action.RESTORE, item, match, additions, null));
                } else if (!sameMatch(item, match)) {
                    entries.add(change(key, Action.UPDATE, item, match, additions, null));
                } else if (!additions.isEmpty()) {
                    entries.add(change(key, Action.ASSIGN, item, match, additions, null));
                } else if (routing.policy(key.department()) != null && !Objects.equals(item.section(), match.section())) {
                    entries.add(change(key, Action.SECTION, item, match, List.of(), "部门规则变更后更新板块归属"));
                } else {
                    unchanged++;
                }
            }
        }
        return new Plan(List.copyOf(entries), unchanged);
    }

    /** 比较命中内容，兼容尚未保存完整命中指纹的旧事项。 */
    private static boolean sameMatch(Existing item, RecognizedFinding match) {
        if (item.fingerprint() != null && item.fingerprint().startsWith("scan:")) return item.fingerprint().equals(match.fingerprint());
        if (!Objects.equals(item.sourceText(), match.text())) return false;
        if (Objects.equals(item.keywords(), match.keywordLabel())) return true;
        var oldKeywords = new HashSet<>(Arrays.asList(Objects.requireNonNullElse(item.keywords(), "").split("、")));
        // 历史事项只保存过首段命中的原文和命中词，页面和识别范围均沿用原版本。
        return oldKeywords.equals(new HashSet<>(match.keywords()));
    }

    /** 组装预览展示数据，并保留写入时需要的原事项和新命中。 */
    private static Planned change(Key key, Action action, Existing item, RecognizedFinding match,
                                  List<String> additions, String reason) {
        String title = match == null ? item.title() : match.title();
        boolean canReopen = action == Action.ASSIGN && PptFeedbackMailTable.isAnalyzed(item.status());
        return new Planned(new Change(key.display(), action, key.page(), title, key.department(),
                item == null ? null : item.keywords(), match == null ? null : match.keywordLabel(),
                item == null ? null : item.sourceText(), match == null ? null : match.evidenceText(),
                additions, canReopen, reason), item, match);
    }

    /** 本版手调和仍符合继承条件的历史手调都优先于自动追加。 */
    private static List<String> additionalHandlers(Existing item, RecognizedFinding match,
                                                   PptHandlerInheritance handlerInheritance) {
        if (item.assignmentChangeId() != null || handlerInheritance.appliesToReRecognition(item, match)) return List.of();
        var current = new HashSet<>(item.handlers());
        return match.handlers().stream().filter(handler -> !current.contains(handler)).toList();
    }
}
