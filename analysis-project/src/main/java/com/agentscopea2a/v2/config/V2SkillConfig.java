/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.agentscopea2a.v2.config;

import com.agentscopea2a.config.datasource.GaussCommonConfig;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.hooks.KnowledgeRetrievalHook;
import com.agentscopea2a.v2.hooks.SkillEvolutionHook;
import com.agentscopea2a.v2.hooks.SkillSynthesisHook;
import com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook;
import com.agentscopea2a.v2.memory.EpisodicMemory;
import com.agentscopea2a.v2.skillManager.scheduler.WriteCallback;
import com.agentscopea2a.v2.skills.BuiltinSkillRegistrar;
import com.agentscopea2a.v2.skills.DimensionSpanScanner;
import com.agentscopea2a.v2.skills.FingerprintCalculator;
import com.agentscopea2a.v2.skills.MetricClassificationService;
import com.agentscopea2a.v2.skills.SkillBypassKeywordRepository;
import com.agentscopea2a.v2.skills.SkillBypassKeywordService;
import com.agentscopea2a.v2.skills.SkillCandidateRepository;
import com.agentscopea2a.v2.skills.SkillCandidateSelector;
import com.agentscopea2a.v2.skills.SkillDimensionCollisionService;
import com.agentscopea2a.v2.skills.SkillKeywordPriorityRepository;
import com.agentscopea2a.v2.skills.SkillDistiller;
import com.agentscopea2a.v2.skills.SkillEvolutionRunner;
import com.agentscopea2a.v2.skills.SkillIndexRepository;
import com.agentscopea2a.v2.skills.SkillRoutingMetadataRepository;
import com.agentscopea2a.v2.skills.SkillUsageResolver;
import com.agentscopea2a.v2.skills.SkillSynthesisRunner;
import com.agentscopea2a.v2.skills.SkillVectorIndexVisibilityFilter;
import com.agentscopea2a.v2.skillManager.service.SkillManageBridge;
import com.agentscopea2a.v2.skillManager.service.SkillManageService;
import com.agentscopea2a.v2.tools.WriteMarkdownTool;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.skill.curator.LocalApprovalGate;
import io.agentscope.harness.agent.skill.curator.SkillCuratorConfig;
import io.agentscope.harness.agent.skill.curator.SkillVisibilityFilter;
import io.agentscope.harness.agent.tool.SkillManageConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * v2 SkillCurator pipeline configuration.
 *
 * <p>Enables the v2 skill management lifecycle:
 * propose -> promote -> usage -> audit -> security -> curator.
 * Uses {@link LocalApprovalGate} for HITL (human-in-the-loop) skill promotion.
 *
 * <p>Also wires the {@link SkillVectorIndexVisibilityFilter} as the runtime
 * {@link SkillVisibilityFilter}: it narrows the model-visible skill catalogue to
 * Top-K candidates routed from {@code skill_routing_metadata} (with fallback to
 * all skills on empty selection / unconfigured rows, see the filter javadoc).
 */
@Configuration
public class V2SkillConfig {

    private static final Logger log = LoggerFactory.getLogger(V2SkillConfig.class);

    @Bean
    public SkillManageConfig skillManageConfig() {
        return SkillManageConfig.defaults();
    }

    @Bean
    public SkillCuratorConfig skillCuratorConfig() {
        return SkillCuratorConfig.builder()
                .staleAfterDays(30)
                .archiveAfterDays(90)
                .build();
    }

    @Bean
    public LocalApprovalGate localApprovalGate() {
        return new LocalApprovalGate();
    }


    /**
     * Boot-time registrar that scans {@code workspace/skills/} and inserts any builtin
     * SKILL.md not yet in {@code skill_index}. Without this, a newly shipped builtin
     * skill (e.g. {@code wide_table_q2_1_metrics}) cannot be resolved by fingerprint
     * fallback in {@link SkillEvolutionHook}.
     */
    @Bean
    public BuiltinSkillRegistrar builtinSkillRegistrar(
            SkillIndexRepository indexRepo,
            SkillRoutingMetadataRepository routingMetadataRepository,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            @Value("${harness.skills.builtin-registrar.enabled:true}") boolean enabled) {
        log.info("BuiltinSkillRegistrar: enabled={}, workspacePath={}", enabled, workspacePath);
        return new BuiltinSkillRegistrar(workspacePath, indexRepo, routingMetadataRepository, enabled);
    }

    /**
     * 检索旁路词仓储（表 skill_bypass_keyword, docs/history/skill-retrieval-logic.md §8.2）;
     * TTL 快照同 dimension_key_config 模式。
     */
    @Bean
    public SkillBypassKeywordRepository skillBypassKeywordRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            @Value("${harness.a2a.skill.bypass-keyword-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new SkillBypassKeywordRepository(dataSource, cacheTtlMillis);
    }

