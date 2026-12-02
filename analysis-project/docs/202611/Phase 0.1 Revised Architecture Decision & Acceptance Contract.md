# analysis-project
# Phase 0.1 Revised Architecture Decision & Acceptance Contract（中文版）

> **SUPERSEDED（2026-11-24，最小状态标记）**：本契约降级为**历史依据**（含冻结决策原始文本）。Phase 0.1 当前唯一权威实施基线为两份从零重建的 V2 文档：《Phase 0.1 — Architecture & Decision Baseline V2.md》（架构与决策，Part IX 完整继承本契约冻结决策）与《Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2.md》（契约与验收）。Phase 1A 实施以两份 V2 文档为依据；本契约文本原样保留，仅供溯源。

**项目：** `analysis-project`  
**阶段：** Phase 0.1 — Request Coverage Routing Architecture Revision  
**日期：** 2026-11-24  
**基线：** Phase 0 Architecture Report + Independent Review Corrections + Phase 0.1 Additional Decisions  
**状态：** ACCEPTED BASELINE — IMPLEMENTATION MUST CONFORM

> **PHASE 0.1 — FROZEN**
> 冻结日期：2026-11-24。本契约已完成 U-1 Option C 决策冻结（§7.5）、Snapshot 副作用契约补齐（§5.9）、三轮独立一致性复核（决策与数据流 / 执行历史与副作用 / 验收与指标），全部通过。此后任何修改必须走正式变更评审流程，不得静默改动 §5-§15、§20、§22、§26 的契约语义。
>
> **AMENDED 2026-11-24 — Dual Endpoint Protection（用户正式变更决策）**：Context-Aware Follow-up Guard 由「仅 v2 服务层」修订为「v1 与 v2 双端点保护」（§5.8）。v1（`/ai/chat` → `ChatStreamServiceImpl`）与 v2（`/v2/ai/chat` → `V2ChatStreamServiceImpl`）均必须接入同一 Guard 核心逻辑；Guard 仍位于服务层、不得进入共享 `DirectSkillExecutor`；两端点保留独立 SSE 协议与处理链，禁止跨端点状态泄漏；运行模式按端点独立配置（§12.5）；指标支持端点维度归因（§15.5）；双端点均不得绕过 Guard（§20）。原 §5.8 约束 7「v1 行为冻结为 Legacy」条款废止。

> **AMENDED-2 2026-11-24 — Request Objective Coverage & Fulfillment Guard（用户正式变更决策）**：Guard 职责由「上下文安全性判定」扩展为「上下文安全性 + 请求目标覆盖与达成充分性」双重判定。附录 `Objective Coverage & Fulfillment Guard Contract.md`（P0，与本契约同级冻结）确立：请求目标分解（区分输入实体与待发现输出实体）、覆盖三态 COMPLETE/INCOMPLETE/UNKNOWN（UNKNOWN 不得按 COMPLETE 处理）、能力充分性判定（Skill 名称/Plan 命中不构成能力证据）、全请求覆盖规则与整轮让位原子性（禁止部分 Direct）、强制验收场景 G-CTX-COV-01（§14 K 组）、原因码（§10.1）。本契约 §7.5 R4 由该附录实施细化；G1–G7、Snapshot、Ask/Pending 契约不受影响。

> **REVISED 2026-11-24 — Architecture Revision: Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback（用户正式变更决策，本契约当前有效架构）**
>
> 旧方向「LLM Request Decomposition → LLM Direct Feasibility Assessment → Direct Allowed / Whole-Request Yield」**废止**。主路径（`NEW_REQUEST`）的判定者由 CRCR Guard 变更为 **Rule-Based Fast Path Router**（确定性规则三态分类，无 LLM、无伪概率置信度）：
>
> - **Mode A — RULE_CONFIRMED_SIMPLE**：规则确认简单单问题 → 既有 Direct Fast Path 原样执行，不新增任何 LLM Round Trip、不进入 Probe/Agent。目标：至少 80% 常规简单单问题保持 Fast Path。
> - **Mode B — RULE_UNCERTAIN（默认保守兜底）**：规则无法确认 → **Direct Probe**（利用既有 Direct 机制执行至多一次低成本初始尝试，产出 Evidence）→ **Evidence-Augmented Agent Fallback**（Agent 接收完整原始请求 + Probe Evidence，自行判定目标覆盖与证据可复用性，可复用证据或继续执行 Tools/Skills，最终完成完整请求）。
> - **Mode C — RULE_CONFIRMED_COMPLEX**：可选优化，**本次决策延期，不纳入 Phase 1A MVP**（GC-05 允许；误路由简单请求的代价高于 Probe 的有界成本；Shadow 期仅记录该类别）。
>
> 关键不变式（新增，冻结）：**Probe Success ≠ Request Success**；Probe 不提交 Snapshot、不消费 Pending、不冒充 Agent 最终 Plan；Agent 始终以完整原始请求为任务目标，禁止只传剩余请求；Evidence 优先复用但不强制复用、不强制重复执行；规则无法确认简单请求时一律不放行 Fast Path（Fail-Closed for Fast Path）。
>
> 保留不变：Option C（§7.5）与 R1–R8（仅限 `LEGACY_FOLLOWUP` 轮次）、PlanOrigin（§6.2）、Candidate/Committed Snapshot 隔离（§5.9）、Whole-Request Yield 原则（§11，与 Probe 路径划界）、Multi-Skill G1–G7、Ask Plan 优先（§5.1–5.4）、双端点保护（§5.8）。AMENDED-2 目标覆盖附录的判定机制由本修订**吸收取代**（其保护性不变式并入 §16 Probe/Agent 契约，附录文件标注 SUPERSEDED-BY-ABSORPTION）。主路径 CRCR Guard（§7.1–7.4）及 §5.5–5.7 的 Executable Plan 风险判定由 Router **Superseded**；§8/§9 的信号与残余定义转为 Router 规则输入来源保留。新契约集中于 **§16**；Golden 矩阵新增 **§14 L 组（GC-01–GC-16）**；K 组判定语义按 §16 重新映射。

**核心方案：** Conservative Request Coverage Routing（CRCR）  
**性质：** 架构决策与验收契约，不是实施任务书

---

## 0. 本版本决策摘要

> **Revised 2026-11-24 阅读指引**：第 1–16 条为冻结期决策记录（其中主路径 Guard 相关表述已被第 17 条起的新决策取代）；**第 17–22 条为现役架构决策**。现役架构的完整契约见 §16；新旧关系见 §16.4 兼容矩阵。

Phase 0.1 在 Phase 0 原始架构方案基础上，结合独立评审意见及进一步边界审查，形成最终统一决策。

CRCR 的目标不是取代现有 Direct Skill Execution，也不是重新设计 Agent Runtime，而是在 Direct 路径执行前增加一个保守的请求覆盖风险路由判断，降低多目标请求被错误当作单目标请求执行的风险。

### 最终决策

1. 保留现有 `planSingle()`、`planMulti()`、Single Skill Direct、Multi-Skill Direct 及原有参数解析机制。
2. 不因 Skill 数量、Plan 数量或分析维度数量本身而拒绝 Direct。
3. 新增确定性 CRCR Guard，用于判断现有 Direct Plan 集合是否存在请求覆盖风险。
4. Compound、无法解释的请求、存在额外分析目标或不安全歧义的请求，整体转入既有 ReAct 路径。
5. 纯 Ask Plan / Clarification Plan 轮次整体绕过 Guard 风险判定，走既有反问机制；混合轮次中 Ask Plan 本身豁免判定，但 Executable Plan 仍须接受 Guard 风险判定。
6. Ask Plan 不属于可执行 Plan，其自身不参与 Guard 的残余检测、复合目标检测或执行能力判定；Ask Plan 的存在不得使 Executable Plan 自动免于 Guard 判定。
7. Guard 基于完整原始请求与完整 Plan 集合对可执行 Plan 进行请求覆盖风险判断，不得只分析可执行 Plan 的局部参数或局部文本。
8. Shadow 阶段 Guard 异常不得影响 Legacy 实际路由。
9. Enforcement 阶段 Guard 异常保持 fail-closed，但必须设置严格的 Shadow 异常率晋级门槛、监控、开关与回滚机制。
10. Guard 是路由保护机制，不是 Request Coverage Proof。
11. 本阶段不引入 Planner、DAG、Scheduler、Multi-Agent、Goal Runtime 或显式 Coverage State。
12. Plan Origin（`NEW_REQUEST` / `PENDING_CONTINUATION` / `LEGACY_FOLLOWUP`）必须作为规划结果的显式元数据标记，禁止通过请求文本特征推断。`PENDING_CONTINUATION` 轮（成功消费有效 Pending）整体绕过 Guard。
13. Guard 运行模式（`OFF` / `SHADOW` / `ENFORCEMENT`）必须支持不重新部署的运行时切换与回滚（§12.5、§12.6）。
14. **U-1 决策（已闭合）：LEGACY_FOLLOWUP 采用 Option C — Context-Aware Follow-up Guard**（§7.5）：不是无条件绕过 Guard，也不是把追问短文本当作独立新请求做普通判定，而是基于当前请求、此前成功 Direct 执行上下文、当前参数变化、当前 Plan 集合与新增目标信号进行上下文感知判定。简单追问保留 Direct 快路径；新增分析目标或任务替换且 Plan 无语义覆盖证据时，整体 `YIELD_REACT`（§7.5 R3/R4/R5）。
15. **Direct 成功执行历史不变量**（§5.9）：Plan 生成 ≠ Direct 执行成功；Candidate Snapshot 与 Committed Successful Snapshot 生命周期必须隔离；Guard Yield 不得污染此前成功 Snapshot；Direct 执行失败不得提交成功历史；ReAct 不自动更新 Direct Snapshot。
16. **双端点保护（Amended 2026-11-24）**：Guard 同时保护 v1（`/ai/chat`）与 v2（`/v2/ai/chat`）两个 Chat 端点，共享同一 Guard 核心逻辑，仍位于服务层、不进入共享 `DirectSkillExecutor`（§5.8）；两端点 SSE 协议与处理链保持独立，禁止跨端点状态泄漏；任一端点不得绕过 Guard 判定。
17. **架构修订（Revised 2026-11-24）：主路径（`NEW_REQUEST`）判定者由 CRCR Guard 变更为 Rule-Based Fast Path Router**（§16）。Router 仅基于确定性规则对请求做三态分类：`RULE_CONFIRMED_SIMPLE` / `RULE_UNCERTAIN` / `RULE_CONFIRMED_COMPLEX`（可选）。禁止使用 LLM 做路由分类或置信度判断，禁止伪概率置信度（§16.1）。规则无法确认简单请求时一律不放行 Fast Path。
18. **Mode A（RULE_CONFIRMED_SIMPLE）** → 既有 Direct Fast Path 原样执行：不新增 LLM 调用、不进入 Probe/Agent、不改变既有参数抽取与 Script 语义。**Mode B（RULE_UNCERTAIN，默认兜底）** → Direct Probe（至多一次既有 Direct 执行尝试，产出 Evidence）→ Evidence-Augmented Agent Fallback（Agent 接收完整原始请求 + Evidence，判定覆盖与证据可复用性，可复用或继续执行 Tools/Skills，完成完整请求）。**Mode C（RULE_CONFIRMED_COMPLEX）延期，不纳入 Phase 1A MVP**；Shadow 期仅记录该类别，实际走 Mode B。
19. **Probe 不变式（冻结）**：`Probe Success ≠ Request Success`；Probe 不提交任何 Snapshot（Candidate 或 Committed）、不消费 Pending、不更新 Direct 成功执行历史、不冒充 Agent 最终 Plan（§16.2）。Probe 失败不等于请求失败；失败信息仅作为 Agent 诊断上下文。
20. **Agent 不变式（冻结）**：Agent 任务目标永远是**完整原始用户请求**；禁止只传递剩余请求或 Probe 未覆盖部分；Agent 判定目标覆盖与证据可复用性，优先复用 Evidence 但不强制复用、不强制重复执行同一 Skill 调用（§16.3）。
21. **Fast Path 保持目标（量化）**：至少 80% 常规简单单问题继续走既有 Skill Direct Fast Path；以 `simple_request_fast_path_coverage` 指标（§15.6）度量，基线与验证留待 Shadow 阶段（§19）。
22. **双端点适用（Revised 2026-11-24）**：Rule Router / Direct Probe / Evidence-Augmented Agent Fallback 必须同时覆盖 v1 与 v2；不允许只在单一端点实现；两端点 SSE 协议与 Pipeline 边界保持独立（§5.8 划界原则沿用）。

### 架构定位

**（Revised 2026-11-24）** 本契约的有效架构为：

> **Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback**：规则确认的简单单问题保持既有 Direct Fast Path（零新增开销）；规则无法确认的请求，通过一次低成本 Direct Probe 获取初始证据，交由 Agent 以完整原始请求为任务完成回答——在不牺牲简单问题 Direct 效率的前提下，消除「复合请求被部分覆盖却返回成功结果」的静默错误。

旧 CRCR 主路径 Guard 的「覆盖风险判定 → YIELD_REACT」机制被 Router 分类 + Probe + Agent 完成契约取代；其保护语义的现役载体是：Router 规则的 fail-closed 默认（不确定 ≠ 简单）、Probe 非完成不变式、Agent 完整请求契约。

CRCR 主路径 Guard（§7.1–7.4）仅作为历史决策记录保留（Superseded）；§7.5 Context-Aware Follow-up Guard（Option C）对 `LEGACY_FOLLOWUP` 轮次继续有效。

本架构不解决：

> 如何构建一个完整的多目标任务规划、拆解、执行、调度系统？

多目标完成由 Agent 在既有 ReAct Runtime 内按 §16.3 契约处理；本阶段不引入 Planner、DAG、Scheduler、Goal Runtime 或显式 Coverage State。

---

## 1. 背景与问题定义

当前系统具有两条主要路径：

- **Direct Skill Execution**：通过确定性 Skill/Plan 选择，直接执行已有分析能力，降低 LLM 调用、延迟和成本。
- **ReAct**：通过现有 Agent 推理及 Tool 调用处理更复杂、无法由 Direct 路径充分表达的请求。

Direct 路径是重要的产品优势，不应因引入 Guard 而普遍退化。

当前风险在于：

用户请求可能同时包含多个分析目标，但 Direct Selector 只匹配到其中一部分，系统仍可能执行成功并返回结果。

因此，必须区分以下概念：

| 概念 | 含义 |
|---|---|
| Request | 用户原始请求 |
| Goal | 请求中潜在的分析目标 |
| Skill | 系统已有分析能力 |
| Plan | Skill 的执行计划或反问计划 |
| Executable Plan | 参数充分、可以进入执行阶段的 Plan |
| Ask Plan | 参数缺失或需澄清，交由既有反问机制处理的 Plan |
| Routing Decision | Direct 或 ReAct 路由决策 |
| Execution Success | 单个执行任务成功 |
| Request Coverage | 用户原始请求中的所有目标是否被满足 |
| Plan Origin | Plan 决策轮次来源标记：`NEW_REQUEST` / `PENDING_CONTINUATION` / `LEGACY_FOLLOWUP` |
| Guard Mode | Guard 运行模式：`OFF` / `SHADOW` / `ENFORCEMENT` |
| Original Request | 进入本轮路由判定时的完整请求文本（见 §9.3 边界定义） |
| Normalized Request | Guard 内部派生的规范化分析副本，永不替换 Original Request |
| Context-Aware Follow-up Guard | 针对 `LEGACY_FOLLOWUP` 轮次的上下文感知 Guard 判定（Option C，§7.5），非无条件豁免、非普通新请求判定 |
| Follow-up Planner | 既有追问层判定机制（`planFollowupDirect` 及其后续演进），产出追问轮候选 Plan |
| Candidate Snapshot | 规划阶段生成的候选执行上下文，不代表任务已执行，不得覆盖成功历史（§5.9） |
| Committed Successful Snapshot | 满足既有 Direct 成功标准的实际执行结果提交的成功历史，是后续 Follow-up 继承的唯一可信来源（§5.9） |

当前阶段不构建正式的 Goal Runtime 或 Request Coverage State，但必须防止将局部执行成功误认为整个请求完成。

---

## 2. 核心架构原则

### 2.1 保留 Direct Fast Path

简单分析请求必须尽可能保留原有确定性 Direct 路径：

- 不新增 LLM 调用。
- 不新增不必要的数据库访问。
- 不新增复杂任务拆解。
- 不改变既有 Skill 选择语义。
- 不改变既有参数解析与执行脚本。
- 不重复执行原有 Plan。
- 不对简单请求引入明显延迟。

目标是保护简单请求的 Direct 命中率，而不是追求 Guard 拦截率。

### 2.2 保守路由

当系统无法合理解释请求是否已经被现有 Direct Plan 集合覆盖时，优先选择 ReAct。

但保守不等于所有复杂请求均必须 Yield。

以下情况不自动视为危险：

- 多个 Skill 命中。
- 多个 Plan 命中。
- 多个维度。
- 多个过滤条件。
- 单一分析目标使用多个参数。
- 一个分析任务中包含多个分组字段。

必须根据请求语义及现有 Plan 表达能力判断。

### 2.3 整体请求回退

> **Revised 2026-11-24 划界**：本节保留的禁止项是「部分执行 + 仅把剩余请求交给 ReAct」。Mode B 的 **Direct Probe → Evidence-Augmented Agent Fallback（§16.2/§16.3）不是部分让位**：Probe 的产物是供 Agent 使用的 Evidence，原始完整请求始终整体交给 Agent，由 Agent 完成全部目标。两者不得混为一谈。

一旦路由判定请求不适合 Direct Fast Path：

- 完整原始请求进入 Agent（Mode B 经 Probe 携带 Evidence；Whole-Request Yield 仅存在于 §7.5 追问层 Guard 判定）。
- 不允许只将 residual 交给 ReAct。
- 不允许丢失用户原始表达。
- 不允许因为规范化而改变后续参数、数据选择或分析语义。
- **禁止**：执行部分 Direct 并只把未覆盖的剩余目标交给 Agent（除非未来另有明确设计与验证的独立部分达成契约）。

### 2.4 Guard 不是覆盖证明

Guard 仅提供确定性规则、模式匹配及结构性风险判断。

它不能证明：

- 已识别全部用户目标。
- 所有目标都存在对应 Skill。
- ReAct 一定执行所有目标。
- Tool Call 结果一定满足用户意图。
- 最终答案一定完整。

不得将 Guard 的 `DIRECT_ALLOWED` 记录描述为 Request Coverage 已验证。

---

## 3. Phase 1 实施边界

### 3.1 允许实施

- CRCR Guard。
- Request Signal 识别。
- 复合请求风险识别。
- Request Residual 风险识别。
- Direct Eligibility 判断。
- Ask Plan 优先机制。
- 显式 Plan Origin 轮次来源标记（`NEW_REQUEST` / `PENDING_CONTINUATION` / `LEGACY_FOLLOWUP`，含规划结果元数据载体）。
- Context-Aware Follow-up Guard（`LEGACY_FOLLOWUP` 轮次的上下文感知判定，Option C，§7.5）。
- Candidate Snapshot 与 Committed Successful Snapshot 的生命周期隔离（§5.9）。
- Guard Decision 与 Reason Code。
- Shadow 模式。
- Enforcement 模式。
- Feature Flag。
- Guard 运行模式（`OFF` / `SHADOW` / `ENFORCEMENT`）运行时切换与回滚配置（§12.5、§12.6）。
- 结构化日志及 Shadow Metrics。
- Guard 异常处理。
- Legacy Routing 回滚。
- Golden Test Matrix。
- ReAct 真实数据 E2E 验证。
- 独立评审与验收。

### 3.2 禁止实施

本阶段不得新增：

