# 「卡口计划不合理」误执行达标率 skill 分析与修复方案

- 日期: 2026-12-04
- 现象: 提问「杭研2027年1月版卡口计划不合理？」预期执行 `wenshu_qi_kakoujihua`（Qi卡口计划未制定/不合理），实际执行 `wenshu_qi_wanchenglv_dabiaolv`。
- 状态: 2026-12-04 拍板齐（①方案A ②F2同落 ③开关默认false ④数据止血不做，仅治本）并已实施；selector 测试 68 过、DirectSkillExecutorTest 213 过；开关默认 false 未开启，内网灰度后开。

## 1. 路由链路还原（证据：文件:行号）

直接执行判定链 `DirectSkillExecutor.planAllOutcome`（DirectSkillExecutor.java:703）：

1. `candidateSelector.selectFromMetadata(active, question)`（:718）产出候选序。
2. 候选非空 → top-1 = `selection.skillNames().get(0)`（:753）。
3. `multi-exec.enabled=true`（application.properties:286）→ 先进 `planMulti`（:754）；
   G4 门控（:845）：`priorityDecisive`（同深度并列 ≥2 且命中词配了 sort_order）→ 整轮降级 keep top-1。
4. `planSingle`（:1072）不重排，只做可执行性预检，执行 top-1。

候选排序比较器（SkillCandidateSelector.java:192-196）：
`explicit > domainHit > depth 降序 > globalRank 升序 > name`。

## 2. 两个 skill 的命中推演（按当前库数据）

问题文本: `杭研2027年1月版卡口计划不合理？`

| | wenshu_qi_kakoujihua | wenshu_qi_wanchenglv_dabiaolv |
|---|---|---|
| L1 | 卡口 命中 | 卡口 命中 |
| L2 | 计划、合理 真命中（"不合理"子串命中"合理"，SkillTermMatcher 正则 find 语义） | 达标率/通过率/完成率 全部不命中；**"保底"是保留字不参与文本匹配**，但 `injectFallbackHits`（:428）因 L2 配了保留字 + L1 命中 → **强制注入 L2 命中"保底"入池** |
| depth | 2 | 2 |
| globalRank | `2|计划`/`2|合理` = skill_keyword_line row 42 的行序 **4** | `2|保底` —— 行 45 的"保底"配在 **L3 格**（展开为 `3|保底`=7），L2 格无"保底" → 应为 MAX_VALUE |
| 预期排序 | **第 1** | 第 2 |

span 屏蔽核对面（DimensionSpanScanner + DimensionStateManager.timeShieldSpans）：
「杭研」（orgName alias）、「2027年1月版」（TIME_MASK_SPAN，DimensionStateManager.java:777-782，正则止于"版"）均吞不到「卡口/计划/合理」——屏蔽不是本案原因。

**结论：按贴出的库数据 + 当前代码语义，静态推演 kakoujihua 应胜出。现象与之矛盾 → 环境数据 / 部署代码 / 运行时问题文本三者必有其一与推演前提不符。**

## 3. 根因候选（按可能性排序）

### RC1（最可疑）: 跨组「2|保底」优先级泄漏

`buildPriorityIndex`（SkillCandidateSelector.java:340-354）的索引 key 是 `level|keyword`，**不带 L1 分组**。javadoc 自己承认前提假设："同一 L1 串各组 row_order…跨组命中业务上不出现"（SkillKeywordPriorityRepository.java:24-26）。

「保底」是通用保留字，只要**任意其它 L1 组**存在一行把"保底"写在 **L2 格**、且行序 < 4，wanchenglv 的保底注入候选就拿到更小的 globalRank，反超 kakoujihua 登顶。

验证 SQL（gauss, remote_app schema）：

```sql
SELECT id, level1_keywords, level2_keywords, level3_keywords, row_order
FROM skill_keyword_line
WHERE level2_keywords LIKE '%保底%';
```

任一行返回且 row_order < 4 → RC1 坐实。

### RC2: 内网部署代码版本落后

内网构建若早于 2026/10/22「按 skill 自身配置层级 AND 收窄」定稿（旧语义：任一层命中即入围 / 旧打分），两 skill 的竞争规则完全不同，wanchenglv 可能凭别处词命中或行序胜出。
验证：比对内网 jar 构建时间 vs 分支提交历史；或直接看日志（见 §5）。

### RC3: 运行时问题文本 ≠ 原句