    /** 旁路判定: 旁路词命中且未显式点名 skill → 检索置空（filter 与 DirectSkillExecutor.plan 两处消费）。 */
    @Bean
    public SkillBypassKeywordService skillBypassKeywordService(
            SkillBypassKeywordRepository skillBypassKeywordRepository,
            SkillRoutingMetadataRepository routingMetadataRepository) {
        return new SkillBypassKeywordService(skillBypassKeywordRepository, routingMetadataRepository);
    }

    /** 全局关键词优先级仓储(平铺表 skill_keyword_line, docs/202610 行模型方案 v3); 空表 = 排序退化为层深度+name。 */
    @Bean
    public SkillKeywordPriorityRepository skillKeywordPriorityRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            @Value("${harness.a2a.skill.keyword-priority-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new SkillKeywordPriorityRepository(dataSource, cacheTtlMillis);
    }

    /**
     * 维度实体 span 扫描器（docs/202610/检索关键词与维度值冲突治理方案.md §4）：
     * selector 把落在实体 span 内的词条命中判为假主题信号。enabled=false 或词表失败
     * → 空 span 集 = 屏蔽关闭，行为回退现状。
     */
    @Bean
    public DimensionSpanScanner dimensionSpanScanner(
            com.agentscopea2a.v2.dimension.DimensionAliasRepository dimensionAliasRepository,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.PersonLedgerRepository> ledgerProvider,
            @Value("${harness.a2a.skill.collision-guard.enabled:true}") boolean enabled,
            @Value("${harness.a2a.skill.collision-span-ttl-millis:30000}") long ttlMillis) {
        log.info("DimensionSpanScanner: collisionGuardEnabled={}, ttlMillis={}", enabled, ttlMillis);
        if (!enabled) {
            // 关闭态: 返回恒空扫描器, selector 行为与 2026/10/28 前完全一致
            return new DimensionSpanScanner(() -> List.of(), () -> null, ttlMillis) {
                @Override
                public java.util.List<int[]> scan(String normalizedQuestion) {
                    return List.of();
                }
            };
        }
        return new DimensionSpanScanner(dimensionAliasRepository::findAllEnabled,
                ledgerProvider::getIfAvailable, ttlMillis);
    }

    /** 词条 × 维度实体名 撞车审计（方案 §5, 仅提示不阻断; 启动日志 + 保存响应 warning）。 */
    @Bean
    public SkillDimensionCollisionService skillDimensionCollisionService(
            SkillRoutingMetadataRepository routingMetadataRepository,
            SkillBypassKeywordRepository skillBypassKeywordRepository,
            com.agentscopea2a.v2.dimension.DimensionAliasRepository dimensionAliasRepository,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.PersonLedgerRepository> ledgerProvider) {
        return new SkillDimensionCollisionService(routingMetadataRepository::findActive,
                skillBypassKeywordRepository::findAllEnabled,
                dimensionAliasRepository::findAllEnabled,
                ledgerProvider::getIfAvailable);
    }

    @Bean
    public SkillVisibilityFilter skillVectorIndexVisibilityFilter(
            SkillRoutingMetadataRepository routingMetadataRepository,
            SkillUsageResolver skillUsageResolver,
            SkillBypassKeywordService skillBypassKeywordService,
            SkillKeywordPriorityRepository skillKeywordPriorityRepository,
            DimensionSpanScanner dimensionSpanScanner,
            com.agentscopea2a.v2.skills.DirectSkillExecutor directSkillExecutor,
            @Value("${harness.a2a.skill-context.routing.enabled:false}") boolean enabled,
            @Value("${harness.a2a.skill-context.max-visible-skills:5}") int maxVisibleSkills,
            @Value("${harness.a2a.skill-context.fallback-visible-skills:10}") int fallbackVisibleSkills,
            @Value("${harness.a2a.skill-routing.fallback-yield.enabled:false}") boolean fallbackYieldEnabled) {
        log.info("SkillVectorIndexVisibilityFilter: routingEnabled={}, maxVisible={}, fallbackVisible={}"
                + ", fallbackYield={}", enabled, maxVisibleSkills, fallbackVisibleSkills, fallbackYieldEnabled);
        return new SkillVectorIndexVisibilityFilter(routingMetadataRepository,
                newSelector(maxVisibleSkills, fallbackVisibleSkills, skillKeywordPriorityRepository,
                        dimensionSpanScanner, fallbackYieldEnabled),
                enabled, skillUsageResolver, skillBypassKeywordService, directSkillExecutor);
    }