- Planner Agent。
- DAG。
- Task Scheduler。
- Multi-Agent。
- RequestGoal Runtime。
- Goal Instance。
- 同一 Skill 多目标实例化执行 Runtime。
- Coverage State。
- Request Coverage Verification Engine。
- ReAct 架构重构。
- 自动结果合并及多目标报告合成系统。
- 全新任务状态机。
- 大规模重构 DirectSkillExecutor。
- 对所有用户请求进行 LLM Goal Extraction。

如实现过程中发现上述能力是解决问题的必要条件，必须停止并提交 Architecture Change Proposal，不能自行扩大 Phase 1 范围。

---

## 4. 现有 Direct 机制兼容契约

必须保留：

- `planSingle()`。
- `planMulti()`。
- 现有 Skill Candidate Selector。
- 现有参数抽取。
- 现有维度识别。
- 现有 Plan 生成规则。
- 现有 Script 选择。
- 现有执行器。
- 现有 Clarification / Ask 流程。
- 现有 Pending Continuation。
- 现有 Snapshot 行为。
- 现有 ReAct Tool Calling。
- 现有 SSE 流式返回。
- 现有 v1/v2 路由行为，除非有明确、经验证的必要修改。

不得因 CRCR：

- 降低原有 `planMulti()` 的可达性。
- 将多个 Skill 强制合并为一个 Skill。
- 删除可支持的 Multi-Plan。
- 仅因参数数量较多而拒绝 Direct。
- 仅因维度较多而拒绝 Direct。
- 修改现有 Plan 的参数值。
- 修改现有 Plan 的执行顺序，除非现有机制本身已定义。
- 破坏现有 Clarification 交互。
- 引入不必要的额外 LLM 调用。

---

## 5. 正式路由顺序与 Ask Plan 优先规则

> **Revised 2026-11-24**：本节中「CRCR Guard 风险判定（DIRECT_ALLOWED / YIELD_REACT）」环节在主路径（`NEW_REQUEST`）上已被 Rule-Based Router 分类取代（§16，含 §5.10 Direct Admission Contract）；§5.5–5.7 的 Executable Plan 风险判定语义仅在 §7.5 追问层 Guard（`LEGACY_FOLLOWUP`）范围内继续有效。§5.1–5.4 的 Ask Plan 优先、纯 Ask 轮零介入、混合轮语义**原样保留**——它们约束的是既有 Plan 机制与 Ask/Clarification 流程，与 Router 分层不冲突。

本节为本次新增的关键决策，属于强制契约。

### 5.1 路由决策顺序

CRCR 必须遵循以下逻辑顺序，不得将 Guard 放到既有 Ask/Clarification 机制之前。

```text
用户原始请求
    │
    ▼
既有 Pending / Continuation 检查
    │
    ├── 有效的 Pending Continuation
    │       │
    │       ▼
    │   既有续问/参数补充处理
    │   Guard 不介入
    │
    └── 非有效 Pending Continuation
            │
            ▼
    既有 Direct Plan 生成机制
    planSingle() / planMulti()
            │
            ▼
    识别 Plan 集合构成（仅 Ask / 仅 Executable / 混合）
            │
            ├── 仅 Ask Plan（纯 Ask 轮）
            │       │
            │       ▼
            │   Guard 不判定（零介入）
            │   交由既有 Ask / Clarification 流程
            │
            ├── 仅 Executable Plan（纯可执行轮）
            │       │
            │       ▼
            │   CRCR Guard 风险判定
            │       ├── DIRECT_ALLOWED → 既有 Direct 执行
            │       └── YIELD_REACT → 整体原始请求进入 ReAct
            │
            └── Ask + Executable 混合轮
                    │
                    ▼
            Ask Plan 本身豁免判定
            CRCR Guard 基于【完整原始请求 + 完整 Plan 集合】
            对 Executable Plan 进行风险判定
                    │
          ┌─────────┴──────────┐
          ▼                    ▼
   DIRECT_ALLOWED          YIELD_REACT
          │                    │
          ▼                    ▼
  既有混合轮 Legacy 语义    整体原始请求进入 ReAct
  (Executable 按提及序      不执行任何 Direct Plan
   执行, Ask 文本并入       不下发任何 Ask 文本
   执行后追加, §5.6)        (§5.6)
```

### 5.2 Ask Plan 定义

Ask Plan 是由既有 Plan/Skill 机制产生的，需要用户补充参数、澄清条件或确认信息的 Plan。

Ask Plan 不是可执行分析任务。

它的目标是推进请求至可执行状态，而不是立即执行分析。

### 5.3 Ask Plan 优先级规则

当现有 Plan 机制产生 Ask Plan，且既有逻辑判定该 Ask Plan 应进入 Clarification 时：

- 纯 Ask Plan 轮次（集合中无 Executable Plan）整体绕过 CRCR Guard。
- 混合轮次中 Ask Plan 本身豁免 Guard 判定，但 Executable Plan 仍须接受 Guard 风险判定（§5.6）。
- Ask Plan 本身不作为 Guard 复合请求检测的判定对象；混合轮中其携带的目标信息作为 Executable Plan 判定依据（§5.5）。
- Ask Plan 本身不作为 Guard Residual 检测的判定对象；混合轮中同理（§5.5）。
- Ask Plan 不参与 Guard 的 Executable Plan Expressibility 判定。
- Ask Plan 不得被 Guard 判定为 `PARAMETER_AMBIGUITY` 并强行 Yield ReAct。
- Ask Plan 的存在不得使 Executable Plan 自动免于 Guard 风险判定。
- Ask Plan 必须沿用现有 Direct/Ask/Clarification 流程。
- 不允许 Guard 重新实现参数澄清。
- 不允许 Guard 覆盖既有 Ask Plan 的参数缺失语义。
- 不允许因 Ask Plan 而触发不必要的 ReAct LLM 调用。

### 5.4 Ask Plan 不等于请求已完成

Ask Plan 轮次的「进入既有 Ask/Clarification 流程」语义仅表示：

> 请求进入既有 Direct Ask/Clarification 流程是合法的，Guard 不应干预（纯 Ask 轮 Guard 不判定，不输出 DIRECT_ALLOWED 裁决，§5.6 情形 C）。

它不代表：

- 请求已经执行。
- 请求已经完成。
- 参数已经充分。
- 用户的全部目标已经覆盖。
- 请求一定是单目标。
- 后续执行一定成功。

### 5.5 Guard 仅对 Executable Plan 判定

Guard 输入必须明确区分：

- 原始 Request。
- Ask Plan。
- Executable Plan。
- Plan Generation 状态。
- Pending Continuation 状态。

Guard 的复合、残余、请求风险判定仅针对可执行 Plan，但判定依据必须基于完整上下文：

- **判定对象**：可执行 Plan 集合（Ask Plan 不作为判定对象）。
- **判定依据**：完整原始请求（经 §9.3 规范化后的分析副本）+ 完整 Plan 集合（含 Ask Plan 的存在性与内容），不得只分析可执行 Plan 的局部参数或局部文本。

这一区分是 CR-02 混合轮判定的核心约束：Guard 不判定 Ask Plan 是否应执行，但必须把 Ask Plan 携带的未承接目标信息作为判定输入。

**禁止将 Ask Plan 的参数缺失视为 Guard 的参数歧义。**

### 5.6 Ask Plan 与混合 Plan 的处理

混合轮次（同一轮次中同时存在 Ask Plan 与 Executable Plan）仅存在于 `multi.enabled=true` 的多 Skill 直接执行路径（planMulti），当前默认关闭。Guard 对混合轮次的判定与行为必须遵循以下三种情形：

**情形 A — 混合轮次 + Guard 判定 `DIRECT_ALLOWED`：**

严格保留既有 Legacy 混合执行行为，Guard 不改变其语义：

1. Executable Plan 按原有提及顺序串行执行。
2. Ask Plan 不执行（不发起反问、不写 Pending）。
3. Ask 文本在 Executable Plan 全部执行完成后追加到回复末尾。

Guard 此时的裁决含义是：以完整原始请求 + 完整 Plan 集合为依据，判定可执行 Plan 集合未遗漏请求目标、无未解释残余，可承接本轮请求。

**情形 B — 混合轮次 + Guard 判定 `YIELD_REACT`：**

必须执行 Whole-Request Fallback（第 11 节）：

1. 不执行任何 Executable Plan（包括已通过独立判定的 Plan）。
2. 不发起任何 Ask / Clarification，不写入任何 Pending 状态。
3. Ask Plan 文本不得作为 Direct 澄清结果追加。
4. 整轮按 Legacy ReAct 路径处理原始请求文本。
5. 本轮 `Yield=不执行、不下发 Ask`。

**情形 C — 纯 Ask Plan 轮次（无 Executable Plan）：**

整轮属于既有反问机制，Guard 不进行任何风险判定，不输出裁决，不计入 Guard 评估分母（第 13 节、第 15 节）。Ask Plan 本身豁免判定，但其豁免不得延伸到同轮 Executable Plan。

**禁止事项：**

- 不得由 Guard 自行发明混合 Plan 的优先级或执行规则；混合轮 DIRECT_ALLOWED 下的执行顺序语义完全由既有 Legacy 行为定义。
- Ask Plan 的存在不得使同轮 Executable Plan 自动免于 Guard 风险判定。
- YIELD_REACT 下不得部分执行可执行 Plan 后再让其余目标走 ReAct。

### 5.7 混合轮次完整决策表

以下决策表是 §5.1、§5.3、§5.6 的汇总视图，Guard 实现必须与其完全一致：

| # | 轮次构成 | Guard 模式 | Guard 裁决 | 行为 |
|---|---|---|---|---|
| 1 | 仅 Ask Plan | OFF / SHADOW / ENFORCEMENT | 不判定 | 整轮走既有反问机制，Guard 零介入，不计入分母 |
| 2 | 仅 Executable Plan，允许 | OFF | 不判定 | Legacy 直接执行 |
| 3 | 仅 Executable Plan，允许 | SHADOW | DIRECT_ALLOWED（旁路记录） | Legacy 直接执行 |
| 4 | 仅 Executable Plan，允许 | ENFORCEMENT | DIRECT_ALLOWED | Legacy 直接执行 |
| 5 | 仅 Executable Plan，拒绝 | SHADOW | YIELD_REACT（旁路记录） | Legacy 直接执行（Shadow 不改变行为） |
| 6 | 仅 Executable Plan，拒绝 | ENFORCEMENT | YIELD_REACT | 整轮 Yield 转 ReAct，不执行任何 Plan |
| 7 | Ask + Executable 混合，允许 | SHADOW / ENFORCEMENT | DIRECT_ALLOWED（仅对 Executable） | Ask 豁免；Executable 按提及序执行，Ask 文本执行后追加 |
| 8 | Ask + Executable 混合，拒绝 | SHADOW | YIELD_REACT（旁路记录） | Legacy 混合行为照常（Shadow 不改变行为） |
| 9 | Ask + Executable 混合，拒绝 | ENFORCEMENT | YIELD_REACT | 整轮 Yield 转 ReAct：不执行、不下发 Ask、不写 Pending |
| 10 | 无任何 Plan | OFF / SHADOW / ENFORCEMENT | 不判定 | 走既有无 Plan 分支行为，Guard 零介入 |
| 11 | 有效 Pending Continuation 命中 | OFF / SHADOW / ENFORCEMENT | 不判定（Pending 优先，§6） | 走既有 Pending 续问路径 |
| 12 | Guard 关闭（运行时切 OFF，§12.5） | OFF | 不判定 | 完全 Legacy 路由，与 Guard 未部署等价 |
| 13 | LEGACY_FOLLOWUP（真实进入 Follow-up Planner，§6.2） | SHADOW / ENFORCEMENT | 按 §7.5 判定后映射至第 2-9 行 | R3 无合法 Plan 时走既有 ReAct 路径；其余行为与映射行完全一致（§7.5） |

约束：

- 第 5、8 行是 Shadow 旁路语义：Shadow 记录假想的 YIELD_REACT 但不改变任何实际行为。
- 第 9 行是 CR-02 修订的核心行为：混合轮拒绝时 Whole-Request Yield，Ask 文本不得追加。
- 任何行均不得产生「部分执行 + 部分反问」的混合终态。
- 第 13 行（LEGACY_FOLLOWUP）经 §7.5 判定后必须落回第 2-9 行的既有行为语义，不得产生新的终态类别；R3/R4/R5 的特殊裁决仅改变是否 Yield 与原因码，不改变 Yield 后的行为契约（§11）。

### 5.8 Guard 插入点与共享 Executor 约束（Amended 2026-11-24 — Dual Endpoint Protection）

以下约束来自已验证的代码事实（Contract-to-Code 审计），是 Phase 1A 实现的强制插入契约：

1. **双判定入口，单一 Guard 核心**：Guard 核心逻辑唯一，挂接于两个服务层 planAll 调用点之后——v2（V2ChatStreamServiceImpl 中 planAll 返回处，当前 :458-461）与 v1（ChatStreamServiceImpl 中 planAll 返回处，当前 :499）。禁止第三套调用点，禁止在两端点各写一套判定逻辑。
2. **共享 Executor 事实**：v1 与 v2 共享同一个 `DirectSkillExecutor` 单例 bean（V2SkillConfig :209），planAll 仅有 v2（:461）与 v1（:499）两个调用点。Guard 位于服务层而非 Executor 内部；禁止将 Guard 判定塞进共享 `DirectSkillExecutor`，禁止修改或替换其既有 Multi-Skill 规划与执行能力。
3. **判定时机**：Guard 必须在 planAll 返回后、任何脚本执行/工具调用/参数下发之前完成判定；ENFORCEMENT 下 YIELD_REACT 必须保证零执行副作用。两端点同此约束。
4. **dimensionState 写点后移**：当前 dimensionState 写点位于 planAll 之前/同处（V2ChatStreamServiceImpl :465），Guard 引入后必须将其后移至 DIRECT_ALLOWED 确认之后，避免 YIELD_REACT 轮留下维度状态污染。v1 侧对应写点在 Phase 1A-0 排查后同此约束。
5. **Yield 落地路径**：Guard Yield = 返回空 Plan 列表，复用既有 ReAct 分支（v2：V2ChatStreamServiceImpl :504-525），userMsg 由原始请求文本构造（:351-353）；consumeClarification（:340-344）在 planAll 之前完成别名改写，属于「原始请求」定义的一部分（§9.3）。
6. **Pending 不变式联动**：Guard 在 planAll 之后介入时，planAll 内部的 pending 写入⟺ask plan 存在不变式（§6）已成立，因此 Guard Yield（整轮不采纳任何 Plan）不会遗留孤儿 Pending（§6 P2）。两端点各自成立，不得共享 Pending 槽。
7. **端点隔离（替代原 v1 冻结条款）**：v1 与 v2 保留各自独立的处理链、SSE 协议与端点兼容性要求；共享 Guard 不得引入跨端点状态泄漏或行为耦合；Guard 指标带端点维度（§15.5）。

**v1 接入实施前置验证条件（Phase 1A-0 必须逐项确认并出具证据，未确认前禁止实施 v1 侧接入）：**

1. **v1 Yield 落地路径存在性（最高优先级）**：v1 `planAll` 返回空 Plan 列表时的既有分支行为必须验证——若 v1 存在等价 ReAct fallback 分支则复用；若不存在，Yield 在 v1 上会退化为「无输出」，必须先报告并设计最小 v1 侧路由改造，经确认后实施。
2. **v1 SSE 兼容性**：内网前端对 v1 反问轮有「纯一次性 text 事件」硬约束（既有 `SkillFlowChatRouter.completed()` 先例）；Guard 在 v1 上的 Yield 与 DIRECT_ALLOWED 均不得破坏该协议，必须有 SSE 兼容回归测试。
3. **v1 侧状态写点排查**：v1 链路中的 dimensionState 写点、pending 写入点、Snapshot 写入点相对 Guard 判定位置的先后关系逐点排查，凡先于 Guard 判定的写点按本节第 4 条与 §5.9 同等约束处理。
4. **v1 Golden 覆盖**：§14 J 组与混合轮/Pending/模式组用例至少在 service 层对 v1 与 v2 各执行一遍。

### 5.9 Direct Execution History Invariant — Direct 成功执行历史不变量

**已验证代码事实（只读审计）**：既有 Follow-up Planner（`planFollowupDirect`）在规划阶段成功路径上调用 `recordLastExec` 更新 `lastExecStore`（快照 question/skill/scriptId/params），该写入发生在服务层 Guard 判定之前。由此产生的风险必须作为 Phase 1A 强制实施约束，不得降级为普通缺陷：

1. 原有成功 Direct Snapshot 尚未被 Guard 判定；
2. Follow-up Planner 生成候选 Plan；
3. 规划阶段提前写入 Snapshot；
4. 后续 Guard 判定 `YIELD_REACT`；
5. 候选 Follow-up Plan 实际没有执行；
6. 但原有成功 Snapshot 已被覆盖；
7. 下一轮 Follow-up 可能继承一个从未成功执行过的任务。

**不变量规则：**

1. Plan 生成成功不等于 Direct 执行成功。
2. Guard `DIRECT_ALLOWED` 不等于 Direct 执行成功。
3. 只有满足既有 Direct 成功标准的实际执行，才能更新成功执行历史。
4. 规划阶段只能构造候选 Snapshot，不得提交为成功执行历史。
5. Guard `YIELD_REACT` 不得提交候选 Follow-up Snapshot。
6. Guard `YIELD_REACT` 必须保留此前最后一次成功 Direct Snapshot。
7. Direct 执行失败不得把当前轮次记录为成功 Direct 历史。
8. Direct 执行部分失败时，不得将失败结果伪装成成功历史。
9. Pending Continuation 必须遵循既有 Pending 语义，不得因绕过 Guard 而绕过成功执行历史规则。
10. ReAct 执行不自动更新 Direct Snapshot，除非未来另行设计并通过独立契约批准。
11. Snapshot 的成功判定必须复用现有 Direct 执行成功标准，不得创造与现有执行器冲突的新标准。
12. Snapshot 更新必须与实际执行结果绑定，不能仅与 Plan 生成、参数合并或 Guard 判定绑定。

**Snapshot 状态转移表：**

| 场景 | 是否允许生成候选 Snapshot | 是否提交成功 Snapshot | 原有成功 Snapshot |
|---|---|---|---|
| NEW_REQUEST 规划完成，尚未执行 | 可以 | 不允许 | 保留 |
| NEW_REQUEST Guard Direct Allowed，执行成功 | 可以 | 允许 | 替换为本次成功结果 |
| NEW_REQUEST Guard Yield | 可以 | 不允许 | 保留 |
| LEGACY_FOLLOWUP 规划完成，尚未 Guard | 可以 | 不允许 | 保留 |
| LEGACY_FOLLOWUP Guard Direct Allowed，执行成功 | 可以 | 允许 | 替换为本次成功结果 |
| LEGACY_FOLLOWUP Guard Yield | 可以 | 不允许 | **必须保留** |
| Direct 执行失败 | 可以 | 不允许 | 保留 |
| Direct 部分执行失败 | 可以 | 不允许提交为整体成功 | 保留 |
| PENDING_CONTINUATION 尚未完成执行 | 可以 | 不允许 | 保留 |
| PENDING_CONTINUATION 完成且 Direct 执行成功 | 可以 | 按既有成功标准允许 | 替换为本次成功结果 |
| PENDING_CONTINUATION 失败 | 可以 | 不允许 | 保留 |
| ReAct 执行 | 不适用 | 不允许自动提交 | 保留 |
| Guard Shadow | 可以 | 不因 Shadow 判定而提交 | 由实际 Legacy 执行结果决定 |

**Candidate Snapshot 与 Committed Successful Snapshot 的分离：**

