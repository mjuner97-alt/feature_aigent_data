#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wenshu_duandaoduanzhouqi - 端到端周期自由问数 mock (本地路由复现用, 纯回显不发库)"""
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

    keys = ["quarter_code", "dev_dept"]
    echo = {}
    for k in keys:
        vals = _as_str_list(params.get(k))
        if vals is None:
            print(f"ERROR 参数 {k} 必须是字符串或字符串数组, 收到: {params.get(k)!r}",
                  file=sys.stderr)
            sys.exit(1)
        echo[k] = vals

    print(f"时间入参回显: quarter_code={echo['quarter_code']}")
    print(f"维度入参回显: dev_dept={echo['dev_dept']}")

    depts = echo["dev_dept"] or ["全部部门"]
    quarters = echo["quarter_code"] or ["未指定季度"]
    print("| 开发部门 | 季度 | 端到端周期(天) |")
    print("|---|---|---|")
    for d in depts:
        for q in quarters:
            print(f"| {d} | {q} | 45.2 |")


if __name__ == "__main__":
    main()
