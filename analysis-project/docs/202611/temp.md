# analysis-project Phase 0.1 — Canonical Architecture Baseline V2
## 两份核心架构文档从零重建 · 专用 你 实施 Prompt

---

## 0. 任务定位

你现在需要承担以下角色：

- Senior AI Agent Architecture Engineer
- Data Analysis Agent Runtime Architect
- Rule-Based Request Routing Designer
- Existing System Architecture Auditor
- Independent Documentation Reviewer

本任务不是修改现有文档的几段描述，也不是对原有 Phase 0.1 文档进行增量 Patch。

**本次任务要求从零重新撰写 Phase 0.1 的两份核心架构文档，建立一套完整、统一、可实施、可验证的 Canonical Architecture Baseline。**

必须基于当前真实代码、原始架构方案、历史决策、独立评审意见和已经冻结的 Phase 0.1 决策完成重建。

禁止凭记忆推测项目实现。

禁止遗漏已经冻结的架构契约。

禁止将已确定的架构决策重新变成未决问题。

禁止以新增补充章节的方式掩盖文档主体之间的架构冲突。

---

# 1. 本次 Phase 0.1 最终架构方向

Phase 0.1 的核心架构必须统一调整为：

**Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback**

本次重建的所有架构说明、流程图、决策规则、契约、Golden Matrix 和 Phase 1A 实施规划，必须围绕这一架构展开。

不再把原有的：

`LLM Request Decomposition + Direct Feasibility Guard`

作为本阶段的当前目标架构。

原有设计只作为历史演进材料保留，不能与新架构混用，也不能在新文档中继续作为有效主流程。

---

# 2. 产品目标

analysis-project 需要同时满足两个目标：

## 2.1 Fast Path

对结构清晰、目标单一、现有 Direct Plan 可以完整执行的请求：

- 不调用 LLM 做请求分类
- 不进行额外 Probe
- 不增加不必要的 Agent Planning
- 直接沿用现有 Direct Skill Execution
- 保持低延迟、低 Token、低成本

产品目标：

**至少 80% 的简单数据分析请求能够进入 Fast Path。**

80% 是待通过 Shadow Mode 和实际数据验证的产品目标，不是未经测量的既定事实。

## 2.2 Complex Request Completion

对于存在复杂请求形态、Direct Plan 覆盖不完整、需要多个执行实例、复杂维度关系或多个分析目标的请求：

- 不直接将不完整的 Direct Result 当作最终答案
- 允许先运行低成本 Direct Probe
- 将 Probe Result 转换为结构化 Evidence
- 携带原始完整用户请求进入 Agent
- Agent 根据 Evidence 继续规划、补充工具调用和分析
- 最终完成整个 Request，而不是只完成其中一部分

---

# 3. 必须先完成的 Repository Preflight

开始编写文档之前，必须完成实际项目审查。

## 3.1 Repository 状态

检查：

- 当前 Repository
- 当前 Branch
- HEAD Commit
- Working Tree 状态
- Remote 状态
- 现有 Phase 0.1 文档位置
- 文档索引
- 相关 Architecture、Planning、Review 文档

禁止未经检查就切换分支、覆盖文件或提交代码。

## 3.2 原始文档完整阅读

完整阅读当前 Phase 0.1 相关原始文档。

包括但不限于：

- Phase 0 原始方案
- Phase 0.1 当前架构文档
- Phase 0.1 Option C 决策
- R1–R8 需求及约束
- PlanOrigin Contract
- Snapshot Side-Effect Contract
- Whole-Request Yield Contract
- Multi-Skill Direct Execution 原始设计
- 2026/11/13 Multi-Skill Direct Execution 规范
- G1–G7 契约
- Golden Matrix
- Independent Review
- Shadow Mode 相关设计
- V1 / V2 一致性审计
- Phase 1A 原有实施规划

不能只阅读文档摘要、目录或搜索片段。

## 3.3 当前代码审计

根据当前实际代码确认 Phase 0.1 相关实现边界。

重点检查：

- V1 Chat Pipeline
- V2 Chat Pipeline
- DirectSkillExecutor
- Multi-Skill Planning
- Direct Skill Plan 数据结构
- Skill Parameter Extraction
- Skill Parameter Mapping
- Dimension Extraction
- Built-in Dimension Configuration
- Dynamic Dimension Configuration
- Metric / Tool Routing Catalog
- Snapshot
- Pending
- recordResult
- PlanOrigin
- Agent Fallback 现有机制
- SSE Events
- Execution History
- Shadow Mode（如果已有）

重点核实：

V1 `/ai/chat` 当前实际链路。

V2 `/v2/ai/chat` 当前实际链路。

Router 应该在哪一层集成。

DirectSkillExecutor 是否应该保持不变。

现有 Multi-Skill Direct Execution 能否完整保留。

Probe 是否可以复用现有 Direct Execution 能力而不污染正式执行状态。

所有结论必须有真实代码或原始文档依据。

---

# 4. Architecture Source of Truth 建立

在写新文档之前，先建立内部 Decision Traceability Matrix。

至少包含：

| Decision | 原始来源 | 当前状态 | V2 文档落点 |
|---|---|---|---|
| Option C | 原始决策文档 | Frozen | Architecture |
| R1–R8 | 原始需求 | Frozen | Architecture + Contract |
| PlanOrigin | 原始契约 | Frozen | Contract |
| Snapshot Isolation | 原始决策 | Frozen | Contract |
| Whole-Request Yield | 原始决策 | Frozen | Architecture + Contract |
| Multi-Skill G1–G7 | 原始规范 | Frozen | Architecture + Contract |
| V1/V2 Parity | 原始审计 | Frozen | Architecture + Contract |
| Shadow Mode | 原始方案 | Frozen/需核实 | Architecture + Contract |
| Rule-Based Router | 本次新架构 | New Baseline | 两份文档 |
| Request Shape Analysis | 本次新架构 | New Baseline | 两份文档 |
| Direct Probe | 本次新架构 | New Baseline | 两份文档 |
| Evidence Contract | 本次新架构 | New Baseline | Contract |
| Agent Fallback | 本次新架构 | New Baseline | 两份文档 |