    /**
     * selector 统一构造（docs/202612 卡口误路由方案 F1/F2 拍板③）：开关开启走行表原始行
     * （组作用域优先级 + 保底池级让位），关闭走旧全局索引构造器（行为逐字节一致）。
     */
    private static SkillCandidateSelector newSelector(int maxVisibleSkills, int fallbackVisibleSkills,
                                                      SkillKeywordPriorityRepository repo,
                                                      DimensionSpanScanner spanScanner,
                                                      boolean fallbackYieldEnabled) {
        if (fallbackYieldEnabled) {
            return new SkillCandidateSelector(maxVisibleSkills, fallbackVisibleSkills,
                    repo::findAllLines, spanScanner, true);
        }
        return new SkillCandidateSelector(maxVisibleSkills, fallbackVisibleSkills,
                repo::findAllEnabled, spanScanner);
    }

    /**
     * Skill 直接执行判定器 (绕过 LLM, docs/history/skill-direct-exec-plan.md)。
     * 默认关; 与 routing.enabled 互相独立 (只依赖 metadata 表有 script_id 的行)。
     * selector 与 visibility filter 同参新实例, 共享同一套打分语义。
     */
    @Bean
    public com.agentscopea2a.v2.skills.DirectSkillExecutor directSkillExecutor(
            SkillRoutingMetadataRepository routingMetadataRepository,
            SkillUsageResolver skillUsageResolver,
            SkillIndexRepository indexRepo,
            com.agentscopea2a.mapper.gauss.ScriptRegistryMapper scriptRegistryMapper,
            DimensionStateManager dimensionStateManager,
            ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            ObjectProvider<SkillBypassKeywordService> bypassKeywordServiceProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver> anchorResolverProvider,
            ObjectProvider<com.agentscopea2a.v2.dimension.PersonalDimensionResolver> personalResolverProvider,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            SkillKeywordPriorityRepository skillKeywordPriorityRepository,
            DimensionSpanScanner dimensionSpanScanner,
            @Value("${harness.a2a.skill-context.max-visible-skills:5}") int maxVisibleSkills,
            @Value("${harness.a2a.skill-context.fallback-visible-skills:10}") int fallbackVisibleSkills,
            @Value("${harness.a2a.skill-direct-exec.enabled:false}") boolean enabled,
            @Value("${harness.a2a.skill-direct-exec.followup-direct-exec.enabled:true}")
            boolean followupDirectEnabled,
            @Value("${harness.a2a.skill-direct-exec.followup-signal-keys:drillDown,dimension,timeRange}")
            String followupSignalKeys,
            @Value("${harness.a2a.skill-direct-exec.distribution-drill.enabled:true}")
            boolean distributionDrillEnabled,
            @Value("${harness.a2a.skill-direct-exec.product-line-group-expand.enabled:false}")
            boolean productLineGroupExpandEnabled,
            @Value("${harness.a2a.skill-direct-exec.multi.enabled:false}")
            boolean multiExecEnabled,
            com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository dimensionFamilyConfigRepository,
            com.agentscopea2a.v2.dimension.DimensionSignalConfigRepository dimensionSignalConfigRepository,
            com.agentscopea2a.v2.skills.S9ShapeConfigService s9ShapeConfigService,
            @Value("${harness.a2a.skill-direct-exec.s9-injection.enabled:false}")
            boolean s9InjectionEnabled,
            @Value("${harness.a2a.skill-routing.fallback-yield.enabled:false}") boolean fallbackYieldEnabled) {
        // DB 持久化白名单（管理页第三 Tab）优先于 application.properties 默认值
        String signalKeysFromDb = dimensionSignalConfigRepository.loadFollowupSignalKeys();
        if (signalKeysFromDb != null) {
            log.info("DirectSkillExecutor: followupSignalKeys overridden from dimension_signal_config: {}",
                    signalKeysFromDb);
            followupSignalKeys = signalKeysFromDb;
        }
        log.info("DirectSkillExecutor: directExecEnabled={}, followupDirectEnabled={}, followupSignalKeys={}"
                        + ", distributionDrillEnabled={}, multiExecEnabled={}, productLineGroupExpandEnabled={}"
                        + ", fallbackYield={}",
                enabled, followupDirectEnabled, followupSignalKeys, distributionDrillEnabled,
                multiExecEnabled, productLineGroupExpandEnabled, fallbackYieldEnabled);
        return new com.agentscopea2a.v2.skills.DirectSkillExecutor(
                routingMetadataRepository,
                newSelector(maxVisibleSkills, fallbackVisibleSkills, skillKeywordPriorityRepository,
                        dimensionSpanScanner, fallbackYieldEnabled),
                skillUsageResolver,
                indexRepo,
                scriptRegistryMapper,
                dimensionStateManager,
                versionPlanHookProvider,
                dimensionKeyRepoProvider,
                bypassKeywordServiceProvider,
                anchorResolverProvider,
                personalResolverProvider,
                objectMapper,
                enabled,
                followupDirectEnabled)
                .setFollowupSignalKeys(followupSignalKeys)
                .setDistributionDrillEnabled(distributionDrillEnabled)
                .setProductLineGroupExpandEnabled(productLineGroupExpandEnabled)
                .setMultiExecEnabled(multiExecEnabled)
                .setFamilyConfigRepository(dimensionFamilyConfigRepository)
                .setS9ShapeConfigService(s9ShapeConfigService)
                .setS9InjectionEnabled(s9InjectionEnabled);
    }

