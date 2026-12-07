package com.agentscopea2a.v2.skills;

import io.agentscope.core.skill.AgentSkill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Deterministic, keyword-driven selector for model-visible Skill candidates.
 *
 * <p><b>按 skill 自身配置层级的 AND + 双轨并存（2026/10/22 四次定稿）</b>，取代
 * 2026/10/14 的池级收窄（narrowByLevels）与 §8 拍板⑥（阶段一命中时叶层-only 出局）：
 * <ul>
 *   <li><b>显式点名</b>：问题 contains skill 名 → 直接入池恒置顶，豁免 AND。</li>
 *   <li><b>层级轨（配置了 L1/L2/L3 任一层）</b>：每个配置了的层都必须有词条命中问题
 *       （AND，未配置层不设要求），任一配置层未命中 → 该 skill 本轮完全出局。
 *       L2/L3 含保留字「保底」且上层命中时由注入机制供给命中（分组保底不变）。
 *       <b>domain 点名收紧（2026/10/28 方案 / 10/29 用户拍板）</b>：问题命中任一
 *       domain_tags 时，两条轨都只保留配了命中领域标签的 skill —— 未配领域标签
 *       （通用）的 skill 一并出局，层级关键词命中也不例外；显式点名仍豁免。</li>
 *   <li><b>存量轨（三层全空，仅 domain+keywords）</b>：行为与 2026/10/13 之前完全一致
 *       —— domain 互斥域过滤 + 叶层 keywords 命中打分（2000/词 cap 4000）+ domain
 *       排序加成；不再被层级 skill 的命中挤出。2026/10/28 起 domain 命中的 skill
 *       免叶层 keyword 要求入围（domain 命中即入围 = 领域点名是归属声明）。</li>
 *   <li><b>合并排序</b>：显式点名 &gt; domainHit（2026/10/28, 漏斗第 2 层 domain 命中
 *       &gt; 直接执行, 小模型按目录顺序选 skill, 域内 skill 必须排在层级轨前）&gt;
 *       层级轨（漏斗层深度 L3&gt;L2&gt;L1 &gt; 命中词全局位次）&gt; 存量轨（domain+叶层分）
 *       &gt; name。depth 天然分层（层级轨 1-3、存量轨 0）。domainHit 仅在
 *       requestedDomains 非空时可能为 true —— 无 domain 命中时该位比较零变化。</li>
 * </ul>
 *
 * <p>词条支持正则语法（编译失败回退字面包含，语义在 {@link SkillTermMatcher}，与旁路词共用）。
 * 全局关键词优先级（拍板⑧）由可选的 {@code prioritySupplier} 提供（表
 * {@code skill_keyword_priority}），空表 = 功能天然关闭。截断两档：榜首命中链完整
 * （或显式点名）截到 maxVisibleSkills，否则放宽到 fallbackVisibleSkills。
 *
 * <p><b>保底让位 + 组作用域优先级（2026/12/04 卡口计划误路由修复，docs/202612/
 * 卡口计划问法误路由达标率skill分析与修复方案.md F1/F2，拍板①方案A+②同落）</b>，
 * 由 {@code fallbackYieldEnabled} 单开关门控（默认 false = 两条均为现状行为）：
 * <ul>
 *   <li><b>F1 池级让位</b>：层级轨候选中存在任一「真命中」候选（每个配置了的下层都有
 *       span 外真命中）时，纯保底注入候选（L2/L3 命中全部来自保留字注入）不入池——
 *       组内有专 skill 接得住时轮不到兜底；全池皆保底注入时兜底照常顶上。</li>
 *   <li><b>F2 组作用域优先级</b>：优先级位次索引按 L1 分组隔离（key = 组|层|词），
 *       候选的组归属 = 其配置的全部 L1 词命中行表 L1 格拆词后的组集合。修跨组同名词
 *       （尤其保留字「保底」）污染位次的泄漏；候选不属于任何已配置组 = 无优先级（MAX）。
 *       数据源为行表原始行（{@code skill_keyword_line}），L1 仍无优先级（不进位次索引）。</li>
 * </ul>
 */
public class SkillCandidateSelector {

    private static final Logger log = LoggerFactory.getLogger(SkillCandidateSelector.class);