- **Candidate Snapshot**：规划阶段生成的候选执行上下文；可用于 Guard 评估；不代表任务已执行；不得覆盖成功历史；不得被下一轮当作最近一次成功 Direct 执行。
- **Committed Successful Snapshot**：由满足现有成功标准的 Direct 执行结果产生；只有执行成功后才允许提交；是后续 Legacy Follow-up 继承的可信历史来源。

Phase 1A 必须实现二者的生命周期隔离。不得仅通过给现有 `recordLastExec` 增加一个布尔参数就在没有状态语义和测试证明的情况下宣称完成隔离。

**多 Plan 成功标准前置问题**：现有系统对多 Plan 轮次的整体成功标准尚未明确（多执行轮存在逐 plan 成功/失败分支）；Phase 1A 不得擅自将「部分 Plan 成功」认定为整体成功，必须先明确该标准作为实施前置条件。

**连续多轮污染测试（Phase 1A 强制验收）：**

1. Turn 1：执行 Direct 任务并成功，产生 Snapshot S1。
2. Turn 2：用户提出 Follow-up 请求。
3. Follow-up Planner 产生候选 Plan 和 Candidate Snapshot S2。
4. Context-Aware Guard 判定 `YIELD_REACT`。
5. Turn 2 不执行 Direct，不提交 S2。
6. Turn 3：用户再次提出依赖历史上下文的 Follow-up。
7. 系统必须仍然以 S1 为历史成功上下文，而不是 S2。

必须断言：S1 没有被覆盖；S2 没有成为成功历史；Turn 2 没有被伪装成 Direct 成功；Turn 3 不会继承未执行的 Turn 2 候选任务；ReAct 执行本身不会自动覆盖 Direct Snapshot。

---

### 5.10 Direct Admission Contract — Rule Router 准入（Revised 2026-11-24）

**Direct Fast Path 只对 Router 规则确认为简单单问题的请求开放（§16.1）。**

以下事实**均不构成**「请求属于简单单问题」的证据，不得据此放行 Fast Path：

- Skill 命中（单个或多个）。
- 参数抽取成功或参数完整。
- Script 存在或可执行。
- Script 执行成功。
- 返回非空结果。
- Plan 数量、参数数量、维度数量本身。

`RULE_UNCERTAIN` 的请求不得进入 Fast Path，必须进入 Mode B（Direct Probe → Evidence-Augmented Agent，§16.2/§16.3）。规则冲突或 Router 评估异常按 fail-closed 处理为 Uncertain（§13、§16.1）。

既有 Plan 机制（`planSingle()` / `planMulti()`）、Ask Plan 优先（§5.1–5.4）、Pending（§6）语义不变；Router 分类不得改变这些机制的内部行为。

---

## 6. Pending / Continuation 契约

Pending Continuation 属于既有状态机制，必须优先于新 Guard 的普通请求判定。

### 6.1 规则

- 只有现有机制验证为有效的 Pending Continuation 才能 bypass Guard。
- Pending 存在本身不构成绕过授权。
- 过期 Pending 必须按 Legacy 既有行为处理。
- 无效 Pending 不得影响正常请求。
- Guard 不得覆盖 Pending。
- Guard 不得创建新的 Pending 状态模型。
- Guard 不得破坏 Snapshot。
- Guard 不得改变已有 TTL（当前 PENDING_TTL_MS = 5 分钟）。
- Guard 不得引入新的续问循环。
- Guard 不得覆盖用户原始请求。
- Guard 不得污染后续请求的参数或维度。

### 6.2 Plan Origin 显式识别

Guard 输入必须包含显式的 Plan Origin 轮次来源标记。来源判定必须基于确定性状态，禁止基于请求文本特征推断。

**枚举定义与产生条件：**

| Plan Origin | 含义 | 产生条件（唯一合法来源） |
|---|---|---|
| `NEW_REQUEST` | 新请求轮 | 既未成功消费有效 Pending，也未进入既有 Follow-up Planner 分支的正常请求 |
| `PENDING_CONTINUATION` | 有效 Pending 续问轮 | **只能**由成功消费有效 Pending 状态的执行分支（consumePending 命中且上下文合并）明确产生 |
| `LEGACY_FOLLOWUP` | 既有追问层轮次 | **只能**由真实进入既有 Follow-up Planner 分支（`planFollowupDirect` 及其后续演进）的执行路径明确产生 |

**强制规则：**

1. Plan Origin 必须作为规划结果的**显式元数据**传递，不能仅依赖 `List<DirectExecutionPlan>` 的内容反推；**禁止文本推断**——不得根据文本长度、文本关键词、Plan 数量、参数形态或 Snapshot 是否存在来推断 PlanOrigin。
2. `PENDING_CONTINUATION` 与 `LEGACY_FOLLOWUP` 是两个不同枚举值，禁止合并、禁止互转、禁止用一个兜底值同时覆盖两者。
3. Plan Origin 必须写入 Guard 评估记录、Shadow 指标标签与日志（不含隐私内容）。
4. **U-1 已决策为 Option C**：`LEGACY_FOLLOWUP` 轮次接受 Context-Aware Follow-up Guard 判定（§7.5）——不是无条件绕过 Guard，也不是把追问短文本当作独立新请求做普通判定。
5. Plan Origin 标记机制属于 Phase 1A 交付物（§22），当前代码中不存在该标记，不得在契约或文档中描述其为现有能力。
6. Guard 不得依据 Plan Origin 差异化放宽判定标准；Plan Origin 仅用于路由分派（§7.5 R1-R8）、指标归类与豁免边界控制（豁免边界=R1：仅 PENDING_CONTINUATION 整体绕过）。
7. 双 Ask 单 Pending 的现状约束（同一会话同一时刻仅一个 Pending 槽位）不在 Phase 1A 解决范围内，Plan Origin 机制不得依赖或改变该现状。
8. Plan Origin 标记的推导必须发生在 consumeClarification（别名改写）之后，与「原始请求」边界（§9.3）一致。
9. v1 与 v2 均使用携带 PlanOrigin 的规划结果供 Guard 使用（Amended 2026-11-24：v1 不再豁免）；PlanOrigin 判定语义与枚举在两端点完全一致；Guard 仍然位于服务层，不得塞进 v1/v2 共用的 `DirectSkillExecutor` 执行入口（§5.8）。

**规划结果载体（概念模型，仅为契约接口语义示例，本轮不新增 Java 代码）：**

```java
enum PlanOrigin {
    NEW_REQUEST,
    PENDING_CONTINUATION,
    LEGACY_FOLLOWUP
}

record DirectPlanningResult(
    List<DirectExecutionPlan> plans,
    PlanOrigin origin
) {}
```

### 6.3 Pending 与 Ask / Follow-up 的边界

**Pending Continuation：**

- 有效 Pending Continuation 命中的轮次（Plan Origin = `PENDING_CONTINUATION`）**整体绕过 Guard**（§5.7 第 11 行）：Pending 是既有状态机制对已反问范围的承接，走既有续问路径，不计入 Guard 评估分母（§13.3）。
- Pending 命中轮无论产出 Executable Plan 还是仅产出 Ask Plan，均按上述规则绕过；其合并后的 Pending 上下文快照随轮次记录，供 Shadow 指标归类与审计使用。
- 不得因为补充参数中出现某个新词，就把 Pending Continuation 擅自重新解释为普通 Follow-up 或新请求；Pending 回答中疑似新增目标语义的风险属于既有消费语义的已知限制，Phase 1A 不解决（后续阶段约束，见 §7.5 R1 注记）。
- Pending 过期、缺失、会话不匹配或消费失败时，**不得伪造 Pending Continuation 身份**；保持既有 Pending 生命周期与失败行为（§6.4 A2/A4）。
- Pending Continuation 的优先级高于 Legacy Follow-up 识别（consumePending 在 planAll 最前，命中即返回），但**只有真实成功消费 Pending 后才能享受该绕过规则**。

**Legacy Follow-up：**

- 没有成功消费 Pending 的轮次，若真实进入既有 Follow-up Planner 分支，Plan Origin = `LEGACY_FOLLOWUP`，**必须接受 Context-Aware Follow-up Guard 判定**（§7.5），不得因为文本较短就无条件绕过 Guard。
- 过期/无效 Pending 未命中的轮次不得一律按 NEW_REQUEST 处理：按其真实分支归属标记 origin（selector 命中 → `NEW_REQUEST`；进入 Follow-up Planner → `LEGACY_FOLLOWUP`），再走 §5.7 决策表与 §7.5 对应规则。

**Ask 边界：**

- Guard 判定 YIELD_REACT 的轮次不得写入任何 Pending（§5.6 情形 B）；既有 planAll 内部的 pending 写入发生在 Guard 之前，但 Yield 时整轮 Plan 集合不被采纳，pending 写入必须由服务层在 Yield 分支中清除（§6.4 P2）。

### 6.4 Pending 写入不变式（CR-05）

以下不变式是对既有代码行为的实现级约束，必须由测试固定，属于实现不变式而非架构自动保证：

**P 系列（写入侧）：**

- **P1**：`pending.put` 发生 ⟺ 本次 planAll 返回的 Plan 列表中存在至少一个 Ask Plan。已验证的四个写入点（缺维度 :1053、person 反问 :857、歧义时间锚 :1273/:1302）均满足此不变式。
- **P2**：Guard Yield（ENFORCEMENT 下 YIELD_REACT 采纳）时，本轮 planAll 已写入的 pending 必须被清除，不得遗留孤儿 Pending 影响下一轮。
- **P3**：pending 键为 `userId:conversationId`（sessionKey），Guard 不得引入第二套键或第二套存储。

**A 系列（消费侧）：**

- **A1**：consumePending 在 planAll 最前执行（:573-578、:2065-2120），命中即消费并合并上下文；消费成功 ⟹ 本轮 Plan Origin = `PENDING_CONTINUATION`。
- **A2**：consumePending 未命中（过期/不存在/键不匹配）⟹ 本轮 Plan Origin = `NEW_REQUEST`，既有 Legacy 行为不变。
- **A3**：pending 消费只影响参数补全，不得改变本轮请求的目标集合；Guard 判定依据中的请求目标以本轮文本 ∪ Pending 上下文为准。
- **A4**：TTL 过期的 Pending 消费失败不得产生任何 Plan Origin 标记残留。
- **A5**：任何 Guard 分支（含异常分支）不得创建、修改或延长 Pending 生命周期。

**不变式测试要求：**

1. P1 必须由单测覆盖全部四个写入点：每个写入点断言「写入后返回列表必含 Ask Plan」与「返回列表含 Ask Plan 且非 Yield 场景必有写入」两个方向。
2. P2 必须由单测覆盖：构造混合轮 YIELD_REACT，断言 pending Map 中该 sessionKey 为空。
3. A1/A2 必须由单测覆盖：命中/未命中两分支下 Plan Origin 标记值正确。
4. P3/A4/A5 由既有 TTL 与键构造测试覆盖，Guard 相关新增测试不得改动这些断言。

### Golden Cases

| Case | 用户行为 | 期望 |
|---|---|---|
| E1 | 首次请求缺必填参数 | Ask Plan / 既有反问 |
| E2 | 回复“开发一部” | Pending Continuation |
| E3 | 回复“最近三个月” | Pending Continuation |
| E4 | 有效 Pending + 无害连接词 | 既有续问 |
| E5 | Pending 过期后回复 | Legacy Expiration Behavior |

所有 Case 均不得被 Guard 误判为复合请求或直接转 ReAct。

---

## 7. CRCR Guard Contract

> **Revised 2026-11-24 — Superseded（主路径）**：§7.1–7.4 所定义的主路径 CRCR Guard（对 Executable Plan 集合的覆盖风险判定、`DIRECT_ALLOWED` / `YIELD_REACT` 输出、§7.4 Direct Eligibility）已被 §16 Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback 取代，仅作为历史决策记录保留，不再是现役架构。**§7.5 Context-Aware Follow-up Guard（Option C）不受本修订影响，对 `LEGACY_FOLLOWUP` 轮次继续完全有效**；其 R1–R8、原因码、Fail-Closed 与 Snapshot 语义按冻结版执行。§10 中的 Guard 原因码继续服务于 §7.5。

### 7.1 Guard 的职责

Guard 只判断：

> 当前可执行 Direct Plan 集合，是否有充分、可审计的依据被认为能够承接该请求，且未发现额外目标或未解释风险。

Guard 不执行：

- 任务规划。
- Goal Extraction Runtime。
- Goal Scheduling。
- Skill Execution。
- 参数补充。
- Clarification。
- ReAct Tool Calling。
- Coverage Proof。

### 7.2 Guard 输入

建议包含：

- 原始用户请求。
- 规范化的分析副本。
- Executable Plan 集合。
- Plan 选择信息。
- Plan Origin（§6.2，显式轮次来源标记）。
- Ask Plan 集合（作为判定依据的一部分，§5.5；不作为判定对象）。
- 任务语义信号。
- Residual 信息。
- 参数歧义信息。
- 现有 Direct 路径状态。
- Ask/Pending 状态（用于保护边界，不作为执行目标）。

### 7.3 Guard 输出

Guard 必须输出明确、结构化、可测试的决策：

- `DIRECT_ALLOWED`
- `YIELD_REACT`

并提供：

- Decision。
- Reason Code。
- Matched Signals。
- Residual Classification。
- Executable Plan Summary。
- Guard Version。
- Feature Mode。
- Evaluation Status。

Reason Code 必须是实际参与决策的结构化信息，不得仅用于日志装饰。

### 7.4 Direct Eligibility

只有满足以下条件才允许 Direct：

- 有有效的可执行 Plan。
- 既有 Plan 路径本身合法。
- 请求分析目标没有明显未解释的额外目标。
- 没有危险的复合请求信号。
- 不存在未解释的任务语义 Residual。
- 不存在无法合理解释的请求结构。
- 不存在无法安全处理的参数歧义。
- 现有 Direct Gates 通过。
- Guard 正常完成判定。

Ask Plan 不作为判定对象（§5.5），但完整原始请求与完整 Plan 集合（含 Ask Plan）是此判定的必要依据（§5.5、§5.6）；纯 Ask 轮次整体不进入此判定（§5.6 情形 C）。

### 7.5 Context-Aware Follow-up Guard（Option C — U-1 决策）

**核心原则：**

> LEGACY_FOLLOWUP 不是无条件绕过 Guard，也不是把当前短文本当作独立的新请求进行普通 Guard 判定，而是基于当前请求、此前成功的 Direct 执行上下文、当前参数变化、当前 Plan 集合和新增目标信号进行上下文感知判定。

- 保留原有 Direct Skill Follow-up 快速路径：当 Follow-up 请求只是对原任务进行合法的参数收窄或修改，且 Follow-up Planner 已产生合法可执行 Plan，同时 Guard 能确认没有新增或替换分析目标时，允许 `DIRECT_ALLOWED`。
- 当请求引入新的分析目标、替换原分析任务，或现有 Plan 无法表达当前请求时，整个原始请求交给 ReAct。
- 不得采用 Partial Direct + Residual ReAct。
- 不得为了提高 Direct 命中率而静默丢弃新增目标。

**判定规则 R1-R8：**

**R1 — Pending Continuation 整体绕过。** 成功消费有效 Pending 后：PlanOrigin = `PENDING_CONTINUATION`；本轮不进入 Context-Aware Follow-up Guard；保持原有 Pending 参数补齐和确认流程；不得将 Pending Continuation 与普通 Follow-up 混为一谈（§6.3）。注记：Pending 回答中疑似新增目标语义不在本轮判定范围，属已知限制（§6.3）。

**R2 — Pure Ask Plan 例外。** 纯 Ask Plan 保持既有澄清行为：不因 Ask 本身触发新增分析目标判断；不将 Ask Plan 当作已经执行的 Direct 任务；不得因 Guard 处理而产生孤立 Pending；保持既有 Ask/Pending 对应关系。Mixed Ask + Executable 的既有契约（§5.6、§5.7）仍然有效：Ask 本身不作为新增分析目标；Executable Plan 仍接受适用判定；一旦整体 Yield，整个请求交给 ReAct，不执行任何 Direct Plan，也不输出孤立 Ask 内容；DIRECT_ALLOWED 时保留既定 Mixed Plan 行为。

**R3 — 无新增目标的合法 Follow-up 可以 Direct（有前置条件）。** 只有同时满足以下条件，才允许 `DIRECT_ALLOWED`：

1. PlanOrigin 明确为 `LEGACY_FOLLOWUP`；
2. 存在有效的历史成功 Direct 上下文（Committed Successful Snapshot，§5.9）；
3. 当前 Follow-up Planner 已产生合法、可执行的 Plan；
4. 当前请求属于对既有任务的参数收窄、参数修改或合法维度选择；
5. 没有识别到新增分析目标；
6. 没有识别到任务替换信号；
7. 当前 Plan 能够表达原任务在当前参数条件下的执行语义；
8. Guard 所需上下文完整（§7.5 Context 模型）。

**Guard 不能凭空创建 Direct Plan。** 「给我看看」「结果按表格展示」类请求如果既有 Follow-up Planner 没有产生合法 Plan（既有行为：selector 空 + C3 无维度信号 → 回退 LLM），必须保持原有 ReAct 路径，不得因为没有新增分析目标就直接判定为 `DIRECT_ALLOWED`。「那开发一部呢」「改成北京测试部」「改成最近一年」只有在 Follow-up Planner 能产生合法可执行 Plan、且其他 Guard 条件通过时才允许 Direct。

**R4 — 新增目标必须有语义覆盖证据。** 不能把参数变化等同于分析目标覆盖。必须区分：

> **Amended-2 2026-11-24**：本条由附录《Objective Coverage & Fulfillment Guard Contract》（P0 冻结）实施细化。R4 的「语义覆盖证据」要求升级为完整的目标覆盖判定模型：请求目标分解（区分输入实体与待发现输出实体——待发现的输出实体不得误判为缺失输入参数）、覆盖三态 COMPLETE/INCOMPLETE/UNKNOWN（UNKNOWN 必须按不覆盖处理）、能力充分性判定（Skill 名称/关键词/Plan 命中本身不构成能力证据）、全请求整体评估与整轮让位原子性（§6 Whole-Request Yield，禁止部分 Direct）。原因码与验收场景见 §10.1 / §14 K 组（G-CTX-COV-01）。R4 判定边界不变：无法建立可靠语义覆盖证据时，不得推断为已覆盖、不得静默丢弃、必须整体 `YIELD_REACT`。

- **参数/过滤条件证据**：department、region、timeRange、person、其他筛选、分组或范围参数。
- **分析操作语义证据**：趋势分析、排名、Top-N、异常检测、原因解释、预测、比较、其他独立分析操作。

「再分析月度趋势」即使 Plan 中存在 `timeRange` 参数，也不能据此证明已经执行趋势分析；「只看杭州开发一部，并找出缺陷最多的人」即使 Plan 中成功更新了 department 参数，也不能据此证明已经完成了人员排名。新增目标只有在当前 Plan 的 Skill 能力、任务语义和参数组合能够明确表达并执行该目标时，才能认定为已覆盖。无法建立可靠语义覆盖证据时：不得推断为已覆盖、不得静默丢弃、必须整体 `YIELD_REACT`。覆盖证据评估包括：① 当前请求中的目标信号；② 历史任务目标；③ 当前 Plan 的 Skill 能力；④ 当前 Plan 的任务语义；⑤ 当前参数变化；⑥ 目标与 Plan 之间的明确映射关系——**其中第 ⑤ 项不能单独作为第 ⑥ 项的证明**。

