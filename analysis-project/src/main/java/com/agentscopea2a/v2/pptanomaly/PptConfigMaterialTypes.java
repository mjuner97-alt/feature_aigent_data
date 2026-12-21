package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.agentscopea2a.mapper.gauss.PptAnomalyMapper.SharedConfigType;
import java.util.Collection;
import java.util.HashSet;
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

    /** 在材料类型锁内校验不按板块匹配时可展示的板块数量。 */
    static void requireSingleBoard(Collection<String> configured, Collection<String> added) {
        var names = new HashSet<>(configured);
        names.addAll(added);
        if (names.size() > 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "不按板块匹配的材料类型最多只能配置一个板块，请在「板块配置」中调整");
        }
    }

    /** 锁定材料类型配置并计算共享组原成员和目标成员。 */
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

    /** 在配置锁下读取指定名称的共享组成员。 */
    List<Long> lockMembers(String kind, String name, long typeId) {
        return change(kind, name, typeId, null, null).previous();
    }

    /** 按类型与名称定位共享组，兼容独立配置。 */
    static List<Long> memberIds(List<SharedConfigType> links, String name, long typeId) {
        var group = links.stream().filter(link -> link.name().equals(name) && link.typeId() == typeId)
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        return group == null ? List.of(typeId) : links.stream().filter(link -> group.equals(link.groupId()))
                .map(SharedConfigType::typeId).toList();
    }

    /** 从共享配置记录中筛出当前组的成员。 */
    private List<SharedConfigType> members(String kind, String name, long typeId) {
        var links = persistence.sharedConfigTypes(kind);
        var group = links.stream().filter(link -> link.name().equals(name) && link.typeId() == typeId)
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        return group == null ? List.of() : links.stream().filter(link -> group.equals(link.groupId())).toList();
    }

    /** 落库经校验的配置数据。 */
    void save(String kind, String name, Membership membership) {
        boolean shared = membership.selected().size() > 1;
        if (!shared && membership.groupId() == null) return;
        String id = shared ? Objects.requireNonNullElseGet(membership.groupId(), () -> UUID.randomUUID().toString()) : null;
        for (long typeId : membership.selected()) persistence.setSharedConfigGroup(kind, name, typeId, id);
    }

    /** 返回前端列表应展示的共享材料类型列表。 */
    static List<String> visibleTypes(List<SharedConfigType> links, String name, String materialType) {
        var group = links.stream().filter(link -> link.name().equals(name) && link.materialType().equals(materialType))
                .map(SharedConfigType::groupId).findFirst().orElse(null);
        if (group == null) return materialType.isBlank() ? List.of() : List.of(materialType);
        return links.stream().filter(link -> group.equals(link.groupId())).map(SharedConfigType::materialType).toList();
    }
}
