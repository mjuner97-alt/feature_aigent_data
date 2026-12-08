# tool_index 过度调用治理与 Skill 脚本资产注入 tool_index 体系方案

> 日期: 2026-12-08
> 状态: 方案评审稿（未实施）
> 关联代码: `v2/tools/ToolIndexTool.java`、`v2/toolrouting/*`、`v2/middleware/DiscoveryStreakResetMiddleware.java`、`v2/middleware/ToolMetricCatalogMiddleware.java`、`v2/skills/DirectSkillExecutor.java`、`v2/router/DirectRouteSeam.java`、`v2/hooks/LastDirectExecContextHook.java`、`v2/hooks/SkillFixedToolGuardHook.java`

---

## 1. 背景与问题陈述

当前数据查询链路是三级协议：

1. **Skill 直接执行轨**（绕过 LLM）：`DirectSkillExecutor` 规则命中 → 直接调 `script_exec` / `sql_registry_exec`；
2. **Skill 正文固定 ID 轨**：LLM 加载 SKILL.md，正文声明固定 `scriptId/sqlId`，`SkillFixedToolGuardHook` 机械拦截 `tool_index` 防绕路；
3. **动态发现轨**：LLM 用 `<tool_metric_catalog>` 中的规范标签调 `tool_index` → 拿候选 → 执行器执行。

线上暴露两类问题：

- **问题一：tool_index 过度调用**。弱模型在动态发现轨上反复换标签探测、翻页式重查，甚至在执行器调用之间反复重新发现，浪费轮次与 token，长任务超时。
- **问题二：Skill 脚本资产游离在 tool_index 体系之外导致幻觉**。存量 Skill 及 skill_file 附件中的大量 Python/SQL 脚本没有进入 `script_registry` / `tool_route_metadata` 注册体系；当用户问题只命中 Skill 的一部分（直接执行轨执行了一部分，其余落穿 LLM 链路）时，模型缺少"本轮已执行了什么、还有哪些真实可用的 ID"的上下文，出现编造 `scriptId`、虚构参数、重推 SQL 的幻觉。

---

## 2. 现状代码梳理（问题定位的事实依据）

### 2.1 tool_index 调用链现状

| 组件 | 现状 | 与过度调用的关系 |
|---|---|---|
| `ToolMetricCatalogMiddleware.renderCatalog()` | 只渲染 topic→metrics 两级清单，**不渲染维度、不渲染工具数** | 模型想知道维度必须先发一次 tool_index 拿 `availableDimensionTags`，协议天然多轮 |
| `ToolIndexService.index()` | topic ∧ metric ∧ dimension 三级确定性过滤；严格空匹配时只返回 `availableMetrics/availableDimensions` 指引 | 空匹配后模型只能"换词再查"，没有降级候选 |
| `ToolIndexTool.toolIndex()` | 每次调用 `catalogService.snapshot()`（DB 查询）；未知标签 fail-closed 拒绝 | 相同标签组合重复查询无缓存无提示；未知标签被拒后模型倾向换词重试 |
| `DiscoveryStreakResetMiddleware` | 连续发现熔断 `MAX_DISCOVERY_STREAK=3`，**执行器调用即清零** | 只防"连续空转"，不防总量：多指标分析 N 个指标 × 每指标最多 3 次 = 3N+ 次调用/run |
| `SubagentRegistrar` | 子 agent 克隆 RuntimeContext | 主/子 agent 各自独立走一遍发现，无共享预算 |

### 2.2 Skill 资产注册链现状

| 组件 | 现状 | 与幻觉的关系 |
|---|---|---|
| `skill_file` / `skill_file_reference`（V20260801.1 迁移） | `reference_type` 注释明确写着 `ATTACHMENT/EXECUTABLE(后期用)`，**EXECUTABLE 未实现** | Skill 附件 py/sql 永远进不了 `script_registry`/`sql_registry` |
| `script_registry` / `sql_registry` | 大量存量条目**未路由**（`tool_route_metadata` 无记录） | `ToolRoutingCatalogService.buildSnapshot()` 只收 `findEnabled()` 且 topic/metric 非空的条目 → 未路由条目全链路不可见 |
| `ToolRoutingScanService.scan()` | 已能扫出 `metadata==null` 的未路由候选并标 `MISSING_DESCRIPTION` 等问题 | 只做诊断展示，没有"一键生成路由元数据提案"的闭环 |
| `SkillFixedToolGuardHook` | 仅当 skill 正文被 `load_skill_through_path` 加载且声明了固定 ID 才武装 | Skill 未被选中加载时，固定 ID 对模型完全不可见 |
| `LastDirectExecContextHook` | 只注入**上一轮****最后一条**直接执行快照（question/skill/script_id/params/result digest），且只对追问轮生效 | 本轮部分执行（PROBE_THEN_AGENT / AGENT_FALLBACK 落穿）时，`candidateExec` 与 plans 中已执行/已计划内容没有注入 → 模型视角缺失 |
| `ScriptExecTool` / `SqlRegistryExecTool` | ID 未命中时返回普通报错 | 报错里没有"相近已注册 ID"提示，模型看到报错继续编 ID 或盲目 tool_index |

