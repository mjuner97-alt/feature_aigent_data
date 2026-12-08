# tool_shortlist 语义预路由 80/20 分层方案（v2 评审修订版：已知维度 + 向量直锁 TopK，兜底走现有 tool_index）

> 日期: 2026-12-08（v2 评审修订：合并评审意见 4 处修正）
> 状态: 方案评审稿（未实施）
> 关联: [tool_index过度调用治理与Skill脚本资产注入方案.md](tool_index过度调用治理与Skill脚本资产注入方案.md)（下称"前案"，A1-A6/B1-B6 编号沿用）
> 关联代码: `v2/governance/GovernanceEmbeddingCache.java`、`v2/skills/EmbeddingClient.java`、`v2/skills/OpenAiCompatEmbeddingClient.java`、`v2/skills/DimensionSpanScanner.java`、`v2/skills/SkillCandidateSelector.java`、`v2/skills/DirectSkillExecutor.java`、`v2/router/DirectRouteSeam.java`、`v2/toolrouting/*`、`v2/hooks/LastDirectExecContextHook.java`、`v2/hooks/SkillFixedToolGuardHook.java`、`v2/hooks/ToolCallTrackingHook.java`

---

## 1. 核心思路

把三级协议升级为四层，新增的 L1 是 **Java 零 LLM 的语义预路由层**：

| 层 | 判定方 | 覆盖 | 现状 |
|---|---|---|---|
| L0 Skill 直接执行 | 规则（`DirectSkillExecutor`） | 精确命中 skill 的固定流程 | 已有 |
| **L1 语义预路由（新）** | **Java：已知维度 + 标签字面 + 描述向量 → 直锁 TopK 工具** | **~80% 日常"指标+维度"形态问题（假设，P-1 用 trace 数据验证）** | **缺失，本方案** |
| L2 动态发现 | LLM 调 `tool_index` 多轮发现 | 新指标/复合分析等长尾 ~20% | 已有（前案 A 组继续优化） |
| L3 终止 | fail-closed | 目录外指标 | 已有 |

L1 锁定成功时，LLM **跳过 tool_index**，直接拿注入的完整工具卡执行；锁定失败时静默回退 L2（行为与现状逐字节一致），前案 A 组的治理让 20% 兜底轨本身也变快。

**注意**：80/20 中的 80% 当前是**待验证假设**而非事实。实施顺序强制先走 §7 的 P-1（trace 回放验证），假设不成立则本方案按实际比例重估。

## 2. 事实基础（v2 已逐条对代码核实）

| 假设 | 核实结果 |
|---|---|
| 向量基建已预热可用 | **成立**。`application.properties` 实配 `harness.embedding.enabled=true`（bge-large-zh-v1.5，dim=1024，内网 ollama 端点）。⚠️ `V2ToolConfig.java:150` 的注释"EmbeddingClient 当前不装配 (harness.embedding.* 已删)"是**陈旧注释**，实施时顺带修正该注释 |
| Hook 层能拿到用户问题 | **成立**。`DimensionStateMiddleware.extractUserQuestion(ctx)` 已有从 RuntimeContext 提取用户问题的成熟机制 |
| 维度提取落穿时透传 | **需补机制**（v2 §3.3 已补）：RuntimeContext 无现成 key，需定义 `EXTRACTED_DIMS_CTX_KEY` 或 hook 层重算 |
| 每问题 1 次 embed 成本可控 | 成立；但 bge-large-zh 跑内网 ollama，CPU 推理延迟需实测（可能 200ms+）；相对省 2-3 轮 LLM 往返仍净赚。P-1 shadow 期间实测并记录 |

## 3. 设计细节

### 3.1 新组件（全部在 `v2/toolrouting` + `v2/hooks`）

| 组件 | 职责 |
|---|---|
| `ToolShortlistPreRouter` | 分级判定（§3.2）+ TopK → `ShortlistResult`（locked / fallback） |
| `ShortlistEmbeddingCache`（新，不复用 governance 缓存） | shortlist 专用向量缓存，见 §3.4 |
| `ToolShortlistContextHook` | `PreCallEvent` 注入 `<tool_shortlist>` 块（仿 `LastDirectExecContextHook`，priority -43）；发布 shortlist 到 RuntimeContext；**检测 `SkillFixedToolGuardHook.FIXED_IDS_CTX_KEY`，已武装时跳过注入**（§3.5） |
| `ToolIndexTool` 增量 | 读到 RuntimeContext shortlist 时，directive 提示"先执行 shortlist 工具，shortlist 不满足才走发现"（防模型无视注入继续乱查） |