**R5 — 任务替换必须单独识别。** 任务替换与新增目标不是同一种情况。「不看缺陷密度了，改为分析月度趋势」「不分析销售额，改为分析利润」「换成异常检测」「不要原来的分析了，改为排名」可能不是在原任务上增加目标，而是要求替换原任务。既有 Follow-up Plan 不能明确表达新的替换目标时：整体 Yield ReAct、不执行原 Direct Plan、不允许继续使用旧 Skill 伪装成完成了新任务。使用独立原因码 `FOLLOWUP_TASK_REPLACEMENT`（§10.1）。替换词汇识别**不能仅依赖既有 C4b 排除词表**——例如「不看」与「不要」不能假定为同一个既有检测结果，Guard 必须建立独立的替换信号词表。

**R6 — 上下文缺失必须 Fail-Closed。** 出现以下任一情况时，不得擅自继承参数或推断历史任务：Snapshot 不存在、Snapshot 过期、Snapshot 属于其他 conversation、Snapshot 属于其他 user、历史 Skill 已不可用、PlanOrigin 缺失或非法、关键上下文无法恢复、Context Assembly 失败、Guard 无法建立当前请求与历史任务之间的可靠关系。处理原则：不得伪造历史参数；不得静默回退为 Direct；不得使用不完整上下文证明新增目标已覆盖；按契约规定安全转入 ReAct 或既有安全澄清路径；记录对应 Guard 原因码和异常指标。

**R7 — 多 Plan 边界。** Phase 1A 不引入新的多 Plan 机制：保留现有 `planMulti()` / `planSingle()` 行为；不因为 Plan 数量大于 1 就自动 Yield；已有合法多 Plan 且能够表达请求时，仍可按既定规则 Direct；Legacy Follow-up 当前只产生一个 Plan，不得扩展为同一 Skill 多实例；Mixed Ask + Executable 遵循既有契约；不新增多 Pending。

**R8 — Shadow、Enforcement 和异常边界。** 与 §12、§13、§15 保持一致：区分 Guard 正常 Yield、Guard 评估异常、Guard 被关闭、Shadow 判定、Enforcement 实际路由、人工回滚六类语义。Shadow 只记录判定、不改变实际路由、不产生新的 Direct/ReAct 执行副作用、不影响 Pending/Snapshot/dimensionState（Guard 引入的部分）。Enforcement 下 `DIRECT_ALLOWED` 才能进入 Direct；`YIELD_REACT` 整体进入 ReAct；评估异常 Fail-Closed；不得出现部分 Direct 后再整体 ReAct。`GUARD_DISABLED` 不属于异常分母；`GUARD_EVALUATION_FAILURE` 计入异常率分子和分母；正常 `YIELD_REACT` 不属于异常。H7 阈值规则原样适用：异常率严格小于 0.5%（等于 0.5% 亦 BLOCKED）；可复现的系统性异常单独阻断；不得为 Follow-up 场景单独创造更宽松的异常阈值。

**判定表：**

| 条件 | 预期结果 |
|---|---|
| Pending Continuation 且成功消费 | Bypass（R1） |
| Pure Ask Plan | 保留既有 Ask 流程（R2） |
| Legacy Follow-up 有有效历史、合法 Plan、纯参数收窄、无新增目标 | DIRECT_ALLOWED（R3） |
| Legacy Follow-up 有新增目标且 Plan 无明确语义覆盖证据 | YIELD_REACT（R4） |
| Legacy Follow-up 有任务替换信号且 Plan 无法表达替换目标 | YIELD_REACT（R5，`FOLLOWUP_TASK_REPLACEMENT`） |
| Follow-up Planner 未产生合法可执行 Plan | 保持既有 ReAct 路径（R3——Guard 不凭空生成 Plan） |
| 历史上下文缺失或失效 | Fail-Closed（R6） |
| Guard Context Assembly 异常 | Fail-Closed（R6/R8） |
| Guard 评估异常 | Fail-Closed（R8，§13） |
| 多 Plan 合法且表达完整 | 不因 Plan 数量本身 Yield（R7） |

**Guard 输入上下文（概念模型，仅为契约所需信息说明，本轮不实现 Java 类型）：**

```java
record FollowupGuardContext(
    String currentRawRequest,        // 本轮用户真实输入
    String normalizedRequest,        // 现有别名归一化后的文本
    String previousTaskRequest,      // 最近一次成功 Direct 任务的历史请求
    PlanOrigin planOrigin,           // 显式规划来源（§6.2）
    Map<String, Object> inheritedParameters,   // 从可信历史上下文继承的参数
    Map<String, Object> currentParameters,     // 本轮最终候选参数
    List<DirectExecutionPlan> plans,           // 当前规划得到的完整 Plan 集合
    List<String> additionalGoalSignals,        // 当前请求中识别到的新分析目标
    List<String> replacementSignals,           // 任务替换信号
    List<String> residualSignals,              // 不能被当前 Plan 可靠解释的任务语义残留
    boolean historyContextAvailable            // 历史上下文是否完整可信
) {}
```

**判定约束：**

- 不得将历史请求与当前请求简单拼接后直接作为一个新请求进行关键词扫描。
- 必须区分：历史任务目标、当前请求的参数变化、当前请求新增的分析目标、当前请求替换原任务的信号、当前 Plan 真正能够执行的分析语义。
- 不得把参数合并结果本身当作目标覆盖证明（R4）。
- `currentRawRequest` 必须在任何文本归一化之前保留（§9.3）；归一化文本仅作辅助输入；不得因 alias rewrite 丢失用户原始语义；不得通过修改原始请求字符串掩盖新增目标。

---

## 8. Request Signal 识别契约

> **Revised 2026-11-24**：本节信号定义**保留**，角色变更为 **§16.1 Rule-Based Router 规则族（R-U1–R-U5）的输入信号来源**；主路径上不再存在独立的「Guard 风险判定」消费这些信号。信号语义、确定性要求与 §8.2 防过度触发约束原样有效。

Guard 使用确定性模式、规则、结构性启发式方法识别风险。

### 8.1 复合目标信号

可能包含：

- 多个分析操作。
- Additional Goal Signals。
- 任务语义冲突。
- 明显的第二目标。
- 不同分析对象之间的独立任务。
- 需要不同 Skill 或不同执行语义的目标。

示例：

- 分析各组缺陷密度，并展示月度趋势。
- 分析各组缺陷密度，并找出缺陷最多的人。
- 分析缺陷密度，并预测下月情况。
- 分析缺陷情况，并统计销售额。

### 8.2 不应过度触发的信号

以下表达本身不能被视为复合目标：

- 展示结果。
- 给我看看。
- 输出报告。
- 画图。
- 统计一下。
- 帮我分析。
- 按部门、区域、月份、人员等多维分组。

这些表达可能只是单个任务的呈现方式、过滤条件或维度。

### 8.3 任务语义词

以下任务词不能被 indiscriminately stripping：

- 排名。
- 趋势。
- 异常。
- 对比。
- 解释。
- 预测。
- Top N。
- 最大/最小。
- 变化率。
- 相关性。

这些词可能代表独立分析目标，不能作为普通连接词或 Presentation Residual 自动清除。

---

## 9. Residual Detection Contract

> **Revised 2026-11-24 范围修订**：主路径（`NEW_REQUEST`）上独立的 Residual 检测判定不再作为放行/拦截闸门（该职责由 Router fail-closed 分类 + Agent 覆盖判定承接）；本节契约**保留**，继续服务于 §7.5 追问层 Guard（`LEGACY_FOLLOWUP`）的残余检测（R4/R5 语义残余）与规范化文本边界（§9.3 对 Router 同样适用：Router 不得因归一化丢失或改写用户原始语义）。

Residual 是请求中未被现有 Direct Plan 解释的部分。

Residual 仅作为风险信号，不能单独证明覆盖完整。

### 9.1 Residual 分类

至少区分：

- `TASK_RESIDUAL`
- `SEMANTIC_RESIDUAL`
- `PARAMETER_RESIDUAL`
- `PRESENTATION_RESIDUAL`
- `HARMLESS_CONNECTOR`
- `UNKNOWN_RESIDUAL`

### 9.2 处理原则

- Residual 为空不等于请求完整。
- Residual 非空不等于必须 Yield。
- 无害连接词不应自动 Yield。
- Presentation Residual 不应自动 Yield。
- 未解释任务 Residual 必须保守处理。
- 未解释语义 Residual 必须保守处理。
- 不得通过过度字符串剥离来伪造请求已被覆盖。
- Residual 检测不能替代 Request Goal Recognition。

### 9.3 规范化文本

Guard 只能对派生的 normalized copy 操作。

原始请求必须不可变，并继续提供给：

- Skill Selector。
- Plan Builder。
- Parameter Extractor。
- Dimension Extractor。
- Clarification。
- Pending。
- Snapshot。
- ReAct。
- 最终响应上下文。

不得用 Guard 清洗后的文本替换原始请求。

**原始请求边界定义：** 服务层 consumeClarification（别名→标准名改写）发生在 planAll 之前、Guard 之前，属于既有合法改写；Guard 判定依据中的「完整原始请求」以 consumeClarification 之后的文本为准（§5.8 第 5 条）。Plan Origin 标记推导同样以该边界为起点（§6.2 第 8 条）。

---

## 10. Guard Decision Reason Codes

Reason Codes 必须具备明确语义，并在测试与日志中可追溯。

### 10.1 Yield Reason Families

| Reason Code | 含义 |
|---|---|
| `MULTIPLE_OPERATION_SIGNALS` | 识别到多个独立操作信号 |
| `ADDITIONAL_GOAL_SIGNALS` | 识别到额外分析目标 |
| `UNSUPPORTED_ANALYSIS_OPERATION` | 当前 Direct Plan 不支持该分析操作 |
| `UNEXPLAINED_TASK_RESIDUAL` | 存在未解释任务残余 |
| `UNEXPLAINED_SEMANTIC_RESIDUAL` | 存在未解释语义残余 |
| `DIRECT_PLAN_NOT_EXPRESSIBLE` | 请求无法被现有 Direct Plan 充分表达 |
| `FOLLOWUP_TASK_REPLACEMENT` | Legacy Follow-up 轮识别到任务替换信号（§7.5 R5），仅限 `LEGACY_FOLLOWUP` origin 使用 |
| `OBJECTIVE_COVERAGE_INCOMPLETE` | 已识别的请求 Objective 中存在 INCOMPLETE 目标（附录 §3/§5） |
| `CAPABILITY_INADEQUATE` | 合格 Direct Skill 的实际能力不足以达成某 Objective（附录 §4） |
| `CAPABILITY_UNKNOWN` | 现有证据不足以确立某 Objective 的能力覆盖（UNKNOWN ≠ COMPLETE，附录 §3） |
| `OBJECTIVE_NOT_MAPPED` | 某 Objective 与 Plan 集合之间无法建立明确映射关系（附录 §4/§5） |
| `PLAN_SET_INCOMPLETE` | Plan 集合不完整，无法支撑全请求覆盖判定（附录 §5） |
| `CONTEXT_AMBIGUOUS` | 存在未消解的上下文/指代歧义，阻止覆盖判定（附录 §8） |
| `CANDIDATE_PLAN_CONFLICT` | Plan 选择存在冲突 |
| `PARAMETER_AMBIGUITY` | 可执行 Plan 的参数存在无法安全处理的歧义 |
| `UNSUPPORTED_REQUEST_STRUCTURE` | 请求结构无法安全判定 |
| `GUARD_EVALUATION_FAILURE` | Guard 内部异常或无法完成判定 |

`PARAMETER_AMBIGUITY` 仅用于可执行 Plan 的 Guard 判定，**不得用于覆盖既有 Ask Plan 参数缺失/澄清机制**。

### 10.2 Direct Evidence Reasons

| Reason Code | 含义 |
|---|---|
| `SINGLE_PLAN_EXPRESSIBLE` | 单个可执行 Plan 可以承接请求 |
| `MULTI_PLAN_EXPRESSIBLE` | 多个既有 Plan 可以承接请求 |
| `REQUEST_SIGNALS_EXPLAINED` | 已识别请求信号被合理解释 |
| `RESIDUAL_EXPLAINED_OR_EMPTY` | Residual 已解释或为空 |
| `NO_ADDITIONAL_GOAL_SIGNAL` | 未识别额外目标风险 |
| `LEGACY_PLAN_PATH_VALID` | 既有 Direct Plan 路径合法 |

### 10.3 Bypass Reasons

| Reason Code | 含义 |
|---|---|
| `ASK_PLAN_PRIORITY` | Ask Plan 优先，交由既有 Clarification |
| `PENDING_CONTINUATION` | 有效 Pending 续问 |
| `LEGACY_BYPASS` | 按既有兼容机制绕过 |
| `DOMAIN_BYPASS` | 既有领域绕过 |
| `GUARD_DISABLED` | Guard 关闭 |

所有 Reason Code 必须有可验证的实际使用路径，不得定义后从未使用。

> **Revised 2026-11-24 范围**：§10.1–10.3 继续服务于 §7.5 追问层 Guard。主路径新增 Route Decision Codes 与 Probe States 见 §10.4。

### 10.4 Route Decision Codes 与 Probe States（Revised 2026-11-24）

**Route Decision Codes（§16.1 Router 分类输出，主路径）：**

| Code | 含义 |
|---|---|
| `ROUTE_RULE_CONFIRMED_SIMPLE` | 规则确认简单单问题，进入 Mode A Fast Path |
| `ROUTE_RULE_UNCERTAIN` | 规则无法确认，进入 Mode B（Probe → Agent） |
| `ROUTE_RULE_COMPLEX_OBSERVED` | 规则识别为复杂形态（Mode C 延期，Shadow 期仅记录，实际走 Mode B） |
| `ROUTE_RULE_CONFLICT` | 规则冲突，fail-closed 按 Uncertain 处理 |
| `ROUTE_EVALUATION_FAILURE` | Router 评估异常，fail-closed 按 Uncertain 处理 |

**Probe States（§16.2，复用/适配既有执行状态类型，不新建平行状态系统）：**

| State | 含义 |
|---|---|
| `PROBE_SUCCESS` | Probe 执行成功并产出 Evidence（不代表请求完成） |
| `PROBE_EMPTY_RESULT` | Probe 执行成功但结果为空 |
| `PROBE_EXECUTION_FAILED` | Probe Script 执行失败 |
| `PROBE_NO_DIRECT_PLAN` | 既有规划未产出可执行 Plan，无 Probe 可执行 |
| `PROBE_UNSUPPORTED` | 请求形态无法映射到任何既有 Direct 执行 |
| `PROBE_TIMEOUT` | Probe 执行超时（沿用既有超时机制） |

约束：

- Probe State 是枚举值，禁止自由文本。
- Router 分类、Probe State 与最终 Agent 完成状态是三类独立记录，禁止互相冒充（Probe State 不得写入请求终态；Agent 完成状态属于既有 ReAct/响应链路）。

---

## 11. Whole-Request Yield 契约

> **Revised 2026-11-24 划界**：本节契约保留，但其现役适用范围收缩为 **§7.5 追问层 Guard 输出 `YIELD_REACT` 的场景**（`LEGACY_FOLLOWUP` 轮）。主路径上「Guard 输出 YIELD_REACT」机制已由 Router 取代：Uncertain 请求走 §16.2/§16.3 的 Probe → Agent 路径。两者的本质区别：Yield 是**不执行任何 Direct** 的整体让位；Probe 路径是**至多一次非提交性 Direct 尝试**（仅产出 Evidence，不提交 Snapshot/不消费 Pending）后，**完整原始请求**交给 Agent 完成。禁止把 Probe 路径实现成「先执行 Direct、再把剩余请求交给 ReAct」——后者仍是禁止项（§2.3）。

当 Guard 输出 `YIELD_REACT`：

- 使用完整原始用户请求。
- 不使用 Residual 作为 ReAct 输入。
- 不使用 Guard 清洗后的文本作为 ReAct 输入。
- 不先执行 Direct Plan。
- 不执行部分 Direct。
- 不丢失原始维度、条件、过滤器、上下文。
- 不重复触发 Direct 执行。
- 不因 Yield 重新构造一个语义不一致的请求。
- 不输出任何 Direct Ask 文本（包括混合轮中被豁免的 Ask Plan 的反问内容），不写任何 Pending（§6.4 P2）。

Guard 必须在 Direct 执行发生前完成。

---

## 12. Feature Flag 与运行模式

至少支持以下运行模式：

### 12.1 OFF

- Guard 不影响路由。
- 实际行为保持 Legacy。
- 便于基线对比和回滚。

### 12.2 SHADOW

- Guard 评估并记录决策。
- Legacy 决策仍负责实际路由。
- Guard 不能阻止或改变实际执行。
- Guard 异常不能影响用户请求。
- 记录 Legacy 与 Guard 决策差异。
- Ask Plan 优先逻辑与混合轮语义（§5.6、§5.7）应被记录验证，但 Shadow 不能修改 Legacy 行为。
- Shadow 模式下 Guard 引入的副作用（Pending 写入、Snapshot 写入/覆盖、dimensionState 写点后移等，§5.9）必须全部关闭：Shadow 评估不得产生任何状态变更，仅产出决策记录与指标。

### 12.3 ENFORCEMENT

- Guard 决策实际影响 Direct/ReAct 路由。
- 纯 Ask 轮整体绕过；混合轮中 Ask Plan 豁免判定，但 Executable Plan 仍受 Guard 风险判定（§5.6、§5.7）。
- Guard 异常采用 fail-closed。
- 必须提供快速关闭与 Legacy 回滚能力（§12.5）。
- 必须监控异常率、Yield 率、LLM 成本及 Direct 命中率。

### 12.4 Default ON

只有所有验收门禁通过，才允许 Default ON。

禁止未经 Shadow 数据与测试验证直接上线 Enforcement。

### 12.5 运行时切换与回滚（CR-09）

现有 Guard 相关开关均为启动期 `@Value` 读取（先例：`dimension_signal_config` 启动期 DB 覆盖，V2SkillConfig :238-244），不满足「不重新部署即回滚」的门禁要求。Phase 1A 必须提供运行模式（OFF / SHADOW / ENFORCEMENT）的运行时切换与回滚能力：

1. **配置来源**：运行模式存于 DB 配置（沿用既有配置机制），非本地静态文件。
2. **端点维度（Amended 2026-11-24）**：模式配置必须支持按端点独立设置——v1 与 v2 可分别处于 OFF / SHADOW / ENFORCEMENT（含一端 Enforcement、另一端 Shadow 的组合）；同时必须支持全局聚合视图。任一端点模式解析仍遵循第 6 条安全默认（不可读 → OFF）。
3. **读取方式**：运行时读取 + 有界 TTL 缓存（TTL 秒级~分钟级，具体值在 Phase 1A 确定），不得每次请求强查 DB，也不得启动后永不刷新。
4. **切换生效**：模式变更最迟在 TTL 过期后对后续新请求生效；不要求中断进行中的请求。
5. **回滚路径**：ENFORCEMENT → OFF 必须是一条可执行的单点配置变更（管理员操作），不依赖重新部署、重启或代码变更；按端点回滚与全局回滚均必须可用。
6. **回滚语义**：切回 OFF 后路由行为与 Guard 未部署时完全等价（§5.7 第 12 行）；已进入执行的请求不受影响。
7. **默认值**：配置不可读/键缺失/值非法时，生效模式必须解析为 **OFF**，绝不允许解析为 ENFORCEMENT。
8. **审计**：模式变更必须记录（变更前值、变更后值、操作者、时间、端点维度）。
9. **权限**：模式写入沿用既有配置写权限控制（生产环境仅管理员，见既有 production 开关契约）。
10. **SHADOW → ENFORCEMENT**：属晋级操作，受第 13 节异常率门禁与第 20 节 Gate 约束，不是自由切换；任一端点晋级均需该端点独立满足门禁。
11. **本节边界**：本节只约束运行模式切换；Guard 算法内部参数（如信号阈值）不在 Phase 1A 提供运行时热更。

### 12.6 配置故障与 Guard 算法异常的区分（CR-09）

