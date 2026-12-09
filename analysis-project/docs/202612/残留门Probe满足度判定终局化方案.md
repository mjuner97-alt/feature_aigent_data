# 残留门 Probe 满足度判定终局化方案（Probe Satisfaction Judge）

> 2026-12-03 立项。状态：方案落盘，标注【拍板】的条目为默认口径，可推翻。
> 关联：`docs/202611/Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2.md`（§14~§18 / §20~§22 / §30.2 / 1A-4 / 1A-6 / 1A-8）、`残余门变体消纳方案.md`、`残留门通用排除词`（第四 Tab）。

---

## 1. 背景与动机

### 1.1 现状链路（代码锚点）

PROBE 轮（残留门 UNCERTAIN → `RouteCode.PROBE_THEN_AGENT`）当前的完整动线：

```
DirectRouteSeam.intercept (B点)
  → Verdict.PROBE
    → V2ChatStreamServiceImpl.runProbeThenAgent (:600)
        ① 维度解析卡片 + 已匹配技能进度
        ② DirectProbeExecutor.probe(plans)          — 只读探测（ProbeBudget 有界）
        ③ renderProbeOutcome                        — PR-1/PR-2 渲染 + answer_partial
        ④ stashProbeEvidence                        — AgentFallbackContext → ProbeEvidenceStore
        ⑤ launchAgentStream（finally 无条件落穿）     — LLM Agent 整轮接管
```

问题：**探测轮无论探测结果是否已经完整回答了用户问题，都无条件烧一整轮 LLM Agent**。内网慢模型场景下，很多残留门 PROBE 轮的探测结果其实已覆盖全部需求（残留词只是口语变体，或 residual 判定偏保守），Agent 轮纯属重复劳动——多等几十秒、多花 token，还引入 Agent 复述/改写已渲染数据的风险。

### 1.2 提案（2026-12-03 用户拍板立项）

探测直执跑完后，**单独用模型判一次**：已执行出的结果是否已满足用户需求。

1. 是 → 直接结束（不发 Agent 轮）；
2. 否 → 走现在的 LLM 链路，且**要求 LLM 只补齐未完成的指标**。

本质：给残留门补一个「判定终局化」闭环——残留门说"不确定"，探测实弹验证一次，判定器裁决验证结果够不够；够了就终局，不够就把缺口精确交给 Agent。

---

## 2. 目标与非目标

**目标**

- G-1：探测结果已满足需求时，PROBE 轮在探测渲染后直接终局，不落 Agent。
- G-2：判定为"部分满足"时，Agent 轮以明确的未覆盖指标清单为补齐目标（prompt 层收窄），避免复述已渲染数据。
- G-3：判定器任何失败（超时/异常/输出不可解析/不确定）一律 fail-closed 回到现状行为——判定器只能"省一轮"或"标注缺口"，**永远不能把该答的答丢**。

**非目标**

- 不改 DirectRouter 的路由判定（残留门/覆盖门判 PROBE 的逻辑不动，本次只动 PROBE 之后的分流）。
- 不动 Probe 六态机、ProbeBudget、写点三分类（WP-2）、PR-1~PR-7 渲染契约。
- 不给 DIRECT_FAST_PATH / AGENT_FALLBACK（无探测）轮加判定——没有探测证据，判不了。
- v1 链路不动。

---

## 3. 契约张力与修订口径（关键，必须先说清）

本方案触碰 Phase 0.1 契约的两条**冻结不变式**，必须显式修订而非悄悄绕过：

### 3.1 PB-1 / WC-1：「Probe Success ≠ Request Success/Completion」（冻结不变式）

现行契约禁止把探测成功当请求完成（PB-1 冻结、WC-1、ISO-7）。本方案**不是**取消该不变式，而是把完成判定权从"Agent 流自然结束"扩展为"**显式判定步骤的 SATISFIED 裁决**"：

- 完成的依据不是"探测有数据"（那才是原禁令要防的），而是"判定器对照原始请求逐指标核对后确认覆盖"；
- 判定器输出 SATISFIED 的门槛（§5.3）远高于"有数据"；
- 开关 OFF 时该不变式逐字节保留。

