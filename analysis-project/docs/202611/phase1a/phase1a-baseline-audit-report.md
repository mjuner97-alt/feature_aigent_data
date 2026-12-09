# Phase 1A — 1A-0 Baseline & Compatibility Audit 报告

> 状态：**已完成（2026-11-26）** | 依据：Doc 2《Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2》§33 1A-0 Scope | 性质：只读审计，零代码修改
> Exit Criteria 核对：差异清单闭环（§7）✅；VP-3 三项前置风险全部有结论（§2）✅

## 1. 审计范围与方法

按 Doc 2 §33 1A-0 Scope 逐项核实：V1/V2 Pipeline、Direct Executor、Multi-Skill G1–G7、Snapshot、Pending、PlanOrigin 现状；v1 空列表分支；v1 SSE 协议；v1 写点与 Agent 注入点（VP-4）；D-7/PL-4/PL-8；WP-1 写点穷举；S-8/S-9 元数据调研；§10.4 挂接缝存在性；Probe 资格元数据。方法为直接读码取证（全部结论带 文件:行号）。

关键代码锚点（行号为当前 HEAD 132344b 实测）：
- v1 = `ChatStreamServiceImpl.java`（/ai/chat，Vue 前端），v2 = `V2ChatStreamServiceImpl.java`（/v2/ai/chat，React /pm 前端）。
- `DirectSkillExecutor.planAll` 唯一定义 :568；两调用点 v1 :499 / v2 :461；共享单例 bean（V2SkillConfig）。

## 2. VP-3 三项前置风险结论

### 2.1 ① v1 planAll(:499) 空列表分支 — **CLOSED：有兜底，无 Yield 退化**

v1 空列表落穿直执块（:500 `if (!plans.isEmpty())` 不成立）后继续执行 :536 起的正常链路：sendVisibleThinkStatus → watchdog 装配 → :602-625 `Mono.fromRunnable` 订阅 `runner.streamEvents(List.of(userMsg), ctx)`（Agent ReAct 链路）。**与 v2 :504-525 兜底同构**（差异仅 v1 多 watchdog/sendVisibleThinkStatus 步骤）。代码注释即声明该语义（:495「planAll 为空…则照常走 LLM 链路」）。契约风险「v1 空列表无 fallback 导致 Yield 退化」**不成立**，D-8 关闭。

### 2.2 ② v1 SSE 反问轮协议 — **确认：纯一次性 text 事件**

v1 两类反问轮均只发一个 text 事件后 complete+cleanup，无任何 think/done/ActivityFeed 前置：
- clarify 歧义短路轮 :484-491（`strategy.sendText(streamCtx, TextPayload.chunk(clarifyPrompt, true))`）。
- 缺参反问轮 :506-516（同款 sendText）。`sendVisibleThinkStatus` 首次出现在 :540（反问轮 return 前不可达）。

v2 差异：v2 反问轮先发 `dimension_extract` 调试事件（sendDimensionExtractEvent :473）再 sendText。**Router 在 v1 让位/反问路径不得引入 think/done 事件**（内网前端硬约束保持）。

### 2.3 ③ v1 写点相对 Guard 位置 — **排查完成，见 §3/§4**

核心结论：v1 与 v2 写点集合对称；Plan 期写点全部在 planAll 内部（Guard B 点之前），执行期写点全部在分发的 runDirectExecution(Multi) 内部。详见台账。

## 3. §10.4 挂接缝存在性审计 — **双侧缝均存在，1A-8 无缝补建不需要**

| 端点 | A 点（planAll 之前） | planAll 调用 | B 点（返回后、分发前） | 分发点 | 空列表落穿（Agent） |
|---|---|---|---|---|---|
| v2 | :442-453 clarify 短路之后、:458 直执块之前 | :461 | :462-500（决策分发块） | runDirectExecution :483 / Multi :496 | :504-525 |
| v1 | :484-491 clarify 短路之后、:496 直执块之前 | :499 | :500-534（决策分发块） | runDirectExecution :519 / Multi :529 | :602-625 |

