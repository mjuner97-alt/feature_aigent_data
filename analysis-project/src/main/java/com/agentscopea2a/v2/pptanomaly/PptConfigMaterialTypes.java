package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.SharedConfigType;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.ToLongFunction;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Maintains shared configuration membership while existing material readers remain scoped by type. */
final class PptConfigMaterialTypes {
    private final PptAnomalyMapper persistence;

    PptConfigMaterialTypes(PptAnomalyMapper persistence) {
        this.persistence = persistence;
    }

    record Membership(String groupId, List<Long> previous, List<Long> selected) {}

    Membership change(String kind, String name, Long typeId, List<String> materialTypes,
                      ToLongFunction<String> resolveType) {
        // Lock in the same order for both changes to membership and changes to shared configuration values.
        var lockedTypes = persistence.lockConfigMaterialTypes();
        var members = typeId == null ? List.<SharedConfigType>of() : members(kind, name, typeId);
        var previous = typeId == null ? List.<Long>of()
                : members.isEmpty() ? List.of(typeId) : members.stream().map(SharedConfigType::typeId).toList();
        List<Long> selected = materialTypes == null ? previous
                : materialTypes.stream().mapToLong(resolveType).distinct().sorted().boxed().toList();
        if (selected.stream().anyMatch(id -> id != 0 && !lockedTypes.contains(id))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "材料类型不存在，请刷新后重试");
        }
        return new Membership(members.isEmpty() ? null : members.get(0).groupId(), previous, selected);
    }

    List<Long> lockMembers(String kind, String name, long typeId) {
        return change(kind, name, typeId, null, null).previous();
    }

    static List<Long> memberIds(List<SharedConfigType> links, String name, long typeId) {
        var group = links.stream().filter(link -> link.name().equals(name) && link.typeId() == typeId)
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        return group == null ? List.of(typeId) : links.stream().filter(link -> group.equals(link.groupId()))
                .map(SharedConfigType::typeId).toList();
    }

    private List<SharedConfigType> members(String kind, String name, long typeId) {
        var links = persistence.sharedConfigTypes(kind);
        var group = links.stream().filter(link -> link.name().equals(name) && link.typeId() == typeId)
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        return group == null ? List.of() : links.stream().filter(link -> group.equals(link.groupId())).toList();
    }

    void save(String kind, String name, Membership membership) {
        boolean shared = membership.selected().size() > 1;
        if (!shared && membership.groupId() == null) return;
        String id = shared ? Objects.requireNonNullElseGet(membership.groupId(), () -> UUID.randomUUID().toString()) : null;
        for (long typeId : membership.selected()) persistence.setSharedConfigGroup(kind, name, typeId, id);
    }

    static List<String> visibleTypes(List<SharedConfigType> links, String name, String materialType) {
        var group = links.stream().filter(link -> link.name().equals(name) && link.materialType().equals(materialType))
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        if (group == null) return materialType.isBlank() ? List.of() : List.of(materialType);
        return links.stream().filter(link -> group.equals(link.groupId())).map(SharedConfigType::materialType).toList();
    }
}