【拍板】口径：新增条款 **J-1（判定终局化）**——"Probe 满足度判定器的 SATISFIED 裁决 = 本轮请求终局，替代 Agent 流收尾；判定器非 SATISFIED 或任何失败时不变式原样生效"。参照 11/18 目录指标级判定终局化（tool_catalog）的先例：判定终局化 = 判定权威上移，不是语义放宽的口子。

### 3.2 WC-4：「整轮让位原子性——禁止部分 Direct + 剩余交 ReAct」（冻结）

"要求 LLM 仅完成未完成的指标"字面上像"部分让位"。修订口径：

- 【拍板】**指令层收窄（advisory narrowing），非机械部分让位**：Agent 仍接收完整原始请求 + 全量证据（NG-12 不动），判定结果只是注入的证据块里**新增一段已覆盖/未覆盖指标清单**，prompt 指令从"识别全部目标"调整为"已覆盖目标引用不重绘，补齐未覆盖指标"；同时**保留**既有"可自行判断是否重新执行"（ACX-1）与"无法完成如实声明"（职责 5）两条兜底——Agent 认为判定不可信时仍可重跑全部。
- 让位的原子性没破：整轮（探测段 + Agent 段）仍是一个请求的一次让位，Agent 拿到的上下文完整。

### 3.3 ISO-1 / ISO-5：SATISFIED 终局轮不写执行历史

判定终局轮的探测结果**仍然不 recordResult、不提交 Snapshot、不消费 Pending**（写点三分类维持）。代价：追问层 Guard 拿不到 Committed Snapshot，按 PR-6 既有拍板 fail-closed 转 Agent 承接——已接受，不新增机制。

【拍板】SATISFIED 终局轮**不补记** recordResult。理由：补记会破坏 ISO 台账与 WP-5 状态指纹断言，且"探测结果当正式答案"正是 PB-1 要防的事；追问承接已有 PR-6 出路。

### 3.4 H7 异常率口径

判定器超时/失败/解析失败均为正常分支（同 E-8 精神），不计入运行时异常率。

---

## 4. 判定器设计

### 4.1 时机与触发条件

插入点：`runProbeThenAgent` 内，③渲染、④证据暂存之后，⑤`launchAgentStream` 之前。

触发判定需同时满足：

| # | 条件 | 不满足时 |
|---|---|---|
| T-1 | `harness.a2a.probe.satisfaction-judge.enabled=true` | 直接落 Agent（现状） |
| T-2 | `outcome.state() == PROBE_SUCCESS` | 直接落 Agent（无数据判了也判不出"满足"） |
| T-3 | 判定器可用（client 注入成功） | 直接落 Agent |

即：判定器只在"探测有数据"这一种状态下工作；EMPTY/TIMEOUT/FAILED/NO_DIRECT_PLAN/UNSUPPORTED 五态一律维持现状。

### 4.2 判定器输入

新类 `v2/probe/ProbeSatisfactionJudge`，至多一次（PB-2 精神，天然满足——调用点唯一）。

| 输入 | 来源 | 用途 |
|---|---|---|
| 原始问题原文 | `question` | 判定基准（WC-2：以原始 Request 为基准） |
| 探测结果明细 | `ProbeOutcome.results()`：per-invocation 的 stdout（已按 `ProbeBudget.maxResultChars` 截断）+ status + params | 核对依据 |
| 已覆盖指标词 | `ProbeEvidenceMapper.coveredMetrics` 轨道（per-invocation `plan.extraction().metrics()`） | 与指标词表对齐 |
| 路由缺口上下文 | `RouterDecision.coverage().gaps()` 描述 + `reasonCodes`（含残留门残余描述、`SIGNAL_OUT_OF_DIRECT_COVERAGE` 等） | 告诉判定器"路由为什么不确定"，残留词清单是核对重点 |

不注入：维度状态、会话历史（判定是一次性、无状态的）。

