package com.agentscopea2a.v2.router;

import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.skills.DimensionSpanScanner;
import com.agentscopea2a.v2.skills.DirectSkillExecutor.DirectExecutionPlan;
import com.agentscopea2a.v2.skills.SkillCandidateSelection;
import com.agentscopea2a.v2.skills.SkillTermMatcher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Request Shape 提取器（Doc 2 §33 1A-1；五视角，只读消费 IN-1~IN-6，零 LLM 依赖）。
 *
 * <p>信号源与仲裁输入：指标 = 层级关键词命中（selection 快照，拍板②a/④：保底注入词
 * firstMentionPos=MAX_VALUE 过滤）；维度 = 当轮 Explicit Extraction（PL-4 主源）+
 * 指代通道（仅 anaphoraPresent 时查询 DimensionState，PL-5 只填值不改形）；
 * 整合 = S-9 词表命中（span 吞并，优先于指代解析）。
 *
 * <p>span 屏蔽基建复用既有 entity/time span 机制（拍板⑤，同一坐标体系），
 * 不另起第二套剥离实现。
 */
public class ShapeExtractor {

    /** 并列连接词（normalized 文本；以及优先于单字匹配）。 */
    static final String[] CONJUNCTIONS = {"以及", "和", "与"};

    private final DimensionSpanScanner spanScanner;
    private final S9Lexicon s9Lexicon;
    private final Supplier<List<DimensionKeyConfig>> dimensionKeySupplier;
    private final S9SpanScanner s9Scanner = new S9SpanScanner();
    /** 残余门变体消纳开关（残余门变体消纳方案.md 方案A，默认 OFF 行为不变）。 */
    private final boolean variantSpanConsumeEnabled;
    /** 残留门通用排除词（管理页第四 Tab 配置；null = 无，空列表 = 行为不变）。 */
    private final Supplier<List<String>> genericStripTermsSupplier;

    public ShapeExtractor(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon) {
        this(spanScanner, s9Lexicon, null, false, null);
    }

    public ShapeExtractor(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                          Supplier<List<DimensionKeyConfig>> dimensionKeySupplier) {
        this(spanScanner, s9Lexicon, dimensionKeySupplier, false, null);
    }

    public ShapeExtractor(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                          Supplier<List<DimensionKeyConfig>> dimensionKeySupplier,
                          boolean variantSpanConsumeEnabled) {
        this(spanScanner, s9Lexicon, dimensionKeySupplier, variantSpanConsumeEnabled, null);
    }

    public ShapeExtractor(DimensionSpanScanner spanScanner, S9Lexicon s9Lexicon,
                          Supplier<List<DimensionKeyConfig>> dimensionKeySupplier,
                          boolean variantSpanConsumeEnabled,
                          Supplier<List<String>> genericStripTermsSupplier) {
        this.spanScanner = spanScanner;
        this.s9Lexicon = s9Lexicon;
        this.dimensionKeySupplier = dimensionKeySupplier;
        this.variantSpanConsumeEnabled = variantSpanConsumeEnabled;
        this.genericStripTermsSupplier = genericStripTermsSupplier;
    }

    /**
     * 提取输入（Router 两段式 B 点主输入；A 点预检场景 plans/selection 可空）。
     *
     * @param normalizedQuestion normalized 问题文本（IN-1）
     * @param selection          planAll 只读 selection 快照（拍板②a）；可为 null
     * @param plans              Direct Plan 集合（IN-5）；可为空列表
     * @param stateDimension     DimensionState 指代通道（IN-3）；PL-4 约束——仅当
     *                           请求文本检出指代信号时才会被调用
     */
    public record ShapeInput(String normalizedQuestion,
                             SkillCandidateSelection selection,
                             List<DirectExecutionPlan> plans,
                             Supplier<Optional<DimensionState.PeerDimension>> stateDimension) {

        public ShapeInput {
            plans = plans == null ? List.of() : List.copyOf(plans);
        }
    }

