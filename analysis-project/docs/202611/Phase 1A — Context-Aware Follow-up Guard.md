# analysis-project Phase 1A — 双端点 Context-Aware Follow-up Guard

## 完整实施任务书

> **SUPERSEDED（2026-11-24，最小状态标记）**：本任务书降级为历史实施任务书。Phase 0.1 当前唯一权威实施基线为《Phase 0.1 — Architecture & Decision Baseline V2.md》与《Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2.md》（含 Part XIV 1A-0~1A-9 实施序列与 G-01~G-30 Golden Matrix）；Phase 1A 实施以两份 V2 文档为入口。本文本原样保留，仅供溯源。

---

# 0A. 架构修订覆盖层（Revised 2026-11-24 — 最高优先级，覆盖本文全部 Guard 中心表述）

> **Phase 0.1 契约已于 2026-11-24 完成 Architecture Revision（REVISED 记录 + §16）**：主路径（`NEW_REQUEST`）现役架构为 **Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback**；旧 LLM-first 方向与主路径 CRCR Guard 判定机制（含本文原名所指的 Context-Aware Follow-up Guard 主路径职责）**Superseded**。本任务书的实施使命据此重新定义为：

**Phase 1A 实施范围（15 项，依修订契约 §11/§16）：**

1. Rule-Based Fast Path Router（契约 §16.1：三态规则分类，无 LLM，无伪概率，规则集版本化）
2. Existing Direct Execution Integration（Mode A Fast Path，零新增开销）
3. Direct Probe Lifecycle（契约 §16.2：Trigger / 至多一次 / Probe State / 隔离不变式）
4. Probe Evidence Model / Adapter（复用现有执行状态类型，DTO 依现有代码）
5. Evidence-Augmented Agent Context（契约 §16.3，复用现有 Context Assembly，禁止平行实现）
6. Agent Original Request Completion Contract（完整原始请求为任务目标）
7. Evidence Reuse（复用但不强制复用、不强制重复执行）
8. Whole-Request Yield / Fallback 划界（§2.3/§11：Yield 仅限 §7.5；Probe 路径 ≠ 部分让位）
9. Snapshot Isolation（§5.9 + Probe 非提交性扩展）
10. PlanOrigin（三值不变）
11. V1 / V2 Integration（双端点接入，SSE/Pipeline 边界独立）
12. Shadow Mode / Metrics（§12.2/§15.6 扩展，零副作用）
13. Golden Tests（§14 L 组 GC-01–GC-16 + K 组重映射 + J 组 §7.5 追问层）
14. Failure Recovery（§13 扩展：Router 异常 fail-closed → Uncertain；Probe 失败非异常）
15. Rollout / Kill Switch（§12.7 开关组 + §19 Rollout + Gate J）

**保留不变（仍然强制）：** §7.5 Option C 与 R1–R8（仅限 `LEGACY_FOLLOWUP` 轮次）——本文 Phase 2（PlanOrigin）、Phase 1（Snapshot 隔离）及相关 J 组测试继续有效且适用于 Probe 隔离扩展；§5.1–5.4 Ask 优先；G1–G7（MS-1~MS-11 全部适用，Probe 使用既有 planMulti() 完整候选集合）；双端点 §5.8 前置验证（v1 Yield 落地路径等三大风险排查对 Probe 同样成立且更关键）。

**Superseded（不再实施）：** 本文 Phase 4–6 中「Guard 核心 + 双端点 Shadow 集成」的 Guard 判定实现部分（P4.1–P4.8 的 Guard 风险判定语义），由 Router/Probe/Agent 实现（对应契约 §16）取代；P0.7 能力元数据前置验证转化为「Router 规则输入与 Agent 覆盖判定的证据来源」调研，仍必须执行。Objective Coverage 附录已标注 SUPERSEDED-BY-ABSORPTION，其不变式随 §16 实施。

**本文其余章节（Git 纪律、评审流程、报告格式、停止条件、Multi-Skill 保留、SSE 兼容性契约）原样有效。** 章节冲突时以本覆盖层 + 修订契约 §16 为准。

---

# 0. 角色与使命

你将担任高级 Java 后端架构师、AI Agent Runtime 工程师、测试工程师与独立代码评审员。

你的使命是基于最新修订的 Phase 0.1 架构决策，实施 analysis-project 的 Context-Aware Follow-up Guard Phase 1A。

这是一次面向安全的路由架构改造，不是一次通用重构项目。

目标是用同一个 Context-Aware Follow-up Guard 核心同时保护以下两个既有 Chat API 端点：

- V1：`/ai/chat`
- V2：`/v2/ai/chat`

同时必须保留：

1. 既有 V1 与 V2 Chat Service 行为。
2. 既有 Multi-Skill Direct Execution。
3. 既有 Skill 选择与排序逻辑。
4. 既有 G1–G7 资格约束。
5. 既有 Direct 执行管线。
6. 既有 ReAct fallback 管线。
7. 既有 SSE 事件协议。
8. 既有 Snapshot 与追问行为（Phase 0.1 冻结契约显式修订的部分除外）。
9. 用户已有修改、无关功能与向后兼容性。

不得将本任务书理解为重建 Chat Runtime 的许可。

实施必须增量推进、以证据为驱动、可测试、经独立评审，并按已验证的里程碑提交。

---

# 1. 权威架构与冲突裁决

## 1.1 必读架构文档

修改代码前，定位并完整阅读相关架构文档，包括：

- Phase 0 产品与架构基线。
- Phase 0.1 修订架构决策。
- Phase 0.1 验收契约。
- Phase 0.1 Option C 决策。
- R1–R8 Guard 规则定义。
- PlanOrigin 契约。
- Candidate Snapshot / Committed Snapshot 隔离。
- Whole-Request Yield 契约。
- 既有 Multi-Skill Direct Execution 实施规格。
- `docs/202611/Multi-Skill Preservation Contract.md` — Phase 1A 附录（MS-1–MS-11），**P0 优先级，与 Phase 0.1 冻结契约同级**。
- `docs/202611/Objective Coverage & Fulfillment Guard Contract.md` — Phase 0.1 附录（Amended-2 2026-11-24），已标注 **SUPERSEDED-BY-ABSORPTION**（Revised 2026-11-24）：判定机制并入契约 §16，其保护性不变式随 §16.1/§16.3 实施；G-CTX-COV-01 保留为契约 §14 K 组（语义重映射）。
- 既有 Multi-Skill 实施文档。
- 既有 Guard 实施与任务文档。
- 既有 Golden Matrix 与测试定义。
- 与本范围相关的既有项目 TODO/任务文档。

最新批准的 Phase 0.1 修订架构契约（含 REVISED 2026-11-24 架构修订与 §16）是新主路径行为（Router / Probe / Agent Fallback）的权威规格；契约 §7.5 是 `LEGACY_FOLLOWUP` 轮次行为的权威规格。

较早的 Multi-Skill Direct Execution 规格对既有 Multi-Skill 能力与执行语义保持权威，除非被有记录的 Phase 0.1 决策显式取代。

## 1.2 冲突裁决

以下架构修订为强制项：

### 既有决策（Previous decision）

Guard 保护仅限 V2：

