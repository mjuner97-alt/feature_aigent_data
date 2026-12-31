package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.CarryRow;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 按组继承自动反馈，人工事项单独定位页面。 */
final class PptFeedbackMatcher {
    /** 人工事项没有自动关键词，先定位页面，再按部门检查是否已有新命中。 */
    record Match(CarryRow source, CarryRow target, boolean createManual) {}
    /** 自动事项只比较业务归属，关键词与人员顺序不影响结果。 */
    private record Key(String chapter, String title, String department, Set<String> keywords) {}

    /** 人工事项定位使用完整标题，判断页面唯一性使用基础标题。 */
    private record PageKey(String chapter, String title) {}

    /** 经办人分派可跨分页匹配，反馈仅使用两稿均唯一的页面。 */
    record Group(List<CarryRow> sources, List<CarryRow> targets) {
        boolean uniqueForFeedback(Map<Long, Long> previousSlides) {
            return sources.size() == 1 && targets.size() == 1
                    && Objects.equals(sources.get(0).slideId(), previousSlides.get(targets.get(0).slideId()));
        }
    }

    // 只认末尾 1～999，保留年份、前导零、连字符和业务括号。
    private static final Pattern PAGE_SUFFIX = Pattern.compile("\\([1-9][0-9]{0,2}\\)$");
    private static final Pattern PAGE_FRACTION = Pattern.compile("\\(\\s*\\d+\\s*[/／]\\s*([1-9]\\d*)\\s*\\)$");

    /** 统一中英文括号，先去除首尾空白，再提取分页基础标题。 */
    static String groupTitle(String title) {
        return PAGE_SUFFIX.matcher(PptImportSnapshotWriter.titleKey(title)).replaceFirst("").stripTrailing();
    }

    /** 在筛选部门、关键词和经办人之前按实际页面计数，调人时也要计入只有标题的其他页。 */
    static Map<Long, Long> singleFeedbackSlides(long previous, List<CarryRow> rows) {
        var oldPages = new HashMap<PageKey, Set<Long>>();
        var newPages = new HashMap<PageKey, Set<Long>>();
        var explicitMulti = new HashSet<PageKey>();
        for (var row : rows) {
            String title = PptImportSnapshotWriter.titleKey(row.titleKey());
            var fraction = PAGE_FRACTION.matcher(title);
            boolean numbered = fraction.find();
            String base = numbered ? title.substring(0, fraction.start()).stripTrailing() : groupTitle(title);
            if (base.isBlank()) continue;
            var key = new PageKey(row.chapterScope(), base);
            // 例如“质量（1/2）”，即使另一页被跳过，标题也明确表示有多页。
            if (numbered && !"1".equals(fraction.group(1))) explicitMulti.add(key);
            var pages = row.versionId() == previous ? oldPages : newPages;
            pages.computeIfAbsent(key, ignored -> new HashSet<>()).add(row.slideId());
        }
        // 新稿页面 -> 唯一对应的旧稿页面。
        var eligible = new HashMap<Long, Long>();
        oldPages.forEach((key, sources) -> {
            var targets = newPages.get(key);
            if (sources.size() == 1 && targets != null && targets.size() == 1 && !explicitMulti.contains(key)) {
                eligible.put(targets.iterator().next(), sources.iterator().next());
            }
        });
        return eligible;
    }

