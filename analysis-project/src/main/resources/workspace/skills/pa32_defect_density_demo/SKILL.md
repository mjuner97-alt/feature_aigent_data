---
name: pa32_defect_density_demo
description: PA-32 复合双分支 demo - 缺陷密度指标同时支持组级聚合与人轴 topN 排行两种形态, 用于端到端验证「同 skill 双分支 S-9 辖域钉不定 → 整体转 Probe/Agent」(COMPOUND_BRANCH_SHAPE_MISMATCH)
---

# PA-32 缺陷密度 demo (组级聚合 / 人轴排行)

## 工作流（严格按顺序）

### Step 1：提取参数

从用户问题中提取：

- `version`：版本计划，例如 `2026年11月份版本`（必填）
- `groupName`：统计组，例如 `国库组`（可选）
- `perName`：姓名（可选）
- `perNo`：统一认证号（可选）
- `topN`：个人排行截断条数（可选，数值；「最高的那个人」对应 topN=1）

⚠️ 组级聚合问法（「国库组的缺陷密度」）传 `version` + `groupName`；
人轴排行问法（「那个人的缺陷密度最高」/「缺陷密度最高的人」）传 `version` + `topN`，
**不要传 groupName**（人轴 argmax 的口径是全组范围，传组会把排行窄化到组内）；
复合双分支问法（「A组的缺陷密度和那个人的缺陷密度最高」）由系统路由裁决，
Agent 补分支时按上述口径分别调用两次。

### Step 2：执行脚本

必须直接调用一次 `script_exec`：

```text
script_exec(
  scriptId="pa32_defect_density_demo",
  params={"version":["2026年11月份版本"],"groupName":["国库组"]}
)
```

或（人轴排行口径）：

```text
script_exec(
  scriptId="pa32_defect_density_demo",
  params={"version":["2026年11月份版本"],"topN":1}
)
```

- ⚠️ 不要传 `downloadFilename`；`topN` 不传时输出全量排行。

### Step 3：回复用户

- 输出开头有「时间入参回显」与「维度入参回显」两行，说明脚本实际收到的参数集合，业务总结时可引用；
- 输出内容按分支决定：组分支调用（未传 `perName`/`perNo`/`topN`）只输出「组级缺陷密度」表，
  json `top_person=null`，**不含个人排行**；显式传 `topN` 或 `perName`/`perNo` 才输出
  「个人缺陷密度排行」表与 echarts 图。组级口径 = SUM(缺陷数)/SUM(代码千行数)，
  人级口径 = 单人 缺陷数/代码千行数，两种口径不可混用（组级不是成员密度的平均）；
- 工具结果会被系统接管（占位符）：指标表、图表与下载链接由系统自动附在回答末尾；
- 只写简短业务总结，不要复述图表内容、不要编造下载链接。

## E2E 断言参考

| 问句 | 预期 |
|---|---|
| 11月版本国库组的缺陷密度 | 组级口径：国库组 密度=0.41（35/85）；路由=Probe 照常渲染 |
| 11月版本缺陷密度最高的那个人 | 人轴口径：top_person=赵六（清算组，0.80），不传 groupName |
| 11月版本国库组的缺陷密度和那个人的缺陷密度最高 | PA-32：UNCERTAIN → 整体转 Probe/Agent；Probe 组分支只渲染组级表（json top_person=null，无排行），Agent 用 topN=1 补人轴分支（全局 top=赵六 ≠ 组内 top=王五，证明两分支口径独立） |
| 12月版本国库组的缺陷密度 | 版本过滤生效：密度=0.17（5/30） |