---

## 3. 方案 A：tool_index 过度调用治理

### A1. Run 级发现预算（总量熔断，与 streak 互补）

- `ToolIndexTool` 新增 `RUN_DISCOVERY_BUDGET_KEY`，每次调用递增；超过预算（默认 4，配置 `harness.a2a.tool-index.run-budget`）返回终止 directive（文案沿用 streak 熔断风格）。
- 与 `MAX_DISCOVERY_STREAK=3` 并存：streak 管"连续不执行空转"，budget 管"整个 run 总量"。子 agent 克隆 context 自然获得独立预算（现有语义保留）。
- 开关：`harness.a2a.tool-index.run-budget.enabled`，默认 false，flag OFF 行为与现状逐字节一致（对齐 `DirectRouteSeam` NG-19 回退契约风格）。

### A2. 空匹配降级候选（一轮拿到可用结果）

- `ToolIndexResponse` 新增 `relaxedMatches` + `missingDimensionTags` 字段：严格 topic+metric+dimension 匹配为空时，回退返回"仅 topic 匹配"的候选，并明确标注缺失的维度标签。
- 目的：模型一轮内拿到"可先用/需补维度"两类信息，消除"换词重查"的最大诱因。
- `ToolIndexToolTest` 补断言：严格空 + topic 命中 → 返回 relaxed 而非空列表。

### A3. Run 内 catalog 与结果缓存

- `ToolIndexTool` 在 RuntimeContext 缓存本次 run 的 catalog snapshot（一次 DB 查询复用整个 run）。
- index 结果按归一化 tag 组合缓存；完全相同组合的重复调用直接返回缓存并附"重复查询提示"，同时计入 A1 预算（提示文案提醒模型改用已有候选执行）。

### A4. 目录提示词增强（减少"必须先查才知道维度"）

- `ToolMetricCatalogMiddleware` 在 `maxChars` 预算内渲染 metric→dimensions 摘要（降级链：完整 topic→metric→dims > topic→metrics（现状） > topics-only）。
- 明示协议："已知 topic+metric+dimension 时一次 tool_index 传全，禁止分轮探测"。
- 上线顺序：先全量观测 catalog 长度分布（metrics 已有 `catalogSize`），确认超限占比后再决定默认档位。

### A5. 未知标签拒绝的终止升级

- 未知标签 fail-closed 文案追加："累计第 2 次未知标签后必须终止查询，直接回复用户不支持该指标"。由 `RUN_DISCOVERY_BUDGET` 计数器旁路记录 unknown-tag 次数实现，无新状态。

### A6. 观测指标

- `ToolRoutingMetrics` 新增：每 run 发现调用次数直方图、unknown-tag 重试计数、budget 触发计数、relaxed 降级命中率。
- 验收口径：上线后 P95 (tool_index 次数/run) 从现状观测值降到 ≤2，budget 触发率 <1%。

---

## 4. 方案 B：Skill 脚本资产注入 tool_index 体系 + 幻觉治理

### B1. skill_file EXECUTABLE 落地（增量注册管道）

- `SkillSaveTool` / `CaptureSkillSaveTool` 保存 Skill 时，对 PYTHON/SQL 附件：
  - 自动创建/更新 `script_registry`（py）或 `sql_registry`（sql）记录；
  - ID 规范：`skill_<skillName>_<sanitized_file_name>`；
  - `params_schema` 从 SKILL.md 参数表确定性提取，提取失败则注册为空 schema 并标 `MISSING_PARAMS_SCHEMA` 问题（沿用 scan 服务的问题码风格）；
  - 写 `skill_file_reference.reference_type = 'EXECUTABLE'`。
- 存量回填：一次性任务扫 `skill_file_reference` 中 `ATTACHMENT` 的 py/sql 附件生成提案清单，管理页人工确认后批量注册。

### B2. 注册→路由元数据自动提案（闭环 ToolRoutingScanService）

