# Phase 1A-11 Independent Review Report（自查版）

> 阶段：1A-11 — Independent Review（§33 链，依赖 1A-10）
> 日期：2026-11-27
> 审查对象：1A-0~1A-10 全部交付物（两份 V2 基线文档 + router/probe/hooks 新代码 + 双端点挂接 + E2E 矩阵）
> **2026-11-30 修订**：§5 补挂账修复后全量回归与 E2E 复验；§6 挂账处置列补修复结果；§7/§8 同步更新。修复详情与证据锚点见《Phase 1A-12 Enforcement Readiness Gate 评审材料与切换预案》。

## ⚠️ 独立性声明 — SELF-REVIEW — NOT INDEPENDENT

按 §35 前置条款执行降级自查。独立复核尝试记录（全部立即失败，0 tool uses）：

| # | 时间 | 方式 | 结果 |
|---|---|---|---|
| 1 | 11/27 | agent-skills:code-reviewer ×2（代码审查+架构契约审查并行） | 模型 glm-5.1 不可用 |
| 2 | 11/27 | 同类型 + `model` 参数覆盖（sonnet） | 覆盖未生效，仍钉 glm-5.1 失败 |
| 3 | 11/27 | general-purpose 类型 + model 覆盖 | 同样失败 |

结论：子代理运行时统一钉定 glm-5.1 且不可用（与 11/25 三次独立复核失败同因）。本次评审为 **自查**，评审人与实现人同一（本会话）。缓解措施：①全部判定基于代码/文档重新读取的 file:line 实证，不凭记忆断言；②重点项做独立抽查（见 §4）；③E2E 判定来自 1A-10 现场执行证据（非实现人主观）。

---

## §1 审查范围与方法

- **架构**：Doc 1/Doc 2 章节内容对照 §35 Architecture 16 项。
- **契约**：AC-01~17 逐条 + Contract 8 项；计数核对用 grep 实测。
- **代码**：8 个重点（Probe 隔离/fail-closed/有界性/Evidence 防误信/双端点对称/kill switch/并发/配置键）逐点读码验证。
- **回归**：全量 mvn test + 1A-10 E2E 矩阵（tmp/a10-gm-matrix.md）。

## §2 §35 Checklist 36 项逐项判定

### Architecture（16 项）

| # | 项 | 判定 | 依据 |
|---|---|---|---|
| 1 | Fast Path 简单零开销 | PASS | Fast=原执行循环照跑，seam 仅判定+决策日志映射（V2ChatStreamServiceImpl:483-500）；无新执行层 |
| 2 | 五视角完整 | PASS | §3 五视角齐备；ShapeExtractor 与之对齐；1A-10 D-AXIS 类偏差均为 fixture 措辞非设计缺失 |
| 3 | 维度数量唯一判据 | PASS | 全规则扫描无此判据（多指标走 F-2 第5项形态判定非数量判） |
| 4 | 多指标≡Agent 错误等价 | PASS | multi-exec 多指标多 skill 各 1 Plan 合法（拍板⑤）；PA-04/CR-01 现场通过 |
| 5 | Router 完全确定性 | PASS | DirectRouter 纯规则枚举判定，无 LLM/无随机；15 单测含确定性断言 |
| 6 | UNSUPPORTED 直达 Agent | PASS | plans 空→UNSUPPORTED→非 PROBE verdict→AGENT；seam 豁免空 plans 不进 Router |
| 7 | Probe 有界至多一次 | PASS | budget.maxInvocations 钳制；PA-21 现场（invocations=2 limitReached=true 与 max=1 一致，SKIPPED 计入） |
| 8 | Evidence 防误信 | PASS | probeDomain 强制 true（ProbeEvidence:36）；8 输入含完整原始请求（NG-12 断言）；「不强制复用/不强制重跑」措辞在注入指令中 |
| 9 | Agent Goal 完整原始请求 | PASS | bundle.originalRequest=完整原文（NG-12 测试覆盖） |
| 10 | Completion 五项齐全 | PASS | ObjectiveCoverageCalculator 四态聚合+缺口 code+detail 可解释 |
| 11 | PL-1~PL-8 可断言 | PASS | PL-8 getter 已补（DirectSkillExecutor.isProductLineGroupExpandEnabled）；DirectCoverageGuardTest CV-2b/CV-4 覆盖折叠/UNCERTAIN |
| 12 | 未知维度绝不拒绝 | PASS | PA-18 现场：幻影小组→Probe+Agent 如实声明，无「维度不存在拒绝执行」 |
| 13 | fail-closed 明确可达 | PASS | Router P0 catch→UNCERTAIN；SchemaProvider/DomainIndex 异常→UNRESOLVED fail-closed；DirectRouteSeamTest realRouterOutOfDomain 用例 |
| 14 | 双端点对称 | PASS | CR-12/13/14 现场三例 RouteCode/ReasonCodes/f2Blocked 逐字段一致 |
| 15 | VP-3 显式保留 | PASS | D-7/D-8 已于 1A-0 审计 CLOSED（§37 注记）；v1 空列表落穿 ReAct 兜底验证 |
| 16 | Mode C 延期清晰 | PASS | Shadow Mode 整体移除拍板（第七批），无半实现残留 |