如果发现原始来源之间存在冲突：

1. 不得自行忽略。
2. 识别冲突的来源。
3. 依据已冻结决策和用户明确修正确定优先级。
4. 记录解决结果。
5. 对真正无法确定的事项，列为明确的 Open Decision。

不得擅自重新开放已拍板事项。

---

# 5. Router 的核心设计：Request Shape Analysis

这是本次架构重建新增的核心内容。

Router 不应该被设计为一个简单的：

- 关键词分类器
- conjunction 检测器
- `和` 判断器
- `最高` 判断器
- Skill 数量判断器
- Dimension 数量判断器

而应该是一个低成本、确定性、可解释的 Request Shape Analysis Engine。

---

## 5.1 Deterministic Analysis Principle

请求形态分析必须优先利用系统已经具备的确定性信息。

禁止为了判断请求是否简单而引入一个 LLM 分类调用。

Router 的输入应尽可能来源于：

1. 用户原始请求
2. 当前 Direct Plan
3. 已存在的规则提取结果
4. Built-in Dimension Configuration
5. Dynamic Dimension Configuration
6. Metric / Tool Routing Catalog
7. Skill Capability / Parameter Mapping
8. 已有 Dimension Extraction
9. 现有 Direct Execution Shape
10. 现有业务词表和别名解析结果

Router 不能自行维护一份与业务配置长期脱节的硬编码维度和指标目录。

---

# 6. Request Shape 五个分析视角

Router 至少必须具备以下五个概念性分析视角。

这五个视角是架构职责，不要求机械地拆成五个独立 Java 类。

## 6.1 Metric Shape

识别请求中的指标集合。

可能来源：

- Skill Routing Keywords
- Tool Routing Metadata
- topicTags
- metricTags
- Metric Catalog
- 已有 Metrics Extraction

分析内容：

- 请求涉及哪些指标
- 指标是否存在多个不同分析目标
- 指标是否存在语义重叠
- 当前 Direct Plan 覆盖了哪些指标
- 是否存在未覆盖指标
- 是否需要不同的 Skill 或不同参数组合

注意：

指标词命中不等于独立 Objective。

多个指标也不必然需要 Agent。

如果现有 Multi-Skill Direct Plan 能完整覆盖多个指标，且执行契约允许，可以保留 Direct Execution。

反之，如果用户请求多个指标，但 Direct Plan 仅覆盖部分指标，则不得把 Direct Result 视为请求完成。

## 6.2 Dimension Shape

识别请求中的维度集合。

维度来源必须区分：

### Built-in Dimensions

利用已有内置维度配置，包括：

- dimension_key_config
- Built-in Keys
- Alias
- Standard Value
- Enabled Status

例如系统已有配置识别：

- 部门
- 应用
- 产品线
- 统计组
- 人员
- 需求项
- 版本

### Dynamic Dimensions

利用现有动态维度配置、extraDimensions、业务词表和 Alias。

Router 不应该假设所有维度都是固定内置维度。

对于已配置的动态维度，应该能够利用现有确定性解析能力识别其存在。

对于无法识别的维度：

- 不得擅自认定为不存在
- 不得通过硬编码词表强制否定
- 应标记为 Unknown / Uncertain Dimension Signal
- 进入 Probe / Agent Fallback 评估

## 6.3 Dimension Relationship Shape

这是本次新增的重要判定维度。

不能只统计 Dimension Count。

必须识别维度之间的关系，包括：

- 单维度聚合
- 多维度并列
- 层级下钻
- 跨层级组合
- 同级维度组合
- 嵌套分组
- 维度与排名关系
- 维度与多个分析目标的组合

现有业务层级参考：

```text
Department
    │
    ▼
App / Product Line / Statistical Group
    │
    ▼
Person
```

该结构是业务复杂度参考，不是绝对的硬编码执行规则。

Router 必须能够识别：

### A. Single Dimension

例如：

```text
各部门缺陷密度
```

一个统计目标，一个维度。

可以是 Fast Path。

### B. Cross-Level Dimensions

例如：

```text
各部门和人员的缺陷密度
```

可能涉及部门层级与人员层级的交叉。

应检查 Direct Plan 能否表达完整请求。

### C. Multiple Peer Dimensions

例如：

```text
各应用和各产品线的缺陷密度
```

应用、产品线、统计组属于业务 Peer Dimension 范畴。

同时出现多个 Peer Dimension 是复杂度信号。

如果当前 Direct Plan 只支持一个 Peer Dimension 参数实例，无法完整表达请求，则应进入 Probe → Agent。

### D. Hierarchical Drill-Down

例如：

```text
各部门下各应用的缺陷密度
```

```text
各部门下各产品线的缺陷密度
```

```text
各部门、各统计组、各人员的缺陷密度
```

```text
各部门 → 各应用 → 各人员的缺陷密度
```

必须识别用户是否表达了层级、父子、分组内排名或逐级下钻意图。

### E. Multiple Drill-Down Dimensions

例如：

```text
各部门、各应用、各产品线、各统计组的缺陷密度
```

即使这些维度全部能够被规则识别，也不意味着现有 Direct Plan 一定可以完整表达。

必须检查实际 Plan Shape。

如果当前 Direct Plan 无法表达完整分组结构，进入 Probe → Agent。

