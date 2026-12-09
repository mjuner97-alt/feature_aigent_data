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

import com.agentscopea2a.entity.UrlShortenerRecord;
import com.agentscopea2a.mapper.gauss.ScriptRegistryMapper;
import com.agentscopea2a.mapper.gauss.SqlRegistryMapper;
import com.agentscopea2a.mapper.gauss.UrlShortenerMapper;
import com.agentscopea2a.v2.config.V2SandboxConfig.SandboxPropertiesV2;
import com.agentscopea2a.v2.service.DownloadContentService;
import com.agentscopea2a.v2.service.UrlShortenerService;
import com.agentscopea2a.v2.skills.SkillEntry;
import com.agentscopea2a.v2.skills.SkillIndexRepository;
import com.agentscopea2a.v2.skills.SkillRoutingMetadataRepository;
import com.agentscopea2a.v2.skills.SkillRoutingTagDictionary;
import com.agentscopea2a.v2.tools.AgentTools;
import com.agentscopea2a.v2.tools.ArithTool;
import com.agentscopea2a.v2.tools.ClickHouseWideTableMetricsTool;
import com.agentscopea2a.v2.tools.DataPrimitivesTool;
import com.agentscopea2a.v2.tools.CsvDownloadTool;
import com.agentscopea2a.v2.tools.PythonExecTool;
import com.agentscopea2a.v2.tools.QualityTools;
import com.agentscopea2a.v2.tools.ScriptExecTool;
import com.agentscopea2a.v2.tools.SkillSaveTool;
import com.agentscopea2a.v2.tools.SqlRegistryExecTool;
import com.agentscopea2a.v2.tools.ToolRoutersIndex;
import com.agentscopea2a.v2.tools.ToolIndexTool;
import com.agentscopea2a.v2.tools.ToolSearchTool;
import com.agentscopea2a.v2.tools.V2ToolGroupAdapter;
import com.agentscopea2a.v2.tools.WideTableMetricsTool;
import com.agentscopea2a.v2.toolrouting.ToolIndexService;
import com.agentscopea2a.v2.toolrouting.ToolRoutingAvailabilityResolver;
import com.agentscopea2a.v2.toolrouting.ToolRoutingCatalogService;
import com.agentscopea2a.v2.toolrouting.ToolRoutingMetadataRepository;
import com.agentscopea2a.v2.toolrouting.ToolRoutingScanService;
import com.agentscopea2a.v2.toolrouting.ToolRoutingTagDictionary;
import com.agentscopea2a.v2.toolrouting.UnifiedToolMetadataService;
import com.agentscopea2a.v2.governance.GovernanceEmbeddingCache;
import com.agentscopea2a.v2.governance.JdbcSkillDescriptionSource;
import com.agentscopea2a.v2.governance.SkillDescriptionSource;
import com.agentscopea2a.v2.skills.EmbeddingClient;
import com.agentscopea2a.v2.registry.service.ScriptSourceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * v2 tool wiring: creates beans for migrated tools + tool router + PythonExecProperties.
 *
 * <p>Replaces v1's Spring component-scanned tools. All beans here use constructor injection
 * instead of {@code @Autowired} field injection.
 *
 * <p>Tool routing strategy:
 * <ul>
 *   <li>{@link ToolRoutersIndex} - meta-tool that discovers {@code @Tool} methods on
 *       {@link AgentTools} and {@link DataPrimitivesTool} via reflection, and dispatches
 *       JSON-parameter calls through {@code router_tool}.</li>
 *   <li>{@link SkillSaveTool} - registered directly on the agent builder (not through the router).</li>
 *   <li>{@link PythonExecTool} - conditional on sandbox profile being enabled.</li>
 * </ul>
 */
@Configuration
public class V2ToolConfig {

    private static final Logger log = LoggerFactory.getLogger(V2ToolConfig.class);

    // ── Python execution timeout properties ────────────────────────────────
    /**
     * Per-tool timeout knobs for {@code python_exec}.
     * Mirrors v1 {@code PythonExecProperties} but as a simple POJO (not component-scanned).
     */
    public static class PythonExecPropertiesV2 {
        private int defaultTimeoutSeconds = 60;
        private int maxTimeoutSeconds = 300;