- `/v2/ai/chat` 受保护。
- `/ai/chat` 保持 Legacy 并绕过 Guard。

### 修订决策（Revised decision）

两个端点都必须受保护：

- `/ai/chat` → Guard 保护。
- `/v2/ai/chat` → Guard 保护。

原 V1 Guard 豁免条款被取代。

但本修订不授权用 V2 处理替换 V1 处理。

V1 与 V2 保持相互独立的 API/Service 执行轨道。

### V1 隔离的新定义

V1 隔离意味着：

- V1 与 V2 保留各自独立的 Chat Service 管线。
- V1 与 V2 保留各自的 SSE 契约。
- V1 与 V2 保留各自的端点处理行为。
- 共享 Guard 实现不得引入跨端点状态泄漏。
- Guard 配置与上线必须支持端点归因。
- 共享 Multi-Skill 能力必须对两条轨道保持兼容。

V1 隔离不再意味着绕过 Guard。

## 1.3 范围纪律

禁止：

- 重建 Chat Service。
- 重建 ReAct。
- 替换 LangGraph 或既有 Agent 基础设施。
- 替换 DirectSkillExecutor。
- 重写 Skill 选择。
- 重新设计 Multi-Skill 执行。
- 重写 SSE 协议。
- 修改前端 API，除非后端契约问题使其绝对必要且单独获批。
- 为本任务引入新 Agent。
- 进行无关清理。
- 修改无关业务逻辑。
- 因为新 Guard 更简单而删除既有能力。

发现既有架构问题时，单独记录，除非它阻塞当前实施。

---

# 2. 强制端点与代码路径验证

不得只依赖文档。

检查当前仓库并验证真实代码路径。

预期端点：

| 轨道 | API | Controller | Service |
|---|---|---|---|
| V1 | `/ai/chat` | ChatController | ChatStreamServiceImpl |
| V2 | `/v2/ai/chat` | V2ChatController | V2ChatStreamServiceImpl |

准确的包路径与实现必须对照当前 HEAD 验证。

代码库可能存在误导性包命名。特别地，V1 实现可能位于名称含 `v2` 的包中。

不得从包名推断端点版本。

创建一张代码路径图，包含：

- Controller 方法。
- URL 映射。
- Service 接口。
- Service 实现。
- `planAll()` 调用点。
- Direct 执行路径。
- ReAct 执行路径。
- Snapshot 更新路径。
- Pending 追问路径。
- SSE 事件发送。
- 错误处理。
- 相关配置。
- 相关共享 bean。

验证共享 `DirectSkillExecutor` bean 以及以下方法的每一个生产调用点：

- `plan()`
- `planSingle()`
- `planAll()`
- `planMulti()`

不得假定文档中的调用图仍然准确。

---

# 3. 架构不变量 — P0

以下不变量必须在每个实施阶段全程维持。

## 3.1 双端点 Guard 保护

两个端点最终都必须由同一 Guard 核心保护：

- V1 `/ai/chat`
- V2 `/v2/ai/chat`

当端点配置启用 Enforcement 时，任何端点不得绕过 Guard。

## 3.2 共享 Guard 核心

Guard 逻辑必须实现为共享可复用组件。

两个 Chat Service 实现可以各自独立调用它。

禁止在 V1 和 V2 中复制/粘贴两套 Guard 算法。

禁止 R1–R8 出现端点各自的实现。

## 3.3 Guard 插入位置

Guard 必须保持在共享 `DirectSkillExecutor` 之外。

共享 executor 内不得包含端点感知的 Guard 路由逻辑。

概念上的首选位置：

既有 Chat Service
↓
既有 Multi-Skill 规划
↓
完整 Plan 集合
↓
共享 Context-Aware Guard
↓
Direct Allowed / Whole-Request Yield
↓
既有 Direct 或 ReAct 执行

实际插入位置必须在代码检查后确定，并在实施前记录成文。

## 3.4 Multi-Skill 保留

既有 Multi-Skill Direct Execution 是受保护能力。

Guard 必须从既有 Multi-Skill 规划过程接收完整合格 Plan 集合。

不得用 `plan()` 替换 `planAll()`。

不得在 Guard 判定前把完整 Plan 集合截断为 top-1。

不得在 Guard 内重新选择 Skill。

不得强加任意的 Skill 数量上限。

不得假定多个 Plan 天然不安全。

不得自动 Yield 复合请求。

Guard 必须以完整用户请求对完整合格 Plan 集合做整体评估。

## 3.5 Whole-Request Yield

Guard 决策必须是：

- Direct Allowed → 用既有 Direct 管线执行完整合格 Direct Plan 集合。
- Yield → 把整个原始请求交给既有 ReAct 路径。

禁止：

- 先部分 Direct 执行再 ReAct fallback。
- 执行一个 Plan 后 Yield 其余部分。
- 丢弃原始用户请求的一部分。
- 伪造合成用户请求来代表未处理片段。
- 为 Guard Yield 创建部分提交历史。

## 3.6 Snapshot 隔离

规划与 Guard 评估不得自动创建已提交执行历史。

Candidate Snapshot 与 Committed Snapshot 必须保持分离。

只有实际执行结果可以按冻结的 Phase 0.1 契约提交。

Yield 不得污染此前已提交的 Snapshot。

## 3.7 端点隔离

Guard 可以共享无状态算法组件与不可变配置。

不得在 V1 与 V2 之间共享可变的每请求状态。

请求上下文、Candidate Snapshot、PlanOrigin、Guard 决策、执行状态与 Pending 追问状态必须是请求作用域，或由既有 session/conversation 标识正确隔离。

---

# 4. 既有 Multi-Skill Direct Execution — P0 保护

本任务必须保留此前已实施的 Multi-Skill Direct Execution 能力。

原始设计支持单请求命中多个合格 Skill，且已同时作用于 V1 与 V2 两条服务轨道。

不得重做或简化该能力。

**治理注记**：本节仅为导览。约束规则以 `docs/202611/Multi-Skill Preservation Contract.md` 的 MS-1 至 MS-11 为准（P0 / 冻结兼容性要求，与 Phase 0.1 冻结契约同级）。本节与附录不一致时，以附录原文为准（MS-3：本节描述不构成重定义 G1–G7 的许可）。MS-2 实施前兼容性审计、MS-7 审计报告与 MS-8 独立审计闸门在任何代码修改前强制执行（见 Phase 0，任务 P0.6）。

## 4.1 保留 G1–G7

检查并保留既有 G1–G7 语义：

- G1：显式选择的排除或资格规则。
- G2：领域命中的排除或资格规则。
- G3：既有旁路条件。
- G4：优先级只在比较器正确的 tie-break 位置才成为决定因素。
- G5：Top-hit 链完整性；部分命中/fallback 展开结果不得被当作完整合格集合。
- G6：存量轨候选从 Multi-Skill 集合剔除，不得阻断其他合格的层级轨候选；显式点名存量 Skill 保持其既有单执行行为。
- G7：Multi-Skill 资格要求既有阈值——至少两个合格层级轨候选；不得设任意上限。

对照当前实现与原始规格验证确切语义。不得重新解释这些规则。

## 4.2 保留 Plan 排序

保留既有排序语义，包括：