---

## 6.4 Objective Shape

识别请求的分析目标，而不仅是 Skill 数量。

需要考虑：

- 单一目标
- 多个独立目标
- 比较目标
- 排名目标
- 极值目标
- 目标之间的依赖
- 先聚合再排名
- 分组后再排名
- 多次查询后合并分析
- 同一 Skill 多次调用但参数不同
- 多 Skill 调用结果之间的整合

例如：

```text
各部门的缺陷密度
```

可能是一个 Objective。

```text
各部门缺陷密度和各产品线工作量
```

可能是两个 Objective。

```text
各部门缺陷密度，并找出缺陷密度最高的人员
```

可能需要两个 Objective。

```text
各部门缺陷密度最高的部门
```

可能仍然是一个 Skill、一个 Objective、一次调用就能完成。

不得仅依据 `和`、`最高`、`对比` 等词强制判断。

## 6.5 Direct Plan Coverage Shape

必须将当前 Direct Plan 的实际能力作为最重要的执行可行性证据之一。

分析：

- Plan 中有哪些 Skills
- 有哪些 Invocation
- 每个 Invocation 的参数
- 每个 Invocation 覆盖哪些 Objectives
- 是否存在重复调用要求
- 是否需要同一 Skill 不同参数执行多次
- 是否需要多个不同 Skill
- 是否存在未覆盖 Objective
- 是否存在参数冲突
- 是否存在维度组合无法表达
- 是否存在下钻关系无法表达
- 是否存在执行依赖
- 是否存在结果整合要求
- 是否存在当前 Direct Runtime 不支持的执行形态

输出概念：

```text
Request Shape
    │
    ├── Objectives
    ├── Metrics
    ├── Dimensions
    ├── Dimension Relationships
    ├── Invocation Requirements
    └── Integration Requirements

Direct Plan
    │
    ├── Actual Skills
    ├── Actual Invocations
    ├── Actual Parameters
    ├── Objective Coverage
    └── Execution Shape

Coverage Evaluation
    │
    ├── COMPLETE
    ├── PARTIAL
    ├── UNCERTAIN
    └── UNSUPPORTED
```

以上仅是逻辑契约。具体数据结构必须依据当前项目实现确定。

---

# 7. Router Decision Policy

Router 必须采用确定性规则、优先级和可解释 Reason Codes。

不要把它实现为一个无法解释的 Confidence Score 黑盒。

Confidence 可以作为辅助指标，但必须有具体依据。

## 7.1 DIRECT_FAST_PATH

满足以下条件时，优先 Fast Path：

- 请求形态明确
- Objective 结构清晰
- 指标与维度提取稳定
- 当前 Direct Plan 可以完整覆盖
- 执行实例数量与请求一致
- 参数配置完整
- 没有未知的执行依赖
- 没有无法表达的维度关系
- 没有未覆盖 Objective
- 没有需要跨执行结果整合的复杂任务

例如：

```text
11月版本各部门的缺陷密度
```

如果当前 Direct Plan 可以完整覆盖，则进入 Fast Path。

## 7.2 PROBE_THEN_AGENT

以下情况应优先进入 Probe → Agent：

- Request Shape 不确定
- 多个 Objective，当前 Direct Plan 可能不完整
- 多指标但 Direct Plan Coverage 不完整
- 多个 Dimension 同时出现且 Direct Plan 无法完整表达
- Multiple Peer Dimensions
- Cross-Level Dimensions
- Hierarchical Drill-Down
- Multi-Level Grouping
- Repeated Invocation Required
- Same Skill Multiple Parameter Sets
- Partial Direct Coverage
- Invocation Plan Mismatch
- Execution Dependency Unsupported
- Result Integration Required
- Dynamic Dimension Semantics Uncertain
- 请求存在明显复杂性但规则无法确定其完整执行形态

注意：

这些条件是复杂度信号和覆盖检查，不应机械地把所有多维度请求判定为 Agent。

最终判定必须考虑当前 Direct Plan 的实际完整覆盖能力。

## 7.3 Confidence Threshold

可参考：

```text
High Confidence + Complete Direct Coverage
    → DIRECT_FAST_PATH

Low Confidence / Complex Request Shape
    → PROBE_THEN_AGENT
```

建议初始阈值约为 0.8，但：

- 不能假设该阈值已经经过实验验证
- 文档应明确这是初始设计值
- 必须定义 Confidence 的计算依据
- 必须支持 Shadow Mode 调整
- 不允许以 Confidence 取代硬性完整性约束

即使 Confidence 很高，只要 Direct Coverage 存在确定性缺口，也不能进入 Fast Path。

Hard Coverage Constraints 优先于 Confidence。

---

# 8. 必须纳入文档的典型真实问题

将以下真实问题作为架构设计依据与 Golden Matrix 案例。

## Case 1：多个 Objective，Direct 只覆盖部分

用户：

```text
11月版本国库组的缺陷密度和那个人的缺陷密度最高
```

现有 Direct Execution 可能只执行：

```json
{
  "dimension": ["人员"],
  "groupName": ["国库组"],
  "versionPlan": ["2026年11月份版本"]
}
```

最终结果可能是人员维度表。

但用户原始请求可能包含：

1. 国库组整体缺陷密度
2. 该组内缺陷密度最高的人员

当前 Direct Plan 只产生一个 Invocation。

Skill 成功执行不代表整个 Request 完成。

Router 必须识别 Objective Coverage 缺口。

预期：

```text
Rule-Based Router
    → Request Shape Uncertain / Multiple Objectives
    → Direct Probe
    → Evidence
    → Agent Fallback
    → Full Request Completion
```

## Case 2：相同 Skill 多次调用，不同参数

