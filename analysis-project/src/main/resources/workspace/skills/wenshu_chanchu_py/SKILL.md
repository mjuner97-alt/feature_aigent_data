---
name: wenshu_chanchu_py
description: 人均需求项产出自由问数查询 - 按部门/组/产品线/版本查需求项产出、产出达标率 (script_exec 预注册脚本)
---

# 人均需求项产出自由问数查询 (script_exec 一步到位)

## script_id 与参数 schema

| script_id | datasources | 参数 |
|---|---|---|
| `wenshu_chanchu_py` | `["gauss"]` | `version_plan` / `dev_dept` / `stat_group` / `quarter` / `product_line` / `app` / `drillDown` |

## 工作流

### Step 1: script_exec 直接执行

```
script_exec(scriptId="wenshu_chanchu_py", params={...})
```

### Step 2: 回复用户

中文, 包含部门 + 版本 + 需求项产出/产出达标率数字 + 数据来源标注。
