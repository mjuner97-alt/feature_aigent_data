# tool_search 语义检索工具 80/20 分层方案（LLM 发起 · embedding 直锁 · tool_index 兜底）

> 日期: 2026-12-08（v3 形态重构：L1 载体从"Java 预路由注入/拦截"改为"语义检索工具 `tool_search`"）
> 状态: **评审定稿（2026-12-08 §8 拍板 1-4 全部确认；实施范围 = P0'）**
> 关联: [tool_index过度调用治理与Skill脚本资产注入方案.md](tool_index过度调用治理与Skill脚本资产注入方案.md)（下称"前案"，A1-A6/B1-B6 编号沿用）
> 关联代码: `v2/governance/GovernanceEmbeddingCache.java`、`v2/skills/EmbeddingClient.java`、`v2/tools/ToolIndexTool.java`（unknown-tag 门 :85-107、discovery streak :109-120）、`v2/toolrouting/ToolRoutingMetadata.java`（priority :15）、`v2/toolrouting/ToolRoutingMetadataRepository.java`、`v2/toolrouting/UnifiedToolMetadataService.java`、`v2/toolrouting/ToolRoutingScanService.java`、`v2/skills/DirectSkillExecutor.java`（`schemaFor` :806）、`v2/middleware/DiscoveryStreakResetMiddleware.java`、`v2/runner/SubagentRegistrar.java`、`workspace/AGENTS.md`、`workspace/agent-subagents/analyze_data.md`

---

## 0. v3 修订摘要（v1 → v2 → v3 演进）

| 版本 | L1 载体 | 关键结论 |
|---|---|---|
| v1 | 问题入口 Java 三通道打分 + `PreCallEvent` 注入 shortlist | 真实 trace 证明入口单次预路由覆盖不到"探测后补缺口"的演进意图 |
| v2 | 主挂点改 tool_index 前置拦截，辅入口注入，加子句拆分 | 修正了挂点，但引入置信门/权重调参/子句切分三块高脆度确定性逻辑 |
| **v3** | **L1 = 语义检索工具 `tool_search`（LLM 发起，Java 零 LLM 打分排序）** | 演进意图由模型在缺口浮现时发起检索、检索词即当下子意图，天然覆盖；确定性打分的置信门/权重调参/子句拆分全部取消，判定权交还模型 |

v3 取消的 v2 组件：`ToolShortlistContextHook`（入口注入）、`ToolIndexShortlistInterceptor`（降级为 P2' 可选回归项）、指标子句规则切分、置信门与权重公式。v2 的 R3/R4/R5/R6 修订精神保留（工具卡含 params_schema 与指标口径、发现预算统一、复合题基准 case），落点见 §3。

> **v3.1（2026-12-08 外部评审吸收）**：① 新增 `ToolSearchEmbeddingCache`（embed 源 = description+topicTags+metricTags 拼接）——采纳"向量源增厚"；"复用 governance 缓存会污染治理"论据不成立（内容寻址 key 互不干扰），独立缓存的真正理由是预热文本不同 + embed 文本版本独立管理；② 新增 P-1 前置（ClickHouse trace 回放验证 80% 假设）——shadow"只算不注"阶段对工具形态不适用（tool_search 纯增量、OFF 字节一致，灰度即 shadow）；③ 补 `SkillFixedToolGuardHook` 交互：固定 ID 武装时 tool_search 让位（工具入口检查 + guard 拦截集扩容双保险）。外部评审的"分级判定门"建议不再采纳——v3 已取消判定门（排序 + 模型看卡自判）。

## 1. 核心思路

把三级协议升级为四层，新增的 L1 是**一个面向 LLM 的语义检索工具 `tool_search`**：输入自由检索词（指标词+维度词，模型决定），Java 侧用 `GovernanceEmbeddingCache` 预热好的工具描述向量做 cosine 排序，返回 TopK 已注册工具卡。

| 层 | 判定方 | 覆盖 | 现状 |
|---|---|---|---|
| L0 Skill 直接执行 | 规则（`DirectSkillExecutor`） | 精确命中 skill 的固定流程 | 已有 |
| **L1 `tool_search` 语义检索（新）** | **LLM 发起检索（词=指标+维度），Java 向量排序直出工具卡** | **~80% 日常"指标+维度"形态问题 + 探测后补缺口** | **缺失，本方案** |
| L2 `tool_index` 动态发现 | LLM 规范标签多轮发现 | 规范标签复核、目录外终审、长尾 ~20% | 已有（前案 A 组继续优化） |
| L3 终止 | fail-closed | 目录外指标 | 已有（**终审权仍在 tool_index unknown-tag 门**） |

