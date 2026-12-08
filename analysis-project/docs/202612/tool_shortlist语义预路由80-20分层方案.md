# tool_shortlist 语义预路由 80/20 分层方案（已知维度 + 向量直锁 TopK，兜底走现有 tool_index）

> 日期: 2026-12-08
> 状态: 方案评审稿（未实施）
> 关联: [tool_index过度调用治理与Skill脚本资产注入方案.md](tool_index过度调用治理与Skill脚本资产注入方案.md)（下称"前案"，A1-A6/B1-B6 编号沿用）
> 关联代码: `v2/governance/GovernanceEmbeddingCache.java`、`v2/skills/EmbeddingClient.java`、`v2/skills/OpenAiCompatEmbeddingClient.java`、`v2/skills/DimensionSpanScanner.java`、`v2/skills/SkillCandidateSelector.java`、`v2/skills/DirectSkillExecutor.java`、`v2/router/DirectRouteSeam.java`、`v2/toolrouting/*`、`v2/hooks/LastDirectExecContextHook.java`

---

## 1. 核心思路

把三级协议升级为四层，新增的 L1 是 **Java 零 LLM 的语义预路由层**：

| 层 | 判定方 | 覆盖 | 现状 |
|---|---|---|---|
| L0 Skill 直接执行 | 规则（`DirectSkillExecutor`） | 精确命中 skill 的固定流程 | 已有 |
| **L1 语义预路由（新）** | **Java：已知维度 + 标签字面 + 描述向量 → 直锁 TopK 工具** | **~80% 日常"指标+维度"形态问题** | **缺失，本方案** |
| L2 动态发现 | LLM 调 `tool_index` 多轮发现 | 新指标/复合分析等长尾 ~20% | 已有（前案 A 组继续优化） |
| L3 终止 | fail-closed | 目录外指标 | 已有 |

L1 锁定成功时，LLM **跳过 tool_index**，直接拿注入的完整工具卡执行；锁定失败时静默回退 L2（行为与现状逐字节一致），前案 A 组的治理让 20% 兜底轨本身也变快。

## 2. 为什么 80/20 成立（数据形态论证）

日常数据问题绝大多数是 **"指标 + 1~2 个已知维度（部门/版本/时间/项目）"** 形态：

- **维度通道（最强信号，零成本）**：`DimensionSpanScanner` 已在直接执行轨 `planAllOutcome` 计算过维度 span，落穿时这些提取结果目前被丢弃。工具的 `dimensionTags` 与提取维度求包含关系，命中即强证据。
- **标签通道（次强信号，零成本）**：topic/metric 标签字面命中用户原话（`SkillTermMatcher` 同款确定性匹配）。
- **向量通道（兜住同义改写）**：`GovernanceEmbeddingCache` 已预热全量 TOOL 描述向量（key=toolId+sha256(description)，描述变更天然免失效，带 3 连败熔断与负缓存）。每问题只需 **1 次 embed 调用**（~50-100ms），即可对全量工具 cosine 排序。

三通道融合后，"杭州开发二部 7 月版本 Q2-1 达标率"这类问题不需要任何 LLM 发现轮次；"订单消费趋势"这类同义改写由向量兜住；只有目录外指标、跨域复合分析才落 L2。

## 3. 设计细节

### 3.1 新组件（全部在 `v2/toolrouting` + `v2/hooks`）

| 组件 | 职责 |
|---|---|
| `ToolShortlistPreRouter` | 三通道打分 + 融合 + 置信门 → `ShortlistResult`（locked / fallback） |
| `ToolShortlistContextHook` | `PreCallEvent` 注入 `<tool_shortlist>` 块（仿 `LastDirectExecContextHook`，priority -43）；同时把 shortlist 发布到 RuntimeContext |
| `ToolIndexTool` 增量 | 读到 RuntimeContext shortlist 时，directive 提示"先执行 shortlist 工具，shortlist 不满足才走发现"（防模型无视注入继续乱查） |

### 3.2 打分与融合（确定性，无 LLM）

```
score(tool) = 0.5 × dimHit        // dimensionTags ⊆ 提取维度（已提取维度非空时才参与）
            + 0.3 × tagHit        // topic/metric 标签字面命中问题原文
            + 0.2 × vectorCos     // 问题向量 vs 工具描述向量 (GovernanceEmbeddingCache)
置信门: locked ⇔ top1 ≥ 0.75 且 (top1 − top2) ≥ 0.10 且 (dimHit=1 或 (tagHit≥0.5 且 vectorCos ≥ 0.6))
```

- 权重/门槛全部配置化（`harness.a2a.tool-shortlist.*`），上线后按 metrics 调参。
- 维度通道要求"提取维度非空且非泛指"——`DimensionSpanScanner` 的泛指/指代信号已有判别，泛指不参与打分，防止"全部门"误锁。
- topK = 3；锁定时注入的每张工具卡必含：`toolId / toolType / description / paramsSchema / topic+metric+dimensionTags`，参数未知提示走 `toolMetaInfo`（与现行 fail-closed 契约一致）。