- 原始用户请求中最早真实关键词出现位置（如适用）。
- 仅注入命中按既有 fallback 行为放置。
- 既有比较器 fallback 语义。

不得让 Guard 重排 Plan。

## 4.3 保留 Multi-Skill 执行语义

保留：

- 共享的问题级抽取。
- 逐 Skill 参数映射。
- 逐 Skill schema 与必填参数校验。
- 既有回填行为。
- 既有锚点抑制。
- 既有下钻行为。
- 混合 Ask/Exec 行为。
- Pending 反问行为。
- 逐 Skill Script 执行。
- Script 失败处理与续跑行为。
- Direct Script 失败的既有无 LLM fallback 行为。
- 既有 `dimension_extract` 事件行为。
- 逐 Script toolCallId 语义。
- 既有结果分段渲染与 Skill 摘要。
- 既有串行执行行为与调度。
- 既有 Snapshot「最后实际执行 Skill」语义。

不得把 Multi-Skill 执行转换成新的通用执行器。

## 4.4 既有配置

检查以下开关的真实当前值与生效配置：

`direct-exec.multi.enabled`

不得因为实现存在就假定该特性已启用。

验证配置默认值、环境覆盖、部署 profile 与运行时配置来源。

Guard 不得静默更改既有 Multi-Skill 开关。

## 4.5 Multi-Skill 基线

修改任何 Multi-Skill 相关代码之前，为两条端点轨道建立回归基线。

至少包含：

1. 两个合格 Skill。
2. 三个及以上合格 Skill。
3. 显式 Skill 选择。
4. 领域命中选择。
5. 既有旁路条件。
6. 优先级起决定作用的比较器用例。
7. 深度起决定作用的比较器用例。
8. 部分命中链。
9. Fallback 展开链。
10. 层级轨与存量轨候选混合。
11. 显式存量 Skill 选择。
12. 完全可执行与缺参数 Skill 混合。
13. 一个 Script 失败后其余 Script 继续执行。
14. Multi-Skill 追问行为。
15. Pending 反问行为。
16. Snapshot 记录最后实际执行的 Skill。
17. Multi-Skill 特性关闭。
18. 不得有任意 Skill 数量上限。

如发现缺失测试，补齐。

该基线稳定前不得开始 Guard Enforcement。

---

# 5. 阶段执行策略

实施必须遵循以下阶段。

每个阶段必须独立验证与评审。

不得跳过阶段。

Shadow 评估完成前不得实施 Enforcement。

---

# Phase 0 — 预检、架构检查与基线冻结

## 目标

在改代码前理解真实架构并冻结当前行为。

## 任务

### P0.1 仓库与分支检查

记录：

- 仓库路径。
- 当前分支。
- HEAD commit。
- 工作区状态。
- 未提交修改。
- 用户已有修改。
- 相关配置 profile。
- 测试基础设施。
- Java/Spring 版本。
- 已存在的 Guard 相关实现。

绝不覆盖或丢弃用户修改。

禁止 reset、clean、强制 checkout、强制 push。

### P0.2 架构检查

检查：

- V1 Controller 与 Service。
- V2 Controller 与 Service。
- 共享 DirectSkillExecutor。
- `planAll()` 实现。
- Multi-Skill 候选选择。
- 既有 Direct 执行管线。
- ReAct 管线。
- Snapshot 实现。
- Pending 追问实现。
- SSE 事件定义。
- Feature flags。
- 已存在的 Guard 相关类/配置。

### P0.3 创建架构地图

创建或更新：

`docs/202611/phase1a/phase1a-code-path-baseline.md`

包含：

- V1 代码路径。
- V2 代码路径。
- 共享组件。
- Multi-Skill Plan 生成。
- Guard 插入点。
- Direct 执行路径。
- ReAct 路径。
- Snapshot 流转。
- Pending 流转。
- SSE 事件契约。
- 配置流转。
- 依赖图。

### P0.4 建立基线测试

运行与两条端点轨道相关的既有测试。

补齐第 4.5 节要求的缺失测试。

在任何行为修改之前采集基线结果。

### P0.5 基线证据

记录：

- 测试命令。
- 测试数量。
- 通过/失败。
- 跳过项。
- 既有失败。
- 端点级行为。
- Multi-Skill 回归行为。
- SSE 事件样本或断言。
- 既有 feature flag 生效值。

### P0.6 Multi-Skill 兼容性审计（附录 MS-2 / MS-7 / MS-8 — 强制硬闸门）

执行 `docs/202611/Multi-Skill Preservation Contract.md` 定义的完整 MS-2 审计：

1. 定位 2026/11/13 原始 Multi-Skill 规格与全部引入 commit。
2. 完整阅读原始规格（不得只读摘录）。
3. 对照 HEAD 追踪 V1 与 V2 两条执行路径。
4. 对照实际代码逐条验证 G1–G7。
5. 验证完整合格候选集合生成、比较器语义、Plan 排序、执行语义、Snapshot/Pending 语义。
6. 运行原始 Multi-Skill 回归测试。
7. 对规格/实现漂移分类为 SPEC_IMPLEMENTATION_DRIFT / PRE_EXISTING_DEFECT / MISSING_TEST / AMBIGUOUS_CONTRACT。

产出 MS-7 审计报告至：

`docs/202611/phase1a/phase1a-multiskill-compatibility-audit.md`

（按 MS-7 定义的 A–F 六节；结论必须为 COMPATIBLE / COMPATIBLE_WITH_KNOWN_GAPS / BLOCKED 三选一。）

**MS-8 独立审计闸门通过之前，禁止任何可能影响 Multi-Skill Direct Execution 的代码修改。** 审计结论为 BLOCKED 时，Phase 1A 实施保持 BLOCKED。

### P0.7 目标覆盖判定能力元数据前置验证（附录 Objective Coverage Contract — Amended-2 强制前置）

附录《Objective Coverage & Fulfillment Guard Contract》要求 Guard 评估「既有 Direct 能力能否达成全部已识别 Objective」。该判定依赖机器可读的 Skill 操作级能力声明（指标计算/过滤/聚合/比较/排序排名/实体发现/输出语义），而非仅 Skill 名称或关键词。

验证并记录：

1. 既有 Skill 元数据体系（`params_schema`、routing metadata、skill 配置）中是否存在操作级能力声明；若不存在，确认其缺失事实。
2. 可行的能力元数据承载方案（新增配置字段 vs 派生规则），及其对既有 Skill 注册/配置流程的影响面——只调研，不实施。
3. 目标分解的确定性实现边界：附录 §2 要求「分解到评估覆盖所需的程度」，Guard 必须保持确定性（不得引入自由文本 LLM 理解）；记录拟采用的结构化信号来源。
4. G-CTX-COV-01（契约 §14 K1/K2）在当前能力元数据状态下可否判定；不可判定时确认是 `CAPABILITY_UNKNOWN` Fail-Closed 兜底。
5. 产出结论写入 Phase 0 报告：能力元数据缺口是否阻塞 Phase 4 覆盖判定实施，或须以 UNKNOWN Fail-Closed 起步、随元数据补齐逐步收敛。

**本任务只验证与设计，不修改 Skill 配置体系。**

## Gate 0

