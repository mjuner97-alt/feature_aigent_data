/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.agentscopea2a.v2.skills;

import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository;
import com.agentscopea2a.v2.dimension.DimensionState;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.dimension.QuestionAnalysis;
import com.agentscopea2a.v2.dimension.TimeRangeExtractor;
import com.agentscopea2a.v2.dimension.TimeRangeResolver;
import com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Skill 直接执行 (绕过 LLM) 的确定性判定器 (docs/history/skill-direct-exec-plan.md §2)。
 *
 * <p>内网 LLM 基本不可用, 配置了 {@code script_id} 的 skill 命中 top-1 时由 Java 直接
 * 调 script_exec 脚本。{@link #plan} 是纯判定: 任何一环不满足都返回 null, 调用方回退
 * 原 LLM 链路 (目录 + load_skill + script_exec), 行为不变。
 *
 * <p>参数组装两层结构 (2026/10/13 定稿):
 * <ol>
 *   <li>Layer 1 标准化提取体 {@link DimensionExtraction}: 固定 schema 全键输出
 *       (问题未提及的维度 = 空数组), 由 {@link DimensionStateManager#previewState}
 *       的只读预览归一化 (别名/简称/版本缺省都在这层消化);</li>
 *   <li>Layer 2 {@code param_mapping} (skill_routing_metadata.param_mapping JSON):
 *       key = 脚本参数名 (原样透传, 可不规则), value ∈ {@link #DIMENSION_KEYS}。
 *       填参规则唯一一条: {@code params[param] = extraction[key]}。</li>
 * </ol>
 *
 * <p>拍板口径 (2026/10/13): 候选非空即执行 top-1 (不区分精确/宽泛档); version/quarter
 * 缺失用当前在建版本补默认值; 脚本执行失败直接报错不回退。
 *
 * <p>缺参反问 (2026/10/15, docs/202610/Skill直接执行缺参反问方案.md): 必填参数缺失且在
 * param_mapping 内 (有维度语义) → 反问用户补参 (pending 按 userId:conversationId 存,
 * 一次只问一个, TTL 5min), 补齐后继续直接执行; 不在 mapping 内 (语义未知) 或调用方未传
 * 会话键 (3 参旧签名) → 维持回退 LLM。回答解析不出对应维度值 → 丢弃 pending 走正常链路。
 *
 * <p>预览不写状态: {@link #plan} 只读; 是否正式写维度状态 (processQuestionInContext)
 * 由 V2ChatStreamServiceImpl 决定短路后执行, 避免回退 LLM 时状态被解析两次
 * (特别是 clarifiedPeer 一次性回填被吃掉)。
 */
public class DirectSkillExecutor {

    private static final Logger log = LoggerFactory.getLogger(DirectSkillExecutor.class);

    private static final TypeReference<Map<String, String>> PARAM_MAPPING_TYPE =
            new TypeReference<>() {};

    /** Layer 1 固定维度键枚举 (param_mapping value 的合法取值, 管理页保存期校验同源)。
     *  perNo = 统一认证号 (人员台账维度方案 §3.4, 执行期解析不进指纹);
     *  perRole = 岗位角色 (岗位角色内置维度方案 §4.2, 同 perNo 口径不进指纹)。 */
    public static final Set<String> DIMENSION_KEYS = Set.of(
            "versionPlan", "vestQuarter", "deptName", "groupName",
            "appName", "productLine", "itemNo", "subItemNo", "projectNo",
            "perName", "perNo", "perRole");

    /** 分组输出动态键 (业务在 dimension_key_config 配置): 重锚触发条件 c (我X按需注入方案 §3.2)。 */
    static final String DRILL_DOWN_KEY = "drillDown";
    /** 统计维度动态键 (dimension_key_config 业务自配词表): 与 drillDown 并存的双词表
     *  (脚本参数二选一配用, D4 拍板词表并存不删), 同级维度消解信号源之一 (D5 拍板入 C3 白名单)。 */
    static final String STAT_DIMENSION_KEY = "dimension";
    /** L3 (§6-3 拍板): 细粒度组织维度参数快照补缺一律不补 —— 跨轮补进来的细粒度过滤值
     *  几乎总是 AND 过度过滤; 部门/时间补缺 (修"时间层追问丢部门") 保留。
     *  perRole 同口径 (岗位角色方案 §3.3: 人都不在了角色无意义)。 */
    private static final Set<String> FINE_GRAINED_DIM_KEYS =
            Set.of("groupName", "appName", "productLine", "perName", "perNo", "perRole");

    // ==================== 追问层常量 (docs/202611/追问轮维度继承直接执行方案.md §4.1) ====================

    /** C4c: 追问问题长度上限 —— 超长问题大概率是新问题, 保守回退 LLM (拍板 D1)。 */
    private static final int FOLLOWUP_MAX_QUESTION_LEN = 60;
    /** C4b: 新任务动词排除词表 (安全网, 拍板 D1)。原链路 skill/旁路词已拦截大部分新任务
     *  问法, 本表只兜「提取出维度信号但语义是新任务」的长尾 (如「把二部的数据整理成周报」)。 */
    private static final Set<String> FOLLOWUP_EXCLUDE_WORDS = Set.of(
            "帮我写", "写个", "写一份", "写一版", "生成", "整理", "总结",
            "周报", "日报", "月报", "报告", "汇报", "解释", "为什么", "怎么办",
            "怎么处理", "怎么解决", "不要", "不用", "别按", "举例");
    /** D5 拍板: 对比类问法回退 LLM —— LLM 手里有 hint result 摘要, 做对比更稳。 */
    private static final Pattern FOLLOWUP_COMPARE_PATTERN =
            Pattern.compile("(和|与|跟|同).{0,10}(比|对比|比较)|对比|比较|相比");
    /** C3 指代词信号 (镜像 DimensionStateManager REF_* 正则族, 那边改这里同步)。 */
    private static final Pattern FOLLOWUP_REF_PATTERN = Pattern.compile(
            "(这|那)个(?:季度|月|月版本|版本|部门|组|应用|产品线|需求项|需求子条目)");

    private final SkillRoutingMetadataRepository metadataRepository;
    private final SkillCandidateSelector candidateSelector;
    private final SkillUsageResolver usageResolver;
    private final SkillIndexRepository indexRepo;
    private final ScriptRegistryMapper scriptRegistryMapper;
    private final DimensionStateManager dimensionStateManager;
    private final ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider;
    private final ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider;
    private final ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider;
    private final ObjectProvider<com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver> anchorResolverProvider;
    private final ObjectProvider<com.agentscopea2a.v2.dimension.PersonalDimensionResolver> personalResolverProvider;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    /** 追问层开关 (docs/202611/追问轮维度继承直接执行方案.md, 拍板 D6 独立开关)。 */
    private boolean followupDirectEnabled;
    /** 多 skill 命中全部直接执行开关 (多skill命中全部直接执行方案.md §5⑥), 默认 false。 */
    private volatile boolean multiExecEnabled = false;

    public DirectSkillExecutor(
            SkillRoutingMetadataRepository metadataRepository,
            SkillCandidateSelector candidateSelector,
            SkillUsageResolver usageResolver,
            SkillIndexRepository indexRepo,
            ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectMapper objectMapper,
            boolean enabled) {
        this(metadataRepository, candidateSelector, usageResolver, indexRepo, scriptRegistryMapper,
                dimensionStateManager, versionPlanHookProvider, dimensionKeyRepoProvider,
                null, null, null, objectMapper, enabled, false);
    }

    public DirectSkillExecutor(
            SkillRoutingMetadataRepository metadataRepository,
            SkillCandidateSelector candidateSelector,
            SkillUsageResolver usageResolver,
            SkillIndexRepository indexRepo,
            ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider,
            ObjectMapper objectMapper,
            boolean enabled) {
        this(metadataRepository, candidateSelector, usageResolver, indexRepo, scriptRegistryMapper,
                dimensionStateManager, versionPlanHookProvider, dimensionKeyRepoProvider,
                bypassKeywordServiceProvider, null, null, objectMapper, enabled, false);
    }

    public DirectSkillExecutor(
            SkillRoutingMetadataRepository metadataRepository,
            SkillCandidateSelector candidateSelector,
            SkillUsageResolver usageResolver,
            SkillIndexRepository indexRepo,
            ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver> anchorResolverProvider,
            ObjectMapper objectMapper,
            boolean enabled) {
        this(metadataRepository, candidateSelector, usageResolver, indexRepo, scriptRegistryMapper,
                dimensionStateManager, versionPlanHookProvider, dimensionKeyRepoProvider,
                bypassKeywordServiceProvider, anchorResolverProvider, null, objectMapper, enabled, false);
    }

    /** 便捷重载: 仅人员台账解析器 (单测 newExecutorWithLedger 形态), 追问层默认关。 */
    public DirectSkillExecutor(
            SkillRoutingMetadataRepository metadataRepository,
            SkillCandidateSelector candidateSelector,
            SkillUsageResolver usageResolver,
            SkillIndexRepository indexRepo,
            ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver> anchorResolverProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.PersonalDimensionResolver> personalResolverProvider,
            ObjectMapper objectMapper,
            boolean enabled) {
        this(metadataRepository, candidateSelector, usageResolver, indexRepo, scriptRegistryMapper,
                dimensionStateManager, versionPlanHookProvider, dimensionKeyRepoProvider,
                bypassKeywordServiceProvider, anchorResolverProvider, personalResolverProvider,
                objectMapper, enabled, false);
    }

    public DirectSkillExecutor(
            SkillRoutingMetadataRepository metadataRepository,
            SkillCandidateSelector candidateSelector,
            SkillUsageResolver usageResolver,
            SkillIndexRepository indexRepo,
            ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver> anchorResolverProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.PersonalDimensionResolver> personalResolverProvider,
            ObjectMapper objectMapper,
            boolean enabled,
            boolean followupDirectEnabled) {
        this.metadataRepository = metadataRepository;
        this.candidateSelector = candidateSelector;
        this.usageResolver = usageResolver;
        this.indexRepo = indexRepo;
        this.scriptRegistryMapper = scriptRegistryMapper;
        this.dimensionStateManager = dimensionStateManager;
        this.versionPlanHookProvider = versionPlanHookProvider;
        this.dimensionKeyRepoProvider = dimensionKeyRepoProvider;
        this.bypassKeywordServiceProvider = bypassKeywordServiceProvider;
        this.anchorResolverProvider = anchorResolverProvider;
        this.personalResolverProvider = personalResolverProvider;
        this.objectMapper = objectMapper;
        this.followupDirectEnabled = followupDirectEnabled;
        this.enabled = enabled;
    }

    /** 追问层开关 (拍板 D6 独立开关)。生产经 V2SkillConfig 构造器注入; 便捷构造器默认关,
     *  存量测试行为不变; 新用例用本 setter 打开 (包内可见)。 */
    DirectSkillExecutor setFollowupDirectEnabled(boolean followupDirectEnabled) {
        this.followupDirectEnabled = followupDirectEnabled;
        return this;
    }

    /** 多 skill 命中全部直接执行开关 (方案 §5⑥, 仿 setDistributionDrillEnabled 注入模式)。 */
    public DirectSkillExecutor setMultiExecEnabled(boolean multiExecEnabled) {
        this.multiExecEnabled = multiExecEnabled;
        return this;
    }

    /** S-9 合并配置面共享服务 (拍板 C1 单一数据源双消费方): setter 注入避免动 5 个构造器
     *  重载与全部测试调用点; 生产经 V2DimensionConfig 装配同一 bean。 */
    private volatile S9ShapeConfigService s9ShapeConfigService;

    /** S-9 注入开关 (NG-19: flag OFF = 行为与现状逐字节一致, 注入随路由灰度默认关)。 */
    private volatile boolean s9InjectionEnabled = false;

    public DirectSkillExecutor setS9ShapeConfigService(S9ShapeConfigService service) {
        this.s9ShapeConfigService = service;
        return this;
    }

    public DirectSkillExecutor setS9InjectionEnabled(boolean enabled) {
        this.s9InjectionEnabled = enabled;
        return this;
    }

    /** Layer 1 标准化「维度+指标」提取体: 固定 schema 全键输出, 空数组 = 问题未提及。
     *  extraDimensions = 动态维度键 (dimension_key_config 词表命中, §9), 仅当前问题提取。
     *  perNo = 统一认证号 (人员台账维度方案 §3.4): "我"→ChatRequest.userId, 人名→Q2 解析;
     *  执行期解析, 不进 DimensionState 不进指纹。 */
    public record DimensionExtraction(
            List<String> versionPlan,
            List<String> vestQuarter,
            List<String> deptName,
            List<String> groupName,
            List<String> appName,
            List<String> productLine,
            List<String> itemNo,
            List<String> subItemNo,
            List<String> projectNo,
            List<String> perName,
            List<String> perNo,
            List<String> perRole,
            List<String> metrics,
            String matchedSkill,
            Map<String, List<String>> extraDimensions) {

        public DimensionExtraction {
            versionPlan = safe(versionPlan);
            vestQuarter = safe(vestQuarter);
            deptName = safe(deptName);
            groupName = safe(groupName);
            appName = safe(appName);
            productLine = safe(productLine);
            itemNo = safe(itemNo);
            subItemNo = safe(subItemNo);
            projectNo = safe(projectNo);
            perName = safe(perName);
            perNo = safe(perNo);
            perRole = safe(perRole);
            metrics = safe(metrics);
            extraDimensions = extraDimensions == null ? Map.of() : Map.copyOf(extraDimensions);
        }

        /** Legacy 13-arg shape (no perRole) for existing call sites/tests. */
        public DimensionExtraction(
                List<String> versionPlan, List<String> vestQuarter, List<String> deptName,
                List<String> groupName, List<String> appName, List<String> productLine,
                List<String> itemNo, List<String> subItemNo, List<String> perName,
                List<String> perNo, List<String> metrics, String matchedSkill,
                Map<String, List<String>> extraDimensions) {
            this(versionPlan, vestQuarter, deptName, groupName, appName, productLine,
                    itemNo, subItemNo, List.of(), perName, perNo, List.of(), metrics, matchedSkill,
                    extraDimensions);
        }

        /** Legacy 11-arg shape (no perNo/dynamic keys) for existing call sites. */
        public DimensionExtraction(
                List<String> versionPlan, List<String> vestQuarter, List<String> deptName,
                List<String> groupName, List<String> appName, List<String> productLine,
                List<String> itemNo, List<String> subItemNo, List<String> perName,
                List<String> metrics, String matchedSkill) {
            this(versionPlan, vestQuarter, deptName, groupName, appName, productLine,
                    itemNo, subItemNo, List.of(), List.of(), perName, List.of(), metrics,
                    matchedSkill, Map.of());
        }

        /** Legacy 12-arg shape (no perNo, with dynamic keys) for existing call sites. */
        public DimensionExtraction(
                List<String> versionPlan, List<String> vestQuarter, List<String> deptName,
                List<String> groupName, List<String> appName, List<String> productLine,
                List<String> itemNo, List<String> subItemNo, List<String> perName,
                List<String> metrics, String matchedSkill,
                Map<String, List<String>> extraDimensions) {
            this(versionPlan, vestQuarter, deptName, groupName, appName, productLine,
                    itemNo, subItemNo, List.of(), List.of(), perName, List.of(), metrics,
                    matchedSkill, extraDimensions);
        }

        /** Legacy 10-arg shape (no dynamic keys) for existing call sites. */
        public DimensionExtraction(
                List<String> versionPlan, List<String> vestQuarter, List<String> deptName,
                List<String> groupName, List<String> appName, List<String> productLine,
                List<String> itemNo, List<String> perName, List<String> metrics, String matchedSkill) {
            this(versionPlan, vestQuarter, deptName, groupName, appName, productLine,
                    itemNo, List.of(), perName, metrics, matchedSkill);
        }

        /** 全空实例（iform chat 直执行轨占位：参数为显式结构化载荷，不走 NLP 维度抽取）。 */
        public static DimensionExtraction empty() {
            return new DimensionExtraction(null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null);
        }

        private static List<String> safe(List<String> value) {
            return value == null ? List.of() : List.copyOf(value);
        }
    }

    /**
     * 直接执行计划; params 已按 param_mapping 填好 (单值 String / 多值 List)。
     * missingAsk 非空 = 缺必填参数待反问 (当前只含一个维度键 label, 口径: 一次只问一个),
     * 调用方短路下发 {@link #askPrompt} 文本; 空 = 正常执行计划。
     * askMessage 非空 = 自定义反问全文 (歧义反问, 时间维度方案 §3.3), askPrompt 优先返回它。
     * displayTitle = 多 skill 混排轮的展示标题 (拍板③: 取 skill short_summary 的【】形态,
     * 多 skill 命中全部直接执行方案 §5③); 单 plan 轮不使用 (null)。
     */
    public record DirectExecutionPlan(
            DimensionExtraction extraction,
            String skillName,
            String scriptId,
            Map<String, Object> params,
            List<String> missingAsk,
            String askMessage,
            String displayTitle) {

        public DirectExecutionPlan {
            missingAsk = missingAsk == null ? List.of() : List.copyOf(missingAsk);
        }

        /** Legacy 6-arg shape (no display title) for existing call sites/tests. */
        public DirectExecutionPlan(DimensionExtraction extraction, String skillName,
                                   String scriptId, Map<String, Object> params,
                                   List<String> missingAsk, String askMessage) {
            this(extraction, skillName, scriptId, params, missingAsk, askMessage, null);
        }

        /** Legacy 5-arg shape (no custom askMessage) for existing call sites/tests. */
        public DirectExecutionPlan(DimensionExtraction extraction, String skillName,
                                   String scriptId, Map<String, Object> params,
                                   List<String> missingAsk) {
            this(extraction, skillName, scriptId, params, missingAsk, null);
        }

        /** Legacy 4-arg shape (no missingAsk) for existing call sites/tests. */
        public DirectExecutionPlan(DimensionExtraction extraction, String skillName,
                                   String scriptId, Map<String, Object> params) {
            this(extraction, skillName, scriptId, params, List.of());
        }

        public boolean needsAsk() { return !missingAsk.isEmpty(); }
    }

    /** 反问文案 (方案 §4.2): 调用方两链路共用, 集中在这里免漂移; 示例值按维度键 label 给固定提示。
     *  歧义反问 (时间维度方案 §3.3) 携带自定义 askMessage, 原样下发。 */
    public static String askPrompt(DirectExecutionPlan plan) {
        if (plan.askMessage() != null && !plan.askMessage().isBlank()) {
            return plan.askMessage();
        }
        String label = plan.missingAsk().isEmpty() ? "" : plan.missingAsk().get(0);
        String example = ASK_EXAMPLES.getOrDefault(label, label);
        return "已匹配技能「" + plan.skillName() + "」，还需要补充：" + label
                + "。请直接回复，如：" + example;
    }

    private static final Map<String, String> ASK_EXAMPLES = Map.of(
            "部门", "杭州开发一部",
            "组（团队）", "一组",
            "应用", "xx应用",
            "产品线", "xx产品线",
            "需求项", "REQ-1001",
            "人", "张三",
            "统一认证号", "统一认证号（工号）");

    /** params_schema 元素 (direct-exec-param-type-plan.md §2.1): type 仅装配关心 "array",
     *  其余值/未写视为标量。包私有便于单测构造。 */
    record ParamSpec(String name, boolean required, String type) {}

    /** 人名重名反问 pending 标记前缀 (人员台账维度方案 §4.2): missingKeys[0] 形如
     *  "perNo@person:张三", 补参轮按序号/部门/统一认证号匹配。 */
    static final String PERSON_MARKER_PREFIX = "perNo@person:";

    /** S-9 跨轮信号载体 (拍板③ {词,轴,值}): 加工词命中记录, 随缺参/歧义反问 pending 快照走,
     *  补参轮重建时并入注入 (consumePending ∪ 并入)。count = 词后紧跟的数量修饰 (默认 1);
     *  轴信息经 binding 现查 (配置可能已改, 不快照轴)。 */
    public record S9ShapeSignal(String word, String shapeType, int count) {
    }

    /** 缺参反问 pending (方案 §4.1): key=userId:conversationId, TTL 5min, 取值时惰性清理。
     *  包私有便于单测构造过期条目。pendingAnchors 非空 = 歧义反问 (missingKeys[0] 形如
     *  "timeRange@AMBIGUOUS:..."), 保存原始锚点列表, 补参轮把歧义锚点原位替换成确定性锚点。
     *  schema 挂进去避免补参轮重查 registry (direct-exec-param-type-plan.md §2.3)。 */
    record PendingDirectExec(String skillName, String scriptId,
                             Map<String, String> mapping, List<ParamSpec> schema,
                             Map<String, Object> filledParams,
                             List<String> missingKeys, long createdAt,
                             List<String> pendingAnchors,
                             List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity>
                                     pendingCandidates,
                             List<S9ShapeSignal> integrationSignals) {

        /** Legacy 9-arg shape (无 S-9 信号): 追问层反问等存量 put 站点 (Router 豁免轨, 拍板③)。 */
        PendingDirectExec(String skillName, String scriptId,
                          Map<String, String> mapping, List<ParamSpec> schema,
                          Map<String, Object> filledParams,
                          List<String> missingKeys, long createdAt,
                          List<String> pendingAnchors,
                          List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity>
                                  pendingCandidates) {
            this(skillName, scriptId, mapping, schema, filledParams, missingKeys, createdAt,
                    pendingAnchors, pendingCandidates, List.of());
        }

        /** Legacy 8-arg shape (无候选清单): 时间歧义/缺参补参场景，答复轮回退 resolveName。 */
        PendingDirectExec(String skillName, String scriptId,
                          Map<String, String> mapping, List<ParamSpec> schema,
                          Map<String, Object> filledParams,
                          List<String> missingKeys, long createdAt,
                          List<String> pendingAnchors) {
            this(skillName, scriptId, mapping, schema, filledParams, missingKeys, createdAt,
                    pendingAnchors, null);
        }
    }

    private PendingDirectExec pendingOf(String skillName, String scriptId,
                                        Map<String, String> mapping, List<ParamSpec> schema,
                                        Map<String, Object> filledParams,
                                        List<String> missingKeys,
                                        List<S9ShapeSignal> integrationSignals) {
        return new PendingDirectExec(skillName, scriptId, mapping, schema, filledParams, missingKeys,
                System.currentTimeMillis(), null, null, integrationSignals);
    }

    private final java.util.concurrent.ConcurrentHashMap<String, PendingDirectExec> pending =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 会话级人名确认钉定 (人名消歧方案 §1.6): sessionKey → name → 已确认身份。
     *  与 pending 同生命周期口径 (内存态/不跨会话/不跨重启); 条目极小无需 TTL。 */
    private final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.ConcurrentHashMap<String,
                    com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity>>
            confirmedPersons = new java.util.concurrent.ConcurrentHashMap<>();

    static final long PENDING_TTL_MS = 5 * 60 * 1000L;

    /**
     * A 点 Pending 只读 peek（Doc 2 §33 1A-2 审计补充项，§10.4）：仅判「有效补参 pending
     * 是否在期」——consumePending 在 planAll 最前破坏性消费、pending map 为 private，
     * A 点预检（Router 放行判定）必须走本访问器，不得借道消费路径。只读：不消费、
     * 不惰性清理（过期条目由消费路径清理）、不重建。
     */
    public boolean hasActivePending(String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return false;
        }
        PendingDirectExec p = pending.get(sessionKey(userId, conversationId));
        return p != null && System.currentTimeMillis() - p.createdAt() <= PENDING_TTL_MS;
    }

    /** B 点 schema 供给 (§10.4 / IN-6 / R-IN-2): params_schema 只读访问器, Router 不解析
     *  JSON (单一真相源仍在直接执行轨); 查询失败/脚本无 schema → empty (Router 按
     *  UNCERTAIN fail-closed 处理, 不当作「无参数」简单票)。 */
    public java.util.Optional<List<com.agentscopea2a.v2.router.ParamInfo>> paramsSchemaFor(String scriptId) {
        if (scriptId == null || scriptId.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            var entry = scriptRegistryMapper.selectByScriptId(scriptId);
            if (entry == null || entry.getParamsSchema() == null || entry.getParamsSchema().isBlank()) {
                return java.util.Optional.empty();
            }
            List<ParamSpec> schema = parseSchema(entry.getParamsSchema());
            return java.util.Optional.of(schema.stream()
                    .map(s -> new com.agentscopea2a.v2.router.ParamInfo(s.name(), s.required(), s.type()))
                    .toList());
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: paramsSchemaFor {} failed: {}", scriptId, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    /** B 点 flags (§10.4): 多执行 / 产品线展开开关只读暴露, Router F-2 判定消费。 */
    public boolean isMultiExecEnabled() {
        return multiExecEnabled;
    }

    private static String sessionKey(String userId, String conversationId) {
        return (userId == null || userId.isBlank() ? "__anon__" : userId) + ":" + conversationId;
    }

    // ==================== LastDirectExec 快照 (docs/202610/skill-direct-exec-followup-plan.md §3.1) ====================
    // 追问轮走 LLM (v2 拍板): Java 不做执行决策, 只把「上一轮直接执行了什么、用了什么参数、
    // 结果摘要」补给给 LLM (hint 块 + 目录并入)。question 原文是 hint 块里唯一带指标语义的字段。

    /** 快照 TTL: 追问的自然间隔比缺参补参长, 30min (拍板点 D3)。 */
    static final long LAST_EXEC_TTL_MS = 30 * 60 * 1000L;

    /** resultDigest 截断长度 (拍板点 D2b): markdown 表格前缀截断保住表头+前几行。 */
    static final int RESULT_DIGEST_MAX_LENGTH = 2000;

    /**
     * 上次直接执行快照: 规划期 {@code recordLastExec} 写入 Candidate 域 ({@link #candidateExec})、
     * runDirectExecution 成功后 {@link #recordResult} 才提交 Committed 域 ({@link #lastExec})。
     * §5.9 Candidate/Committed 生命周期隔离 (1A-7)：规划生成 ≠ 执行成功，Yield/失败/Probe
     * 轮的候选不得覆盖、不得被下一轮继承为成功历史。
     */
    public record LastDirectExec(String question, String skillName, String scriptId,
                                 Map<String, Object> params, String resultDigest, long createdAt) {}

    /** Committed 域：仅接受 {@link #recordResult} 提交的实际成功执行结果（§5.9 不变量 3/12）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, LastDirectExec> lastExecStore =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Candidate 域：planAll 规划期写入（digest 恒 null）；提交/覆盖前与 Committed 完全隔离。 */
    private final java.util.concurrent.ConcurrentHashMap<String, LastDirectExec> candidateExecStore =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Committed 域查询口 (visibility filter / context hook / 追问规划预览消费): TTL 过期
     *  返回 null 并惰性清理; conversationId 为空 → null (与 pending 同规则)。 */
    public LastDirectExec lastExec(String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        String key = sessionKey(userId, conversationId);
        LastDirectExec snapshot = lastExecStore.get(key);
        if (snapshot == null) {
            return null;
        }
        if (System.currentTimeMillis() - snapshot.createdAt() > LAST_EXEC_TTL_MS) {
            lastExecStore.remove(key, snapshot);
            return null;
        }
        return snapshot;
    }

    /** Candidate 域只读访问器 (§5.9 1A-7 隔离断言/WP-5 状态指纹夹具消费): 非破坏 peek,
     *  TTL 过期惰性清理。Candidate 不参与成功历史继承，消费方必须走 {@link #lastExec}。 */
    public LastDirectExec candidateExec(String userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        String key = sessionKey(userId, conversationId);
        LastDirectExec candidate = candidateExecStore.get(key);
        if (candidate == null) {
            return null;
        }
        if (System.currentTimeMillis() - candidate.createdAt() > LAST_EXEC_TTL_MS) {
            candidateExecStore.remove(key, candidate);
            return null;
        }
        return candidate;
    }

    private void recordLastExec(String question, String userId, String conversationId,
                                String skillName, String scriptId, Map<String, Object> params) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        recordLastExec(sessionKey(userId, conversationId), question, skillName, scriptId, params);
    }

    private void recordLastExec(String sessionKey, String question,
                                String skillName, String scriptId, Map<String, Object> params) {
        // §5.9: 规划期只构造候选，禁止覆盖 Committed 成功历史 (状态表 Yield/失败行「保留」)
        candidateExecStore.put(sessionKey,
                new LastDirectExec(question, skillName, scriptId,
                        params == null ? Map.of() : java.util.Collections.unmodifiableMap(
                                new LinkedHashMap<>(params)),
                        null, System.currentTimeMillis()));
    }

    /** runDirectExecution 成功后提交 Candidate → Committed 并回填 stdout 摘要 (§3.1 记录时机第 2 步)。
     *  无本轮候选时回退为对既有 Committed 的 digest 回填（与实际执行结果绑定，§5.9 不变量 12）；
     *  两者皆无则 no-op。 */
    public void recordResult(String userId, String conversationId, String stdout) {
        recordResult(userId, conversationId, null, stdout);
    }

    /** 多执行轮 skill-aware 回填 (拍板⑤): 仅当快照 skill 与回填来源一致才更新 —— 防
     *  失败尾段把先前成功脚本的 stdout 错挂到最后执行的 skill 上。skillName null = 不校验 (旧语义)。 */
    public void recordResult(String userId, String conversationId, String skillName, String stdout) {
        // WP-4 Probe 域标记守卫 (Doc 2 §16): SKIP 类写点 (正式执行历史) 在 Probe 域
        // 统一跳过 (NG-28/ISO-5/ISO-10), 禁止逐点散写 if-probe
        if (com.agentscopea2a.v2.probe.ProbeDomainMarkers.isActive()) {
            return;
        }
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        String key = sessionKey(userId, conversationId);
        LastDirectExec candidate = candidateExecStore.get(key);
        if (candidate != null) {
            if (skillName != null && !skillName.equals(candidate.skillName())) {
                return;
            }
            lastExecStore.put(key, new LastDirectExec(candidate.question(), candidate.skillName(),
                    candidate.scriptId(), candidate.params(), truncateDigest(stdout),
                    System.currentTimeMillis()));
            candidateExecStore.remove(key, candidate);
            return;
        }
        LastDirectExec current = lastExecStore.get(key);
        if (current == null) {
            return;
        }
        if (skillName != null && !skillName.equals(current.skillName())) {
            return;
        }
        lastExecStore.replace(key, current, new LastDirectExec(current.question(), current.skillName(),
                current.scriptId(), current.params(), truncateDigest(stdout), System.currentTimeMillis()));
    }

    static String truncateDigest(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return null;
        }
        String trimmed = stdout.strip();
        if (trimmed.length() <= RESULT_DIGEST_MAX_LENGTH) {
            return trimmed;
        }
        return trimmed.substring(0, RESULT_DIGEST_MAX_LENGTH) + "…(已截断)";
    }

    /**
     * 纯判定, 无副作用; null = 不短路, 走 LLM。
     *
     * @param question      用户本轮问题原文
     * @param userId        当前用户 (权限过滤)
     * @param previousState 上一轮维度状态 (调用方从 RuntimeContext 的 dimensionState 键取)
     */
    public DirectExecutionPlan plan(String question, String userId, DimensionState previousState) {
        // 3 参旧签名: 无会话键 = 不启用 pending, 缺参维持回退 LLM (存量行为不变)
        return plan(question, userId, previousState, null);
    }

    /**
     * 带会话键的判定 (方案 §4.1): conversationId 非空时启用缺参反问 pending。
     * pending 消费优先于正常判定链 (补参轮不重跑 skill 匹配, skill/scriptId 均来自
     * pending 原样透传, 首轮已过 canUse)。
     * 旧单 plan 语义入口: 委托 {@link #planAll} 取首元素 (多执行轮首元素即第一个执行计划)。
     */
    public DirectExecutionPlan plan(String question, String userId,
                                    DimensionState previousState, String conversationId) {
        List<DirectExecutionPlan> plans = planAll(question, userId, previousState, conversationId);
        return plans.isEmpty() ? null : plans.get(0);
    }

    /**
     * 多 skill 命中全部直接执行判定 (docs/202611/多skill命中全部直接执行方案.md §4/§5②):
     * 门控 (§4.1 G1-G7) 不满足 → 单元素 (旧 top-1 语义) 或空列表 (不短路);
     * 满足 → 公共段一次 + per-skill 循环组装, 按问题提及序排序 (§4.2),
     * 齐参候选出 exec plan, 缺参候选出 ask plan (混排轮末尾反问, 拍板①方案B)。
     * 空列表 = 不短路走 LLM。
     */
    public List<DirectExecutionPlan> planAll(String question, String userId,
                                             DimensionState previousState, String conversationId) {
        return planAllOutcome(question, userId, previousState, conversationId).plans();
    }

    /**
     * planAll 判定 + 只读快照载体 (Doc 2 §33 1A-2, 拍板②a/PO-1): Plan 集合语义与
     * {@link #planAll} 完全一致（本方法为唯一判定体，planAll 仅解包兼容旧调用点），
     * 附带当轮 {@link SkillCandidateSelection} 只读快照（单一真相源，Router B 点对账
     * 不重算，防两处跑同一 selector 规则漂移判定不一致）与 PlanOrigin 显式标记
     * （由本方法代码分支直接产生，禁文本推断）。
     * Router 挂接缝（v1 :499 / v2 :461，Doc 2 §10.4）改调本方法。
     */
    public DirectPlanningOutcome planAllOutcome(String question, String userId,
                                                DimensionState previousState, String conversationId) {
        if (!enabled || question == null || question.isBlank()) {
            return DirectPlanningOutcome.empty();
        }
        if (conversationId != null) {
            DirectExecutionPlan resumed = consumePending(question, userId, previousState, conversationId);
            if (resumed != null) {
                return new DirectPlanningOutcome(List.of(resumed), null, PlanOrigin.PENDING_CONTINUATION);
            }
        }
        List<SkillRoutingMetadata> active = metadataRepository.findActive();
        if (active.isEmpty()) {
            return DirectPlanningOutcome.empty();
        }
        SkillCandidateSelection selection = candidateSelector.selectFromMetadata(active, question);
        if (selection.skillNames().isEmpty()) {
            // 追问层 (docs/202611/追问轮维度继承直接执行方案.md, 拍板 D1/D2): 原链路
            // skill/旁路词都未接住才判追问; domain 命中在 planFollowupDirect 内让位。
            // 位于 planAll 最前: 命中即原样返回单 plan, 不参与多执行 (方案 §4.6)。
            if (followupDirectEnabled) {
                DirectExecutionPlan followup =
                        planFollowupDirect(question, userId, previousState, conversationId, active);
                if (followup != null) {
                    return new DirectPlanningOutcome(List.of(followup), selection, PlanOrigin.LEGACY_FOLLOWUP);
                }
            }
            return new DirectPlanningOutcome(List.of(), selection, PlanOrigin.NEW_REQUEST);
        }
        // domain 让位 (2026/10/28, docs/202610/domain_tags命中优先于直接执行重排序方案.md §3.2):
        // 问题命中任一 active skill 的 domain_tags → LLM 运行领域 skill (漏斗第 2 层),
        // 直接执行放弃 (第 3 层)。显式点名 skill 名豁免 (拍板①, 与 selector explicit 置顶
        // 一致)。位于参数组装/反问之前: domain 命中即整体让位, 缺必填回 LLM 不反问 (拍板③);
        // 补参轮 pending 消费在方法最前, 不受本判定影响 (拍板④)。G2: 多执行在整体让位之后。
        if (!selection.explicitNameMatched() && hitsAnyDomainTag(active, question)) {
            log.info("DirectSkillExecutor: question hits a domain tag, direct execution yields to LLM (domain skill)");
            return new DirectPlanningOutcome(List.of(), selection, PlanOrigin.NEW_REQUEST);
        }
        // 检索旁路 (2026/10/27 重排序, docs/202610/直接执行优先于旁路词重排序方案.md §3.3①):
        // 旁路词命中时仅当 top-1 非层级轨才放弃短路; 层级轨 top-1 (L1/L2/L3 AND 命中) =
        // 直接执行工程化命中, 优先于旁路词。存量轨 (领域标签+叶层) 不让位 —— 问法带旁路词
        // 时照旧旁路, 保住 §8 原始动机。判定源仍为 SkillBypassKeywordService.bypassed()
        // 单一实现 (拍板④显式点名让位等语义原样); 目录侧 (visibility filter) 维持无条件旁路。
        if (bypassKeywordServiceProvider != null) {
            SkillBypassKeywordService bypass = bypassKeywordServiceProvider.getIfAvailable();
            if (bypass != null && bypass.bypassed(question) && !selection.topFromLevelTrack()) {
                return new DirectPlanningOutcome(List.of(), selection, PlanOrigin.NEW_REQUEST);
            }
        }
        // 拍板口径: 候选非空即执行 top-1
        String topName = selection.skillNames().get(0);
        if (multiExecEnabled) {
            List<DirectExecutionPlan> multi = planMulti(selection, active, question, userId,
                    previousState, conversationId);
            if (multi != null) {
                return new DirectPlanningOutcome(multi, selection, PlanOrigin.NEW_REQUEST);
            }
        }
        DirectExecutionPlan single = planSingle(selection, active, question, userId, previousState,
                conversationId, topName);
        return single == null
                ? new DirectPlanningOutcome(List.of(), selection, PlanOrigin.NEW_REQUEST)
                : new DirectPlanningOutcome(List.of(single), selection, PlanOrigin.NEW_REQUEST);
    }

    /** PlanOrigin 显式标记 (Doc 2 IN-4/PO-1): 由 planAllOutcome 代码分支直接产生, 禁文本推断。 */
    public enum PlanOrigin {
        /** 常规新请求轮（含让位空返回——空列表由调用方落穿既有兜底）。 */
        NEW_REQUEST,
        /** 缺参/歧义补参轮：pending 在 planAll 最前被消费重建。 */
        PENDING_CONTINUATION,
        /** 追问层接管的旧语义追问轮（§7.5 R1 放行域）。 */
        LEGACY_FOLLOWUP
    }

    /**
     * planAllOutcome 返回载体（拍板②a）：Plan 本体零改动，附带只读 selection 快照与
     * PlanOrigin。plans 为空 = 不短路落穿 LLM（既有语义）；selection 可为 null
     * （PENDING_CONTINUATION 轮无 selection——Router 对该 origin 豁免，无需快照）。
     */
    public record DirectPlanningOutcome(List<DirectExecutionPlan> plans,
                                        SkillCandidateSelection selection,
                                        PlanOrigin origin) {

        public DirectPlanningOutcome {
            plans = plans == null ? List.of() : List.copyOf(plans);
        }

        public static DirectPlanningOutcome empty() {
            return new DirectPlanningOutcome(List.of(), null, PlanOrigin.NEW_REQUEST);
        }

        public boolean isEmpty() {
            return plans.isEmpty();
        }
    }

    /** script_registry params_schema 解析结果 (mapping 查询同源兜底口径)。 */
    private record SchemaInfo(List<ParamSpec> schema, List<String> required) {}

    private SchemaInfo schemaFor(String scriptId) {
        List<ParamSpec> schema = null;
        List<String> required = List.of();
        try {
            var entry = scriptRegistryMapper.selectByScriptId(scriptId);
            if (entry != null && entry.getParamsSchema() != null && !entry.getParamsSchema().isBlank()) {
                schema = parseSchema(entry.getParamsSchema());
                required = schema.stream().filter(ParamSpec::required).map(ParamSpec::name).toList();
            }
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: 查 script_registry 失败 scriptId={}: {}", scriptId, e.getMessage());
        }
        return new SchemaInfo(schema, required);
    }

    /** 混排轮展示标题 (拍板③): 【short_summary】, 空 summary 回退 skill 英文名。 */
    private static String displayTitleOf(SkillRoutingMetadata meta) {
        String shortSummary = meta.shortSummary();
        String title = shortSummary == null || shortSummary.isBlank() ? meta.skillName() : shortSummary.trim();
        return "【" + title + "】";
    }

    /** 公共 extraction 的 matchedSkill/metrics 替换为 per-skill 值 (方案 §4.3), 其余维度共享。 */
    private static DimensionExtraction withMatch(DimensionExtraction e, String skillName, List<String> metrics) {
        return new DimensionExtraction(e.versionPlan(), e.vestQuarter(), e.deptName(), e.groupName(),
                e.appName(), e.productLine(), e.itemNo(), e.subItemNo(), e.projectNo(), e.perName(),
                e.perNo(), e.perRole(), metrics, skillName, e.extraDimensions());
    }

    /**
     * 多执行门控 + per-skill 组装 (方案 §4.1-§4.4, §5②)。null = 门控未过/不可多执行,
     * 回退 planSingle 旧链路; 非 null = exec plan (提及序) + ask plan (混排末尾, §4.4)。
     */
    private List<DirectExecutionPlan> planMulti(SkillCandidateSelection selection,
                                                List<SkillRoutingMetadata> active,
                                                String question, String userId,
                                                DimensionState previousState, String conversationId) {
        // G4 (拍板⑥): 排序进入 globalRank 位次决胜 (同深度并列且命中词配了 sort_order) → 整轮降级
        if (selection.priorityDecisive()) {
            log.info("DirectSkillExecutor: multi-exec gated by G4 (keyword priority decisive), keep top-1");
            return null;
        }
        // G6 (方案①收窄, 2026/11/16 拍板): 存量轨候选不参与多执行, 但不再整轮阻断层级轨
        // 之间的多执行 —— hits 本来就只含层级轨, 存量轨混入时直接剔除即可。原"整轮退
        // top-1"会把双层级轨诉求一起吞掉 (实证: 质量+风险双 L1 命中仅执行风险, 见
        // docs/202611/双标签命中仅执行一个skill_内网问题分析与方案.md)。
        // 例外: 显式点名 skill 恒单执行 (explicit 候选 levelTrack=false 会使 onlyLevelTrack
        // =false, 点名优先于多执行, 与点名置顶语义一致)。
        if (!selection.onlyLevelTrack()) {
            if (selection.explicitNameMatched()) {
                log.info("DirectSkillExecutor: multi-exec skipped (explicit skill name match keeps single exec)");
                return null;
            }
            log.info("DirectSkillExecutor: multi-exec G6 narrowed: non-level-track candidates excluded, level-track multi-exec proceeds");
        }
        List<SkillCandidateSelection.LevelTrackHit> hits = selection.levelTrackHits();
        // G5: 榜首命中链完整。只看榜首 partial —— fallbackExpanded (候选数 > maxVisible)
        // 在拍板⑦"不设上限"下与多执行天然共存, 不构成降级信号
        if (hits.isEmpty() || hits.get(0).partial()) {
            log.info("DirectSkillExecutor: multi-exec gated by G5 (top hit chain incomplete/partial)");
            return null;
        }
        // G7 (拍板⑦): 候选数 ≥2, 不设上限 —— hits 为截断前完整层级轨命中集
        if (hits.size() < 2) {
            return null;
        }
        List<AssemblyHit> assembly = new ArrayList<>();
        for (SkillCandidateSelection.LevelTrackHit hit : hits) {
            assembly.add(new AssemblyHit(hit.skillName(), hit.matchedTerms(), hit.firstMentionPos()));
        }
        return assemblePlans(active, assembly, question, userId, previousState, conversationId,
                selection.matchedKeywords());
    }

    /** per-skill 组装候选通用载体: planMulti (NL 提及序) 与 planForScripts (qform 提交序) 共用,
     *  order 语义由调用方定义 (NL=最早提及位置 §4.2; qform=表单提交序下标)。 */
    private record AssemblyHit(String skillName, List<String> matchedTerms, int order) {}

    /** 组装轮排序载体: plan + 排序键 (NL 提及序 / qform 提交序)。 */
    private record OrderedPlan(DirectExecutionPlan plan, int order) {}

    /**
     * qform 问数表单钉住脚本轨 (2026/12/28 方案B): 脚本选择由表单提交的 scriptId 列表钉死
     * (路由钉, 表单拍板即选择), 参数组装走与自然语言完全同源的管线 —— 公共段提取 + per-skill
     * buildParams + 粒度仲裁/分布下钻/下钻展开/S-9 注入, 消除表单轨 (前端 buildScriptParams
     * 直拼) 与 NL 轨的参数两套真相源 (问数表单提交 vs 复制问法 natural language 入参不一致,
     * dimension 粒度参数即实证)。不消费 pending (表单是显式新请求), 不参与 G1-G7 门控与
     * domain/旁路让位判定 (选择阶段已被表单替换), 执行顺序 = 表单提交序。
     * 钉住 scriptId 无对应 active skill / 无权限 / param_mapping 空 → 该候选跳过 (与
     * planMulti per-skip 口径一致); 全部跳过 → 空列表, 调用方回退存量前端参数轨。
     */
    public List<DirectExecutionPlan> planForScripts(String question, String userId,
                                                    List<String> pinnedScriptIds,
                                                    DimensionState previousState, String conversationId) {
        if (!enabled || question == null || question.isBlank()
                || pinnedScriptIds == null || pinnedScriptIds.isEmpty()) {
            return List.of();
        }
        List<SkillRoutingMetadata> active = metadataRepository.findActive();
        if (active.isEmpty()) {
            return List.of();
        }
        List<AssemblyHit> hits = new ArrayList<>();
        for (String scriptId : pinnedScriptIds) {
            SkillRoutingMetadata meta = active.stream()
                    .filter(m -> scriptId.equals(m.scriptId()))
                    .findFirst()
                    .orElse(null);
            if (meta == null) {
                log.info("DirectSkillExecutor: planForScripts pinned scriptId={} 无对应 active skill, 跳过",
                        scriptId);
                continue;
            }
            hits.add(new AssemblyHit(meta.skillName(), List.of(), hits.size()));
        }
        if (hits.isEmpty()) {
            return List.of();
        }
        List<DirectExecutionPlan> plans =
                assemblePlans(active, hits, question, userId, previousState, conversationId, List.of());
        // assemblePlans null = top-1 预检未过/零候选 (如权限跳光) → 归一空列表 (调用方回退存量轨)
        return plans == null ? List.of() : plans;
    }

    /**
     * 公共段提取 + per-skill 组装 (原 planMulti §4.3 主体, 方案B 提取共享):
     * preview → extract → 台账真值校验 → 人员扫描 → 重锚抑制 → 歧义反问信号 →
     * 反填/buildParams/快照继承/粒度仲裁/分布下钻/下钻展开/S-9 注入/缺参判定。
     * 调用方负责前置门控与候选选择; 排序键 = AssemblyHit.order。
     * matchedKeywords 仅进 extraction.metrics (展示/审计口径), qform 钉住轨传空 (无关键词命中语义)。
     */
    private List<DirectExecutionPlan> assemblePlans(List<SkillRoutingMetadata> active,
                                                    List<AssemblyHit> hits,
                                                    String question, String userId,
                                                    DimensionState previousState, String conversationId,
                                                    List<String> matchedKeywords) {
        String topName = hits.get(0).skillName();
        // top-1 可执行性预检 (与 planSingle 同规): 任一不满足直接回退旧链路
        SkillRoutingMetadata top = active.stream()
                .filter(m -> m.skillName().equals(topName))
                .findFirst()
                .orElse(null);
        if (top == null || top.scriptId() == null) {
            return null;
        }
        if (!canUse(topName, userId)) {
            return null;
        }
        Map<String, String> topMapping = parseParamMapping(top.paramMapping());
        if (topMapping.isEmpty()) {
            log.info("DirectSkillExecutor: skill {} 配了 script_id={} 但 param_mapping 为空/非法, 回退 LLM",
                    topName, top.scriptId());
            return null;
        }

        // ── 公共段 (一次, §4.3): preview → extract → 台账真值校验 → 人员扫描 → 重锚抑制 ──
        DimensionState preview = dimensionStateManager.previewState(question, previousState);
        DimensionExtraction base = extract(preview, matchedKeywords, topName,
                extractExtraDimensions(question));
        // 维度值台账真值校验方案 §4.5: B①/B③/互斥裁决最先做, 消解结果对全部候选一致生效 (§6)
        LedgerTruthScan truthScan = applyLedgerTruthScan(base, question);
        base = truthScan.extraction();
        // 人员台账: 我X enrich → 人名扫描 (重名整轮反问, 见下)
        PersonScanOutcome personScan = applyPersonalDimensions(base, question, userId, conversationId);
        base = personScan.extraction();
        // 我X按需注入方案 §3.2 L2 重锚抑制 (extraction 级一次, §6)
        base = applyReanchorSuppression(base, question, personScan, truthScan);

        // ── extraction 级反问信号: 整轮反问, pending 挂 top-1, 维持单 plan 语义 (§4.4) ──
        // S-9 加工信号扫描 (拍板③): top-1 反问 pending 快照用; per-skill 注入信号在循环内另扫
        List<S9ShapeSignal> topS9Signals = scanS9Signals(question, topName);
        List<String> trAnchors = base.extraDimensions()
                .getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of());
        String ambiguous = firstAmbiguousAnchor(trAnchors);
        if (ambiguous != null) {
            List<String> kept = trAnchors.stream()
                    .filter(a -> !TimeRangeResolver.isAmbiguousAnchor(a)).toList();
            if (conversationId == null) {
                base = withTimeRangeAnchors(base, kept);
            } else {
                String key = sessionKey(userId, conversationId);
                SchemaInfo topSchema = schemaFor(top.scriptId());
                Map<String, Object> preParams = buildParams(topMapping, topSchema.schema(),
                        withTimeRangeAnchors(base, kept));
                pending.put(key, new PendingDirectExec(topName, top.scriptId(), topMapping, topSchema.schema(),
                        preParams, List.of(TimeRangeResolver.RESERVED_KEY + "@" + ambiguous),
                        System.currentTimeMillis(), trAnchors, null, topS9Signals));
                log.info("DirectSkillExecutor: skill {} 时间锚点歧义 {} → 反问 (pending {})",
                        topName, ambiguous, key);
                return List.of(new DirectExecutionPlan(base, topName, top.scriptId(), preParams,
                        List.of(labelFor(TimeRangeResolver.RESERVED_KEY)),
                        TimeRangeResolver.ambiguityAskPrompt(ambiguous), displayTitleOf(top)));
            }
        }
        if (personScan.ambiguousName() != null) {
            if (conversationId == null) {
                log.info("DirectSkillExecutor: 人名 {} 重名但无会话键, 剥离反问降级", personScan.ambiguousName());
            } else {
                String key = sessionKey(userId, conversationId);
                SchemaInfo topSchema = schemaFor(top.scriptId());
                Map<String, Object> preParams = buildParams(topMapping, topSchema.schema(), base);
                pending.put(key, new PendingDirectExec(topName, top.scriptId(), topMapping, topSchema.schema(),
                        preParams, List.of(PERSON_MARKER_PREFIX + personScan.ambiguousName()),
                        System.currentTimeMillis(), null, personScan.candidates(), topS9Signals));
                log.info("DirectSkillExecutor: skill {} 人名 {} 重名 {} 选 → 反问 (pending {})",
                        topName, personScan.ambiguousName(), personScan.candidates().size(), key);
                return List.of(new DirectExecutionPlan(base, topName, top.scriptId(), preParams,
                        List.of(labelFor("perNo")),
                        personAskMessage(personScan.ambiguousName(), personScan.candidates()),
                        displayTitleOf(top)));
            }
        }

        // ── per-skill 循环 (§4.3): 反填/buildParams/下钻/缺参判定全部按各 skill schema 门控 ──
        List<OrderedPlan> execs = new ArrayList<>();
        List<OrderedPlan> asks = new ArrayList<>();
        boolean pendingAssigned = false;
        LastDirectExec last = conversationId == null ? null : lastExec(userId, conversationId);
        for (AssemblyHit hit : hits) {
            String name = hit.skillName();
            SkillRoutingMetadata meta = active.stream()
                    .filter(m -> m.skillName().equals(name))
                    .findFirst()
                    .orElse(null);
            if (meta == null || meta.scriptId() == null) {
                log.info("DirectSkillExecutor: multi-exec skip {} (no script_id)", name);
                continue;
            }
            if (!canUse(name, userId)) {
                log.info("DirectSkillExecutor: multi-exec skip {} (permission)", name);
                continue;
            }
            Map<String, String> mapping = parseParamMapping(meta.paramMapping());
            if (mapping.isEmpty()) {
                log.info("DirectSkillExecutor: multi-exec skip {} (param_mapping 空/非法)", name);
                continue;
            }
            List<S9ShapeSignal> s9Signals = scanS9Signals(question, name);
            SchemaInfo schemaInfo = schemaFor(meta.scriptId());
            List<ParamSpec> schema = schemaInfo.schema();
            List<String> required = schemaInfo.required();
            DimensionExtraction extraction = withMatch(base, name, hit.matchedTerms());
            // 组→部门反填 (2026/10/27 拍板): 按该 skill 部门参数 requiredness 门控, 必须循环内
            extraction = backfillDeptFromLedger(extraction, mapping, schema, required);
            Map<String, Object> params = buildParams(mapping, schema, extraction);
            // 快照兜底补缺 (followup 方案 §3.5): last.skillName().equals(本 skill) 比较逻辑不变 (§4.6)
            if (last != null && last.skillName().equals(name)) {
                Set<String> inheritKeys = new LinkedHashSet<>();
                for (String req : required) {
                    if (!params.containsKey(req)
                            && !FINE_GRAINED_DIM_KEYS.contains(mapping.get(req))) {
                        inheritKeys.add(req);
                    }
                }
                if (!inheritKeys.isEmpty()) {
                    params = mergeSnapshotParams(last.params(), params, Set.of(), inheritKeys);
                    log.info("DirectSkillExecutor: skill {} 必填参数 {} 本轮未提及, 快照兜底继承上轮值",
                            name, inheritKeys);
                }
            }
            // 下钻粒度冲突消解 + 分布默认下钻 (2026/11/09 方案): per-skill mapping/schema 独立
            params = stripGranularityConflicts(params, mapping, extraction);
            params = applyDistributionDrillDown(params, mapping, schema, extraction, question);
            // 产品线×统计组下钻展开 (2026/11/19 方案 §4.3): 必须在分布下钻之后
            params = expandProductLineToGroups(params, mapping, schema, required, extraction);
            // S-9 加工信号注入 (拍板①): drillDown 同构位置, per-skill binding 门控
            params = applyS9Injection(params, schema, s9Signals, name);
            // 缺必填判定 per-skill (§4.4 拍板方案B): 齐参执行, 缺参不执行、混排末尾反问;
            // 语义未知 (不在 mapping 内) 或无会话键 → 该候选出局 (单 plan 语义是回退 LLM, 多执行轮让位其余候选)
            List<String> missingDims = new ArrayList<>();
            boolean unknownMissing = false;
            for (String req : required) {
                if (params.containsKey(req)) {
                    continue;
                }
                String dimKey = mapping.get(req);
                if (dimKey == null || conversationId == null) {
                    unknownMissing = true;
                    break;
                }
                if (!missingDims.contains(dimKey)) {
                    missingDims.add(dimKey);
                }
            }
            if (unknownMissing) {
                log.info("DirectSkillExecutor: multi-exec skip {} (必填参数无维度语义或无会话键)", name);
                continue;
            }
            if (!missingDims.isEmpty()) {
                asks.add(new OrderedPlan(new DirectExecutionPlan(extraction, name, meta.scriptId(), params,
                        List.of(labelFor(missingDims.get(0))), null, displayTitleOf(meta)),
                        hit.order()));
                // pending 单槽: 挂提及序第一个缺参 skill, 补参轮按旧单 plan 语义执行 (拍板①)
                if (!pendingAssigned) {
                    String key = sessionKey(userId, conversationId);
                    pending.put(key, pendingOf(name, meta.scriptId(), mapping, schema, params, missingDims,
                            s9Signals));
                    pendingAssigned = true;
                    log.info("DirectSkillExecutor: multi-exec 缺参 skill {} 挂 pending {} (缺 {})",
                            name, key, missingDims);
                }
                continue;
            }
            log.info("DirectSkillExecutor: multi-exec plan hit skill={} scriptId={} params={} matched={}",
                    name, meta.scriptId(), params, hit.matchedTerms());
            execs.add(new OrderedPlan(new DirectExecutionPlan(extraction, name, meta.scriptId(), params,
                    List.of(), null, displayTitleOf(meta)), hit.order()));
        }
        if (execs.isEmpty() && asks.isEmpty()) {
            return null; // 防御: top-1 已预检, 理论不可达; 回退旧单 plan 链路
        }
        // §4.2 问题提及序 (NL: 保底注入 MAX_VALUE 排最后, 稳定排序保持比较器兜底序);
        // qform 提交序同机制, ask 段统一在末尾 (§4.4)
        execs.sort(java.util.Comparator.comparingInt(OrderedPlan::order));
        asks.sort(java.util.Comparator.comparingInt(OrderedPlan::order));
        List<DirectExecutionPlan> ordered = new ArrayList<>();
        for (OrderedPlan p : execs) {
            ordered.add(p.plan());
        }
        for (OrderedPlan p : asks) {
            ordered.add(p.plan());
        }
        // 拍板⑤: 快照记最后一个执行的 skill (plan 期记 skill/params, recordResult 回填 stdout)
        if (!execs.isEmpty()) {
            DirectExecutionPlan lastPlan = execs.get(execs.size() - 1).plan();
            recordLastExec(question, userId, conversationId, lastPlan.skillName(),
                    lastPlan.scriptId(), lastPlan.params());
        }
        log.info("DirectSkillExecutor: planAll multi-exec skills={} asks={}",
                execs.stream().map(p -> p.plan().skillName()).toList(),
                asks.stream().map(p -> p.plan().skillName()).toList());
        return ordered;
    }

    /**
     * 旧单 plan 链路 (多执行门控未过或开关关闭时的唯一路径, 行为与多执行方案立项前一致)。
     */
    private DirectExecutionPlan planSingle(SkillCandidateSelection selection,
                                           List<SkillRoutingMetadata> active,
                                           String question, String userId,
                                           DimensionState previousState, String conversationId,
                                           String topName) {
        SkillRoutingMetadata top = active.stream()
                .filter(m -> m.skillName().equals(topName))
                .findFirst()
                .orElse(null);
        if (top == null || top.scriptId() == null) {
            return null;
        }
        if (!canUse(topName, userId)) {
            return null;
        }
        Map<String, String> mapping = parseParamMapping(top.paramMapping());
        if (mapping.isEmpty()) {
            log.info("DirectSkillExecutor: skill {} 配了 script_id={} 但 param_mapping 为空/非法, 回退 LLM",
                    topName, top.scriptId());
            return null;
        }

        DimensionState preview = dimensionStateManager.previewState(question, previousState);
        DimensionExtraction extraction = extract(preview, selection.matchedKeywords(), topName,
                extractExtraDimensions(question));

        // params_schema 白名单/必填/类型 (部门与上级维度带出门控方案 §2.1: 前移到 Q8 反填之前,
        // 反填需按部门参数 requiredness 门控): registry 查不到时按无 schema 处理 (mapping 原样传),
        // 白名单拒绝交给 scriptExec 的防注入校验 → 直接报错路径 (拍板: 配错不回退)
        List<ParamSpec> schema = null;
        List<String> required = List.of();
        try {
            var entry = scriptRegistryMapper.selectByScriptId(top.scriptId());
            if (entry != null && entry.getParamsSchema() != null && !entry.getParamsSchema().isBlank()) {
                schema = parseSchema(entry.getParamsSchema());
                required = schema.stream().filter(ParamSpec::required).map(ParamSpec::name).toList();
            }
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: 查 script_registry 失败 scriptId={}: {}", top.scriptId(), e.getMessage());
        }

        // S-9 加工信号扫描 (拍板①③): 注入与反问 pending 快照共用一份 (词命中与 extraction 无关,
        // schema 块后一次扫描); 信号载体随所有 pending.put 站点走
        List<S9ShapeSignal> s9Signals = scanS9Signals(question, topName);

        // 维度值台账真值校验方案 §4.5: B① 正向扫描/B③ 终局校验/互斥裁决最先做 ——
        // 垃圾值在此拦下 (反问优于查空集), R1 注入/R2 显式提及在干净值上判定
        LedgerTruthScan truthScan = applyLedgerTruthScan(extraction, question);
        extraction = truthScan.extraction();

        // 人员台账 (人员台账维度方案 §3.3/§4.1): 我X extraction 级 enrich → 人名扫描
        // (唯一命中直填 perName/perNo, 重名在时间歧义检查之后反问)。
        // 顺序约束: 我X enrich 必须先于人名扫描/下钻展开 ("我部人员的缺陷数"先有 deptName)
        PersonScanOutcome personScan = applyPersonalDimensions(extraction, question, userId, conversationId);
        extraction = personScan.extraction();

        // 组→部门反填 (2026/10/27 拍板): 问句只命中统计组没提部门 (车贷/房贷型) →
        // 台账 Q8 按组查部门自动填充, 脚本不用退化为缺部门口径。
        // 部门与上级维度带出门控方案 §2.1 (2026/10/30): 按脚本部门参数 requiredness 门控
        // —— 非必输/未绑 deptName 不反填; 无 schema fail-open 维持反填
        extraction = backfillDeptFromLedger(extraction, mapping, schema, required);

        // 我X按需注入方案 §3.2 L2 重锚抑制: 我X/显式部门/drillDown 触发重锚时, 本轮未
        // 重新提及的细粒度维度 (组/应用/产品线/人) 继承值清空; 指代豁免; dept/时间/需求项
        // 不抑制。顺序约束: 在我X enrich/人名扫描之后、下钻展开/buildParams 之前。
        extraction = applyReanchorSuppression(extraction, question, personScan, truthScan);

        // 歧义锚点 (时间维度方案 §3.3): 近X周方向 / 投产前二选一 → 真反问, 不做方向假设。
        // 无会话键无法挂 pending → 剥离歧义锚点降级继续 (时间部分回退 LLM)。
        List<String> trAnchors = extraction.extraDimensions()
                .getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of());
        String ambiguous = firstAmbiguousAnchor(trAnchors);
        if (ambiguous != null) {
            List<String> kept = trAnchors.stream()
                    .filter(a -> !TimeRangeResolver.isAmbiguousAnchor(a)).toList();
            if (conversationId == null) {
                extraction = withTimeRangeAnchors(extraction, kept);
            } else {
                String key = sessionKey(userId, conversationId);
                Map<String, Object> preParams = buildParams(mapping, schema,
                        withTimeRangeAnchors(extraction, kept));
                pending.put(key, new PendingDirectExec(topName, top.scriptId(), mapping, schema, preParams,
                        List.of(TimeRangeResolver.RESERVED_KEY + "@" + ambiguous),
                        System.currentTimeMillis(), trAnchors, null, s9Signals));
                log.info("DirectSkillExecutor: skill {} 时间锚点歧义 {} → 反问 (pending {})",
                        topName, ambiguous, key);
                return new DirectExecutionPlan(extraction, topName, top.scriptId(), preParams,
                        List.of(labelFor(TimeRangeResolver.RESERVED_KEY)),
                        TimeRangeResolver.ambiguityAskPrompt(ambiguous));
            }
        }

        // 人名重名反问 (§4.2 直接执行轨): 复用 askMessage + PendingDirectExec (时间歧义锚点
        // 同构)。放时间歧义之后: 两者同时出现时先答时间, 下一轮 plan 重跑再问人名 (单 pending)。
        // 无会话键 → 剥离反问降级 (重名人不填值, LLM 路径兜底)。
        if (personScan.ambiguousName() != null) {
            if (conversationId == null) {
                log.info("DirectSkillExecutor: 人名 {} 重名但无会话键, 剥离反问降级", personScan.ambiguousName());
            } else {
                String key = sessionKey(userId, conversationId);
                Map<String, Object> preParams = buildParams(mapping, schema, extraction);
                pending.put(key, new PendingDirectExec(topName, top.scriptId(), mapping, schema,
                        preParams, List.of(PERSON_MARKER_PREFIX + personScan.ambiguousName()),
                        System.currentTimeMillis(), null, personScan.candidates(), s9Signals));
                log.info("DirectSkillExecutor: skill {} 人名 {} 重名 {} 选 → 反问 (pending {})",
                        topName, personScan.ambiguousName(), personScan.candidates().size(), key);
                return new DirectExecutionPlan(extraction, topName, top.scriptId(), preParams,
                        List.of(labelFor("perNo")),
                        personAskMessage(personScan.ambiguousName(), personScan.candidates()));
            }
        }

        Map<String, Object> params = buildParams(mapping, schema, extraction);
        // 快照兜底补缺 (followup 方案 §3.5, 原语化见追问方案 D7): 同 skill 且必填参数本轮
        // 未提及 → 继承上轮直接执行的值 (修 G2「时间层追问丢部门」在直接执行交替场景的暴露)。
        // 只补缺不覆盖; 细粒度维度一律不补 (我X按需注入方案 L3, 防上轮 product_line 等
        // 被补回来绕过 L2 重锚抑制); 异 skill param 名空间不同不做翻译, 维持反问/回退。
        if (conversationId != null) {
            LastDirectExec last = lastExec(userId, conversationId);
            if (last != null && last.skillName().equals(topName)) {
                Set<String> inheritKeys = new LinkedHashSet<>();
                for (String req : required) {
                    if (!params.containsKey(req)
                            && !FINE_GRAINED_DIM_KEYS.contains(mapping.get(req))) {
                        inheritKeys.add(req);
                    }
                }
                if (!inheritKeys.isEmpty()) {
                    params = mergeSnapshotParams(last.params(), params, Set.of(), inheritKeys);
                    log.info("DirectSkillExecutor: 必填参数 {} 本轮未提及, 快照兜底继承上轮值 (skill={})",
                            inheritKeys, topName);
                }
            }
        }
        // 下钻粒度冲突消解 (D2 拍板两端一致): plan() 粒度键恒为本轮显式提及 (动态键不跨轮
        // 继承) 豁免恒成立, 此调用为口径对称 + §3.5 兜底口径变化的防御
        params = stripGranularityConflicts(params, mapping, extraction);
        // 「分布」触发默认下钻一级 (2026-11-09 方案): 必须在 strip 之后 (方案 §3.4)
        params = applyDistributionDrillDown(params, mapping, schema, extraction, question);
        // 产品线×统计组下钻展开 (2026/11/19 方案 §4.3): 必须在分布下钻之后
        params = expandProductLineToGroups(params, mapping, schema, required, extraction);
        // S-9 加工信号注入 (拍板①): drillDown 同构位置, Router 禁改 Plan (§10.4)
        params = applyS9Injection(params, schema, s9Signals, topName);
        // 必填缺失分两类 (2026/10/15 缺参反问方案): 在 param_mapping 内 (有维度语义) →
        // 反问补参; 不在 mapping 内 (语义未知) 或调用方未传会话键 → 维持回退 LLM
        List<String> missingKeys = new ArrayList<>();
        for (String req : required) {
            if (params.containsKey(req)) {
                continue;
            }
            String dimKey = mapping.get(req);
            if (dimKey == null || conversationId == null) {
                log.info("DirectSkillExecutor: 必填参数 {} 无值 (skill={}, 维度未提及且无默认), 回退 LLM",
                        req, topName);
                return null;
            }
            if (!missingKeys.contains(dimKey)) {
                missingKeys.add(dimKey);
            }
        }
        if (!missingKeys.isEmpty()) {
            String key = sessionKey(userId, conversationId);
            pending.put(key, pendingOf(topName, top.scriptId(), mapping, schema, params, missingKeys,
                    s9Signals));
            log.info("DirectSkillExecutor: skill {} 缺必填维度 {} → 反问补参 (pending {})",
                    topName, missingKeys, key);
            return new DirectExecutionPlan(extraction, topName, top.scriptId(), params,
                    List.of(labelFor(missingKeys.get(0))));
        }
        log.info("DirectSkillExecutor: plan hit skill={} scriptId={} params={} extraction={} matched={}",
                topName, top.scriptId(), params, extraction, extraction.metrics());
        recordLastExec(question, userId, conversationId, topName, top.scriptId(), params);
        return new DirectExecutionPlan(extraction, topName, top.scriptId(), params);
    }

    // ==================== 追问层 (docs/202611/追问轮维度继承直接执行方案.md §4) ====================

    /**
     * 快照参数继承原语 (追问方案 D7 拍板): §3.5 兜底与本追问层共用的唯一内核。
     * base=上轮快照 params; round=本轮 buildParams 产物, 有值即替换; base 中 round 没有
     * 的键继承; suppressedKeys (D3 拍板, 重锚抑制清空的细粒度维度对应参数) 从结果删除,
     * 防上轮细粒度值 smuggle 进本轮 (「三部的车贷组」错账); inheritKeys 非空时仅继承这些
     * 键 (§3.5 仅必填补缺语义), null = 全量继承 (追问层语义)。
     */
    private static Map<String, Object> mergeSnapshotParams(Map<String, Object> base,
                                                           Map<String, Object> round,
                                                           Set<String> suppressedKeys,
                                                           Set<String> inheritKeys) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : base.entrySet()) {
            if (suppressedKeys != null && suppressedKeys.contains(e.getKey())) {
                continue;
            }
            if (round.containsKey(e.getKey())) {
                continue;
            }
            if (inheritKeys != null && !inheritKeys.contains(e.getKey())) {
                continue;
            }
            merged.put(e.getKey(), e.getValue());
        }
        merged.putAll(round);
        return merged;
    }

    /**
     * 追问判定层 (追问方案 §4, 拍板 D1-D7): selector 空且快照存在时, 「仅提及维度」的
     * 追问复用快照 skill 直接执行 —— 本轮有值替换、未提及继承, 保持秒回。判定守卫 C1~C4
     * 见方案 §4.1; 判定错误的代价边界与风险处置见方案 §8。null = 不是可确定的维度追问,
     * 原样回退 (旁路置空 / LLM+hint 块), 没有回退悬崖。
     */
    private DirectExecutionPlan planFollowupDirect(String question, String userId,
                                                   DimensionState previousState,
                                                   String conversationId,
                                                   List<SkillRoutingMetadata> active) {
        if (conversationId == null) {
            return null;
        }
        // C1: 快照存在 (TTL 30min, 会话隔离, 复用 v2 查询口)
        LastDirectExec last = lastExec(userId, conversationId);
        if (last == null) {
            return null;
        }
        // C4c: 超长问题大概率是新问题, 保守回退
        if (question.length() > FOLLOWUP_MAX_QUESTION_LEN) {
            return null;
        }
        // D1 拍板: domain 命中 = 领域点名 (漏斗第 2 层), 不是纯维度追问 → LLM
        if (hitsAnyDomainTag(active, question)) {
            return null;
        }
        // C4a: 显式点名其它 skill → 不是追问 (selector 空说明点的不是快照 skill 或没配词条)
        String normalized = SkillTermMatcher.normalize(question);
        for (SkillRoutingMetadata m : active) {
            String name = m.skillName();
            if (name != null && !name.isBlank() && !name.equals(last.skillName())
                    && normalized.contains(SkillTermMatcher.normalize(name))) {
                return null;
            }
        }
        // C4b: 新任务动词排除 (安全网) + D5 拍板: 对比类回退 LLM
        for (String word : FOLLOWUP_EXCLUDE_WORDS) {
            if (normalized.contains(SkillTermMatcher.normalize(word))) {
                return null;
            }
        }
        if (FOLLOWUP_COMPARE_PATTERN.matcher(normalized).find()) {
            return null;
        }
        // 快照 skill 元数据 + 权限 (与原链路同规)
        SkillRoutingMetadata top = active.stream()
                .filter(m -> m.skillName().equals(last.skillName()))
                .findFirst()
                .orElse(null);
        if (top == null || top.scriptId() == null) {
            return null;
        }
        if (!canUse(last.skillName(), userId)) {
            return null;
        }
        Map<String, String> mapping = parseParamMapping(top.paramMapping());
        if (mapping.isEmpty()) {
            return null;
        }

        // ① 本轮提取: 与 plan() 完全同序的管线复用 (方案 §4.2)
        DimensionState preview = dimensionStateManager.previewState(question, previousState);
        DimensionExtraction extraction = extract(preview, List.of(), last.skillName(),
                extractExtraDimensions(question));
        List<ParamSpec> schema = null;
        List<String> required = List.of();
        try {
            var entry = scriptRegistryMapper.selectByScriptId(top.scriptId());
            if (entry != null && entry.getParamsSchema() != null && !entry.getParamsSchema().isBlank()) {
                schema = parseSchema(entry.getParamsSchema());
                required = schema.stream().filter(ParamSpec::required).map(ParamSpec::name).toList();
            }
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: 追问层查 script_registry 失败 scriptId={}: {}",
                    top.scriptId(), e.getMessage());
        }
        LedgerTruthScan truthScan = applyLedgerTruthScan(extraction, question);
        extraction = truthScan.extraction();
        PersonScanOutcome personScan = applyPersonalDimensions(extraction, question, userId, conversationId);
        extraction = personScan.extraction();
        extraction = backfillDeptFromLedger(extraction, mapping, schema, required);
        DimensionExtraction preSuppression = extraction;
        extraction = applyReanchorSuppression(extraction, question, personScan, truthScan);

        // C3: 维度信号命中 (本轮提到的是维度) —— 只看问题新提及的信号, 不看 preview 状态
        // 继承值 (否则任何问题都"有维度"); 提不出信号 → 回退 LLM, 宁可漏不可错 (v1 教训)
        if (!hasDimensionSignal(question, personScan, truthScan, extraction.extraDimensions())) {
            return null;
        }
        // D3 拍板: 重锚抑制清空的细粒度维度, merge 时从快照基底删除
        Set<String> suppressedParamKeys =
                suppressedFineGrainedParams(preSuppression, extraction, mapping);

        // 时间家族合并裁决 (bug 2026/11/05): buildParams 只看本轮提取, 追问「三部的呢」会被
        // 装配成「默认在建版本」—— ①顶掉快照的显式版本 (「10月研发周期」→「三部的呢」变成
        // 10/11/12月), ②与快照继承的季度同时传给脚本 (破坏 2026/10/21 时间二选一口径)。
        // 合并视图规则: 快照已带任一时间家族 且 本轮未重新提及时间 → 两个家族 dim 键整体
        // 不进 round params、不补默认, 由 merge 从快照继承; 本轮显式重锚某家族 → 快照中
        // 败者家族参数从 merge 结果删除 (口径: 用户重新锚定时间)。
        boolean roundVersionExplicit = extraction.versionPlan() != null
                && !extraction.versionPlan().isEmpty();
        boolean roundQuarterExplicit = extraction.vestQuarter() != null
                && !extraction.vestQuarter().isEmpty();
        boolean roundAnchors = !extraction.extraDimensions()
                .getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of()).isEmpty();
        Set<String> baseVersionParams = timeFamilyParams(last.params(), mapping, "versionPlan");
        Set<String> baseQuarterParams = timeFamilyParams(last.params(), mapping, "vestQuarter");
        Set<String> roundSuppressDims = Set.of();
        Set<String> timeReanchorDeletes = Set.of();
        if (!baseVersionParams.isEmpty() || !baseQuarterParams.isEmpty()) {
            if (!roundVersionExplicit && !roundQuarterExplicit && !roundAnchors) {
                roundSuppressDims = Set.of("versionPlan", "versionPlan.start", "versionPlan.end",
                        "vestQuarter", "vestQuarter.start", "vestQuarter.end");
            } else if (roundVersionExplicit && !roundQuarterExplicit && !roundAnchors
                    && !baseQuarterParams.isEmpty()) {
                timeReanchorDeletes = baseQuarterParams;
            } else if (roundQuarterExplicit && !roundVersionExplicit && !roundAnchors
                    && !baseVersionParams.isEmpty()) {
                timeReanchorDeletes = baseVersionParams;
            } else if (roundAnchors) {
                Set<String> both = new LinkedHashSet<>(baseVersionParams);
                both.addAll(baseQuarterParams);
                timeReanchorDeletes = both;
            }
        }
        suppressedParamKeys = new LinkedHashSet<>(suppressedParamKeys);
        suppressedParamKeys.addAll(timeReanchorDeletes);

        // 同级维度消解 (2026/11/06 方案 §3): 本轮动态键提及某维度家族且消解后无值
        // (含形态③ preview 继承即丢, D3 diff 盲区) → 快照该家族参数删除;
        // 值重提保留 (extraction 家族非空 → 不删, §3.1)。
        // 无值家族同时进 roundSuppressDims: PEER 级 preview 无条件继承 departments,
        // deptName 残留会进本轮 buildParams, 不抑制则消解只删快照删不掉本轮值。
        Set<String> valuelessDims = dimensionMentionedValuelessDims(extraction, question);
        if (!valuelessDims.isEmpty()) {
            Set<String> withFamilySuppress = new LinkedHashSet<>(roundSuppressDims);
            withFamilySuppress.addAll(valuelessDims);
            roundSuppressDims = withFamilySuppress;
            suppressedParamKeys.addAll(mappingParamsForDims(valuelessDims, mapping));
        }

        // ② 时间歧义锚点反问 (与原链路同构, 反问优于带错参数执行)
        List<String> trAnchors = extraction.extraDimensions()
                .getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of());
        String ambiguous = firstAmbiguousAnchor(trAnchors);
        if (ambiguous != null) {
            List<String> kept = trAnchors.stream()
                    .filter(a -> !TimeRangeResolver.isAmbiguousAnchor(a)).toList();
            Map<String, Object> preParams = mergeSnapshotParams(last.params(),
                    buildParams(mapping, schema, withTimeRangeAnchors(extraction, kept),
                            roundSuppressDims),
                    suppressedParamKeys, null);
            preParams = stripGranularityConflicts(preParams, mapping, extraction);
            String key = sessionKey(userId, conversationId);
            pending.put(key, new PendingDirectExec(last.skillName(), top.scriptId(), mapping,
                    schema, preParams, List.of(TimeRangeResolver.RESERVED_KEY + "@" + ambiguous),
                    System.currentTimeMillis(), trAnchors));
            log.info("DirectSkillExecutor: 追问层 skill {} 时间锚点歧义 {} → 反问 (pending {})",
                    last.skillName(), ambiguous, key);
            return new DirectExecutionPlan(extraction, last.skillName(), top.scriptId(), preParams,
                    List.of(labelFor(TimeRangeResolver.RESERVED_KEY)),
                    TimeRangeResolver.ambiguityAskPrompt(ambiguous));
        }

        Map<String, Object> merged = mergeSnapshotParams(last.params(),
                buildParams(mapping, schema, extraction, roundSuppressDims),
                suppressedParamKeys, null);
        // 下钻粒度冲突消解 (2026/11/06 E2E 拍板): 细粒度家族有值 → 快照继承的粒度参数删除
        merged = stripGranularityConflicts(merged, mapping, extraction);
        // 「分布」触发默认下钻一级 (2026-11-09 方案): 必须在 strip 之后 (方案 §3.4)
        merged = applyDistributionDrillDown(merged, mapping, schema, extraction, question);
        // 产品线×统计组下钻展开 (2026/11/19 方案 §4.3): 必须在分布下钻之后; 次级触发 (方案 A)
        // 在此兜住追问轮 productLine 重提时继承的脏 group 清单
        merged = expandProductLineToGroups(merged, mapping, schema, required, extraction);

        // 人名重名反问 (与原链路同构, 单 pending 口径: 时间歧义优先)
        if (personScan.ambiguousName() != null) {
            String key = sessionKey(userId, conversationId);
            pending.put(key, new PendingDirectExec(last.skillName(), top.scriptId(), mapping,
                    schema, merged, List.of(PERSON_MARKER_PREFIX + personScan.ambiguousName()),
                    System.currentTimeMillis(), null, personScan.candidates()));
            log.info("DirectSkillExecutor: 追问层 skill {} 人名 {} 重名 {} 选 → 反问 (pending {})",
                    last.skillName(), personScan.ambiguousName(),
                    personScan.candidates().size(), key);
            return new DirectExecutionPlan(extraction, last.skillName(), top.scriptId(), merged,
                    List.of(labelFor("perNo")),
                    personAskMessage(personScan.ambiguousName(), personScan.candidates()));
        }

        // ③ 必填缺失: mapping 内 → 反问补参 (与原链路一致); mapping 外 → 回退 LLM
        List<String> missingKeys = new ArrayList<>();
        for (String req : required) {
            if (merged.containsKey(req)) {
                continue;
            }
            String dimKey = mapping.get(req);
            if (dimKey == null) {
                log.info("DirectSkillExecutor: 追问层必填参数 {} 无维度语义 (skill={}), 回退 LLM",
                        req, last.skillName());
                return null;
            }
            if (!missingKeys.contains(dimKey)) {
                missingKeys.add(dimKey);
            }
        }
        if (!missingKeys.isEmpty()) {
            String key = sessionKey(userId, conversationId);
            pending.put(key, pendingOf(last.skillName(), top.scriptId(), mapping, schema,
                    merged, missingKeys, List.of()));
            log.info("DirectSkillExecutor: 追问层 skill {} 缺必填维度 {} → 反问补参 (pending {})",
                    last.skillName(), missingKeys, key);
            return new DirectExecutionPlan(extraction, last.skillName(), top.scriptId(), merged,
                    List.of(labelFor(missingKeys.get(0))));
        }
        log.info("DirectSkillExecutor: 追问层直接执行 skill={} scriptId={} params={} (本轮替换+未提及继承, 追问方案 §4)",
                last.skillName(), top.scriptId(), merged);
        recordLastExec(question, userId, conversationId, last.skillName(), top.scriptId(), merged);
        return new DirectExecutionPlan(extraction, last.skillName(), top.scriptId(), merged);
    }

    /** C3 动态键信号白名单 (2026-11-05 拍板; 2026-11-06 D5 拍板 dimension 入白名单):
     *  仅语义上是「维度形态」的键 —— 默认三个保留键 (下钻粒度词/统计维度词/时间范围锚点;
     *  上级组织键 orgName 已于 2026/11/06 整体移除)。自定义动态键 (qGate/transferTimes 等传参型)
     *  不算维度信号, 防止「XX的呢」被拉进追问层后按快照原参数重跑 (问东答西)。
     *  可经 harness.a2a.skill-direct-exec.followup-signal-keys (逗号分隔) 覆盖, 纯后端配置
     *  避免业务人员误配 (2026-11-05 选型 B)。 */
    private Set<String> followupSignalKeys = Set.of(
            DRILL_DOWN_KEY, STAT_DIMENSION_KEY, TimeRangeResolver.RESERVED_KEY);

    /** 生产经 V2SkillConfig 注入 (逗号分隔配置原样传入); 空白/全空项回退字段默认值 (三个保留键)。 */
    public DirectSkillExecutor setFollowupSignalKeys(String csv) {
        if (csv != null && !csv.isBlank()) {
            Set<String> parsed = new LinkedHashSet<>();
            for (String token : csv.split(",")) {
                String key = token.trim();
                if (!key.isEmpty()) {
                    parsed.add(key);
                }
            }
            if (!parsed.isEmpty()) {
                this.followupSignalKeys = Set.copyOf(parsed);
            }
        }
        return this;
    }

    /** C3: 问题新提及维度信号 (追问方案 §4.1)。只看问题派生的信号 —— 规则分析显式维度 /
     *  别名歧义 / 动态键词表 (仅白名单: drillDown/dimension/timeRange, 下钻追问「各个组呢」
     *  与「的组呢」靠它) / 指代词 / 人名与角色 / 台账真值扫描; 不看 preview 状态继承值。 */
    private boolean hasDimensionSignal(String question, PersonScanOutcome personScan,
                                       LedgerTruthScan truthScan,
                                       Map<String, List<String>> extraDimensions) {
        QuestionAnalysis analysis = dimensionStateManager.analyzeQuestionRuleBased(question);
        if (analysis != null) {
            var explicit = analysis.getExplicitDimensions();
            if (explicit != null && explicit.hasAnyDimension()) {
                return true;
            }
            if (analysis.getAmbiguousAliases() != null && !analysis.getAmbiguousAliases().isEmpty()) {
                return true;
            }
        }
        if (extraDimensions != null) {
            for (String signalKey : followupSignalKeys) {
                List<String> values = extraDimensions.get(signalKey);
                if (values != null && !values.isEmpty()) {
                    return true;
                }
            }
        }
        if (FOLLOWUP_REF_PATTERN.matcher(question).find()) {
            return true;
        }
        // 「分布」触发词本身构成追问信号 (2026-11-09 分布默认下钻方案, E2E bug:
        // 「分布情况呢?」零其他信号 → 回退 LLM 丢快照继承+默认下钻)。纯继承追问轮
        // 语义 = 对上轮口径要分布视图, 入追问轨后由 applyDistributionDrillDown 补默认粒度。
        // 不入 followupSignalKeys (那是动态键白名单, 分布不是维度键)。
        if (question != null && question.contains(DISTRIBUTION_TRIGGER)) {
            return true;
        }
        if (personScan != null && (!personScan.scannedNames().isEmpty()
                || !personScan.explicitRoles().isEmpty() || personScan.personal().anyHit())) {
            return true;
        }
        return truthScan != null && (truthScan.groupHit() || truthScan.appHit()
                || truthScan.productLineHit());
    }

    /** D3: 重锚抑制清空的细粒度维度 → 对应 param 名集合 (merge 时从快照基底删除)。 */
    private static Set<String> suppressedFineGrainedParams(DimensionExtraction before,
                                                           DimensionExtraction after,
                                                           Map<String, String> mapping) {
        Set<String> clearedDims = new LinkedHashSet<>();
        for (String dim : FINE_GRAINED_DIM_KEYS) {
            if (!fineGrainedValues(before, dim).isEmpty()
                    && fineGrainedValues(after, dim).isEmpty()) {
                clearedDims.add(dim);
            }
        }
        if (clearedDims.isEmpty()) {
            return Set.of();
        }
        Set<String> params = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (clearedDims.contains(e.getValue())) {
                params.add(e.getKey());
            }
        }
        return params;
    }

    private static List<String> fineGrainedValues(DimensionExtraction e, String dim) {
        return switch (dim) {
            case "groupName" -> e.groupName();
            case "appName" -> e.appName();
            case "productLine" -> e.productLine();
            case "perName" -> e.perName();
            case "perNo" -> e.perNo();
            case "perRole" -> e.perRole();
            default -> List.of();
        };
    }

    /** params 中经 mapping 反查属于指定时间家族 (versionPlan/vestQuarter, 含 .start/.end)
     *  的参数名集合 (追问层时间家族合并裁决用)。 */
    private static Set<String> timeFamilyParams(Map<String, Object> params,
                                                Map<String, String> mapping, String family) {
        Set<String> out = new LinkedHashSet<>();
        for (String p : params.keySet()) {
            String dim = mapping.get(p);
            if (dim != null && (dim.equals(family) || dim.startsWith(family + "."))) {
                out.add(p);
            }
        }
        return out;
    }

    /** 维度家族映射仓储 (D1 拍板 dimension_family_config); 单测缺省 null → 消解 fail-safe 跳过。 */
    private volatile com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository familyConfigRepository;

    /** 下钻粒度冲突消解 (2026/11/06 E2E 拍板) 触发全局清空的细粒度家族: 下钻链
     *  部门→应用/统计组/产品线→人 —— 应用/组/产品线/人任一有具体值 → drillDown/dimension
     *  粒度参数需为空 (规则2/3); 部门不在此列 (规则1: 部门值不禁止粒度下钻, 部门×部门维度
     *  的同家族冲突走 dimension_family_config 同口径判定); 需求项/项目编号非下钻链家族不纳入。 */
    private static final Set<String> DRILL_CONFLICT_FINE_DIMS = Set.of(
            "groupName", "appName", "productLine", "perName", "perNo", "perRole");

    /** 生产经 V2SkillConfig 注入; 缺省 null 时家族消解 fail-safe 不删 (宁漏勿错)。 */
    public DirectSkillExecutor setFamilyConfigRepository(
            com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository familyConfigRepository) {
        this.familyConfigRepository = familyConfigRepository;
        return this;
    }

    /** 家族映射读表 (D1 拍板 dimension_family_config): value → family 列表。fail-safe ——
     *  bean 缺失/读失败/空表 → 空映射, 消解不删任何参数 (宁漏勿错)。 */
    private Map<String, List<String>> loadFamilyConfig() {
        com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository repo = familyConfigRepository;
        if (repo == null) {
            return Map.of();
        }
        try {
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (com.agentscopea2a.v2.dimension.DimensionFamilyConfig row : repo.findAllEnabled()) {
                List<String> families = new ArrayList<>();
                for (String f : row.family().split(",")) {
                    String trimmed = f.trim();
                    if (!trimmed.isEmpty()) {
                        families.add(trimmed);
                    }
                }
                if (!families.isEmpty()) {
                    out.put(row.value(), List.copyOf(families));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: 读取 dimension_family_config 失败, 家族消解跳过: {}", e.getMessage());
            return Map.of();
        }
    }

    /** 同级维度消解 (2026/11/06 方案 §3): 本轮动态键提及某维度家族且消解后无值
     *  (含 preview 继承阶段即丢的形态③, D3 diff 盲区) → 快照该家族参数删除。
     *  值重提保留: extraction 家族非空 (显式重提/L2 保留) → 不删;
     *  部门家族例外用问题派生口径 (D2 拍板, preview 无条件继承 departments 终态失真)。 */
    private Set<String> dimensionMentionedValuelessDims(DimensionExtraction extraction,
                                                        String question) {
        Map<String, List<String>> familyMap = loadFamilyConfig();
        Set<String> mentionedDims = new LinkedHashSet<>();
        for (String signalKey : List.of(DRILL_DOWN_KEY, STAT_DIMENSION_KEY)) {
            for (String value : extraction.extraDimensions().getOrDefault(signalKey, List.of())) {
                List<String> family = familyMap.get(value);
                if (family != null) {
                    mentionedDims.addAll(family);
                }
            }
        }
        if (mentionedDims.isEmpty()) {
            return Set.of();
        }
        Set<String> valueless = new LinkedHashSet<>();
        for (String dim : mentionedDims) {
            boolean hasValue = "deptName".equals(dim)
                    ? questionMentionsDeptExplicitly(question)
                    : !fineGrainedValues(extraction, dim).isEmpty();
            if (!hasValue) {
                valueless.add(dim);
            }
        }
        return valueless;
    }

    /** 消解维度集合 → 该 skill param_mapping 内的参数名集合 (D3 同款反查循环;
     *  mapping 外参数不受影响)。 */
    private static Set<String> mappingParamsForDims(Set<String> dims, Map<String, String> mapping) {
        if (dims.isEmpty()) {
            return Set.of();
        }
        Set<String> params = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (e.getValue() != null && dims.contains(e.getValue())) {
                params.add(e.getKey());
            }
        }
        return params;
    }

    /** D2 (同级维度消解方案 §7): 部门家族「无值」判定用问题派生口径 —— PEER 级 preview
     *  无条件继承 departments, extraction 终态分不清「本轮说的」vs「继承残留」。
     *  仅看规则分析的显式部门 (词表/结构化), 不看状态继承。 */
    private boolean questionMentionsDeptExplicitly(String question) {
        QuestionAnalysis analysis = dimensionStateManager.analyzeQuestionRuleBased(question);
        return analysis != null && analysis.getExplicitDimensions() != null
                && analysis.getExplicitDimensions().getDepartments() != null
                && !analysis.getExplicitDimensions().getDepartments().isEmpty();
    }

    /** 下钻粒度冲突消解 (2026/11/06 E2E 拍板, 下钻链 部门→应用/统计组/产品线→人):
     *  规则2/3 —— 合并视图上细粒度家族 (DRILL_CONFLICT_FINE_DIMS) 任一有值 →
     *  drillDown/dimension 粒度参数需为空; 规则1补充 —— 同家族冲突 (如 部门值×部门维度)
     *  走 dimension_family_config: 粒度值所属家族的参数有值 → 删该粒度参数。
     *  D1 豁免: 本轮 extraction 显式重提该粒度键 → 保留 (追问轮「信贷核心组每个人的呢」)。
     *  D2 两端一致: plan() 与追问层同调本方法 (plan() 粒度键恒为本轮显式提及, 豁免恒成立,
     *  口径对称 + §3.5 快照兜底防御)。fail-safe: 粒度值不在家族映射内 → 不删 (宁漏勿错)。 */
    private Map<String, Object> stripGranularityConflicts(Map<String, Object> params,
                                                          Map<String, String> mapping,
                                                          DimensionExtraction extraction) {
        if (params == null || params.isEmpty() || mapping.isEmpty()) {
            return params;
        }
        Map<String, Object> granularity = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (DRILL_DOWN_KEY.equals(e.getValue()) || STAT_DIMENSION_KEY.equals(e.getValue())) {
                Object v = params.get(e.getKey());
                if (hasNonEmptyValue(v)) {
                    granularity.put(e.getKey(), v);
                }
            }
        }
        if (granularity.isEmpty()) {
            return params;
        }
        Set<String> exempt = new LinkedHashSet<>();
        for (String p : granularity.keySet()) {
            if (!extraction.extraDimensions().getOrDefault(mapping.get(p), List.of()).isEmpty()) {
                exempt.add(p);
            }
        }
        Set<String> remove = new LinkedHashSet<>();
        boolean fineValuePresent = false;
        for (String dim : DRILL_CONFLICT_FINE_DIMS) {
            if (dimHasValue(dim, params, mapping, extraction)) {
                fineValuePresent = true;
                break;
            }
        }
        if (fineValuePresent) {
            remove.addAll(granularity.keySet());
        } else {
            Map<String, List<String>> familyMap = loadFamilyConfig();
            for (Map.Entry<String, Object> e : granularity.entrySet()) {
                boolean conflict = false;
                for (String value : valueList(e.getValue())) {
                    List<String> families = familyMap.get(value);
                    if (families == null) {
                        continue;
                    }
                    for (String family : families) {
                        if (dimHasValue(family, params, mapping, extraction)) {
                            conflict = true;
                            break;
                        }
                    }
                    if (conflict) {
                        break;
                    }
                }
                if (conflict) {
                    remove.add(e.getKey());
                }
            }
        }
        remove.removeAll(exempt);
        if (remove.isEmpty()) {
            return params;
        }
        Map<String, Object> out = new LinkedHashMap<>(params);
        out.keySet().removeAll(remove);
        log.info("DirectSkillExecutor: 下钻粒度冲突消解 删除参数 {} (细粒度值={}, 豁免保留={})",
                remove, fineValuePresent, exempt);
        return out;
    }

    // ==================== 「分布」默认下钻 (docs/202611/分布触发默认下钻一级方案.md) ====================

    /** P5 拍板: 触发词 contains 匹配, 「分布式」误伤接受不加排除词。 */
    static final String DISTRIBUTION_TRIGGER = "分布";

    /** 下钻链默认值 (P1/P2 拍板, 链 部门→应用/组/产品线→人 与 DRILL_CONFLICT_FINE_DIMS 同轴;
     *  2026/11/09 拍板修订: 部门默认由「应用」改「统计组/groupName」):
     *  链上最深有值 family → 默认粒度值; 人 (perName/perNo/perRole) 是链底不在表内即不补。
     *  值取所属词表标准值 —— drillDown 用「X维度」形态词, dimension (STAT_DIMENSION_KEY)
     *  用双词表收敛 seed 的「统计组/人员」形态词 (同 dimension_family_config seed)。
     *  杭研不在表内 (P4 拍板: 不特判, 脚本默认逻辑已下钻到部门维度)。 */
    private static final Map<String, String> DRILL_DEFAULT_BY_DRILLDOWN = Map.of(
            "deptName", "组维度",
            "groupName", "个人维度",
            "appName", "个人维度",
            "productLine", "个人维度");
    private static final Map<String, String> DRILL_DEFAULT_BY_DIMENSION = Map.of(
            "deptName", "统计组",
            "groupName", "人员",
            "appName", "人员",
            "productLine", "人员");

    /** P6 拍板: 「分布」默认下钻开关, 默认 true; 纯后端配置便于内网灰度回退。 */
    private volatile boolean distributionDrillEnabled = true;

    public DirectSkillExecutor setDistributionDrillEnabled(boolean distributionDrillEnabled) {
        this.distributionDrillEnabled = distributionDrillEnabled;
        return this;
    }

    /** 「分布」触发默认下钻一级 (2026-11-09 方案 §3): 问题含「分布」且该 skill 配置了粒度参数
     *  (drillDown/dimension 二选一, 拍板确认脚本一般仅用其一) 且该参数无值时, 按链上最深
     *  有值维度 (P2 拍板) 补默认粒度值 —— dept→应用, 组/应用/产品线→人; 人有值=链底不补;
     *  零维度锚点不补; 杭研不特判 (P4)。
     *  调用位置必须在 stripGranularityConflicts 之后: 组/应用/产品线有值时 strip 规则2/3
     *  会清掉显式/继承粒度参数, 本方法随后补默认人维度是「分布」语义下的有意例外
     *  (问句焦点已是该细粒度, 分布默认按其下一级展开); 人有值时本方法不补, 口径仍一致。 */
    private Map<String, Object> applyDistributionDrillDown(Map<String, Object> params,
            Map<String, String> mapping, List<ParamSpec> schema,
            DimensionExtraction extraction, String question) {
        if (!distributionDrillEnabled || params == null || mapping.isEmpty()
                || question == null || !question.contains(DISTRIBUTION_TRIGGER)) {
            return params;
        }
        String granularityParam = null;
        String granularityDim = null;
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (DRILL_DOWN_KEY.equals(e.getValue()) || STAT_DIMENSION_KEY.equals(e.getValue())) {
                granularityParam = e.getKey();
                granularityDim = e.getValue();
                break;
            }
        }
        // 用户显式粒度词词表命中 (或 strip 后仍存活的继承值) 优先, 不覆盖;
        // params_schema 白名单外不传 (同 buildParams 口径: mapping 配了粒度键但 schema
        // 未声明 → 脚本不收该参数, 补了也是死参数)
        final String granularityParamFinal = granularityParam;
        if (granularityParam == null || hasNonEmptyValue(params.get(granularityParam))
                || (schema != null && schema.stream()
                        .noneMatch(s -> granularityParamFinal.equals(s.name())))) {
            return params;
        }
        Map<String, String> defaults = STAT_DIMENSION_KEY.equals(granularityDim)
                ? DRILL_DEFAULT_BY_DIMENSION : DRILL_DEFAULT_BY_DRILLDOWN;
        String deepest = null;
        for (String dim : List.of("perName", "perNo", "perRole",
                "groupName", "appName", "productLine", "deptName")) {
            if (dimHasValue(dim, params, mapping, extraction)) {
                deepest = dim;
                break;
            }
        }
        if (deepest == null) {
            return params; // 零维度锚点 (触发条件⑤反面) 不补
        }
        String defaultValue = defaults.get(deepest);
        if (defaultValue == null) {
            return params;
        }
        Map<String, Object> out = new LinkedHashMap<>(params);
        // params_schema 保形 (array→List, 单值→String, 同 buildParams shapeValue 口径)
        out.put(granularityParam, shapeValue(granularityParam, schema, List.of(defaultValue)));
        log.info("DirectSkillExecutor: 「分布」触发默认下钻一级 {}=[{}] (链上最深有值维度={})",
                granularityParam, defaultValue, deepest);
        return out;
    }

    // ==================== 产品线×统计组下钻展开 (docs/202611/产品线统计组下钻展开方案.md) ====================

    /** 组级形态词 (词表收敛 seed 标准值, 2026/11/19 方案 §4.2): dimension 键的「统计组」与
     *  drillDown 键的「组维度」, 词表收敛保证命中值必为标准形态, 字面匹配即可。 */
    static final String GROUP_DIMENSION_WORD = "统计组";
    static final String GROUP_DRILLDOWN_WORD = "组维度";

    /** 灰度开关 (2026/11/19 方案 §4.4), 默认关; 纯后端配置便于内网灰度回退。 */
    private volatile boolean productLineGroupExpandEnabled = false;

    public DirectSkillExecutor setProductLineGroupExpandEnabled(boolean productLineGroupExpandEnabled) {
        this.productLineGroupExpandEnabled = productLineGroupExpandEnabled;
        return this;
    }

    /** PL-8 F-ND 禁折叠仲裁读取口 (Doc 2 §3.4; Router 只读, 开关 null 不可达——boolean 恒有值)。 */
    public boolean isProductLineGroupExpandEnabled() {
        return productLineGroupExpandEnabled;
    }

    /** 产品线×统计组下钻展开 (2026/11/19 方案 §4.2): 产品线有具体值且粒度参数值为组级形态词
     *  (dimension=统计组 / drillDown=组维度) 时, 查台账 Q9 把部门×产品线下全部统计组展开进
     *  group 参数, 并移除粒度参数与 productLine 参数 (§1.2: productLine/dimension 应为空)。
     *  次级触发 (方案 A, 追问轮): 本轮重提产品线、未提组名/粒度词, 且 group 值来自快照继承 →
     *  同样展开并覆盖, 防「普惠金融各组→那房贷的呢」脏继承。
     *  调用位置必须在 applyDistributionDrillDown 之后 (方案 §4.3, 否则组级+人级双重下钻);
     *  deptName 必输且缺席时不展开 (等补参轮带部门重算, consumePending 补参完成处再调本方法);
     *  任何前置不满足/台账失败/查无 → 原参数返回 (宁漏勿错, fail-open)。 */
    private Map<String, Object> expandProductLineToGroups(Map<String, Object> params,
            Map<String, String> mapping, List<ParamSpec> schema, List<String> required,
            DimensionExtraction extraction) {
        if (!productLineGroupExpandEnabled || params == null || params.isEmpty() || mapping.isEmpty()) {
            return params;
        }
        String groupParam = null;
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if ("groupName".equals(e.getValue())) {
                groupParam = e.getKey();
                break;
            }
        }
        if (groupParam == null) {
            return params;
        }
        final String groupParamFinal = groupParam;
        if (schema != null && schema.stream()
                .noneMatch(s -> groupParamFinal.equals(s.name()))) {
            return params;
        }
        List<String> productLines = dimensionValues("productLine", params, mapping, extraction);
        if (productLines.isEmpty()) {
            return params;
        }
        if (deptRequiredAndMissing(mapping, required, params)) {
            log.info("DirectSkillExecutor: 产品线下钻展开跳过 (部门必输且缺席, 等补参轮重算)");
            return params;
        }
        boolean groupValuePresent = hasNonEmptyValue(params.get(groupParam));
        boolean groupWord = false;
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (DRILL_DOWN_KEY.equals(e.getValue()) || STAT_DIMENSION_KEY.equals(e.getValue())) {
                List<String> vals = valueList(params.get(e.getKey()));
                if (vals.contains(GROUP_DIMENSION_WORD) || vals.contains(GROUP_DRILLDOWN_WORD)) {
                    groupWord = true;
                    break;
                }
            }
        }
        boolean granularityTypedThisRound =
                !extraction.extraDimensions().getOrDefault(DRILL_DOWN_KEY, List.of()).isEmpty()
                || !extraction.extraDimensions().getOrDefault(STAT_DIMENSION_KEY, List.of()).isEmpty();
        boolean primary = groupWord && !groupValuePresent;
        boolean secondary = !groupWord && !granularityTypedThisRound && groupValuePresent
                && !extraction.productLine().isEmpty() && extraction.groupName().isEmpty();
        if (!primary && !secondary) {
            return params;
        }
        var resolver = personalResolverProvider == null ? null
                : personalResolverProvider.getIfAvailable();
        var ledger = resolver == null ? null : resolver.ledgerRepository();
        if (ledger == null) {
            return params;
        }
        List<String> depts = dimensionValues("deptName", params, mapping, extraction);
        List<String> groups = ledger.groupsByDeptAndProductLine(depts, productLines);
        if (groups.isEmpty()) {
            log.info("DirectSkillExecutor: 产品线下钻展开跳过 (台账查无/失败, depts={}, productLines={})",
                    depts, productLines);
            return params;
        }
        Map<String, Object> out = new LinkedHashMap<>(params);
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (DRILL_DOWN_KEY.equals(e.getValue()) || STAT_DIMENSION_KEY.equals(e.getValue())
                    || "productLine".equals(e.getValue())) {
                out.remove(e.getKey());
            }
        }
        out.put(groupParam, shapeValue(groupParam, schema, groups));
        log.info("DirectSkillExecutor: 产品线下钻展开 group={} 个 (depts={}, productLines={}, 主触发={})",
                groups.size(), depts, productLines, primary);
        return out;
    }

    /** 维度在合并视图 (extraction 本轮值 + params 映射参数) 上的全部值, 保序去重。 */
    private static List<String> dimensionValues(String dim, Map<String, Object> params,
                                                Map<String, String> mapping,
                                                DimensionExtraction extraction) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if ("deptName".equals(dim)) {
            out.addAll(extraction.deptName());
        } else {
            out.addAll(fineGrainedValues(extraction, dim));
        }
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (dim.equals(e.getValue())) {
                out.addAll(valueList(params.get(e.getKey())));
            }
        }
        return List.copyOf(out);
    }

    /** deptName 参数必输 (required 含 mapping 参数名) 且当前无值 → true; required 为 null
     *  (补参轮完成路径, 必填已齐) 不约束。 */
    private static boolean deptRequiredAndMissing(Map<String, String> mapping,
                                                  List<String> required,
                                                  Map<String, Object> params) {
        if (required == null) {
            return false;
        }
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if ("deptName".equals(e.getValue()) && required.contains(e.getKey())) {
                return !hasNonEmptyValue(params.get(e.getKey()));
            }
        }
        return false;
    }

    /** 维度在合并视图上是否有值: extraction 本轮值 或 params 内映射到该维度的参数非空。 */
    private static boolean dimHasValue(String dim, Map<String, Object> params,
                                       Map<String, String> mapping, DimensionExtraction extraction) {
        if ("deptName".equals(dim) ? !extraction.deptName().isEmpty()
                : !fineGrainedValues(extraction, dim).isEmpty()) {
            return true;
        }
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            if (dim.equals(e.getValue()) && hasNonEmptyValue(params.get(e.getKey()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonEmptyValue(Object v) {
        if (v instanceof List<?> l) {
            return !l.isEmpty();
        }
        if (v instanceof String s) {
            return !s.isBlank();
        }
        return v != null;
    }

    private static List<String> valueList(Object v) {
        if (v instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object o : l) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
            return out;
        }
        if (v instanceof String s && !s.isBlank()) {
            return List.of(s);
        }
        return List.of();
    }

    /** 问题 contains 任一 active skill 的 domain_tags 词条 (2026/10/28 方案 §3.2)。
     *  归一化与 SkillVectorIndexVisibilityFilter.matchedDomains / selector.matchedTags 同语义
     *  (normalize+contains), 改一边必须同步另一边; 只依赖已取出的 active 列表, 零额外查询。 */
    private static boolean hitsAnyDomainTag(List<SkillRoutingMetadata> active, String question) {
        String normalized = SkillTermMatcher.normalize(question);
        if (normalized.isEmpty()) {
            return false;
        }
        for (SkillRoutingMetadata entry : active) {
            if (entry.domainTags() == null) {
                continue;
            }
            for (String tag : entry.domainTags()) {
                if (tag != null && !tag.isBlank()
                        && normalized.contains(SkillTermMatcher.normalize(tag))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** param_mapping → params 装配 (plan 与歧义补参轮共用): 白名单外不传, 缺值走 defaultTimeValues,
     *  形状按 schema 类型定 (direct-exec-param-type-plan.md §2.2)。 */
    private Map<String, Object> buildParams(Map<String, String> mapping, List<ParamSpec> schema,
                                            DimensionExtraction extraction) {
        return buildParams(mapping, schema, extraction, Set.of());
    }

    /** 追问层重载: 额外按 dim 键整体抑制 (时间家族合并裁决, 见 planFollowupDirect)。 */
    private Map<String, Object> buildParams(Map<String, String> mapping, List<ParamSpec> schema,
                                            DimensionExtraction extraction,
                                            Set<String> extraSuppressedDims) {
        Set<String> suppressedKeys = new LinkedHashSet<>(timeFamilyLoserKeys(mapping, extraction));
        suppressedKeys.addAll(extraSuppressedDims);
        boolean skipDefaultTime = requirementWithoutExplicitTime(extraction);
        Map<String, Object> params = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : mapping.entrySet()) {
            String param = e.getKey();
            if (schema != null && schema.stream().noneMatch(s -> param.equals(s.name()))) {
                continue; // params_schema 白名单外不传
            }
            if (suppressedKeys.contains(e.getValue())) {
                continue; // 双时间键脚本的时间二选一败者 (2026/10/21 规则)
            }
            List<String> values = valuesFor(extraction, e.getValue());
            if (values.isEmpty()) {
                // 锚点展开空 (近N月方案 F3B, 2026-11-11 拍板): 时间锚点解析失败不兜底默认
                // 在建版本, 留空 → 必填缺失走反问/回退 (未提及时间的问法仍走 defaultTimeValues)
                if (timeAnchorExpandFailed(extraction, e.getValue())) {
                    log.warn("DirectSkillExecutor: 时间锚点 {} 展开失败 (param={}), "
                            + "不兜底默认在建版本, 交由必填缺失反问", e.getValue(), e.getKey());
                    continue;
                }
                List<String> fallback = skipDefaultTime ? List.of() : defaultTimeValues(e.getValue());
                if (fallback.isEmpty()) {
                    continue;
                }
                values = fallback;
            }
            params.put(param, shapeValue(param, schema, values));
        }
        return params;
    }

    /**
     * 时间锚点展开空判定 (近N月方案 F3B): 提取层对 versionPlan/vestQuarter 给过锚点值
     * (LAST:nV/THIS_V/THIS_Q 等) 但执行期展开结果为空 → 解析失败, 不得用在建版本默认值
     * 静默顶替 (否则"近N个"的 n 被吞)。vestQuarter 为空时按版本锚点同源判定 (季度派生自版本)。
     */
    private static boolean timeAnchorExpandFailed(DimensionExtraction extraction, String key) {
        if (!"versionPlan".equals(key) && !"vestQuarter".equals(key)) {
            return false;
        }
        List<String> raw = extraction.versionPlan() == null ? List.of() : extraction.versionPlan();
        boolean hasAnchor = raw.stream()
                .anyMatch(com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver::isAnchor);
        if (!hasAnchor && "vestQuarter".equals(key)) {
            raw = extraction.vestQuarter() == null ? List.of() : extraction.vestQuarter();
            hasAnchor = raw.stream()
                    .anyMatch(com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver::isAnchor);
        }
        return hasAnchor;
    }

    /**
     * 特例 (2026/10/21 拍板, 2026/11/03 扩展项目编号): 问题包含需求项/需求子条目/项目编号
     * 且未显式提及版本计划/季度时, 不补默认在建版本 — 两个时间维度传给脚本的值为空
     * (精确编号脚本按编号全历史口径自查)。显式提及任一时间仍正常传该时间 (需求项+「12月版」→ 只传版本)。
     */
    private static boolean requirementWithoutExplicitTime(DimensionExtraction extraction) {
        boolean hasRequirement = (extraction.itemNo() != null && !extraction.itemNo().isEmpty())
                || (extraction.subItemNo() != null && !extraction.subItemNo().isEmpty())
                || (extraction.projectNo() != null && !extraction.projectNo().isEmpty());
        if (!hasRequirement) {
            return false;
        }
        boolean explicitTime =
                (extraction.versionPlan() != null && !extraction.versionPlan().isEmpty())
                        || (extraction.vestQuarter() != null && !extraction.vestQuarter().isEmpty());
        return !explicitTime;
    }

    /**
     * 时间二选一 (2026/10/21 拍板): 脚本同时支持版本计划与季度维度 (param_mapping 同时含
     * versionPlan 家族与 vestQuarter 家族, 含 .start/.end 后缀) 时, 按用户显式提及决定唯一
     * 胜者 — 显式提及季度 → 只传季度; 显式提及版本计划 (含在建版本锚点) → 只传版本;
     * 都未提及 → 默认在建版本计划。败者家族整体抑制, 防止「12月版」派生出季度一起传给脚本。
     * mapping 只映射单侧时间家族时不干预 (季度从版本派生的既有口径不变)。
     */
    private static Set<String> timeFamilyLoserKeys(Map<String, String> mapping,
                                                   DimensionExtraction extraction) {
        boolean hasVersionFamily = false;
        boolean hasQuarterFamily = false;
        for (String dimKey : mapping.values()) {
            if (dimKey.equals("versionPlan") || dimKey.startsWith("versionPlan.")) {
                hasVersionFamily = true;
            } else if (dimKey.equals("vestQuarter") || dimKey.startsWith("vestQuarter.")) {
                hasQuarterFamily = true;
            }
        }
        if (!hasVersionFamily || !hasQuarterFamily) {
            return Set.of();
        }
        boolean quarterExplicit = extraction.vestQuarter() != null && !extraction.vestQuarter().isEmpty();
        return quarterExplicit
                ? Set.of("versionPlan", "versionPlan.start", "versionPlan.end")
                : Set.of("vestQuarter", "vestQuarter.start", "vestQuarter.end");
    }

    /** 拍板①② (direct-exec-param-type-plan.md §4): schema 声明 type=array → 恒传 List 含单值;
     *  type=number/integer → 值转数值 (整数字符串→Long, 带小数→Double, 失败保底原字符串),
     *  单值标量 / 多值 List; 其余 (string/未声明/无 schema) 维持单值折叠, 不静默改变存量脚本契约。 */
    private static Object shapeValue(String param, List<ParamSpec> schema, List<String> values) {
        if (schema != null) {
            if (schema.stream().anyMatch(s -> param.equals(s.name()) && "array".equals(s.type()))) {
                return values;
            }
            if (schema.stream().anyMatch(s -> param.equals(s.name())
                    && ("number".equals(s.type()) || "integer".equals(s.type())))) {
                List<Object> converted = values.stream().map(DirectSkillExecutor::toNumberOrSelf).toList();
                return converted.size() == 1 ? converted.get(0) : converted;
            }
        }
        return values.size() == 1 ? values.get(0) : values;
    }

    /** "3"→3L, "3.5"→3.5, 其余原样返回 (值由提取层产出, 非法配置交脚本报错暴露, 仅 warn)。 */
    private static Object toNumberOrSelf(String value) {
        if (value != null && !value.isBlank()) {
            String t = value.trim();
            try {
                return Long.parseLong(t);
            } catch (NumberFormatException ignored) {
                // 非整数, 落小数解析
            }
            try {
                return Double.parseDouble(t);
            } catch (NumberFormatException ignored) {
                log.warn("shapeValue: number 型参数值无法转数值, 按原字符串传: {}", value);
            }
        }
        return value;
    }

    /** timeRange 锚点列表里的第一个歧义锚点 (保序), 无则 null。 */
    private static String firstAmbiguousAnchor(List<String> anchors) {
        if (anchors == null) {
            return null;
        }
        return anchors.stream()
                .filter(TimeRangeResolver::isAmbiguousAnchor)
                .findFirst().orElse(null);
    }

    /** 复制提取体, 仅替换 timeRange 锚点列表 (其余 extraDimensions 键保留)。 */
    private static DimensionExtraction withTimeRangeAnchors(DimensionExtraction extraction,
                                                            List<String> anchors) {
        Map<String, List<String>> extra = new LinkedHashMap<>(extraction.extraDimensions());
        if (anchors == null || anchors.isEmpty()) {
            extra.remove(TimeRangeResolver.RESERVED_KEY);
        } else {
            extra.put(TimeRangeResolver.RESERVED_KEY, List.copyOf(anchors));
        }
        return new DimensionExtraction(extraction.versionPlan(), extraction.vestQuarter(),
                extraction.deptName(), extraction.groupName(), extraction.appName(),
                extraction.productLine(), extraction.itemNo(), extraction.subItemNo(),
                extraction.projectNo(), extraction.perName(), extraction.perNo(),
                extraction.perRole(), extraction.metrics(), extraction.matchedSkill(), extra);
    }

    // ==================== S-9 加工信号注入 (Doc 2 §2.2/§10.4, 拍板①③④) ====================

    /**
     * 本轮问句的 S-9 加工信号扫描 (注入开关关 / 服务未装配 → 空表, NG-19 逐字节一致)。
     * 只收 binding 声明 supported 的信号 (未声明 = 无注入点, Router 侧 CF-2 另行判 PARTIAL);
     * 词表为 normalized 形态, 问句统一 SkillTermMatcher.normalize 后 indexOf 匹配。
     */
    private List<S9ShapeSignal> scanS9Signals(String question, String skillName) {
        S9ShapeConfigService svc = s9ShapeConfigService;
        if (!s9InjectionEnabled || svc == null || question == null || question.isBlank()) {
            return List.of();
        }
        try {
            String nq = SkillTermMatcher.normalize(question);
            if (nq.isBlank()) {
                return List.of();
            }
            List<S9ShapeSignal> out = new ArrayList<>();
            for (com.agentscopea2a.v2.router.S9Lexicon.Word w : svc.words()) {
                int idx = nq.indexOf(w.term());
                if (idx < 0) {
                    continue;
                }
                java.util.Optional<com.agentscopea2a.v2.router.S9Lexicon.Binding> b =
                        svc.binding(skillName, w.shapeType());
                if (b.isEmpty() || !b.get().supported()) {
                    continue;
                }
                out.add(new S9ShapeSignal(w.term(), w.shapeType().name(),
                        deriveS9Count(nq, idx + w.term().length())));
            }
            return out;
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: S-9 信号扫描失败 (fail-open 不注入): {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 词后数量修饰解析 (拍板④值推导): 阿拉伯数字 / 中文数字 (一两二...十), 无 → 默认 1
     * (「缺陷密度最高的部门」= Top1)。允许中间隔「的/之/前」等虚词 (「排名前5」→ 5)。
     */
    static int deriveS9Count(String normalizedQuestion, int fromIdx) {
        String rest = normalizedQuestion.substring(Math.min(fromIdx, normalizedQuestion.length()));
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^[\\s的之前]*([0-9]{1,3}|[一两二三四五六七八九十])").matcher(rest);
        if (m.find()) {
            String g = m.group(1);
            if (g != null && g.matches("[0-9]{1,3}")) {
                try {
                    return Integer.parseInt(g);
                } catch (NumberFormatException ignored) {
                    // 1-3 位数字理论不可达, 保底默认 1
                }
            } else if (g != null && !g.isEmpty()) {
                Integer cn = cnDigit(g.charAt(0));
                if (cn != null) {
                    return cn;
                }
            }
        }
        return 1;
    }

    private static Integer cnDigit(char c) {
        return switch (c) {
            case '一' -> 1;
            case '两', '二' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            case '十' -> 10;
            default -> null;
        };
    }

    /**
     * S-9 信号注入 (拍板①: 注入归属 param assembly, drillDown 同构位置): 信号命中且
     * binding 声明 supported 时, 值参数缺值则填 count (类型经 shapeValue 保形, number→数值/
     * array→List); 轴参数不注入 (mapping 循环从 extraction 填); 已有值不覆盖;
     * params_schema 白名单外不传 (同 buildParams 口径)。Router 禁改 Plan (§10.4)。
     */
    private Map<String, Object> applyS9Injection(Map<String, Object> params, List<ParamSpec> schema,
                                                 List<S9ShapeSignal> signals, String skillName) {
        S9ShapeConfigService svc = s9ShapeConfigService;
        if (!s9InjectionEnabled || svc == null || params == null
                || signals == null || signals.isEmpty()) {
            return params;
        }
        for (S9ShapeSignal sig : signals) {
            com.agentscopea2a.v2.router.ShapeType st;
            try {
                st = com.agentscopea2a.v2.router.ShapeType.valueOf(sig.shapeType());
            } catch (IllegalArgumentException e) {
                continue;
            }
            java.util.Optional<com.agentscopea2a.v2.router.S9Lexicon.Binding> b =
                    svc.binding(skillName, st);
            if (b.isEmpty() || !b.get().supported()) {
                continue;
            }
            String vp = b.get().valueParam();
            if (vp == null || vp.isBlank() || params.containsKey(vp)) {
                continue;
            }
            if (schema != null && schema.stream().noneMatch(s -> vp.equals(s.name()))) {
                log.info("DirectSkillExecutor: S-9 信号 {} 值参数 {} 不在 params_schema 白名单, 不注入",
                        sig.word(), vp);
                continue;
            }
            Object value = shapeValue(vp, schema, List.of(String.valueOf(sig.count())));
            params.put(vp, value);
            log.info("DirectSkillExecutor: S-9 注入 {}={} (word={} shape={} skill={})",
                    vp, value, sig.word(), sig.shapeType(), skillName);
        }
        return params;
    }

    /**
     * 补参轮: 消费 pending, 用本轮回答解析第一个缺失维度键的值 (previewState 只读 + 词表扫描,
     * 别名/同义词都在这层消化)。解析不出 → 丢弃 pending 返回 null (口径 4: 用户可能问了别的事);
     * 还有剩余缺失 → 继续反问下一个 (口径 3); 补齐 → 返回完整执行计划。
     */
    private DirectExecutionPlan consumePending(String question, String userId,
                                               DimensionState previousState, String conversationId) {
        String key = sessionKey(userId, conversationId);
        PendingDirectExec p = pending.get(key);
        if (p == null) {
            return null;
        }
        if (System.currentTimeMillis() - p.createdAt() > PENDING_TTL_MS) {
            pending.remove(key, p);
            return null;
        }
        String firstMarker = p.missingKeys().isEmpty() ? "" : p.missingKeys().get(0);
        if (firstMarker.startsWith(PERSON_MARKER_PREFIX)) {
            return consumePersonPending(question, userId, previousState, conversationId, key, p,
                    firstMarker.substring(PERSON_MARKER_PREFIX.length()));
        }
        if (p.pendingAnchors() != null && !p.missingKeys().isEmpty()
                && p.missingKeys().get(0).startsWith(TimeRangeResolver.RESERVED_KEY + "@")) {
            DimensionState previewForAmbiguous = dimensionStateManager.previewState(question, previousState);
            return consumeAmbiguousPending(question, key, p, previewForAmbiguous);
        }
        DimensionState preview = dimensionStateManager.previewState(question, previousState);
        DimensionExtraction extraction = suppressForReplyRound(
                extract(preview, List.of(), p.skillName(), extractExtraDimensions(question)),
                question, userId);
        String missingKey = p.missingKeys().get(0);
        List<String> values = valuesFor(extraction, missingKey);
        if (values.isEmpty()) {
            log.info("DirectSkillExecutor: 补参回答未解析出 {} (pending {}), 丢弃走正常链路",
                    missingKey, key);
            pending.remove(key, p);
            return null;
        }
        Map<String, Object> params = new LinkedHashMap<>(p.filledParams());
        for (Map.Entry<String, String> e : p.mapping().entrySet()) {
            if (missingKey.equals(e.getValue())) {
                params.put(e.getKey(), shapeValue(e.getKey(), p.schema(), values));
            }
        }
        List<String> remaining = p.missingKeys().subList(1, p.missingKeys().size());
        if (remaining.isEmpty()) {
            pending.remove(key, p);
            // S-9 跨轮信号注入 (拍板③): 原轮扫描的加工信号随 pending 快照走, 补齐重建时并入
            params = applyS9Injection(params, p.schema(), p.integrationSignals(), p.skillName());
            // 产品线×统计组下钻展开 (2026/11/19 方案 §4.3): 部门等必填补齐后重算
            // (required 传 null 不再约束); 主/次触发都不满足则原参数返回
            params = expandProductLineToGroups(params, p.mapping(), p.schema(), null, extraction);
            log.info("DirectSkillExecutor: plan hit (补参完成) skill={} scriptId={} params={}",
                    p.skillName(), p.scriptId(), params);
            recordLastExec(question, userId, conversationId, p.skillName(), p.scriptId(), params);
            return new DirectExecutionPlan(extraction, p.skillName(), p.scriptId(), params);
        }
        pending.put(key, new PendingDirectExec(p.skillName(), p.scriptId(), p.mapping(), p.schema(),
                params, List.copyOf(remaining), System.currentTimeMillis(), null,
                null, p.integrationSignals()));
        log.info("DirectSkillExecutor: 补参 {} 已填, 继续反问 {}", missingKey, remaining.get(0));
        return new DirectExecutionPlan(extraction, p.skillName(), p.scriptId(), params,
                List.of(labelFor(remaining.get(0))));
    }

    /**
     * 歧义补参轮 (时间维度方案 §3.3): 用答复关键词把歧义锚点原位替换成确定性锚点
     * (近N周→LAST:/NEXT:nw, 投产前→投产周/交付周至投产周), 重算 timeRange 相关参数。
     * 答非所问 → 丢弃 pending 回退正常链路 (口径同缺参补参轮)。
     */
    private DirectExecutionPlan consumeAmbiguousPending(String question, String key,
                                                        PendingDirectExec p,
                                                        DimensionState previousState) {
        String marker = p.missingKeys().get(0);
        String ambiguous = marker.substring((TimeRangeResolver.RESERVED_KEY + "@").length());
        String resolved = TimeRangeResolver.resolveAmbiguousReply(question, ambiguous);
        if (resolved == null) {
            log.info("DirectSkillExecutor: 歧义答复未识别 {} (pending {}), 丢弃走正常链路",
                    ambiguous, key);
            pending.remove(key, p);
            return null;
        }
        List<String> finalAnchors = p.pendingAnchors().stream()
                .map(a -> a.equals(ambiguous) ? resolved : a)
                .toList();
        DimensionState preview = previousState;
        DimensionExtraction extraction = suppressForReplyRound(
                extract(preview, List.of(), p.skillName(), extractExtraDimensions(question)),
                question, null);
        DimensionExtraction effective = withTimeRangeAnchors(extraction, finalAnchors);
        pending.remove(key, p);
        Map<String, Object> params = new LinkedHashMap<>(p.filledParams());
        for (Map.Entry<String, String> e : p.mapping().entrySet()) {
            String dimKey = e.getValue();
            boolean timeRangeBound = TimeRangeResolver.RESERVED_KEY.equals(dimKey)
                    || dimKey.startsWith(TimeRangeResolver.RESERVED_KEY + ".");
            if (!timeRangeBound) {
                continue;
            }
            List<String> values = valuesFor(effective, dimKey);
            if (!values.isEmpty()) {
                params.put(e.getKey(), shapeValue(e.getKey(), p.schema(), values));
            }
        }
        // S-9 跨轮信号注入 (拍板③): 歧义补参轮同样并入原轮加工信号
        params = applyS9Injection(params, p.schema(), p.integrationSignals(), p.skillName());
        log.info("DirectSkillExecutor: 歧义 {} → {} (pending {}), plan hit skill={} scriptId={} params={}",
                ambiguous, resolved, key, p.skillName(), p.scriptId(), params);
        recordLastExec(key, question, p.skillName(), p.scriptId(), params);
        return new DirectExecutionPlan(effective, p.skillName(), p.scriptId(), params);
    }

    // ==================== 人员台账: 我X enrich + 人名扫描 (人员台账维度方案 §3.3/§4) ====================

    /** 人名扫描一轮的产物: enrich/扫描后的提取体 + 首个重名候选 (无则 null)
     *  + 我X 解析结果 (重锚抑制 per-type 判定用) + 本轮人名扫描唯一命中名。 */
    private record PersonScanOutcome(
            DimensionExtraction extraction,
            String ambiguousName,
            List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> candidates,
            com.agentscopea2a.v2.dimension.PersonalDimensionResolver.PersonalResolution personal,
            List<String> scannedNames,
            List<String> explicitRoles) {}

    /**
     * 我X enrich (§3.3, extraction 级, 不经 PeerDimension) → 人名字典扫描 (§4.1)
     * → perRole 填充 (岗位角色方案 §4.3: 路径A 提取/路径B 字典扫描在扫描后人锚齐备时跑,
     * 显式值覆盖台账随人填充)。
     * 唯一身份 → perName/perNo 直填; 重名 → 四轴上下文过滤 + 会话钉定消歧 (人名消歧方案
     * §1.2/§1.6), 仍歧义 → 交反问 (调用方挂 pending); 台账不可用/查无 → 不注入。
     */
    private PersonScanOutcome applyPersonalDimensions(DimensionExtraction extraction,
                                                      String question, String userId,
                                                      String conversationId) {
        if (personalResolverProvider == null) {
            return new PersonScanOutcome(extraction, null, List.of(),
                    com.agentscopea2a.v2.dimension.PersonalDimensionResolver.none(), List.of(), List.of());
        }
        com.agentscopea2a.v2.dimension.PersonalDimensionResolver resolver =
                personalResolverProvider.getIfAvailable();
        if (resolver == null) {
            return new PersonScanOutcome(extraction, null, List.of(),
                    com.agentscopea2a.v2.dimension.PersonalDimensionResolver.none(), List.of(), List.of());
        }
        var personal = resolver.resolve(question, userId);
        extraction = enrichPersonal(extraction, personal, userId);

        String masked = com.agentscopea2a.v2.dimension.DimensionStateManager.maskForPersonScan(question);
        String pinKey = conversationId == null ? null : sessionKey(userId, conversationId);
        List<String> perName = new ArrayList<>(extraction.perName());
        List<String> perNo = new ArrayList<>(extraction.perNo());
        List<String> scannedNames = new ArrayList<>();
        List<String> scanRoles = new ArrayList<>();
        String ambiguousName = null;
        List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> candidates = List.of();
        for (String name : resolver.scanNames(masked)) {
            List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> identities =
                    resolver.resolveName(name);
            if (identities.isEmpty()) {
                continue; // 字典/快照口径不一致或查询失败, 跳过该名
            }
            if (identities.size() == 1) {
                fillResolvedPerson(perName, perNo, scannedNames, scanRoles, name, identities.get(0));
                pinPerson(pinKey, name, identities.get(0));
            } else {
                // 重名消歧 (人名消歧方案 §1.2/§1.6): 四轴上下文过滤 + 会话钉定裁决,
                // 显式上下文 > 钉定 > 反问; 唯一命中 (含钉定沿用) 直填并刷新钉定
                List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> filtered =
                        filterByIdentityContext(identities, extraction);
                com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity pinned =
                        pinnedPerson(pinKey, name, identities);
                com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity chosen = null;
                if (pinned != null && (filtered.isEmpty()
                        || filtered.stream().anyMatch(c -> samePerNo(c, pinned)))) {
                    chosen = pinned;
                } else if (filtered.size() == 1) {
                    chosen = filtered.get(0);
                }
                if (chosen != null) {
                    log.info("DirectSkillExecutor: 人名 {} 重名 {} → 消歧命中 perNo={} "
                                    + "(filtered={}, pinned={})", name, identities.size(),
                            chosen.perNo(), filtered.size(), pinned != null);
                    fillResolvedPerson(perName, perNo, scannedNames, scanRoles, name, chosen);
                    pinPerson(pinKey, name, chosen);
                } else if (ambiguousName == null) {
                    ambiguousName = name;
                    candidates = filtered.isEmpty() ? identities : filtered;
                    log.info("DirectSkillExecutor: 人名 {} 重名 {} 选, 上下文过滤剩 {} → 反问{}清单",
                            name, identities.size(), filtered.size(),
                            filtered.isEmpty() ? "全量" : "过滤后");
                }
            }
        }

        // perRole (岗位角色方案 §3.1b/§3.1d): 显式值 (路径A 正则 ∪ 路径B 字典扫描) 覆盖;
        // 未显式 → 随人填充 (myself→ledger.roles, 扫描唯一命中→identity.roles, 兼岗 distinct)。
        // 路径B 人锚 = myself ∪ 人名扫描命中 (含重名未确认——显式角色独立于人确认)。
        boolean personAnchor = personal.myself() || !scannedNames.isEmpty() || ambiguousName != null;
        List<String> explicitRoles = new ArrayList<>(resolver.extractRolesByPattern(question));
        for (String role : resolver.extractRolesByDictionary(question, personAnchor)) {
            if (!explicitRoles.contains(role)) {
                explicitRoles.add(role);
            }
        }
        List<String> perRole = new ArrayList<>();
        if (!explicitRoles.isEmpty()) {
            perRole.addAll(explicitRoles);
        } else {
            if (personal.myself()) {
                var ledger = personal.ledger();
                if (ledger != null && ledger.roles() != null) {
                    perRole.addAll(ledger.roles());
                }
            }
            for (String role : scanRoles) {
                if (!perRole.contains(role)) {
                    perRole.add(role);
                }
            }
        }
        DimensionExtraction out = new DimensionExtraction(extraction.versionPlan(),
                extraction.vestQuarter(), extraction.deptName(), extraction.groupName(),
                extraction.appName(), extraction.productLine(), extraction.itemNo(),
                extraction.subItemNo(), extraction.projectNo(), perName, perNo, perRole,
                extraction.metrics(), extraction.matchedSkill(), extraction.extraDimensions());
        return new PersonScanOutcome(out, ambiguousName, candidates, personal, scannedNames,
                List.copyOf(explicitRoles));
    }

    /** 唯一命中公共直填 (台账唯一 / 上下文消歧 / 钉定沿用): perName/perNo/scannedNames/roles 追加去重。 */
    private static void fillResolvedPerson(
            List<String> perName, List<String> perNo, List<String> scannedNames,
            List<String> scanRoles, String name,
            com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity identity) {
        if (!perName.contains(name)) {
            perName.add(name);
        }
        if (identity.perNo() != null && !perNo.contains(identity.perNo())) {
            perNo.add(identity.perNo());
        }
        if (!scannedNames.contains(name)) {
            scannedNames.add(name);
        }
        scanRoles.addAll(identity.roles());
    }

    /** 上下文过滤 (人名消歧方案 §1.2): identity 与 extraction 同轴精确等于 (trim) 任一
     *  命中即保留; perRole 不参与 (无区分度, 拍板①)。台账身份只带 部门/统计组 (Q2 口径,
     *  无应用/产品线属性), 应用/产品线两轴无从比对不参与。剩 0 由调用方回退全量反问 (拍板②)。 */
    private static List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity>
            filterByIdentityContext(
                    List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> identities,
                    DimensionExtraction extraction) {
        List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> out = new ArrayList<>();
        for (var id : identities) {
            if (axisIntersects(id.depts(), extraction.deptName())
                    || axisIntersects(id.groups(), extraction.groupName())) {
                out.add(id);
            }
        }
        return out;
    }

    private static boolean axisIntersects(List<String> ledgerValues, List<String> extractionValues) {
        if (ledgerValues == null || ledgerValues.isEmpty()
                || extractionValues == null || extractionValues.isEmpty()) {
            return false;
        }
        for (String lv : ledgerValues) {
            if (lv == null || lv.isBlank()) {
                continue;
            }
            for (String ev : extractionValues) {
                if (ev != null && lv.trim().equals(ev.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 钉定读取 (§1.6): 会话内该名已确认身份, 且仍在当前台账列表内 (perNo 匹配,
     *  防台账变动后脏身份直填); 无会话键返回 null。 */
    private com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity pinnedPerson(
            String pinKey, String name,
            List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> identities) {
        if (pinKey == null) {
            return null;
        }
        var byName = confirmedPersons.get(pinKey);
        if (byName == null) {
            return null;
        }
        var pinned = byName.get(name);
        if (pinned == null) {
            return null;
        }
        return identities.stream()
                .filter(i -> samePerNo(i, pinned))
                .findFirst()
                .orElse(null);
    }

    /** 钉定写入 (§1.6): 反问答复确认 / 唯一命中 (上下文直填/台账唯一) 都刷新;
     *  无会话键或无 perNo 不写。 */
    private void pinPerson(String pinKey, String name,
            com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity identity) {
        if (pinKey == null || identity == null || identity.perNo() == null) {
            return;
        }
        confirmedPersons.computeIfAbsent(pinKey, k -> new java.util.concurrent.ConcurrentHashMap<>())
                .put(name, identity);
    }

    private static boolean samePerNo(
            com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity a,
            com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity b) {
        return a != null && b != null && a.perNo() != null && a.perNo().equals(b.perNo());
    }

    /** §3.3 enrich 字段映射 (我X按需注入方案 R1 per-type + 2026/10/30 部门与上级维度带出
     *  门控方案 §2.3 部门项恢复全量连带): 自身值仍 per-type 注入, 部门一项所有命中都连带 ——
     *  我部→deptName; 我组→deptName+groupName 双注 (§6-1 拍板: 组名跨部门可能重名, 连带台账
     *  部门); 我的应用→appName+deptName; 我的产品线→productLine+deptName; 裸我→perNo+perName+
     *  deptName (我值默认带出部门; peer 三键同级互斥未指定一律不带, 现状固化)。
     *  显式值优先保留, 台账多值追加去重; ledger null (anonymous/查无此人/查询失败) 时不注入
     *  维度, 仅 myself 且 userId 非空时仍填 perNo (=userId, 不查库)。 */
    private static DimensionExtraction enrichPersonal(
            DimensionExtraction extraction,
            com.agentscopea2a.v2.dimension.PersonalDimensionResolver.PersonalResolution personal,
            String userId) {
        if (!personal.anyHit()) {
            return extraction;
        }
        var ledger = personal.ledger();
        boolean anonymous = userId == null || userId.isBlank();
        if (ledger == null && (personal.myself() ? anonymous : true)) {
            log.info("DirectSkillExecutor: 我X命中但台账不可用 (userId={}), 不注入维度",
                    anonymous ? "空" : userId);
            return extraction;
        }
        List<String> deptName = extraction.deptName();
        List<String> groupName = extraction.groupName();
        List<String> appName = extraction.appName();
        List<String> productLine = extraction.productLine();
        if (personal.myDept()) {
            deptName = appendNew(deptName, ledger == null ? List.of() : ledger.depts());
        }
        if (personal.myGroup()) {
            groupName = appendNew(groupName, ledger == null ? List.of() : ledger.groups());
            deptName = appendNew(deptName, ledger == null ? List.of() : ledger.depts());
        }
        if (personal.myApp()) {
            appName = appendNew(appName, ledger == null ? List.of() : ledger.apps());
            deptName = appendNew(deptName, ledger == null ? List.of() : ledger.depts());
        }
        if (personal.myProductLine()) {
            productLine = appendNew(productLine, ledger == null ? List.of() : ledger.productLines());
            deptName = appendNew(deptName, ledger == null ? List.of() : ledger.depts());
        }
        List<String> perName = new ArrayList<>(extraction.perName());
        List<String> perNo = new ArrayList<>(extraction.perNo());
        if (personal.myself() && !anonymous) {
            if (!perNo.contains(userId)) {
                perNo.add(userId);
            }
            if (ledger != null && ledger.name() != null && !perName.contains(ledger.name())) {
                perName.add(ledger.name());
            }
            // 我值默认带出部门维度 (2026/10/30 拍板 A): ledger 非空才注入, anonymous 不查库不带
            deptName = appendNew(deptName, ledger == null ? List.of() : ledger.depts());
        }
        return new DimensionExtraction(extraction.versionPlan(), extraction.vestQuarter(),
                deptName, groupName, appName, productLine, extraction.itemNo(), extraction.subItemNo(),
                extraction.projectNo(), perName, perNo, List.of(), extraction.metrics(),
                extraction.matchedSkill(), extraction.extraDimensions());
    }

    /** 追加不存在的非空值 (保序去重, 显式值已在 base 中优先保留)。 */
    private static List<String> appendNew(List<String> base, List<String> additions) {
        if (additions == null || additions.isEmpty()) {
            return base;
        }
        List<String> out = new ArrayList<>(base);
        for (String v : additions) {
            if (v != null && !v.isBlank() && !out.contains(v)) {
                out.add(v);
            }
        }
        return List.copyOf(out);
    }

    // ============ 维度值台账真值校验（维度值台账真值校验方案 §4, 2026/10/27） ============

    /** 互斥平手兜底序（AliasResolver.FALLBACK_ORDER 同源）：产品线 > 组 > 应用。 */
    private static final List<String> TRUTH_MUTEX_PRIORITY =
            List.of("productLine", "groupName", "appName");

    /** 应用码英文形态（F-xxx / FS-xxx；裸码已被 BARE_APP 归一补 F- 前缀）。
     *  2026-11-10 拍板（应用退出台账真值校验方案 v2）：此形态豁免 B③ 真值域对照 ——
     *  部分基地应用不在台账 developer_pl_person_info_t，域对照会误杀正确值；仅
     *  appName 键生效，组/产品线校验不变。假应用码透传给脚本查空集（拍板③接受）。 */
    private static final java.util.regex.Pattern APP_CODE_SHAPE =
            java.util.regex.Pattern.compile("^FS?-[A-Za-z][A-Za-z-]*$");

    /** 真子串判断（大小写不敏感：F- 码正则轨归一大写，台账值大小写不保证）。
     *  真值扫描子串误加修复方案（2026-11-11 拍板）：B① 扫描值是同键既有提取值的
     *  真子串 → 消解不加；单向消解，显式值（正则/alias）永不因推断值被挤掉。 */
    private static boolean isProperSubstringCI(String shorter, String longer) {
        return shorter != null && longer != null && longer.length() > shorter.length()
                && longer.toLowerCase(java.util.Locale.ROOT)
                        .contains(shorter.toLowerCase(java.util.Locale.ROOT));
    }

    /** B①/B③ 产物：三键清洗后的 extraction + 扫描命中标志（计入 R2 显式提及）。 */
    private record LedgerTruthScan(DimensionExtraction extraction,
                                   boolean groupHit, boolean appHit, boolean productLineHit) {}

    private static String truthColumn(String key) {
        return switch (key) {
            case "groupName" -> "统计组";
            case "productLine" -> "产品线";
            case "appName" -> "应用";
            default -> null;
        };
    }

    private static DimensionState.PeerDimensionType truthType(String key) {
        return switch (key) {
            case "groupName" -> DimensionState.PeerDimensionType.TEAM;
            case "productLine" -> DimensionState.PeerDimensionType.PRODUCT_LINE;
            case "appName" -> DimensionState.PeerDimensionType.APPLICATION;
            default -> null;
        };
    }

    private static List<String> valuesOf(DimensionExtraction e, String key) {
        return switch (key) {
            case "groupName" -> e.groupName();
            case "productLine" -> e.productLine();
            case "appName" -> e.appName();
            default -> List.of();
        };
    }

    /**
     * B① 正向扫描 + B③ 终局校验 + 三键互斥裁决（维度值台账真值校验方案 §4.3-§4.5）：
     * <ul>
     *   <li>真值域 = 台账 distinct（Q5-Q7）∪ dimension_key_config 同义词 value ∪ alias 标准名；</li>
     *   <li>B①：真值域值在问题<b>原文</b> contains 扫描（最长优先+span 消费），整名直接命中
     *       ——「杭州二部FMBM资金交易组」「软负载均衡团队」型不规则值域不依赖正则形状；</li>
     *   <li>B③：正则/同义词轨残余候选逐值对照真值域，域外丢弃 + 治理日志；
     *       豁免（2026-11-10 拍板）：appName 键的 F-xxx 英文形态应用码不对照真值域
     *       （基地应用不在台账会被误杀，见 APP_CODE_SHAPE）；</li>
     *   <li>互斥裁决：三键同时非空 → 最长命中值所在键胜（平手按 产品线&gt;组&gt;应用）；</li>
     *   <li>fail-open：resolver 缺失 / 台账字典 null 或空集 / 词表读取失败 → 该键跳过
     *       （扫描与校验都关，行为与现状一致）。</li>
     * </ul>
     * 位置约束：提取之后、我X enrich 之前（R1 注入值天然在台账真值域，R2 显式提及在干净值上判定）。
     */
    private LedgerTruthScan applyLedgerTruthScan(DimensionExtraction extraction, String question) {
        var resolver = personalResolverProvider == null
                ? null : personalResolverProvider.getIfAvailable();
        if (resolver == null || extraction == null) {
            return new LedgerTruthScan(extraction, false, false, false);
        }
        Map<String, List<String>> merged = new LinkedHashMap<>();
        Map<String, Boolean> scanHit = new LinkedHashMap<>();
        List<String> deptExtracted = extraction.deptName() == null
                ? List.of() : extraction.deptName();
        for (String key : TRUTH_MUTEX_PRIORITY) {
            Set<String> truthSet = truthSetFor(resolver, key);
            List<String> current = valuesOf(extraction, key);
            if (truthSet == null || truthSet.isEmpty()) {
                // fail-open: 真值域不可用（失败/未灌数）→ 跳过该键的扫描与校验
                merged.put(key, current);
                scanHit.put(key, false);
                continue;
            }
            List<String> validated = new ArrayList<>();
            for (String v : current) {
                if ("appName".equals(key) && APP_CODE_SHAPE.matcher(v).matches()) {
                    // 2026-11-10 拍板: F-xxx 英文形态应用码豁免真值域对照 (基地应用不在台账,
                    // 域对照误杀正确值); 假应用码透传查空集 (拍板接受)
                    validated.add(v);
                } else if (truthSet.contains(v)) {
                    validated.add(v);
                } else {
                    log.warn("DirectSkillExecutor: Ledger truth-check dropped key={} value={} "
                            + "(不在台账/词表/alias 真值域, 如为合法值请补词表)", key, v);
                }
            }
            List<String> scanned = resolver.scanTruthValues(question, truthSet);
            // 2026/12/01 回归实证: 组真值域混有部门级台账值时, 扫描会把部门轴本轮已
            // 提取的部门名补进 peer 轴 (「杭州开发四部银企产品线」→ groupName=
            // [杭州开发四部,银企产品线]), 6 字部门值翻转互斥裁决(最长者胜)误杀产品线。
            // 部门轴已消费该提及 → 扫描还有其他命中时消解部门同名值; dept-only 问法
            // 保留旧口径 (混合粒度台账下防必填 stat_group 退化反问)。
            boolean hasNonDeptScan = scanned.stream().anyMatch(v ->
                    deptExtracted.stream().noneMatch(d -> d.equalsIgnoreCase(v)));
            List<String> scannedKept = new ArrayList<>();
            for (String v : scanned) {
                // 2026-11-11 拍板: 扫描值是同键既有提取值的真子串 → 消解不加
                // (「F-DTX-OPS」文句中, 台账值 F-DTX 的子串命中被 F-DTX-OPS 吸收)
                if (validated.stream().anyMatch(u -> isProperSubstringCI(v, u))) {
                    continue;
                }
                if (hasNonDeptScan && deptExtracted.stream().anyMatch(d -> d.equalsIgnoreCase(v))) {
                    log.info("DirectSkillExecutor: Ledger truth scan dropped key={} value={} "
                            + "(部门轴本轮已提取, 消解防互斥误杀)", key, v);
                    continue;
                }
                // 2026/12/02 跨键同名消解: 词表「银企组=银企产品线」型配置把标准值带进组
                // 真值域, 而同一字符串也是产品线轴标准值 —— 原文命中的是产品线形态, 组轴
                // 不再认领 (仅「银企组」alias 轨才识别为统计组)。先处理的键按互斥优先序
                // (productLine>groupName>appName) 先占, 后续键的扫描命中被消解。
                boolean claimed = false;
                for (String otherKey : TRUTH_MUTEX_PRIORITY) {
                    if (otherKey.equals(key)) {
                        continue;
                    }
                    List<String> claimedValues = new ArrayList<>(valuesOf(extraction, otherKey));
                    List<String> mergedOther = merged.get(otherKey);
                    if (mergedOther != null) {
                        claimedValues.addAll(mergedOther);
                    }
                    if (claimedValues.stream().anyMatch(u -> u.equalsIgnoreCase(v))) {
                        claimed = true;
                        break;
                    }
                }
                if (claimed) {
                    log.info("DirectSkillExecutor: Ledger truth scan dropped key={} value={} "
                            + "(已被其他互斥轴认领, 跨键消解)", key, v);
                    continue;
                }
                scannedKept.add(v);
                if (!validated.contains(v)) {
                    validated.add(v);
                }
            }
            merged.put(key, List.copyOf(validated));
            // scanHit 口径 (2026-11-11): 扫描命中且未被子串消解的值非空 —— 「已在结果里」
            // 仍算命中 (追问轨 R3 信号源依赖 groupHit), 纯子串噪声被吸收不算
            scanHit.put(key, !scannedKept.isEmpty());
        }
        // 互斥裁决（拍板 2026/10/27: 最长者胜 + 日志, 平手按 TRUTH_MUTEX_PRIORITY）
        List<String> nonEmpty = new ArrayList<>();
        for (String key : TRUTH_MUTEX_PRIORITY) {
            if (!merged.get(key).isEmpty()) {
                nonEmpty.add(key);
            }
        }
        if (nonEmpty.size() > 1) {
            String winner = null;
            int bestLen = -1;
            for (String key : TRUTH_MUTEX_PRIORITY) {
                for (String v : merged.get(key)) {
                    if (v.length() > bestLen) {
                        bestLen = v.length();
                        winner = key;
                    }
                }
            }
            for (String key : nonEmpty) {
                if (!key.equals(winner)) {
                    log.info("DirectSkillExecutor: 真值域互斥裁决 → {} 保留, {} 丢弃 {}",
                            winner, key, merged.get(key));
                    merged.put(key, List.of());
                    scanHit.put(key, false);
                }
            }
        }
        DimensionExtraction out = new DimensionExtraction(extraction.versionPlan(),
                extraction.vestQuarter(), extraction.deptName(), merged.get("groupName"),
                merged.get("appName"), merged.get("productLine"), extraction.itemNo(),
                extraction.subItemNo(), extraction.projectNo(), extraction.perName(),
                extraction.perNo(), extraction.perRole(), extraction.metrics(),
                extraction.matchedSkill(), extraction.extraDimensions());
        return new LedgerTruthScan(out, scanHit.get("groupName"),
                scanHit.get("appName"), scanHit.get("productLine"));
    }

    /**
     * 维度值→部门反填（2026/10/27 拍板；2026/10/30 部门与上级维度带出门控方案 §2.1 加门控）：
     * 问句没提部门但命中统计组/产品线/应用（车贷/房贷型纯维度问句）→ 台账 Q8
     * {@code deptsByDimension} 按维度值查部门并集注入 deptName，脚本不用退化为缺部门口径。
     * 三键经互斥裁决后至多一键非空，这里遍历 TRUTH_MUTEX_PRIORITY 只是统一入口。显式
     * 部门/我部已填时不动（显式优先）；台账查不到/失败 → 不填（fail-open，脚本按缺部门
     * 口径自决）。门控：仅当 mapping 绑了 deptName 且对应参数必输时反填（部门非必输不带出，
     * 需求拍板 C）；mapping 未绑 deptName 产物无处落地同样跳过；无 schema（查不到/解析失败）
     * 无法判定必输 → 维持反填（fail-open，同 2026/10/27 行为，拍板①）。
     */
    private DimensionExtraction backfillDeptFromLedger(DimensionExtraction extraction,
                                                       Map<String, String> mapping,
                                                       List<ParamSpec> schema,
                                                       List<String> required) {
        if (extraction == null || !extraction.deptName().isEmpty()
                || (extraction.groupName().isEmpty() && extraction.appName().isEmpty()
                    && extraction.productLine().isEmpty())) {
            return extraction;
        }
        boolean deptBound = mapping.containsValue("deptName");
        if (!deptBound) {
            return extraction;
        }
        if (schema != null) {
            boolean deptRequired = mapping.entrySet().stream()
                    .anyMatch(e -> "deptName".equals(e.getValue()) && required.contains(e.getKey()));
            if (!deptRequired) {
                log.info("DirectSkillExecutor: 部门参数非必输, 跳过维度值→部门反填 (需求 1 门控)");
                return extraction;
            }
        }
        var resolver = personalResolverProvider == null
                ? null : personalResolverProvider.getIfAvailable();
        if (resolver == null || resolver.ledgerRepository() == null) {
            return extraction;
        }
        Set<String> depts = new LinkedHashSet<>();
        List<String> sources = new ArrayList<>();
        for (String key : TRUTH_MUTEX_PRIORITY) {
            String column = truthColumn(key);
            for (String value : valuesOf(extraction, key)) {
                depts.addAll(resolver.ledgerRepository().deptsByDimension(column, value));
                sources.add(value);
            }
        }
        if (depts.isEmpty()) {
            return extraction;
        }
        log.info("DirectSkillExecutor: 维度值→部门反填 (台账 Q8) → {} (来源 {})", depts, sources);
        return new DimensionExtraction(extraction.versionPlan(), extraction.vestQuarter(),
                List.copyOf(depts), extraction.groupName(), extraction.appName(), extraction.productLine(),
                extraction.itemNo(), extraction.subItemNo(), extraction.projectNo(),
                extraction.perName(), extraction.perNo(), extraction.perRole(),
                extraction.metrics(), extraction.matchedSkill(), extraction.extraDimensions());
    }

    /** 真值域组装（§4.2）：台账 distinct ∪ 词表标准值 ∪ alias 标准名。
     *  返回 null = 台账字典失败或词表读取失败 → 调用方跳过该键（fail-open）。 */
    private Set<String> truthSetFor(
            com.agentscopea2a.v2.dimension.PersonalDimensionResolver resolver, String key) {
        Set<String> ledgerSet;
        try {
            ledgerSet = resolver.ledgerRepository().dimensionTruthDictionary(truthColumn(key));
        } catch (RuntimeException e) {
            log.warn("DirectSkillExecutor: 真值字典查询失败 key={}: {}", key, e.getMessage());
            return null;
        }
        if (ledgerSet == null || ledgerSet.isEmpty()) {
            return ledgerSet;
        }
        Set<String> vocab = vocabStandardValues(key);
        if (vocab == null) {
            return null; // 词表读取失败 → 整键跳过, 防管理员配置的标准值被误杀
        }
        Set<String> out = new LinkedHashSet<>(ledgerSet);
        out.addAll(vocab);
        Set<String> aliasNames = dimensionStateManager.aliasStandardNames(truthType(key));
        if (aliasNames != null) {
            out.addAll(aliasNames);
        }
        return out;
    }

    /** dimension_key_config 同义词 value（isSynonym）并入真值域（§4.2）。
     *  读取失败 → null（调用方整键跳过）。 */
    private Set<String> vocabStandardValues(String key) {
        var repo = dimensionKeyRepoProvider == null ? null : dimensionKeyRepoProvider.getIfAvailable();
        if (repo == null) {
            return Set.of();
        }
        try {
            Set<String> out = new LinkedHashSet<>();
            for (var row : repo.findAllEnabled()) {
                if (!key.equals(row.key())) {
                    continue;
                }
                for (var alias : row.aliases()) {
                    if (alias.valid() && alias.isSynonym()) {
                        out.add(alias.value());
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("DirectSkillExecutor: 维度键词表读取失败, 真值校验跳过 key={}: {}",
                    key, e.getMessage());
            return null;
        }
    }

    /**
     * 我X按需注入方案 §3.2 L2 重锚抑制: 本轮触发重锚 (a.我X命中 b.显式部门 c.drillDown)
     * 时, 对 组/应用/产品线/人 按维度独立判定 —— 本轮未显式提及 → 清空 (跨轮继承残留丢弃),
     * 显式提及 → 保留。"显式提及"含 我X per-type 命中 (personal.myGroup 等, R1 刚注入的
     * 台账值不因抑制被误清)。指代豁免: isHasReference 命中整体跳过 (依赖上一轮 state)。
     * deptName 不在抑制矩阵 (重锚目标是部门级作用域); 时间/需求项/指标照旧继承。
     */
    private DimensionExtraction applyReanchorSuppression(DimensionExtraction extraction,
                                                         String question,
                                                         PersonScanOutcome personScan,
                                                         LedgerTruthScan truthScan) {
        QuestionAnalysis analysis = dimensionStateManager.analyzeQuestionRuleBased(question);
        if (analysis == null || analysis.isHasReference()) {
            return extraction; // null: 规则分析不可用 (单测 mock); 指代豁免: "那个组呢" 照旧
        }
        var personal = personScan.personal();
        var explicit = analysis.getExplicitDimensions();
        boolean deptMentioned = explicit != null && explicit.getDepartments() != null
                && !explicit.getDepartments().isEmpty();
        boolean drillDown = !extraction.extraDimensions()
                .getOrDefault(DRILL_DOWN_KEY, List.of()).isEmpty();
        if (!personal.anyHit() && !deptMentioned && !drillDown) {
            return extraction;
        }
        var peer = explicit == null ? null : explicit.getPeerDimension();
        // B① 真值域扫描命中计入显式提及（台账真值校验方案 §4.3）: 「软负载均衡团队」型
        // 值域不合正则形状, hasExplicitTeamHit 探不到, 不计入会被重锚抑制误清
        boolean groupMentioned = personal.myGroup()
                || (truthScan != null && truthScan.groupHit())
                || (peer != null && peer.getType() == DimensionState.PeerDimensionType.TEAM)
                || dimensionStateManager.hasExplicitTeamHit(question);
        boolean appMentioned = personal.myApp()
                || (truthScan != null && truthScan.appHit())
                || (peer != null && peer.getType() == DimensionState.PeerDimensionType.APPLICATION);
        boolean productLineMentioned = personal.myProductLine()
                || (truthScan != null && truthScan.productLineHit())
                || (peer != null && peer.getType() == DimensionState.PeerDimensionType.PRODUCT_LINE)
                || dimensionStateManager.hasExplicitProductLineHit(question);
        boolean personMentioned = personal.myself() || !personScan.scannedNames().isEmpty();
        // perRole (岗位角色方案 §3.3): 被清 ⟺ 人未提及 且 显式角色未提取 (路径A/B);
        // 显式角色独立于人判定 (重名未确认轮显式角色仍收)。
        boolean perRoleMentioned = personMentioned || !personScan.explicitRoles().isEmpty();
        List<String> groupName = groupMentioned ? extraction.groupName() : List.of();
        List<String> appName = appMentioned ? extraction.appName() : List.of();
        List<String> productLine = productLineMentioned ? extraction.productLine() : List.of();
        List<String> perName = personMentioned ? extraction.perName() : List.of();
        List<String> perNo = personMentioned ? extraction.perNo() : List.of();
        List<String> perRole = perRoleMentioned ? extraction.perRole() : List.of();
        if (groupName.equals(extraction.groupName()) && appName.equals(extraction.appName())
                && productLine.equals(extraction.productLine())
                && perName.equals(extraction.perName()) && perNo.equals(extraction.perNo())
                && perRole.equals(extraction.perRole())) {
            return extraction;
        }
        log.info("DirectSkillExecutor: 重锚抑制 (我X={}, 显式部门={}, drillDown={}) → 组提及={} 应用提及={} "
                        + "产品线提及={} 人提及={} 角色提及={}, 未提及维度继承值清空",
                personal.anyHit(), deptMentioned, drillDown,
                groupMentioned, appMentioned, productLineMentioned, perRoleMentioned);
        return new DimensionExtraction(extraction.versionPlan(), extraction.vestQuarter(),
                extraction.deptName(), groupName, appName, productLine, extraction.itemNo(),
                extraction.subItemNo(), extraction.projectNo(), perName, perNo, perRole,
                extraction.metrics(), extraction.matchedSkill(), extraction.extraDimensions());
    }

    /** 补参轮统一入口 (§6-4 拍板: 补参轮也跑抑制): extraction 重建后无 personScan 产物,
     *  我X 按 per-type 判定, 人维度由后续 withResolvedPerson/补参值重新落地。
     *  perRole 显式提取照跑 (岗位角色方案 §3.3: 显式角色独立于人确认)。 */
    private DimensionExtraction suppressForReplyRound(DimensionExtraction extraction,
                                                      String question, String userId) {
        com.agentscopea2a.v2.dimension.PersonalDimensionResolver resolver =
                personalResolverProvider == null ? null : personalResolverProvider.getIfAvailable();
        var personal = resolver == null
                ? com.agentscopea2a.v2.dimension.PersonalDimensionResolver.none()
                : resolver.resolve(question, userId);
        List<String> explicitRoles = List.of();
        if (resolver != null) {
            explicitRoles = new ArrayList<>(resolver.extractRolesByPattern(question));
            for (String role : resolver.extractRolesByDictionary(question, personal.myself())) {
                if (!explicitRoles.contains(role)) {
                    explicitRoles.add(role);
                }
            }
            explicitRoles = List.copyOf(explicitRoles);
        }
        return applyReanchorSuppression(extraction, question,
                new PersonScanOutcome(extraction, null, List.of(), personal, List.of(), explicitRoles),
                null);
    }

    /**
     * 人名重名补参轮 (§4.2): 答复按序号/统一认证号/部门(组)名匹配 → perNo 落地继续执行;
     * 匹配不出 → 丢弃 pending 走正常链路 (口径同缺参补参轮)。
     */
    private DirectExecutionPlan consumePersonPending(String question, String userId,
                                                     DimensionState previousState,
                                                     String conversationId, String key,
                                                     PendingDirectExec p, String name) {
        com.agentscopea2a.v2.dimension.PersonalDimensionResolver resolver =
                personalResolverProvider == null ? null : personalResolverProvider.getIfAvailable();
        // 候选清单 (人名消歧方案 §1.3): 反问挂 pending 时已存 (可能是上下文过滤子集),
        // 优先用之, 防「过滤清单展示序号 vs 全量重查序号」错位选错人; 空回退 resolveName
        // (兼容跨版本残留的旧 pending 与无候选场景)。
        List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> candidates =
                p.pendingCandidates() != null && !p.pendingCandidates().isEmpty()
                        ? p.pendingCandidates()
                        : (resolver == null ? List.of() : resolver.resolveName(name));
        com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity chosen =
                matchPersonReply(question, candidates);
        if (chosen == null) {
            log.info("DirectSkillExecutor: 人名反问答复未匹配 {} (pending {}), 丢弃走正常链路", name, key);
            pending.remove(key, p);
            return null;
        }
        pinPerson(key, name, chosen);
        DimensionState preview = dimensionStateManager.previewState(question, previousState);
        // 补参轮也跑重锚抑制 (§6-4): 先清未提及的细粒度继承值, 再落选中的 perNo
        DimensionExtraction extraction = suppressForReplyRound(
                extract(preview, List.of(), p.skillName(), extractExtraDimensions(question)),
                question, userId);
        extraction = withResolvedPerson(extraction, chosen);
        Map<String, Object> params = new LinkedHashMap<>(p.filledParams());
        for (Map.Entry<String, String> e : p.mapping().entrySet()) {
            if ("perNo".equals(e.getValue())) {
                params.put(e.getKey(), shapeValue(e.getKey(), p.schema(), List.of(chosen.perNo())));
            }
        }
        pending.remove(key, p);
        log.info("DirectSkillExecutor: 人名 {} → perNo {} (pending {}), plan hit skill={} params={}",
                name, chosen.perNo(), key, p.skillName(), params);
        recordLastExec(question, userId, conversationId, p.skillName(), p.scriptId(), params);
        return new DirectExecutionPlan(extraction, p.skillName(), p.scriptId(), params);
    }

    private static DimensionExtraction withResolvedPerson(
            DimensionExtraction extraction,
            com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity identity) {
        List<String> perName = new ArrayList<>(extraction.perName());
        List<String> perNo = new ArrayList<>(extraction.perNo());
        if (identity.name() != null && !perName.contains(identity.name())) {
            perName.add(identity.name());
        }
        if (identity.perNo() != null && !perNo.contains(identity.perNo())) {
            perNo.add(identity.perNo());
        }
        // perRole (岗位角色方案 §4.3-6): 本轮有显式值 → 保留显式; 否则 chosen.roles 随人填充
        List<String> perRole = new ArrayList<>(extraction.perRole());
        if (perRole.isEmpty() && identity.roles() != null) {
            perRole.addAll(identity.roles());
        }
        return new DimensionExtraction(extraction.versionPlan(), extraction.vestQuarter(),
                extraction.deptName(), extraction.groupName(), extraction.appName(),
                extraction.productLine(), extraction.itemNo(), extraction.subItemNo(),
                extraction.projectNo(), perName, perNo, perRole, extraction.metrics(),
                extraction.matchedSkill(), extraction.extraDimensions());
    }

    /** 重名反问答复匹配: 序号 (1~N, 含全角/中文数字? 否——直接执行轮保持简单, 仅阿拉伯数字)
     *  优先, 其次统一认证号/部门(组)名包含匹配; 全不中 → null。 */
    private static com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity matchPersonReply(
            String reply, List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> candidates) {
        if (reply == null || reply.isBlank() || candidates == null || candidates.isEmpty()) {
            return null;
        }
        String text = reply.trim();
        java.util.regex.Matcher m = REPLY_INDEX.matcher(text);
        while (m.find()) {
            int idx = 0;
            try {
                idx = Integer.parseInt(m.group());
            } catch (NumberFormatException ignore) {
                continue;
            }
            if (idx >= 1 && idx <= candidates.size()) {
                return candidates.get(idx - 1);
            }
        }
        for (var c : candidates) {
            if (c.perNo() != null && text.contains(c.perNo())) {
                return c;
            }
        }
        for (var c : candidates) {
            List<String> hints = new ArrayList<>(c.depts());
            hints.addAll(c.groups());
            for (String hint : hints) {
                if (hint != null && !hint.isBlank() && text.contains(hint)) {
                    return c;
                }
            }
        }
        return null;
    }

    private static final java.util.regex.Pattern REPLY_INDEX = java.util.regex.Pattern.compile("[1-9]\\d*");

    /** 重名反问文案 (§4.2): 序号 + 部门(组)后缀, 复用直接执行 askMessage 下发。 */
    static String personAskMessage(
            String name, List<com.agentscopea2a.v2.dimension.PersonLedgerRepository.PersonIdentity> candidates) {
        StringBuilder sb = new StringBuilder("「").append(name)
                .append("」匹配到多位人员，请回复序号确认：\n");
        for (int i = 0; i < candidates.size(); i++) {
            sb.append(i + 1).append(". ").append(candidates.get(i).displaySuffix()).append("\n");
        }
        sb.append("（回复序号或部门/组名即可）");
        return sb.toString();
    }

    /** 维度键 → 中文 label (字典 label 优先, 查不到/字典挂回退键名; timeRange 后缀键剥后缀再查)。 */
    private String labelFor(String dimKey) {
        String base = dimKey == null ? "" : dimKey.replaceAll("\\.(start|end)$", "");
        DimensionKeyConfigRepository repo = dimensionKeyRepoProvider.getIfAvailable();
        if (repo != null) {
            try {
                for (DimensionKeyConfig config : repo.findAllEnabled()) {
                    if (config.key().equals(base) && config.label() != null && !config.label().isBlank()) {
                        return config.label();
                    }
                }
            } catch (RuntimeException e) {
                log.warn("DirectSkillExecutor: 维度键字典读取失败, label 回退键名: {}", e.getMessage());
            }
        }
        return dimKey;
    }

    private DimensionExtraction extract(DimensionState state, List<String> metrics, String matchedSkill,
                                        Map<String, List<String>> extraDimensions) {
        List<String> versionPlan = List.of();
        List<String> vestQuarter = List.of();
        if (state != null && state.getTimeDimension() != null && !state.getTimeDimension().isEmpty()) {
            if (state.getTimeDimension().getType() == DimensionState.TimeDimensionType.VERSION) {
                versionPlan = state.getTimeDimension().getValues();
            } else {
                vestQuarter = state.getTimeDimension().getValues();
            }
        }
        List<String> departments = state == null ? List.of() : safe(state.getDepartments());
        List<String> groupName = List.of();
        List<String> appName = List.of();
        List<String> productLine = List.of();
        List<String> itemNo = List.of();
        List<String> subItemNo = List.of();
        List<String> projectNo = List.of();
        if (state != null && state.getPeerDimension() != null && !state.getPeerDimension().isEmpty()) {
            List<String> values = state.getPeerDimension().getValues();
            switch (state.getPeerDimension().getType()) {
                case TEAM -> groupName = values;
                case APPLICATION -> appName = values;
                case PRODUCT_LINE -> productLine = values;
                case REQUIREMENT -> itemNo = values;
                case SUB_REQUIREMENT -> subItemNo = values;
                case PROJECT -> projectNo = values;
            }
        }
        // 精确格式编码合并（盲区修复方案 §3）：专字段与槽位共存，去重保序
        if (state != null && state.getRequirementNos() != null) {
            Set<String> merged = new LinkedHashSet<>(itemNo);
            merged.addAll(state.getRequirementNos());
            itemNo = List.copyOf(merged);
        }
        if (state != null && state.getSubRequirementNos() != null) {
            Set<String> mergedSub = new LinkedHashSet<>(subItemNo);
            mergedSub.addAll(state.getSubRequirementNos());
            subItemNo = List.copyOf(mergedSub);
        }
        if (state != null && state.getProjectNos() != null) {
            Set<String> mergedProj = new LinkedHashSet<>(projectNo);
            mergedProj.addAll(state.getProjectNos());
            projectNo = List.copyOf(mergedProj);
        }
        List<String> persons = state == null ? List.of() : safe(state.getPersons());
        // perNo/perRole 不进 DimensionState (执行期解析), 由 plan 人员段/角色提取填充
        return new DimensionExtraction(versionPlan, vestQuarter, departments, groupName,
                appName, productLine, itemNo, subItemNo, projectNo, persons, List.of(),
                List.of(), metrics, matchedSkill, extraDimensions);
    }

    /**
     * 动态维度键提取 (§9): dimension_key_config 启用键的词表对问题做 contains 扫描,
     * alias 命中 → 收集标准值 (去重保序)。仅当前问题提取, 不跨轮继承 (§9.1 拍板)。
     *
     * <p>例外: {@code timeRange} 保留键走时间范围提取 (L1 绝对区间正则 + L2 词表最长匹配),
     * 值为语义锚点 (docs/202610/dimension-key-dynamic-dimension-plan.md §6.1),
     * 执行期由 {@code valuesFor} 经 TimeRangeResolver 解析为 start/end。
     */
    private Map<String, List<String>> extractExtraDimensions(String question) {
        DimensionKeyConfigRepository repo = dimensionKeyRepoProvider.getIfAvailable();
        if (repo == null || question == null || question.isBlank()) {
            return Map.of();
        }
        List<DimensionKeyConfig> keys;
        try {
            keys = repo.findAllEnabled();
        } catch (RuntimeException e) {
            log.warn("DirectSkillExecutor: 维度键字典读取失败, 动态键跳过: {}", e.getMessage());
            return Map.of();
        }
        Map<String, List<String>> extra = new LinkedHashMap<>();
        for (DimensionKeyConfig config : keys) {
            if (config.builtin() || config.aliases().isEmpty()) {
                continue; // 内置键走结构化规则提取
            }
            if (TimeRangeResolver.RESERVED_KEY.equals(config.key())) {
                List<String> anchors = TimeRangeExtractor.extract(question, config.aliases());
                if (!anchors.isEmpty()) {
                    extra.put(config.key(), anchors);
                }
                continue;
            }
            List<String> values = new ArrayList<>();
            for (DimensionKeyConfig.AliasMapping alias : config.aliases()) {
                if (!alias.valid() || !alias.isSynonym()) continue; // regex 条目（我X方案 §8.1）不走词表
                if (com.agentscopea2a.v2.dimension.AliasRegexSupport.isRegexTemplate(alias.value())) {
                    // 正则捕获模板 ($1~$9): alias 按 regex 匹配, 捕获组替换产出值
                    for (String v : com.agentscopea2a.v2.dimension.AliasRegexSupport
                            .extract(question, alias.alias(), alias.value())) {
                        if (!values.contains(v)) {
                            values.add(v);
                        }
                    }
                } else if (question.contains(alias.alias()) && !values.contains(alias.value())) {
                    values.add(alias.value());
                }
            }
            if (!values.isEmpty()) {
                extra.put(config.key(), values);
            }
        }
        return extra;
    }

    /** 合法维度键全集 = 内置 9 键 ∪ 字典启用键 (timeRange 与 versionPlan/vestQuarter
     *  追加 .start/.end 后缀形态), 管理页下拉/保存校验同源。 */
    public java.util.LinkedHashSet<String> activeKeys() {
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>(DIMENSION_KEYS);
        DimensionKeyConfigRepository repo = dimensionKeyRepoProvider.getIfAvailable();
        if (repo != null) {
            try {
                repo.findAllEnabled().forEach(k -> keys.add(k.key()));
            } catch (RuntimeException e) {
                log.warn("DirectSkillExecutor: 维度键字典读取失败, 仅内置键可用: {}", e.getMessage());
            }
        }
        return com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver.expandKeys(
                TimeRangeResolver.expandKeys(keys));
    }

    /** 调试口（/pm 智能体活动 dimension_extract 事件）：activeKeys 逐键 valuesFor 的全量
     *  解析值（含动态字典键与 .start/.end 后缀键，锚点已展开），仅收非空键。 */
    public java.util.LinkedHashMap<String, List<String>> resolvedValues(DimensionExtraction extraction) {
        java.util.LinkedHashMap<String, List<String>> out = new java.util.LinkedHashMap<>();
        for (String key : activeKeys()) {
            List<String> values = valuesFor(extraction, key);
            if (values != null && !values.isEmpty()) {
                out.put(key, values);
            }
        }
        return out;
    }

    /** 维度键 → 提取体取值; vestQuarter 在版本已给出时优先从版本推算 (口径一致)。
     *  口语值方案 §3.4: versionPlan/vestQuarter 的锚点值经 VersionPlanAnchorResolver
     *  执行期展开成版本值/季度值 (锚点原词绝不透传给脚本), .start/.end 后缀键取第一个
     *  可解析值的聚合时间窗口; timeRange 后缀键解析锚点取第一个范围 (多范围对比不支持, §6.1.6);
     *  不可解析锚点返回空 → 参数不传 → 必填缺失回退 LLM (fail-safe)。 */
    private List<String> valuesFor(DimensionExtraction extraction, String key) {
        return switch (key == null ? "" : key) {
            case "versionPlan" -> expandVersionValues(extraction.versionPlan());
            case "vestQuarter" -> {
                List<String> quarters = extraction.vestQuarter();
                if (quarters.isEmpty()) {
                    quarters = VersionPlanKnowledgeHook.deriveQuarters(
                            expandVersionValues(extraction.versionPlan()));
                }
                yield expandAnchorValues(quarters);
            }
            case "deptName" -> extraction.deptName();
            case "groupName" -> extraction.groupName();
            case "appName" -> extraction.appName();
            case "productLine" -> extraction.productLine();
            case "itemNo" -> extraction.itemNo();
            case "subItemNo" -> extraction.subItemNo();
            case "projectNo" -> extraction.projectNo();
            case "perName" -> extraction.perName();
            case "perNo" -> extraction.perNo();
            case "perRole" -> extraction.perRole();
            case "versionPlan.start" -> edge(extraction.versionPlan(), false);
            case "versionPlan.end" -> edge(extraction.versionPlan(), true);
            case "vestQuarter.start" -> quarterEdge(extraction, false);
            case "vestQuarter.end" -> quarterEdge(extraction, true);
            case TimeRangeResolver.RESERVED_KEY -> extraction.extraDimensions()
                    .getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of());
            case TimeRangeResolver.KEY_START, TimeRangeResolver.KEY_END ->
                    timeRangeEdge(extraction.extraDimensions(),
                            TimeRangeResolver.KEY_END.equals(key));
            default -> extraction.extraDimensions().getOrDefault(key == null ? "" : key, List.of());
        };
    }

    private com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver anchorResolver() {
        return anchorResolverProvider == null ? null : anchorResolverProvider.getIfAvailable();
    }

    /** 锚点 → 执行期展开 (resolver 缺失时锚点丢弃, 标准值透传)。 */
    private List<String> expandVersionValues(List<String> raw) {
        return expandAnchorValues(raw);
    }

    private List<String> expandAnchorValues(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver resolver = anchorResolver();
        if (resolver == null) {
            return raw.stream().filter(v -> !com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver.isAnchor(v))
                    .toList();
        }
        return resolver.expandVersions(raw);
    }

    /** .start/.end 后缀键: 第一个可解析值的聚合时间窗口 (不可解析 → 空 → 不传参)。 */
    private List<String> edge(List<String> raw, boolean end) {
        com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver resolver = anchorResolver();
        if (raw == null || raw.isEmpty() || resolver == null) {
            return List.of();
        }
        com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver.VersionResolution r =
                resolver.resolveFirst(raw);
        if (r == null || r.start() == null || r.end() == null) {
            return List.of();
        }
        return List.of(end ? r.end() : r.start());
    }

    /** vestQuarter.start/.end: 季度列表为空时从展开后的版本值推算 (vestQuarter 既有口径)。 */
    private List<String> quarterEdge(DimensionExtraction extraction, boolean end) {
        List<String> raw = extraction.vestQuarter();
        if (raw.isEmpty()) {
            raw = VersionPlanKnowledgeHook.deriveQuarters(
                    expandVersionValues(extraction.versionPlan()));
        }
        return edge(raw, end);
    }

    /** 解析 timeRange 锚点列表的第一个范围, 取 start 或 end (ISO 日期字符串)。 */
    private static List<String> timeRangeEdge(Map<String, List<String>> extraDimensions,
                                              boolean end) {
        List<String> anchors = extraDimensions.getOrDefault(TimeRangeResolver.RESERVED_KEY, List.of());
        if (anchors.isEmpty()) {
            return List.of();
        }
        String[] range = anchors.get(0).startsWith("DATE:")
                ? TimeRangeResolver.resolveDateRange(anchors.get(0))
                : TimeRangeResolver.resolve(anchors.get(0), java.time.LocalDate.now(TimeRangeResolver.ZONE));
        if (range == null) {
            return List.of();
        }
        return List.of(end ? range[1] : range[0]);
    }

    private List<String> currentVersionsSafe() {
        try {
            VersionPlanKnowledgeHook hook = versionPlanHookProvider.getIfAvailable();
            if (hook == null) {
                return List.of();
            }
            return hook.currentVersions();
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: 查当前在建版本失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 时间维度缺省补当前在建版本 (拍板): versionPlan/vestQuarter 都补**全量**在建版本列表
     *  (在建版本可能有多个, 只取第一个会漏查其他版本的行 → 无数据; 脚本侧按 IN 聚合,
     *  与 LLM 路径注入全部在建版本同语义); 其他维度无默认 → 空列表。 */
    private List<String> defaultTimeValues(String key) {
        if (!"versionPlan".equals(key) && !"vestQuarter".equals(key)) {
            return List.of();
        }
        List<String> versions = currentVersionsSafe();
        if (versions.isEmpty()) {
            return List.of();
        }
        if ("versionPlan".equals(key)) {
            return versions;
        }
        List<String> quarters = VersionPlanKnowledgeHook.deriveQuarters(versions);
        return quarters;
    }

    /**
     * 权限: top-1 必须 builtin (skill_index.source=auto_synthesized, 与 BuiltinSkillRegistrar
     * 同源) 或在该用户可用集合内; 解析失败 fail-closed → 回退 LLM。
     * 只查 top-1 (非 top-1 的越权 skill 只会造成多一次回退, 不会被执行)。
     */
    private boolean canUse(String skillName, String userId) {
        try {
            boolean builtin = indexRepo.findByName(skillName)
                    .map(entry -> SkillEntry.SOURCE_AUTO_SYNTHESIZED.equals(entry.source()))
                    .orElse(false);
            if (builtin) {
                return true;
            }
            if (userId == null || userId.isBlank()) {
                return false;
            }
            Set<String> usable = usageResolver.findUsableRetrievalNames(userId);
            return usable != null && usable.contains(skillName);
        } catch (RuntimeException e) {
            log.warn("DirectSkillExecutor: 权限解析失败 fail-closed, skill={}, user={}: {}",
                    skillName, userId, e.getMessage());
            return false;
        }
    }

    /** param_mapping JSON 解析; 失败降级空 map → plan 返回 null (按未配置直接执行处理)。 */
    private Map<String, String> parseParamMapping(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> parsed = objectMapper.readValue(json, PARAM_MAPPING_TYPE);
            if (parsed == null || parsed.isEmpty()) {
                return Map.of();
            }
            Map<String, String> cleaned = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : parsed.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                    continue;
                }
                cleaned.put(e.getKey().trim(), e.getValue().trim());
            }
            return cleaned;
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: param_mapping JSON 解析失败, 按未配置处理: {}", e.getMessage());
            return Map.of();
        }
    }

    /** params_schema 解析 (JSON 数组, 元素 {name, required, type}); 必填名单由调用方按
     *  ParamSpec::required 过滤。解析失败返回空表 (非 null: 白名单为空 = 全不传, 维持原语义)。 */
    private List<ParamSpec> parseSchema(String paramsSchemaJson) {
        try {
            List<?> list = objectMapper.readValue(paramsSchemaJson, List.class);
            List<ParamSpec> specs = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Object name = m.get("name");
                if (name == null) continue;
                specs.add(new ParamSpec(String.valueOf(name),
                        Boolean.TRUE.equals(m.get("required")),
                        m.get("type") == null ? null : String.valueOf(m.get("type"))));
            }
            return specs;
        } catch (Exception e) {
            log.warn("DirectSkillExecutor: params_schema 解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    private static List<String> safe(List<String> value) {
        return value == null ? List.of() : value;
    }
}