用户：

```text
11月版本国库组的缺陷密度和那个人的缺陷密度最高
```

需要的执行形态可能是：

```text
Invocation 1
    group-level defect density
    dimension = group

Invocation 2
    person-level defect density ranking
    dimension = person
    group = treasury group
```

现有 Direct Plan 可能只有：

```text
Invocation 1
    dimension = person
    group = treasury group
```

Skill 本身支持相关查询。

Runtime 也支持重复调用。

Script 也支持查询、聚合、排序。

问题在于当前 Direct Plan 只表达了一次调用。

**不得把 Skill Capability、Runtime Capability 与 Direct Plan Coverage 混为一谈。**

预期：Coverage Mismatch → Probe → Agent。

## Case 3：单目标、多维度

用户：

```text
11月版本各部门的缺陷密度
```

可以是：

```text
Objective = defect density

Dimensions = department
```

如果 Direct Plan 完整覆盖：

```text
DIRECT_FAST_PATH
```

## Case 4：多个 Peer Dimension

用户：

```text
11月版本各应用和各产品线的缺陷密度
```

Request Shape：

```text
Metric:
    defect_density

Dimensions:
    app
    product_line

Dimension Relationship:
    multiple peer dimensions

Direct Plan:
    Verify actual parameter/invocation coverage
```

如果 Direct Plan 仅支持单 Peer Dimension，或无法分别表达两组聚合，则：

```text
Probe → Agent
```

不得强行将应用与产品线合并为一个维度。

## Case 5：层级下钻

用户：

```text
11月版本各部门、各应用、各人员的缺陷密度
```

Request Shape：

```text
Department
    ↓
Application
    ↓
Person

Metric:
    defect_density
```

Router 应识别多层维度结构。

如果当前 Direct Plan 无法表达完整的层级分组或嵌套统计：

```text
Probe → Agent
```

## Case 6：多指标，Direct 完整覆盖

用户：

```text
各部门的缺陷密度和工作量
```

如果 Direct Plan：

- 完整覆盖两个指标
- 参数正确
- 执行结构支持
- 结果完整

则允许保留 Direct。

不能仅因为有多个指标就强制 Agent。

## Case 7：多指标，Direct 部分覆盖

用户：

```text
各部门缺陷密度、工作量、缺陷数，并找出人员排名
```

如果 Direct Plan 只覆盖缺陷密度：

```text
Coverage:
    defect_density → covered
    workload → uncovered
    defect_count → uncovered
    person_ranking → uncovered
```

则 Direct Result 只能作为 Probe Evidence。

必须进入 Agent Fallback。

## Case 8：单 Skill 多目标，但一次调用完整

用户：

```text
统计11月版本缺陷密度最高的部门
```

如果现有 Skill 一次调用可以完成完整统计和排名：

```text
One Objective
One Skill
One Invocation
Complete Coverage
```

允许 Fast Path。

## Case 9：Multi-Skill Direct Plan 完整覆盖

如果现有 Multi-Skill Direct Execution 能够完整表达多个 Objective，并满足 G1–G7 所有原始契约：

不得因为 Router 重构而取消、绕过或重写 Multi-Skill Direct Execution。

保留其现有 Direct Execution 资格。

## Case 10：Dynamic Dimension

用户提到一个已配置的动态维度。

Router 应利用现有配置确定性识别其维度身份。

不能仅因为它不是 Built-in Dimension 就判定为复杂问题。

如果动态维度参与多维交叉、层级下钻或 Direct Plan 不支持的参数组合，则根据执行形态决定 Probe。

## Case 11：DimensionState Projection Limit

如果当前 `DimensionState` 仅保留一个 Peer Dimension，但原始用户请求中同时出现应用、产品线、统计组：

Router 不得只依据 DimensionState 判定为单 Peer Dimension。

必须保留和检查原始请求中的维度信号、Explicit Extraction、Direct Plan 以及 Invocation Parameters。

---

# 9. Direct Probe Contract

对于低置信度或复杂 Request Shape：

必须先运行 Direct Probe。

Probe 的目的不是完成整个请求，而是获取初步结果和 Evidence。

## 9.1 Probe Execution

Probe 应优先复用现有 Direct Skill Execution 能力。

必须审计当前 Direct Plan，并明确：

- Probe 允许执行哪些现有 Skills
- Probe 是否允许执行现有 Multi-Skill Plan
- Invocation 数量如何限制
- 执行时间如何限制
- 数据量如何限制
- Tool Call 如何限制
- Result Size 如何限制
- Timeout 如何处理
- 失败如何处理
- 哪些 Skill 不适合 Probe
- Probe 是否允许读取数据库
- Probe 是否允许执行有副作用的工具

不得未经分析强制规定 Probe 只能执行一个 Skill。

不得因为现有 Multi-Skill Direct Plan 存在就无限制运行整个 Plan。

应依据现有能力、成本和安全边界制定合理的 bounded Probe Contract。

## 9.2 Probe Side-Effect Isolation

Probe 不能污染正式执行状态。

必须明确：

- Probe 不提交成功执行历史
- Probe 不污染 Committed Snapshot
- Probe 不改变原有 Snapshot
- Probe 不污染 Pending
- Probe 不触发正式 `recordResult`
- Probe 不改变 PlanOrigin 的正式执行语义
- Probe 不应被视为已完成请求
- Probe 失败不得阻断 Agent Fallback
- Probe Yield 不污染 Snapshot
- Probe 结果不得误入正式执行历史

必须保留 Candidate / Committed Snapshot Isolation。

## 9.3 Probe Result

Probe 结果应形成结构化 Evidence。

至少考虑：