### Contract（8 项）

| # | 项 | 判定 | 依据 |
|---|---|---|---|
| 17 | 契约可测试判定 | PASS | CF-1~CF-6 判定式+R1-R8 判定表均为可测试规则，非散文 |
| 18 | 原因码低基数可解释 | PASS | §12 原因码表封闭；CR-12/14 双端点原因码逐字段一致 |
| 19 | Probe 预算配置源驱动 | PASS | harness.a2a.probe.max-invocations/timeout-millis/max-result-chars 三键 @Value（V2SkillConfig:326-328），无硬编码；C2 拍板后无 per-skill 白名单 |
| 20 | Evidence 标注依代码裁剪 | PASS | ProbeEvidence javadoc 明示 16 概念字段裁剪映射 |
| 21 | 三类故障可区分 | PASS | 配置不可用/算法异常/主动回滚三分类；CR-15 现场 kill switch 验证 |
| 22 | Pending/Snapshot/PlanOrigin 一致 | PASS | 1A-7 Candidate/Committed 双域拆分+13 行状态转移表保留；CR-08/09 现场证明 Probe 零污染 |
| 23 | NG 覆盖禁止项 | PASS | NG-1~36 全映射，162 映射单测全绿（1 flaky 断言已修） |
| 24 | 阶段依赖禁跳步 | PASS | 1A-0→1A-10 顺序执行完成，无跳步 |

### Source Traceability（8 项）

| # | 项 | 判定 | 依据 |
|---|---|---|---|
| 25 | R1–R8 原样保留 | PASS | §7.5 追问层原样，CR-06 现场验证（pending 消费+静默签名） |
| 26 | PlanOrigin 三值+显式标记 | PASS | CR-11：仅 NEW_REQUEST 有 seam 行（8 日志零越界） |
| 27 | Candidate/Committed 隔离 | PASS | recordLastExec 写 candidateExecStore；lastExecStore 只接受 recordResult（1A-7）；CR-08 三轮序列现场证明 |
| 28 | P1–P3/A1–A5 保留 | PASS | 10 个 pending.put 全 ask 分支（1A-0 审计）+ pending.put⟺ask plan（PD-1） |
| 29 | Whole-Request Yield 作用域 | PASS | 限追问层 §7.5；主路径=Agent Fallback（无部分混合执行） |
| 30 | G1–G7 逐字保留 | PASS | CR-02 七 Gate 复验：G1b/G2/G5/G6/G7 live，G3/G4 structural（917 基线） |
| 31 | 代码行号引用准确 | **MINOR-1** | 1A 实施后行号漂移（如 recordLastExec 写点从 :1311 扩至 6 处 :1018/:1204/:1454/:2384/:2438/:3114）。**不修复理由**：文档行号=1A-0 审计时点证据，已由审计报告固化；运行时以日志签名为准 |
| 32 | 原始评审修正继承 | PASS | CR-02 Option A/CR-03/CR-05/CR-09/H7 五项全部在实现与测试中落地 |

