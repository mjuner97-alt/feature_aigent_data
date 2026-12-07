#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wenshu_baohedu - 饱和度/人均规模产出 mock (本地复现各组下钻 bug, 纯回显不发库)"""
import sys
import json


def _as_str_list(v):
    if v is None:
        return []
    if isinstance(v, str):
        v = [v]
    if not isinstance(v, list):
        return None
    return [str(x).strip() for x in v if x is not None and str(x).strip()]


def main():
    try:
        params = json.loads(sys.stdin.read() or "{}")
    except Exception as e:
        print(f"ERROR 解析 stdin JSON 失败: {e}", file=sys.stderr)
        sys.exit(1)

    keys = ["quarter", "stat_group", "drill_down", "product_line",
            "minnum", "maxnum", "version_plan", "dev_dept"]
    echo = {}
    for k in keys:
        vals = _as_str_list(params.get(k))
        if vals is None:
            print(f"ERROR 参数 {k} 必须是字符串或字符串数组, 收到: {params.get(k)!r}",
                  file=sys.stderr)
            sys.exit(1)
        echo[k] = vals

    for k in keys:
        if echo[k]:
            print(f"入参回显: {k}={echo[k]}")

    depts = echo["dev_dept"] or ["全部部门"]
    quarters = echo["quarter"] or ["未指定季度"]
    drills = echo["drill_down"] or ["汇总"]
    print("| 开发部门 | 季度 | 下钻 | 人均规模产出(人) | 饱和度(%) |")
    print("|---|---|---|---|---|")
    for d in depts:
        for q in quarters:
            for dr in drills:
                print(f"| {d} | {q} | {dr} | 320 | 85.2 |")


if __name__ == "__main__":
    main()
