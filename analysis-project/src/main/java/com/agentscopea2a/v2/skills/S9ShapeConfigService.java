package com.agentscopea2a.v2.skills;

import com.agentscopea2a.v2.router.ShapeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * S-9 合并配置面共享服务（拍板 C1 单一数据源双消费方）：实现 {@link com.agentscopea2a.v2.router.S9Lexicon}
 * 供 Router 只读判决，同时供直接执行轨 param assembly 注入读取 binding —— 两处共用同一实例，
 * 禁止各养一份词表（Doc 2 §8.1）。
 *
 * <p>fail-open 契约（S9Lexicon §words）：读失败/空表 → 空词表，行为回退现状（NG-19）；
 * binding 未声明 → Router 侧 CF-2 CAPABILITY_UNDECLARED（宁可多走 Probe）。
 */
public class S9ShapeConfigService implements com.agentscopea2a.v2.router.S9Lexicon {

    private static final Logger log = LoggerFactory.getLogger(S9ShapeConfigService.class);

    private final Supplier<List<S9ShapeConfig>> rowsSupplier;

    /** 撞词互斥校验的保留词表源（拍板④：维度词表归 dimension_key_config 管）；可 null（DB-free 测试）。 */
    private final com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository dimensionKeyRepo;

    public S9ShapeConfigService(S9ShapeConfigRepository repo,
                                com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository dimensionKeyRepo) {
        this(repo::findAllEnabled, dimensionKeyRepo);
    }

    S9ShapeConfigService(Supplier<List<S9ShapeConfig>> rowsSupplier,
                         com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository dimensionKeyRepo) {
        this.rowsSupplier = rowsSupplier;
        this.dimensionKeyRepo = dimensionKeyRepo;
    }

    /** 全量加工词表（normalized 去重保序；非法 shape_type 行跳过，fail-open）。 */
    @Override
    public List<Word> words() {
        try {
            LinkedHashMap<String, Word> out = new LinkedHashMap<>();
            for (S9ShapeConfig row : rowsSupplier.get()) {
                if (row == null || !row.enabled()) {
                    continue;
                }
                ShapeType st = parseShapeType(row.shapeType());
                if (st == null) {
                    continue;
                }
                for (String w : row.words()) {
                    String n = w == null ? null : SkillTermMatcher.normalize(w);
                    if (n == null || n.isBlank()) {
                        continue;
                    }
                    out.putIfAbsent(n, new Word(n, st));
                }
            }
            return List.copyOf(out.values());
        } catch (Exception e) {
            log.warn("S9ShapeConfigService.words failed (fail-open): {}", e.getMessage());
            return List.of();
        }
    }

    /** skill × shape 能力绑定声明；empty = 未声明（Router 侧 CF-2 fail-closed）。 */
    @Override
    public Optional<Binding> binding(String skillName, ShapeType shapeType) {
        if (skillName == null || shapeType == null) {
            return Optional.empty();
        }
        try {
            return rowsSupplier.get().stream()
                    .filter(r -> r != null && r.enabled())
                    .filter(r -> skillName.equals(r.skillName()))
                    .filter(r -> shapeType == parseShapeType(r.shapeType()))
                    .findFirst()
                    .map(r -> new Binding(r.valueParam(), r.axisParam(), r.supported()));
        } catch (Exception e) {
            log.warn("S9ShapeConfigService.binding failed (fail-open): {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 保存时撞词互斥校验（拍板④词表分立）：S-9 只收结果加工词，与维度词表
     * （dimension_key_config aliases，含 drillDown 的「X维度」形态词）及「分布」触发词
     * 撞词 → 返回撞词集合（非空 = 拒绝保存，调用方报错）。
     */
    public Set<String> findVocabCollisions(List<String> words) {
        if (words == null || words.isEmpty()) {
            return Set.of();
        }
        Set<String> reserved = new LinkedHashSet<>();
        if (dimensionKeyRepo != null) {
            try {
                for (com.agentscopea2a.v2.dimension.DimensionKeyConfig row : dimensionKeyRepo.findAllEnabled()) {
                    if (row.aliases() == null) {
                        continue;
                    }
                    for (com.agentscopea2a.v2.dimension.DimensionKeyConfig.AliasMapping a : row.aliases()) {
                        String n = a.alias() == null ? null : SkillTermMatcher.normalize(a.alias());
                        if (n != null && !n.isBlank()) {
                            reserved.add(n);
                            reserved.add(n + "维度");
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("S9ShapeConfigService 撞词校验读维度词表失败: {}", e.getMessage());
            }
        }
        reserved.add(SkillTermMatcher.normalize(DirectSkillExecutor.DISTRIBUTION_TRIGGER));
        Set<String> collisions = new LinkedHashSet<>();
        for (String w : words) {
            String n = w == null ? null : SkillTermMatcher.normalize(w);
            if (n != null && !n.isBlank() && reserved.contains(n)) {
                collisions.add(n);
            }
        }
        return collisions;
    }

    private static ShapeType parseShapeType(String shapeType) {
        if (shapeType == null || shapeType.isBlank()) {
            return null;
        }
        try {
            return ShapeType.valueOf(shapeType.trim());
        } catch (IllegalArgumentException e) {
            log.warn("S9ShapeConfigService: 非法 shape_type '{}' 行跳过", shapeType);
            return null;
        }
    }
}