    private static final int DOMAIN_MATCH_SCORE = 6_000;
    private static final int KEYWORD_SCORE_PER_HIT = 2_000;
    private static final int KEYWORD_SCORE_CAP = 4_000;

    /** 分组保底保留字（skill 二级/三级关键词格内精确等于该词 = 声明自己是组兜底，不参与问题匹配）。 */
    static final String FALLBACK_MARKER = "保底";

    private final int maxVisibleSkills;
    private final int fallbackVisibleSkills;
    /** 全局关键词优先级快照来源（拍板⑧）；null = 功能关闭。 */
    private final Supplier<List<SkillKeywordPriority>> prioritySupplier;
    /**
     * 维度实体 span 扫描器（docs/202610/检索关键词与维度值冲突治理方案.md §4）：
     * 词条命中落在实体 span 内 = 假主题信号不计分；null = 屏蔽关闭（行为同 2026/10/28 前）。
     */
    private final DimensionSpanScanner spanScanner;
    /**
     * 行表原始行来源（F2 组作用域索引用，docs/202612 卡口误路由方案 F2）；null = 退回
     * {@code prioritySupplier} 全局索引。仅 fallbackYieldEnabled=true 时消费。
     */
    private final Supplier<List<SkillKeywordPriorityLine>> lineSupplier;
    /**
     * 保底让位开关（2026/12/04 拍板③）：false = F1 池级让位与 F2 组作用域索引均关闭，
     * 行为与本修复前逐字节一致。
     */
    private final boolean fallbackYieldEnabled;

    public SkillCandidateSelector(int maxVisibleSkills, int fallbackVisibleSkills) {
        this(maxVisibleSkills, fallbackVisibleSkills, null, null);
    }

    public SkillCandidateSelector(int maxVisibleSkills, int fallbackVisibleSkills,
                                  Supplier<List<SkillKeywordPriority>> prioritySupplier) {
        this(maxVisibleSkills, fallbackVisibleSkills, prioritySupplier, null);
    }

    public SkillCandidateSelector(int maxVisibleSkills, int fallbackVisibleSkills,
                                  Supplier<List<SkillKeywordPriority>> prioritySupplier,
                                  DimensionSpanScanner spanScanner) {
        this(maxVisibleSkills, fallbackVisibleSkills, prioritySupplier, spanScanner, null, false);
    }

    /** F1/F2 修复构造器（2026/12/04）：行表原始行来源 + 保底让位开关。 */
    public SkillCandidateSelector(int maxVisibleSkills, int fallbackVisibleSkills,
                                  Supplier<List<SkillKeywordPriorityLine>> lineSupplier,
                                  DimensionSpanScanner spanScanner,
                                  boolean fallbackYieldEnabled) {
        this(maxVisibleSkills, fallbackVisibleSkills, null, spanScanner, lineSupplier, fallbackYieldEnabled);
    }

    private SkillCandidateSelector(int maxVisibleSkills, int fallbackVisibleSkills,
                                   Supplier<List<SkillKeywordPriority>> prioritySupplier,
                                   DimensionSpanScanner spanScanner,
                                   Supplier<List<SkillKeywordPriorityLine>> lineSupplier,
                                   boolean fallbackYieldEnabled) {
        this.maxVisibleSkills = Math.max(1, maxVisibleSkills);
        this.fallbackVisibleSkills = Math.max(this.maxVisibleSkills, fallbackVisibleSkills);
        this.prioritySupplier = prioritySupplier;
        this.spanScanner = spanScanner;
        this.lineSupplier = lineSupplier;
        this.fallbackYieldEnabled = fallbackYieldEnabled;
    }

    public SkillCandidateSelection select(List<AgentSkill> allSkills,
                                           List<SkillRoutingMetadata> metadata,
                                           String question) {
        if (allSkills == null || allSkills.isEmpty() || metadata == null || metadata.isEmpty()) {
            return new SkillCandidateSelection(List.of(), false, false, false);
        }
        Set<String> availableNames = allSkills.stream().map(AgentSkill::getName).collect(Collectors.toSet());
        return selectInternal(metadata, question, availableNames::contains);
    }