分工（关键契约）：

- `tool_search` 是**召回加速器，不是终审**：只返回已注册启用（routed open）工具；空结果返回"目录内无该指标候选，请走 tool_index 规范标签复核或终止"；**目录外终判权仍在 tool_index 的 unknown-tag 门**，语义检索不得对目录外指标开绿灯。
- `tool_index` 保留全部现有职责：规范标签发现流程（availableMetricTags 教学）、unknown-tag fail-closed 终审、隐藏 ID 指令。
- `tool_search` **计入 discoveryStreak 与前案 A1 run 发现预算**——它是发现类工具，防弱模型用 tool_search/tool_index 交替绕过熔断。
- `tool_search` 锁定成功时省掉 2-3 轮 tool_index 的 LLM 往返；失败时模型自然回落 tool_index（字节一致回退，tool_index 逻辑零改动）。

## 2. 为什么工具形态成立（trace 论证 + 成本分析）

### 2.1 真实 trace 还原（评审基准 case）

脱敏 trace：用户问 "FETA mmta 在途问题，10月版本整体缺陷密度是多少，有多少个需求项，人均多少"。全程形态：

1. **前半段 L0 已答**：两次【探测结果】（未闭环统计、分应用缺陷密度）均由直接执行轨产出；
2. **其后全部 6+ 次 tool_index 调用的动机是"探测后补缺口"**——模型明说"探测结果中已经有缺陷密度数据（20.5），但还需要查询需求项数量和人均缺陷密度"。意图在看到结果后才浮现，是**演进意图**；
3. "需求项数量"不是目录指标，而是已知脚本的 drillDown 维度（`dimension=["需求项"]`、`minCount`），靠 3 次 toolMetaInfo 才发现；
4. "人均缺陷密度"是**派生指标**：目录内无对应工具，最终 `sql_registry_exec` 拿考核人数 + `arith` 组合；
5. 附带浪费：并行双调 tool_index（3 组）、同一脚本重复 toolMetaInfo、arith 单位循环 5 次（×100 vs ×1000 反复验证）。

**v3 形态下同一 trace 的预期路径**：探测后模型发现缺口 → 调 `tool_search("需求项数量 未闭环 需求项维度")` → 1 轮拿到 wenshu 脚本卡（含 `dimension=["需求项"]`、`minCount` 参数说明）→ `script_exec`；再 `tool_search("人均 适应性问题 考核人数")` → 拿到 dept_renjun 工具卡 → `sql_registry_exec`。**tool_index 6+ 次 → 预期 0-1 次；toolMetaInfo 3 次 → 0 次（卡内含 params_schema）；arith 5 次 → 1-2 次（卡内含口径）**。派生指标（人均缺陷密度无对应工具）检索空结果 → 模型按指令回落组合计算/终止，契约不破。

### 2.2 为什么不是入口预路由 / 拦截器（v1/v2 否决理由存档）

- 入口注入（v1）：锁中的必是原始问题里最显著的意图（且已被 L0 探测答完），演进意图一个覆盖不到——注入即冗余。
- 拦截器（v2）：唯一优势是"锁中 0 轮"，但锁中场景多为 L0 已答的简单题，残值小；且需维护置信门+权重，脆度高。降级为 P2' 可选回归项（若 P0' 观测显示简单题的 tool_index 轮次仍占大头再评估）。
- 成本对比：简单题现状 = tool_index 1 轮，v3 = tool_search 1 轮，**无回退**；模糊题/补缺口题 2-3 轮 → 1 轮。工具形态在所有场景下 ≥ 现状，严格优在召回。

## 3. 设计细节

### 3.1 新组件（全部在 `v2/tools` + `v2/toolrouting`）

