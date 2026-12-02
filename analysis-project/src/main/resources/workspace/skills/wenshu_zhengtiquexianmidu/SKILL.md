---
name: wenshu_zhengtiquexianmidu
description: 质量相关指标自由问数 - 按部门/组/应用/产品线/版本查缺陷密度、检出率等质量指标 (script_exec 预注册脚本)
---

# 质量相关指标自由问数 (script_exec 一步到位)

## script_id 与参数 schema

| script_id | datasources | 参数 |
|---|---|---|
| `wenshu_zhengtiquexianmidu` | `["gauss"]` | `versionPlan` / `deptName` / `groupName` / `appName` / `productLine` / `vestQuarter` / `perNo` / `timeRange` / `dimension` / `YearPlan` / `topN` / `minCount` |

## 工作流

### Step 1: script_exec 直接执行

```
script_exec(scriptId="wenshu_zhengtiquexianmidu", params={...})
```

### Step 2: 回复用户

中文, 包含部门 + 版本 + 缺陷密度/检出率数字 + 数据来源标注。