    /**
     * Metadata-only 入口 (Skill 直接执行路径用, 不加载 AgentSkill): 与 {@link #select}
     * 共享同一套两阶段主体, 差别仅在无 availableNames 过滤。
     * 调用方仍需自行做权限过滤后再传入。
     */
    public SkillCandidateSelection selectFromMetadata(List<SkillRoutingMetadata> metadata, String question) {
        if (metadata == null || metadata.isEmpty()) {
            return new SkillCandidateSelection(List.of(), false, false, false);
        }
        return selectInternal(metadata, question, null);
    }

    private SkillCandidateSelection selectInternal(List<SkillRoutingMetadata> metadata, String question,
                                                    java.util.function.Predicate<String> nameFilter) {
        String normalizedQuestion = normalize(question);
        // 维度实体 span 屏蔽（§4）：一次扫描全池共用；scanner 缺席/空 span = 关闭
        List<int[]> entitySpans = spanScanner == null ? List.of() : spanScanner.scan(normalizedQuestion);
        KeywordPriorityIndex priorityIndex = buildPriorityIndex();

        // ── 分流: 显式点名 / 层级轨 (AND 判定) / 存量轨 (三层全空) ────────────────
        // domain 点名 (2026/10/28 方案, 2026/10/29 收紧): 问题命中任一 domain_tags →
        // 目录只保留命中领域的 skill, 未配领域标签(通用)的 skill 一并出局 — 层级关键词
        // 命中也不例外 (实证: 「部门例会 三部遗留问题」不应带出无领域标签的层级轨 skill)。
        // requestedDomains 为空时 domainActive=false, 全部既有行为零变化。
        Set<String> requestedDomains = matchedTags(normalizedQuestion, metadata, SkillRoutingMetadata::domainTags);
        boolean domainActive = !requestedDomains.isEmpty();
        List<Candidate> explicitPool = new ArrayList<>();
        List<Candidate> levelPool = new ArrayList<>();
        List<Candidate> restPool = new ArrayList<>();
        // F1 池级让位（拍板①方案A）: 开关开启时层级轨先全量收集, 存在真命中候选则
        // 剔除纯保底注入候选后再入池; 开关关闭 = 逐个直入 levelPool（现状行为）。
        List<Candidate> levelQualified = new ArrayList<>();
        for (SkillRoutingMetadata entry : metadata) {
            if (!entry.active() || (nameFilter != null && !nameFilter.test(entry.skillName()))) {
                continue;
            }
            if (contains(normalizedQuestion, entry.skillName())) {
                explicitPool.add(new Candidate(entry, true, 0, List.of(), List.of(), List.of(), false));
                continue;
            }
            List<String> l1Terms = matchedTermsIn(normalizedQuestion, entry.level1Keywords(), entitySpans);
            List<String> l2Terms = matchedTermsIn(normalizedQuestion, entry.level2Keywords(), entitySpans);
            List<String> l3Terms = matchedTermsIn(normalizedQuestion, entry.level3Keywords(), entitySpans);
            // F1: 注入前的真实命中空判（injectFallbackHits 会原地改写 l2/l3 列表）。
            // 纯保底候选（拍板①方案A口径）= 配置了下层词且 L2/L3 全部零真命中（入池全靠保留字注入）。
            boolean l2RealEmpty = l2Terms.isEmpty();
            boolean l3RealEmpty = l3Terms.isEmpty();
            boolean hasLowerConfig = !entry.level2Keywords().isEmpty() || !entry.level3Keywords().isEmpty();
            boolean fallbackDependent = hasLowerConfig
                    && (entry.level2Keywords().isEmpty() || l2RealEmpty)
                    && (entry.level3Keywords().isEmpty() || l3RealEmpty);
            injectFallbackHits(entry, l1Terms, l2Terms, l3Terms);
            boolean hasLevelConfig = !entry.level1Keywords().isEmpty() || !entry.level2Keywords().isEmpty()
                    || !entry.level3Keywords().isEmpty();
            if (hasLevelConfig) {
                // AND 语义 (2026/10/22 四次定稿): 每个配置了的层都必须有词条命中问题,
                // 任一配置层未命中 → 本轮完全出局 (显式点名已在上方豁免; 未配置层不设要求)。
                // domain 点名收紧: 命中领域时层级 skill 还须自身配了命中领域标签。
                if ((entry.level1Keywords().isEmpty() || !l1Terms.isEmpty())
                        && (entry.level2Keywords().isEmpty() || !l2Terms.isEmpty())
                        && (entry.level3Keywords().isEmpty() || !l3Terms.isEmpty())
                        && (!domainActive || hasAnyDomain(entry.domainTags(), requestedDomains))) {
                    levelQualified.add(new Candidate(entry, false,
                            matchedTerms(normalizedQuestion, entry.keywords(), entitySpans),
                            l1Terms, l2Terms, l3Terms, fallbackDependent));
                }
                continue;
            }
            restPool.add(new Candidate(entry, false,
                    matchedTerms(normalizedQuestion, entry.keywords(), entitySpans),
                    l1Terms, l2Terms, l3Terms, false));
        }
        // F1 池级让位: 有真命中候选在场时纯保底注入候选出局 (docs/202612 卡口误路由方案 F1 方案A)。
        boolean fallbackYield = fallbackYieldEnabled && levelQualified.stream().anyMatch(c -> !c.fallbackDependent());
        for (Candidate c : levelQualified) {
            if (fallbackYield && c.fallbackDependent()) {
                log.info("SkillCandidateSelector: fallback-injected candidate {} yields to real-hit candidates",
                        c.entry().skillName());
                continue;
            }
            levelPool.add(c);
        }
        if (explicitPool.isEmpty() && levelPool.isEmpty() && restPool.isEmpty()) {
            return new SkillCandidateSelection(List.of(), false, false, false);
        }

        // ── 双轨合并打分: 层级轨 depth 1-3 排存量轨 depth 0 前, 单一比较器排序 ─────
        List<ScoredSkill> scored = new ArrayList<>();
        for (Candidate c : explicitPool) {
            scored.add(new ScoredSkill(c.entry().skillName(), true, 4, 0, false,
                    matchedTermsOf(normalizedQuestion, c.entry(), entitySpans), false, false));
        }
        for (Candidate c : levelPool) {
            int depth = c.l3Terms().isEmpty() ? c.l2Terms().isEmpty() ? 1 : 2 : 3;
            scored.add(new ScoredSkill(c.entry().skillName(), false, depth,
                    bestGlobalRank(priorityIndex, depth, c), partiallyMatched(c),
                    matchedTermsOf(normalizedQuestion, c.entry(), entitySpans), true, false));
        }
        for (Candidate c : restPool) {
            // domain 命中即入围 (2026/10/28 方案 §3.4, 拍板⑥): 领域点名 = 归属声明, 免叶层
            // keyword 要求 (现网叶层词是窄词如告警/遗留, 不含领域词「例会」, 不豁免则第 2 层落空)。
            // 2026/10/29 收紧: 命中领域时只保留配了命中领域标签的 skill — 其他领域标签与
            // 未配领域标签(通用)的 skill 均出局 (取代原「保留通用」的互斥域过滤语义)。
            // requestedDomains 空 → domainHit 恒 false, 原规则零变化。
            boolean domainHit = domainActive && hasAnyDomain(c.entry().domainTags(), requestedDomains);
            if (domainActive && !domainHit) {
                continue;
            }
            if (c.keywordHits() == 0 && !domainHit) {
                continue;
            }
            int domainScore = requestedDomains.isEmpty() || !hasDomainTags(c.entry().domainTags())
                    ? 0 : DOMAIN_MATCH_SCORE;
            int keywordScore = Math.min(KEYWORD_SCORE_CAP, KEYWORD_SCORE_PER_HIT * c.keywordHits());
            scored.add(new ScoredSkill(c.entry().skillName(), false, 0,
                    -(domainScore + keywordScore), false,
                    matchedTermsOf(normalizedQuestion, c.entry(), entitySpans), false, domainHit));
        }
        scored.sort(Comparator.comparing(ScoredSkill::explicit).reversed()
                .thenComparing(Comparator.comparing(ScoredSkill::domainHit).reversed())
                .thenComparing(Comparator.comparingInt(ScoredSkill::depth).reversed())
                .thenComparing(Comparator.comparingInt(ScoredSkill::globalRank))
                .thenComparing(ScoredSkill::name));
        // per-skill 真命中词 + 最早提及位置 (多 skill 直接执行方案 §5①/§4.2): 层级轨候选专属
        Map<String, List<String>> termsByName = new HashMap<>();
        Map<String, Integer> mentionPosByName = new HashMap<>();
        for (Candidate c : levelPool) {
            List<String> terms = matchedTermsOf(normalizedQuestion, c.entry(), entitySpans);
            termsByName.put(c.entry().skillName(), terms);
            mentionPosByName.put(c.entry().skillName(),
                    earliestMentionPos(normalizedQuestion, terms, entitySpans));
        }
        return finish(scored, question, explicitPool.size() + levelPool.size() + restPool.size(),
                scored.size(), termsByName, mentionPosByName, entitySpans);
    }