    /** 先判断两稿是否涉及分页，再按章节、基础标题和责任部门确定同一批名单和反馈来源。 */
    static List<Group> candidates(PptAnomalyMapper db, long previous, List<CarryRow> rows,
            Function<String, List<String>> decode, Set<Long> occupied, PptImportSnapshotWriter writer, Long refillId) {
        var paged = new LinkedHashSet<PageKey>();
        for (var row : rows) {
            String title = PptImportSnapshotWriter.titleKey(row.titleKey());
            if (PAGE_SUFFIX.matcher(title).find()) paged.add(new PageKey(row.chapterScope(), groupTitle(title)));
        }
        var groups = new LinkedHashMap<Key, Group>();
        var legacy = new ArrayList<CarryRow>();
        for (var row : rows) {
            if (row.manual() || row.findingId() == null || row.department() == null || row.department().isBlank()) continue;
            String title = groupTitle(row.titleKey());
            if (title.isBlank()) continue;
            boolean source = row.versionId() == previous;
            if (!source && (occupied.contains(row.findingId())
                    || (refillId == null ? !untouched(row) : !row.findingId().equals(refillId)))) continue;
            // 单页变多页、多页变单页时，无后缀的一边同样需要按关键词归组。
            boolean needsKeywords = paged.contains(new PageKey(row.chapterScope(), title));
            if (needsKeywords && row.keywords() == null && source && row.keyword() != null && row.keyword().contains("、")) {
                legacy.add(row);
                continue;
            }
            Set<String> words = !needsKeywords ? Set.of() : row.keywords() != null ? Set.copyOf(decode.apply(row.keywords()))
                    : row.keyword() == null || row.keyword().isBlank() ? Set.of() : Set.of(row.keyword());
            if (needsKeywords && words.isEmpty()) continue;
            var key = new Key(row.chapterScope(), title, row.department(), words);
            var group = groups.computeIfAbsent(key, k -> new Group(new ArrayList<>(), new ArrayList<>()));
            (source ? group.sources() : group.targets()).add(row);
        }
        var ids = legacy.stream().map(CarryRow::slideId).distinct().toList();
        var texts = new HashMap<Long, PptAnomalyMapper.CarryText>();
        for (int i = 0; i < ids.size(); i += 500) {
            for (var text : db.carryTexts(Set.copyOf(ids.subList(i, Math.min(ids.size(), i + 500)))))
                texts.put(text.slideId(), text);
        }
        for (var row : legacy) {
            var text = texts.get(row.slideId());
            if (text == null) continue;
            for (var entry : groups.entrySet()) {
                var key = entry.getKey();
                if (!entry.getValue().targets().isEmpty() && Objects.equals(key.chapter(), row.chapterScope())
                        && key.title().equals(groupTitle(row.titleKey()))
                        && key.department().equals(row.department())
                        && writer.matchesLegacyKeywords(text.title(), text.texts(), key.keywords(), row.fingerprint())) {
                    entry.getValue().sources().add(row);
                    break;
                }
            }
        }
        var matches = new ArrayList<Group>();
        for (var entry : groups.entrySet()) {
            var group = entry.getValue();
            if (group.sources().isEmpty() || group.targets().isEmpty()) continue;
            // 历史数据可能存在同章同部门完全同名的独立页，缺少分页标记时不擅自合并。
            if (entry.getKey().keywords().isEmpty() && (group.sources().size() > 1 || group.targets().size() > 1)) continue;
            group.sources().sort(java.util.Comparator.comparingInt(CarryRow::pageNo));
            matches.add(group);
        }
        return matches;
    }

    /** 名单恢复后再按账号交集筛选来源，不能提前丢掉仅有手调经办人的上一稿。 */
    static List<Group> forHandlers(List<Group> matches, Map<Long, List<String>> handlers) {
        var result = new ArrayList<Group>();
        for (var group : matches) {
            // 不同目标的交集可能不同，按目标名单分别合并，避免把其他经办人的反馈复制到本页。
            var targets = group.targets().stream().collect(Collectors.groupingBy(
                    row -> Set.copyOf(handlers.getOrDefault(row.findingId(), List.of()))));
            targets.forEach((selected, pages) -> {
                var sources = group.sources().stream().filter(row -> !java.util.Collections.disjoint(
                        selected, handlers.getOrDefault(row.findingId(), List.of()))).toList();
                if (!sources.isEmpty()) result.add(new Group(sources, pages));
            });
        }
        return result;
    }