    /** S-9 Router 判决口 (拍板 C1 单一数据源双消费方): 与 param assembly 注入共用同一服务实例。 */
    @Bean
    public com.agentscopea2a.v2.router.DirectRouter directRouter(
            DimensionSpanScanner dimensionSpanScanner,
            com.agentscopea2a.v2.skills.S9ShapeConfigService s9ShapeConfigService,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.ResidualStripConfigRepository> residualStripRepoProvider,
            @Value("${harness.a2a.router.variant-span-consume.enabled:false}") boolean variantSpanConsumeEnabled,
            @Value("${harness.a2a.router.legacy-mix-demote-on-carry.enabled:false}") boolean legacyMixDemoteOnCarryEnabled) {
        com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository repo =
                dimensionKeyRepoProvider.getIfAvailable();
        com.agentscopea2a.v2.dimension.ResidualStripConfigRepository stripRepo =
                residualStripRepoProvider.getIfAvailable();
        return new com.agentscopea2a.v2.router.DirectRouter(dimensionSpanScanner, s9ShapeConfigService,
                repo == null ? null : repo::findAllEnabled, variantSpanConsumeEnabled,
                stripRepo == null ? null : stripRepo::loadStripWords, legacyMixDemoteOnCarryEnabled);
    }

    /** F-0 覆盖域词表 (I-2 禁硬编码): S-4 skill 层级关键词 ∪ S-3 tool 目录标签。 */
    @Bean
    public com.agentscopea2a.v2.router.CoverageDomainIndex directRouteCoverageDomainIndex(
            SkillRoutingMetadataRepository routingMetadataRepository,
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetadataRepository toolRoutingMetadataRepository) {
        return new com.agentscopea2a.v2.router.MetadataCoverageDomainIndex(
                routingMetadataRepository::findActive, toolRoutingMetadataRepository::findEnabled);
    }

    /** params_schema 只读供给 (IN-6): 直接执行轨为单一真相源, Router 不解析 JSON。 */
    @Bean
    public com.agentscopea2a.v2.router.SchemaProvider directRouteSchemaProvider(
            com.agentscopea2a.v2.skills.DirectSkillExecutor directSkillExecutor) {
        return directSkillExecutor::paramsSchemaFor;
    }

    /** §10.4 两段式挂接缝 (1A-2d): flag 默认 OFF = 行为与现状逐字节一致 (NG-19, §28.2)。 */
    @Bean
    public com.agentscopea2a.v2.router.DirectRouteSeam directRouteSeam(
            com.agentscopea2a.v2.skills.DirectSkillExecutor directSkillExecutor,
            com.agentscopea2a.v2.router.DirectRouter directRouter,
            com.agentscopea2a.v2.router.CoverageDomainIndex directRouteCoverageDomainIndex,
            com.agentscopea2a.v2.router.SchemaProvider directRouteSchemaProvider,
            @Value("${harness.a2a.direct-route.enabled:false}") boolean enabled) {
        log.info("DirectRouteSeam: routeFlagEnabled={}", enabled);
        return new com.agentscopea2a.v2.router.DirectRouteSeam(
                directSkillExecutor, directRouter, directRouteSchemaProvider,
                directRouteCoverageDomainIndex, enabled);
    }

    /**
     * Direct Probe 执行器 (§33 1A-4)：预算边界 E-3~E-7 配置源声明不硬编码，
     * 默认保守值 D-4。消费点 = 1A-8 双端点挂接 (PROBE_THEN_AGENT 分支)。
     */
    @Bean
    public com.agentscopea2a.v2.probe.DirectProbeExecutor directProbeExecutor(
            com.agentscopea2a.v2.tools.ScriptExecTool scriptExecTool,
            @Value("${harness.a2a.probe.max-invocations:2}") int probeMaxInvocations,
            @Value("${harness.a2a.probe.timeout-millis:60000}") long probeTimeoutMillis,
            @Value("${harness.a2a.probe.max-result-chars:100000}") int probeMaxResultChars) {
        return new com.agentscopea2a.v2.probe.DirectProbeExecutor(scriptExecTool,
                new com.agentscopea2a.v2.probe.ProbeBudget(
                        probeMaxInvocations, probeTimeoutMillis, probeMaxResultChars));
    }