        public int getDefaultTimeoutSeconds() { return defaultTimeoutSeconds; }
        public void setDefaultTimeoutSeconds(int defaultTimeoutSeconds) {
            this.defaultTimeoutSeconds = defaultTimeoutSeconds;
        }
        public int getMaxTimeoutSeconds() { return maxTimeoutSeconds; }
        public void setMaxTimeoutSeconds(int maxTimeoutSeconds) {
            this.maxTimeoutSeconds = maxTimeoutSeconds;
        }
    }

    // ── Skill index repository ────────────────────────────────────────────
    @Bean
    public SkillIndexRepository skillIndexRepository(
            @org.springframework.beans.factory.annotation.Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        log.info("SkillIndexRepository: wired (GaussDB-backed)");
        return new SkillIndexRepository(dataSource);
    }

    @Bean
    public SkillRoutingMetadataRepository skillRoutingMetadataRepository(
            @org.springframework.beans.factory.annotation.Qualifier("gaussCustomerDataSource") DataSource dataSource,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            SkillRoutingTagDictionary skillRoutingTagDictionary,
            @org.springframework.beans.factory.annotation.Value(
                    "${harness.a2a.skill-context.metadata-cache-ttl-ms:30000}") long metadataCacheTtlMillis) {
        log.info("SkillRoutingMetadataRepository: wired (GaussDB-backed, cacheTtl={}ms)", metadataCacheTtlMillis);
        return new SkillRoutingMetadataRepository(dataSource, objectMapper, metadataCacheTtlMillis,
                skillRoutingTagDictionary);
    }

    /** Skill 侧独立标签词典 (仅业务主题), 与 tool_route_tag_dictionary 分离。 */
    @Bean
    public SkillRoutingTagDictionary skillRoutingTagDictionary(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        return new SkillRoutingTagDictionary(dataSource);
    }

    // ── Unified SQL/API/SCRIPT routing catalog ────────────────────────────
    @Bean
    public ToolRoutingTagDictionary toolRoutingTagDictionary(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        return new ToolRoutingTagDictionary(dataSource);
    }

    // ── Governance: overlap + similarity detection ─────────────────────────
    @Bean
    public SkillDescriptionSource skillDescriptionSource(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        return new JdbcSkillDescriptionSource(dataSource);
    }

    /**
     * 治理描述向量缓存。EmbeddingClient 当前不装配 (harness.embedding.* 已删) 时
     * semanticAvailable()=false, 重叠/相似检测自动降级为纯文本信号。
     */
    @Bean
    public GovernanceEmbeddingCache governanceEmbeddingCache(
            ObjectProvider<EmbeddingClient> embeddingClientProvider,
            SkillDescriptionSource skillDescriptionSource,
            ToolRoutingMetadataRepository toolRoutingMetadataRepository) {
        log.info("GovernanceEmbeddingCache: wired (semanticAvailable={})",
                embeddingClientProvider.getIfAvailable() != null);
        return new GovernanceEmbeddingCache(embeddingClientProvider.getIfAvailable(),
                skillDescriptionSource, toolRoutingMetadataRepository);
    }

    @Bean
    public com.agentscopea2a.v2.governance.SkillToolOverlapService skillToolOverlapService(
            SkillRoutingMetadataRepository skillRoutingMetadataRepository,
            SkillIndexRepository skillIndexRepository,
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            com.agentscopea2a.v2.governance.GovernanceEmbeddingCache governanceEmbeddingCache,
            SkillDescriptionSource skillDescriptionSource,
            @Value("${harness.a2a.governance.overlap.cosine-threshold:0.80}") double cosineThreshold,
            @Value("${harness.a2a.governance.overlap.cosine-high-threshold:0.88}") double cosineHighThreshold,
            @Value("${harness.a2a.governance.overlap.name-similarity-threshold:0.85}") double nameSimilarityThreshold,
            @Value("${harness.a2a.governance.overlap.cache-ttl-ms:300000}") long cacheTtlMillis) {
        log.info("SkillToolOverlapService: wired (cosine={}, ttl={}ms)", cosineThreshold, cacheTtlMillis);
        return new com.agentscopea2a.v2.governance.SkillToolOverlapService(
                skillRoutingMetadataRepository, skillIndexRepository, toolRoutingMetadataRepository,
                governanceEmbeddingCache, skillDescriptionSource,
                cosineThreshold, cosineHighThreshold, nameSimilarityThreshold,
                cacheTtlMillis);
    }