以下全部满足才能继续：

- 架构地图完成。
- 两个端点准确识别。
- Multi-Skill 行为已理解。
- MS-7 兼容性审计报告已产出且 MS-8 独立审计闸门已通过。
- P0.7 目标覆盖能力元数据前置验证结论已产出（含缺口与 Fail-Closed 起步路径判定）。
- 相关基线测试通过或既有失败已记录。
- 用户已有修改得到保护。
- 不存在无关修改。

产出 Phase 0 报告。

---

# Phase 1 — Snapshot Candidate / Committed 隔离

## 目标

在引入 Guard 路由之前，落实或完成冻结的 Phase 0.1 Snapshot 隔离契约。

Snapshot 改造必须按安全关键阶段对待。

## 任务

### P1.1 检查既有 Snapshot 语义

识别：

- Candidate Snapshot 创建点。
- Committed Snapshot 存储点。
- Snapshot 变更点。
- 规划阶段写入。
- Direct 执行写入。
- ReAct 写入。
- Pending 写入。
- 追问消费行为。
- Yield 行为。
- 失败行为。
- 最后执行 Skill 行为。

### P1.2 实施 Snapshot 隔离

只实现已批准的 Phase 0.1 契约。

规划不得提交成功执行历史。

Guard 评估不得提交 Candidate 状态。

Yield 不得污染原始 Committed Snapshot。

仅 Direct Allowed 不构成执行证据，不得提交。

提交必须按冻结契约绑定到实际成功执行。

保留既有「最后实际执行 Skill」语义。

不得把 Snapshot 替换为全新存储架构。

### P1.3 V1/V2 兼容性

Snapshot 隔离必须对以下两端点同时成立：

- `/ai/chat`
- `/v2/ai/chat`

不得因为两个 Service 使用共享 executor 就假定它们的 Snapshot 生命周期行为完全相同。

分别验证。

### P1.4 必需测试

为以下场景添加测试：

- 创建 Candidate 不提交。
- Direct 规划不提交。
- Direct Allowed 但未执行。
- Yield 不提交。
- 成功执行提交。
- 执行失败。
- Multi-Skill 部分执行。
- 混合 Ask/Exec。
- Pending 追问。
- 追问消费。
- 最后执行 Skill 语义。
- V1 Snapshot 行为。
- V2 Snapshot 行为。
- 跨端点隔离。
- 并发请求隔离（可行范围内）。

## Gate 1

要求：

- Snapshot 契约测试通过。
- 无意外已提交历史变更。
- V1 回归通过。
- V2 回归通过。
- Multi-Skill Snapshot 行为通过。
- 既有 Pending/追问测试通过。

产出：

`docs/202611/phase1a/phase1a-snapshot-isolation-report.md`

评审后独立提交本阶段。

---

# Phase 2 — PlanOrigin 契约

## 目标

实现冻结的 PlanOrigin 模型，并对两个端点正确区分规划来源。

## 任务

### P2.1 检查既有 Plan 元数据

识别可以从哪里可靠推导 Plan 来源。

不得从 Skill 名称、显示标签、包路径或不完整启发式推断来源。

### P2.2 实现 PlanOrigin

使用已批准的 Phase 0.1 取值与语义。

除非具体代码缺口需要，不得发明新枚举值。

如确需新值：

1. 记录缺口。
2. 说明既有取值为何无法表达。
3. 更新架构决策。
4. 添加测试。
5. 然后才实施。

### P2.3 保留完整 Plan 集合

完整 Multi-Skill Plan 集合中的每个 Plan 都必须可获得 PlanOrigin。

不得只把来源挂在第一个 Plan 上。

不得在 Plan 映射、复制、排序、序列化或执行过程中丢失来源。

### P2.4 端点兼容性

确保 V1 与 V2 通过共享契约获得等价的 PlanOrigin 语义。

不得创建 V1 专用与 V2 专用的 PlanOrigin 算法。

### P2.5 必需测试

测试：

- 每个已批准的 PlanOrigin。
- 混合来源的 Multi-Skill Plan 集合。
- 显式选择。
- 领域选择。
- 存量轨候选。
- Fallback 候选。
- 空 Plan 集合。
- Plan 变换/复制后的保留。
- Plan 排序保留。
- V1。
- V2。

## Gate 2

要求：

- PlanOrigin 契约与 Phase 0.1 一致。
- 每个 Plan 都有合法来源元数据。
- 无 Plan 被意外丢弃或重排。
- V1 与 V2 通过。
- Multi-Skill 回归通过。

产出：

`docs/202611/phase1a/phase1a-plan-origin-report.md`

评审后独立提交。

---

# Phase 3 — 共享 Context Assembly

## 目标

构建确定性的、共享的 Context Assembly 组件，为 Context-Aware Follow-up Guard 准备所需信息。

## 任务

### P3.1 检查上下文来源

检查 Phase 0.1 批准的全部来源，包括适用的：

- 当前请求。
- 会话历史。
- Committed Snapshot。
- Candidate Snapshot。
- Pending 追问状态。
- 完整 Plan 集合。
- PlanOrigin。
- 相关执行历史。
- 其他冻结契约输入。

只纳入已批准输入。

不得引入无关上下文来源。

### P3.2 实现共享 Context Assembly

Context Assembly 必须：

- 尽可能确定性。
- 显式表示缺失信息。
- 避免静默混合 Candidate 与 Committed 状态。
- 避免跨会话状态。
- 避免 V1/V2 各自的语义差异。
- 被两条端点轨道共享。
- 保留完整 Multi-Skill Plan 集合。
- 保留原始用户请求。
- 可独立于 Guard 算法测试。

### P3.3 上下文数据契约

按 Phase 0.1 冻结 schema 创建或更新上下文模型。

不得创建多个重叠上下文对象。

避免过度复制会话历史。

避免把可变 Service 对象传入 Guard。

优先使用不可变的请求级输入。

### P3.4 必需测试

测试：

- 无历史上下文。
- 有历史上下文。
- 含 Committed Snapshot 的上下文。
- Candidate Snapshot 与 Committed Snapshot 相互区分。
- 含 Pending 状态的上下文。
- 多 Plan。
- 混合 PlanOrigin。
- 空 Plan 集合。
- 缺失上下文字段。
- V1/V2 等价上下文构建。
- 请求隔离。
- Candidate 不泄漏进 Committed 上下文。

## Gate 3

要求：

- Context Assembly 测试通过。
- 上下文 schema 与 Phase 0.1 一致。
- V1 与 V2 共享实现。
- Multi-Skill Plan 集合保持完整。
- Snapshot 隔离得到保持。

产出：

`docs/202611/phase1a/phase1a-context-assembly-report.md`

评审后独立提交。

---

# Phase 4 — 共享 Guard 核心 + 双端点 Shadow 集成

## 目标

用冻结的 Option C 架构与 R1–R8 规则实现 Context-Aware Follow-up Guard。

先把 Guard 以 Shadow 模式集成进 V1 与 V2 两个端点。

不得激活 Enforcement。

## 任务

### P4.1 Guard 核心

实现共享 Guard 核心。

它必须：

