# Phase 1A-12 — Enforcement Readiness：Gate 评审材料与切换预案

> 文档地位：§33 任务链 **1A-12** 交付物（Gate 评审材料 + 切换预案，含 Kill Switch 演练证据复用）。依赖 1A-11 评审报告。与《Phase 0.1 — Contracts, Golden Matrix & Phase 1A Readiness V2》§36 Gate / §37 Deferred 对齐。
> 日期：2026-11-30
> 拍板链：11/30「Major 挂账①②③④⑧ 修完再进 1A-12」；同日 GM CR-04 按方案1 修复。前置条件满足确认见评审报告 §8。

## §0 结论

**READY WITH CONDITIONS** —— 可进入 Enforcement 切换。条件（均已在案，不阻塞）：

1. D-5/D-4 阈值为设计值，须灰度期定标（§2.5）。
2. ③ 断连现场 WARN 证据为唯一硬开口，登记为灰度期首日观察项（§2.3）。
3. SELF-REVIEW 独立性债保留声明，子代理可用后补真独立复核（§4）。

## §1 Gate 评审材料（§36 五条件 × 证据锚点）

| Gate 条件 | 状态 | 证据锚点 |
|---|---|---|
| 两份 V2 文档完成并通过一致性复核 | 绿 | V2 基线入库（132344b）；1A-11 评审 §2 Document Consistency 4 项 PASS（含 PA-01 修订闭环复核）；工作树 11/30 后续修订随本材料一并入库 |
| 1A-0 审计报告产出且 VP-3 三项前置风险有结论 | 绿 | `phase1a-baseline-audit-report.md` §2 全部有结论；D-7/D-8 CLOSED（§37 注记） |
| 独立复核（或 SELF-REVIEW 标注）完成，Critical/Major 清零 | 绿 | `phase1a-independent-review-report.md`：新代码维度 Crit 0 / Major 0；存量层 Major 4 项按 11/30 拍板修复收口（§1.1）；SELF-REVIEW 标注在案 |
| Golden Matrix 判定与契约无矛盾 | 绿 | 56 例矩阵（FP-01~08 + PA-01~33 + CR-01~15）+ NG-1~36 全映射 162 单测；PA-16 唯一 FAIL 已修复复验（挂账①）；PA-31 穿透修复后双形态闭环（挂账⑧）；CR-04 修复复验 |
| 用户对基线冻结的确认 | 绿 | Doc 1/Doc 2 PHASE 0.1 — FROZEN（2026-11-24）；11/24~11/30 拍板链连续在案 |

### §1.1 挂账处置附录（8 项 + CR-04）

处置详情与证据行见评审报告 §6（2026-11-30 修订版），摘要：

| # | 挂账 | 处置结果 |
|---|---|---|
| ①② | S3 span 家族（TEAM_TOKEN 贪婪 + 尾嵌入） | **已修复复验**：DimensionSpanScanner.TEAM_TOKEN 排除功能词字符 + embeddedInTeamSpan tailEmbedded 分支；E2E PA-16 → pa32 直接执行、CR-10 单值 |
| ③ | gauss 池静默缩水 | **代码+单测完成**：findAll SQLException → 回退最近完整快照 + 突变审计 WARN；断连现场证据 = 灰度期首日观察项 |
| ④ | v1 Answer persist（mapper 未绑定） | **用户拍板暂缓**：探查结论留档；存量 v1 路径，不在 1A 新代码面 |
| ⑧ | PA-31 双门穿透 | **已修复复验**：AnaphoraDetector.targetAxis 方向 A 按轴对账 + CF-3 同轴 STATE∪EXTRACTION 判定；E2E 穿透形态 ANAPHORA_RESOLUTION_FAILED → Probe → Agent、自解形态 DIRECT_FAST_PATH COMPLETE |
| ⑤⑥⑦ | Minor ×3 | 记录不修复理由在案，不变 |
| CR-04 | 「最近国库组」时间词粘 token + 消歧缺口 | **已修复复验（11/30 拍板方案1）**：组名 token 真值对账 + 头部时间词剥离 + 剥后仍未命中反问消歧（反问只对有时间词头的 CR-04 形态 fail-closed；无时间词头的未登记组名维持工具层兜底放行）；E2E 三轮闭环（剥头收值 groupName=[国库组] / 34 候选反问 done 短路 / 回复序号回填重写执行） |

### §1.2 回归证据

- 全量 `mvn test`（2026-11-30）：**Tests run: 1128, Failures: 1** —— 唯一失败 FlowSchedulerGuardTest 为存量自相矛盾用例（29fd05b revert 后未同步测试断言；拍板不管，与本阶段交付无关）。
- 挂账修复新增单测：DimensionSpanScannerTest +1、DimensionStateManagerEmbeddedAliasTest +2、SkillRoutingMetadataRepository 快照回退 +2、AnaphoraDetectorTest 3、ObjectiveCoverageCalculatorTest +5、DimensionStateManagerTeamTruthTest 8 —— 全绿。
- E2E 证据链：tmp/a10-gm-matrix.md（56 例）+ 11/30 复验轮（PA-16/CR-10/PA-31 双形态/CR-04 三轮）。

