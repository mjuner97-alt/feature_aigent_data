#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wenshu_chanchu_py - 人均需求项产出自由问数 mock (本地路由复现用, 纯回显不发库)

复现内网回归: 「杭州开发三部个贷应用开发组现在10月的缺陷密度和需求项产出是多少」
    预期双 skill 命中多执行; 观察重点: version_plan 是否被默认版本(在建窗口)污染,
    即用户点选 10月 后仍传入 10/11/12月+次年1月 四个版本。
脚本不取数, 只回显入参 + 输出固定假表。
"""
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

    keys = ["version_plan", "quarter", "dev_dept", "stat_group",
            "product_line", "app", "drillDown"]
    echo = {}
    for k in keys:
        vals = _as_str_list(params.get(k))
        if vals is None:
            print(f"ERROR 参数 {k} 必须是字符串或字符串数组, 收到: {params.get(k)!r}",
                  file=sys.stderr)
            sys.exit(1)
        echo[k] = vals

    print(f"时间入参回显: version_plan={echo['version_plan']} quarter={echo['quarter']}")
    print(f"维度入参回显: dev_dept={echo['dev_dept']} stat_group={echo['stat_group']} "
          f"product_line={echo['product_line']} app={echo['app']} drillDown={echo['drillDown']}")

    depts = echo["dev_dept"] or ["全部部门"]
    vers = echo["version_plan"] or ["未指定版本"]
    print("| 开发部门 | 版本计划 | 需求项产出 | 产出达标率(含潜在) |")
    print("|---|---|---|---|")
    for d in depts:
        for v in vers:
            print(f"| {d} | {v} | 16 | 138% |")
    print('json: {"req_items":16,"output_rate_pct":138.0}')


if __name__ == "__main__":
    main()