```text
ProbeEvidence
    requestId
    probeId
    originalRequest
    planOrigin
    skillId
    scriptId
    invocationId
    invocationParameters
    objectiveCoverage
    resultStatus
    resultSummary
    structuredResult
    executionError
    timeoutStatus
    truncatedStatus
    evidenceTimestamp
```

具体字段以现有代码模型为依据，不要求机械复制此示例。

Evidence 必须区分：

- SUCCESS
- PARTIAL
- EMPTY
- FAILED
- TIMEOUT
- SKIPPED
- TRUNCATED

如果 Probe 只执行了部分 Objective，必须明确记录 Partial Coverage。

---

# 10. Evidence-Augmented Agent Fallback

Agent 输入至少应包含：

```text
Original User Request
    +
Relevant Conversation Context
    +
Deterministic Dimension Context
    +
Current Request Shape
    +
Direct Plan
    +
Direct Probe Evidence
    +
Probe Execution Status
    +
Coverage Gaps
```

## 10.1 Agent Responsibilities

Agent 必须：

1. 理解完整原始请求。
2. 识别所有 Objective。
3. 分析 Probe 已完成的部分。
4. 识别 Probe 未完成的部分。
5. 判断已有 Evidence 是否可复用。
6. 避免不必要的重复调用。
7. 必要时调用同一个 Skill 多次。
8. 必要时调用不同 Skill。
9. 根据依赖关系规划剩余执行。
10. 完成数据整合、比较、排名、下钻和分析。
11. 验证结果是否覆盖整个请求。
12. 不能将 Probe Result 直接当成整个 Request 的最终答案。

## 10.2 Evidence Reuse

Agent 应尽可能复用 Probe Evidence。

但不能：

- 盲目信任 Evidence
- 将 Partial Result 当作 Full Result
- 将参数不一致的结果当作可复用结果
- 将过期结果当作当前结果
- 将失败结果伪装为成功
- 将 Probe Invocation 与正式 Agent Invocation 混淆

Evidence Reuse 必须考虑：

- Skill
- Script
- Parameters
- Metric
- Dimensions
- Time Range
- Scope
- Invocation Identity
- Result Completeness

如果无法确认 Evidence 与剩余任务匹配，允许重新执行。

---

# 11. Whole-Request Completion Contract

必须强调：

**请求完成度是以原始用户 Request 为基准，不以 Direct Plan、Skill 成功或 Probe 成功为基准。**

定义：

```text
Request Completion
    =
Original Request Objective Coverage
    +
Required Invocation Coverage
    +
Required Dimension Coverage
    +
Required Analysis Coverage
    +
Required Result Integration
```

如果仅完成部分请求：

```text
Partial Direct Result
    ≠
Request Completion
```

Probe 成功：

```text
Probe Success
    ≠
Request Completion
```

Agent 必须以完整请求为目标完成任务。

除非明确说明无法完成，否则不得将部分结果伪装成完整结果。

---

# 12. Multi-Skill Direct Execution 必须完整保留

这是 Frozen Architecture。

重建文档必须完整保留原有 Multi-Skill Direct Execution 设计。

不得重建、简化或改变其原有资格判定逻辑。

必须完整核对并保留 G1–G7：

- G1 Explicit Selection / Exclusion
- G2 Domain Hit Conditions / Exclusions
- G3 Bypass Conditions
- G4 Priority Tie-Break
- G5 Complete Top-Hit Chain
- G6 Legacy-track Exclusion
- G7 Eligible Level-track Candidate Requirements

同时保留原始规范中的：

- Mention-order
- Injection-only Hits
- Comparator Fallback
- Shared Extraction
- Skill Parameter Mapping
- Schema / Backfill
- Anchor Suppression
- Drill-down
- Mixed Ask / Exec
- Time / Person Ambiguity
- Script Failure Continuation
- Serial Execution
- boundedElastic
- Dimension Extract Event
- Per-Script toolCallId
- Result Titles / short_summary
- Pending Consume Short-circuit
- Snapshot
- recordResult semantics
- Config defaults and effective runtime configuration

具体内容必须从原始规范读取，不能依靠本 Prompt 的概述代替原文。

Router 只负责决定 Fast Path、Probe 或 Agent Fallback。

不能通过 Router 重构破坏原 Multi-Skill Direct Execution 的内部规则。

---

# 13. Snapshot / Pending / PlanOrigin Contract

两份文档必须统一、完整说明：

## Snapshot

- Candidate Snapshot
- Committed Snapshot
- Planning 不提交成功执行历史
- Probe 不污染 Committed Snapshot
- Yield 不污染 Snapshot
- 只有符合既有契约的正式成功执行才允许提交

## Pending

- 正式 Ask / Pending 行为
- Probe 不创建污染正式 Pending
- Agent Fallback 与 Pending 的交互
- Pending Consume 短路规则
- Clarification 后的计划重新评估

## PlanOrigin

完整保留原有 PlanOrigin Contract。

明确区分：

- Direct Fast Path
- Direct Probe
- Agent Fallback
- Agent Tool Invocation
- Final Execution

不得因为 Probe 复用 Direct Skill Executor 就将 Probe 误认为正式 Direct Execution。

---

# 14. V1 / V2 Pipeline Integration

必须以真实代码审计结果确定实施位置。

预期原则：

- V1 `/ai/chat` 保留原有 Pipeline
- V2 `/v2/ai/chat` 保留原有 Pipeline
- V1 与 V2 SSE 协议不合并
- V1 与 V2 Service 层分别集成 Router
- Shared Router Core 可以复用
- 不在共享 DirectSkillExecutor 内强制实施 Router
- DirectSkillExecutor 原有职责与 Direct Execution 契约保持稳定
- Fast Path 不改变原有 Direct Execution 结果
- Probe 不能破坏原有执行状态
- Agent Fallback 必须能够接收 Evidence
- V1 / V2 行为必须保持一致

