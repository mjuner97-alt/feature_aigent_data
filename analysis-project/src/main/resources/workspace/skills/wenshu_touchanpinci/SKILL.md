---
name: wenshu_touchanpinci
description: 投产频次自由问数 - 按部门/组/应用/产品线/版本查投产频次 (script_exec 预注册脚本)
---

# 投产频次自由问数 (script_exec 一步到位)

## script_id 与参数 schema

| script_id | datasources | 参数 |
|---|---|---|
| `wenshu_touchanpinci` | `["gauss"]` | `version_plan` / `quarter` / `dev_dept` / `stat_group` / `product_line` / `app` / `dimension` |

## 工作流

### Step 1: script_exec 直接执行

```
script_exec(scriptId="wenshu_touchanpinci", params={...})
```

### Step 2: 回复用户

中文, 包含部门 + 版本 + 投产频次数字 + 数据来源标注。