### 3.3 注入块契约（fail-closed 不放松）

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
- 未过门 → hook 零注入（字节一致回退）；embedding 不可用/熔断 → 向量通道跳过，维度+标签通道仍可锁（degraded 仍严格优于现状）。
- shortlist 执行全部失败 → LLM 自然升级 L2（tool_index），前案 A1-A6 治理生效。

### 3.4 复用而非重建（关键工程判断）

| 需要的能力 | 已有组件 | 增量 |
|---|---|---|
| 工具描述向量 + 预热 + 失效 + 熔断 | `GovernanceEmbeddingCache`（目前仅供治理） | 直接注入使用，无 schema 变更 |
| 维度提取 | `DimensionSpanScanner`（直接执行轨已算，落穿丢弃） | 落穿时透传 `DimensionExtraction` 到 hook；seam 关闭时 hook 轻量自算 |
| 确定性 Top-K 范式 | `SkillCandidateSelector` | 移植打分骨架到工具元数据 |
| embed 客户端安全契约 | `EmbeddingClient`（never-throw, null=降级） | 无 |
| 注入 hook 范式 | `LastDirectExecContextHook` | 仿写 |
| 观测 | `ToolRoutingMetrics` | 新增 4 个计数器 |

**每问题新增成本 = 1 次 embed API 调用**；换来的收益是省掉 2-3 轮 tool_index 的 LLM 往返（每轮都是完整 prompt 重放），净收益显著为正。

## 4. 与前案（A/B 组）的关系

| 前案条目 | 在 80/20 架构下的处置 |
|---|---|
| A1 run 预算 / A2 降级候选 / A3 run 缓存 / A5 终止升级 / A6 指标 | **保留**——20% 兜底轨的治理不变 |
| A4 catalog 提示词增强 | **降级为可选**——L1 shortlist 承担主要引导后，catalog 维度摘要的收益变小；保留 A3 缓存部分 |
| B1 skill_file EXECUTABLE 落地 / B2 路由提案闭环 | **重要性上升**——shortlist 的 80% 覆盖率取决于"注册进 tool_route_metadata 的工具量"；B2 灰度启用越多，L1 锁定率越高 |
| B3 未路由 ID 确认卡片 / B5 执行器反幻觉 / B6 prompt 契约 | **保留**——L1 锁定的 ID 同样需要 B5 兜底 |
| B4 部分执行上下文注入 | **保留且并入 hook 体系**——`ToolShortlistContextHook` 与部分执行上下文注入共用 PreCallEvent 挂接位，可合并为一个组合 hook（各自块独立开关） |

## 5. 分期实施（本方案替换前案分期中的优先级排序）

| 阶段 | 内容 | 依赖 |
|---|---|---|
| **P0'**（纯 Java，零 schema） | `ToolShortlistPreRouter` + `ToolShortlistContextHook` + `ToolIndexTool` shortlist directive + metrics（锁定率/锁后 tool_index 调用数/锁后执行成功率/回退率）；前案 A1/A3/A5/B5 同步实施 | `harness.embedding.enabled=true`（内网 embedding 端点已具备；未配置时向量通道自动跳过，维度+标签通道仍生效） |
| **P1'** | B4 部分执行上下文注入（并入组合 hook）+ B2 路由提案闭环 + B3 确认卡片；用 P0' metrics 校准权重与门槛 | P0' 观测一周 |
| **P2'** | B1 EXECUTABLE 增量管道 + 存量回填 → 扩大 shortlist 候选池 | B2 闭环可用 |

开关：`harness.a2a.tool-shortlist.enabled`（默认 false，OFF 时字节一致）；`harness.a2a.tool-shortlist.top1-threshold` 等参数独立可调。

## 6. 验收口径（80/20 是否成立的检验标准）

- 锁定率（locked / 总请求数）≥ 80%，且锁定 run 的用户最终答复成功率不低于现状；
- 锁定 run 的 tool_index 调用次数 P95 ≤ 1（现状观测 P95 预期 3+）；
- 回退 run 走 L2 后，tool_index 调用次数 P95 ≤ 2（前案 A 组治理生效）；
- shortlist 误锁率（锁后执行报错且换工具后成功）< 5%——超阈值优先收紧置信门而非调权重。

## 7. 风险与回退

| 风险 | 缓解 |
|---|---|
| embed 端点延迟/故障拖慢每请求 | `GovernanceEmbeddingCache` 已有 3 连败熔断 + 5min 负缓存；熔断期向量通道跳过，纯工程通道继续 |
| 维度通道误锁（泛指"全部"当具体维度） | 泛指/指代信号不参与打分（复用 `DimensionSpanScanner` 既有判别）；置信门要求 dimHit 或双通道共振 |
| shortlist 注入增加 prompt 长度 | topK=3 + 工具卡紧凑格式；未过门零注入 |
| 锁错工具后模型不纠错 | prompt 指令 + `ToolIndexTool` shortlist directive 双保险："shortlist 均不满足才走 tool_index"是显式许可而非禁止 |
| 向量通道让模型绕过目录 fail-closed 契约 | shortlist 仍只发已注册工具；目录外判定唯一依据仍是 `<tool_metric_catalog>`（契约原文不动） |
