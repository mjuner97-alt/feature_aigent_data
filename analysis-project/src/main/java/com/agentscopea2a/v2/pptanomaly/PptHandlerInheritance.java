package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.HandlerCarrySource;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 保存人工分派依据，供新版发布和同版本重新识别使用。调用方持有版本锁。 */
final class PptHandlerInheritance {
    private final PptAnomalyMapper persistence;
    private final ObjectMapper mapper;

    PptHandlerInheritance(PptAnomalyMapper persistence, ObjectMapper mapper) {
        this.persistence = persistence;
        this.mapper = mapper;
    }

    /** 连续手调只更新选中的名单，比较基准仍取首次手调前的自动分派。 */
    void remember(long findingId, String saved, List<String> previous, List<String> selected) {
        var existing = readOverride(saved);
        String legacy = existing == null ? persistence.legacyAutomaticHandlers(findingId) : null;
        var automatic = existing != null ? existing.automatic() : legacy == null ? previous : readList(legacy);
        // 上一稿继承的 A 被改为 B 后，新稿再次自动给出 A 也应沿用 B。
        var replaced = existing != null && Set.copyOf(existing.selected()).equals(Set.copyOf(previous))
                ? previous : List.<String>of();
        persistence.saveHandlerOverride(findingId, encode(new HandlerOverride(automatic, selected, replaced)));
    }

    /** 新版继承手调时没有本版调整记录，重新识别按完整命中词和分派快照判断。 */
    boolean appliesToReRecognition(PptReRecognition.Existing existing, PptImportSnapshotWriter.RecognizedFinding match) {
        var override = readOverride(existing.handlerOverride());
        if (override == null || match.keywords().isEmpty()) return false;
        return Set.copyOf(readList(existing.recognizedKeywords())).equals(Set.copyOf(match.keywords()))
                && override.matches(match.handlers(), existing.handlers());
    }

    /** 按反馈匹配结果恢复人工分派，并在同一事务中同步后续反馈合并使用的名单。 */
    void carry(long versionId, long previous, List<PptFeedbackMatcher.Group> groups, Map<Long, List<String>> handlers) {
        if (groups.isEmpty()) return;
        var overrides = new HashMap<Long, HandlerOverride>();
        for (HandlerCarrySource row : persistence.handlerCarrySources(previous)) {
            var override = readOverride(row.handlerOverride());
            if (override == null && row.legacyAutomatic() != null) {
                override = new HandlerOverride(readList(row.legacyAutomatic()), readList(row.legacySelected()), List.of());
            }
            if (override != null) overrides.put(row.sourceFindingId(), override);
        }
        var orders = new ArrayList<PptAnomalyMapper.HandlerOrderPair>();
        for (var group : groups) {
            for (var target : group.targets()) {
                long id = target.findingId();
                var automatic = handlers.getOrDefault(id, List.of());
                var inherited = resolve(group, overrides, automatic, handlers);
                if (inherited == null) {
                    // 没有手调时只继承唯一来源的排序，绝不恢复已被移除的人员。
                    if (group.sources().size() == 1 && automatic.size() > 1) {
                        orders.add(new PptAnomalyMapper.HandlerOrderPair(id, group.sources().get(0).findingId()));
                    }
                    continue;
                }
                if (!automatic.equals(inherited.selected())) {
                    persistence.prepareFindingHandlerChange(id);
                    persistence.deleteAssignmentHandlers(id);
                    persistence.saveHandlerOrder(id, inherited.selected());
                    handlers.put(id, inherited.selected());
                }
                persistence.saveHandlerOverride(id, encode(inherited));
            }
        }
        for (int i = 0; i < orders.size(); i += 500) {
            var batch = orders.subList(i, Math.min(i + 500, orders.size()));
            if (persistence.carryHandlerOrder(batch) == 0) continue;
            // 只在实际继承了排序时批量重读，确保分栏顺序与数据库的空序号、同序号规则一致。
            var ids = new LinkedHashSet<Long>();
            batch.forEach(pair -> ids.add(pair.findingId()));
            var sorted = new HashMap<Long, List<String>>();
            for (var row : persistence.visibleFindingHandlers(versionId, ids)) {
                sorted.computeIfAbsent(row.findingId(), ignored -> new ArrayList<>()).add(row.userId());
            }
            handlers.putAll(sorted);
        }
    }

    /** 分页合并时若多份手调名单冲突，则保留新稿自动分派，避免仅按出现顺序选人。 */
    private HandlerOverride resolve(PptFeedbackMatcher.Group group, Map<Long, HandlerOverride> overrides,
            List<String> automatic, Map<Long, List<String>> handlers) {
        HandlerOverride choice = null;
        boolean conflict = false;
        for (var source : group.sources()) {
            var override = overrides.get(source.findingId());
            if (override == null) continue;
            var inherited = override.forNextVersion(automatic, handlers.getOrDefault(source.findingId(), List.of()));
            if (inherited == null) continue;
            if (choice == null) choice = inherited;
            else if (!Set.copyOf(choice.selected()).equals(Set.copyOf(inherited.selected()))) conflict = true;
        }
        return conflict ? null : choice;
    }

    /** 自动名单、人工确认名单及上次被替换的名单，兼容旧快照缺少 replaced。 */
    private record HandlerOverride(List<String> automatic, List<String> selected, List<String> replaced) {
        /** 只在归属唯一且人工快照仍有效时跨稿合并，避免旧调整覆盖全新的自动分派。 */
        HandlerOverride forNextVersion(List<String> current, List<String> previousActual) {
            if (selected.isEmpty() || !Set.copyOf(selected).equals(Set.copyOf(previousActual))) return null;
            var known = new LinkedHashSet<>(automatic);
            if (replaced != null) known.addAll(replaced);
            if (!current.isEmpty() && java.util.Collections.disjoint(current, known)
                    && java.util.Collections.disjoint(current, selected)) return null;

            // 已手动移除的账号不能因重新自动命中而复活；本稿首次出现的账号仍需保留。
            var merged = new LinkedHashSet<>(previousActual);
            for (String user : current) if (!known.contains(user)) merged.add(user);
            known.removeAll(merged);
            return new HandlerOverride(current, List.copyOf(merged), List.copyOf(known));
        }

        boolean matches(List<String> currentAutomatic, List<String> previousActual) {
            var current = Set.copyOf(currentAutomatic);
            // 首次从未分派调整为有人负责时，空名单也是有效的自动分派基准。
            return !selected.isEmpty()
                    && (Set.copyOf(automatic).equals(current)
                        || (replaced != null && !replaced.isEmpty() && Set.copyOf(replaced).equals(current)))
                    && Set.copyOf(selected).equals(Set.copyOf(previousActual));
        }
    }

    /** 解析事项的人工经办人覆盖配置。 */
    private HandlerOverride readOverride(String value) {
        if (value == null) return null;
        try {
            return mapper.readValue(value, HandlerOverride.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取例会材料人工分派快照", e);
        }
    }

    /** 解析持久化的经办人认证号列表。 */
    private List<String> readList(String value) {
        if (value == null) return List.of();
        try {
            return mapper.readValue(value, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取例会材料的分派名单或命中关键词", e);
        }
    }

    /** 将分派快照编码为数据库可保存的格式。 */
    private String encode(HandlerOverride value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存例会材料人工分派快照", e);
        }
    }
}