追问轮 / pending 补参轮 / 前端拼接可能使到达 selector 的文本含「达标率/完成率/保底」等词 → wanchenglv L2 真命中。验证：日志里 `SkillCandidateSelector: question='...'` 行的实际文本。

## 4. 修复方案（无论 RC 哪个坐实都建议落地的防御性修复）

### F1（核心）: 保底注入候选让位真命中候选

现状语义：保底注入候选与真命中候选**同深度同池平等竞争**，胜负完全交给 globalRank——兜底 skill 反超专 skill 属于语义倒挂。

两个选项（拍板点 ①）：

- **方案 A（推荐）池级让位**：本轮层级轨候选中存在**任一真命中**（非注入）候选时，纯保底注入候选（l2/l3 全部来自注入、无任何真命中词）直接不入池。契合"兜底"本意：组内有专 skill 接得住时轮不到兜底。
  - 实现点：`injectFallbackHits` 注入时打标（Candidate 加 `fallbackInjected` 字段），入池判定处过滤。
  - 注意与 G4/G5/G7、多执行的联动：保底候选出局后 depth 组计数、priorityDecisive 计算同步收窄，需补回归用例。
- **方案 B 最小改动排序尾置**：ScoredSkill 加 `fallbackInjected` 标记，比较器在 depth 之后、globalRank 之前插入"真命中优先于注入"。改动最小，但保底候选仍留在池里参与多执行（G7 候选数 ≥2 时会带兜底 skill 一起跑）。

建议加开关 `harness.a2a.skill-routing.fallback-yield.enabled`（默认 false，内网验证后转 true），与既有开关惯例一致。

### F2: 优先级索引按 L1 分组作用域化

修 RC1 的根：优先级位次索引按 L1 分组隔离。跨组同名词（尤其"保底"这种通用词）不再互相污染。

- **实现口径修正（实施时发现）**：原稿"l1Group = skill 自身 level1Keywords 串"不可行——skill 元数据 L1 串（如 `["QI","qi","Qi","卡口"]`）与行表组串（如 `Qi、卡口、Q1-Q4、…`）根本不相等，不能做串级 join。实际实现按**词级 join**：行表每组 L1 格拆词登记 `词条→组集合`，候选组归属 = 其配置 L1 词全集命中的组；位次 key = `组串|层|词`（组内行序按行序重推，同 expand 口径）。L1 仍无优先级（不进位次索引）。
- 候选 L1 词不在任何行表组 = 无优先级（MAX），与"词未配置"同轨。
- 开关关闭时沿用全局 `层|词` 索引（拍板⑧原行为）。

### F3: 数据侧自查（不改代码，运维动作）

按 §3 RC1 的 SQL 排查；若坐实，可临时把该组"保底"词挪到 L3 格（与卡口组行 45 口径一致）作为止血，代码修复上线后数据无需回滚。

## 5. 验证清单

1. **日志取证（内网，最先做）**：grep `SkillCandidateSelector: question=` —— 该行直接输出 pool / narrowedOut / fallback / selected，一次就能分辨 RC1/RC2/RC3；同时 grep `multi-exec gated by G4` 确认走的单执行路径。
2. **SQL 取证**：§3 RC1 的查询 + 全表 `SELECT id, level1_keywords, row_order FROM skill_keyword_line ORDER BY id` 留档。
3. **单测**（DirectSkillExecutorTest / SkillCandidateSelectorTest 补用例）：
   - 卡口组双候选（kakoujihua 真命中 rank=4 + wanchenglv 保底注入）→ 断言 top-1 = kakoujihua（F1 后不依赖 rank）；
   - 跨组同名词（他组 L2 含"保底" rank=0）→ F2 后不再泄漏；
   - F1 方案 A 下多执行 G7 计数回归（保底出局后候选数变化）。
4. **E2E**：新 conversationId 复测「杭研2027年1月版卡口计划不合理？」及保底本命问法（只说"卡口"不带 L2 词，验证兜底 skill 仍能接住）。

## 6. 拍板点（2026-12-04 已全部拍板）

1. F1 选方案 A（池级让位）还是方案 B（仅排序尾置）。→ **方案 A**
2. 是否同时落 F2。→ **落**
3. 开关命名与默认值。→ `harness.a2a.skill-routing.fallback-yield.enabled`，**默认 false**（单开关同时门控 F1+F2；关闭 = 修复前行为逐字节一致）
4. 若 RC1 坐实，是否先做 F3 数据止血再等发版。→ **不做数据止血，仅治本**