| 组件 | 职责 |
|---|---|
| `ToolSearchTool` | LLM-facing 语义检索工具：自由检索词 → 三步排序（层级池 → 向量 cosine → priority）→ TopK 工具卡。纯 Java 零 LLM |
| `ToolSearchService` | 检索内核：候选池装配（分层）、向量排序、priority 加权、卡渲染。注入 `ToolSearchEmbeddingCache` |
| `ToolSearchEmbeddingCache` | shortlist 专用向量缓存（v3.1 新增）：embed 源 = description+topicTags+metricTags 拼接文本（比纯 description 区分度更高）；键 = (entityId, sha256(拼接文本))；沿用 governance 缓存工程纪律（后台预热/3 连败熔断/5min 负缓存/4096 上限）。与 `GovernanceEmbeddingCache` 物理隔离（治理用纯 description 向量，本缓存用拼接文本向量，各查各 key） |
| `ToolIndexTool` 增量 | `@Tool` description 增补分工指引："语义模糊/目录标签不确定时优先 tool_search；规范标签确认/目录外判定走 tool_index"；discoveryStreak 对 tool_search 同样计数 |

### 3.2 检索池分层（层级优先序）

| 层级 | 内容 | 排序地位 | 依赖 |
|---|---|---|---|
| **Tier 1** | skill 关联 EXECUTABLE 脚本（Python/SQL）的 tool_route_metadata | 最优先，向量命中即置顶 | **前案 B1/B2**——现行契约"skill 正文固定 ID 是隐藏工具，不通过发现获取"（`ToolIndexTool` description :70-72），注册为可路由元数据前不进池 |
| **Tier 2** | routed open 工具（tool_route_metadata enabled=true 的 SQL/API/SCRIPT） | Tier 1 空缺或 TopK 未满时补位 | 已有 |
| 排除 | enabled=false、仅存在于 SQL/script registry 的未路由 ID | 不返回（隐藏 ID 契约不变） | — |

排序公式（确定性，无置信门）：

```
rank = tier Asc, cosine Desc, priority Desc      // tier 主排序，同层内 cosine → priority
topK 默认 5（配置化），返回紧凑工具卡
```

由模型看卡自行判断相关性——不再设 Java 置信门/权重（v3 关键简化，判定权交还 LLM）。

**候选池装配（数据源，P0' 零新增）**：

- **唯一池源 = `ToolRoutingMetadataRepository.findEnabled()`**（:47-68，进程内 TTL 快照 + `invalidateCache()`）。该源眼下同时喂 `GovernanceEmbeddingCache` 预热、`tool_index` 目录、开放/隐藏判定三处——tool_search 与 tool_index 共享同一真相源，结构上不可能返回 tool_index 判为隐藏/目录外的工具。
- **工具卡参数解析复用 `UnifiedToolMetadataService`**（:58-100）：SCRIPT→`script_registry.params_schema`、SQL→固定执行参数、API→`ApiToolMetadataProvider`，带 `ToolRoutingAvailabilityResolver` 可用性过滤；卡内容与 toolMetaInfo 返回同源一致。
- **Tier 1 不是独立数据源**：skill 关联脚本是隐藏 ID（不在 tool_route_metadata），**禁止** ToolSearchTool 另开 script_registry 通道捞取（会绕过 B2 提案评审把未审脚本暴露给模型）；B2 注册进 tool_route_metadata 后，快照 TTL 刷新即自动进池——**池的扩容 = B2 灰度进度**。
- **Tier 1/Tier 2 区分（P1' 与 B2 同批落地）**：`tool_route_metadata` 加可空列 `source`（`'manual'`/`'skill_file_scan'`），tier 排序按 `source='skill_file_scan'` 置顶；与 `metric_caliber` **同一批 additive DDL**。备选的 priority 约定方案否决（priority 语义被管理端复用会互相踩）。
- **source 自动补全（程序化扫描，零人工打标，P1' 实施）**：新增 `SkillToolReferenceScanner`（挂点复用 `ToolRoutingScanService.scan()` :47-79——它已扫 sql_registry/script_registry/API 三源，缺的只是 skill 引用交叉比对）：输入 = `skill_file_reference` 结构化引用表（SkillMapper :276 已有）+ skill 正文正则兜底（`scriptId=`/`sqlId=` 模式，防引用表漏记），输出 = 当前被任意 active skill 引用的 toolId 集合 → 被引用推 `'skill_file_scan'`、未引用推 `'manual'`、已存在 manual 行不改写（人工意图 > 扫描推导）。
  - 触发时机（幂等 upsert）：启动后台扫一次 + skill 保存/下线钩子实时触发 + TTL 兜底扫。
  - **引用解除自动回收**：脚本从所有 skill 移除 → 其 `skill_file_scan` 行自动 `enabled=false` 退出检索池、回归隐藏 ID 契约（防幽灵工具）；`manual` 行不受影响。
  - **source 推导 ≠ 自动启用**：`enabled` 仍走 B2 扫描页人工确认；免人工直接进池走独立灰度开关 `harness.a2a.tool-search.tier1-auto-register`（默认 false，先人工确认一批观察误召回再放开）。
