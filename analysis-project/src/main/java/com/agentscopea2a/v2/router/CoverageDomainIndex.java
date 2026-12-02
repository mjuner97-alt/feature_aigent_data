package com.agentscopea2a.v2.router;

import java.util.Set;

/**
 * F-0 快筛的覆盖域词表（I-2 禁硬编码）：来源 = S-4 skill 层级关键词 ∪ S-3 tool 目录
 * topicTags/metricTags 并集，normalized 后提供。
 */
public interface CoverageDomainIndex {

    /** normalized 覆盖域词表；不得返回 null（空词表视为无覆盖）。 */
    Set<String> coverageTerms();

    /**
     * 词表可用性：false（索引未建/加载失败）→ F-0 判 UNRESOLVED 走 fail-closed，
     * 不得当作空词表放行。
     */
    boolean available();
}
