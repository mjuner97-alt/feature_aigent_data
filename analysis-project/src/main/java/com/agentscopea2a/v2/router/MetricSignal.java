package com.agentscopea2a.v2.router;

/**
 * 指标信号（Doc 2 §8.1 RequestObjectives.metrics 口径）。
 * 来源恒为层级关键词命中（selection.levelTrackHits.matchedTerms），零新增配置。
 * 拍板④：firstMentionPos = Integer.MAX_VALUE 的分组保底注入词不计入（无请求文本位置）。
 *
 * @param term            命中词（normalized）
 * @param skillName       承载该词的层级轨候选 skill（M-4 DIFF_SKILL 判定依据）
 * @param firstMentionPos 该词在 normalized 问题中的出现位置（LevelTrackHit 口径为
 *                        该 skill 全部真命中词的最早位置，仅作排序参考）
 */
public record MetricSignal(String term, String skillName, int firstMentionPos) {
}