- 接收原始请求。
- 接收共享 Context Assembly 结果。
- 接收完整 Plan 集合。
- 接收 PlanOrigin 元数据。
- 按冻结 Option C 契约评估。
- 实现 R1–R8。
- 返回类型化决策。
- 返回原因码。
- 返回有诊断价值的评估元数据。
- 在冻结契约规定的范围内保持确定性。
- 不产生执行副作用。
- 不写 Snapshot。
- 不更改 Plan 集合。

不得创建替代规划器。

不得创建第二套 Skill 选择器。

不得让 Guard 执行 Skill。

### P4.2 Option C

严格按冻结版本实现 Option C。

未经记录差异并获得明确架构决策，不得弱化、强化、重新解释或替换。

Guard 是安全路由层，不是新的意图理解 Agent。

### P4.3 R1–R8

对每条规则实现：

- 规则 ID。
- 输入条件。
- 决策行为。
- 原因码。
- 规则评估可观测性。
- 正向测试。
- 反向测试。
- 边界测试（如适用）。

确保规则之间不产生矛盾决策。

多条规则同时适用时记录优先级。

不得静默短路必需的评估元数据。

### P4.4 双 Service 集成

把共享 Guard 集成进：

- `ChatStreamServiceImpl` → V1 `/ai/chat`
- `V2ChatStreamServiceImpl` → V2 `/v2/ai/chat`

不得从包名推断 V1/V2。

每个 Service 必须：

1. 获取原始请求。
2. 按适用情况用 `planAll()` 生成既有完整合格 Plan 集合。
3. 保留既有 Plan 管线与 G1–G7。
4. 构建共享 Context Assembly。
5. 调用共享 Guard。
6. 记录决策与端点归因。
7. Shadow 模式下继续既有路由行为。

### P4.5 Shadow 语义

Shadow 模式不得改变实际路由或执行行为。

Shadow 下：

- Legacy/当前路由保持权威。
- Guard 评估请求。
- Guard 决策被记录。
- Guard 不替代 Legacy 路由决策。
- Guard 不触发 Direct 执行。
- Guard 不触发 Yield。
- Guard 不变更 Snapshot。
- Guard 不创建 Pending 状态。
- Guard 不改变 SSE 事件。
- Guard 不修改 Plan 排序。
- Guard 不执行 Script。

两个端点都必须支持 Shadow 评估。

### P4.6 共享实现与端点归因

Guard 算法共享。

指标与评估记录必须带端点归因：

- `V1`
- `V2`

在既有监控设施允许的范围内提供全局聚合。

不得为制造端点各自行为而复制 Guard 决策逻辑。

### P4.7 错误处理

Shadow 模式下 Guard 异常不得引发不可控失败。

实现与冻结 Phase 0.1 契约一致的安全行为。

记录：

- 端点。
- Guard 错误类别。
- 错误率。
- 评估状态。

不得向用户暴露敏感内部细节。

不得把失败的 Guard 评估静默计为 Direct Allowed。

### P4.8 必需测试

Guard 核心：

- R1–R8。
- Option C。
- 规则优先级。
- 边界用例。
- 非法/缺失上下文。
- 空 Plan 集合。
- 多 Plan 上下文。
- Guard 异常。
- 无副作用。

集成：

- V1 Shadow。
- V2 Shadow。
- 两端点使用同一 Guard 实现。
- Guard 决策不改变 Legacy 路由。
- Guard 决策不改变 SSE。
- Guard 决策不改变 Snapshot。
- Guard 决策不改变 Pending。
- Multi-Skill 完整 Plan 集合到达 Guard。
- 无 top-1 降级。
- 无 Skill 数量上限。
- 无端点状态泄漏。

### P4.9 目标覆盖与达成判定（附录 Objective Coverage Contract — Amended-2）

在 Guard 核心中实现附录《Objective Coverage & Fulfillment Guard Contract》的覆盖判定层：

- 请求目标分解：识别独立 Objective，区分请求的操作与输入实体；**待发现的输出实体不得误分类为缺失输入参数**（附录 §2）。
- 覆盖三态：COMPLETE / INCOMPLETE / UNKNOWN；**UNKNOWN 不得按 COMPLETE 处理**（附录 §3）。
- 能力充分性：依据 P0.7 产出的能力元数据方案评估实际操作能力；Skill 名称/关键词/Plan 命中本身不构成能力证据（附录 §4）。
- 全请求整体评估：任一 Objective 为 INCOMPLETE 或关键 UNKNOWN → 整轮 `WHOLE_REQUEST_YIELD`（附录 §5）。
- 整轮让位原子性：禁止部分 Direct、禁止静默丢弃未覆盖 Objective、禁止改写/缩减原始请求、禁止 Direct 先执行再由 ReAct 补齐（附录 §6）。
- 原因码：使用契约 §10.1 新增码（OBJECTIVE_COVERAGE_INCOMPLETE / CAPABILITY_INADEQUATE / CAPABILITY_UNKNOWN / OBJECTIVE_NOT_MAPPED / PLAN_SET_INCOMPLETE / CONTEXT_AMBIGUOUS）。
- 可观测性：记录 Objective 数量/分类/覆盖状态/能力充分性状态，低基数，带 endpoint 归因（附录 §9）；不记录原始请求与敏感标识。
- Shadow 模式：覆盖判定只记录不改路由，不得产生任何路由副作用（附录 §10）。
- 决策优先序按附录 §8：上下文完整性 → 目标覆盖 → 能力充分性 → Plan 集合完整性 → 参数就绪度。
- 不修改 Multi-Skill planner/executor 及 G1–G7（附录 §7；MS-10 冲突时默认保留 Multi-Skill）。

判定能力受 P0.7 结论约束：能力元数据缺口期间，相关 Objective 必须按 `CAPABILITY_UNKNOWN` Fail-Closed，不得以 Skill 名称命中冒充覆盖证据。

必需测试：G-CTX-COV-01 行为 A/B（契约 §14 K1/K2）、输出实体不反问（K3）、UNKNOWN Fail-Closed（K4）、部分达成禁止（K5）；K 组双端点各执行一遍。

## Gate 4

要求：

- Guard 核心测试通过。
- R1–R8 测试通过。
- Option C 测试通过。
- V1 Shadow 集成通过。
- V2 Shadow 集成通过。
- 既有 Legacy 路由行为不变。
- Multi-Skill G1–G7 回归通过。
- Snapshot 回归通过。
- SSE 回归通过。

产出：

`docs/202611/phase1a/phase1a-guard-shadow-integration-report.md`

评审后独立提交。

---

# Phase 5 — 双端点 Shadow 评估

## 目标

分别针对 V1 与 V2，将 Guard 行为与实际 Legacy 行为进行对比评估。

本阶段不得激活 Enforcement。

## 任务

### P5.1 Shadow 评估数据集

使用已批准的 Golden Matrix 与既有回归语料。

至少包含：

- 单 Skill 请求。
- Multi-Skill 请求。
- 显式 Skill 选择。
- 领域请求。
- 追问请求。
- 含 Committed Snapshot 的请求。
- 含 Candidate Snapshot 的请求。
- Pending 追问请求。
- 模糊请求。
- 不完整请求。
- 复合请求。
- 无匹配 Skill 的请求。
- 涉及 fallback 的请求。
- 涉及存量 Skill 的请求。
- 混合 PlanOrigin 的请求。
- R1–R8 边界用例。