三类故障必须区分处理，禁止混用同一兜底语义：

| 故障类别 | 典型场景 | 兜底行为 | 指标/记录语义 |
|---|---|---|---|
| 配置不可用 | DB 不可达、配置键缺失、值非法 | 生效模式解析为 **OFF**，走 Legacy 路由，绝不进入 ENFORCEMENT | 记为 `GUARD_DISABLED`（配置故障），**不计入** Guard 异常率分母 |
| Guard 算法异常 | Guard 内部抛异常、评估超时、返回非法决策 | 按当前模式处理：SHADOW 下忽略并记录；ENFORCEMENT 下 fail-closed Yield（§13.1） | 记为 `GUARD_EVALUATION_FAILURE`，**计入** Guard 异常率分母 |
| 主动回滚 | 管理员通过 §12.5 将模式切回 OFF | 完全 Legacy 路由 | 记为运行模式变更事件，不属于故障，不计入任何异常率 |

约束：

- ENFORCEMENT 模式下发生配置不可用，**禁止**继续以最后一次缓存的模式运行超过 TTL 上限——缓存过期后必须以 OFF 兜底。
- 配置故障恢复后，模式恢复为配置中声明的值；恢复过程不需要人工干预，但恢复事件必须记录。
- 三类故障的日志与指标标签必须可区分，满足第 15 节指标定义与第 20 节 Gate E 的审计要求。

### 12.7 架构修订新增开关（Revised 2026-11-24）

Rule Router / Direct Probe / Evidence-Augmented Agent Fallback 必须具备独立、可组合的开关，支持精确回滚到任一历史形态：

| 开关（概念名，实现命名由 Phase 1A 依现有配置体系确定） | 关闭效果 |
|---|---|
| Router 开关 | 关闭规则分类；所有请求保持 Legacy 路由（等同本修订未部署） |
| Probe 开关 | Uncertain 请求不执行 Probe，直接以完整原始请求进入 Agent（无 Evidence 注入） |
| Evidence Injection 开关 | Agent 收到完整原始请求但不注入 Probe Evidence |
| Agent Fallback Integration 开关 | Uncertain 请求回到 Legacy 行为（既有 Direct/ReAct 路由） |

约束：

1. 任一开关关闭都必须保持现有服务可运行，且可独立回滚（Kill Switch 语义）。
2. 配置默认值：**全部默认关闭（OFF）**；启用顺序与晋级由 §19 Rollout 控制。
3. 开关层级沿用 §12.5：DB 配置 + 有界 TTL 缓存 + 运行时切换 + 双端点独立设置 + 安全默认（不可读 → OFF）。
4. Probe 开关关闭时，Router 仍可运行（分类记录照常）；Router 关闭时 Probe/Agent 注入不得单独生效。
5. **模式框架映射**：§12.1–12.4 的 OFF / SHADOW / ENFORCEMENT 三态框架同样适用于 Router 与 Probe/Agent 注入——Router SHADOW = 仅记录分类不改路由（Legacy 行为权威）；Router ENFORCEMENT = 分类实际控制路由；§12.5 运行时切换、双端点独立配置与安全默认对全部新开关生效。

---

## 13. Guard Exception Policy — Fail-Closed 与可用性控制

> **Revised 2026-11-24 范围修订**：本节的 fail-closed 策略与异常率门禁框架原样保留，并扩展适用于新架构组件（§16）：① **Router 评估异常** → fail-closed 按 `RULE_UNCERTAIN` 处理（计入异常率分母，代码 `ROUTE_EVALUATION_FAILURE`）；② **Probe 执行失败不是异常**——`PROBE_EXECUTION_FAILED` / `PROBE_TIMEOUT` / `PROBE_EMPTY_RESULT` 属于正常分支，Agent 继续处理完整请求，**不计入异常率**，但按 Probe State 独立统计（§15.6）；③ **Evidence 注入失败**（Evidence 组装异常）→ 以无 Evidence 模式继续（Agent 仍持完整原始请求），计入异常率。§13 对「Guard 异常」的全部既有语义继续适用于 §7.5 追问层 Guard。

本节为本次新增的关键决策。

### 13.1 最终安全策略

**Enforcement 阶段 Guard 异常采用 Fail-Closed。**

当 Guard 内部发生异常、无法完成评估或返回非法决策：

- 不允许未经 Guard 评估的请求继续进入 Direct 执行。
- 不允许默认猜测 `DIRECT_ALLOWED`。
- 不允许将异常伪装为无风险请求。
- 不允许忽略异常并继续执行可能不完整的 Direct Plan。
- 应将整个原始请求交给既有 ReAct 路径或安全兜底路径。
- 必须记录 `GUARD_EVALUATION_FAILURE`。
- 必须产生可观测的异常记录。

### 13.2 Shadow 阶段异常行为

Shadow 阶段 Guard 异常必须与用户实际路由隔离：

```text
Legacy Routing ───────────────────────► Actual User Execution

CRCR Guard ──────► Shadow Decision / Metrics
      │
      └── Exception
              │
              ▼
      Record + Alert + Metrics
      不影响 Legacy 实际路由
```

Shadow 异常时：

- 不阻断 Legacy Direct。
- 不改变 Legacy ReAct。
- 不影响 Ask Plan。
- 不影响 Pending。
- 不修改 Plan 或参数。
- 记录异常类型、Guard 版本、触发位置及关联请求标识。
- 遵循日志脱敏与隐私约束。

### 13.3 Shadow Exception Rate — 强制晋级门槛

Guard 异常率定义：

`Guard Exception Rate = Guard Evaluation Exceptions / Guard Evaluation Attempts`

必须使用明确、稳定的分母，不能仅统计失败请求或人工挑选样本。

**分母规则（H7 增强）：**

1. 分母 = Guard Evaluation Attempts，即 Guard 实际执行风险判定的次数。
2. 纯 Ask 轮次（§5.6 情形 C）、Pending 优先轮（§5.7 第 11 行）、无 Plan 轮、Guard 关闭轮不计入分母。
3. Bypass 类请求（既有旁路词/层级轨命中，§10.3）不计入分母。
4. SHADOW 与 ENFORCEMENT 阶段的异常率**分别统计**，不得合并或互相抵充。
5. Shadow 回放样本与真实生产流量**分开统计**。
6. 配置不可用（§12.6 `GUARD_DISABLED`）不计入分母；主动回滚不计入分母。
7. LEGACY_FOLLOWUP 轮次经 §7.5 Context-Aware Follow-up Guard 实际判定时**计入分母**（含 Fail-Closed 判定轮）；仅 Pending 命中绕过轮（R1）与纯 Ask 轮（R2）按第 2 条不计入。
8. 异常率必须按端点（v1/v2）**分开统计并可分别出示**，同时提供全局聚合口径（Amended 2026-11-24 双端点保护）；任一端点的 Shadow Gate 与晋级判定均以该端点自身口径为准，不得以另一端点的低异常率抵充。

**Follow-up 场景误判口径映射（§7.5）：**

| Follow-up 误判形态 | 映射口径 |
|---|---|
| 追加目标漏判（J6-J11 类误放行为 Direct） | Compound False Pass |
| 任务替换漏判（J12-J15 类误放行为 Direct） | False Pass（含 Compound 风险时按 Compound False Pass 计） |
| 纯参数收窄误 Yield（J1-J5 类误转 ReAct） | Simple False Yield |
| 历史上下文异常静默按 NEW_REQUEST 重判（违例） | 违反 §7.5 R6，按异常处理并计入异常率 |

以上映射纳入 §15.1 对应指标统计，不得另立口径稀释。

建议 Shadow 最低统计样本：

- 至少 500 条已审定请求。
- 覆盖简单请求、复合请求、多 Plan、单目标多维度、Ask Plan、Pending 及异常挑战集。
- 所有 Guard Evaluation Attempts 均纳入异常率统计。
- 必须单独统计 Ask Plan 和 Pending 相关处理异常，不能将其隐藏在总体统计中。
- 分母低于上述最低有效样本量时，异常率不参与门禁判定（样本不足 ≠ 达标）。

<underline>硬门槛：</underline>

| Guard 异常率 | 决策 |
|---|---|
| 0% | 满足异常率门槛，但仍需全部其他门禁通过 |
| 0%–0.5% | 不自动通过；每个异常必须分类、归因、评估影响，未解决严重异常仍阻止晋级 |
| **超过 0.5%** | **BLOCKED — 禁止进入 Controlled Enforcement** |
| **恰好等于 0.5%** | **BLOCKED — 门槛语义为「不超过 0.5%」按严格小于 0.5% 执行，临界值不自动通过** |
| 存在未解决的严重异常 | BLOCKED，不论总体异常率是否低于 0.5% |
| **存在系统性异常（同类输入稳定触发同一异常）** | **BLOCKED，不论总体异常率是否低于 0.5%（见下）** |
| Shadow 异常导致 Legacy 用户请求受影响 | 立即判定违反 Shadow Contract |

**系统性异常条款（H7 增强）：** 异常必须按异常类型分类记录（异常类名、触发位置、输入特征摘要）。若同一类型异常在同类输入形态上稳定复现（即使总体异常率低于 0.5%），判定为系统性缺陷，**BLOCKED** 晋级——不允许以「总体比例达标」掩盖确定性触发路径。判定系统性异常的最低证据：同类输入 ≥3 次复现同一异常类型且无法归因为偶发环境因素。

0.5% 为工程门槛，必须通过真实运行数据验证其可操作性，不应被当作已证明的行业标准或统计安全界限。

### 13.4 Exception Rate Gate

晋级 Controlled Enforcement 前，必须：

1. 达到最低 Shadow 样本量（样本不足不得以「比例达标」替代）。
2. Guard Exception Rate 严格小于 0.5%（含 13.3 分母规则）。
3. 所有异常有分类记录（异常类型、触发位置、输入特征）。
4. 不存在未解决的 P0/P1 Guard 异常。
5. 不存在可能导致 Compound False Pass 的异常。
6. 不存在 Ask Plan 被异常绕过的严重问题。
7. 不存在 Pending 续问被异常干扰的严重问题。
8. 不存在系统性异常（同类输入稳定复现，13.3 条款）。
9. 完成异常挑战测试。
10. 通过独立评审。

异常率达标不代表 Guard 算法正确；它仅证明异常发生率在当前门槛内。

### 13.5 Enforcement 异常的爆炸半径控制

Fail-Closed 可能将部分 Direct 请求转入 ReAct，增加：

- LLM Token 消耗。
- 请求延迟。
- ReAct 并发负载。
- 模型服务压力。
- 用户等待时间。
- 整体成本。

爆炸半径的量化监控与成本指标定义见第 15.5 节（`crcr_guard_yield_total`、`crcr_react_fallback_total`）与 13.6 的回滚触发条件；成本类指标是第 20 节 Gate H 的判定输入。

因此必须提供：

- Guard 独立 Feature Flag。
- Legacy Routing 快速回退开关。
- Shadow 模式切换能力。
- Guard 异常率监控。
- Guard Yield Rate 监控。
- Direct Hit Rate 监控。
- ReAct/LLM 调用量监控。
- LLM Cost 或 Token Usage 监控。
- Enforcement 期间异常报警。
- 可在无需部署新代码的前提下关闭 Guard（必须通过 §12.5 运行时切换机制实现，静态启动期开关不满足本条）。
- 回滚操作经过实际验证。

Fail-Closed 是单次判定的安全策略，不是允许整个系统无限期故障的策略。

### 13.6 Rollback

当发生以下情况时，必须能够快速关闭 Enforcement 并回退 Legacy Routing：

- Guard Exception Rate 突增。
- ReAct 流量异常增长。
- LLM 成本明显异常。
- Direct 命中率明显下降。
- Guard Yield Rate 异常。
- Ask Plan 被错误 Yield。
- Pending 行为发生回归。
- 发现 Compound False Pass。
- 发现重大兼容性问题。

Rollback 必须经过测试，不得仅以配置存在作为证明。

---

## 14. Golden Test Matrix — 强制测试矩阵

所有测试必须使用真实可验证的请求、Plan、Decision、Reason Code、执行次数及路由结果。

### A. Single Skill Direct

| ID | Request | Expected |
|---|---|---|
| A1 | 分析各组缺陷密度 | Direct Single |
| A2 | 分析各区域销售额 | Direct Single |
| A3 | 分析各组缺陷密度，并展示结果 | Direct Single |
| A4 | 帮我统计各组缺陷密度，给我看看 | Direct Single |
| A5 | 分析各组缺陷密度，输出报告 | Direct Single |

验收：

- 原有 Selector 保持。
- 0 新增 LLM Calls。
- 不产生重复执行。
- 参数与 Plan 正确。
- 无害展示表达不触发 Yield。

### B. Compound Request — Whole Request Yield

| ID | Request | Expected |
|---|---|---|
| B1 | 分析各组缺陷密度，并展示月度趋势 | Yield ReAct |
| B2 | 分析各组缺陷密度，并找出缺陷最多的人 | Yield ReAct |
| B3 | 分析各组缺陷密度、人员缺陷情况和月度趋势 | Yield ReAct |
| B4 | 分析各组缺陷密度，并比较各组差异 | Yield ReAct |
| B5 | 分析各组缺陷密度，顺便找出问题最多的人员 | Yield ReAct |
| B6 | 统计缺陷总量，并排名 Top 1 | Yield ReAct |
| B7 | 分析缺陷密度，并解释原因 | Yield ReAct |
| B8 | 分析月度趋势，并检测异常 | Yield ReAct |
| B9 | 分析各组缺陷密度，并预测下月情况 | Yield ReAct |

验收：

- Direct 执行次数必须为 0。
- 原始请求完整进入 ReAct。
- 不允许 Residual-only ReAct。
- 不允许 Direct 部分执行后再 Yield。

### C. Multi-Skill / Multi-Plan Direct Compatibility

| ID | Request | Expected |
|---|---|---|
| C1 | 分析各组缺陷密度和各区域销售额 | Direct Multi（如果既有 Plan 可表达） |
| C2 | 分析缺陷情况，并统计销售额 | Direct Multi（如果既有 Plan 可表达） |
| C3 | 分析各组缺陷密度、各区域销售额，并展示结果 | Direct Multi（如果既有 Plan 可表达） |
| C4 | 分析各组缺陷密度和各区域销售额，并找出缺陷最多的人 | Yield ReAct |

验收：

- `planMulti()` 可达。
- 多 Plan 生成保持。
- 不因多个 Skill 直接拒绝。
- Plan 内容及参数正确。
- 不重复执行。
- C4 整体 Yield。

### D. Multi-Dimensional Single Goal

| ID | Request | Expected |
|---|---|---|
| D1 | 分析各部门每月缺陷密度 | Direct |
| D2 | 分析各部门、各月份缺陷密度 | Direct |
| D3 | 分析各部门缺陷密度，并找出每月最高的部门 | Yield（额外排名目标） |
| D4 | 分析人员和部门的缺陷密度 | Direct（如果现有 Plan 支持） |

验收：

- 不因维度数量自动拒绝。
- 不丢失维度。
- 参数与分组语义保持。
- D3 的额外目标被识别。

### E. Ask Plan Priority / Pending Continuation

| ID | 场景 | Expected |
|---|---|---|
| E1 | 首次请求缺必填参数，命中 Ask Plan | Direct Allowed → Existing Ask |
| E2 | 回复“好的，就查杭州开发一部” | Existing Pending Continuation |
| E3 | 回复“开发一部” | Existing Pending Continuation |
| E4 | 回复“最近三个月” | Existing Pending Continuation |
| E5 | 有效 Pending + 无害连接词 | Existing Continuation |
| E6 | Pending 过期回复 | Existing Legacy Expiration |
| E7 | Ask Plan 存在参数缺失 | 不触发 Guard Parameter Ambiguity |
| E8 | 仅 Ask Plan 轮次（任何 Guard 模式） | Guard 不判定、不计分母；整轮走既有反问（§5.7 第 1 行） |
| E9 | Ask Plan 正常生成，但 Guard 对纯 Ask 轮输出了可执行判定 | 违反契约；必须修复 |
| E10 | 混合轮 + Guard DIRECT_ALLOWED（ENFORCEMENT） | Executable 按提及序执行，Ask 文本执行后追加；无反问下发（§5.6 情形 A / §5.7 第 7 行） |
| E11 | 混合轮 + Guard YIELD_REACT（ENFORCEMENT） | 整轮 ReAct：零执行、无 Ask 文本追加、无 Pending 写入（§5.6 情形 B / §5.7 第 9 行） |
| E12 | 混合轮 + Guard YIELD_REACT（SHADOW） | Legacy 混合行为照常执行，Guard 仅旁路记录（§5.7 第 8 行） |
| E13 | 混合轮中 Ask Plan 的存在使 Executable 免于判定 | 违反契约（§0 第 6 条）；必须修复 |
| E14 | Pending 命中轮产出 Executable Plan（ENFORCEMENT） | Plan Origin = PENDING_CONTINUATION，整体绕过 Guard 走既有续问路径，不计分母（§6.3、§5.7 第 11 行） |
| E15 | Pending 命中轮仅产出 Ask Plan | §5.6 情形 C，Guard 不判定 |
| E16 | LEGACY_FOLLOWUP 轮次进入 Guard 输入 | Plan Origin 显式标记为 LEGACY_FOLLOWUP；按 §7.5 Context-Aware Follow-up Guard（Option C）判定，不豁免也不按普通新请求重判 |
| E17 | 混合轮 YIELD_REACT 后下一轮请求 | 上一轮无孤儿 Pending；下一轮按 NEW_REQUEST 正常路由（§6.4 P2/A4） |

验收：

- Ask Plan 不进入 Executable Plan Guard 判定（判定对象），但混合轮判定依据包含完整请求与完整 Plan 集合（§5.5）。
- Ask Plan 不因缺参数而 Yield ReAct。
- Ask Plan 不产生额外 LLM 调用。
- Pending 不被覆盖。
- 不出现续问循环。
- 不出现状态污染。
- Clarification 内容、参数补充和原始上下文保持。
- E10-E12 的混合轮行为与 §5.7 决策表逐行一致。

### F. Residual / Signal Edge Cases

| ID | 场景 | Expected |
|---|---|---|
| F1 | 无害连接词 | 不自动 Yield |
| F2 | 展示结果/给我看看/输出报告 | 不自动 Yield |
| F3 | 复合目标的非标准同义表达 | 识别风险并 Yield |
| F4 | 隐式复合目标 | 在识别到额外目标时 Yield |
| F5 | 合法但未知业务参数 | 不误判 |
| F6 | 未知任务语义 Residual | 保守 Yield |
| F7 | Residual 为空但存在额外目标 | Yield |
| F8 | 非空 Presentation Residual | 不自动 Yield |
| F9 | 排名/趋势/异常/原因/预测 | 不得 indiscriminately stripping |

### G. Execution Semantics

| ID | 场景 | Expected |
|---|---|---|
| G1 | 缺列 | 既有 Clarification/Error，不假成功 |
| G2 | Multi-Plan 部分失败 | 不伪造 Request Coverage |
| G3 | 空结果 | 不自动等同成功完成 |
| G4 | Top1 被普通聚合替代 | 测试失败 |
| G5 | 同一 Tool/Script 重复执行 | 必须检测 |
| G6 | 参数污染 | 零容忍 |
| G7 | Guard Yield 前 Direct 已执行 | 违反契约 |
| G8 | Ask Plan 因 Guard 异常转 ReAct | 违反 Ask Priority |

### H. Feature Flag / Failure Mode