必须明确：

```text
V1 Pipeline
    └── Rule-Based Router
            ├── Direct Fast Path
            └── Probe → Agent Fallback

V2 Pipeline
    └── Rule-Based Router
            ├── Direct Fast Path
            └── Probe → Agent Fallback
```

具体架构应根据真实代码修订，不能未经审计认定两个 Pipeline 完全相同。

---

# 15. Shadow Mode

必须建立 Shadow Mode。

Shadow Mode 不改变实际用户请求的执行路径。

在 Shadow Mode 下：

```text
Current Production Decision
        │
        ├── Execute Existing Path
        │
        └── Shadow Router
                │
                ├── Request Shape
                ├── Confidence
                ├── Decision
                ├── Reason Codes
                ├── Metric Signals
                ├── Dimension Signals
                ├── Hierarchy Signals
                ├── Objective Signals
                ├── Direct Coverage
                └── Expected Route
```

必须评估：

- Fast Path Precision
- Fast Path Recall
- Complex Request Detection
- Objective Coverage Gap Detection
- Repeated Invocation Detection
- Dimension Combination Detection
- Hierarchical Drill-down Detection
- Multiple Metric Detection
- False Fast Path
- False Probe
- Probe Cost
- Agent Cost
- Fast Path Latency
- Probe Latency
- Request Completion Rate

必须明确：

Shadow Mode 不执行 Probe。

Shadow Mode 不污染 Snapshot、Pending、recordResult。

必须设计从 Shadow 到 Enforcement 的阶段和 Kill Switch。

---

# 16. 两份文档的输出要求

必须新建两份完整文档。

文件路径根据 Repository 当前文档规范确定，不得未经审计强行指定路径。

---

## Document 1

### Phase 0.1 — Architecture & Decision Baseline V2

必须完整包含：

1. Executive Summary
2. Background & Problem Statement
3. Product Objectives
4. Non-Goals
5. Frozen Architecture Decisions
6. Architecture Evolution
7. Final Architecture
8. Rule-Based Fast Path Router
9. Request Shape Analysis
10. Metric Shape
11. Built-in / Dynamic Dimension Shape
12. Dimension Relationship Shape
13. Hierarchical Drill-Down
14. Objective Shape
15. Direct Plan Coverage
16. Fast Path Admission
17. Direct Probe
18. Probe Evidence
19. Evidence-Augmented Agent
20. Whole-Request Completion
21. Multi-Skill Direct Execution Preservation
22. Snapshot / Pending / PlanOrigin
23. V1 / V2 Integration
24. Shadow Mode
25. Rollout Strategy
26. Kill Switch
27. Architecture Risks
28. Deferred Decisions
29. Phase 1A Implementation Boundary
30. Final Decision Summary

必须提供 Mermaid Architecture Diagram。

必须提供 Router Decision Flow。

必须提供 Probe / Evidence / Agent Lifecycle。

必须提供 V1 / V2 Pipeline Diagram。

---

## Document 2

### Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2

必须完整包含：

1. Contract Overview
2. Router Input Contract
3. Request Shape Contract
4. Metric Recognition Contract
5. Built-in Dimension Recognition Contract
6. Dynamic Dimension Recognition Contract
7. Dimension Relationship Contract
8. Objective Contract
9. Direct Plan Coverage Contract
10. Router Decision Contract
11. Confidence Contract
12. Reason Codes
13. Direct Fast Path Contract
14. Probe Eligibility Contract
15. Probe Boundaries
16. Probe Side-Effect Isolation
17. Probe Result Contract
18. Evidence Contract
19. Evidence Reuse Contract
20. Agent Context Contract
21. Agent Completion Contract
22. Whole-Request Completion
23. Snapshot Contract
24. Pending Contract
25. PlanOrigin Contract
26. Multi-Skill G1–G7 Preservation
27. V1 / V2 Parity
28. Shadow Mode Contract
29. Metrics / Observability
30. Golden Matrix
31. Negative Tests
32. Failure Handling
33. Phase 1A Implementation Sequence
34. Acceptance Criteria
35. Independent Review Checklist
36. Phase 1A Readiness Gate
37. Deferred Decisions

---

# 17. Golden Matrix 必须覆盖

至少包含以下场景。

## Fast Path

- Single Objective + Single Metric + Single Dimension
- Single Skill + Complete Coverage
- Single Metric + Ranking + Complete Coverage
- Multiple Metrics + Complete Multi-Skill Coverage
- One Objective + Multiple Parameter Values，但 Direct Plan Complete
- Built-in Dimension
- Configured Dynamic Dimension
- Explicit Dimension + Alias

## Probe → Agent

- Multiple Objectives + Partial Direct Coverage
- Multiple Metrics + Partial Coverage
- Multiple Metrics + Different Skills
- Same Skill + Multiple Invocation Parameters
- Same Skill + Repeated Invocation Required
- Multiple Peer Dimensions
- Department + Application
- Department + Product Line
- Application + Product Line
- Application + Statistical Group
- Department + Person
- Department + Application + Person
- Department + Product Line + Statistical Group
- Multi-Level Drill-down
- Nested Aggregation
- Grouped Ranking
- Objective Integration
- Unknown Dimension
- Dynamic Dimension + Unsupported Execution Shape
- Invocation Plan Mismatch
- Partial Probe
- Probe Failure
- Probe Empty
- Probe Timeout
- Probe Truncated
- Agent Tool Failure
- Agent Partial Completion

## Critical Regression Cases