    /**
     * Probe 证据会话级暂存 (§33 1A-6)：stream 服务缝内 put, EvidenceInjectionHook
     * 在 Agent PreCallEvent 读取, 挂接层轮末 clear (1A-8 接线)。单例复用。
     */
    @Bean
    public com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore() {
        return new com.agentscopea2a.v2.probe.ProbeEvidenceStore();
    }

    /**
     * Probe 满足度判定器 (docs/202612/残留门Probe满足度判定终局化方案.md §4.5)：
     * PROBE_SUCCESS 轮探测渲染后一次性 LLM 裁决, SATISFIED 终局省 Agent 轮 (J-1),
     * PARTIAL 注入未覆盖清单, 一切失败 fail-closed 回现状。flag OFF 不装配
     * (T-1 结构性保证, stream 服务 optional 注入判空)。模型实例默认回落
     * harness.a2a.model.default-model (拍板③, 质量优先), 可切轻量实例观察。
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            name = "harness.a2a.probe.satisfaction-judge.enabled", havingValue = "true")
    public com.agentscopea2a.v2.probe.ProbeSatisfactionJudge probeSatisfactionJudge(
            org.springframework.core.env.Environment env,
            @Value("${harness.a2a.probe.satisfaction-judge.timeout-millis:30000}") long timeoutMillis,
            @Value("${harness.a2a.probe.prompt-view.enabled:false}") boolean promptViewEnabled,
            @Value("${harness.a2a.probe.prompt-view.max-rows:20}") int promptViewMaxRows,
            @Value("${harness.a2a.probe.prompt-view.max-cols:16}") int promptViewMaxCols) {
        String instance = env.getProperty("harness.a2a.probe.satisfaction-judge.model-instance", "");
        if (instance == null || instance.isBlank()) {
            instance = env.getProperty("harness.a2a.model.default-model", "glm-main");
        }
        String apiKey = env.getProperty("harness.a2a.model.instances." + instance + ".api-key", "");
        String baseUrl = env.getProperty("harness.a2a.model.instances." + instance + ".base-url", "");
        String modelName = env.getProperty("harness.a2a.model.instances." + instance + ".name", "");
        log.info("ProbeSatisfactionJudge: enabled=true model-instance={} timeoutMillis={}",
                instance, timeoutMillis);
        io.agentscope.extensions.model.openai.OpenAIChatModel judgeModel =
                io.agentscope.extensions.model.openai.OpenAIChatModel.builder()
                        .apiKey(apiKey)
                        .baseUrl(baseUrl)
                        .modelName(modelName)
                        .stream(true)
                        .build();
        com.agentscopea2a.v2.dimension.OpenAILlmDimensionService callService =
                new com.agentscopea2a.v2.dimension.OpenAILlmDimensionService(judgeModel);
        return new com.agentscopea2a.v2.probe.ProbeSatisfactionJudge(callService::call, timeoutMillis,
                new com.agentscopea2a.v2.probe.PromptStdoutView.Options(
                        promptViewEnabled, promptViewMaxRows, promptViewMaxCols));
    }

    /**
     * Evidence-Augmented Agent Fallback 注入 hook (Doc 2 §20/§21；§33 1A-6)：
     * Agent Fallback 轮把 Probe 证据 + 覆盖缺口 + 八项输入以 system prompt 块注入
     * (NG-12 完整原始请求 / NG-13 探测≠完整答案 / ACX-1 不强制复用)。
     * 无证据零注入；注册进 runner 链 = 1A-8 挂接。默认 true：无 Probe 轮时 store
     * 恒空零注入（惰性）；Probe 轮本身受直接执行路由开关门控，单独回退可用本开关。
     */
    @Bean
    public com.agentscopea2a.v2.hooks.EvidenceInjectionHook evidenceInjectionHook(
            com.agentscopea2a.v2.probe.ProbeEvidenceStore probeEvidenceStore,
            @Value("${harness.a2a.probe.evidence-injection.enabled:true}") boolean enabled,
            @Value("${harness.a2a.probe.prompt-view.enabled:false}") boolean promptViewEnabled,
            @Value("${harness.a2a.probe.prompt-view.max-rows:20}") int promptViewMaxRows,
            @Value("${harness.a2a.probe.prompt-view.max-cols:16}") int promptViewMaxCols) {
        log.info("EvidenceInjectionHook: enabled={}, promptViewEnabled={}, maxRows={}, maxCols={}",
                enabled, promptViewEnabled, promptViewMaxRows, promptViewMaxCols);
        return new com.agentscopea2a.v2.hooks.EvidenceInjectionHook(probeEvidenceStore, enabled,
                new com.agentscopea2a.v2.probe.PromptStdoutView.Options(
                        promptViewEnabled, promptViewMaxRows, promptViewMaxCols));
    }