    /** 对比全部候选（含未反馈项），避免仅有一条已反馈时误认为页面唯一。 */
    static List<Match> manual(PptAnomalyMapper db, long previous, List<CarryRow> rows,
                             Function<String, List<String>> decode) {
        var pages = rows.stream().collect(Collectors.groupingBy(CarryRow::slideId, LinkedHashMap::new, Collectors.toList()));
        var manualTitles = rows.stream().filter(r -> r.versionId() == previous && r.manual())
                .map(row -> new PageKey(row.chapterScope(), row.titleKey())).collect(Collectors.toSet());
        var groups = new LinkedHashMap<PageKey, List<CarryRow>>();
        for (var page : pages.values()) {
            var first = page.get(0);
            String title = first.titleKey();
            if (title == null || title.isBlank()) continue;
            // 同页可能有多个部门，人工事项按页消歧时每页只能计一次。
            var key = new PageKey(first.chapterScope(), title);
            if (manualTitles.contains(key)) {
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(first);
            }
        }
        var matches = new ArrayList<Match>();
        var ids = new LinkedHashSet<Long>();
        for (var entry : groups.entrySet()) {
            var group = entry.getValue();
            long old = group.stream().filter(r -> r.versionId() == previous).count();
            if (old == 0 || old == group.size()) continue;
            if (group.size() == 2) {
                pair(group, previous, pages, matches);
            } else {
                group.forEach(row -> ids.add(row.slideId()));
            }
        }
        if (ids.isEmpty()) return matches;
        var bodies = new HashMap<Long, String>();
        var keys = List.copyOf(ids);
        for (int i = 0; i < keys.size(); i += 500) {
            for (var text : db.carryTexts(Set.copyOf(keys.subList(i, Math.min(i + 500, keys.size()))))) {
                String body = normalize(text.title(), decode.apply(text.texts()));
                if (!body.isEmpty()) bodies.put(text.slideId(), body);
            }
        }
        for (var entry : groups.entrySet()) {
            var group = entry.getValue();
            if (group.size() > 2) {
                // 只在原分组内按完整正文匹配，不按页码、出现顺序或剩余候选推断。
                var byBody = group.stream().filter(row -> bodies.containsKey(row.slideId()))
                        .collect(Collectors.groupingBy(row -> bodies.get(row.slideId()), LinkedHashMap::new, Collectors.toList()));
                byBody.values().forEach(items -> pair(items, previous, pages, matches));
            }
        }
        return matches;
    }

    private static boolean untouched(CarryRow target) {
        return target.feedbackId() == null && Integer.valueOf(0).equals(target.revision())
                && ("PENDING_FEEDBACK".equals(target.status()) || "UNASSIGNED".equals(target.status()));
    }

    /** 两版页面唯一对应时，人工事项可复用同部门尚未处理的新命中。 */
    private static void pair(List<CarryRow> group, long previous, Map<Long, List<CarryRow>> pages,
                             List<Match> matches) {
        if (group.size() != 2 || group.get(0).versionId() == group.get(1).versionId()) return;
        int index = group.get(0).versionId() == previous ? 0 : 1;
        var source = group.get(index);
        var target = group.get(1 - index);
        var old = pages.get(source.slideId());
        for (var row : old) {
            String department = row.department();
            if (!row.manual() || department == null || department.isBlank()) continue;
            if (old.stream().filter(r -> department.equals(r.department())).count() != 1) continue;
            var existing = pages.get(target.slideId()).stream().filter(r -> department.equals(r.department())).toList();
            if (existing.isEmpty()) {
                matches.add(new Match(row, target, true));
            } else if (existing.size() == 1 && !existing.get(0).manual() && untouched(existing.get(0))) {
                matches.add(new Match(row, existing.get(0), false));
            }
        }
    }

    /** 剔除标题和排版标点，保留小数点、正负号、百分号和比较符，纯符号不构成有效正文。 */
    static String normalize(String title, List<String> fragments) {
        var text = new StringBuilder();
        for (String fragment : fragments) {
            if (fragment == null) continue;
            for (String line : fragment.lines().toList()) {
                if (!line.strip().equals(title)) text.append(line);
            }
        }
        String value = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replace('−', '-').replaceAll("[\\s\\p{Z}]+", "")
                .replaceAll("(?<!\\d)\\.|\\.(?!\\d)", "")
                .replaceAll("[^\\p{L}\\p{N}.%‰+<>=≤≥≠±-]", "");
        return value.codePoints().anyMatch(Character::isLetterOrDigit) ? value : "";
    }
}