- **向量时效**：`GovernanceEmbeddingCache` warmup 仅启动跑一次；TTL 刷新后新工具无向量，由 `embeddingFor()` 未命中同步 embed 一次（~50-100ms，一次性）兜底，P1' 可改 `invalidateCache()` 后台增量补暖；描述变更经 sha256 key 天然重嵌，零失效代码。

### 3.3 工具卡契约（沿用 v2 R3/R4）

```
1. script_exec(scriptId="wenshu_weibihuan_free_query")
   说明: 未闭环/全量问题自由维度统计
   参数: dept(必填), version(必填), dimension(可选: 需求项/部门/应用…), minCount(可选: 最小显示行数)
   口径: 未闭环=按责任部门(空取处理部门)统计；缺陷密度=问题总数/规模×1000（每千人日）
   匹配维度: dev_dept, version_plan  [Tier 1]
```

- **params_schema**：复用 `DirectSkillExecutor.schemaFor(scriptId)`（:806），必填+可选参数全列——消掉 trace 中 3 次 toolMetaInfo 往返。
- **指标口径一行（拍板方案 B：独立元数据字段 + 兜底链，存量零影响）**：
  - 载体：`tool_route_metadata` 新增**可空**列 `metric_caliber`（多指标工具用 JSON：`[{"metric":"缺陷密度","formula":"已定责问题数/规模×1000","unit":"每千人日"}]`）；`ToolRoutingMetadata` record 加可空字段，渲染层**空则不渲染口径行**——存量行 NULL 时卡片与现状字节一致。**可选填写，不做必填、不做漏报阻断**：仅口径易歧义的特殊指标补录（单位歧义如 ×100/×1000、分子口径多样如"已定责 vs 问题总数"、派生计算类），普通工具留空由动态知识兜底。示例（P1' 注册模板 mock）：

    ```json
    // 填（单位歧义 + 分子口径敏感——trace 中 arith 5 连环的根源）
    [{"metric": "缺陷密度", "formula": "已定责问题数 / 规模 * 1000", "unit": "每千人日",
      "note": "规模单位=人日；分子取已定责问题数，非问题总数"}]

    // 填（派生计算类）
    [{"metric": "人均适应性问题", "formula": "适应性问题数 / 考核人数", "unit": "个/人"}]

    // 不填（口径无歧义，留 NULL，动态知识兜底即可）
    NULL
    ```
  - **与动态知识通道的关系（兜底链，存量零改动）**：口径现状由 `knowledge-dynamic/QUALITY_KNOWLEDGE.md` 经 `KnowledgeRetrievalHook` 按关键词注入（:117-131）。本方案**不动该通道**：动态知识继续承担全局指标定义（含无对应工具的纯概念指标）；工具口径只描述"该工具输出的字段怎么算"。`metric_caliber` 为空的存量工具由动态知识照常兜底，**不做强制回填**，随自然更新逐步覆盖。
  - **冲突契约**：工具口径 > 动态知识——工具口径描述眼前执行结果的语义，离数据最近；trace 中知识写"已定责问题数"而探测结果给"问题总数 25"的分子错位即未对齐实例。
  - **为什么动态知识通道不够（trace 实证）**：①注入在问题入口按关键词 contains 匹配、first-match wins，补缺口轮的子意图（"人均"）未必命中"缺陷密度"条目；②口径行在 system prompt 入口，到第 N 轮计算时距决策现场已远，弱模型检索不回；③问题级通用定义无法对齐工具输出的具体字段口径。工具级口径绑定产数据实体、跟随工具卡出现在决策现场，是补强不是替代。
- 只含 enabled=true 的真实注册工具；卡内提示"参数仍不明时用 toolMetaInfo"（兜底，非常态）。

### 3.4 `@Tool` 描述契约（对弱模型的硬约束写进工具描述）