- **缝内写点**：`dimensionStateManager.processQuestionInContext(ctx, text)`（v2 :465 / v1 :503）恰落在 B 点决策块内、分发之前——对齐契约已知裁决（WP-1 ISOLATE 或后移）。
- **Ask Plan 显式标记识别方式**：`plan.needsAsk()` = `!missingAsk.isEmpty()`（DirectSkillExecutor:369），是唯一可靠显式判定；missingAsk 当前只含一个维度键 label（:330 一次只问一个口径），歧义反问走 askMessage 字段（:332）。
- **A 点预检实现注意**：consumePending 在 planAll 最前（:573-578）**破坏性消费** Pending（命中即移除 :2106 / 未解析丢弃 :2095 / TTL 过期移除 :2073）。§10.4 A 点「有效 Pending 放行 R1」需要 **DirectSkillExecutor 新增只读 peek 访问器**（pending map 为 private，:432），否则 A 点只能间接推断。
- **B 点 selection 快照（拍板②a）**：SkillCandidateSelection 在 planAll 内 :583 生成，作用域不出方法。planAll 返回类型为 `List<DirectExecutionPlan>`，快照需载体（ThreadLocal 复用现有 RuntimeContext 模式，或返回类型扩展）——1A-2 交付项，此处仅确认可行性。

## 4. WP-1 Probe 执行链写点穷举台账

### 4.1 DirectSkillExecutor 单例 mutator（存储=进程内，双端点共享，JVM 重启即失）

| 写点 | 位置 | 触发条件 | 写什么 | 三分类 | 测试要点 |
|---|---|---|---|---|---|
| pending.put | :749/:766/:857/:974/:994/:1053/:1249/:1273/:1302（各 ask 分支）、:2115（补参部分完成续问） | planAll 规划期，缺参/歧义/人名反问 | PendingDirectExec（skill/script/mapping/schema/filledParams/missingKeys/createdAt） | **SKIP**（Probe 禁触；Ask 轮豁免不受影响） | Probe 后 pending map 指纹不变 |
| pending.remove | :2073/:2095/:2106 | consumePending 消费/丢弃/完成 | — | SKIP | 同上 |
| recordLastExec | 定义 :486/:494；调用 :885/:1061/:1311/:2112/:2163/:2839（全部 planAll 规划期） | 规划出可执行 plan 即写（Guard 前，契约已知） | lastExecStore（LastDirectExec，TTL 30min :453） | **SKIP**（Candidate 域隔离强制验证点） | Probe 后 lastExecStore 指纹不变 |
| recordResult | 定义 :504/:510 | 执行成功后由 stream 服务回填（v1 :661/:738、v2 :617/:719） | 快照 resultDigest+createdAt | **SKIP** | Probe 后 lastExecStore 指纹不变 |
| lastExecStore 读 | :475-483 | 追问轮 hint 构造 | — | — | — |

### 4.2 middleware/hook 可达性（关键简化结论）

**直接执行轮（含 Probe 复用路径）不启动 agent runner**——`scriptExecTool.executeStructured`（ScriptExecTool:731）由 stream 服务在 boundedElastic 上 Java 直调，不经 `runner.streamEvents`。middleware（MemoryLedgerMirrorMiddleware/episodic/daily file/ArtifactHandoffHook 等）经 Spring `List<MiddlewareBase>` 自动装配挂在 **HarnessA2aRunnerV2 实例**上（HarnessAgentPartsConfig:122），仅在 agent 链路可达。**⇒ Probe 若复用现有 Java 直调路径，middleware 类写点天然不可达，SKIP 无需守卫代码**。WP-4 RuntimeContext probe=true 域标记仍建议保留（防未来路径复用漂移 + 决策日志标记）。

### 4.3 ScriptExecTool / DAO 写点