    public RequestShape extract(ShapeInput input) {
        String question = input.normalizedQuestion() == null ? "" : input.normalizedQuestion();
        List<DirectExecutionPlan> plans = input.plans();

        // ---- span 基建（实体/时间 + S-9 吞并；同一 normalized 坐标系） ----
        List<int[]> entityTimeSpans = spanScanner.scan(question);
        S9SpanScanner.ScanResult s9 = s9Scanner.scan(question, s9Lexicon.words());
        List<int[]> shielded = S9SpanScanner.merge(
                concat(entityTimeSpans, s9.spans()));

        // ---- 视角 1+3：指标信号（层级关键词，拍板④保底过滤） ----
        List<MetricSignal> metrics = extractMetrics(input.selection());
        metrics = shieldSubsumedMentions(question, metrics);
        Set<String> selectionTerms = selectionTerms(input.selection());
        MetricShape metricShape = judgeMetricShape(metrics, plans);

        // ---- 指代信号（S-9 吞并优先，span 内指代词不算） ----
        List<int[]> anaphoraSpans = AnaphoraDetector.detect(question, shielded);
        boolean anaphoraPresent = !anaphoraSpans.isEmpty();

        // ---- 视角 2：维度信号（EXTRACTION 主源 + STATE 指代通道） ----
        List<DimensionSignal> dimensionSignals = new ArrayList<>(extractExtractionDims(plans));
        if (anaphoraPresent && input.stateDimension() != null) {
            Optional<DimensionState.PeerDimension> peer = input.stateDimension().get();
            if (peer != null && peer.isPresent()) {
                dimensionSignals.add(toStateSignal(peer.get()));
            }
        }

        // ---- 整合信号（S-9 词表归类；轴/值抽取期为空，注入期填） ----
        List<IntegrationSignal> integrations = new ArrayList<>();
        Set<String> seenWords = new LinkedHashSet<>();
        for (S9SpanScanner.S9Hit hit : s9.hits()) {
            if (seenWords.add(hit.term())) {
                integrations.add(new IntegrationSignal(hit.term(), hit.shapeType(), null, null));
            }
        }
        RequestObjectives objectives = new RequestObjectives(metrics, integrations);

        // ---- 同 skill 双分支门（PA-32，R1 fail-fast） ----
        String conflictReason = detectCompoundBranchConflict(question, shielded, s9.spans(),
                selectionTerms);
        boolean compoundConflict = conflictReason != null;

        // ---- 未消纳残余门（拍板 B，PA-33） ----
        // 部门简称正则轨（杭州三部→杭州开发三部）的值归一成标准名后按值剥离覆盖不到
        // 原文简称；提取轨确实消费了部门轴时，把同一正则的命中段计入已消纳
        List<int[]> residualConsumed = deptNameConsumed(plans)
                ? concat(shielded, DimensionStateManager.explicitDeptSpans(question))
                : shielded;
        // 变体消纳（残余门变体消纳方案.md 方案A，开关默认 OFF）：提取消费了哪些键，
        // 就把对应键的变体原文命中段计入已消纳（裸应用码段/出场键词表词段）
        if (variantSpanConsumeEnabled) {
            residualConsumed = concat(residualConsumed, variantConsumeSpans(question, plans));
        }
        Optional<String> residual = ResidualChecker.check(question, residualConsumed,
                residualStripTerms(selectionTerms, plans));

        // ---- 视角 4：关系形态 A–E（PL-6 四路 max()；空来源 ≠ 简单票） ----
        RelationshipShape relationship = judgeRelationship(dimensionSignals, compoundConflict);

        return new RequestShape(question, objectives, metricShape, relationship,
                dimensionSignals, anaphoraPresent, compoundConflict, conflictReason,
                residual.isPresent(), residual.orElse(null),
                AnaphoraDetector.targetAxis(question, anaphoraSpans));
    }

    // ---------------------------------------------------------------- metrics