    private SkillCandidateSelection finish(List<ScoredSkill> scored, String question,
                                           int prePoolSize, int postPoolSize,
                                           Map<String, List<String>> termsByName,
                                           Map<String, Integer> mentionPosByName,
                                           List<int[]> entitySpans) {
        // 两档截断看榜首: 排第一的候选命中链完整 (或显式点名) → 问题精确, 截到 maxVisibleSkills;
        // 榜首有配置了却未命中的层 (如只说了深层词) → 问题宽泛 (可信度低), 放宽到 fallbackVisibleSkills。
        boolean hadFallback = scored.isEmpty() || scored.get(0).partial();
        int limit = hadFallback ? fallbackVisibleSkills : maxVisibleSkills;
        List<String> selected = scored.stream().limit(limit).map(ScoredSkill::name).toList();
        List<String> topMatched = scored.isEmpty() ? List.of() : scored.get(0).matchedTerms();
        boolean topFromLevelTrack = !scored.isEmpty() && scored.get(0).levelTrack();
        log.info("SkillCandidateSelector: question='{}', pool={}, narrowedOut={}, fallback={}, limit={}, "
                        + "topFromLevelTrack={}, selected={}",
                abbreviate(question), prePoolSize, prePoolSize - postPoolSize, hadFallback, limit,
                topFromLevelTrack, selected);
        // ── 多 skill 直接执行扩展字段 (docs/202611/多skill命中全部直接执行方案.md §5①) ──
        List<SkillCandidateSelection.LevelTrackHit> levelTrackHits = new ArrayList<>();
        boolean priorityDecisive = false;
        boolean onlyLevelTrack = true;
        Map<Integer, Integer> depthGroupMinRank = new HashMap<>();
        Map<Integer, Integer> depthGroupSize = new HashMap<>();
        // G4 并列计数不含 phantom 子串候选 (1A-10 FP-04 实证): 「缺陷」mention 全部
        // 落在「缺陷密度」mention 内部时, 该候选非独立命中 —— 与 ShapeExtractor
        // 指标吸收同口径; 否则 depth 组虚胖会误触发 priorityDecisive 阻断 planMulti。
        Set<String> phantom = phantomSubsumedSkills(question, termsByName, entitySpans);
        for (ScoredSkill s : scored) {
            if (!s.levelTrack()) {
                onlyLevelTrack = false;
                continue;
            }
            levelTrackHits.add(new SkillCandidateSelection.LevelTrackHit(s.name(), s.depth(), s.partial(),
                    termsByName.getOrDefault(s.name(), List.of()),
                    mentionPosByName.getOrDefault(s.name(), Integer.MAX_VALUE)));
            if (phantom.contains(s.name())) {
                continue;
            }
            depthGroupSize.merge(s.depth(), 1, Integer::sum);
            depthGroupMinRank.merge(s.depth(), s.globalRank(), Math::min);
        }
        // G4 (拍板⑥): 同深度并列 ≥2 且该深度存在配置了 sort_order 的命中词 = 优先级真正在分胜负
        for (Map.Entry<Integer, Integer> e : depthGroupSize.entrySet()) {
            if (e.getValue() >= 2 && depthGroupMinRank.get(e.getKey()) != Integer.MAX_VALUE) {
                priorityDecisive = true;
                break;
            }
        }
        return new SkillCandidateSelection(selected, !selected.isEmpty() && scored.get(0).explicit(),
                true, scored.size() > limit, topMatched, topFromLevelTrack,
                levelTrackHits, priorityDecisive, onlyLevelTrack);
    }