    /**
     * 追问轮上下文注入 hook (docs/202610/skill-direct-exec-followup-plan.md §3.3):
     * 把上次直接执行快照 (question/skill/script_id/params/result 摘要) 注入 system prompt,
     * 让 LLM 在追问轮 (「9月的呢」) 复用参数走原链路。无快照不注入, 与现状逐字节一致。
     */
    @Bean
    public com.agentscopea2a.v2.hooks.LastDirectExecContextHook lastDirectExecContextHook(
            com.agentscopea2a.v2.skills.DirectSkillExecutor directSkillExecutor,
            @Value("${harness.a2a.skill-direct-exec.followup-context.enabled:true}") boolean enabled) {
        log.info("LastDirectExecContextHook: enabled={}", enabled);
        return new com.agentscopea2a.v2.hooks.LastDirectExecContextHook(directSkillExecutor, enabled);
    }

    /**
     * Knowledge dynamic retrieval hook - injects files from {@code knowledge-dynamic/} into the
     * system prompt when the user's question matches keywords in {@code knowledge-index.yaml}.
     * v2 port of the v1 hook at {@code com.agentscopea2a.harness.hooks.KnowledgeRetrievalHook}
     * (Maven-excluded). {@code knowledge/} is always loaded by the JAR-internal
     * {@code WorkspaceContextHook}; {@code knowledge-dynamic/} files are on-demand only.
     */
    @Bean
    public KnowledgeRetrievalHook knowledgeRetrievalHook(
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            @Value("${harness.knowledge.retrieval.enabled:true}") boolean enabled) {
        Path workspace = Paths.get(workspacePath).toAbsolutePath();
        Path knowledgeDynamicDir = workspace.resolve("knowledge-dynamic");
        log.info("KnowledgeRetrievalHook: enabled={}, knowledgeDynamicDir={}", enabled, knowledgeDynamicDir);
        return new KnowledgeRetrievalHook(knowledgeDynamicDir, enabled);
    }

    /**
     * Current in-build version plan hook - queries {@code rdc_train_calendar} on the
     * gauss-common datasource (TTL cached) and injects the live 当前在建版本 list into the
     * system prompt, superseding the hardcoded default in KNOWLEDGE.md.
     * See docs/202610/当前在建版本动态注入方案.md.
     */
    @Bean
    public VersionPlanKnowledgeHook versionPlanKnowledgeHook(
            @Qualifier(GaussCommonConfig.DS_NAME) DataSource gaussCommonDataSource,
            @Value("${harness.knowledge.version-plan.enabled:true}") boolean enabled,
            @Value("${harness.knowledge.version-plan.cache-ttl-seconds:1800}") long cacheTtlSeconds) {
        log.info("VersionPlanKnowledgeHook: enabled={}, cacheTtlSeconds={}", enabled, cacheTtlSeconds);
        return new VersionPlanKnowledgeHook(new JdbcTemplate(gaussCommonDataSource), enabled, cacheTtlSeconds);
    }