| 写点 | 位置 | 触发 | 分类 | 说明 |
|---|---|---|---|---|
| DownloadContentService 写 | ScriptExecTool:142（stdout 下载块协议生成短链内容） | 脚本 stdout 含下载块 | **KEEP**（渲染产物，用户可见；Probe 照常渲染语义） | 失败/空态无下载块 |
| 脚本文件上传容器/沙箱 | buildCommand :766-806 链路 | 每次执行 | KEEP（执行基础设施，无业务状态） | — |
| 业务脚本自身写 Gauss | 脚本内部 | 每次执行 | **KEEP/不可控**（业务脚本自身行为，Probe 真实执行语义的组成部分，契约「实弹探一次」已接受） | 决策日志记录 scriptId |
| TraceSession 标记 | v1 :687-697 finally / v2 对应 | 执行终态 | KEEP | 非请求完成信号 |
| ai_chat_tool_result 池 | ToolResultRefHook（仅 v1 :430-433 挂 key） | 仅 v1 agent 链路 | 直执路径不可达 | — |

### 4.4 DimensionState（WP-2 ISOLATE）

写点：DimensionStateManager.processQuestionInContext（:188，经 stream 服务 :465/:503 写入 ctx "dimensionState"）、setPeerDimension :201（clarifiedPeer 回填）/:1258-1350（显式解析）/:1799/:1815（继承 previous）。previewState（:2083/:2086 消费侧使用）为只读预览。**Probe 轮禁调 processQuestionInContext，改用 previewState 读副本**（现状已有只读预览先例，ISOLATE 机制有现成实现可依）。

## 5. D-7 / PL-4 / PL-8 结论

| 项 | 结论 | 证据 |
|---|---|---|
| **D-7 单 Peer 投影** | **CLOSED**：DimensionState 结构性只持一个 PeerDimension 槽位（字段声明），subItemNo 等不占 peer 槽位、生命周期随 peer；写入侧任何 setPeerDimension 均整体覆盖该单槽 | DimensionState.java:41/:46/:100；写入点 DimensionStateManager :201/:1258-1350/:1799/:1815 |
| **PL-4 当轮 Extraction payload** | **可用**：DirectExecutionPlan.extraction（DimensionExtraction 类型化字段+matchedKeywords）随 plan 返回，B 点可直接读取；v2 dimension_extract 事件 payload（skill/scriptId/missingAsk/extraction/params/resolved）即现成事件证据形态（sendDimensionExtractEvent :537-558）；resolvedValues() 可复用取全量解析值 | DirectSkillExecutor:336-343、:920（extraction.metrics=matchedKeywords）、V2ChatStreamServiceImpl:537 |
| **PL-8 expandProductLineToGroups 开关** | 开关键 `harness.a2a.skill-direct-exec.product-line-group-expand.enabled`，默认 false（application.properties:292；V2SkillConfig:232-233 注入 → volatile 字段 :1704）。调用点 4 处 :828/:1033/:1268/:2109。**Router 读取注意：当前只有 setter 无 getter**，1A-1/1A-2 需补 getter 或同源 @Value 读取 | DirectSkillExecutor:1704-1708 |

## 6. S-8/S-9 与 Probe 资格元数据调研

### 6.1 params_schema 现状（能力单一真相源）

- 存储与形态：`script_registry.params_schema`，JSON 数组 `[{name, required, type}]`（parseSchema DirectSkillExecutor:3252-3266；type 实际只关心 "array" 保形 :393）。
- 消费机制齐备：白名单过滤 :1909/:1663、必填判定 :923、shapeValue 保形 :1689（array→List/单值→String）。
- **限制（需契约方知晓）**：params_schema 只有 name/required/type 三元组，**无轴语义标注**——拍板⑥「值参数+轴参数组合存在性」中「哪根参数是排序轴（person vs date）」无法从 schema 机械推导。可行解：S-9 词表条目携带 axis 参数名映射（词表→值参数→轴参数三元组），即 S-9 表结构需含 params_binding 列（与 S-8 的 params_binding 概念合并，避免两处配置）。
- order_by/limit 类参数在存量脚本中无统一命名约定（盘点为逐脚本配置）——S-9 表必须显式声明，不能猜。