### Document Consistency（4 项）

| # | 项 | 判定 | 依据 |
|---|---|---|---|
| 33 | Mermaid 图与正文一致 | PASS | 两段式挂接图重写（第八批）后与 §10.4 正文一致 |
| 34 | GM 判定 vs Decision Policy | **PASS（2026-11-27 复核闭环）** | PA-01 行 Coverage 已为 `UNCERTAIN`（含 2026-11-26 拍板修订注记「与 PA-32 同输入同判，R1 双分支 fail-fast」）；grep 复核 Doc 1 无 PA-01 引用、全文无旧 PARTIAL 残留。评审初稿所列 MAJOR-1 基于过时状态，撤销 |
| 35 | 两文档矛盾 | PASS | 除 MAJOR-1 外交叉引用无矛盾（评审子代理不可用，由自查 grep 抽查：原因码 9 个引用全部在 §12 有定义；GM 编号 FP-01~08/PA-01~33/CR-01~15 连续无重复） |
| 36 | 旧架构残留 | PASS | LLM-first/主路径 Guard 已 SUPERSEDED 标注；Shadow Mode 已整体移除无残留 |

## §3 AC-01~AC-17 核对

PASS：AC-01~07、AC-09~17（结构/计数/映射逐条验证）。关键计数实测：

- **AC-08**：GM = FP-01~08 + PA-01~33 + CR-01~15 = **56 例 ≥51**（PA 唯一编号 33 个 grep 实测；×12 字段表在 §30）✓
- **AC-09**：NG 唯一编号 **36 ≥22** ✓
- **AC-02**：Doc 1 = 30 节、Doc 2 = 37 节 ✓
- **AC-11**：1A-0~1A-12 每阶段 6 字段（Scope/Dependencies/Deliverables/Tests/Exit/Risks）齐备 ✓

AC-08 附带项已闭环：PA-01 Coverage 字段 2026-11-26 拍板修订已在文档生效（UNCERTAIN+注记），2026-11-27 复核无残留。

## §4 代码审查 8 重点（本次重新读码验证）

| 重点 | 验证结果 | 证据 |
|---|---|---|
| 1 Probe 副作用隔离 | PASS | recordResult 域守卫 DirectSkillExecutor:619（ProbeDomainMarkers.isActive()→return）；`!plans.isEmpty() && !agentFallback && !probeThenAgent` gate v2:500 / v1:541（probe 轮不写 dimensionState=WP-1 ISOLATE） |
| 2 fail-closed | PASS | Router P0 catch→UNCERTAIN；DomainIndex throw→UNRESOLVED fail-closed；无默认放行路径 |
| 3 预算/有界 | PASS | DirectProbeExecutor:82 limitReached；timeout future.cancel(true) :141；超时不泄漏线程 |
| 4 ThreadLocal 配对 | PASS | 外层 enter/finally exit（:73-78）+ supplyAsync 线程体内成对 enter/exit（:130-135）——1A-4 发现的跨线程 bug 修复在位 |
| 5 Evidence 防误信 | PASS | probeDomain 强制 true（ProbeEvidence:36 compact constructor）；store put 覆盖（v2:693）+clear 双回调（v2:1182/:1230；v1:651 watchdog+:1090/:1152） |
| 6 双端点对称 | PASS | v1 :528-575 与 v2 :489-545 镜像同构；CR-12/13/14 现场逐字段一致 |
| 7 kill switch | PASS | flag OFF→directRouteSeam bean 不创建→`routed=Optional.empty()`→直调 planAll（v2:483-491），逐字节现状（NG-19；1A-9 现场验证 routeFlagEnabled=false） |
| 8 配置键一致性 | PASS | 6 个 @Value 键实测；properties 文件无同名错配键（全部走默认值/启动参数覆盖）——无 ResponseCache 式错配 |