- 管理页新增批量操作"生成路由提案"：对 `scan()` 中 `metadata==null` 的条目（含 B1 新注册的）自动填充：
  - `topicTags` ← 关联 Skill 的 `SkillRoutingMetadata.topicTags`/`domainTags`；
  - `metricTags` ← keywords 前 N 个；
  - **`enabled=false` 灰度写入，绝无自动 enabled=true**；管理员逐条审核启用后进 catalog。
- 无关联 Skill 的条目 topic/metric 留空标 `MISSING_TAGS`，禁止进提案（对齐 catalog 要求 topic/metric 非空的结构约束）。

### B3. 未路由注册 ID 的"可确认、防枚举"可见性

- `ToolIndexTool.isRegisteredHiddenId()` 命中分支（现有 hiddenIdDirective）增强：directive 附上该 ID 的 name/description/params schema（从 registry 读取），使"模型已从 Skill 正文/上下文拿到真实 ID"时能自我确认参数，不再需要额外猜测。
- 语义保持 fail-closed：模糊 tag 探测依然查不到未路由条目（防枚举不放松），只有 **exact ID** 传入时才给确认卡片。

### B4. 部分执行上下文注入（消除部分执行幻觉的核心）

- 新增 `PartialDirectExecContextHook`（或扩展 `LastDirectExecContextHook`）：
  - 触发条件：`DirectRouteSeam` verdict 为 `PROBE` / `AGENT` 且 plans/candidateExec 非空；
  - 注入 `<direct_exec_context>` 块：本轮已直接执行/已计划的 skill 名、`scriptId/sqlId`、已填参数、result digest（复用 `truncateDigest` 截断）、未覆盖维度清单；
  - 附指令："补充查询优先使用上述已注册 ID，或用 `<tool_metric_catalog>` 规范标签调 tool_index；禁止虚构 scriptId/sqlId"。
- 追问轮行为不变（`LastDirectExecContextHook` 原样保留），本 hook 只补"本轮落穿"场景。
- 注入上限：只取 top1 plan + 摘要，防 prompt 膨胀。

### B5. 执行器反幻觉硬拦截

- `ScriptExecTool` / `SqlRegistryExecTool` ID 未命中时，返回 corrective 文案：
  - 按 name/description 相似度给出 top3 已注册 ID 建议；
  - 终止规则："若建议均不匹配，停止调用，直接回复用户不支持该指标查询"。
- metrics 记 `hallucinated_id` 计数，作为幻觉率观测口径。

### B6. Prompt 契约同步

- `AGENTS.md` / `skills/_common/SKILL.md` 增加"direct_exec_context 块优先"条款，与 B4 对齐；同步 `ToolIndexTool` 的 @Tool description 中"Skill 固定 ID 是隐藏工具"表述，补"未路由注册 ID 可用 exact ID 确认"。

---

## 5. 分期实施计划

| 阶段 | 内容 | 改动面 | 依赖 |
|---|---|---|---|
| P0（纯 Java+配置，零 schema 变更） | A1 run 预算、A2 降级候选、A3 run 缓存、A5 终止升级、A6 指标、B5 执行器反幻觉 | `ToolIndexTool`、`ToolIndexService(+Response)`、`DiscoveryStreakResetMiddleware`(不动)、两个执行器、metrics | 无 |
| P1（管理页+prompt） | A4 目录增强、B2 路由提案闭环、B3 确认卡片、B4 部分执行上下文注入、B6 prompt 契约 | 中间件、scan/admin 服务、新 hook、prompt 文档 | P0 的 metrics 观测数据 |
| P2（schema/回填） | B1 EXECUTABLE 增量管道 + 存量回填任务 | `SkillSaveTool`、`CaptureSkillSaveTool`、一次性脚本 | B2 提案闭环已可用 |

全部新行为挂开关，flag OFF 与现状逐字节一致；P0 上线后先观测一周再推 P1。

## 6. 风险与回退

| 风险 | 缓解 |
|---|---|
| A1 预算过小误伤多指标长分析 | 默认 4 可配置；上线后用 A6 直方图校准；streak=3 语义不动 |
| A2 降级候选扩大返回面 | 仅在严格空匹配时触发；候选数受 `MAX_LIMIT=20` 既有约束 |
| B2 自动提案错标 | enabled=false 灰度 + 人工审核双闸门；`MISSING_TAGS` 不进提案 |
| B4 注入上下文过长 | top1 plan + digest 截断，复用现有 `truncateDigest` 纪律 |
| B1 参数提取失败 | 空 schema 注册 + `MISSING_PARAMS_SCHEMA` 问题码，管理员页可见，不影响 Skill 原有直接执行轨 |
| 幻觉治理误拦截合法新 ID | B5 建议 top3 相似度阈值保守；报错永远附"如何注册新脚本"指引 |
