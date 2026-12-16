package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.HandlerCarrySource;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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

    /** 新版已完成自动分派。批量取两版经办人，避免逐条查询候选事项。 */
    void carry(long versionId, long previous) {
        var candidates = persistence.handlerCarrySources(versionId, previous).stream()
                .filter(row -> (row.handlerOverride() != null || row.legacyAutomatic() != null) && sameKeywords(row))
                .toList();
        if (candidates.isEmpty()) return;

        var currentIds = candidates.stream().map(HandlerCarrySource::findingId).collect(Collectors.toSet());
        var priorIds = candidates.stream().map(HandlerCarrySource::sourceFindingId).collect(Collectors.toSet());
        var current = handlers(versionId, currentIds);
        var prior = handlers(previous, priorIds);
        for (var candidate : candidates) {
            var override = readOverride(candidate.handlerOverride());
            if (override == null) {
                override = new HandlerOverride(readList(candidate.legacyAutomatic()), readList(candidate.legacySelected()), List.of());
            }
            long findingId = candidate.findingId();
            if (!override.matches(current.getOrDefault(findingId, List.of()),
                    prior.getOrDefault(candidate.sourceFindingId(), List.of()))) continue;

            // 这里只更新待发布快照。版本发布成功后统一按最终名单通知。
            persistence.prepareFindingHandlerChange(findingId);
            persistence.deleteAssignmentHandlers(findingId);
            for (String handler : override.selected()) persistence.addAssignmentHandler(findingId, handler);
            persistence.saveHandlerOverride(findingId, encode(override));
        }
    }

    /** 确定事项从预设分派或上一版本继承的经办人。 */
    private Map<Long, List<String>> handlers(long versionId, Set<Long> findingIds) {
        var handlers = new HashMap<Long, List<String>>();
        for (var row : persistence.visibleFindingHandlers(versionId, findingIds)) {
            handlers.computeIfAbsent(row.findingId(), ignored -> new ArrayList<>()).add(row.userId());
        }
        return handlers;
    }

    /** 新记录比较结构化关键词，旧记录有分隔歧义时验证原先的命中指纹。 */
    private boolean sameKeywords(HandlerCarrySource row) {
        var current = Set.copyOf(readList(row.keywords()));
        if (current.isEmpty()) return false;
        if (row.sourceKeywords() != null) return current.equals(Set.copyOf(readList(row.sourceKeywords())));
        if (row.sourceKeyword() == null || row.sourceKeyword().isBlank()) return false;
        if (!row.sourceKeyword().contains("、")) return current.equals(Set.of(row.sourceKeyword()));
        return new PptImportSnapshotWriter(persistence, mapper).matchesLegacyKeywords(
                row.sourceSlideTitle(), row.sourceSlideText(), current, row.sourceFingerprint());
    }

    private record HandlerOverride(List<String> automatic, List<String> selected, List<String> replaced) {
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