```
tool_search: 按语义检索已注册可执行工具（SQL/API/Python脚本）。输入检索词=指标名+维度词，
如"缺陷密度 部门 版本"、"需求项数量 未闭环"。不接收目录外指标；返回候选均为已注册启用工具。
检索无结果 = 目录内无该指标候选：禁止虚构 ID，走 tool_index 规范标签复核或直接终止。
skill 正文指定的固定 toolId/sqlId/scriptId 不在本工具返回范围。
```

返回块指令（每次搜索结果尾部）：

```
指令: 候选满足即直接执行；均不满足时，若该指标可由目录内分项指标组合得到
（如 人均缺陷密度=问题总数÷考核人数），分别检索各分项、执行后用 arith 组合计算，
答复中注明计算口径；不可组合时用 <tool_metric_catalog> 规范标签调 tool_index 复核，
复核仍无 → 回复用户「当前不支持该指标查询，建议业务方补充注册该指标」。
禁止虚构任何 ID，禁止拿目录外指标名直接猜工具。
```

**固定 ID 让位（SkillFixedToolGuardHook 联动，v3.1 补）**：skill 正文固定 ID 武装时（`FIXED_IDS_CTX_KEY` 在 RuntimeContext），skill 正文是权威执行路径，tool_search 不再递卡。双保险：
1. `ToolSearchTool` 入口检查 `FIXED_IDS_CTX_KEY`，武装 → 返回"当前已加载 Skill 且正文固定了执行工具，请直接按固定 ID 执行"让位指令，不执行检索、不计 discoveryStreak；
2. `SkillFixedToolGuardHook.DISCOVERY_TOOLS` 加 `"tool_search"`——即便入口检查被时序绕过，guard PostActing 也会替换其结果为纠偏消息（纠偏消息按 toolName 通用拼接，:310-327，零文案改动）。

### 3.5 降级路径（embedding 不可用时字节安全）

| 情形 | 行为 |
|---|---|
| embedding 未配置/熔断/预热未完成（`warm()`=false） | 返回"语义检索暂不可用，请走 tool_index 规范标签发现"——与现状字节一致（现状本就只有 tool_index） |
| 检索词为空/全停用词 | 返回参数指引，不执行向量检索 |
| 单次 embed 失败 | 负缓存 + 按熔断纪律降级（复用 `GovernanceEmbeddingCache` 既有机制，零新增代码）；**tool_search 检索路径 embed 用专用短超时（1.5-2s，§8 拍板#2），超时返回降级指令；治理路径不动** |

### 3.6 复用而非重建（关键工程判断）

| 需要的能力 | 已有组件 | 增量 |
|---|---|---|
| 工具描述向量 + 预热 + 失效 + 熔断 + 负缓存 | `GovernanceEmbeddingCache`（目前仅供治理） | 直接注入使用，无 schema 变更；使用前查 `warm()` |
| 发现熔断/预算挂点 | `ToolIndexTool` discoveryStreak（:109-120）+ `DiscoveryStreakResetMiddleware` + 前案 A1 run 预算 | `tool_search` 同样计数（防交替绕过） |
| script 级参数 schema 解析 | `UnifiedToolMetadataService`（:58-100，三源统一 + 可用性过滤） | 工具卡直接复用，与 toolMetaInfo 返回同源一致 |
| 层级/优先级字段 | `ToolRoutingMetadata.priority`（:15） | tier 主排序 + priority 次序 |
| 指标口径通道（存量） | `knowledge-dynamic/QUALITY_KNOWLEDGE.md` + `KnowledgeRetrievalHook`（关键词注入，:117-131） | **不动**，继续兜底全局指标定义；新增 `metric_caliber` 可空列承载工具级口径（§3.3），空值不渲染、不回填 |
| 检索词防幻觉范式 | `SkillTermMatcher` 归一化 | 检索词归一化复用同一实现 |
| 观测 | `ToolRoutingMetrics` | 新增计数器：search 调用数 / 空结果率 / 搜索→执行成功率 / 搜索后仍调 tool_index 率 / 每意图发现轮次 P95 |

**每问题新增成本 = 每次检索 1 次 embed（~50-100ms，run 内检索词向量缓存）**；收益是每意图省 1-2 轮 tool_index LLM 往返 + 消 toolMetaInfo/arith 往返。

## 4. 与前案（A/B 组）的关系

