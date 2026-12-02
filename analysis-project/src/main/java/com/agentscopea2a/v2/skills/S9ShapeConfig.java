package com.agentscopea2a.v2.skills;

import java.util.List;

/**
 * S-9 合并配置面单行（Doc 2 §2.2，拍板 C1：原 S-8/S-9 两表合一，独立新表 s9_shape_config）。
 * 一个 skill × 一个 shape_type 一行；词表分立（拍板④）只收结果加工词。
 */
public record S9ShapeConfig(long id,
                            String skillName,
                            String shapeType,
                            List<String> words,
                            String valueParam,
                            String axisParam,
                            boolean supported,
                            boolean enabled,
                            String note) {

    public S9ShapeConfig {
        words = words == null ? List.of() : List.copyOf(words);
    }
}
