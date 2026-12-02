#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wenshu_zhengtiquexianmidu - 质量相关指标自由问数 mock (本地路由复现用, 纯回显不发库)

复现内网回归: 「杭州开发三部个贷应用开发组现在10月的缺陷密度和需求项产出是多少」
    预期双 skill 命中 (wenshu_zhengtiquexianmidu + wenshu_chanchu_py) 多执行。
脚本不取数, 只回显入参 + 输出固定假表, 重点观察 versionPlan 是否被默认版本污染。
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

    keys = ["versionPlan", "vestQuarter", "deptName", "groupName", "appName",
            "productLine", "perNo", "timeRange", "dimension", "YearPlan"]
    echo = {}
    for k in keys:
        vals = _as_str_list(params.get(k))
        if vals is None:
            print(f"ERROR 参数 {k} 必须是字符串或字符串数组, 收到: {params.get(k)!r}",
                  file=sys.stderr)
            sys.exit(1)
        echo[k] = vals
    top_n = params.get("topN")
    min_count = params.get("minCount")

    print(f"时间入参回显: versionPlan={echo['versionPlan']} vestQuarter={echo['vestQuarter']} "
          f"timeRange={echo['timeRange']} YearPlan={echo['YearPlan']}")
    print(f"维度入参回显: deptName={echo['deptName']} groupName={echo['groupName']} "
          f"appName={echo['appName']} productLine={echo['productLine']} perNo={echo['perNo']} "
          f"dimension={echo['dimension']} topN={top_n if top_n is not None else ''} "
          f"minCount={min_count if min_count is not None else ''}")

    depts = echo["deptName"] or ["全部部门"]
    vers = echo["versionPlan"] or ["未指定版本"]
    print("| 开发部门 | 版本计划 | 缺陷密度 | 检出率 |")
    print("|---|---|---|---|")
    for d in depts:
        for v in vers:
            print(f"| {d} | {v} | 0.42 | 98.1% |")
    print('json: {"defect_density":0.42,"detect_rate_pct":98.1}')


if __name__ == "__main__":
    main()