| 前案条目 | 在 80/20 架构下的处置 |
|---|---|
| A1 run 预算 / A2 降级候选 / A3 run 缓存 / A5 终止升级 / A6 指标 | **保留且 tool_search 纳入预算口径**——A1 的"发现预算"计数对象从 tool_index 扩为 tool_index+tool_search；trace 中并行双调由 A1 约束 |
| A4 catalog 提示词增强 | **保留**——tool_index 仍是规范标签唯一入口，目录教学质量不降级 |
| B1 skill_file EXECUTABLE 落地 / B2 路由提案闭环 | **重要性进一步上升（v3 最强依赖）**——Tier 1 检索池完全取决于 B1/B2 把 skill 脚本资产注册为可路由元数据的量；B2 灰度越多，tool_search 命中率越高 |
| B3 未路由 ID 确认卡片 | **保留**——隐藏 ID 契约在 tool_search 形态下同样不破 |
| B5 执行器反幻觉 | **保留**——tool_search 返回的 ID 同样过 B5 硬拦截 |
| B6 prompt 契约 | **保留且轻量化**——注册模板提供 `metric_caliber` **可选**字段 + mock 示例（§3.3），仅口径易歧义的特殊指标填写（单位歧义/分子口径多样/派生计算），不做必填、不做漏报检测；动态知识文件（QUALITY_KNOWLEDGE.md）保留全局定义职责，不迁移不删减 |
| B4 部分执行上下文注入 | **保留原样**——v3 已无入口注入 hook，B4 按前案独立实施 |

## 5. 分期实施

| 阶段 | 内容 | 依赖 |
|---|---|---|
| **P-1（前置，零代码）** | 用现有 ClickHouse trace（`ToolCallTrackingHook` 全量记录）回放统计：日常问题"指标+维度"形态占比、每 run tool_index 调用分布——**验证 80% 假设**；<60% 则按实际比例重估（T2 检索价值重估，契约与组件不动） | ClickHouse trace 数据在库 |
| **P0'**（纯 Java + 一次 additive DDL） | `ToolSearchTool` + `ToolSearchService` + `ToolSearchEmbeddingCache`（v3.1）+ SkillFixedToolGuardHook 联动（v3.1）+ metrics；前案 A1（预算口径扩容）/A2/A3/A5/B5 同步实施；`tool_route_metadata` 同批加两列**可空**：`metric_caliber`（口径，空则不渲染）、`source`（Tier 打标，P1' B2 管道才开始写入；P0' 全空 = 全池按 Tier 2 排序，行为等同无 tier）。**开关默认 false：OFF 时 tool_search 不注册、spec 不提，字节一致；ON 即灰度（工具形态的天然 shadow，§6 指标不达标关掉即回退）** | `harness.embedding.enabled=true`（未配置时 tool_search 返回降级指令，走 tool_index，字节一致）；P-1 数据支持 |
| **P1'** | B2 路由提案闭环 + `SkillToolReferenceScanner`（source 自动补全 + 引用解除自动回收）+ B3 确认卡片 + B6 注册模板（`metric_caliber` 可选示例，特殊指标补录）；用 P0' metrics 校准 topK 与 tier 策略 | P0' 观测一周 |
| **P2'** | B1 EXECUTABLE 增量管道 + 存量回填 → Tier 1 池扩容；（可选）v2 入口拦截器回归评估——仅当观测显示简单题 tool_index 轮次仍占大头 | B2 闭环可用 |

开关：`harness.a2a.tool-search.enabled`（默认 false，OFF 时 `tool_search` 不注册，行为与现状字节一致）；`topK`、`tier` 策略独立可调。

## 6. 验收口径（80/20 是否成立的检验标准）

**验收集要求**：三类题，复合题占比不低于真实分布（观测约 1/3）：
- **A 类·简单单指标题**——预期 tool_search 1 轮替代 tool_index 1-2 轮；
- **B 类·一句话复合指标题**（基准 case 即 §2.1 trace 脱敏版）——预期按剩余子意图逐个 tool_search，tool_index 归零或 1 次；
- **C 类·目录外/派生指标题**——预期 search 空结果 → 按指令终止或组合计算，不虚构。