- Existing Multi-Skill Direct Complete
- G1–G7
- Mixed Ask / Exec
- Ambiguous Time
- Ambiguous Person
- Pending Consume Short-circuit
- Script Failure Continuation
- Snapshot Isolation
- Candidate Snapshot
- Committed Snapshot
- PlanOrigin
- V1
- V2
- V1 / V2 parity
- Shadow Mode
- Kill Switch

Golden Matrix 每个案例必须明确：

| Field | Description |
|---|---|
| Case ID | 唯一编号 |
| User Input | 原始问题 |
| Request Shape | Objective / Metric / Dimension / Hierarchy |
| Direct Plan | 当前 Plan 形态 |
| Coverage | Complete / Partial / Uncertain |
| Expected Route | Fast / Probe → Agent |
| Probe Expected | 是否执行及预期 Evidence |
| Agent Expected | 是否需要补充执行 |
| Snapshot Expected | 预期行为 |
| Pending Expected | 预期行为 |
| PlanOrigin | 预期 |
| Acceptance | 可验证结果 |

不要只列标题而不写判定内容。

---

# 18. Phase 1A Implementation Readiness

Document 2 必须提供一份可以直接作为后续 你 Implementation Prompt 输入的实施顺序。

要求阶段之间存在依赖，不允许跳过基础契约直接进入 Agent 编码。

参考阶段：

### 1A-0 — Baseline & Compatibility Audit

确认 V1/V2、Direct Executor、Multi-Skill、Snapshot、Pending、PlanOrigin。

### 1A-1 — Request Shape Model

建立 Objective / Metric / Dimension / Hierarchy / Invocation Shape 的结构化表示。

### 1A-2 — Rule-Based Fast Path Router

实现确定性 Router。

不得使用 LLM 分类。

### 1A-3 — Direct Coverage Guard

验证 Direct Plan 是否完整覆盖原始 Request。

Hard Coverage Constraints 优先于 Confidence。

### 1A-4 — Direct Probe

实现 bounded Probe，明确成本和安全边界。

### 1A-5 — Evidence Model

实现 Probe Result 到 Evidence 的转换、存储和传递契约。

### 1A-6 — Evidence-Augmented Agent Fallback

Agent 能够接收原始 Request + Probe Evidence，并完成剩余目标。

### 1A-7 — Snapshot / Pending / PlanOrigin Isolation

保证 Probe 与正式执行状态隔离。

### 1A-8 — V1 / V2 Integration

分别接入两个 Pipeline，保持协议独立。

### 1A-9 — Shadow Mode

验证 Router Decision，建立真实数据指标。

### 1A-10 — Golden E2E

覆盖 Fast Path、Probe、Agent、完整性和回归案例。

### 1A-11 — Independent Review

进行独立架构、代码、契约和回归审查。

### 1A-12 — Enforcement Readiness

满足 Gate 后才允许切换 Enforcement。

每个阶段必须定义：

- Scope
- Dependencies
- Deliverables
- Tests
- Exit Criteria
- Risks

---

# 19. 文档重建方式：必须从零编写

这是本任务最重要的执行约束。

## 禁止

- 在旧文档上增量 Patch
- 通过追加章节解决架构冲突
- 复制旧文档然后简单替换关键词
- 保留旧的架构主体，再附一份 V2 流程图
- 仅修改标题和摘要
- 省略旧文档中已经冻结的重要契约
- 将旧架构和新架构并列为当前可选方案

## 正确方式

1. 完整审阅旧文档。
2. 完整审阅源决策。
3. 建立 Decision Traceability Matrix。
4. 提炼 Frozen Decisions。
5. 重新组织架构。
6. 从空白文件开始编写 Document 1。
7. 从空白文件开始编写 Document 2。
8. 对两份文档进行交叉一致性审查。
9. 对照原始文档进行完整性复核。
10. 对照本 Prompt 验收。
11. 完成独立 Review。
12. 修复所有 Critical / Major Findings。

两份新文档必须是自包含文档。

读者不应需要翻阅旧文档才能理解当前 Phase 0.1 架构。

---

# 20. Historical Documents 处理

原有 Phase 0.1 文档保留作为历史审计材料。

不得删除原始报告。

不得覆盖原始决策文档。

不得丢失独立评审意见和历史演进证据。

在文档索引中建立明确关系：

```text
Original Phase 0.1 Documents
    │
    └── Historical / Superseded
             │
             ▼
Phase 0.1 Canonical Architecture Baseline V2
             │
             ├── Document 1
             │     Architecture & Decision Baseline
             │
             └── Document 2
                   Contracts, Golden Matrix
                   & Phase 1A Readiness
                          │
                          ▼
                    Phase 1A Implementation
```

如果需要修改旧文档：

- 仅允许最小化状态标记或索引引用
- 不得重写原始正文
- 不得改变历史决策含义
- 必须确保历史文档内容可追溯

更新必要的 Index / README / Architecture Entry Points，使新文档成为唯一的 Canonical Baseline。

---

# 21. Independent Review

文档完成后，必须执行一次独立复核。

Review 不允许仅检查 Markdown 格式。

必须重点审查：

## Architecture

- Fast Path 是否真的足够简单
- Router 是否不依赖 LLM
- Request Shape 是否完整
- Metric / Dimension / Hierarchy 是否被正确纳入
- Built-in 与 Dynamic Dimension 是否正确区分
- 是否错误地将 Dimension Count 作为复杂度的唯一依据
- 是否遗漏同级维度和跨层级维度
- 是否错误地将多个指标等价为 Agent
- 是否遗漏 Repeated Invocation
- 是否遗漏 Direct Plan Coverage
- 是否存在 Partial Result 被误判完成
- Probe 是否合理 bounded
- Evidence 是否可复用
- Agent 是否以完整 Request 为目标
- 是否破坏 Multi-Skill Direct
- 是否破坏 Snapshot / Pending / PlanOrigin