    @Bean
    public com.agentscopea2a.v2.governance.SkillSkillOverlapService skillSkillOverlapService(
            SkillRoutingMetadataRepository skillRoutingMetadataRepository,
            SkillIndexRepository skillIndexRepository,
            com.agentscopea2a.v2.governance.GovernanceEmbeddingCache governanceEmbeddingCache,
            SkillDescriptionSource skillDescriptionSource,
            @Value("${harness.a2a.governance.overlap.cosine-threshold:0.80}") double cosineThreshold,
            @Value("${harness.a2a.governance.overlap.cosine-high-threshold:0.88}") double cosineHighThreshold,
            @Value("${harness.a2a.governance.overlap.name-similarity-threshold:0.85}") double nameSimilarityThreshold,
            @Value("${harness.a2a.governance.overlap.cache-ttl-ms:300000}") long cacheTtlMillis) {
        log.info("SkillSkillOverlapService: wired (cosine={}, ttl={}ms)", cosineThreshold, cacheTtlMillis);
        return new com.agentscopea2a.v2.governance.SkillSkillOverlapService(
                skillRoutingMetadataRepository, skillIndexRepository,
                governanceEmbeddingCache, skillDescriptionSource,
                cosineThreshold, cosineHighThreshold, nameSimilarityThreshold, cacheTtlMillis);
    }

    /** Skill 路由启动期重叠审计: block-skill-overlap=true 时自愈优先、阻断兜底 (默认关闭零开销)。 */
    @Bean
    public com.agentscopea2a.v2.skills.SkillRoutingStartupAudit skillRoutingStartupAudit(
            com.agentscopea2a.v2.governance.SkillSkillOverlapService skillSkillOverlapService,
            SkillRoutingMetadataRepository skillRoutingMetadataRepository,
            @Value("${harness.a2a.skill-routing.block-skill-overlap:false}") boolean blockSkillOverlap,
            @Value("${harness.a2a.skill-routing.block-skill-overlap-max-skills:4}") int blockSkillOverlapMaxSkills) {
        log.info("SkillRoutingStartupAudit: wired (block-skill-overlap={}, max-skills={})",
                blockSkillOverlap, blockSkillOverlapMaxSkills);
        return new com.agentscopea2a.v2.skills.SkillRoutingStartupAudit(
                skillSkillOverlapService, skillRoutingMetadataRepository,
                blockSkillOverlap, blockSkillOverlapMaxSkills);
    }

    @Bean
    public com.agentscopea2a.v2.governance.ToolToolOverlapService toolToolOverlapService(
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            com.agentscopea2a.v2.governance.GovernanceEmbeddingCache governanceEmbeddingCache,
            org.springframework.beans.factory.ObjectProvider<UnifiedToolMetadataService> unifiedToolMetadataServiceProvider,
            ToolRoutingScanService toolRoutingScanService,
            @Value("${harness.a2a.governance.overlap.cosine-threshold:0.80}") double cosineThreshold,
            @Value("${harness.a2a.governance.overlap.cosine-high-threshold:0.88}") double cosineHighThreshold,
            @Value("${harness.a2a.governance.overlap.name-similarity-threshold:0.85}") double nameSimilarityThreshold,
            @Value("${harness.a2a.governance.overlap.cache-ttl-ms:300000}") long cacheTtlMillis) {
        UnifiedToolMetadataService unifiedToolMetadataService = unifiedToolMetadataServiceProvider.getIfAvailable();
        log.info("ToolToolOverlapService: wired (cosine={}, ttl={}ms, signatureEvidence={})",
                cosineThreshold, cacheTtlMillis, unifiedToolMetadataService != null);
        return new com.agentscopea2a.v2.governance.ToolToolOverlapService(
                toolRoutingMetadataRepository, governanceEmbeddingCache, unifiedToolMetadataService,
                toolRoutingScanService,
                cosineThreshold, cosineHighThreshold, nameSimilarityThreshold, cacheTtlMillis);
    }

    @Bean
    public com.agentscopea2a.v2.governance.SkillDescriptionSimilarityService skillDescriptionSimilarityService(
            SkillDescriptionSource skillDescriptionSource,
            SkillRoutingMetadataRepository skillRoutingMetadataRepository,
            com.agentscopea2a.v2.governance.GovernanceEmbeddingCache governanceEmbeddingCache,
            @Value("${harness.a2a.governance.similarity.enabled:true}") boolean enabled,
            @Value("${harness.a2a.governance.similarity.cosine-threshold:0.85}") double cosineThreshold,
            @Value("${harness.a2a.governance.similarity.name-levenshtein-threshold:0.85}") double nameLevenshteinThreshold,
            @Value("${harness.a2a.governance.similarity.jaccard-threshold:0.60}") double jaccardThreshold) {
        log.info("SkillDescriptionSimilarityService: wired (enabled={}, cosine={}, jaccard={})",
                enabled, cosineThreshold, jaccardThreshold);
        return new com.agentscopea2a.v2.governance.SkillDescriptionSimilarityService(
                enabled, skillDescriptionSource, skillRoutingMetadataRepository, governanceEmbeddingCache,
                cosineThreshold, nameLevenshteinThreshold, jaccardThreshold);
    }