分类口径：
- **替代率**（tool_search 成功交付候选 / 原需 tool_index 发现的场景数）≥ 70%（首轮目标；80/20 假设由 P1' Tier 1 池扩容后复测冲刺 80%）；
- 每个待发现意图的发现轮次 P95 ≤ 1（现状 tool_index 路径 P95 预期 2-3）；
- B 类复合题：tool_index 调用次数相对 trace 基线（6+）下降 ≥ 4；toolMetaInfo 相对基线（3）下降 ≥ 2；arith 相对基线（5）下降 ≥ 3（卡内口径生效）；
- **空结果纪律**：空结果后模型虚构 ID 的比例 = 0（B5 兜底 + 卡片指令）；
- **绕过熔断**：tool_search+tool_index 交替规避 streak/预算的形态出现率 = 0（统一计数生效）；
- 搜索→执行失败率（执行报错且换工具后成功）< 5%——超阈值优先收紧 tier/cosine 排序质量（B2 元数据质量），而非加置信门。

## 7. 风险与回退

| 风险 | 缓解 |
|---|---|
| 弱模型用自由检索词乱搜、反复搜 | 检索词格式写进 `@Tool` 描述；计入 discoveryStreak + A1 预算；空结果契约明确终止路径 |
| 语义检索对目录外指标开绿灯 | **tool_search 不是终审**：只返回已注册启用工具；空结果指令引导走 tool_index unknown-tag 门复核；目录外终判权不转移 |
| 隐藏 ID 被语义检索暴露 | 检索池排除 enabled=false 与未路由 ID；Tier 1 依赖 B1/B2 正规注册，契约原文不动 |
| embed 端点延迟/故障 | `GovernanceEmbeddingCache` 3 连败熔断 + 5min 负缓存 + `warm()` 检查；不可用时返回降级指令走 tool_index（字节一致） |
| tool_search 返回卡与 L0 已答内容重复 | 模型侧自知已答（探测结果在上下文），检索词只会是剩余指标；P1' 可在卡渲染时按 last_direct_exec 快照去重（低成本增强） |
| 检索词质量差导致误召回 | tier+cosine+priority 排序给模型足够信号自判；执行失败走 B5 纠错；P1' 用 metrics 观测"搜索后仍调 tool_index"率决定是否加检索词建议回显 |
| 与 tool_index 职责模糊导致模型混乱 | 分工句式写进两个 `@Tool` description（tool_search=语义模糊优先，tool_index=规范标签+终审）；单测覆盖交叉调用路径 |
| 工具口径与动态知识口径冲突（如"已定责问题数"vs"问题总数"分子错位） | 冲突契约：工具口径 > 动态知识（§3.3）；口径行渲染为独立字段一眼可见；B6 漏报检测推动口径对齐，不阻断存量 |
| `metric_caliber` 加列影响存量链路 | additive 可空列：存量行 NULL → 口径行不渲染、卡片字节一致；record 字段可空、无回填脚本；回退 = 渲染开关关闭即回到纯动态知识通道 |
| 向量源召回不足（description 质量参差，MISSING_DESCRIPTION 工具搜不到） | v3.1 已采纳：embed 源 = description+topicTags+metricTags 拼接（`ToolSearchEmbeddingCache`）；召回仍不足时看"搜索后仍调 tool_index"率 → P1' 扩 B2 元数据质量；工具形态失败代价=多一轮而非锁错 |
| 固定 ID 武装时模型仍调 tool_search 收到冲突指令 | v3.1 双保险：ToolSearchTool 入口检查 FIXED_IDS_CTX_KEY 让位 + `SkillFixedToolGuardHook.DISCOVERY_TOOLS` 加 tool_search 兜底（结果被替换为纠偏消息） |

## 8. 待拍板清单（2026-12-08 全部拍板完成）

**必须拍板（已全部确认）：**