## Contract

- Router Contract 是否明确
- Hard Constraints 是否高于 Confidence
- Probe Contract 是否明确
- Evidence Contract 是否明确
- Agent Completion Contract 是否明确
- V1 / V2 是否一致
- Shadow Mode 是否可验证
- Kill Switch 是否明确

## Source Traceability

- R1–R8 是否完整
- Option C 是否完整
- G1–G7 是否完整
- PlanOrigin 是否完整
- Snapshot 是否完整
- Pending 是否完整
- Whole-Request Yield 是否完整
- Original Review Corrections 是否完整
- 是否遗漏历史已冻结决策

## Document Consistency

- Document 1 和 Document 2 是否存在冲突
- Mermaid Diagram 是否与正文一致
- Golden Matrix 是否与 Decision Policy 一致
- Phase 1A 实施顺序是否满足依赖
- 是否残留旧架构描述

所有 Critical / Major Finding 必须修复后再提交。

Minor Finding 可以保留，但必须记录原因。

---

# 22. Acceptance Criteria

只有同时满足以下条件才算任务完成。

## Documentation

- 两份新文档完整重建
- 不是增量 Patch
- 两份文档自包含
- Architecture 一致
- Contracts 一致
- Golden Matrix 完整
- Phase 1A 可实施
- Mermaid 图与正文一致

## Architecture

- Rule-Based Fast Path Router 明确
- Request Shape Analysis 明确
- Metric Shape 明确
- Built-in Dimension 明确
- Dynamic Dimension 明确
- Dimension Relationship 明确
- Hierarchical Drill-Down 明确
- Objective Shape 明确
- Direct Plan Coverage 明确
- Direct Probe 明确
- Evidence-Augmented Agent 明确
- Whole-Request Completion 明确

## Frozen Decisions

- Option C
- R1–R8
- PlanOrigin
- Snapshot
- Pending
- Whole-Request Yield
- Multi-Skill G1–G7
- V1 / V2
- Shadow Mode

全部保留且无语义变更。

## Historical Integrity

- 原始文档未删除
- 原始审计未丢失
- 历史决策可追溯
- 新旧文档关系明确
- Index 已更新

## Implementation Safety

- 本任务不修改业务代码
- 不提前实现 Router
- 不提前实现 Probe
- 不提前实现 Agent 改造
- 不修改现有 Direct Skill Execution
- 不改变运行时行为

---

# 23. Git Workflow

完成所有文档重建、独立 Review 和验证后：

1. 检查 Diff。
2. 确认没有意外代码修改。
3. 确认没有删除历史文档。
4. 确认两份新文档及 Index 更新完整。
5. 检查 Working Tree。
6. 执行必要的文档检查。
7. 修复检查问题。
8. 根据项目既有工作流创建 Commit。
9. Push 到当前目标远端分支。
10. 禁止 Force Push。
11. Push 后确认 Remote HEAD 与本地 Commit 一致。
12. 确认最终 Working Tree Clean。

如果发现目标分支、远端或 Git 状态存在风险，停止危险操作并报告，不要擅自处理。

---

# 24. Final Report

最终使用中文报告。

至少包括：

## 1. Architecture Reconstruction Summary

说明重建后的最终架构：

`Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback`

## 2. Request Shape Analysis

说明最终纳入的：

- Metrics
- Built-in Dimensions
- Dynamic Dimensions
- Dimension Relationships
- Hierarchical Drill-down
- Objectives
- Invocation Shape
- Direct Plan Coverage

## 3. Documents

列出两份新文档的实际路径。

## 4. Historical Documents

列出保留的旧文档以及 Superseded 关系。

## 5. Frozen Decision Traceability

说明 Option C、R1–R8、PlanOrigin、Snapshot、Pending、Whole-Request Yield、G1–G7、V1/V2、Shadow Mode 如何保留。

## 6. Independent Review

列出：

- Review Findings
- Critical
- Major
- Minor
- 修复情况

## 7. Validation

列出实际执行的验证和结果。

## 8. Git

列出：

- Branch
- Commit Hash
- Push Status
- Working Tree Status

## 9. Phase 1A Readiness

明确判断：

- READY
- READY WITH CONDITIONS
- NOT READY

并说明依据。

---

# 25. 最终执行原则

本任务的目标不是写两份看起来完整的架构文档。

目标是建立一份真正能够指导 Phase 1A 实施的、经过原始决策追溯与独立审计的 Canonical Architecture Baseline。

**必须做到：**

- 以真实代码为依据
- 以冻结决策为约束
- 从零重建文档
- 不进行代码实现
- 不破坏历史材料
- 不破坏现有 Multi-Skill Direct Execution
- 不将复杂度简化为关键词判断
- 不将 Skill Capability 等价于 Direct Plan Coverage
- 不将 Probe Success 等价于 Request Completion
- 不将多个指标机械等价于 Agent
- 不将维度数量机械等价于 Agent
- 正确识别同级维度、跨层级维度、层级下钻
- 利用现有 Built-in / Dynamic Dimension 配置
- 利用现有 Metric Catalog
- 利用当前 Direct Plan 的实际 Invocation Coverage
- Fast Path 必须保持低成本
- Probe 必须安全、bounded、无副作用
- Evidence 必须可追溯
- Agent 必须完成整个 Request
- V1 / V2 必须保持兼容
- Shadow Mode 必须可验证
- 最终必须通过 Independent Review

**开始执行。先审计，再建立决策追溯矩阵，最后从零撰写两份新文档。不要以增量修改旧文档的方式完成本任务。**