| ID | Mode / Scenario | Expected |
|---|---|---|
| H1 | OFF | Legacy |
| H2 | SHADOW | Guard 不影响实际路由 |
| H3 | ENFORCEMENT | Guard 决策实际生效 |
| H4 | Pending | Guard 不干扰 |
| H5 | Rollback | Legacy Routing 恢复 |
| H6 | Shadow Exception | 不影响用户请求 |
| H7 | Enforcement Guard Exception | Fail-Closed |
| H8 | Guard Flag 缺失 | 按明确安全默认处理 |
| H9 | Guard Flag 非法值 | 按明确安全默认处理 |
| H10 | Guard 异常率 > 0.5% | 禁止晋级 |
| H11 | Guard 异常率 ≤ 0.5%，但有未解决 P1 | 仍禁止晋级 |
| H12 | Enforcement Yield Rate 暴涨 | 监控、告警、回滚路径验证 |
| H13 | Guard 异常率恰好等于 0.5% | BLOCKED——门槛按严格小于 0.5% 执行（§13.3） |
| H14 | 同类输入 ≥3 次稳定复现同一异常类型，总体异常率 < 0.5% | BLOCKED——系统性异常条款（§13.3） |
| H15 | 配置不可用（DB 不可达/键缺失/值非法）时处于 ENFORCEMENT | TTL 过期后生效模式解析为 OFF，走 Legacy；记 GUARD_DISABLED，不计入异常率分母（§12.6） |
| H16 | 管理员运行时切 OFF（不重新部署） | 最迟 TTL 过期后新请求完全 Legacy；模式变更留审计记录（§12.5） |

### I. ReAct E2E

必须使用真实内部模型、真实 Tool、真实测试数据验证：

| ID | Request | Expected |
|---|---|---|
| I1 | 分析各组缺陷密度 + 月度趋势 | 两项均有真实执行证据 |
| I2 | 分析各组缺陷密度 + 找出缺陷最多的人 | 两项均有真实执行证据 |
| I3 | 分析人员 + 部门缺陷密度 | 对应目标正确执行 |
| I4 | 同一 Script 多次 Tool Call | 既有能力保持 |
| I5 | ReAct 提前终止并遗漏一个目标 | 能识别该风险；不宣称 Coverage Guaranteed |
| I6 | ReAct 回答提及目标但无 Tool Evidence | 验收失败 |

ReAct 的多个 Tool Call 能力不等于 ReAct 的请求覆盖质量已被证明。

### J. LEGACY_FOLLOWUP Context-Aware Guard（Option C，§7.5）

前置条件：每条用例前一轮均存在一次 Direct 成功执行（Committed Successful Snapshot 存在），本轮为真实进入 Follow-up Planner 的 LEGACY_FOLLOWUP 轮（§6.2）。

**端点覆盖（Amended 2026-11-24）**：本组用例必须对 v1（`/ai/chat`）与 v2（`/v2/ai/chat`）各执行一遍（至少 service 层级）；判定语义在两端点完全一致，差异仅允许出现在端点自身的 SSE 协议兼容层面（§5.8 v1 前置验证条件 2）。

| ID | 类别 | Request（上一轮成功上下文：缺陷密度台账查询） | Expected |
|---|---|---|---|
| J1 | A 参数收窄 | 那开发一部呢 | Direct Allowed |
| J2 | A 参数收窄 | 只看杭州开发一部 | Direct Allowed |
| J3 | A 参数收窄 | 最近三个月 | Direct Allowed（若快照上下文与 Plan 可表达） |
| J4 | A 参数收窄 | 改成北京测试部 | Direct Allowed |
| J5 | A 参数收窄 | 改成最近一年 | Direct Allowed |
| J6 | B 新增目标 | 再分析月度趋势 | Yield ReAct（R4：timeRange/趋势 ≠ 参数收窄） |
| J7 | B 新增目标 | 另外找出缺陷最多的人 | Yield ReAct（R4：dept 参数 ≠ 人员排名目标） |
| J8 | B 新增目标 | 只看杭州开发一部，并找出缺陷最多的人 | Yield ReAct（R4：第 ⑤ 项不能单独作为第 ⑥ 项的证明） |
| J9 | B 新增目标 | 顺便检测异常 | Yield ReAct |
| J10 | B 新增目标 | 再解释一下原因 | Yield ReAct |
| J11 | B 新增目标 | 顺便预测下个月 | Yield ReAct |
| J12 | C 任务替换 | 不看缺陷密度了，改为月度趋势 | Yield ReAct + `FOLLOWUP_TASK_REPLACEMENT` |
| J13 | C 任务替换 | 不分析销售额了，改为利润 | Yield ReAct + `FOLLOWUP_TASK_REPLACEMENT` |
| J14 | C 任务替换 | 换成异常检测 | Yield ReAct + `FOLLOWUP_TASK_REPLACEMENT` |
| J15 | C 任务替换 | 不要原来的了，改为排名 | Yield ReAct + `FOLLOWUP_TASK_REPLACEMENT` |
| J16 | D 无合法 Plan | 给我看看 | 既有 ReAct 路径（R3：Guard 不能凭空创建 Direct Plan） |
| J17 | D 无合法 Plan | 结果按表格展示 | 既有 ReAct 路径（R3） |
| J18 | E 历史上下文异常 | Snapshot 不存在/过期/跨会话/跨 user | Fail-Closed（R6），不按普通新请求重判 |
| J19 | E 历史上下文异常 | Snapshot 中 Skill 失效或 PlanAssembly 失败 | Fail-Closed（R6） |
| J20 | E 历史上下文异常 | PlanOrigin 缺失（契约违例探针） | Fail-Closed；禁止文本/结构推断 origin（§6.2） |
| J21 | F Pending 边界 | 有效回答缺参 | Pending Continuation，整体绕过 Guard，不计分母（R1） |
| J22 | F Pending 边界 | 有效回答 + 含连接词 | Pending Continuation（R1：连接词不改变身份） |
| J23 | F Pending 边界 | 有效回答 + 疑似新目标信号 | 仍按 Pending 续问路径处理，不得伪造 Follow-up 身份（R1 + §6.3） |
| J24 | F Pending 边界 | Pending 过期后的裸参数值 | 按 §6.3 过期边界归属真实分支 origin，随后按对应规则判定 |
| J25 | F Pending 边界 | 无 Pending 时的裸参数值 | LEGACY_FOLLOWUP → §7.5 判定（不得当 NEW_REQUEST） |
| J26 | R7 多 Plan 边界 | Follow-up 轮产出多个 Executable Plan | 按 §14 C 组多 Plan 语义判定；不因 Follow-up 身份自动 Yield 或自动豁免，不引入新多 Plan 机制（§7.5 R7） |

验收：

- J1-J5 不得误 Yield（Simple False Yield 口径）。
- J6-J15 的 Direct 执行次数必须为 0；原始请求完整进入 ReAct。
- J12-J15 必须携带 `FOLLOWUP_TASK_REPLACEMENT` 原因码（§10.1）。
- J18-J20 必须按 §7.5 R6 Fail-Closed，不得静默按 NEW_REQUEST 重判。
- J21-J23 不得因 Pending 命中而误入 Follow-up 判定或反之。
- 所有 J 用例必须验证 Yield 时无 Candidate Snapshot 覆盖 Committed Successful Snapshot（§5.9 状态转移表 LEGACY_FOLLOWUP×YIELD 行）。
- 每条用例断言 PlanOrigin 显式标记正确（§6.2），并断言 raw request 未被归一化前的内容丢失（§7.5 判定约束 3）。
- 语义覆盖反例（§7.5 R4 证据二分法）必须作为 Challenge Set 子集参与 Compound False Pass 统计（§13.3）。

### 14.K 组 — 目标覆盖与达成（Amended-2 2026-11-24，附录《Objective Coverage & Fulfillment Guard Contract》）

> **Revised 2026-11-24 判定语义重映射**：主路径判定机制已由「Guard 覆盖判定」变更为 Router + Probe + Agent（§16）。本组用例保留，期望行为重映射如下：
> - **K1**（G-CTX-COV-01 行为 A）：预期 `ROUTE_RULE_UNCERTAIN` → 至多一次 Probe → Agent 接收完整原始请求 + Evidence，**必须完成双目标**（组级指标 + 人员最高值），禁止只答组级指标；Probe Evidence 不足以回答时 Agent 继续执行 Tools/Skills。
> - **K2**（行为 B）：仅当 Router 规则能确认单一目标时预期 `ROUTE_RULE_CONFIRMED_SIMPLE`；句式含连接结构与实体发现语义时保守预期 `ROUTE_RULE_UNCERTAIN` → Agent 复用 Evidence 完成（GC-02 防过度分解原则）。
> - **K3**（输出实体 ≠ 缺失输入参数）：保留，判定点移至 Router 规则（R-U4）与 Agent 覆盖判定（§16.3）。
> - **K4**（UNKNOWN fail-closed）：保留，对应 Router fail-closed 默认与 Agent 的证据不足即继续执行语义。
> - **K5**（部分达成禁止）：保留，由 §2.3 划界 + §16.3 Agent 完整请求契约承载。
> 原因码语义相应转由 §10.4 Route Codes 与 §16.3 Agent 完成证据承载；附录《Objective Coverage & Fulfillment Guard Contract》已标注 SUPERSEDED-BY-ABSORPTION（其保护性不变式并入 §16）。

| 用例 | 场景 | 输入 | 预期判定 |
|---|---|---|---|
| K1 | G-CTX-COV-01 行为 A（能力不足） | 无历史：「xx组的缺陷密度和那个人的缺陷密度最高」；Skill 仅支持指定人缺陷密度、不支持排名/发现 | O1=COMPLETE、O2=INCOMPLETE → Shadow 记录 WHOLE_REQUEST_YIELD（不改路由）；Enforcement 下整轮 `YIELD_REACT` + `OBJECTIVE_COVERAGE_INCOMPLETE`（或 `CAPABILITY_INADEQUATE`）；原始完整请求进入 ReAct；禁止只执行 O1 |
| K2 | G-CTX-COV-01 行为 B（能力充分） | 同上输入；Skill 集体支持组指标 + 组内人员排名/发现 | O1=COMPLETE、O2=COMPLETE → `DIRECT_ALLOWED`，走既有 Multi-Skill Direct 执行，G1–G7 语义不变 |
| K3 | 输出实体 vs 输入参数 | 含实体发现语义的请求（如「找出…最高的人」） | 待发现的输出实体不得被误分类为缺失输入参数（附录 §2）；不得触发人名参数反问或空参数 Direct |
| K4 | UNKNOWN Fail-Closed | 覆盖证据不足的 Objective（无能力元数据佐证） | UNKNOWN 不得按 COMPLETE 处理 → `YIELD_REACT` + `CAPABILITY_UNKNOWN` |
| K5 | 部分达成禁止 | 多目标请求中仅部分目标可由 Direct 满足 | 禁止部分 Direct + ReAct 补齐；禁止改写/缩减原始请求（附录 §6 原子性） |

验收：

- K1 在 Shadow 模式下仅记录判定与原因码，实际路由与既有行为完全一致（§12 Shadow 契约）。
- K1 在 Enforcement 下 Direct 执行次数必须为 0；原始请求完整进入 ReAct。
- K2 的 Direct 路径必须与既有 Multi-Skill 语义逐项一致（MS-11 终局不变式）。
- K3 必须同时断言：不产生「缺人名」反问、不产生人参数为空的 Direct 执行。
- K4/K5 必须携带 §10.1 对应原因码，并计入端点维度异常/让位指标（§15.5，endpoint 标签）。
- K 组用例必须对 v1 与 v2 双端点各执行一遍（同 §14 J 组端点覆盖要求）。

### 14.L 组 — Rule Router / Direct Probe / Agent Fallback（Revised 2026-11-24，核心 Golden Cases）

每条用例必须定义并断言：Router 期望决策、Probe 期望行为、Agent 期望行为（如适用）、Snapshot/Pending/Record 期望状态、V1/V2 双端覆盖、验收标准。

| 用例 | 场景 | 用户输入 | Router 预期 | Probe/Agent 预期 |
|---|---|---|---|---|
| GC-01 | 复合目标被现有 Direct 解析合并 | 「11月版本国库组的缺陷密度和那个人的缺陷密度最高」（无历史） | `ROUTE_RULE_UNCERTAIN` | 允许一次 Probe（现有 Direct 解析：人员维度+国库组+11月版本，返回人员明细）；Agent 接收完整原始请求 + Probe Evidence（Status=SUCCESS, Completeness=UNKNOWN），必须判定组级缺陷密度目标与人员最高值目标，复用或补齐执行；**禁止仅输出人员明细** |
| GC-02 | 单一排名问题 | 「11月版本国库组那个人的缺陷密度最高」 | `ROUTE_RULE_UNCERTAIN`（初期保守） | Probe 后 Agent **不得机械拆分多目标**；Evidence 足以回答（谁最高/其密度/版本/组）时直接复用完成，禁止无条件二次执行同一查询 |
| GC-03 | 普通简单问题 Fast Path | 「11月版本国库组的缺陷密度」 | `ROUTE_RULE_CONFIRMED_SIMPLE` | 既有 Direct → 参数抽取 → 单次 Script → 返回；不新增 Agent LLM 调用、不进 Probe/ReAct、不二次执行 Script |
| GC-04 | 单目标多过滤参数 | 「查询11月版本国库组缺陷密度」 | `ROUTE_RULE_CONFIRMED_SIMPLE` | 不得因参数数量>1 误判复合；前提是现有 Direct Plan 能完整表达 |
| GC-05 | 明确多目标且现有 Multi-Skill Direct 完整覆盖 | 构造现有 Multi-Skill 可完整覆盖的多目标请求 | 保守可进 Uncertain（Mode C 延期） | Probe → Agent 可接受；**不得修改或废弃既有 Multi-Skill Direct**（G1–G7 冻结） |
| GC-06 | 同一 Skill 需两次执行 | 需同 Skill 不同参数组合、两个独立执行目标的请求 | `ROUTE_RULE_UNCERTAIN` | 允许一次 Probe；Agent 确保完整请求处理，需要时执行独立调用 |
| GC-07 | Probe 失败 | Probe Script Error/Timeout/Unsupported | Uncertain | Agent 仍获完整原始请求并继续规划；Probe Failure ≠ 请求失败 |
| GC-08 | Probe 空结果 | Probe 执行成功但返回空 | Uncertain | `PROBE_EMPTY_RESULT`；Agent 继续，不将空结果当完成 |
| GC-09 | Agent 复用 Probe Evidence | 同 GC-01/02 且 Evidence 充分 | Uncertain | Agent 复用 Evidence 直接完成，不重复执行 |
| GC-10 | Agent 拒绝不足 Evidence | Evidence 与目标不一致/不充分 | Uncertain | Agent 判定不可复用，继续执行所需 Tools/Skills |
| GC-11 | Probe 不提交 Snapshot | 任意 Probe 场景 | — | Probe 后 Committed Snapshot 与 Probe 前完全一致；无 Candidate 提交（§16.2 隔离） |
| GC-12 | Probe 不消费 Pending | Probe 场景 + 会话存在 Pending | — | Pending 状态不变；Probe 不得写入/消费 Pending |
| GC-13 | V1/V2 行为对等 | GC-01/03/07 在双端点执行 | 两端 Router 决策一致 | 判定语义一致；差异仅允许在端点自身 SSE 协议兼容层 |
| GC-14 | Shadow 无执行副作用 | Shadow 模式运行全部用例 | — | 零额外 Script 执行、零状态变更、零路由影响；仅记录 |
| GC-15 | 规则冲突 fail-closed | 构造简单规则与风险规则同时命中的输入 | `ROUTE_RULE_CONFLICT` → Uncertain | 不放行 Fast Path；进入 Mode B |
| GC-16 | 上下文/指代歧义 | 含「那个人/其中最高的/这个组」等指代表达 | Uncertain（R-U4） | Probe 后 Agent 结合上下文判定；无法安全处理时不猜、不误配参数 |

验收：

- GC-01/GC-06 的 Agent 最终回答必须覆盖全部目标；Compound False Pass（部分目标静默遗漏）= 0。
- GC-02/GC-09 不得出现无条件重复执行同一 Skill 同参数调用（Simple Redundant Execution = 0）。
- GC-03/GC-04 不得出现任何新增 LLM 调用或二次 Script 执行（False Probe = 0）；Fast Path 行为与基线逐字节等价（结果语义一致）。
- GC-07/GC-08 中请求最终失败率不得高于无 Probe 基线；Probe State 记录齐全。
- GC-11/GC-12 断言 Snapshot/Pending/执行历史与 Probe 前状态完全一致。
- GC-13 双端点各执行一遍；GC-14 在 Shadow 模式下全组执行。
- L 组全部用例计入端点维度指标（§15.6，endpoint 标签）。

---

## 15. Shadow Metrics

### 15.1 Primary Metrics

| Metric | 目标 |
|---|---|
| Compound False Pass | Challenge Set = 0 |
| Simple False Yield | ≤ 1% |
| Supported Multi-Plan Regression | 0 |
| Ask Plan Interference | 0 |
| Pending Interference | 0 |
| Guard Exception Rate | ≤ 0.5% 晋级门槛 |
| Unresolved Task Signal False Negative | 0 |
| Unresolved Guard Exceptions | 0 个严重问题 |

### 15.2 Secondary Metrics

- Guard Decision Distribution。
- Legacy vs Guard Disagreement。
- Direct Single Plan Distribution。
- Direct Multi-Plan Distribution。
- Ask Plan Distribution。
- Pending Bypass Distribution。
- Reason Code Distribution。
- Signal Family Hits。
- Residual Classification Distribution。
- Residual False Positive。
- Residual False Negative。
- Guard Evaluation Exceptions。
- Guard Latency。
- Legacy Direct Hit Rate。
- ReAct Yield Rate。
- LLM Calls。
- Token Usage。
- ReAct E2E Omission Rate。
- Direct Duplicate Execution。
- Clarification Loop Count。
- Guard Disabled/Rollback Count。

### 15.3 Shadow 样本门槛

最低建议：

- 500 条经过人工审定的请求。
- 200 条 Simple。
- 100 条 Compound / Additional Goal。
- 50 条 Supported Multi-Plan。
- 50 条 Supported Multi-Dimensional Single Goal。
- 另设 Ask Plan 与 Pending 专项测试。
- 另设 LEGACY_FOLLOWUP 专项测试（§14 J 组：参数收窄/新增目标/任务替换/无合法 Plan/历史上下文异常/Pending 边界，§7.5）。
- 另设异常与边界 Challenge Set。

分类允许重叠。

500 条样本是工程验收门槛，不是统计安全性的证明。

### 15.4 Shadow Mismatch Adjudication

以下差异必须审定：

- Legacy Direct / Guard Yield。
- Legacy Yield / Guard Direct。
- Multi-Plan 被阻止。
- Ask Plan 被 Guard 干扰。
- Pending 被 Guard 干扰。
- Signal 漏检。
- Residual 分类错误。
- Guard Evaluation Exception。
- ReAct 执行遗漏。

人工标签：

- `TRUE_COMPOUND`
- `TRUE_SIMPLE`
- `SUPPORTED_MULTI_PLAN`
- `SUPPORTED_MULTI_DIMENSION`
- `ASK_PLAN`
- `PENDING_CONTINUATION`
- `UNSUPPORTED_OPERATION`
- `AMBIGUOUS`
- `INSUFFICIENT_EVIDENCE`

不能将未审定的差异直接当作算法正确。

### 15.5 异常率计算与指标定义（H7 增强）

**指标口径：**

```
Guard Exception Rate = GuardEvaluationExceptions / GuardEvaluationAttempts × 100%
```

- 分母遵循 §13.3 分母规则（纯 Ask 轮、Pending 优先轮、无 Plan 轮、OFF 轮、Bypass 不计入；SHADOW/ENFORCEMENT 分开；回放与生产分开）。
- 恰好等于 0.5% 按 BLOCKED 处理（严格小于才通过）。