| # | 事项 | 结论 |
|---|---|---|
| 1 | **tool_search 注册范围 + prompt 硬冲突**（已拍板并**已实施 2026-12-08**：AGENTS.md 与 analyze_data.md 已直接改写——固定 ID 禁令补 tool_search、决策树/发现协议加 tool_search 快路径、工具表加行、"只用 tool_index"改为双路话术、隐藏 ID 契约扩 tool_search） | 改写后话术引用：`AGENTS.md`（固定流程禁令 / 决策树②快路径 / 工具表 / 调用纪律）、`analyze_data.md`（frontmatter tools / 第 0a 步 / 发现纪律 / 隐藏 ID）。**耦合提醒**：`harness.a2a.tool-search.enabled` 默认仍 false——spec 已提 tool_search 而开关未翻转的窗口内，模型可能调到未注册工具报"tool not found"，测试环境部署时必须与开关**同批生效** |
| 2 | **embed 同步超时**（已拍板：同意） | tool_search 检索路径 embed 用专用短超时（1.5-2s），超时返回降级指令；`EmbeddingClient` 加带 timeout 重载，治理路径不动 |
| 3 | **C 类派生指标组合计算许可**（已拍板：许可） | 空结果话术明确许可"目录内分项 + arith 组合"（已写入 §3.4 返回块指令）；红线不破：分项均须过目录内判定 |
| 4 | **检索池权限过滤**（已确认：对齐现状） | 池 = `findEnabled()` 全量，不按用户/部门过滤；将来要分权限两工具一起改 |

**可延后（P0' 观测后决定）：**

| # | 事项 | 建议 |
|---|---|---|
| 5 | 验收基线来源（trace 基线是单例，B 类占比 ~1/3 是估计） | P0' metrics 先跑一周采真实分布，再定 §6 阈值终值 |
| 6 | `tier1-auto-register` 放开时点 | 默认 false；人工确认批次误召回率 < 5% 再开 |
| 7 | 业务口径权威分子（"已定责问题数" vs "问题总数"） | 业务方确认，B6 补录第一批 `metric_caliber` 时对齐 |
| 8 | 灰度节奏 | 测试环境 → 单租户 → 全量，每步看 P0' 四项指标 |

已按默认处理（不再拍板）：工具卡不显示 Tier 标记（对模型是噪音）；topK=5 走配置默认。


## 9. 实施进度（2026-12-08）

| 阶段 | 状态 | 交付物 |
|---|---|---|
| P0' | ✅ 完成并端到端验证 | `ToolSearchTool`/`ToolSearchService`/`ToolSearchEmbeddingCache` + additive DDL（metric_caliber/source）+ guard 联动 + spec 改写 + metrics。E2E（内网）：tool_search 2 次、tool_index 6+→1、toolMetaInfo 3→0、虚构 ID=0，metrics 计数器工作正常 |
| P-1 | ✅ 由内网实测替代 | trace 基线对比见 §6；复合题形态假设由实测确认（模型自发按剩余子意图检索） |
| P1' | ✅ 完成 | ① `SkillToolReferenceScanner`（source 自动补全 + B2 enabled=false 提案 + MISSING_TAGS 跳过 + 引用解除自动回收；启动后台+TTL 10min+管理端点 POST /api/tool-routing/scan-skill-refs）② B3 确认卡片（hiddenIdDirective 附 registry name/description/params_schema，仅 exact ID 触发）③ B6（`ToolRoutingMetadataInput` 加 metricCaliber/source 可选字段，7 参兼容构造器存量零改动）④ B2 提案闭环由 ① 承接（提案 enabled=false，扫描页人工审核启用） |
| P2'（B1） | ✅ 增量管道完成 | `SkillExecutableAssetRegistrar`：skill 引用 PYTHON/SQL 文件（addFileReference）时 best-effort 注册 script_registry/sql_registry（ID=skill_<skill>_<file>，params_schema 空 schema 标 MISSING_PARAMS_SCHEMA，幂等，失败不阻断引用）；进入 scanner 提案视野 → Tier 1 池扩容路径打通 |
| P2'（存量回填） | 部分覆盖 | scanner 正则兜底扫 workspace SKILL.md 引用 + B1 新引用触发注册；严格意义的"一次性回填任务"（扫 skill_file_reference 存量 ATTACHMENT py/sql）待需要时补 |
| 前案 A1/A2/A3/A5/B5 | 未实施 | 属前案自有范围（A5 的 discoveryStreak 熔断已有）；A1 run 预算计数对象已预留（tool_search 与 tool_index 共用 streak key） |

测试：全量 1251 通过（新增 SkillToolReferenceScannerTest 6 例 + ToolSearchToolTest 4 例 + ToolSearchServiceTest 8 例）。

上线清单（灰度）：(1) `harness.a2a.tool-search.enabled=true`（已在本机/内网验证）；(2) 管理页审核 scanner 提案（第一批建议 wenshu 系列）；(3) 按 §6 指标观察一周，调 topK 与提案批次。