### 6.2 词表/互斥校验/span 基建（S-9 落点素材）

- 词表先例：DRILL_DOWN_KEY（"drillDown"）:80 / STAT_DIMENSION_KEY（"dimension"）:83，保留键集合 :1322，信号冲突检测 :1485/:1548/:1656。
- 配置存储模板：dimension_key_config 表 + DimensionKeyConfigRepository + DimensionKeyController（前端可配运维模式）——S-9 表仿此新建。
- 互斥校验先例：skill↔tool 重叠审计 / 维度字典保存校验（V2DimensionConfig 等）可参照。
- span 屏蔽基建：entitySpans 机制位于 SkillCandidateSelector.java——「S-9 信号 span 吞并（最高的那个人整体吞为加工词）」可复用；注意 S-9 扫描需在指代词解析之前（拍板⑤顺序）。

### 6.3 Probe 资格元数据（缺口，需新建配置源）

- SkillRoutingMetadata 字段清单：skillName/shortSummary/keywords/domainTags/topicTags/creator/active/updatedAt/level1-3Keywords/scriptId/paramMapping——**无副作用、耗时、结果规模字段**（SkillRoutingMetadata.java:21-34）。
- 耗时先验可用来源：AiChatMonitor（/ai/chat 端到端指标）、TraceCkMapper（ClickHouse trace）——可作灰度期统计基线，但资格判定第一版建议走 S-8 风格**显式声明表**（scope×shape_type×副作用标记×预计耗时档），默认缺失=不可 Probe（fail-closed，对齐 CF-2 口径）。
- 结论：Probe 资格配置源需在 1A-4 新建（符合契约「配置源声明，不硬编码」）；本审计确认无现成元数据可复用，属**新增交付项**而非缺口回填。

## 7. 与契约差异清单（闭环）

| # | 契约假设/悬案 | 审计结论 | 处置 |
|---|---|---|---|
| 1 | VP-4：v1 无 middleware/hook 体系，八项 Agent 输入需 1A-8 补建 | **前提不成立**：v1 注入同一 HarnessA2aRunnerV2 单例（ChatStreamServiceImpl:109/:143），middleware runner 级共享，Agent 注入点对 v1 同等生效 | 1A-8 Scope 收窄：注入点补建删除；保留 v1 渲染差异实现（dimension_extract/ActivityFeed 事件 v1 无）+ 双端点 E2E |
| 2 | D-8：v1 planAll(:499) 空列表分支行为未知 | CLOSED：空列表落穿 :602-625 Agent ReAct 链路，有兜底 | 移除阻塞项 |
| 3 | D-7：单 Peer 投影代码级确认 | CLOSED：结构性单槽（DimensionState.java:41） | 移除悬案 |
| 4 | CR-03 PlanOrigin 显式标记 | 现状代码**零标记**（全库无 PlanOrigin/NEW_REQUEST/PENDING_CONTINUATION/LEGACY_FOLLOWUP 标识）；现状只能靠 consumePending 命中与否推断 | 1A-1/1A-2 全新实现（预期内，非偏差） |
| 5 | §10.4 A 点 Pending 预检 | consumePending 破坏性消费在最前（:574）；private map 无只读入口 | 1A-2 需新增 peek 访问器（新增实现项） |
| 6 | 拍板②a selection 快照 | selection 为 planAll 局部变量（:583），不出方法作用域 | 1A-2 需返回载体（新增实现项） |
| 7 | PL-8 开关读取 | 链路在（V2SkillConfig→volatile 字段），但无 getter | 1A-1 补 getter（微） |
| 8 | S-9 词表→形态映射 | params_schema 无轴语义，纯 schema 推导不了「值+轴组合」 | **已拍板（2026-11-26 C1）**：S-8/S-9 合并为一张全新独立配置面，params_binding（值参数+轴参数）为表列；零存量表改动（params_schema 只读、互斥校验只读、新表空+flag OFF 零生效） |
| 9 | Probe 资格元数据 | SkillRoutingMetadata 无副作用/耗时/规模字段；无现成元数据 | **已拍板（2026-11-26 C2）：不建资格表**——Probe 资格=路由判定本身，无 per-skill 白名单；副作用/耗时/规模不做事前拦截（脚本失败继续语义+PR 全态渲染已覆盖），由 E-3~E-7 预算边界统一承载；契约 §14.1 E-1/E-9 已同步撤销 |
| 10 | 状态存储进程内 | pending/lastExecStore 均为进程内 ConcurrentHashMap（:432/:465），多实例部署下双端点共享同一单例（同 JVM 内一致，跨 JVM 不一致） | 契约已知不解决项（单实例），决策日志建议加实例标识便于灰度归因 |
| 11 | CR-05「pending 写入 ⟺ ask plan 存在」 | 10 个 pending.put 全部位于缺参/歧义/人名 ask 分支，不变式现状成立 | 契约测试按台账逐点断言 |

