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

import com.agentscopea2a.v2.dimension.AliasResolver;
import com.agentscopea2a.v2.dimension.DimensionAliasRepository;
import com.agentscopea2a.v2.dimension.DimensionStateManager;
import com.agentscopea2a.v2.dimension.LlmDimensionService;
import com.agentscopea2a.v2.dimension.OpenAILlmDimensionService;
import com.agentscopea2a.v2.middleware.DimensionStateMiddleware;
import com.agentscopea2a.v2.toolrouting.ToolRoutingCatalogService;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.Set;

/**
 * v2 维度状态配置。
 *
 * <p>将维度分析服务从 v1 的 {@code com.agentscopea2a.agent.dimension} 包
 * 迁移到 v2 的 {@code com.agentscopea2a.v2.dimension} 包，
 * 并使用 v2 的 {@link Model} 接口替代 v1 的 session 持久化。
 */
@Configuration
public class V2DimensionConfig {

    @Bean
    public LlmDimensionService llmDimensionService(
            @Value("${harness.a2a.model.instances.light-classifier.api-key}") String apiKey,
            @Value("${harness.a2a.model.instances.light-classifier.base-url}") String baseUrl,
            @Value("${harness.a2a.model.instances.light-classifier.name}") String modelName) {
        // 复用 light-classifier 实例（qwen3:8b）做维度分析，降低 token 成本
        Model dimensionModel = OpenAIChatModel.builder()
                .apiKey(apiKey)
                .baseUrl(baseUrl)
                .modelName(modelName)
                .stream(true)
                .build();
        return new OpenAILlmDimensionService(dimensionModel);
    }

    @Bean
    public DimensionStateManager dimensionStateManager(
            LlmDimensionService llmService,
            AliasResolver aliasResolver,
            ObjectProvider<ToolRoutingCatalogService> catalogProvider,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository> dimensionKeyRepoProvider,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.PersonLedgerRepository> personLedgerProvider,
            @Qualifier("gaussCommonDataSource") javax.sql.DataSource gaussCommonDataSource,
            @Value("${harness.a2a.dimension.year-clarify.enabled:false}") boolean yearClarifyEnabled) {
        // §13.4 组名修剪指标词表：目录 bean 缺失或快照失败时降级为空表（只修剪虚词）
        // 口语值方案 §3.2：内置白名单键词表合并供给器（字典缺失/读失败 → 纯正则降级）
        java.util.function.Supplier<java.util.List<com.agentscopea2a.v2.dimension.DimensionKeyConfig>>
                keySupplier = dimensionKeyRepoProvider.getIfAvailable() != null
                ? dimensionKeyRepoProvider.getObject()::findAllEnabled
                : null;
        // CR-04 方案1：统计组台账真值供给器（bean 缺失/读失败 → null = fail-open 不闸）
        java.util.function.Supplier<java.util.Set<String>> teamTruthSupplier = () -> {
            com.agentscopea2a.v2.dimension.PersonLedgerRepository ledger = personLedgerProvider.getIfAvailable();
            if (ledger == null) {
                return null;
            }
            try {
                return ledger.dimensionTruthDictionary("统计组");
            } catch (RuntimeException e) {
                return null;
            }
        };
        return new DimensionStateManager(llmService, aliasResolver, () -> {
            ToolRoutingCatalogService svc = catalogProvider.getIfAvailable();
            if (svc == null) {
                return Set.of();
            }
            try {
                return svc.snapshot().metricTags();
            } catch (RuntimeException e) {
                return Set.of();
            }
        }, keySupplier, teamTruthSupplier,
                // 年末年份歧义反问（docs/202612/年末Q1与1月份版本年份歧义反问方案.md，P2 改拍板）：
                // 专用 SQL 直查 rdc_train_calendar（口径同业务查询），TTL 缓存在 manager 内；
                // 开关默认 false
                () -> new org.springframework.jdbc.core.JdbcTemplate(gaussCommonDataSource),
                yearClarifyEnabled);
    }

    /**
     * 维度同义词仓储（gaussCustomerDataSource，与 skill_index 同库）；
     * 表不存在时首连自动建表 + 灌种子数据，TTL 5 分钟快照。
     */
    @Bean
    public DimensionAliasRepository dimensionAliasRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            @Value("${harness.a2a.dimension.alias-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new DimensionAliasRepository(dataSource, cacheTtlMillis);
    }

    @Bean
    public AliasResolver aliasResolver(DimensionAliasRepository dimensionAliasRepository) {
        return new AliasResolver(dimensionAliasRepository::findAllEnabled);
    }

    /**
     * 维度键字典仓储（docs/history/skill-direct-exec-plan.md §9.2）：内置 9 键 seed +
     * 用户新增键的词表提取配置；TTL 快照同 dimension_alias 模式。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository dimensionKeyConfigRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            @Value("${harness.a2a.dimension.key-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository(dataSource, objectMapper, cacheTtlMillis);
    }

    /**
     * S-9 合并配置面仓储（拍板 C1，2026-11-26）：独立新表 s9_shape_config，零存量表改动；
     * 一个 skill × 一个 shape_type 一行。TTL 快照同 dimension_key_config 模式。
     */
    @Bean
    public com.agentscopea2a.v2.skills.S9ShapeConfigRepository s9ShapeConfigRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            @Value("${harness.a2a.dimension.s9-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new com.agentscopea2a.v2.skills.S9ShapeConfigRepository(dataSource, objectMapper, cacheTtlMillis);
    }