    /** skill 全部真命中词在问题文本中的最早出现位置 (§4.2 问题提及序): 取各词首个 span 外
     *  命中的起始位; 无真命中 (全靠保底注入) = Integer.MAX_VALUE 排最后。 */
    private static int earliestMentionPos(String question, List<String> terms, List<int[]> entitySpans) {
        int best = Integer.MAX_VALUE;
        for (String term : terms) {
            for (int[] pos : SkillTermMatcher.matchPositions(question, term)) {
                if (!DimensionSpanScanner.inSpans(pos[0], pos[1], entitySpans) && pos[0] < best) {
                    best = pos[0];
                }
            }
        }
        return best;
    }

    /** 命中词 mention（term + normalized 坐标）。 */
    private record TermMention(String term, int start, int end) {
    }

    /**
     * phantom 子串候选集 (1A-10 FP-04 G4 实证): 候选的全部真命中 mention 都落在更长
     * 兄弟候选命中词 mention 内部时（「缺陷」⊂「缺陷密度」），该候选不构成独立命中。
     * 保底注入候选（无真命中 mention）不判 phantom。
     */
    private static Set<String> phantomSubsumedSkills(String question,
                                                     Map<String, List<String>> termsByName,
                                                     List<int[]> entitySpans) {
        Map<String, List<TermMention>> mentions = new HashMap<>();
        for (Map.Entry<String, List<String>> e : termsByName.entrySet()) {
            List<TermMention> ms = new ArrayList<>();
            for (String term : e.getValue()) {
                for (int[] pos : SkillTermMatcher.matchPositions(question, term)) {
                    if (!DimensionSpanScanner.inSpans(pos[0], pos[1], entitySpans)) {
                        ms.add(new TermMention(term, pos[0], pos[1]));
                    }
                }
            }
            mentions.put(e.getKey(), ms);
        }
        Set<String> out = new HashSet<>();
        for (Map.Entry<String, List<TermMention>> e : mentions.entrySet()) {
            List<TermMention> ms = e.getValue();
            if (ms.isEmpty()) {
                continue;
            }
            boolean allSubsumed = true;
            for (TermMention m : ms) {
                if (!subsumedByLongerSibling(m, mentions, e.getKey())) {
                    allSubsumed = false;
                    break;
                }
            }
            if (allSubsumed) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    private static boolean subsumedByLongerSibling(TermMention m,
                                                   Map<String, List<TermMention>> mentions,
                                                   String self) {
        for (Map.Entry<String, List<TermMention>> o : mentions.entrySet()) {
            if (o.getKey().equals(self)) {
                continue;
            }
            for (TermMention om : o.getValue()) {
                if (om.term().length() > m.term().length() && om.term().contains(m.term())
                        && om.start() <= m.start() && m.end() <= om.end()) {
                    return true;
                }
            }
        }
        return false;
    }

    // ── 全局关键词优先级 (拍板⑧; F2 组作用域见 docs/202612 卡口误路由方案) ─────────

    /**
     * 优先级索引（F2, 2026/12/04）：fallbackYieldEnabled 时按 L1 分组作用域化——
     * 位次 key = 组|层|词, 候选组归属 = 其配置 L1 词命中行表 L1 格拆词后的组集合;
     * 组串来自行表 L1 格原文（skill 元数据 L1 串与组串不相等, 只能按词 join）。
     * 关闭时沿用全局 key = 层|词 的拍板⑧行为。
     */
    private record KeywordPriorityIndex(Map<String, Integer> rankByKey,
                                        Map<String, Set<String>> groupsByWord,
                                        boolean groupScoped) {
    }

    private KeywordPriorityIndex buildPriorityIndex() {
        if (fallbackYieldEnabled && lineSupplier != null) {
            return buildGroupScopedIndex();
        }
        Map<String, Integer> index = new HashMap<>();
        List<SkillKeywordPriority> rows = prioritySupplier == null ? List.of() : prioritySupplier.get();
        if (rows == null) {
            return new KeywordPriorityIndex(index, Map.of(), false);
        }
        for (SkillKeywordPriority row : rows) {
            if (row == null || !row.valid()) {
                continue;
            }
            String key = row.level() + "|" + normalize(row.keyword());
            index.merge(key, row.sortOrder() == null ? Integer.MAX_VALUE : row.sortOrder(), Math::min);
        }
        return new KeywordPriorityIndex(index, Map.of(), false);
    }

    /** 组作用域索引（F2）：位次 = 组内行序（同 expand 口径, 按行序重推不读存储列）；L1 词只登记组归属不进位次。 */
    private KeywordPriorityIndex buildGroupScopedIndex() {
        Map<String, Integer> rankByKey = new HashMap<>();
        Map<String, Set<String>> groupsByWord = new HashMap<>();
        List<SkillKeywordPriorityLine> lines = lineSupplier.get();
        if (lines == null) {
            return new KeywordPriorityIndex(rankByKey, groupsByWord, true);
        }
        Map<String, Integer> nextOrderByGroup = new LinkedHashMap<>();
        for (SkillKeywordPriorityLine line : lines) {
            if (line == null) {
                continue;
            }
            String group = normalize(line.level1Keywords());
            int r = nextOrderByGroup.getOrDefault(group, 0);
            nextOrderByGroup.put(group, r + 1);
            for (String word : SkillKeywordPriorityRepository.splitWords(line.level2Keywords())) {
                rankByKey.merge(group + "|2|" + normalize(word), r, Math::min);
            }
            for (String word : SkillKeywordPriorityRepository.splitWords(line.level3Keywords())) {
                rankByKey.merge(group + "|3|" + normalize(word), r, Math::min);
            }
            for (String word : SkillKeywordPriorityRepository.splitWords(line.level1Keywords())) {
                groupsByWord.computeIfAbsent(normalize(word), k -> new LinkedHashSet<>()).add(group);
            }
        }
        return new KeywordPriorityIndex(rankByKey, groupsByWord, true);
    }

    /** skill 在其最深命中层的最优命中词位次（取各命中词位次最小者）。 */
    private static int bestGlobalRank(KeywordPriorityIndex index, int depth, Candidate c) {
        List<String> terms = depth == 3 ? c.l3Terms() : depth == 2 ? c.l2Terms() : c.l1Terms();
        if (index.groupScoped()) {
            // F2: 候选组归属 = 配置 L1 词（全集, 与问题命中无关）命中的组集合; 无组 = 无优先级。
            Set<String> groups = new HashSet<>();
            for (String word : c.entry().level1Keywords()) {
                Set<String> gs = index.groupsByWord().get(normalize(word));
                if (gs != null) {
                    groups.addAll(gs);
                }
            }
            if (groups.isEmpty()) {
                return Integer.MAX_VALUE;
            }
            int best = Integer.MAX_VALUE;
            for (String term : terms) {
                for (String group : groups) {
                    Integer rank = index.rankByKey().get(group + "|" + depth + "|" + normalize(term));
                    if (rank != null && rank < best) {
                        best = rank;
                    }
                }
            }
            return best;
        }
        int best = Integer.MAX_VALUE;
        for (String term : terms) {
            Integer rank = index.rankByKey().get(depth + "|" + normalize(term));
            if (rank != null && rank < best) {
                best = rank;
            }
        }
        return best;
    }

    // ── 词条/标签工具 ───────────────────────────────────────────────────────

    /** 各层真命中词条 (含叶层; 显式点名走空列表)。 */
    private static List<String> matchedTermsOf(String question, SkillRoutingMetadata entry, List<int[]> entitySpans) {
        List<String> matched = new ArrayList<>();
        collectMatched(question, entry.level1Keywords(), matched, entitySpans);
        collectMatched(question, entry.level2Keywords(), matched, entitySpans);
        collectMatched(question, entry.level3Keywords(), matched, entitySpans);
        collectMatched(question, entry.keywords(), matched, entitySpans);
        return matched;
    }

    private static List<String> matchedTermsIn(String question, List<String> terms, List<int[]> entitySpans) {
        List<String> matched = new ArrayList<>();
        collectMatched(question, terms, matched, entitySpans);
        return matched;
    }

    /**
     * 词条命中收集（span 屏蔽语义，docs/202610/检索关键词与维度值冲突治理方案.md §4.1）：
     * 每次 [start,end) 命中判实体 span 交集——存在任一 span 外命中即真命中；
     * 全部命中都落在实体 span 内 = 假主题信号，等同未命中。
     */
    private static void collectMatched(String question, List<String> terms, List<String> into,
                                       List<int[]> entitySpans) {
        if (terms == null) return;
        for (String term : terms) {
            if (isFallbackMarker(term)) {
                continue; // 保留字不参与问题文本匹配（只按注入规则生效）
            }
            if (entitySpans.isEmpty()) {
                if (SkillTermMatcher.matches(question, term)) {
                    into.add(term);
                }
                continue;
            }
            List<int[]> positions = SkillTermMatcher.matchPositions(question, term);
            boolean realHit = false;
            for (int[] pos : positions) {
                if (!DimensionSpanScanner.inSpans(pos[0], pos[1], entitySpans)) {
                    realHit = true;
                    break;
                }
            }
            if (realHit) {
                into.add(term);
            }
        }
    }

    private static boolean isFallbackMarker(String term) {
        return term != null && FALLBACK_MARKER.equals(term.trim());
    }

    /**
     * 分组保底注入（docs/202610/Skill检索分组保底方案.md §4.2）：L2 含保留字且 L1 真命中
     * → 注入 L2 命中；L3 含保留字且 L1+L2 均有命中词（L2 含注入）→ 注入 L3 命中。
     * 注入后收窄/深度/位次/截断全部走既有机制。
     */
    private static void injectFallbackHits(SkillRoutingMetadata entry, List<String> l1Terms,
                                           List<String> l2Terms, List<String> l3Terms) {
        if (l1Terms.isEmpty()) {
            return;
        }
        if (hasFallbackMarker(entry.level2Keywords()) && !l2Terms.contains(FALLBACK_MARKER)) {
            l2Terms.add(FALLBACK_MARKER);
        }
        if (!l2Terms.isEmpty() && hasFallbackMarker(entry.level3Keywords())
                && !l3Terms.contains(FALLBACK_MARKER)) {
            l3Terms.add(FALLBACK_MARKER);
        }
    }

    private static boolean hasFallbackMarker(List<String> terms) {
        if (terms == null) return false;
        return terms.stream().anyMatch(SkillCandidateSelector::isFallbackMarker);
    }

    private static int matchedTerms(String question, List<String> terms, List<int[]> entitySpans) {
        if (terms == null) return 0;
        int count = 0;
        for (String term : terms) {
            List<String> single = new ArrayList<>(1);
            collectMatched(question, List.of(term), single, entitySpans);
            if (!single.isEmpty()) {
                count++;
            }
        }
        return count;
    }

    /** 配置了叶层 keywords 却零命中 → 命中链不完整 (层级命中已由 AND 在入池前强制)。 */
    private static boolean partiallyMatched(Candidate c) {
        SkillRoutingMetadata e = c.entry();
        return !e.keywords().isEmpty() && c.keywordHits() == 0;
    }

    private static boolean hasDomainTags(List<String> tags) {
        return tags != null && tags.stream().anyMatch(tag -> tag != null && !tag.trim().isEmpty());
    }

    private static boolean hasAnyDomain(List<String> tags, Set<String> domains) {
        return tags != null && tags.stream().filter(java.util.Objects::nonNull)
                .map(SkillCandidateSelector::normalize).anyMatch(domains::contains);
    }

    private static boolean contains(String question, String value) {
        return SkillTermMatcher.containsName(question, value);
    }

    private static String normalize(String value) {
        return SkillTermMatcher.normalize(value);
    }

    private static String abbreviate(String value) {
        if (value == null) return "";
        String oneLine = value.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 80 ? oneLine : oneLine.substring(0, 80) + "...";
    }

    private static Set<String> matchedTags(String question, List<SkillRoutingMetadata> metadata,
                                           java.util.function.Function<SkillRoutingMetadata, List<String>> tags) {
        return metadata.stream().flatMap(entry -> tags.apply(entry).stream()).filter(java.util.Objects::nonNull)
                .map(SkillCandidateSelector::normalize).filter(tag -> !tag.isEmpty() && question.contains(tag))
                .collect(Collectors.toSet());
    }

    /**
     * 排序视图: 阶段一用 (explicit, domainHit, depth, globalRank, name); 阶段二把 domain+叶层分
     * 取负塞进 globalRank 复用同一比较器 (分数大者前 = 取负后小者前)。
     * domainHit 仅存量轨候选且 requestedDomains 非空且自身 domain 命中时为 true (§3.3)。
     */
    private record ScoredSkill(String name, boolean explicit, int depth, int globalRank,
                               boolean partial, List<String> matchedTerms, boolean levelTrack,
                               boolean domainHit) {}

    private record Candidate(SkillRoutingMetadata entry, boolean explicit, int keywordHits,
                             List<String> l1Terms, List<String> l2Terms, List<String> l3Terms,
                             boolean fallbackDependent) {}
}