不得只用简单请求构造无代表性的评估语料。

### P5.2 分端点结果

分别评估并报告：

- V1 `/ai/chat`。
- V2 `/v2/ai/chat`。

然后给出全局汇总。

不得以掩盖回归的方式合并端点结果。

### P5.3 必需指标

在支持的情况下采集：

- 评估请求总数。
- Guard 评估成功数。
- Guard 异常数。
- Direct Allowed 数/率。
- Yield 数/率。
- 规则原因分布。
- Legacy 路由结果。
- Guard 决策。
- Shadow 不一致数/率。
- Multi-Skill 请求数。
- Multi-Skill Plan 数量分布。
- Snapshot/追问请求数。
- 端点归因。
- 评估覆盖率。

明确定义每个指标。

不得伪造流量或统计。

无生产流量时，必须明确标注结果为离线 Golden Matrix 或回放评估。

### P5.4 不一致分析

对每个重要的不一致类别，提供：

- 请求类别。
- Legacy 行为。
- Guard 决策。
- 原因。
- 期望行为。
- 风险。
- 是否可接受的保守 Yield。
- 是否需要修规则。
- 是否需要修订架构。

不得仅因 Guard 保守就忽视不一致。

False Yield 与不安全的 Direct Allowed 必须分开评估。

### P5.5 Multi-Skill 分析

专项分析：

- Multi-Skill 请求是否被不成比例地 Yield。
- 完整 Plan 集合是否被保留。
- Guard 决策是否基于请求整体覆盖。
- G1–G7 是否保持不变。
- 是否存在 Plan 顺序变化。
- Guard 放行时 Multi-Skill Direct 执行是否仍然可用。
- 是否意外引入了 Skill 数量上限。

### P5.6 Shadow 退出标准

用冻结的 Phase 0.1 契约定义可度量的退出标准。

未经批准不得发明任意验收阈值。

如阈值缺失，报告：

- 当前证据。
- 建议阈值。
- 理由。
- 风险。

在所需阈值决策获批或冻结契约已授权该阈值之前，该闸门标记为 BLOCKED。

不得仅因测试通过就激活 Enforcement。

## Gate 5

要求：

- Shadow 数据集完成。
- V1 结果完整。
- V2 结果完整。
- 全局结果完整。
- 不一致分析完成。
- Multi-Skill 分析完成。
- Guard 异常分析完成。
- 退出标准满足。

产出：

`docs/202611/phase1a/phase1a-shadow-evaluation-report.md`

评审后独立提交。

---

# Phase 6 — Enforcement 准入与双端点 Enforcement

## 目标

只在全部前置闸门通过后启用 Guard Enforcement。

Enforcement 必须可对 V1 与 V2 独立配置。

## 任务

### P6.1 Enforcement 路由

端点处于 Enforcement 模式时：

#### Direct Allowed

用既有 Direct 执行管线执行。

保留：

- 完整 Multi-Skill Plan 集合。
- G1–G7。
- 共享抽取。
- 逐 Skill 映射。
- 必填参数校验。
- Ask/Exec 行为。
- Pending 行为。
- 既有 Script 执行。
- 失败续跑。
- 既有事件。
- Snapshot 提交语义。

#### Whole-Request Yield

整个原始请求走既有 ReAct 路径。

不执行任何部分 Direct Plan 集合。

不得把 Candidate Snapshot 提交为已执行历史。

不创建部分 Direct 结果。

### P6.2 端点级上线

配置必须支持独立控制：

- V1 启用/禁用。
- V1 Shadow/Enforcement。
- V2 启用/禁用。
- V2 Shadow/Enforcement。

可以存在全局 Guard 配置，但端点级控制必须支持。

实现最终结构前，先验证与既有配置框架的兼容性。

不得发明不兼容的配置层级。

### P6.3 安全上线

Enforcement 上线必须分阶段。

建议节奏：

1. V1 Shadow + V2 Shadow。
2. 若 Shadow 证据支持该顺序：V2 Enforcement + V1 Shadow。
3. V1 Enforcement + V2 Enforcement。
4. 每个端点独立监控。
5. 保留回滚机制。

这是建议节奏，不是同时启用两端的强制要求。

上线顺序必须由 Shadow 证据、真实流量与运维风险支撑。

无生产流量数据时，不得声称上线已被生产证据验证。

### P6.4 回滚

技术上可行时，回滚必须通过配置完成，不依赖代码回滚。

验证：

- Guard 禁用行为。
- Shadow 行为。
- V1 Enforcement 回滚。
- V2 Enforcement 回滚。
- 端点隔离。
- 无残留 Snapshot 状态。
- 无卡死 Pending 状态。
- 无 SSE 协议回归。

### P6.5 必需测试

- V1 Enforcement Direct Allowed。
- V1 Enforcement Yield。
- V2 Enforcement Direct Allowed。
- V2 Enforcement Yield。
- Whole-request Yield。
- Multi-Skill Direct Allowed。
- Multi-Skill Yield。
- 混合 Ask/Exec。
- Pending。
- Snapshot。
- 错误处理。
- 特性禁用。
- V1 Shadow 且 V2 Enforcement。
- V2 Shadow 且 V1 Enforcement。
- 双端 Shadow。
- 双端 Enforcement。
- 回滚配置。
- SSE 兼容性。

## Gate 6

Enforcement 仅在以下条件满足时被接受：

- 全部前置闸门通过。
- V1 Enforcement 回归通过。
- V2 Enforcement 回归通过。
- Multi-Skill 回归通过。
- Snapshot 隔离回归通过。
- SSE 回归通过。
- 回滚已验证。
- 独立审计完成。

任一闸门失败，不得声称 Enforcement 完成。

---

# 6. 配置要求

创建新配置项前，先检查既有配置基础设施。

配置必须支持：

- 全局 Guard 启用/禁用。
- 适用时的全局模式。
- V1 端点启用/禁用。
- V1 模式。
- V2 端点启用/禁用。
- V2 模式。
- Shadow 评估。
- Enforcement。
- 回滚。
- 指标中的端点归因。

概念配置示例：

context-aware-followup-guard:
enabled: true
endpoints:
v1:
enabled: true
mode: shadow
v2:
enabled: true
mode: shadow

仅为概念示例。

使用项目实际的配置约定、属性绑定、校验、profile、环境覆盖与既有 feature flag 架构。

要求：

- 默认配置必须安全。
- 配置缺失不得意外启用 Enforcement。
- 非法配置必须安全失败。
- 端点专属设置不得泄漏。
- Feature flag 必须可测试。
- 配置优先级必须记录成文。

---

# 7. SSE 兼容性契约

V1 与 V2 可以使用不同的 SSE 事件契约。

不得在 Guard 集成中统一、重命名或重写 SSE 事件名。

检查并冻结两个端点的既有行为。

对每个端点验证：

- 事件名。
- 事件载荷结构。
- 顺序。
- 完成事件。
- 错误事件。
- 维度抽取事件。
- 工具事件。
- Ask 事件。
- Direct 结果事件。
- ReAct 流式事件。
- Multi-Skill 结果渲染。
- 取消/断连行为。