### 4.3 判定器输出与裁决阈值

结构化 JSON（沿用 2026/10/08 Compaction marker JSON 化拍板的结构化口径，防小模型自由发挥）：

```json
{
  "verdict": "SATISFIED | PARTIAL | UNSURE",
  "covered": ["指标/维度，确认已被探测结果覆盖"],
  "unmet": ["指标/维度，探测结果未覆盖"],
  "reason": "一句话归因"
}
```

裁决规则（fail-closed 单向门）：

| verdict | 行为 |
|---|---|
| `SATISFIED` | **终局**：直接收尾（§5），不落 Agent |
| `PARTIAL` | 落 Agent + 注入 unmet 清单（§6），covered 目标引用不重绘 |
| `UNSURE`（或 JSON 解析失败 / 超时 / 异常 / verdict 非法值） | 落 Agent，注入跳过判定段，指令维持现状（完整原始请求十二职责） |

判定器只能命中 SATISFIED 收尾这一条捷径；其余一切路径都回到现状行为。**没有"部分收尾"**——PARTIAL 必须走 Agent。

### 4.4 判定 prompt 要点（防误判 SATISFIED）

误判 SATISFIED 是本方案最大风险（把用户真实需求截断在探测结果上，比多花一轮 Agent 贵得多）。prompt 强制：

1. 先从原始问题中穷举全部需求点（指标 / 维度 / 部门 / 时间范围 / 比较关系 / 排序），再逐点在探测 stdout 中找**显式对应**——找不到显式对应即 uncovered；
2. 路由缺口上下文里列出的残留词/未消纳词，必须在 stdout 中找到对应数据才算 covered，否则一律 unmet；
3. 探测段 status 非 EXECUTED/SUCCESS 的 invocation 不能作为任何需求点的覆盖依据；
4. 拿不准一律给 UNSURE（宁多跑一轮 Agent，不误终局）。

### 4.5 模型实例与预算

| 项 | 默认 | 说明 |
|---|---|---|
| 模型实例 | `harness.a2a.probe.satisfaction-judge.model-instance` 默认空 = `default-model`（glm-main） | 【拍板】默认主模型而非 light-classifier：误判代价不对称（SATISFIED 误判截断真实需求 vs 多一轮 Agent 只有延迟成本），质量优先；内网灰度若延迟敏感可切 light-classifier 观察 |
| 判定超时 | `harness.a2a.probe.satisfaction-judge.timeout-millis` 默认 30000 | 超时 = UNSURE fail-closed |
| 调用次数 | 每请求至多 1 次 | 调用点唯一，天然有界 |

---

## 5. SATISFIED 终局收尾链路

### 5.1 收尾动作（复用直执轮收尾语义，`runDirectExecution` :954-1000 同款）

```
strategy.sendThink(ctx, ThinkPayload.done("分析智能体"))
→ strategy.sendText(ctx, TextPayload.chunk(ctx.answerContent 全文, true))   # done/finish 终态事件
→ ctx.traceCtx.markSuccess()
→ ctx.emitter.complete()
→ cleanup.run()        # 含 clearProbeEvidence（:740 既有单轮生命周期）
```

前端零改动：探测段已通过 `answer_partial`（非终态）先渲染（2026-11-30 拍板既有协议），done 终态事件整段替换/收尾——pm 与 Vue 双端对"answer_partial → done"时序的支持就是现状 probe 轮既有契约，终局轮只是把"Agent 结论"换成"探测结果本身"。

### 5.2 与 ISO 体系的一致性

- 终局轮仍走 `ProbeDomainMarkers.enter/exit` 域标记作用域（探测执行期），SKIP 类写点照常跳过；
- 终局轮**不**调用 `directSkillExecutor.recordResult`（§3.3 拍板）；
- `stashProbeEvidence` 照常执行（先暂存再判定；SATISFIED 时轮末 clear 既有逻辑自然清理，不留脏证据）。

### 5.3 顺序细节