    @Bean
    public ToolRoutingMetadataRepository toolRoutingMetadataRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            ToolRoutingTagDictionary toolRoutingTagDictionary,
            @Value("${harness.a2a.tool-routing.metadata-cache-ttl-ms:30000}") long cacheTtlMillis) {
        return new ToolRoutingMetadataRepository(dataSource, objectMapper, toolRoutingTagDictionary, cacheTtlMillis);
    }

    @Bean
    public ToolRoutingAvailabilityResolver toolRoutingAvailabilityResolver(
            SqlRegistryMapper sqlRegistryMapper,
            ScriptRegistryMapper scriptRegistryMapper,
            ToolRoutersIndex toolRoutersIndex,
            ScriptSourceService scriptSourceService) {
        return new ToolRoutingAvailabilityResolver(sqlRegistryMapper, scriptRegistryMapper,
                toolRoutersIndex, scriptSourceService);
    }

    @Bean
    public ToolRoutingCatalogService toolRoutingCatalogService(
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            ToolRoutingAvailabilityResolver toolRoutingAvailabilityResolver,
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics) {
        return new ToolRoutingCatalogService(toolRoutingMetadataRepository,
                toolRoutingAvailabilityResolver, toolRoutingMetrics);
    }

    /**
     * skill 引用 → source 自动补全扫描器（P1'，方案 §3.2 v3.1 + 前案 B2 提案闭环）。
     * 启动后台扫一次 + TTL 兜底循环（interval<=0 关闭循环）；管理端点
     * POST /api/tool-routing/scan-skill-refs 手动触发。提案一律 enabled=false，人工审核启用。
     */
    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public com.agentscopea2a.v2.toolrouting.SkillToolReferenceScanner skillToolReferenceScanner(
            com.agentscopea2a.v2.skills.SkillRoutingMetadataRepository skillRoutingMetadataRepository,
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            ScriptRegistryMapper scriptRegistryMapper,
            SqlRegistryMapper sqlRegistryMapper,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            @Value("${harness.a2a.tool-search.skill-ref-scan-interval-ms:600000}") long scanIntervalMillis) {
        log.info("SkillToolReferenceScanner: wired (workspace={}, interval={}ms)",
                workspacePath, scanIntervalMillis);
        return new com.agentscopea2a.v2.toolrouting.SkillToolReferenceScanner(
                skillRoutingMetadataRepository, toolRoutingMetadataRepository,
                scriptRegistryMapper, sqlRegistryMapper,
                java.nio.file.Paths.get(workspacePath), scanIntervalMillis);
    }

    @Bean
    public com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics(
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meterRegistryProvider) {
        return new com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics(meterRegistryProvider.getIfAvailable());
    }

    @Bean
    public ToolIndexService toolIndexService(
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics,
            @Value("${harness.a2a.tool-routing.default-limit:10}") int defaultLimit,
            @Value("${harness.a2a.tool-routing.max-limit:20}") int maxLimit) {
        return new ToolIndexService(defaultLimit, maxLimit, toolRoutingMetrics);
    }

    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public com.agentscopea2a.v2.toolrouting.ToolRoutingStartupAudit toolRoutingStartupAudit(
            com.agentscopea2a.v2.toolrouting.ToolRoutingScanService scanService,
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics,
            @Value("${harness.a2a.tool-routing.strict-startup:false}") boolean strictStartup,
            com.agentscopea2a.v2.governance.ToolToolOverlapService toolToolOverlapService,
            @Value("${harness.a2a.tool-routing.block-tool-overlap:false}") boolean blockToolOverlap,
            @Value("${harness.a2a.tool-routing.block-tool-overlap-max-tools:4}") int blockToolOverlapMaxTools) {
        log.info("ToolRoutingStartupAudit: wired (strict-startup={}, block-tool-overlap={}, max-tools={})",
                strictStartup, blockToolOverlap, blockToolOverlapMaxTools);
        return new com.agentscopea2a.v2.toolrouting.ToolRoutingStartupAudit(scanService,
                toolRoutingMetadataRepository, toolRoutingMetrics, strictStartup,
                toolToolOverlapService, blockToolOverlap, blockToolOverlapMaxTools);
    }

    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public UnifiedToolMetadataService unifiedToolMetadataService(
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            ToolRoutingAvailabilityResolver toolRoutingAvailabilityResolver,
            SqlRegistryMapper sqlRegistryMapper,
            ScriptRegistryMapper scriptRegistryMapper,
            ObjectProvider<com.agentscopea2a.v2.toolrouting.ApiToolMetadataProvider> apiToolMetadataProvider,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics) {
        return new UnifiedToolMetadataService(toolRoutingMetadataRepository, toolRoutingAvailabilityResolver,
                sqlRegistryMapper, scriptRegistryMapper, apiToolMetadataProvider, objectMapper,
                toolRoutingMetrics);
    }

    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public ToolIndexTool toolIndexTool(ToolRoutingCatalogService toolRoutingCatalogService,
                                       ToolIndexService toolIndexService,
                                       ToolRoutingMetadataRepository toolRoutingMetadataRepository,
                                       SqlRegistryMapper sqlRegistryMapper,
                                       ScriptRegistryMapper scriptRegistryMapper) {
        return new ToolIndexTool(toolRoutingCatalogService, toolIndexService,
                toolRoutingMetadataRepository, sqlRegistryMapper, scriptRegistryMapper);
    }

    // ── tool_search (L1 语义检索, 方案 v3 docs/202612/tool_shortlist语义预路由80-20分层方案.md) ──
    /**
     * tool_search 专用向量缓存：embed 源 = description+tags 拼接（v3.1 增厚），与
     * governance 治理缓存物理隔离。无 provider 时 semanticAvailable()=false，tool_search
     * 整体降级走 tool_index。预热在 tool-routing.enabled 下启动即跑（与开关解耦——
     * 灰度开启时无需重启预热）。
     */
    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public com.agentscopea2a.v2.toolrouting.ToolSearchEmbeddingCache toolSearchEmbeddingCache(
            ObjectProvider<EmbeddingClient> embeddingClientProvider,
            ToolRoutingMetadataRepository toolRoutingMetadataRepository) {
        log.info("ToolSearchEmbeddingCache: wired (semanticAvailable={})",
                embeddingClientProvider.getIfAvailable() != null);
        return new com.agentscopea2a.v2.toolrouting.ToolSearchEmbeddingCache(
                embeddingClientProvider.getIfAvailable(), toolRoutingMetadataRepository);
    }

    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-routing", name = "enabled", havingValue = "true")
    public com.agentscopea2a.v2.toolrouting.ToolSearchService toolSearchService(
            ToolRoutingMetadataRepository toolRoutingMetadataRepository,
            com.agentscopea2a.v2.toolrouting.ToolSearchEmbeddingCache toolSearchEmbeddingCache,
            ObjectProvider<UnifiedToolMetadataService> unifiedToolMetadataServiceProvider,
            com.agentscopea2a.v2.toolrouting.ToolRoutingMetrics toolRoutingMetrics,
            @Value("${harness.a2a.tool-search.top-k:5}") int topK) {
        log.info("ToolSearchService: wired (topK={})", topK);
        return new com.agentscopea2a.v2.toolrouting.ToolSearchService(
                toolRoutingMetadataRepository::findEnabled, toolSearchEmbeddingCache,
                unifiedToolMetadataServiceProvider.getIfAvailable(), toolRoutingMetrics, topK);
    }

    /** 开关默认 false：OFF 时 bean 不装配 → tool_search 不注册到任何 agent，行为字节一致。 */
    @Bean
    @ConditionalOnProperty(prefix = "harness.a2a.tool-search", name = "enabled", havingValue = "true")
    public ToolSearchTool toolSearchTool(
            com.agentscopea2a.v2.toolrouting.ToolSearchService toolSearchService) {
        log.info("ToolSearchTool: wired (tool-search enabled, registered to main agent + subagents)");
        return new ToolSearchTool(toolSearchService, true);
    }

    // ── Quality tools ─────────────────────────────────────────────────────
    @Bean
    public QualityTools qualityTools() {
        return new QualityTools();
    }

    // ── Agent tools ────────────────────────────────────────────────────────
    @Bean
    public AgentTools agentTools(QualityTools qualityTools) {
        return new AgentTools(qualityTools);
    }

    // ── Data primitives ────────────────────────────────────────────────────
    @Bean
    public DataPrimitivesTool dataPrimitivesTool(SandboxPropertiesV2 sandboxProperties) {
        return new DataPrimitivesTool(sandboxProperties);
    }

    // ── Inline arithmetic (BigDecimal-backed, no sandbox) ──────────────────
    @Bean
    public ArithTool arithTool() {
        log.info("ArithTool: wired (BigDecimal-backed inline arithmetic)");
        return new ArithTool();
    }

    // ── Wide table metrics (legacy skill tool, not in AGENTS.md) ───────────
    // 仅供存量 skills (wide_table_q2_1_metrics / trace_recent_metrics 等) 调用,
    // 不在 workspace/AGENTS.md 工具列表 advertised, 也不注册到主 agent V2ToolGroupAdapter,
    // 防止 LLM 跳过 skill 直接调用. 仅通过 SubagentRegistrar 注册给 analyze_data 子 agent.
    @Bean
    public WideTableMetricsTool wideTableMetricsTool(
            @Qualifier("gaussCustomerDataSource") DataSource gaussDataSource) {
        log.info("WideTableMetricsTool: wired (gaussCustomerDataSource-backed, legacy-skill-only)");
        return new WideTableMetricsTool(gaussDataSource);
    }

    @Bean
    public ClickHouseWideTableMetricsTool clickHouseWideTableMetricsTool(
            @Qualifier("clickHouseDataSource") DataSource clickHouseDataSource) {
        log.info("ClickHouseWideTableMetricsTool: wired (clickHouseDataSource-backed, legacy-skill-only)");
        return new ClickHouseWideTableMetricsTool(clickHouseDataSource);
    }

    // ── SQL Registry (DBA 预审 SQL 模板 + sql_id 调用执行) ──────────────────
    @Bean
    public SqlRegistryExecTool sqlRegistryExecTool(
            @Qualifier("mysqlDataSource") DataSource mysqlDataSource,
            @Qualifier("gaussCommonDataSource") DataSource gaussDataSource,
            @Qualifier("clickHouseDataSource") DataSource clickHouseDataSource,
            SqlRegistryMapper sqlRegistryMapper,
            DownloadContentService downloadContentService,
            com.agentscopea2a.v2.presentation.PresentationDataReferenceStore dataReferenceStore) {
        log.info("SqlRegistryExecTool: wired (mysql/gauss/clickhouse routing + sql_registry lookup + downloadFilename)");
        SqlRegistryExecTool tool = new SqlRegistryExecTool(mysqlDataSource, gaussDataSource, clickHouseDataSource,
                sqlRegistryMapper, downloadContentService, dataReferenceStore);
        return tool;
    }

    // ── Script Registry (Python 指标脚本: SQL 取数 + pandas 算指标一次完成) ──
    @Bean
    public ScriptExecTool scriptExecTool(
            @Qualifier("mysqlDataSource") DataSource mysqlDataSource,
            @Qualifier("gaussCommonDataSource") DataSource gaussDataSource,
            @Qualifier("clickHouseDataSource") DataSource clickHouseDataSource,
            ScriptRegistryMapper scriptRegistryMapper,
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            SandboxPropertiesV2 sandboxProperties,
            @Value("${harness.a2a.sandbox.workspace-container-path:/workspace}") String containerWorkspacePath,
            DownloadContentService downloadContentService,
            com.agentscopea2a.v2.skillManager.service.FlowExecutionService flowExecutionService) {
        log.info("ScriptExecTool: wired (mysql/gauss/clickhouse env injection + script_registry lookup + stdout download blocks, workspacePath={} containerWorkspacePath={})", workspacePath, containerWorkspacePath);
        ScriptExecTool tool = new ScriptExecTool(mysqlDataSource, gaussDataSource, clickHouseDataSource,
                scriptRegistryMapper, workspacePath, sandboxProperties, containerWorkspacePath, downloadContentService,
                flowExecutionService);
        return tool;
    }

    // ── Tool router ────────────────────────────────────────────────────────
    @Bean
    public ToolRoutersIndex toolRoutersIndex(AgentTools agentTools,
                                             DataPrimitivesTool dataPrimitivesTool,
                                             CsvDownloadTool csvDownloadTool,
                                             SqlRegistryExecTool sqlRegistryExecTool,
                                             ObjectProvider<UnifiedToolMetadataService> unifiedToolMetadataServiceProvider) {
        return new ToolRoutersIndex(agentTools, dataPrimitivesTool,
                csvDownloadTool,
                sqlRegistryExecTool, unifiedToolMetadataServiceProvider);
    }

    // ── URL shortener + CSV download tool ──────────────────────────────────
    @Bean
    public UrlShortenerService urlShortenerService(UrlShortenerMapper urlShortenerMapper) {
        log.info("UrlShortenerService: wired (GaussDB-backed url_shortener table)");
        return new UrlShortenerService(urlShortenerMapper);
    }

    @Bean
    public DownloadContentService downloadContentService(
            UrlShortenerMapper urlShortenerMapper,
            @Value("${harness.a2a.csv-download.base-url:}") String baseUrl) {
        log.info("DownloadContentService: wired (content -> url_shortener table, markdown->CSV, baseUrl={})",
                baseUrl == null || baseUrl.isBlank() ? "(relative)" : baseUrl);
        return new DownloadContentService(urlShortenerMapper, baseUrl);
    }

    @Bean
    public CsvDownloadTool csvDownloadTool(
            UrlShortenerService urlShortenerService,
            @Value("${harness.a2a.csv-download.base-url:}") String baseUrl) {
        log.info("CsvDownloadTool: wired (base-url={})", baseUrl == null || baseUrl.isBlank() ? "(relative)" : baseUrl);
        return new CsvDownloadTool(urlShortenerService, baseUrl);
    }

    // ── v2 ToolGroup adapter ──────────────────────────────────────────────
    // Creates a Toolkit with tool groups + meta-tool, replacing ToolRoutersIndex's
    // flat router_tool dispatch. The ToolRoutersIndex bean remains available as fallback
    // until the Toolkit path is fully validated at runtime.
    @Bean
    public V2ToolGroupAdapter v2ToolGroupAdapter(
            AgentTools agentTools,
            DataPrimitivesTool dataPrimitivesTool,
            ObjectProvider<PythonExecTool> pythonExecToolProvider,
            ObjectProvider<ArithTool> arithToolProvider,
            ObjectProvider<SqlRegistryExecTool> sqlRegistryExecToolProvider,
            ObjectProvider<ScriptExecTool> scriptExecToolProvider,
            ObjectProvider<ToolRoutersIndex> toolRoutersIndexProvider,
            ObjectProvider<ToolIndexTool> toolIndexToolProvider,
            ObjectProvider<ToolSearchTool> toolSearchToolProvider) {
        // 主智能体注册 ungrouped 工具: tool_router + python_exec + arith
        // + sql_registry_exec + script_exec.
        // 全部 ungrouped (始终可见给 LLM), 不分组不挂 meta-tool.
        // 原因: 之前把 python_exec 放进 group + 挂 reset_equipped_tools 元工具, 实测 LLM
        // 调 reset_equipped_tools 后 python_exec 仍报 "Tool not found", grouped tool 机制
        // 在主 agent 上不工作 (见 trace 11:12:49-11:12:59). 改为 ungrouped 让 LLM 直接可见.
        // 业务工具（AgentTools / DataPrimitivesTool）通过 ToolRoutersIndex
        // 暴露给主 agent (router_tool 元工具), 主 agent 自己也能调 quality_query_by_* / generate_csv_download_url,
        // 不再需要 agent_spawn(query_data) (已删除, 见 docs/table-mertics/supervisor-direct-path-design.md).
        //
        // 宽表工具继续保留 Bean 供存量代码使用，但不暴露给主 Agent。
        V2ToolGroupAdapter.Builder b = V2ToolGroupAdapter.builder();
        PythonExecTool py = pythonExecToolProvider.getIfAvailable();
        if (py != null) {
            b.tool(unwrapCglib(py));
            log.info("V2ToolGroupAdapter: registered PythonExecTool (ungrouped)");
        }
        ArithTool at = arithToolProvider.getIfAvailable();
        if (at != null) {
            b.tool(unwrapCglib(at));
            log.info("V2ToolGroupAdapter: registered ArithTool (ungrouped)");
        }
        SqlRegistryExecTool sre = sqlRegistryExecToolProvider.getIfAvailable();
        if (sre != null) {
            b.tool(unwrapCglib(sre));
            log.info("V2ToolGroupAdapter: registered SqlRegistryExecTool (ungrouped)");
        }
        ScriptExecTool scE = scriptExecToolProvider.getIfAvailable();
        if (scE != null) {
            b.tool(unwrapCglib(scE));
            log.info("V2ToolGroupAdapter: registered ScriptExecTool (ungrouped)");
        }
        ToolIndexTool toolIndex = toolIndexToolProvider.getIfAvailable();
        if (toolIndex != null) {
            b.tool(unwrapCglib(toolIndex));
            log.info("V2ToolGroupAdapter: registered unified tool_index");
        }
        // tool_search 仅在 harness.a2a.tool-search.enabled=true 时装配（开关 OFF 字节一致）；
        // 开启时 spec (AGENTS.md/analyze_data.md) 需同批改写发现层话术（方案 §8 拍板#1）。
        ToolSearchTool toolSearch = toolSearchToolProvider.getIfAvailable();
        if (toolSearch != null) {
            b.tool(unwrapCglib(toolSearch));
            log.info("V2ToolGroupAdapter: registered tool_search (L1 semantic retrieval)");
        }
        ToolRoutersIndex tri = toolRoutersIndexProvider.getIfAvailable();
        if (tri != null) {
            // ToolRoutersIndex.router_tool 上有 @Timed, 被 TimedAspect CGLIB 代理;
            // Toolkit.registerTool 扫 getDeclaredMethods() 拿不到 @Tool 注解, 必须解包.
            // 见 memory router_tool_cglib_proxy_fix.
            b.tool(unwrapCglib(tri));
            log.info("V2ToolGroupAdapter: registered ToolRoutersIndex (ungrouped, exposes router_tool + toolMetaInfo)");
        }
        V2ToolGroupAdapter adapter = b.build();
        log.info("V2ToolGroupAdapter: main-agent toolkit with"
                + (py != null ? " python_exec" : "")
                + (at != null ? " + arith" : "")
                + (sre != null ? " + sql_registry_exec" : "")
                + (scE != null ? " + script_exec" : "")
                + (toolIndex != null ? " + tool_index" : "")
                + (toolSearch != null ? " + tool_search" : "")
                + (tri != null ? " + tool_router" : "")
                + " (all ungrouped, no meta-tool)");
        return adapter;
    }

    /**
     * 解 Spring CGLIB 代理, 拿到原始 target instance.
     * 必要性: Toolkit.registerTool() 扫 clazz.getDeclaredMethods() 找 @Tool 注解;
     * CGLIB 代理类(由 @Timed / @Async 等 aspect 触发)的 getDeclaredMethods() 返回
     * synthetic bridge methods 不带 @Tool, 导致工具静默不注册. AopProxyUtils.getSingletonTarget
     * 返回 proxy 背后的真实 bean. 非 proxy 输入返回原对象.
     */
    private static Object unwrapCglib(Object tool) {
        Object target = org.springframework.aop.framework.AopProxyUtils.getSingletonTarget(tool);
        if (target == null) {
            return tool;
        }
        if (target.getClass() != tool.getClass()) {
            log.info("V2ToolGroupAdapter: unwrapped CGLIB proxy {} -> {}",
                    tool.getClass().getName(), target.getClass().getName());
        }
        return target;
    }

    // ── Skill save ─────────────────────────────────────────────────────────
    @Bean
    public SkillSaveTool skillSaveTool(
            @Value("${harness.a2a.workspace.path:.agentscope/workspace/harness-a2a}") String workspacePath,
            SkillIndexRepository indexRepository,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.skillManager.service.SkillManageService> skillManageServiceProvider) {
        Path skillsDir = Paths.get(workspacePath).toAbsolutePath().resolve("skills-user");
        log.info("SkillSaveTool: skillsDir={}", skillsDir);
        return new SkillSaveTool(skillsDir, indexRepository,
                SkillEntry.SOURCE_USER_GENERATED, skillManageServiceProvider);
    }

    // ── Python exec ────────────────────────────────────────────────────────
    @Bean
    @ConditionalOnExpression("${harness.a2a.sandbox.enabled:false} or ${harness.a2a.sandbox.local-python-enabled:false}")
    public PythonExecTool pythonExecTool(SandboxPropertiesV2 sandboxProperties) {
        PythonExecPropertiesV2 pyProps = new PythonExecPropertiesV2();
        return new PythonExecTool(sandboxProperties, pyProps);
    }
}