**Micrometer 指标命名（接入既有 PrometheusMeterRegistry + /actuator/prometheus）：**

| 指标名 | 类型 | 含义 |
|---|---|---|
| `crcr_guard_evaluations_total` | Counter | Guard 评估次数（异常率分母），标签：`mode`、`endpoint`（V1/V2）、`plan_origin`、`decision` |
| `crcr_guard_exceptions_total` | Counter | Guard 评估异常次数（分子），标签：`mode`、`endpoint`、`exception_type`（异常类名分类，H7 系统性异常判定依据） |
| `crcr_guard_yield_total` | Counter | YIELD_REACT 裁决次数，标签：`mode`、`endpoint`、`plan_origin`、`reason_family` |
| `crcr_react_fallback_total` | Counter | 实际转 ReAct 次数（ENFORCEMENT 下 Yield 落地），标签：`mode`、`endpoint` |
| `crcr_guard_latency` | Timer | Guard 评估耗时，标签：`endpoint` |
| `crcr_guard_disabled_total` | Counter | 配置不可用兜底 OFF 次数（`GUARD_DISABLED`，不计入异常率），标签：`endpoint` |
| `crcr_guard_mode_changes_total` | Counter | 运行模式变更次数（§12.5 审计），标签：`from`、`to`、`endpoint` |

约束：

1. 指标标签不得携带用户请求原文、userId、conversationId 等隐私内容；`plan_origin`、`endpoint` 仅允许枚举值。
2. `exception_type` 取异常类名/分类枚举，不得拼接异常消息（消息可能含用户数据）。
3. 上述指标为 Phase 1A 交付物；当前代码中不存在，文档与实现不得声称其已存在。
4. 指标命名变更必须在第 18 节独立评审材料中同步说明。
5. Follow-up 场景（§7.5）必须在 `plan_origin=LEGACY_FOLLOWUP` 标签下独立可查：Yield 率、False Pass（含 `FOLLOWUP_TASK_REPLACEMENT`）、Fail-Closed 率均不得混入 `NEW_REQUEST` 流量合并统计，否则 Follow-up 专项回归（§14 J 组验收）不可验证。
6. `endpoint` 维度（V1/V2）必须可独立查询并支持全局聚合（Amended 2026-11-24 双端点保护）；Prometheus 端聚合查询不得把两端点行为差异掩盖在单一指标里；Shadow Gate 判定（§13.3 规则 8）按端点口径取数。

Guard 应保持轻量、确定性、无 LLM。

建议目标：

| Metric | Target |
|---|---|
| Guard Median | ≤ 5 ms |
| Guard P95 | ≤ 20 ms |
| Guard P99 | ≤ 50 ms |

必须实际测量。

Guard 不允许：

- LLM Call。
- Network Request。
- 不必要数据库扫描。
- 运行分析 Script。
- 高复杂度无界正则。
- 无界文本处理。
- 大规模反复 Plan 遍历。
- 可能导致系统阻塞的操作。

必须考虑正则表达式灾难性回溯风险与异常处理。

Ask Plan Priority 不得增加 Guard 延迟或产生额外模型调用。

### 15.6 Router / Probe / Agent Fallback 指标（Revised 2026-11-24）

全部指标带 `endpoint`（V1/V2）标签；分母、计算方式、收集时机必须明确；禁止将未定义的模型 Confidence 当作统计指标。

| Metric | 定义 |
|---|---|
| `rule_confirmed_simple_rate` | `ROUTE_RULE_CONFIRMED_SIMPLE` 请求数 / 进入 Router 的请求数 |
| `rule_uncertain_rate` | `ROUTE_RULE_UNCERTAIN`（含 CONFLICT/FAILURE fail-closed）请求数 / 同分母 |
| `rule_confirmed_complex_rate` | `ROUTE_RULE_COMPLEX_OBSERVED` 请求数 / 同分母（Mode C 延期，仅 Shadow 记录） |
| `direct_fast_path_rate` | 实际完成 Mode A Fast Path 的请求数 / 同分母 |
| `probe_rate` | 实际执行 Probe 的 Uncertain 请求数 / Uncertain 请求数 |
| `agent_fallback_rate` | 进入 Agent 路径的请求数 / Uncertain 请求数 |
| `potential_multi_objective_rate` | 规则识别出多目标风险结构的请求占比 |
| `potential_repeated_invocation_rate` | 规则识别出重复执行风险结构的请求占比 |
| `probe_success_rate` / `probe_failure_rate` | 按 §10.4 Probe State 分桶统计 / 执行了 Probe 的请求数 |
| `probe_evidence_reuse_rate` | Agent 复用 Evidence 完成的请求数 / 进入 Agent 且有 Probe 的请求数（正式执行后采集） |
| `direct_incomplete_detection_rate` | Agent 判定 Probe Evidence 不完整并补齐执行的请求数 / 进入 Agent 且有 Probe 的请求数 |
| `false_fast_path_rate` | 审定集中「规则判 Simple 但实际为复合/不完整」占比（Simple False Pass 的新架构口径） |
| `false_probe_rate` | 审定集中「规则判 Uncertain 但实为简单单问题且 Direct 本可完整覆盖」占比 |
| `simple_request_fast_path_coverage` | 简单单问题请求中实际走 Fast Path 的占比（§0 第 21 条 80% 目标的度量口径） |

审定方式沿用 §15.4 Shadow Mismatch Adjudication；`false_fast_path_rate` 与 Compound False Pass（§15.1）在新架构下的对应关系必须在 Shadow 审定报告中显式映射，不得双重计数。

---

## 16. Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback（Revised 2026-11-24 — 现役主路径架构）

### 16.0 核心流程

```text
User Request
    ↓
既有 Pending / Continuation 检查（§5.1，不变）
    ├── 有效 Pending Continuation → 既有续问处理（Router 不介入）
    └── 非有效 Pending Continuation
            ↓
LEGACY_FOLLOWUP 轮？（§6.2 PlanOrigin / 追问层判定）
    ├── 是 → §7.5 Option C R1–R8（不变）
    └── 否（NEW_REQUEST 主路径）
            ↓
Rule-Based Fast Path Router（§16.1，确定性规则，无 LLM）
    ├── RULE_CONFIRMED_SIMPLE（Mode A）
    │       ↓
    │   既有 Direct（planSingle()/planMulti() + Multi-Skill G1–G7）
    │       ↓
    │   既有参数抽取 → 单次 Script → 返回（零新增开销）
    │
    ├── RULE_UNCERTAIN（Mode B，默认兜底）
    │       ↓
    │   Direct Probe（§16.2，至多一次既有 Direct 执行尝试）
    │       ↓
    │   Probe Evidence（带完整元数据，非终态）
    │       ↓
    │   Evidence-Augmented Agent（§16.3，完整原始请求 + Evidence）
    │       ↓
    │   Agent 判定目标覆盖 + 证据可复用性
    │       ├── 可复用 → 复用 Evidence 完成回答
    │       └── 不可复用/不完整 → 继续执行所需 Tools/Skills
    │       ↓
    │   整合全部证据 → 完整回答
    │
    └── RULE_CONFIRMED_COMPLEX（Mode C — 延期，不纳入 Phase 1A MVP）
            ↓
        Shadow 期仅记录类别；实际按 Mode B 处理
```

### 16.1 Rule-Based Fast Path Router 契约

**职责边界**：Router 不负责完整理解自然语言、不做语义规划、不替代 Agent。它只回答一个问题：

> 这个请求能否被确定性规则安全地确认为简单单问题，从而进入既有 Direct Fast Path？

**强制约束：**

1. **禁止 LLM 路由**：不新增 LLM 做 `isSingleQuestion` 判断、不做 confidence 计算、不为简单请求新增独立 LLM Routing Round。既有参数抽取中已包含的 LLM 调用不要求移除，但不得为 Router 再增加一轮 LLM 调用。
2. **禁止伪概率**：不实现 `confidence: 0.92` 类无统计意义的数值。分类是三态规则判定；如实现 rule score，必须明确其为 deterministic rule score（非概率），且优先使用规则命中与冲突判定。
3. **三态分类**：`RULE_CONFIRMED_SIMPLE` / `RULE_UNCERTAIN` / `RULE_CONFIRMED_COMPLEX`（可选）；冲突与异常 fail-closed 为 Uncertain（§13、§10.4）。
4. **规则优先级**：Explicit Complex / Unsupported Structure > Uncertain / Ambiguous / Conflict > Confirmed Simple > Fallback Uncertain。
5. **Rule Set Version**：规则集必须版本化（Shadow 记录 Rule Set Version + Matched Rules + Route Reason，§10.1 Shadow Router 项）。
6. **不得堆关键词**：不通过增加大量关键词追求表面覆盖率；最小有效规则集必须先审查现有代码与真实请求样本确定。
7. **原始请求保护**：§9.3 边界与原始请求保护对 Router 同样适用。

**规则族（契约级定义，实施细节 Phase 1A 确定）：**

| 规则 | 方向 | 要点 |
|---|---|---|
| R-S1 | 确认简单 | 单一指标 + 单一主体/范围 + 无独立任务连接 + 无重复执行需求 + 无多步骤依赖 + 现有 Direct Plan 可表达 → SIMPLE |
| R-S2 | 确认简单 | 单一指标 + 多个过滤参数 ≠ 多个分析目标；不得因参数数量判复杂 |
| R-U1 | 多目标连接风险 | 「A和B/A以及B/A，同时查询B/分别」等结构；连接词命中≠多目标（「国库组和研发组的缺陷密度」可能单查询可覆盖）；无法可靠区分 → Uncertain |
| R-U2 | 同 Skill 多次执行风险 | 同指标不同维度/整体+排名/整体+明细等结构，且现有执行模型仅单 Invocation 时 → Uncertain；不得把「最高/TopN/人员维度」参数本身判复杂 |
| R-U3 | 排名/比较/聚合组合风险 | 整体+排名、总量+明细、均值+极值、比较+趋势等组合且规则无法确认单次执行可覆盖 → Uncertain；单一 Ranking/Comparison/Aggregation 不一律判复杂 |
| R-U4 | 指代/省略/歧义 | 「那个人/其中最高的/这个组/再看看/同时」等；指代可能指向历史上下文，也可能（首轮）是待发现实体表达；无法确定 → Uncertain |
| R-U5 | 不支持的任务形态 | 多目标独立执行/同 Skill 多参数执行/前序结果影响后续参数/需动态规划/Plan 无法表达/语义不明/规则冲突/未知结构 → Uncertain 或 Agent |

最终原则：**Router 只有在足够明确地确认请求属于简单单问题时才允许 Fast Path；其他一切无法确定的情况都不能默认当成简单问题。**

**与既有机制的分层**：Router 只作用于 `NEW_REQUEST` 主路径；`PENDING_CONTINUATION`（§5.1/§6）与 `LEGACY_FOLLOWUP`（§7.5）不经过 Router 分类，各自契约不变。

### 16.2 Direct Probe 契约

**定义**：Router 无法确认简单时，利用既有 Direct Execution 机制进行**至多一次**低成本初始执行尝试，产出供 Agent 使用的 Evidence。

Probe 不是：最终答案、完整请求执行、Agent Plan、成功请求提交、已完成全部目标的证明、新的 Skill 执行 Runtime。

**执行范围与边界：**

1. Probe 使用既有规划机制（`planSingle()` / `planMulti()`，含 Multi-Skill G1–G7）产出的 Plan；「一次 Probe」的确切含义（单 Invocation vs 单 Plan 集合执行）以现有代码实际执行模型为准，Phase 1A 审查后确定并在审计报告中记录。
2. **Invocation Limit：至多一次 Probe 执行尝试**，禁止连续多次尝试。
3. **Ask 边界**：Probe 仅针对 Executable Plan；纯 Ask 轮按既有 Ask/Clarification 机制处理（不 Probe、不进 Agent）；Probe 不与 Ask 轮并发，不消费 Pending（§6）。
4. **Probe State**：复用/适配既有 Result/Error/Execution State 类型（§10.4），不新建平行状态系统；`PROBE_NO_DIRECT_PLAN` / `PROBE_UNSUPPORTED` 时无执行发生，直接以完整原始请求进入 Agent。
5. **超时与失败**：沿用既有超时/失败机制；失败信息仅作为 Agent 诊断上下文。

**Evidence 元数据（最低集，DTO 字段名由 Phase 1A 依现有代码确定，不在架构层锁死）：**

- 原始请求；Probe 对应 Skill；Script 标识；实际执行参数；执行状态（Probe State）；返回数据或错误信息；数据来源；执行时间/可追踪标识；可复用性客观信息（参数范围、指标口径、覆盖维度）。

**隔离不变式（冻结，对应 §14 GC-11/GC-12）：**

- Probe **不提交**任何 Snapshot：Candidate 不得转为 Committed；Committed Successful Snapshot 与 Probe 前完全一致；Probe 不更新 Direct 成功执行历史（§5.9 对 Probe 同样适用，Probe 是"非提交性执行"）。
- Probe **不消费、不写入** Pending；不触发 §6.4 不变式所约束的任何状态变更。
- Probe 不得将原始请求标记为已成功；不得改变请求终态。
- Probe 的 Skill/参数不得冒充 Agent 最终 Plan；Agent 补充执行不得污染既有 Direct Plan 语义。
- PlanOrigin：Probe 使用的 Plan 沿用其既有来源标记（`NEW_REQUEST` 主路径产出），不得引入新 PlanOrigin 值，也不得将 Probe 执行记录为独立成功 Direct 执行历史（§6.2 语义不受影响）。

**Probe 失败语义**：`PROBE_EXECUTION_FAILED` / `PROBE_TIMEOUT` / `PROBE_EMPTY_RESULT` / `PROBE_NO_DIRECT_PLAN` / `PROBE_UNSUPPORTED` 均为正常分支——不得阻止 Agent 继续处理完整原始请求，不得据此将请求判为最终失败，不得计入异常率（§13）。

### 16.3 Evidence-Augmented Agent Fallback 契约

**任务目标（冻结）**：`Agent Goal = Original Full User Request`。禁止把目标缩减为「解释 Probe Result」或「完成 Probe 未完成的部分（而不告知完整目标）」。

**Context 组成（最低集）：**

1. Original Full User Request；2. 相关会话上下文；3. Probe Execution Status（Probe State）；4. Probe Skill/Script 元数据；5. Probe Parameters；6. Probe Result / Error；7. Evidence Reuse Instructions；8. Full Request Completion Instructions。

接入点必须复用现有 Context Assembly / Agent Prompt / Tool Result / Message History 机制。**禁止**：创建重复 Context Assembly 系统、绕过现有 Agent Runtime / Tool Calling / SSE、创建平行 Agent Executor、在 V1/V2 复制新 Agent 实现。

**Evidence Reuse 策略：**

- Agent 判定：Probe 数据与目标是否一致、参数范围/指标口径是否一致、数据是否足够、能否推导目标、是否需要额外 Script 调用、是否存在遗漏目标。
- 可复用 → 复用 Evidence；不可靠复用 → 继续执行必要的 Tools/Skills；可混合（复用 + 补充执行）。
- **不强制复用**：Probe 结果不要求必须复用。
- **不强制重复执行**：禁止无条件再次调用相同 Skill 相同参数；Evidence 充分时禁止重复执行（§14 GC-02/GC-09）。
- **不盲目信任**：Probe Success 不构成跳过覆盖分析的理由；Agent 必须以完整原始请求为基准判定目标覆盖，禁止因 Probe 成功而遗漏其他目标。
- **不过度分解**：单一排名/极值目标不得被机械拆成多目标（GC-02）；待发现的输出实体不得转换为空输入参数（吸收自 Amended-2 附录 §2）。
- **完成语义**：Agent 整合全部证据后给出覆盖完整原始请求的回答；Agent 无法完成时按既有 ReAct 失败路径处理，不得谎报完成。

**可观测性**：Agent 路径记录 Probe State、Evidence Reuse 决策（REUSE / ADDITIONAL_EXECUTION / MIXED / REJECTED）、最终完成状态；低基数枚举；带 endpoint 标签；不记录原始请求与敏感内容（§17 同样适用）。

### 16.4 与既有冻结契约的兼容矩阵

| 既有契约 | 状态 | 说明 |
|---|---|---|
| Option C / R1–R8（§7.5） | PRESERVED | 仅限 `LEGACY_FOLLOWUP`；与 Router 分层互不介入 |
| PlanOrigin（§6.2） | PRESERVED | 三值不变；Router/Probe/Agent 不新增值、不改语义 |
| Candidate/Committed Snapshot（§5.9） | PRESERVED + EXTENDED | Probe 列为"非提交性执行"，受同一隔离契约约束 |
| Whole-Request Yield（§11） | PRESERVED（划界） | 现役范围=§7.5；与 Probe 路径严格区分（§11 注记） |
| Ask Plan 优先（§5.1–5.4） | PRESERVED | 纯 Ask 轮不 Probe；混合轮既有语义不变 |
| Multi-Skill G1–G7 | PRESERVED | Probe 使用既有 planMulti() 完整候选集合；禁止 top-1 截断；MS-1~MS-11 全部适用 |
| 双端点（§5.8） | PRESERVED + EXTENDED | Router/Probe/Agent 双端点接入；v1 实施前置验证条件沿用并扩展至新组件 |
| Shadow（§12.2）/异常策略（§13） | UPDATED | 范围扩展至 Router/Probe（§13 注记、§15.6）；Shadow 零副作用原则不变 |
| Rollout（§19）/开关（§12.5） | UPDATED | 新增 §12.7 开关组；晋级门禁沿用 |
| §8 信号 / §9 Residual | PRESERVED（转角色） | 作为 Router 规则输入；§9 另行服务 §7.5 |
| Amended-2 目标覆盖附录 | SUPERSEDED-BY-ABSORPTION | 判定机制移入 Router 规则 + Agent 覆盖判定；保护性不变式（输出实体/UNKNOWN fail-closed/部分达成禁止）并入 §16.1/§16.3 |

---

## 17. Logging / Privacy / Observability

日志必须可审计，但不能无约束记录用户数据。

建议记录：

- Request Correlation ID。
- Guard Version。
- Feature Mode。
- Decision。
- Reason Code。
- Signal Family。
- Residual Category。
- Plan Count。
- Executable Plan Count。
- Ask Plan Count。
- Legacy Decision。
- Guard Decision。
- Exception Type。
- Latency。
- Rollback State。

用户原始请求、业务数据、敏感参数不得默认完整写入日志。

应优先：

- 脱敏。
- 长度限制。
- 结构化事件。
- 必要的采样。
- 访问控制。
- 既有日志规范。

Ask Plan/Pending 日志必须能够区分：

- Ask Plan 正常 bypass。
- Pending Continuation 正常 bypass。
- Guard 未运行。
- Guard 异常。
- 正常 Direct Decision。

不能将 Ask Plan bypass 计为 Guard 的算法成功或失败样本，除非该指标明确衡量的是路由整体行为，并且统计口径已定义。

---

## 18. Independent Review

必须执行独立评审。

若无法获得真正独立的 Reviewer，必须明确标注：

`SELF-REVIEW — NOT INDEPENDENT`

Review 必须覆盖：

- Guard Algorithm。
- Compound False Pass。
- Simple False Yield。
- Multi-Plan Regression。
- Ask Plan Priority。
- Pending Compatibility。
- Original Request Immutability。
- Residual Semantics。
- Fail-Closed Behavior。
- Guard Exception Rate。
- Shadow Isolation。
- Feature Flags。
- Rollback。
- Logging Privacy。
- Regex Performance/Safety。
- Test Coverage。
- Golden Matrix Completeness。
- ReAct E2E Evidence。
- Release Gates。

Ask Plan Priority 和 Guard Exception Rate Gate 必须是独立评审的明确检查项，不允许仅在总体检查中略过。

---