判定发生在 `stashProbeEvidence` **之后**：无论 verdict 是什么，证据束都已暂存——PARTIAL/UNSURE 落 Agent 时注入逻辑直接可用；SATISFIED 时轮末清理。判定不引入新的暂存时序。

---

## 6. Agent 侧「仅补齐未完成指标」注入改造

### 6.1 数据通路

`AgentFallbackContext` 增加可空字段 `JudgeResult judge`（record：`verdict / covered / unmet / reason`）；`stashProbeEvidence` 在判定完成后以 `withJudge(...)` 重建暂存条目。`ProbeEvidenceBundle` / `ProbeEvidenceMapper` **不动**（判定是轮级属性，不是证据条目属性）。

### 6.2 `EvidenceInjectionHook.render()` 扩展

判定段插入在"探测执行状态"行之后：

```
<满足度判定 verdict=PARTIAL reason="…">
已覆盖（引用不重绘）: 端到端周期[杭三, 2026Q4], 端到端周期[杭三, 2027Q1]
未覆盖（需你补齐）: 加班时长
</满足度判定>
```

指令块按 verdict 分支：

- **PARTIAL**：职责 1 改写为"原始请求中的以下目标已由探测覆盖并已渲染给用户（见上），**只补齐未覆盖目标**，需引用已渲染数据时引用不重绘"；职责 5（交付前验证）保留；ACX-1"可自行判断是否重新执行"保留（§3.2 兜底）。
- **UNSURE / 判定缺失**：指令块逐字节现状（完整原始请求十二职责）。
- SATISFIED 不会出现在 Agent 注入里（终局轮不落 Agent）。

### 6.3 测试影响

`EvidenceInjectionHookTest` 既有断言（render 全量文本比对）需按新段扩展；判定缺失路径的"逐字节现状"必须有等价性断言。

---

## 7. 开关与配置

```properties
# Probe 满足度判定终局化 (2026-12-03 立项): PROBE_SUCCESS 轮探测渲染后由模型判定
# 是否已满足原始需求; SATISFIED 直接终局不落 Agent, PARTIAL 注入未覆盖指标清单
# 让 Agent 仅补齐缺口, UNSURE/失败 fail-closed 回现状。默认 false = 行为与现状一致。
harness.a2a.probe.satisfaction-judge.enabled=false
harness.a2a.probe.satisfaction-judge.model-instance=
harness.a2a.probe.satisfaction-judge.timeout-millis=30000
```

dev（`application-dev.properties`）：`enabled=true`。
内网：灰度时显式开 `true`，观察两个指标——①SATISFIED 终局率（决策日志 `satisfaction-judge` 行）；②误终局率（终局轮后用户追问/重问同一问题的比例，靠 trace + 会话观察）。

---

## 8. 改动清单

| 文件 | 动作 |
|---|---|
| `v2/probe/JudgeVerdict.java` | 新建：enum `SATISFIED / PARTIAL / UNSURE` + record `JudgeResult(verdict, covered, unmet, reason)` |
| `v2/probe/ProbeSatisfactionJudge.java` | 新建：输入组装（§4.2）+ prompt + JSON 解析 + 超时 + fail-closed |
| `v2/probe/AgentFallbackContext.java` | +可空 `judge` 字段（`of()` 现有重载保留 + `withJudge`） |
| `v2/service/impl/V2ChatStreamServiceImpl.java` | `runProbeThenAgent` 插判定步 + SATISFIED 终局收尾路径（§5.1）；`stashProbeEvidence` 后 `withJudge` 回写 |
| `v2/hooks/EvidenceInjectionHook.java` | `render()` +判定段 + PARTIAL 指令分支（§6.2） |
| `v2/config/V2SkillConfig.java` | `probeSatisfactionJudge` bean（模型 client 复用既有实例注册表装配）+ `setProbeSatisfactionJudge` 注入 stream 服务（与 `setDirectProbeExecutor` :158 同款 optional 注入） |
| `application.properties` / `application-dev.properties` | §7 三键 + dev=true |
| `test/.../probe/ProbeSatisfactionJudgeTest.java` | 新建：JSON 解析 / 非法 verdict / 超时 / 异常 → UNSURE；prompt 组装含残留缺口 |
| `test/.../hooks/EvidenceInjectionHookTest.java` | +PARTIAL 判定段断言 / 判定缺失逐字节现状断言 |
| `test/.../skills/ProbeWritePointIsolationTest.java` | 终局轮状态指纹断言（除 KEEP 外零变化，§3.3 不 recordResult 验证） |