## 8. 双端点实施挂接点清单（1A-2 交付输入）

1. **A 点（预检）**：v2 V2ChatStreamServiceImpl :457 前 / v1 ChatStreamServiceImpl :492 前（clarify 短路之后）。职责：PlanOrigin 显式标记、Pending 只读 peek（新增访问器）+ R1 放行、指代信号检测、F-0 覆盖域快筛。
2. **planAll 原样**：:461/:499 不改行为；WP-1 台账随行（ISOLATE=DimensionState、SKIP=pending/lastExec/recordResult）。
3. **B 点（主判定）**：v2 :462 前 / v1 :500 前，拿 plans + selection 快照（②a 载体）。含 Ask 整体豁免判定（任一 plan.needsAsk() 且 pending.put 合法）→ Coverage/CF 判定式 → 四分支分发。
4. **分发点**：DIRECT_FAST_PATH=原分发（:483/:496 与 :519/:529）；AGENT_FALLBACK=不进直执块落穿 Agent（:504-525/:602-625）；PROBE_THEN_AGENT=新 Probe 执行器（复用 scriptExecTool.executeStructured Java 直调，渲染 KEEP、状态 SKIP）。
5. **缝内写点处置**：processQuestionInContext（v2 :465/v1 :503）按 WP-2 后移至 DIRECT_FAST_PATH 分支内或 Probe 隔离副本。
6. **渲染契约**：Probe 渲染 v2 走 AiChatResult 事件、v1 走 think 状态行+纯 text（runDirectExecution 既有模式 :640-699 可直接复用）；v1 任何新增轮保持零 think/done 于反问类输出。

## 9. 审计后拍板记录（2026-11-26，已写入两份 V2 文档）

1. **双端点接入维持**（用户确认）：v1/v2 都挂。审计已澄清层级：共用的是 runner（Agent 层天生双端一致），但 Router 挂接点在 stream service 层分叉处，Router 核心共享、接入面 ×2 不变。
2. **C1 拍板（S-8/S-9 合并）**：合并为一张全新独立表（信号词 × shape_type × params_binding(值参数,轴参数) × supported × note），三个消费方共享；零存量表改动。
3. **C2 拍板（Probe 资格表不建）**：Probe 实弹探一次是原则，无 per-skill 资格白名单；资格=路由判定本身；契约 §14.1 E-1/E-9 撤销、1A-4 资格配置交付项删除。

## 10. 遗留观察（不阻塞 1A-1）

- v1/v2 双路径 runDirectExecution(Multi) 为复制粘贴式两份（§27 协议独立），1A-8 改动需双侧同步。
- 4 处 recordLastExec 规划期写点（:885/:1061/:1311/:2839）+ resume 路径 2 处（:2112/:2163）= 1A-7 Candidate 隔离断言的目标点全集。
- 中间件可达性结论依赖「Probe 复用 Java 直调路径」这一实现选择；若 1A-4 改走 runner 路径，4.2 结论作废须重审。