Guard 不得发出前端不兼容事件。

Shadow 模式下 Guard 不得对 SSE 产生任何影响。

Enforcement 模式下路由仍必须经由端点既有 SSE 适配器与事件契约。

创建或更新 SSE 兼容性测试。

---

# 8. 可观测性

实现 Guard 可观测性，避免过高基数与敏感数据暴露。

## 8.1 端点归因

每次 Guard 评估必须标识：

- 端点：V1 或 V2。
- 模式：Shadow 或 Enforcement。
- 决策。
- 原因码。
- 评估的规则 ID。
- 评估成功/失败。
- Plan 数量。
- Multi-Skill 指示。
- 安全前提下的 PlanOrigin 分布。
- 关联/请求 ID。

## 8.2 指标

优先使用既有监控框架实现指标。

必需的概念指标：

- guard_requests_total
- guard_evaluations_total
- guard_errors_total
- guard_direct_allowed_total
- guard_yield_total
- guard_shadow_mismatch_total
- guard_rule_reason_total

支持端点维度。

避免：

- 用户 ID 作为指标标签。
- 原始用户查询作为指标标签。
- 会话 ID 作为指标标签。
- 高基数标签。
- 敏感 Snapshot 内容。

## 8.3 日志

日志应提供足够的调试上下文，但不得暴露：

- 敏感会话原文。
- 个人数据。
- 完整 Snapshot 载荷。
- 凭证。
- Token。

使用关联 ID 与结构化原因码。

---

# 9. 强制回归矩阵

所有相关测试组必须分别运行并分别报告。

## A. 端点测试

- V1 `/ai/chat` Shadow。
- V1 `/ai/chat` Enforcement。
- V2 `/v2/ai/chat` Shadow。
- V2 `/v2/ai/chat` Enforcement。

## B. Guard 测试

- R1。
- R2。
- R3。
- R4。
- R5。
- R6。
- R7。
- R8。
- Option C。
- 规则优先级。
- 非法上下文。
- Guard 失败。

## C. Multi-Skill 测试

- 两个合格 Skill。
- 三个及以上 Skill。
- 四个及以上 Skill。
- 无任意上限。
- 显式选择。
- 领域命中。
- 旁路。
- 优先级决定。
- 深度决定。
- 部分命中链。
- Fallback 展开。
- 存量轨剔除。
- 显式存量选择。
- 混合 Ask/Exec。
- 失败续跑。
- Multi-Skill 追问。
- Pending。
- Snapshot 最后执行 Skill。
- 特性禁用。

## D. Snapshot 测试

- 仅 Candidate。
- 仅 Committed。
- Candidate/Committed 分离。
- Direct 规划。
- Direct Allowed 未执行。
- Yield。
- 成功执行。
- 失败。
- Multi-Skill 部分执行。
- Pending。
- 追问消费。
- 最后执行 Skill。
- V1。
- V2。
- 跨端点隔离。

## E. 上下文测试

- 空上下文。
- 会话历史。
- Committed Snapshot。
- Candidate Snapshot。
- Pending。
- 多 Plan。
- 混合 PlanOrigin。
- 缺失数据。
- 请求隔离。

## F. SSE 测试

- V1 事件契约。
- V2 事件契约。
- Shadow 无变化。
- Direct Allowed。
- Yield。
- Multi-Skill 渲染。
- Ask。
- Pending。
- 错误。
- 完成。

## G. 上线测试

- Guard 禁用。
- V1 Shadow。
- V2 Shadow。
- V1 Enforcement。
- V2 Enforcement。
- 混合端点模式。
- 回滚。

---

# 10. 独立代码评审

每个实施阶段完成后，执行一次独立评审。

评审不得只是重读实现然后宣称正确。

对照以下基准评审 diff：

1. Phase 0.1 冻结契约。
2. 双端点修订。
3. `docs/202611/Multi-Skill Preservation Contract.md`（附录 MS-1–MS-11），包括每个触碰共享组件的阶段后的 MS-9 回归闸门，以及下述 MS-8 审计核查清单。
4. `docs/202611/Objective Coverage & Fulfillment Guard Contract.md`（Phase 0.1 附录 Amended-2），覆盖判定层按附录 §1–§13 评审。
5. G1–G7。
6. Snapshot 隔离。
7. PlanOrigin。
8. R1–R8。
9. Whole-Request Yield。
10. SSE 兼容性。
11. 配置与回滚。
12. 测试覆盖。
13. 范围纪律。

## 评审问题

- V1 是否真的调用了 Guard？
- V2 是否真的调用了 Guard？
- 两端是否使用同一 Guard 核心？
- Guard 是否意外进入了 DirectSkillExecutor？
- 是否有任何 `planAll()` 被替换为 `plan()`？
- 完整 Plan 集合是否传给了 Guard？
- Multi-Skill 资格是否被更改？
- Plan 排序是否被更改？
- 是否被加入了 Skill 数量上限？
- 存量轨候选是否被正确处理？
- Guard 是否可能触发部分 Direct 执行？
- Yield 是否可能提交 Candidate Snapshot？
- 规划是否创建执行历史？
- Snapshot 是否记录最后实际执行的 Skill？
- Pending 行为是否未变？
- V1/V2 SSE 协议是否保留？
- 端点专属配置是否隔离？
- Guard 异常是否可能被误当作 Direct Allowed？
- Shadow 评估是否无副作用？
- 系统能否安全回滚？
- 测试是否证明行为而非只有 Mock？

附加目标覆盖核查（来自 Objective Coverage & Fulfillment Guard Contract）：

- UNKNOWN 覆盖是否被严格按不覆盖处理（绝不等同 COMPLETE）？
- 待发现的输出实体是否可能被误分类为缺失输入参数（G-CTX-COV-01 K3）？
- 是否存在部分 Direct + ReAct 补齐的路径（附录 §6 禁止项）？
- 覆盖判定是否以 Skill 名称/关键词命中冒充能力证据（附录 §4）？
- 能力元数据缺口期间是否按 `CAPABILITY_UNKNOWN` Fail-Closed（P0.7 约束）？
- 覆盖原因码是否使用 §10.1 枚举且低基数、带 endpoint 归因？

附加 MS-8 闸门核查（来自 Multi-Skill Preservation Contract）：

- 原始规格是否被完整检查？
- G1–G7 是否被改写为新语义？
- 候选完整性是否已验证、无 selector 截断隐藏合格候选？
- V1 上的 Multi-Skill 是否被保留并独立验证？
- V2 上的 Multi-Skill 是否被保留并独立验证？
- 执行语义与 Snapshot 语义是否记录成文？
- 基线测试是否提供了证据？
- Phase 1A 集成风险是否被显式评估（MS-7 E 节）？
- 是否有阶段跳过了对照实施前基线的 MS-9 回归重跑？

发现违例时：

1. 记录。
2. 修复。
3. 添加回归测试。
4. 重跑受影响测试套件。
5. 重新评审。

---

# 11. Git 与提交策略

## 11.1 保护用户修改

每个实施阶段开始前：

- 检查工作区。
- 识别已修改文件。
- 识别未跟踪文件。
- 识别非本任务产生的修改。