**新代码（router/probe/hooks + 挂接）自查结论：零 Critical，零 Major。**

## §5 回归审查

- 全量 `mvn test`：**Tests run: 1107, Failures: 1** —— 唯一失败 FlowSchedulerGuardTest = 预存失败（1A-2 起持续存在，与本阶段交付无关）。
- 162 NG 映射单测全绿（本轮修复 EvidenceInjectionHookTest:88 flaky 断言：Map.of 迭代序 → 拆 3 个顺序无关 contains）。
- E2E：1A-10 GM 56 例现场执行完毕（1 FAIL + 约 20 DEVIATION + 余 PASS），证据链在 tmp/a10-gm-matrix.md。

**2026-11-30 挂账修复后复验：**

- 全量 `mvn test`：**Tests run: 1128, Failures: 1** —— 唯一失败仍为 FlowSchedulerGuardTest 预存失败（29fd05b revert 后测试与主代码自相矛盾，与本阶段交付无关，拍板不管）。
- 挂账修复新增单测全绿：DimensionSpanScannerTest +1、DimensionStateManagerEmbeddedAliasTest +2、SkillRoutingMetadataRepository 快照回退 +2、AnaphoraDetectorTest 3、ObjectiveCoverageCalculatorTest +5、DimensionStateManagerTeamTruthTest 8。
- E2E 复验：PA-16 → pa32 直接执行（GM 唯一 FAIL 消除）；CR-10 渠道中台组单值；PA-31 双形态闭环（穿透形态 → ANAPHORA_RESOLUTION_FAILED → Probe → Agent 如实声明；自解形态 → DIRECT_FAST_PATH COMPLETE）；CR-04 三轮闭环（剥头收值 / 34 候选反问短路 / 序号回复回填重写执行）。

## §6 挂账 8 项定级（1A-10 移交）

| # | 挂账 | 级别 | 归属 | 处置 |
|---|---|---|---|---|
| ① | PA-16 S3 TEAM_TOKEN 贪婪（GM 唯一 FAIL） | **Major** | 存量轨 selector span 机制（非 1A 新代码） | 挂账修复；方向：TEAM_TOKEN {2,} 段排除按/的/并/列 功能词或非贪婪+词边界；fail-safe 方向（误让位 LLM，不产生错误数据）→ **已修复复验（2026-11-30）**：DimensionSpanScanner.TEAM_TOKEN 排除功能词字符；E2E PA-16 → pa32 直接执行，GM 唯一 FAIL 消除 |
| ② | S3 嵌入误匹配家族 3 现形（CR-10/CR-04/PA-16） | **Major** | 同①同族 | 与①合并一个修复项；短别名嵌入消解仿 11/11 真值扫描子串修复 → **已修复复验（2026-11-30）**：embeddedInTeamSpan 增尾嵌入分支 tailEmbedded；E2E CR-10 渠道中台组单值。CR-04 消歧缺口另由方案1 单独修复（见 §6 附注） |
| ③ | gauss 连接抖动→skill 池静默缩水 | **Major** | 环境/基础设施（findAll 吞 SQLException 回退旧快照无业务告警） | 挂账修复：失败时业务 WARN+池数突变审计+保留最近完整快照 → **代码+单测完成（2026-11-30）**；断连现场 WARN 证据登记为灰度期首日观察项（1A-12 Gate 唯一开口） |
| ④ | v1 Answer persist 炸（MainAgentMapper.selectAnswerRecordByTaskId 未绑定） | **Major** | 存量 v1 mapper（非 1A 新代码） | 挂账修复：补 mapper 语句或对齐 v1 落库路径 → **用户拍板暂缓（2026-11-30）**：探查结论已留档，不在 1A 新代码路径，不阻塞 1A-12 |
| ⑤ | CR-05 人名消歧缺口 | Minor | 存量轨消歧覆盖面 | 记录不修复理由：Agent 兜底可达（dimension_context 已带重名 warning），完整修复需扩词表面，收益/成本不匹配 |
| ⑥ | G1 点名轮 UNCONSUMED_RESIDUAL 让位 | Minor | 残余门×点名语义交互 | 记录不修复理由：偏保守方向（多走 Probe 不出错），待积累灰度案例再定是否豁免点名 token |
| ⑦ | PA-33 对照例设计缺陷（CONTROL-INVALID） | Minor | GM 文档用例设计 | 记录不修复理由：文档单行备注即可，不影响任何实现行为；与 MAJOR-1 同批文档修订时顺带 |
| ⑧ | PA-31「那个应用」双门穿透 | **Major** | 指代/残余门交互（1A-1 ResidualChecker/AnaphoraDetector 语义面） | 已立项 `docs/202611/泛指指代残余门穿透_PA31立项方案.md`；挂账修复（修复方向 A 最贴契约：指代词+无 STATE 值→ANAPHORA_RESOLUTION_FAILED）→ **已修复复验（2026-11-30）**：AnaphoraDetector.targetAxis 按轴对账（方向 A）；E2E 双形态闭环（穿透 → ANAPHORA_RESOLUTION_FAILED → Probe → Agent；自解 → DIRECT_FAST_PATH COMPLETE） |