    /**
     * S-9 共享服务（单一数据源双消费方，Doc 2 §8.1）：Router 只读判决 +
     * 直接执行轨 param assembly 注入共用同一实例。
     */
    @Bean
    public com.agentscopea2a.v2.skills.S9ShapeConfigService s9ShapeConfigService(
            com.agentscopea2a.v2.skills.S9ShapeConfigRepository s9ShapeConfigRepository,
            com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository dimensionKeyConfigRepository) {
        return new com.agentscopea2a.v2.skills.S9ShapeConfigService(
                s9ShapeConfigRepository, dimensionKeyConfigRepository);
    }

    /**
     * 维度家族映射仓储（同级维度消解方案 §3.2，2026/11/06）：drillDown/dimension
     * 词表值 → dim 家族（代码闭集），追问层提及无值时按家族删快照参数；TTL 快照同
     * dimension_key_config 模式。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository dimensionFamilyConfigRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            @Value("${harness.a2a.dimension.family-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new com.agentscopea2a.v2.dimension.DimensionFamilyConfigRepository(dataSource, cacheTtlMillis);
    }

    /**
     * 维度信号动态键白名单存储（前端维度键字典页第三 Tab 可编辑）：单行 config_key=
     * followup_signal_keys，保存 C3 追问信号白名单 CSV；启动注入 + 管理页保存即生效。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.DimensionSignalConfigRepository dimensionSignalConfigRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource) {
        return new com.agentscopea2a.v2.dimension.DimensionSignalConfigRepository(dataSource);
    }

    /**
     * 残留门通用排除词存储（前端维度键字典页第四 Tab 可编辑）：单行 config_key=
     * generic_strip_words，保存全局排除词 CSV；读在直接路由热路径上，TTL 快照同
     * dimension_family_config 模式。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.ResidualStripConfigRepository residualStripConfigRepository(
            @Qualifier("gaussCustomerDataSource") DataSource dataSource,
            @Value("${harness.a2a.dimension.residual-strip-cache-ttl-millis:300000}") long cacheTtlMillis) {
        return new com.agentscopea2a.v2.dimension.ResidualStripConfigRepository(dataSource, cacheTtlMillis);
    }

    @Bean
    public DimensionStateMiddleware dimensionStateMiddleware(
            DimensionStateManager dimensionStateManager,
            @Value("${harness.a2a.dimension.max-chars:2000}") int maxChars,
            com.agentscopea2a.v2.dimension.PersonalDimensionResolver personalDimensionResolver) {
        return new DimensionStateMiddleware(dimensionStateManager, maxChars, personalDimensionResolver);
    }

    /**
     * 火车日历快照查询（口语值方案 §3.3）：gauss-common 数据源同 VersionPlanKnowledgeHook，
     * TTL 30 分钟（版本切换粒度是天级）。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.VersionCalendarRepository versionCalendarRepository(
            @Qualifier("gaussCommonDataSource") DataSource dataSource,
            @Value("${harness.a2a.dimension.calendar-cache-ttl-seconds:1800}") long cacheTtlSeconds) {
        return new com.agentscopea2a.v2.dimension.VersionCalendarRepository(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource), cacheTtlSeconds);
    }

    /**
     * 人员台账数据访问层（人员台账维度方案 §2）：gauss-common 数据源同
     * VersionCalendarRepository，TTL 30 分钟（台账月度更新，天级粒度足够）。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.PersonLedgerRepository personLedgerRepository(
            @Qualifier("gaussCommonDataSource") DataSource dataSource,
            @Value("${harness.a2a.dimension.person-ledger-cache-ttl-seconds:1800}") long cacheTtlSeconds) {
        return new com.agentscopea2a.v2.dimension.PersonLedgerRepository(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource), cacheTtlSeconds);
    }

    /** "我X" 口语维度解析（人员台账维度方案 §3）+ 人名字典扫描（§4.1）
     *  + 配置正则加载/角色双路径提取（我X方案 §8 / 岗位角色方案 §3.1b）。 */
    @Bean
    public com.agentscopea2a.v2.dimension.PersonalDimensionResolver personalDimensionResolver(
            com.agentscopea2a.v2.dimension.PersonLedgerRepository personLedgerRepository,
            org.springframework.beans.factory.ObjectProvider<com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository> dimensionKeyRepoProvider) {
        return new com.agentscopea2a.v2.dimension.PersonalDimensionResolver(
                personLedgerRepository, dimensionKeyRepoProvider);
    }

    /**
     * 版本/季度锚点解析（口语值方案 §3.3）：在建版本查询复用 VersionPlanKnowledgeHook
     * 的 TTL 缓存（hook 缺失时锚点 THIS_V/THIS_Q 降级为空 → 参数不传回退 LLM）。
     */
    @Bean
    public com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver versionPlanAnchorResolver(
            com.agentscopea2a.v2.dimension.VersionCalendarRepository versionCalendarRepository,
            ObjectProvider<com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook> hookProvider) {
        return new com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver(
                versionCalendarRepository,
                () -> {
                    com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook hook = hookProvider.getIfAvailable();
                    return hook == null ? java.util.List.of() : hook.currentVersions();
                });
    }
}