绝不覆盖无关修改。

禁止使用：

- `git reset --hard`
- `git clean -fd`
- 强制 checkout 丢弃修改。
- 强制 push。

## 11.2 独立提交

每个成功验证的阶段应独立提交。

建议提交序列：

1. `docs(phase1a): establish dual-endpoint baseline`
2. `fix(snapshot): isolate candidate and committed state`
3. `feat(guard): add plan origin contract`
4. `feat(guard): add shared context assembly`
5. `feat(guard): integrate dual endpoint shadow mode`
6. `test(guard): add dual endpoint shadow evaluation`
7. `feat(guard): enable configurable dual endpoint enforcement`

提交信息可按仓库既有约定调整。

必需测试失败的阶段不得创建提交。

不得合并无关修改。

## 11.3 Push

每个阶段完成后：

1. 运行其必需测试。
2. 执行独立评审。
3. 确认 diff 范围。
4. 确认工作区。
5. 提交。
6. Push 当前任务分支。
7. 验证远端 commit。

Push 失败时，报告确切原因。

禁止强制 push。

---

# 12. 文档交付物

在以下目录创建或更新文档：

`docs/202611/phase1a/`

必需文档：

1. `phase1a-code-path-baseline.md`
2. `phase1a-snapshot-isolation-report.md`
3. `phase1a-plan-origin-report.md`
4. `phase1a-context-assembly-report.md`
5. `phase1a-guard-shadow-integration-report.md`
6. `phase1a-shadow-evaluation-report.md`
7. `phase1a-enforcement-report.md`
8. `phase1a-independent-review.md`
9. `phase1a-final-implementation-report.md`

每份报告必须包含：

- 范围。
- 架构决策。
- 变更文件。
- 实施细节。
- 已执行测试。
- 确切命令。
- 结果。
- 测试数量。
- 失败项。
- 已知限制。
- 独立评审发现。
- Commit hash。
- Push 状态。

不得在没有实际执行证据的情况下声称测试通过。

不得在没有实际生产流量数据的情况下声称完成生产流量评估。

---

# 13. 停止条件

出现以下任一情况时，立即停止相关实施阶段并报告 BLOCKED：

- 当前 Phase 0.1 契约与目标行为冲突，且无法由已批准修订解决。
- 当前架构无法安全隔离 V1/V2 Guard 状态。
- Multi-Skill 行为无法在不获批准的重新设计前提下保留。
- Snapshot 行为存在歧义且实施存在历史损坏风险。
- SSE 兼容性无法维持。
- 必需测试无法执行。
- 既有测试暴露无法解释的回归。
- 缺少必需的阈值或上线决策。
- 某项修改需要把范围扩展到无关基础设施。
- 某阶段未通过其验收闸门。

不得静默做架构决策。

不得为获得通过结果而弱化测试。

不得把 BLOCKED 项标记为已完成。

---

# 14. 最终验收标准

以下全部适用条件满足，Phase 1A 才算完成。

## 架构

- [ ] `/ai/chat` 与 `/v2/ai/chat` 均受保护。
- [ ] 使用共享 Guard 核心。
- [ ] V1 与 V2 处理链保持独立。
- [ ] Guard 未嵌入 DirectSkillExecutor。
- [ ] 完整 Plan 集合到达 Guard。
- [ ] Option C 已实现。
- [ ] R1–R8 已实现。
- [ ] PlanOrigin 已实现。
- [ ] Context Assembly 已实现。
- [ ] Whole-Request Yield 已强制执行。

## Multi-Skill

- [ ] G1–G7 保留。
- [ ] `planAll()` 保留。
- [ ] 完整 Plan 集合保留。
- [ ] 排序保留。
- [ ] 无任意数量上限。
- [ ] Multi-Skill Direct 执行保留。
- [ ] 既有 Ask/Exec 混合行为保留。
- [ ] Pending 保留。
- [ ] Script 失败行为保留。
- [ ] Snapshot 最后执行 Skill 行为保留。

## Snapshot

- [ ] Candidate/Committed 隔离。
- [ ] 规划不提交。
- [ ] Guard 评估不提交。
- [ ] Yield 不提交。
- [ ] 执行按冻结契约提交。
- [ ] 追问行为保留。
- [ ] V1 已验证。
- [ ] V2 已验证。

## 端点

- [ ] V1 Shadow 已验证。
- [ ] V2 Shadow 已验证。
- [ ] V1 Enforcement 已验证。
- [ ] V2 Enforcement 已验证。
- [ ] 端点配置隔离。
- [ ] 端点指标可归因。
- [ ] 无跨端点状态泄漏。

## 兼容性

- [ ] V1 SSE 保留。
- [ ] V2 SSE 保留。
- [ ] 前端兼容性保留。
- [ ] 既有 Legacy 路由行为已验证。
- [ ] 既有 Direct 行为已验证。
- [ ] 既有 ReAct 行为已验证。

## 质量

- [ ] 全部必需测试通过。
- [ ] Shadow 评估完成。
- [ ] 不一致已分析。
- [ ] Multi-Skill 回归已分析。
- [ ] 独立代码评审完成。
- [ ] 无无法解释的回归。
- [ ] 回滚已验证。
- [ ] 文档完成。
- [ ] 提交完成。
- [ ] 远端 push 已验证。

---

# 15. 执行报告格式

每个阶段完成后，按以下结构报告：

## Phase 1A 阶段报告

### A. 阶段
阶段名称与目标。

### B. 状态

- PASS
- PASS_WITH_KNOWN_LIMITATIONS
- BLOCKED
- FAILED

### C. 架构变更
变更内容与原因。

### D. 变更文件
列出每个变更文件。

### E. 测试证据

| 测试套件 | 命令 | 通过 | 失败 | 跳过 | 状态 |
|---|---|---:|---:|---:|---|

### F. 独立评审

| 评审项 | 结果 | 证据 |
|---|---|---|

### G. 回归分析

- V1。
- V2。
- Multi-Skill。
- Snapshot。
- SSE。
- ReAct。
- 配置。

### H. Git

- 分支。
- Commit。
- Push 状态。
- 工作区。

### I. 已知限制
显式列出剩余限制。

### J. 下一阶段
指出下一阶段及其前置条件。

---

# 16. 最终使命声明

Phase 1A 的目标不只是加一个 Guard。

目标是为 analysis-project 的两个 Chat 端点增加一个可靠的 Context-Aware Follow-up Guard 作为共享路由安全层，且不牺牲既有能力。

最终架构必须保留：

既有 V1 Chat Service
+
既有 V2 Chat Service
+
既有 Multi-Skill 规划
+
G1–G7
+
完整 Plan 集合
+
Snapshot 隔离
+
PlanOrigin
+
共享 Context Assembly
+
共享 Guard 核心
+
端点隔离配置
+
Whole-Request Yield
+
既有 Direct 执行
+
既有 ReAct 执行
+
既有 SSE 兼容性
+
基于证据的 Shadow 评估
+
安全 Enforcement 上线

不要为最少代码量优化。

要为正确性、保留性、可观测性、可测试性、安全上线与长期可维护性优化。

逐阶段推进。

绝不跳过闸门。

绝不在没有证据的情况下宣称完成。