> **附注（2026-11-30）**：GM CR-04「最近国库组」时间词粘 token + 消歧缺口（§6 挂账 8 项之外）已按 11/30 拍板「方案一」修复复验：DimensionStateManager 组名 token 真值对账 + 头部时间词剥离 + 剥后仍未命中反问消歧（**反问只对有时间词头的 CR-04 形态 fail-closed**；无时间词头的未登记组名如「个贷数据开发组」维持「工具层 deptGroupCheck 兜底」既有哲学放行，嵌入消解回归保护）。DimensionStateManagerTeamTruthTest 9 例；E2E 三轮闭环：剥头收值 / 34 候选反问短路 / 序号回复回填重写执行。

## §7 Findings 汇总

- **Critical：0**
- **Major：4** —— 挂账①②（S3 span 家族，合并修复）+ 挂账③（池静默缩水）+ 挂账④（v1 mapper）+ 挂账⑧（PA-31 立项）。原 MAJOR-1（PA-01 Coverage 字段冲突）经 2026-11-27 复核确认已于 11/26 拍板修订闭环，撤销。**全部归属存量轨/环境层，无一出自 1A 新交付代码路径。**
  **2026-11-30 处置收口**：①②⑧ 已修复复验（代码+单测+E2E）；③ 代码+单测完成，断连现场证据登记为灰度期观察项；④ 用户拍板暂缓（探查留档）。**1A-12 前置条件满足。**
- **Minor：3** —— 挂账⑤⑥⑦ + MINOR-1（行号漂移），均已记录不修复理由。

## §8 结论与 1A-12 建议

- §35 Exit Criteria「Critical/Major 清零」：**1A 新代码维度已清零**；Major 4 项全部在存量/环境层，均已立项/挂账且修复方向明确。
- 1A-12（Enforcement Readiness）需要：Gate 评审材料 + 切换预案 + CR-15 Kill Switch 演练（1A-9/1A-10 已现场做过一次，可复用证据）+ 三类故障注入（1A-10 批次 3 已做）。
- **1A-12 前置拍板：已拍板（2026-11-30）** —— Major 挂账①②③④⑧ **修完再进 1A-12**；1A-12 启动前置条件=四项修复全部完成并复验（①②合并为 S3 span 家族单修）。（原拍板项① PA-01 字段修订已闭环撤销）
- **前置条件满足确认（2026-11-30）**：①②⑧ 已修复复验（代码+单测+E2E）；③ 代码+单测完成（断连现场证据登记为灰度期首日观察项）；④ 用户拍板暂缓（探查留档，不在 1A 新代码路径）；GM CR-04 亦按拍板方案1 修复复验。**1A-12 可以启动。**
- 独立性债：本轮 SELF-REVIEW 标注在案；建议在 1A-12 Gate 材料中保留该声明，并在子代理模型可用后补一轮真独立复核。