## 19. Rollout Plan

> **Revised 2026-11-24**：本 Rollout 框架（Stage 0–4 + §12.5/§12.7 开关 + §13 异常门禁）原样适用于新架构组件（Router / Probe / Agent Fallback），并新增以下阶段义务：
> - **Stage 0（Baseline）**追加采集：现有请求的简单单问题占比估计、Uncertain 形态分布（R-U1–R-U5 命中分布）、Fast Path 基线率（`simple_request_fast_path_coverage` 基线）。
> - **Stage 1（Shadow）**追加验证：Router 三态分类分布、规则冲突率、`false_fast_path_rate` / `false_probe_rate` 审定、GC-14 零副作用证明。
> - **Stage 2（Adjudication）**追加：L 组 Golden 全量审定；Probe State 分布合理性审定；Evidence Reuse 率可行性评估。
> - **Stage 3（Controlled Enforcement）**追加：80% Fast Path 目标实测（§0 第 21 条）、Compound False Pass = 0 验证、Probe 隔离（GC-11/12）生产证据。
> - 任何阶段 Router 规则集变更 = Rule Set Version 变更，必须重新过该阶段门禁。

### Stage 0 — Baseline

记录：

- Branch。
- Commit。
- Working Tree。
- 现有测试数量及结果。
- Legacy Direct Hit Rate。
- Direct Single/Multi 分布。
- LLM Calls。
- Pending 行为。
- Ask Plan 行为。
- Golden Baseline。
- ReAct 基线。

### Stage 1 — Shadow

- Guard 运行。
- Legacy 继续实际路由。
- Guard 只记录决策。
- Ask Plan Priority 通过观测和测试验证。
- Guard 异常不会影响用户。
- 收集 Shadow Metrics。

### Stage 2 — Adjudication

- 审定 Mismatch。
- 分类 False Pass/False Yield。
- 审定 Ask Plan。
- 审定 Multi-Plan。
- 审定 Pending。
- 审定 Residual。
- 修复所有严重问题。
- 验证异常率门槛。

### Stage 3 — Controlled Enforcement

只有在全部晋级门禁通过后：

- 在受控范围启用 Enforcement。
- 监控 Guard Exception Rate。
- 监控 ReAct Yield Rate。
- 监控 Direct Hit Rate。
- 监控 LLM Cost。
- 验证 Rollback。

### Stage 4 — Default ON

仅当全部 Gate A–I 通过，且 Controlled Enforcement 运行结果符合要求，才能 Default ON。

Default ON 必须独立变更、独立审查、独立提交。

---

## 20. Acceptance Gates

### Gate A — Golden Matrix

- A–I 所有 Mandatory Tests 通过。
- Compound Challenge Set Compound False Pass = 0。
- Simple 请求无重大误拦截。
- Presentation Residual 保持兼容。
- Multi-Plan 保持兼容。
- Ask Plan Priority 100% 通过。
- Pending 100% 通过。
- Guard Exception 行为符合契约。
- Reason Code 可追踪。

### Gate B — Legacy Regression

- 原有测试全部通过。
- 测试数量及执行结果完整记录。
- Selector 无意外变化。
- Script 无意外变化。
- ReAct 无意外变化。
- SSE 无意外变化。
- Pending/Snapshot 无意外变化。
- v1/v2 除 §5.8 Guard 接入及其实施前置条件所要求的必要改造外，无意外变化（Amended 2026-11-24 双端点保护）。

### Gate C — Multi-Plan

- `planMulti()` 保持可达。
- Supported Multi-Plan Regression = 0。
- Plan 内容正确。
- 参数正确。
- 没有重复执行。
- 没有无必要 LLM 调用。

### Gate D — Ask Plan & Pending

- Ask Plan 优先机制通过。
- Ask Plan 不进入 Executable Guard 判定（判定对象），混合轮 Executable 仍受判定（§5.6）。
- Ask Plan 不因参数缺失被 Guard Yield。
- §5.7 决策表 12 行逐行测试通过。
- Plan Origin 显式标记测试通过（NEW_REQUEST / PENDING_CONTINUATION / LEGACY_FOLLOWUP 判定正确，无文本推断）。
- Service 层测试通过（v1 与 v2 各执行一遍，Amended 2026-11-24 双端点保护）：Direct 放行、Yield 落地（§11 Whole-Request Yield）、Pending Bypass、纯 Ask 绕过、混合轮三情形（§5.6 A/B/C）、LEGACY_FOLLOWUP 判定（§7.5）。
- v1 保护与兼容测试通过：v1 接入同一 Guard 核心（§5.8），且 v1 既有 SSE 协议（含内网前端反问轮纯一次性 text 事件约束）、Clarification、Pending、Snapshot 行为保持兼容；v1 Yield 落地路径存在性已按 §5.8 v1 前置验证条件 1 确认。
- Yield 副作用断言：Yield 时无 Direct Tool 执行、无 Candidate Snapshot 提交/覆盖（§5.9）、Guard 前无 dimensionState 写点。
- Snapshot 生命周期测试通过：Direct 失败不提交成功 Snapshot、ReAct 不自动更新 Snapshot、连续多轮候选污染测试（§5.9 末节 S1→S2→Turn3 断言）。
- §14 J 组全部用例通过（含 J12-J15 原因码、J18-J20 Fail-Closed）。
- §6.4 不变式 P1-P3 / A1-A5 测试全部通过（含四个 pending 写入点双向断言、Yield 清理 P2）。
- Pending 全部通过。
- 无续问循环。
- 无状态污染。
- 无 Clarification Regression。

### Gate E — Shadow

- 达到最低审定样本量（样本不足不得以比例达标替代）。
- Guard Exception Rate 严格小于 0.5%（分母遵循 §13.3 规则；恰好 0.5% BLOCKED）。
- 异常按类型分类记录；无系统性异常（同类输入 ≥3 次稳定复现即 BLOCKED，§13.3）。
- SHADOW 与 ENFORCEMENT、回放与生产流量、v1 与 v2 端点的异常率分开统计并可分别出示（§13.3 规则 4/5/8）；任一端点不达标即该端点 BLOCKED。
- 配置不可用（GUARD_DISABLED）事件不计入异常率且可审计区分（§12.6）。
- Compound False Pass = 0（Challenge Set）。
- Simple False Yield ≤ 1%。
- Supported Multi-Plan Regression = 0。
- Ask Plan Interference = 0。
- Pending Interference = 0。
- 无未解决严重异常。
- 无未解决严重 False Negative。

### Gate F — ReAct E2E

- 所有 Mandatory E2E 通过。
- 使用真实模型。
- 使用真实 Tool。
- 使用真实数据。
- 所有请求目标有有效执行证据。
- 不能仅靠最终回答文字证明执行。

### Gate G — Independent Review

- 独立评审完成。
- 无未解决 P0/P1。
- Ask Plan Priority 被明确审查。
- Fail-Closed/Availability Tradeoff 被明确审查。
- Exception Rate Gate 被明确审查。
- Rollback 被明确审查。

### Gate H — Rollback

- Guard 可以关闭。
- Legacy Routing 可以恢复。
- Rollback 测试成功。
- 不依赖重新部署才能完成必要回退：ENFORCEMENT → OFF 必须通过 §12.5 运行时切换机制（DB 配置 + 有界 TTL 缓存）实际演练验证，静态 `@Value` 开关不满足本条。
- 配置不可用兜底 OFF（§12.6）经过测试。
- 模式变更审计记录可查。
- 无持久化不兼容状态。
- Rollback 后 Legacy Golden Tests 通过。

### Gate I — Default ON

只有 Gate A–H 全部通过：

- Default ON 变更单独审查。
- Shadow 结果归档。
- Exception Rate 结果归档。
- ReAct E2E 证据归档。
- Independent Review 归档。
- Rollback 证据归档。
- 完成最终决策记录。

### Gate J — Rule Router / Probe / Agent Fallback（Revised 2026-11-24）

新架构组件进入 Controlled Enforcement 前必须满足：

- §14 L 组（GC-01–GC-16）全量通过，双端点覆盖。
- `false_fast_path_rate` 与 `false_probe_rate` 审定结果在可接受阈值内（阈值在 Shadow 审定阶段基于基线确定并记录，不得先启用后定标准）。
- Compound False Pass（GC-01 口径）= 0。
- GC-11/GC-12 Probe 隔离证据齐全（Snapshot/Pending/执行历史零污染）。
- §12.7 全部开关的独立回滚演练证据。
- `simple_request_fast_path_coverage` 实测值与目标差距记录在案（不达标不阻断 Enforcement，但必须记录并制定规则集改进计划）。

---

## 21. Failure Policy

任何以下情况均不得以“总体测试通过”掩盖：

- Compound False Pass。
- Ask Plan 被 Guard 错误 Yield。
- Pending 被破坏。
- Supported Multi-Plan 被回归。
- 参数污染。
- 重复执行。
- 原始请求被篡改。
- Guard Shadow 影响实际 Legacy 路由。
- Guard Exception 未被记录。
- Enforcement 异常绕过 Fail-Closed。
- Exception Rate 超过 0.5%。
- 存在未解决的严重异常。
- ReAct E2E 仅文本宣称完成而无执行证据。
- Rollback 无法完成。

异常率达标不能抵消单个严重错误。

---

## 22. Deliverables

Phase 1 完成时必须交付：

1. CRCR Guard 实现。
2. Ask Plan Priority 兼容实现（仅在现有逻辑无法满足契约时进行必要改动）。
3. Guard Decision Model。
4. Reason Code 定义。
5. Feature Flag。
6. Shadow Mode。
7. Enforcement Mode。
8. Guard Exception Handling。
9. Exception Rate Metrics（含 §15.5 `crcr_guard_*` 指标定义与实现）。
10. Structured Logging。
11. Golden Matrix Tests。
12. Legacy Regression Evidence。
13. Shadow Dataset 与审定结果。
14. ReAct E2E Evidence。
15. Plan Origin 显式标记机制（§6.2，含 `DirectPlanningResult` 载体，含测试）。
16. Pending 写入不变式测试（§6.4 P1-P3 / A1-A5）。
17. Candidate Snapshot 与 Committed Successful Snapshot 生命周期隔离实现与测试（§5.9，含连续多轮污染测试）。
18. Context-Aware Follow-up Guard 实现与 §14 J 组 Golden 测试（§7.5）。
19. 运行时模式切换与回滚配置（§12.5 DB 配置 + TTL 缓存，含切换演练证据）。
20. Independent Review Report。
21. Rollback Test Report。
22. Performance Report。
23. Architecture Decision Record。
24. Implementation Report。
25. Final Acceptance Decision。
26. 双端点回归证据（Amended 2026-11-24）：v1/v2 端点级 Guard 回归、Multi-Skill G1-G7 双端回归、v1 SSE 兼容测试、§5.8 v1 实施前置验证条件 1-3 的排查证据。
27. Rule-Based Fast Path Router 实现（§16.1，含 Rule Set Version 化与规则命中记录）。
28. Direct Probe 生命周期实现（§16.2：Trigger/Execution Limit/Probe State/Evidence/隔离不变式，含 GC-11/GC-12 测试）。
29. Evidence-Augmented Agent Context 实现（§16.3：原始请求注入/Evidence 注入/Reuse 决策记录，复用现有 Context Assembly，含 GC-01/02/09/10 测试）。
30. §12.7 开关组实现与独立回滚演练证据；§14 L 组 Golden 全量报告；§15.6 指标实现。

---

## 23. Commit / Release Contract

实施期间：

- 按独立、可审查的阶段提交。
- 不允许将所有改动混成一个巨大 Commit。
- 每个 Commit 必须经过相关测试。
- Commit Message 必须描述实际变更。
- 不得在测试失败时宣称阶段完成。
- 不得提交未验证的默认 Enforcement。
- 不得在未满足 Gate E 前启用 Controlled Enforcement。
- 不得在未满足 Gate A–H 前 Default ON。

阶段性提交应区分：

1. Guard Contract / Models。
2. Guard Algorithm。
3. Ask Plan Compatibility。
4. Shadow Metrics / Logging。
5. Golden Tests。
6. Shadow Validation Fixes。
7. Enforcement Feature Flag。
8. Rollback。
9. Default ON（最后独立提交）。

是否推送必须遵守实施任务书中的 Git 约定与门禁。

---

## 24. Non-Claims

Phase 1 完成后，不能宣称：

- 所有用户 Goal 已被识别。
- 所有请求目标一定会被执行。
- Direct Coverage 已得到形式化证明。
- ReAct 一定完整执行复合请求。
- ReAct 的 Early Termination 风险已经消除。
- Residual Empty 代表请求完整。
- Direct Execution Success 代表 Request Success。
- Ask Plan 的放行代表请求已完成。
- Fail-Closed 代表系统可用性问题已解决。
- 0.5% Exception Rate 代表 Guard 已具备统计安全保证。

这些能力必须由后续 Request Goal Modeling、Execution Evidence、Coverage Verification 等阶段解决。

---

## 25. Final Acceptance Decision Template

实施完成时必须使用以下模板：

### Overall Status

- `ACCEPTED — DEFAULT ON`
- `ACCEPTED — SHADOW ONLY`
- `BLOCKED — ACCEPTANCE GATES NOT MET`
- `REJECTED — ARCHITECTURE CONTRACT VIOLATION`

### Evidence

- Baseline:
- Commit:
- Branch:
- Tests:
- Golden Matrix:
- Ask Plan Priority:
- Pending:
- Multi-Plan:
- Shadow Sample Count:
- Guard Exception Count:
- Guard Exception Rate:
- Compound False Pass:
- Simple False Yield:
- ReAct E2E:
- Independent Review:
- Rollback:
- Performance:
- Feature Flag:
- Known Issues:

### Gate Status

- Gate A:
- Gate B:
- Gate C:
- Gate D:
- Gate E:
- Gate F:
- Gate G:
- Gate H:
- Gate I:

### Unresolved Risks

必须列出所有尚未解决的风险，禁止省略或用“无重大问题”代替具体记录。

### Final Decision

由证据决定状态，不得仅依据开发者自评。

---

## 26. Final Architecture Statement

Phase 1 的 CRCR Guard 是一个确定性、保守的 Request Coverage Routing Guard。

它保护现有 Direct Skill Execution，降低复合请求被错误缩减为单一执行任务的风险，同时保留简单请求的低延迟、低成本路径。

它必须兼容现有 `planSingle()`、`planMulti()`、Ask Plan、Clarification、Pending、Multi-Plan、ReAct 和 Legacy Routing。

**纯 Ask Plan 轮次整体绕过 Guard；混合轮次中 Ask Plan 豁免判定，但同轮 Executable Plan 仍须基于完整原始请求与完整 Plan 集合接受 Guard 风险判定（§5.5-§5.7）。参数缺失且已由 Ask Plan 承接的请求必须继续走既有反问机制，不能被 Guard 误判为参数歧义而转入 ReAct。**

**Legacy Follow-up 轮次采用 Option C（Context-Aware Follow-up Guard，§7.5）：既不豁免也不按普通新请求重判，而是基于上一轮成功 Direct 上下文、当前参数证据与 Plan 集合判定；Guard 不能凭空创建 Direct Plan，历史上下文缺失时 Fail-Closed，Candidate Snapshot 与 Committed Successful Snapshot 生命周期严格隔离（§5.9）。**

**Guard 采用双端点保护（Amended 2026-11-24）：v1（`/ai/chat`）与 v2（`/v2/ai/chat`）均必须接入同一 Guard 核心逻辑，任一端点不得绕过 Guard 判定；Guard 位于服务层、不进入共享 `DirectSkillExecutor`；两端点保留独立 SSE 协议与处理链，禁止跨端点状态泄漏；运行模式按端点独立配置，异常率按端点分开统计与晋级。v1 接入前必须完成 §5.8 实施前置验证条件 1-4。**

**Guard 同时承担请求目标覆盖与达成判定（Amended-2 2026-11-24，附录《Objective Coverage & Fulfillment Guard Contract》）：语义相关的 Plan 集合不一定是充分的 Plan 集合。Direct Execution 仅在全部已识别 Objective 被既有 Direct 能力集体覆盖（无 INCOMPLETE、无关键 UNKNOWN）时放行；否则整轮 `WHOLE_REQUEST_YIELD`，原始完整请求进入 ReAct，禁止部分 Direct、禁止静默丢弃未覆盖目标、禁止把待发现的输出实体降级为空输入参数。该判定不改写 Multi-Skill planner/executor（G1–G7 保持独立冻结）。**

**架构修订（Revised 2026-11-24）——现役主路径架构为 Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback：规则确认的简单单问题保持既有 Direct Fast Path（零新增 LLM 开销，目标 ≥80% 覆盖）；规则无法确认的请求（默认兜底）经至多一次非提交性 Direct Probe 获取 Evidence，由 Agent 以完整原始请求为任务目标完成回答——复用证据但不强制复用、不强制重复执行、不得静默遗漏任何目标。Probe Success ≠ Request Success；Probe 不提交 Snapshot、不消费 Pending、不冒充 Agent Plan。禁止「部分 Direct + 仅剩余请求交 ReAct」。旧 LLM-first 方向与主路径 CRCR Guard 判定机制废止（Superseded）；Amended-2 目标覆盖判定机制被吸收（其不变式并入 §16）。Mode C 延期不纳入 Phase 1A MVP。Option C（§7.5）、R1–R8、PlanOrigin、Snapshot 隔离、Ask 优先、G1–G7、双端点保护全部保留。**

**Guard 在 Enforcement 阶段采用 Fail-Closed，但该安全策略必须受到 Shadow 异常率硬门槛、运行监控、Feature Flag 和 Rollback 的约束。Shadow Exception Rate 超过或等于 0.5% 时，禁止进入 Controlled Enforcement；系统性异常（同类输入稳定复现）无论总体比例均阻断晋级。异常率达标也不能替代异常归因和其他验收门禁。**

CRCR 的最终价值不是增加一个复杂的 Agent，而是以最小、可审计、可回滚的确定性机制，守住 Direct Fast Path 与请求完整性风险之间的边界。

本阶段必须遵循：

> Preserve Direct Capability. Prioritize Ask Plans. Detect Coverage Risk. Yield Whole Request. Fail Closed on Enforcement Exceptions. Control Availability Risk. Never Claim Coverage Proof.

**PHASE 0.1 — FROZEN（2026-11-24）。** 本文档为冻结版契约；U-1 已闭合为 Option C（§7.5），Snapshot 副作用契约已补齐（§5.9）。**AMENDED 2026-11-24：双端点保护（Dual Endpoint Protection）已并入本契约（§0 第 16 条、§5.8、§6.2、§12.5、§13.3、§14、§15.5、§20、§22、§26），原 v1 Legacy 豁免条款废止。** **AMENDED-2 2026-11-24：请求目标覆盖与达成 Guard（Request Objective Coverage & Fulfillment Guard）已并入本契约（头部 AMENDED-2 记录、§7.5 R4、§10.1、§14 K 组、§26）；同日 REVISED 2026-11-24 架构修订将其判定机制吸收取代。** **REVISED 2026-11-24：架构修订 Rule-Based Fast Path Router + Direct Probe + Evidence-Augmented Agent Fallback 已并入本契约（头部 REVISED 记录、§0 第 17-22 条、§2.3 划界、§5.10、§7 注记、§8/§9 角色修订、§10.4、§11 划界、§12.7、§13 注记、§14 K 组重映射 + L 组、§15.6、§16 全章、§19/§20 Gate J、§22 第 27-30 项、§26）；旧 LLM-first 方向与主路径 CRCR Guard 判定机制废止；附录《Objective Coverage & Fulfillment Guard Contract.md》标注 SUPERSEDED-BY-ABSORPTION。后续变更须走正式变更评审，Phase 1A 实施必须与当前修订版完全一致。**