    /**
     * PR2 - automatic skill synthesis (cache-MISS path). PreCall hook that bumps the
     * {@code skill_candidate} row for the user question's fingerprint and dispatches async
     * distillation when the threshold is crossed. v2 port of the v1
     * {@code com.agentscopea2a.harness.hooks.SkillSynthesisHook} (Maven-excluded).
     *
     * <p>The cache-HIT path was deprecated (ResponseCache HIT disabled); only the MISS path
     * is migrated. Without this hook, {@code skill_candidate.hit_count} never increments on
     * chat requests and online bump-to-distill never fires (only nightly digestion can).
     *
     * <p>2026/11/19 自进化整链废弃: bean 仅在 harness.skills.auto-synth.enabled=true 时装配
     * (缺失即不创建), 与 metricClassificationService / skillDistiller / skillSynthesisRunner
     * 同一开关, 避免 bean 级联注入在部分条件化时启动炸。
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public SkillSynthesisHook skillSynthesisHook(
            SkillSynthesisRunner skillSynthesisRunner,
            MetricClassificationService metricClassificationService,
            FingerprintCalculator fingerprintCalculator) {
        log.info(
                "SkillSynthesisHook: auto-synth enabled={}, threshold={}",
                skillSynthesisRunner.enabled(),
                skillSynthesisRunner.threshold());
        return new SkillSynthesisHook(
                skillSynthesisRunner,
                metricClassificationService,
                fingerprintCalculator);
    }

    /**
     * PR4 - failure-feedback closed loop. PreCall+PostCall hook that credits success/failure
     * counts to retrieved skills based on python_exec retry signals and cross-turn user
     * rejection keywords. When failure_rate exceeds the threshold, dispatches async evolve
     * via {@link SkillEvolutionRunner}. v2 port of the v1
     * {@code com.agentscopea2a.harness.hooks.SkillEvolutionHook} (Maven-excluded).
     *
     * <p>Without this hook, {@code skill_index.success_count}/{@code failure_count} never
     * increment on chat requests and online PR4 evolution never fires (only nightly digestion
     * can trigger evolution, and only when no user skill covers the same fingerprint).
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public SkillEvolutionHook skillEvolutionHook(
            SkillEvolutionRunner skillEvolutionRunner,
            FingerprintCalculator fingerprintCalculator,
            SkillIndexRepository indexRepo,
            @Value("${harness.skills.evolution.enabled:false}") boolean evolutionEnabled,
            @Value("${harness.skills.evolution.fail-rate-evolve:0.3}") double failRateEvolve,
            @Value("${harness.skills.evolution.min-uses-evolve:5}") int minUsesEvolve,
            @Value("${harness.skills.evolution.rejection-keywords:不对,错了,重算,重新,不是这样,不正确}") String rejectionKeywords) {
        log.info(
                "SkillEvolutionHook: enabled={}, failRateEvolve={}, minUsesEvolve={}, rejectionKeywords={}",
                evolutionEnabled,
                failRateEvolve,
                minUsesEvolve,
                rejectionKeywords);
        return new SkillEvolutionHook(
                skillEvolutionRunner,
                rejectionKeywords,
                fingerprintCalculator,
                indexRepo);
    }

    // ── Stage 7: Skill candidate + metric classification + fingerprint ─────────

    @Bean
    public SkillCandidateRepository skillCandidateRepository(
            @org.springframework.beans.factory.annotation.Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        SkillCandidateRepository repo = new SkillCandidateRepository(dataSource);
        repo.initSchema();
        return repo;
    }

    /**
     * 指标语义分类 (metric-classification) — 2026/11/19 随自进化整链废弃:
     * 仅在 harness.skills.auto-synth.enabled=true 时装配。metric-categories.yaml 已删除,
     * 装配时走内置 9 类默认词条 (init() 的 not-found 分支)。
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public MetricClassificationService metricClassificationService(
            SkillCandidateRepository candidateRepo,
            @Value("${harness.a2a.model.instances.light-classifier.api-key}") String lightApiKey,
            @Value("${harness.a2a.model.instances.light-classifier.base-url}") String lightBaseUrl,
            @Value("${harness.a2a.model.instances.light-classifier.name}") String lightModelName,
            @Value("${harness.skills.metric-classification.enabled:true}") boolean enabled,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath) {
        Model lightModel = null;
        if (enabled) {
            try {
                lightModel = OpenAIChatModel.builder()
                        .apiKey(lightApiKey)
                        .baseUrl(lightBaseUrl)
                        .modelName(lightModelName)
                        .stream(true)
                        .build();
                log.info("MetricClassificationService: light model '{}' initialized", lightModelName);
            } catch (Exception e) {
                log.warn("MetricClassificationService: failed to create light model: {}", e.getMessage());
            }
        }
        Path wp = Paths.get(workspacePath).toAbsolutePath();
        MetricClassificationService svc = new MetricClassificationService(candidateRepo, lightModel, enabled, wp);
        svc.init();
        return svc;
    }

    @Bean
    public FingerprintCalculator fingerprintCalculator(
            DimensionStateManager dimensionStateManager,
            ObjectProvider<MetricClassificationService> metricClassifierProvider) {
        // metric-classification bean 已随自进化整链条件化, 缺失时传 null →
        // FingerprintCalculator.computeMetric 的 tag 恒为 "general" (仅影响废弃链路)。
        return new FingerprintCalculator(dimensionStateManager, metricClassifierProvider.getIfAvailable());
    }

    // ── Stage 8: Skill distiller (foundation for synthesis/evolution/digestion) ─────────

    /**
     * Distills an exemplar user question (+ optional recent trace) into the body of a SKILL.md.
     *
     * <p>Stage 8: migrated from {@code com.agentscopea2a.harness.skills.SkillDistiller}
     * (Maven-excluded v1 package) to v2. Uses the light-classifier model (same as
     * {@link #metricClassificationService}) to keep LLM cost low - distillation runs
     * off the request hot path so latency doesn't matter.
     *
     * <p>2026/11/19 自进化整链废弃: 随 harness.skills.auto-synth.enabled 条件化,
     * 默认不再装配 (省去启动时无条件构建 light-classifier OpenAIChatModel 客户端)。
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public SkillDistiller skillDistiller(
            MetricClassificationService metricClassificationService,
            ObjectProvider<EpisodicMemory> episodicMemoryProvider,
            @Value("${harness.a2a.model.instances.light-classifier.api-key}") String lightApiKey,
            @Value("${harness.a2a.model.instances.light-classifier.base-url}") String lightBaseUrl,
            @Value("${harness.a2a.model.instances.light-classifier.name}") String lightModelName,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath) {
        Model lightModel = OpenAIChatModel.builder()
                .apiKey(lightApiKey)
                .baseUrl(lightBaseUrl)
                .modelName(lightModelName)
                .stream(true)
                .build();
        Path workspace = Paths.get(workspacePath).toAbsolutePath();
        return new SkillDistiller(lightModel, episodicMemoryProvider, metricClassificationService, workspace);
    }

    /**
     * Shared "count -> maybe distill" pipeline for both the Cache MISS path
     * and Cache HIT path. Stage 8: migrated from {@code com.agentscopea2a.harness.skills.SkillSynthesisRunner}
     * (Maven-excluded v1 package) to v2.
     *
     * <p>2026/11/19 自进化整链废弃: 随 harness.skills.auto-synth.enabled 条件化。
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public SkillSynthesisRunner skillSynthesisRunner(
            SkillCandidateRepository candidateRepo,
            SkillIndexRepository indexRepo,
            SkillDistiller skillDistiller,
            ObjectProvider<EpisodicMemory> episodicMemoryProvider,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            @Value("${harness.skills.auto-synth.enabled:false}") boolean enabled,
            @Value("${harness.skills.auto-synth.threshold:3}") int hitThreshold,
            @Value("${harness.skills.auto-synth.via-subagent:true}") boolean viaSubagent) {
        Path skillsDir = Paths.get(workspacePath).toAbsolutePath().resolve("skills-auto");
        return new SkillSynthesisRunner(
                candidateRepo,
                indexRepo,
                skillDistiller,
                episodicMemoryProvider,
                skillsDir,
                enabled,
                hitThreshold,
                viaSubagent);
    }

    /**
     * PR4 - failure-feedback closed loop. Stage 8: migrated from
     * {@code com.agentscopea2a.harness.skills.SkillEvolutionRunner} (Maven-excluded v1 package) to v2.
     *
     * <p>2026/11/19 自进化整链废弃: 直接注入 SkillDistiller (已条件化), 本 bean 必须同开关条件化。
     */
    @Bean
    @ConditionalOnProperty(name = "harness.skills.auto-synth.enabled", matchIfMissing = false)
    public SkillEvolutionRunner skillEvolutionRunner(
            SkillIndexRepository indexRepo,
            SkillDistiller skillDistiller,
            DataSource dataSource,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            @Value("${harness.skills.evolution.enabled:false}") boolean enabled,
            @Value("${harness.skills.evolution.fail-rate-evolve:0.3}") double failRateEvolve,
            @Value("${harness.skills.evolution.fail-rate-blacklist:0.6}") double failRateBlacklist,
            @Value("${harness.skills.evolution.min-uses-evolve:5}") int minUsesEvolve,
            @Value("${harness.skills.evolution.min-uses-blacklist:10}") int minUsesBlacklist) {
        Path skillsDir = Paths.get(workspacePath).toAbsolutePath().resolve("skills-auto");
        return new SkillEvolutionRunner(
                indexRepo,
                skillDistiller,
                dataSource,
                skillsDir,
                enabled,
                failRateEvolve,
                failRateBlacklist,
                minUsesEvolve,
                minUsesBlacklist);
    }