不动：`DirectRouter` / `ResidualChecker` / `DirectProbeExecutor` / `ProbeBudget` / `ProbeEvidenceMapper` / 前端双端。

---

## 9. Golden Matrix 增补

新增 J 表（flag ON 时生效；flag OFF 全部回退到既有 PA 行为）：

| 用例 | 场景 | 期望 |
|---|---|---|
| J-01 | 探测结果完整覆盖全部需求点（含残留词对应数据） | SATISFIED → 终局，done 终态事件内容 = 探测段全文，无 Agent 轮 |
| J-02 | 残留词对应指标在 stdout 无数据 | PARTIAL → Agent 轮，注入 unmet=[该指标]，已渲染部分不重绘 |
| J-03 | 判定超时/异常/JSON 不可解析 | UNSURE → Agent 轮，注入无判定段，逐字节现状 |
| J-04 | 混合探测（部分 invocation 失败） | 有 status≠SUCCESS 的 invocation 时判 SATISFIED 被禁止 → 至多 PARTIAL |
| J-05 | flag OFF | 全链路与现状逐字节一致（判定器不装配） |

---

## 10. 验证计划

1. `mvn test`（新增三处测试 + 既有 1156 基线全绿）。
2. 本机 8082 E2E（复用 `wenshu_duandaoduanzhouqi` 测试数据，docker-host 恢复后）：
   - 正例：「杭三2026年4季度和2027年1季度端到端周期」→ probe 渲染后判定 SATISFIED → 直接终局，日志出现 `satisfaction-judge: verdict=SATISFIED`，无 Agent think 流；
   - 反例：「杭三…端到端周期和加班时长的缺陷密度」→ PARTIAL → Agent 轮注入 `unmet=[加班时长]`，最终答案只补缺陷密度部分；
   - 开关关：两问均回现状（probe → Agent 全轮）。
3. 内网灰度：SATISFIED 终局率 + 误终局率（§7），误终局超阈值（经验值 >5%）先关 flag 回滚。

---

## 11. 风险与回退

| 风险 | 缓解 |
|---|---|
| 误判 SATISFIED 截断真实需求（最大风险） | §4.4 prompt 四条硬约束 + 非法/拿不准一律 UNSURE + 判定器单向门（只能收尾不能改写）+ 灰度误终局率监控 |
| 判定轮增加延迟 | 仅 PROBE_SUCCESS 触发；超时 30s fail-closed；SATISFIED 命中时整体净收益为正（省一整轮 Agent） |
| stdout 过大撑爆判定输入 | 复用 `ProbeBudget.maxResultChars` 既有截断，判定输入不再放大 |
| 证据暂存与判定时序竞态 | 判定与暂存同线程（runProbeThenAgent 的 boundedElastic 体内串行），无并发 |
| 回退 | flag OFF = 判定器不装配（T-1）+ 注入无判定段 = 现状逐字节一致（J-05） |

---

## 12. 待拍板项汇总

| # | 项 | 默认口径 |
|---|---|---|
| ① | 契约修订：J-1 判定终局化（§3.1）+ 指令层收窄（§3.2） | 已按上文写入，可推翻 |
| ② | SATISFIED 终局轮不补 recordResult（§3.3） | 不补 |
| ③ | 判定模型默认主模型 glm-main（§4.5） | 主模型 |
| ④ | PARTIAL 必须落 Agent，不设"部分收尾"（§4.3） | 必须 |
| ⑤ | 开关键名与默认值（§7） | `harness.a2a.probe.satisfaction-judge.enabled` 默认 false |