    /** 指标信号 = 层级轨命中词；firstMentionPos=MAX_VALUE 的保底注入 hit 整体过滤（拍板④）。 */
    private List<MetricSignal> extractMetrics(SkillCandidateSelection selection) {
        if (selection == null) {
            return List.of();
        }
        List<MetricSignal> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (SkillCandidateSelection.LevelTrackHit hit : selection.levelTrackHits()) {
            if (hit.firstMentionPos() == Integer.MAX_VALUE) {
                continue;
            }
            for (String term : hit.matchedTerms()) {
                if (term != null && !term.isEmpty() && seen.add(term)) {
                    out.add(new MetricSignal(term, hit.skillName(), hit.firstMentionPos()));
                }
            }
        }
        return out;
    }

    /**
     * 跨 skill 子串 mention 吸收（1A-10 FP-01 冒烟发现）：skill A 的命中词 T（如「缺陷」）
     * 在问句中的每次出现都落在更长命中词 T'（如「缺陷密度」）的 mention 内部时，T 不是
     * 独立指标，吸收掉；否则（「缺陷和缺陷密度」并列提法）保留。
     */
    private List<MetricSignal> shieldSubsumedMentions(String question, List<MetricSignal> metrics) {
        if (metrics.size() < 2 || question.isEmpty()) {
            return metrics;
        }
        List<MetricSignal> out = new ArrayList<>();
        for (MetricSignal m : metrics) {
            if (!subsumedByLongerMention(question, m.term(), metrics)) {
                out.add(m);
            }
        }
        return out;
    }

    private boolean subsumedByLongerMention(String question, String term, List<MetricSignal> metrics) {
        List<Integer> mentions = allMentions(question, term);
        if (mentions.isEmpty()) {
            return false;
        }
        for (MetricSignal other : metrics) {
            if (other.term().length() <= term.length() || !other.term().contains(term)) {
                continue;
            }
            List<Integer> outer = allMentions(question, other.term());
            boolean allInside = true;
            for (int p : mentions) {
                boolean inside = false;
                for (int q : outer) {
                    if (q <= p && p + term.length() <= q + other.term().length()) {
                        inside = true;
                        break;
                    }
                }
                if (!inside) {
                    allInside = false;
                    break;
                }
            }
            if (allInside) {
                return true;
            }
        }
        return false;
    }

    private List<Integer> allMentions(String question, String term) {
        List<Integer> out = new ArrayList<>();
        for (int p = question.indexOf(term); p >= 0; p = question.indexOf(term, p + 1)) {
            out.add(p);
        }
        return out;
    }

    /** selection 命中词全集（segment 判定/残余剥离共用）。 */
    private Set<String> selectionTerms(SkillCandidateSelection selection) {
        if (selection == null) {
            return Set.of();
        }
        Set<String> terms = new LinkedHashSet<>(selection.matchedKeywords());
        for (SkillCandidateSelection.LevelTrackHit hit : selection.levelTrackHits()) {
            terms.addAll(hit.matchedTerms());
        }
        return terms;
    }