## §2 切换预案

### §2.1 开关机制

- 总闸：`harness.a2a.direct-route.enabled`（默认 **false**，properties 无默认配置，走启动参数/环境配置覆盖）。
- 作用面：闸 OFF → DirectRouteSeam bean 不创建 → `routed=Optional.empty()` → 双端点直调 planAll 原路径，逐字节现状（NG-19；1A-9 现场 routeFlagEnabled=false 验证）。
- 双端点共享：v1 /ai/chat 与 v2 /v2/ai/chat 镜像挂接同一 seam bean（评审 §4 重点 6），**单开关双端同效**。
- 生效方式：bean 创建于启动期，**开/关闸均需重启生效**。

### §2.2 开闸步骤（灰度）

1. 目标环境配置 `harness.a2a.direct-route.enabled=true`。
2. 重启应用；启动日志确认 seam 创建（routeFlagEnabled=true）。
3. 首日按 §2.3 观察指标盯守；异常按 §2.4 回滚。

### §2.3 观察指标（D-5/D-4 设计值起步）

| 指标 | 来源 | 起步口径 |
|---|---|---|
| Router route 分布（Fast / Probe→Agent / Agent） | 决策日志 `DirectRouter: route=` 行 | 记录基线分布；Fast 占比为 D-6 实测校准输入 |
| 四态 Coverage 分布（COMPLETE/PARTIAL/UNSUPPORTED/UNCERTAIN） | Coverage 判定日志 | UNCERTAIN 占比异常升高 = fail-closed 门误杀信号 |
| clarify 反问率 | Clarification pending 日志 | 全 miss 组名反问（CR-04）候选超 50 降级放行为预期行为，不计异常 |
| Probe 预算命中 | limitReached / timeout 日志 | D-4 定标输入 |
| false_fast_path / false_probe | 决策日志错例逐规则归因（§28.3） | D-5 灰度定标对象（F-2/N 条目与 S-8/S-9 配置数据） |
| ③ 断连现场证据 | `[SkillRouting] findAll 刷新失败` WARN + 池数突变审计 | **灰度期首日观察项（唯一硬开口）**：真实 gauss 抖动发生时留存日志即闭环 |

### §2.4 回滚（Kill Switch）

- 触发：§2.3 任一指标越限、或出现错例需归因修复。
- 动作：`harness.a2a.direct-route.enabled` 置 false + 重启 → 双端点回存量轨逐字节现状。
- 安全性依据：双轨共存设计，关闸零损伤（1A-9 CR-15 Kill Switch 现场演练过，证据复用见 §3）；DimensionState/pending/Snapshot 均为存量轨既有机制，回滚不丢状态。

### §2.5 灰度期定标登记（Deferred 决策点）

| # | 决策点 | 来源 |
|---|---|---|
| D-4 | Probe 成本预算数值（Invocation/时间/数据量/Tool Call/Result Size） | §37，按 Skill 元数据与实测成本定 |
| D-5 | false_fast_path / false_probe 阈值 | §37，按决策日志错例逐规则归因（§28.3） |
| D-6 | Fast Path ≥80% 目标实测校准 | §37，按 route 分布实测 |
| D-11 | 二轮新门调优（双分支/残余误杀漏判、S-9 轴正确性残余、跨轮整合显式取消、词表裹长变形） | §37，灰度期按错例归因补规则 |

## §3 演练证据复用（不重做）

- **CR-15 Kill Switch 演练**：1A-9/1A-10 已现场执行（关闸 → 存量轨逐字节现状；routeFlagEnabled=false 现场 + NG-19 单测双证据）。
- **三类故障注入**：1A-10 批次 3 已做（配置不可用 / 算法异常 / 主动回滚三分类，评审 §2 Contract 第 21 项 PASS）。

## §4 SELF-REVIEW 声明保留

1A-11 评审独立性声明（SELF-REVIEW — NOT INDEPENDENT：子代理运行时钉定 glm-5.1 不可用，三次尝试 0 tool uses）**原样保留于评审报告头部**，随本材料一并作为 Gate 证据。缓解措施（file:line 实证、独立抽查、E2E 现场证据）已在案。**债**：子代理模型可用后补一轮真独立复核（建议范围：§2 Checklist 36 项中 Architecture 16 项 + 代码审查 8 重点）。

## §5 遗留开口项

| # | 项 | 处置 |
|---|---|---|
| 1 | ③ 断连现场 WARN 证据 | 灰度期首日观察项（§2.3），留存日志即闭环 |
| 2 | ④ v1 mapper 暂缓 | 探查留档在案；如后续重启修复，走独立挂账不回滚 1A-12 结论 |
| 3 | SELF-REVIEW 独立性债 | §4，子代理可用后补复核 |

---

*文档结束 — Phase 1A-12 交付物。Gate 依据 §36；结论口径 READY WITH CONDITIONS 与 §37 Deferred 登记一致。*
