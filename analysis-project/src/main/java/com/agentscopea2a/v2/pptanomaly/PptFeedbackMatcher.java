package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.CarryRow;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 在两版识别快照中双向定位反馈，常规条件不能唯一定位时才比较已识别的正文。 */
final class PptFeedbackMatcher {
    /** 人工事项没有自动关键词，先定位页面，再按部门检查是否已有新命中。 */
    record Match(CarryRow source, CarryRow target, boolean createManual) {}
    /** 关键字用于识别，反馈归属只看标题、部门和最终经办人集合。 */
    private record Key(String title, String department, Set<String> handlers) {}

    /** 对比全部候选（含未反馈项），避免仅有一条已反馈时误认为页面唯一。 */
    static List<Match> match(PptAnomalyMapper db, long previous, List<CarryRow> rows,
                             Map<Long, List<String>> handlers, Function<String, List<String>> decode) {
        var pages = rows.stream().collect(Collectors.groupingBy(CarryRow::slideId, LinkedHashMap::new, Collectors.toList()));
        var manualTitles = rows.stream().filter(r -> r.versionId() == previous && r.manual())
                .map(CarryRow::titleKey).collect(Collectors.toSet());
        var groups = new LinkedHashMap<Key, List<CarryRow>>();
        for (var page : pages.values()) {
            var first = page.get(0);
            String title = first.titleKey();
            if (title == null || title.isBlank()) continue;
            // 同页可能有多个部门，人工事项按页消歧时每页只能计一次。
            if (manualTitles.contains(title)) {
                groups.computeIfAbsent(new Key(title, null, Set.of()), k -> new ArrayList<>()).add(first);
            }
            for (var row : page) {
                if (row.manual() || row.findingId() == null || row.department() == null || row.department().isBlank()) continue;
                var key = new Key(title, row.department(),
                        Set.copyOf(handlers.getOrDefault(row.findingId(), List.of())));
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
            }
        }
        var matches = new ArrayList<Match>();
        var ids = new LinkedHashSet<Long>();
        for (var entry : groups.entrySet()) {
            var group = entry.getValue();
            long old = group.stream().filter(r -> r.versionId() == previous).count();
            if (old == 0 || old == group.size()) continue;
            if (group.size() == 2) {
                pair(group, previous, entry.getKey().department() == null, pages, matches);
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
            boolean manual = entry.getKey().department() == null;
            if (group.size() > 2) {
                // 只在原分组内按完整正文匹配，不按页码、出现顺序或剩余候选推断。
                var byBody = group.stream().filter(row -> bodies.containsKey(row.slideId()))
                        .collect(Collectors.groupingBy(row -> bodies.get(row.slideId()), LinkedHashMap::new, Collectors.toList()));
                byBody.values().forEach(items -> pair(items, previous, manual, pages, matches));
            }
        }
        // 同名页按正文定位的人工事项，优先于只按标题、部门、经办人匹配的其他页事项。
        var manualTargets = matches.stream().filter(m -> m.source().manual() && !m.createManual())
                .map(m -> m.target().findingId()).collect(Collectors.toSet());
        matches.removeIf(m -> !m.source().manual() && manualTargets.contains(m.target().findingId()));
        return matches;
    }

    private static boolean untouched(CarryRow target) {
        return target.feedbackId() == null && Integer.valueOf(0).equals(target.revision())
                && ("PENDING_FEEDBACK".equals(target.status()) || "UNASSIGNED".equals(target.status()));
    }

    /** 两版页面唯一对应时，人工事项可复用同部门尚未处理的新命中。 */
    private static void pair(List<CarryRow> group, long previous, boolean manual, Map<Long, List<CarryRow>> pages,
                             List<Match> matches) {
        if (group.size() != 2 || group.get(0).versionId() == group.get(1).versionId()) return;
        int index = group.get(0).versionId() == previous ? 0 : 1;
        var source = group.get(index);
        var target = group.get(1 - index);
        if (!manual) {
            if (untouched(target)) {
                matches.add(new Match(source, target, false));
            }
            return;
        }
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