### 3.2 分级判定门（v2 修订：取代 v1 线性融合）

v1 的 `0.5/0.3/0.2` 线性加权把二元信号与连续 cosine 混在同一尺度（bge cosine 典型 0.3-0.7，`0.2×cos` 最多贡献 0.14），调参不可归因。v2 改为**通道优先级分级门**，与 `DirectRouter` 封闭表判定哲学一致：

```
T1 直锁:   提取维度非空且非泛指 且 候选工具 dimensionTags ⊆ 提取维度 且 tagHit ≥ 1
           → locked, score=T1
T2 共振锁: tagHit ≥ 1 且 vectorCos ≥ 0.65 (top1, 可配置)
           → locked, score=T2
T3 回退:   其余 → fallback（静默零注入，走 L2）
```

- 每级门槛独立配置（`harness.a2a.tool-shortlist.t1.*` / `t2.*`）。
- 通道归因直接由命中级别给出（T1=纯工程，T2=工程+语义），metrics 按级别分桶统计——误锁归因和门槛校准都不需要反推权重。
- 维度通道要求"提取维度非空且非泛指"——`DimensionSpanScanner` 的泛指/指代信号已有判别，泛指不参与判定，防止"全部门"误锁。
- topK = 3；锁定时注入的每张工具卡必含：`toolId / toolType / description / paramsSchema / topic+metric+dimensionTags`，参数未知提示走 `toolMetaInfo`（与现行 fail-closed 契约一致）。

### 3.3 维度提取的获取机制（v2 补落地细节）

两条路径，实现时取其一（P-1 shadow 期间验证成本后定）：

1. **透传路径（首选）**：`DirectRouteSeam.intercept` 完成后（chat service 层），把 `outcome.plans()` 中的 `DimensionExtraction` 维度键集合写入 RuntimeContext 新 key `EXTRACTED_DIMS_CTX_KEY`（若 RuntimeContext 此时已创建；否则随 hook 时序后移）；hook 读取，避免重算。
2. **重算路径（兜底）**：hook 层用 `extractUserQuestion(ctx)` 拿问题 → `DimensionSpanScanner` 纯规则重算维度 span。成本为毫秒级正则/词表扫描，可接受；seam 关闭（flag OFF）时此路径是唯一路径，天然覆盖。

### 3.4 向量源与专用缓存（v2 修订：不复用 governance 缓存）

v1 直接复用 `GovernanceEmbeddingCache` 的**纯 description 向量**——但工具描述质量参差（`ToolRoutingScanService` 本身就有 `MISSING_DESCRIPTION` 问题码），"问题 vs 描述"区分度不足，撑不起 T2 的召回承诺。

v2 修正：新建 `ShortlistEmbeddingCache`，**embed 源 = description + topicTags + metricTags 拼接文本**：

- 键 = `(toolId, sha256(拼接文本))`——描述或标签变更即新键，天然免失效（沿用 governance 缓存的键设计）；
- 复用其工程纪律：启动后台预热不阻塞、3 连败熔断、5min 失败负缓存、4096 条上限、`semanticAvailable()` 降级信号；
- **不与 `GovernanceEmbeddingCache` 混用**：治理检测（ToolToolOverlapService）判定 L4 无差异用的是纯描述语义，shortlist 混入标签文本会污染治理结论。
- 无 embedding provider / 熔断窗口 → 向量通道跳过，T1 仍可锁（纯工程通道，degraded 严格优于现状）。

### 3.5 与 SkillFixedToolGuardHook 的交互（v2 补，v1 缺失）

skill 正文固定 ID 已武装时（`FIXED_IDS_CTX_KEY` 在 RuntimeContext），`SkillFixedToolGuardHook` 会拦截 `tool_index`/`toolMetaInfo` 强制走固定 ID。此时若 shortlist 也注入了不同工具卡，模型收到两套冲突指令。