    /**
     * M-4 判定：0 → UNCERTAIN；1 → SINGLE；多指标跨 skill → DIFF_SKILL；
     * 同 skill 多指标以 Plan 条目承载为准（extraction.metrics 同源数据）。
     */
    private MetricShape judgeMetricShape(List<MetricSignal> metrics, List<DirectExecutionPlan> plans) {
        if (metrics.isEmpty()) {
            return MetricShape.UNCERTAIN_METRIC_SIGNAL;
        }
        if (metrics.size() == 1) {
            return MetricShape.SINGLE_METRIC;
        }
        Set<String> skills = new HashSet<>();
        for (MetricSignal m : metrics) {
            skills.add(m.skillName());
        }
        if (skills.size() > 1) {
            return MetricShape.MULTI_METRIC_DIFF_SKILL;
        }
        Set<String> carried = new HashSet<>();
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() != null && plan.extraction().metrics() != null) {
                carried.addAll(plan.extraction().metrics());
            }
        }
        boolean allCarried = true;
        for (MetricSignal m : metrics) {
            if (!carried.contains(m.term())) {
                allCarried = false;
                break;
            }
        }
        return allCarried ? MetricShape.MULTI_METRIC_COMPLETE : MetricShape.MULTI_METRIC_PARTIAL;
    }

    // ------------------------------------------------------------- dimensions

    /** 当轮 Explicit Extraction（PL-4 主源）：类型化字段 + 动态键；时间键不计轴。 */
    private List<DimensionSignal> extractExtractionDims(List<DirectExecutionPlan> plans) {
        Map<String, Set<String>> byKey = new LinkedHashMap<>();
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() == null) {
                continue;
            }
            var ex = plan.extraction();
            addAxisValues(byKey, "deptName", ex.deptName());
            addAxisValues(byKey, "groupName", ex.groupName());
            addAxisValues(byKey, "appName", ex.appName());
            addAxisValues(byKey, "productLine", ex.productLine());
            addAxisValues(byKey, "itemNo", ex.itemNo());
            addAxisValues(byKey, "subItemNo", ex.subItemNo());
            addAxisValues(byKey, "projectNo", ex.projectNo());
            // 人员三行属性（perName/perNo/perRole）同属一个「人」轴
            addAxisValues(byKey, "person", ex.perName());
            addAxisValues(byKey, "person", ex.perNo());
            addAxisValues(byKey, "person", ex.perRole());
            for (Map.Entry<String, List<String>> e : ex.extraDimensions().entrySet()) {
                addAxisValues(byKey, e.getKey(), e.getValue());
            }
        }
        List<DimensionSignal> out = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : byKey.entrySet()) {
            out.add(new DimensionSignal(e.getKey(), new ArrayList<>(e.getValue()),
                    ShapeSource.EXTRACTION, false));
        }
        return out;
    }

    /** STATE 通道（PL-4/PL-5）：仅指代填值，不改形。 */
    private DimensionSignal toStateSignal(DimensionState.PeerDimension peer) {
        return new DimensionSignal(stateAxisKey(peer), peer.getValues(), ShapeSource.STATE, true);
    }

    private String stateAxisKey(DimensionState.PeerDimension peer) {
        return switch (peer.getType()) {
            case TEAM -> "groupName";
            case APPLICATION -> "appName";
            case PRODUCT_LINE -> "productLine";
            case REQUIREMENT -> "itemNo";
            case SUB_REQUIREMENT -> "subItemNo";
            case PROJECT -> "projectNo";
        };
    }

    private void addAxisValues(Map<String, Set<String>> byKey, String key, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        byKey.computeIfAbsent(key, k -> new LinkedHashSet<>()).addAll(values);
    }

    // ------------------------------------------------- compound branch (PA-32)

    /**
     * 同 skill 双分支门：并列连接（和/与/以及，span 外）切分主体段；触发条件 =
     * ≥2 个含业务信号的段 ∧ 其中既有黏 S-9 的段又有普通段（形态不同 / S-9 辖域钉不定）。
     * 并列但同形态（「缺陷密度和代码量」）与单分支 argmax 不触发。
     *
     * @return 触发原因描述；未触发返回 null
     */
    private String detectCompoundBranchConflict(String question, List<int[]> shielded,
                                                List<int[]> s9Spans, Set<String> selectionTerms) {
        if (s9Spans.isEmpty()) {
            return null;
        }
        List<int[]> boundaries = conjunctionSpansOutside(question, shielded);
        if (boundaries.isEmpty()) {
            return null;
        }
        boolean hasS9Segment = false;
        boolean hasPlainSegment = false;
        int cursor = 0;
        List<Integer> cuts = new ArrayList<>();
        for (int[] b : boundaries) {
            cuts.add(b[0]);
            cuts.add(b[1]);
        }
        List<int[]> segments = new ArrayList<>();
        for (int i = 0; i < cuts.size(); i += 2) {
            if (cuts.get(i) > cursor) {
                segments.add(new int[] {cursor, cuts.get(i)});
            }
            cursor = cuts.get(i + 1);
        }
        segments.add(new int[] {cursor, question.length()});
        for (int[] seg : segments) {
            if (seg[1] - seg[0] <= 0) {
                continue;
            }
            boolean hasS9 = overlaps(seg, s9Spans);
            boolean hasSignal = hasS9 || overlaps(seg, shielded) || hasMetricTerm(seg, question, selectionTerms);
            if (!hasSignal) {
                continue;
            }
            if (hasS9) {
                hasS9Segment = true;
            } else {
                hasPlainSegment = true;
            }
        }
        if (hasS9Segment && hasPlainSegment) {
            return "compound branches with different shapes: S-9 scope pinned to one branch only";
        }
        return null;
    }

    /** 并列连接词 span（位于 shielded spans 外）。 */
    private List<int[]> conjunctionSpansOutside(String question, List<int[]> shielded) {
        List<int[]> out = new ArrayList<>();
        for (String conj : CONJUNCTIONS) {
            int idx = question.indexOf(conj);
            while (idx >= 0) {
                int end = idx + conj.length();
                if (!DimensionSpanScanner.inSpans(idx, end, shielded)) {
                    out.add(new int[] {idx, end});
                }
                idx = question.indexOf(conj, idx + 1);
            }
        }
        return S9SpanScanner.merge(out);
    }

    private boolean overlaps(int[] seg, List<int[]> spans) {
        for (int[] s : spans) {
            if (seg[0] < s[1] && s[0] < seg[1]) {
                return true;
            }
        }
        return false;
    }

    /** 段内是否含层级关键词命中词（selection 快照口径，不重算词袋）。 */
    private boolean hasMetricTerm(int[] seg, String question, Set<String> selectionTerms) {
        if (selectionTerms.isEmpty()) {
            return false;
        }
        for (String term : selectionTerms) {
            int idx = question.indexOf(term);
            while (idx >= 0) {
                if (idx < seg[1] && seg[0] < idx + term.length()) {
                    return true;
                }
                idx = question.indexOf(term, idx + 1);
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- residual

    /**
     * 残余剥离词：命中指标词（selection 全集）+ 当轮抽取的维度值/展开词（含正则轨值如
     * 项目编号、未进 alias 词表的部门值——span 基建覆盖不到的抽取产物，按值剥离兜底）
     * + 出场维度键的词表词（1A-10 FP-07/FP-08 实证，D-11 灰度补规则：键在当轮提取中
     * 出场时，其明文 alias（杭研→杭研维度）与非内置键 label（投产日期→prodDate）属
     * 同一次消费的维度词——doc §8.1 残余门契约「维度词 spans 已消纳」；正则 alias 与
     * 内置键 label 不剥，前者非字面、后者通用词剥离面过大）。
     */
    private List<String> residualStripTerms(Set<String> selectionTerms,
                                            List<DirectExecutionPlan> plans) {
        Set<String> terms = new LinkedHashSet<>(selectionTerms);
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() == null) {
                continue;
            }
            var ex = plan.extraction();
            for (List<String> values : List.of(ex.versionPlan(), ex.vestQuarter(), ex.deptName(),
                    ex.groupName(), ex.appName(), ex.productLine(), ex.itemNo(), ex.subItemNo(),
                    ex.projectNo(), ex.perName(), ex.perNo(), ex.perRole())) {
                for (String v : values) {
                    if (v != null && !v.isEmpty()) {
                        terms.add(SkillTermMatcher.normalize(v));
                    }
                }
            }
            for (Map.Entry<String, List<String>> e : ex.extraDimensions().entrySet()) {
                for (String v : e.getValue()) {
                    if (v != null && !v.isEmpty()) {
                        terms.add(SkillTermMatcher.normalize(v));
                    }
                }
            }
        }
        addDimensionKeyStripTerms(terms, plans);
        addGenericStripTerms(terms);
        return new ArrayList<>(terms);
    }

    /**
     * 残留门通用排除词（管理页配置，2026/12/02）：管理员显式声明的「该词不算残余」，
     * 无条件并入剥离词集（不要求维度键出场）。fail-open：supplier 异常视为空集。
     */
    private void addGenericStripTerms(Set<String> terms) {
        if (genericStripTermsSupplier == null) {
            return;
        }
        List<String> words;
        try {
            words = genericStripTermsSupplier.get();
        } catch (RuntimeException e) {
            return;
        }
        if (words == null) {
            return;
        }
        for (String w : words) {
            if (w == null) continue;
            String t = SkillTermMatcher.normalize(w);
            if (t != null && t.length() >= 2) {
                terms.add(t);
            }
        }
    }

    private static boolean deptNameConsumed(List<DirectExecutionPlan> plans) {
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() != null && plan.extraction().deptName() != null
                    && !plan.extraction().deptName().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** 出场维度键（extraDimensions 键 + 有值类型化键）的词表词剥离。 */
    private void addDimensionKeyStripTerms(Set<String> terms, List<DirectExecutionPlan> plans) {
        terms.addAll(dimensionKeyVocabTerms(plans));
    }

    /** 出场维度键的词表词集（D-11 同源：非内置键 label + 明文 synonym alias）。 */
    private Set<String> dimensionKeyVocabTerms(List<DirectExecutionPlan> plans) {
        Set<String> terms = new LinkedHashSet<>();
        if (dimensionKeySupplier == null) {
            return terms;
        }
        Set<String> firedKeys = firedExtractionKeys(plans);
        if (firedKeys.isEmpty()) {
            return terms;
        }
        try {
            for (DimensionKeyConfig cfg : dimensionKeySupplier.get()) {
                if (cfg == null || !firedKeys.contains(cfg.key())) {
                    continue;
                }
                if (!cfg.builtin()) {
                    String label = SkillTermMatcher.normalize(cfg.label());
                    if (label != null && label.length() >= 2) {
                        terms.add(label);
                    }
                }
                for (DimensionKeyConfig.AliasMapping a : cfg.aliases()) {
                    if (a == null || !a.isSynonym()) {
                        continue;
                    }
                    String w = SkillTermMatcher.normalize(a.alias());
                    if (w != null && w.length() >= 2) {
                        terms.add(w);
                    }
                }
            }
        } catch (RuntimeException e) {
            // fail-open：词表读失败不剥（残余门照常跑，慢不错）
        }
        return terms;
    }

    /** 当轮提取消费的维度键全集（extraDimensions 键 + 有值类型化内置键）。 */
    private static Set<String> firedExtractionKeys(List<DirectExecutionPlan> plans) {
        Set<String> firedKeys = new LinkedHashSet<>();
        for (DirectExecutionPlan plan : plans) {
            if (plan.extraction() == null) {
                continue;
            }
            var ex = plan.extraction();
            firedKeys.addAll(ex.extraDimensions().keySet());
            markTypedKey(firedKeys, "versionPlan", ex.versionPlan());
            markTypedKey(firedKeys, "vestQuarter", ex.vestQuarter());
            markTypedKey(firedKeys, "deptName", ex.deptName());
            markTypedKey(firedKeys, "groupName", ex.groupName());
            markTypedKey(firedKeys, "appName", ex.appName());
            markTypedKey(firedKeys, "productLine", ex.productLine());
            markTypedKey(firedKeys, "itemNo", ex.itemNo());
            markTypedKey(firedKeys, "subItemNo", ex.subItemNo());
            markTypedKey(firedKeys, "projectNo", ex.projectNo());
            markTypedKey(firedKeys, "perName", ex.perName());
            markTypedKey(firedKeys, "perNo", ex.perNo());
            markTypedKey(firedKeys, "perRole", ex.perRole());
        }
        return firedKeys;
    }

    /**
     * 变体消纳 span 集（残余门变体消纳方案.md 方案A）：
     * appName 消费 → 裸应用码段（FMBM→F-FMBM 形态差）；出场键词表词 → 原文命中段
     * （杭研→杭研维度等 alias 形态差）。键未消费的键不出 span —— 真残余不受影响。
     */
    private List<int[]> variantConsumeSpans(String question, List<DirectExecutionPlan> plans) {
        List<int[]> spans = new ArrayList<>();
        if (question == null || question.isEmpty() || plans.isEmpty()) {
            return spans;
        }
        Set<String> firedKeys = firedExtractionKeys(plans);
        if (firedKeys.contains("appName")) {
            spans.addAll(DimensionStateManager.bareAppSpans(question));
        }
        spans.addAll(termHitSpans(question, dimensionKeyVocabTerms(plans)));
        return spans;
    }

    /** 词表词在原文的全部命中段（normalized 坐标，与 ResidualChecker strip 同坐标系）。 */
    private static List<int[]> termHitSpans(String question, java.util.Collection<String> terms) {
        List<int[]> out = new ArrayList<>();
        if (question == null || question.isEmpty()) {
            return out;
        }
        for (String t : terms) {
            if (t == null || t.isEmpty()) {
                continue;
            }
            int idx = question.indexOf(t);
            while (idx >= 0) {
                out.add(new int[] {idx, idx + t.length()});
                idx = question.indexOf(t, idx + 1);
            }
        }
        return out;
    }

    private static void markTypedKey(Set<String> firedKeys, String key, List<String> values) {
        if (values != null && !values.isEmpty()) {
            firedKeys.add(key);
        }
    }

    // ------------------------------------------------------------ relationship

    /**
     * §7.1 形态判定：双分支冲突 → UNCERTAIN（PL-6 max() 最高复杂度）；
     * 多下钻目标 → E；下钻 → D；有值轴 0 个 → UNCERTAIN（PL-6：空来源≠简单票）；
     * 1 个 → A；跨层级族 ≥2 → B；同族多个 → C。指代信号不计复杂度（PL-5）。
     */
    private RelationshipShape judgeRelationship(List<DimensionSignal> dimensionSignals,
                                                boolean compoundConflict) {
        if (compoundConflict) {
            return RelationshipShape.UNCERTAIN;
        }
        Set<String> valuedAxes = new LinkedHashSet<>();
        int drillTargets = 0;
        for (DimensionSignal signal : dimensionSignals) {
            if (signal.anaphora()) {
                continue;
            }
            if ("drillDown".equals(signal.dimKey())) {
                drillTargets = Math.max(drillTargets, signal.values().size());
                continue;
            }
            if (!signal.values().isEmpty()) {
                valuedAxes.add(signal.dimKey());
            }
        }
        if (drillTargets >= 2) {
            return RelationshipShape.E_MULTI_DRILL_DOWN;
        }
        if (drillTargets == 1) {
            return RelationshipShape.D_DRILL_DOWN;
        }
        if (valuedAxes.isEmpty()) {
            return RelationshipShape.UNCERTAIN;
        }
        if (valuedAxes.size() == 1) {
            return RelationshipShape.A_SINGLE_DIMENSION;
        }
        return sameLevelFamily(valuedAxes)
                ? RelationshipShape.C_MULTI_PEER
                : RelationshipShape.B_CROSS_LEVEL;
    }

    /**
     * 层级族参考（§7.2，仅形态归类参考，非维度目录）：部门 / 中层（组·应用·产品线）/
     * 人 / 需求项族 / 未知动态键。跨族 = B，同族 = C。
     */
    private boolean sameLevelFamily(Set<String> axes) {
        Set<String> families = new HashSet<>();
        for (String axis : axes) {
            families.add(familyOf(axis));
        }
        return families.size() <= 1;
    }

    private String familyOf(String axis) {
        return switch (axis) {
            case "deptName" -> "org1";
            case "groupName", "appName", "productLine" -> "org2";
            case "person" -> "person";
            case "itemNo", "subItemNo", "projectNo" -> "requirement";
            case "dimension" -> "groupby";
            default -> "dynamic:" + axis;
        };
    }

    private static List<int[]> concat(List<int[]> a, List<int[]> b) {
        List<int[]> out = new ArrayList<>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return out;
    }
}