    /**
     * 页面 Skill 双写桥接 - 把 SkillManageService 的写操作同步到检索链路
     *（skill_index 表 + SKILL.md + embedding），让页面创建的 Skill 能被对话加载。
     *
     * <p>用 ObjectProvider 注入到 SkillManageService，避免启动顺序问题。
     * 可通过 {@code harness.skills.page-bridge.enabled=false} 关闭。
     */
    @Bean
    public SkillManageBridge skillManageBridge(SkillIndexRepository indexRepo,
                                               SkillRoutingMetadataRepository routingMetadataRepository) {
        return new SkillManageBridge(indexRepo, routingMetadataRepository);
    }

    /**
     * WriteMarkdownTool Bean - 将 HtmlReportRenderer 渲染后的 HTML 报告内容写入 workspace 下文件（类名历史保留）。
     *
     * <p>仅由 SkillJobScheduler 在 Agent 执行完成后直接 Java 调用，不注册到 toolkit，
     * 不通过 tool_call 机制暴露给 AI。
     * 使用 Supplier 延迟解析 WriteCallback（即 SkillJobScheduler），
     * 避免 WriteMarkdownTool ↔ SkillJobScheduler 循环依赖：
     * ObjectProvider.getIfAvailable() 在 bean 创建时即调用，无法真正延迟；
     * Supplier.get() 推迟到 writeMarkdown() 运行时调用，此时 Scheduler 已完成初始化。
     */
    @Bean
    public WriteMarkdownTool writeMarkdownTool(
            ObjectProvider<WriteCallback> writeCallbackProvider,
            SkillStorageProperties storageProperties) {
        return new WriteMarkdownTool(
                writeCallbackProvider::getIfAvailable,
                storageProperties.getJobReportDir(),
                storageProperties.getJobBackupDir());
    }
}