**规则**：`ToolShortlistContextHook` 注入前检查 `FIXED_IDS_CTX_KEY`——已武装 → 跳过 shortlist 注入（guard 语义更精确：固定 ID 是 skill 正文权威指定，优先级 14 也高于本 hook 的 -43）。两 hook 无需互改，只读本 key。

### 3.6 注入块契约（fail-closed 不放松）

```
<tool_shortlist>
以下工具由系统按用户问题确定性匹配（非目录外猜测），均为已注册启用工具：
1. script_exec(scriptId="q2_1_metrics_by_dept_version")  参数: dept(必填), version(必填)  匹配维度: dev_dept, version_plan
...
指令: 优先直接执行上述工具；shortlist 均不满足时，用 <tool_metric_catalog> 规范标签走 tool_index；
禁止虚构任何 scriptId/sqlId/toolId。
</tool_shortlist>
```

- shortlist **只含 enabled=true 的真实注册工具**——幻觉面从"全模型词表"收窄到"已注册集合"。
- 未过门 → hook 零注入（字节一致回退）。
- shortlist 执行全部失败 → LLM 自然升级 L2（tool_index），前案 A1-A6 治理生效。

### 3.7 复用而非重建（关键工程判断）

| 需要的能力 | 已有组件 | 增量 |
|---|---|---|
| embed 客户端 + 工程纪律（预热/熔断/负缓存/键设计） | `GovernanceEmbeddingCache` | 克隆键设计与纪律到新 `ShortlistEmbeddingCache`（embed 源不同，见 §3.4） |
| 维度提取 | `DimensionSpanScanner`（直接执行轨已算，落穿丢弃） | §3.3 透传或重算 |
| 确定性 Top-K 范式 | `SkillCandidateSelector` | 移植打分骨架到工具元数据 |
| embed 客户端安全契约 | `EmbeddingClient`（never-throw, null=降级） | 无 |
| 注入 hook 范式 | `LastDirectExecContextHook` | 仿写 |
| 调用观测 | `ToolCallTrackingHook` + ClickHouse trace 表 | P-1 回放数据源（已全量记录 L1 调用） |
| 指标 | `ToolRoutingMetrics` | 新增 5 个计数器（按 T1/T2/回退分桶） |

**每问题新增成本 = 1 次 embed API 调用**；换来的收益是省掉 2-3 轮 tool_index 的 LLM 往返（每轮都是完整 prompt 重放），净收益显著为正。

## 4. 与前案（A/B 组）的关系

| 前案条目 | 在 80/20 架构下的处置 |
|---|---|
| A1 run 预算 / A2 降级候选 / A3 run 缓存 / A5 终止升级 / A6 指标 | **保留**——20% 兜底轨的治理不变 |
| A4 catalog 提示词增强 | **降级为可选**——L1 shortlist 承担主要引导后，catalog 维度摘要的收益变小；保留 A3 缓存部分 |
| B1 skill_file EXECUTABLE 落地 / B2 路由提案闭环 | **重要性上升**——shortlist 的 80% 覆盖率取决于"注册进 tool_route_metadata 的工具量"；B2 灰度启用越多，L1 锁定率越高 |
| B3 未路由 ID 确认卡片 / B5 执行器反幻觉 / B6 prompt 契约 | **保留**——L1 锁定的 ID 同样需要 B5 兜底 |
| B4 部分执行上下文注入 | **保留且并入 hook 体系**——`ToolShortlistContextHook` 与部分执行上下文注入共用 PreCallEvent 挂接位，可合并为一个组合 hook（各自块独立开关） |

## 5. 分期实施（v2 修订：加入 P-1 数据验证与 shadow）

| 阶段 | 内容 | 产出/门槛 |
|---|---|---|
| **P-1（零代码）** | 用现有 ClickHouse trace 回放统计：日常问题"指标+维度"形态占比、每 run tool_index 调用分布、误锁率估算所需样本 | **验证 80% 假设**；<60% 则本方案按实际比例重估，≥60% 继续 |
| **P0（shadow）** | 实现 `ToolShortlistPreRouter` + `ShortlistEmbeddingCache` + 分级门 + metrics，**只计算+记录，不注入**；同时实测 ollama embed 延迟 | shadow 数据校准 T1/T2 门槛；目标锁定率 ≥80%（若 P-1 数据支持）、误锁率 <5% |
| **P0.5（开闸）** | shadow 门槛校准后，开 `harness.a2a.tool-shortlist.enabled=true` 注入生效 + `ToolIndexTool` shortlist directive；前案 A1/A3/A5/B5 同步实施 | 验收口径 §6 全绿 |
| **P1'** | B4 部分执行上下文注入（并入组合 hook）+ B2 路由提案闭环 + B3 确认卡片；§3.3 维度获取路径按 shadow 成本实测定型 | P0.5 观测一周 |
| **P2'** | B1 EXECUTABLE 增量管道 + 存量回填 → 扩大 shortlist 候选池 | B2 闭环可用 |

