package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.skills.SkillRoutingMetadata;
import com.agentscopea2a.v2.skills.SkillTermMatcher;
import com.agentscopea2a.v2.toolrouting.ToolRoutingMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * F-0 覆盖域词表实现（I-2 禁硬编码）：S-4 skill 层级关键词（三层）∪ S-3 tool 目录
 * topicTags/metricTags 并集，统一 SkillTermMatcher.normalize（与 span/strip 同坐标系）。
 * 读失败 → available()=false（CF-4 事实不可得 → UNCERTAIN fail-closed），不当作空词表放行。
 */
public class MetadataCoverageDomainIndex implements CoverageDomainIndex {

    private static final Logger log = LoggerFactory.getLogger(MetadataCoverageDomainIndex.class);

    private final Supplier<List<SkillRoutingMetadata>> skillSupplier;
    private final Supplier<List<ToolRoutingMetadata>> toolSupplier;

    public MetadataCoverageDomainIndex(Supplier<List<SkillRoutingMetadata>> skillSupplier,
                                       Supplier<List<ToolRoutingMetadata>> toolSupplier) {
        this.skillSupplier = skillSupplier;
        this.toolSupplier = toolSupplier;
    }

    @Override
    public Set<String> coverageTerms() {
        try {
            return collect();
        } catch (Exception e) {
            log.warn("coverage domain index read failed: {}", e.getMessage());
            return Set.of();
        }
    }

    @Override
    public boolean available() {
        try {
            collect();
            return true;
        } catch (Exception e) {
            log.warn("coverage domain index unavailable: {}", e.getMessage());
            return false;
        }
    }

    private Set<String> collect() {
        Set<String> out = new LinkedHashSet<>();
        for (SkillRoutingMetadata m : skillSupplier.get()) {
            if (m == null) {
                continue;
            }
            addAll(out, m.level1Keywords());
            addAll(out, m.level2Keywords());
            addAll(out, m.level3Keywords());
        }
        for (ToolRoutingMetadata t : toolSupplier.get()) {
            if (t == null) {
                continue;
            }
            addAll(out, t.topicTags());
            addAll(out, t.metricTags());
        }
        return out;
    }

    private static void addAll(Set<String> out, List<String> terms) {
        if (terms == null) {
            return;
        }
        for (String w : terms) {
            String n = w == null ? null : SkillTermMatcher.normalize(w);
            if (n != null && !n.isBlank()) {
                out.add(n);
            }
        }
    }
}