开关：`harness.a2a.tool-shortlist.enabled`（默认 false，OFF 时字节一致）+ shadow 模式独立开关 `harness.a2a.tool-shortlist.shadow`（只算不注）；T1/T2 门槛参数独立可调。

## 6. 验收口径（80/20 是否成立的检验标准）

- P-1 数据确认"指标+维度"形态占比 ≥ 60%（80% 为理想值）；
- 锁定率（locked / 总请求数）≥ 80%，且锁定 run 的用户最终答复成功率不低于现状；
- 锁定 run 的 tool_index 调用次数 P95 ≤ 1（现状观测 P95 预期 3+）；
- 回退 run 走 L2 后，tool_index 调用次数 P95 ≤ 2（前案 A 组治理生效）；
- shortlist 误锁率（锁后执行报错且换工具后成功）< 5%——超阈值优先收紧 T1/T2 门槛而非调权重；
- shadow 期误锁率与注入期误锁率一致性核对（防止注入后模型行为分布漂移）。

## 7. 风险与回退

| 风险 | 缓解 |
|---|---|
| 80% 假设不成立（P-1 数据 < 60%） | 方案按实际比例重估：比例低时 T1 仍是净收益，T2 价值重估后决定去留 |
| embed 端点延迟/故障拖慢每请求 | `ShortlistEmbeddingCache` 沿用 3 连败熔断 + 5min 负缓存；熔断期向量通道跳过，T1 纯工程通道继续；P-1 期实测 ollama 延迟（CPU 推理可能 200ms+），超预算则 embed 异步化或降级 |
| 维度通道误锁（泛指"全部"当具体维度） | 泛指/指代信号不参与判定（复用 `DimensionSpanScanner` 既有判别）；T1 要求维度子集 + tagHit 双条件 |
| shortlist 注入增加 prompt 长度 | topK=3 + 工具卡紧凑格式；未过门零注入 |
| 锁错工具后模型不纠错 | prompt 指令 + `ToolIndexTool` shortlist directive 双保险："shortlist 均不满足才走 tool_index"是显式许可而非禁止 |
| 与 SkillFixedToolGuardHook 指令冲突 | §3.5：检测 `FIXED_IDS_CTX_KEY` 已武装即跳过注入 |
| 向量通道让模型绕过目录 fail-closed 契约 | shortlist 仍只发已注册工具；目录外判定唯一依据仍是 `<tool_metric_catalog>`（契约原文不动） |
| 向量源混用污染治理结论 | §3.4：shortlist 专用缓存，embed 源含标签文本，与 `GovernanceEmbeddingCache` 物理隔离 |

---

## 附：v1 → v2 修订记录

| # | 修订 | 原因 |
|---|---|---|
| 1 | 修正事实陈述：`harness.embedding.enabled=true` 已实配；`V2ToolConfig` 陈旧注释列入实施修正项 | v1 引用了陈旧注释，造成"向量通道可能不可用"的误判 |
| 2 | §3.2 线性融合 → T1/T2/T3 分级判定门 | 线性加权尺度混合、调参不可归因 |
| 3 | §3.3 维度透传机制落地（EXTRACTED_DIMS_CTX_KEY / hook 重算双路径） | v1 只说"透传"无机制 |
| 4 | §3.4 新建 `ShortlistEmbeddingCache`（embed 源含标签文本），不复用 governance 缓存 | 纯 description 向量区分度不足；混用污染治理 L4 判定 |
| 5 | §3.5 与 SkillFixedToolGuardHook 交互规则 | v1 未定义，存在双指令冲突风险 |
| 6 | §5 加入 P-1（trace 回放验证 80% 假设）与 P0（shadow 只算不注） | 80% 是假设非数据；缺影子评估直接注入风险不可控 |
