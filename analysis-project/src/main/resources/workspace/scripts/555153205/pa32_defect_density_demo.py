#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
pa32_defect_density_demo - PA-32 复合双分支 demo 脚本 (组级聚合 + 人轴排行)

用途: 端到端验证 Golden Matrix 用例 PA-32
    「11月版本国库组的缺陷密度和那个人的缺陷密度最高」
预期路由: 同 skill 双分支形态不一致 (组级聚合 vs 人轴 argmax, S-9 辖域钉不定)
    → COMPOUND_BRANCH_SHAPE_MISMATCH → UNCERTAIN → 整体转 Probe/Agent
    (Doc 2 §8.1 Step 1 第 4 道门, 2026-11-25 第二轮拍板)。

脚本同时服务两条分支 (Probe 组分支实弹探一次 + Agent 补人轴分支):
    - 组级聚合: 按 统计组 汇总 缺陷数/代码千行数, 密度 = SUM(缺陷数)/SUM(千行数)
    - 个人排行: 按人计算缺陷密度降序, topN 截断 (默认全量)
    - groupName/perName/perNo 缺省 = 全版本口径 (Agent 补人轴分支时不再传组)

输出约定 (2026-11-30 拍板: Probe 证据不含排行, 人轴发现留给 Agent):
    - 组分支调用 (未传 perName/perNo/topN): 只输出组级表, json top_person=null
    - 人轴分支调用 (显式传 topN 或 perName/perNo): 才输出个人排行表 + echarts + top_person

调用方式 (Java 端 script_exec 工具):
    python3 pa32_defect_density_demo.py
    stdin: {"version":["2026年11月份版本"],"groupName":["国库组"]}
        或 {"version":["2026年11月份版本"],"topN":1}   (人轴 argmax 分支)
    env:   GAUSS_JDBC_URL / GAUSS_USER / GAUSS_PASS / GAUSS_JAR

参数:
    version    必填, str 或 [str] — 版本计划, 如 "2026年11月份版本"
    groupName  可选, str 或 [str] — 统计组过滤 (组级分支)
    perName    可选, str 或 [str] — 姓名过滤
    perNo      可选, str 或 [str] — 统一认证号过滤
    topN       可选, number — 个人排行截断条数 (拍板③: number 转数值)

E2E 观察点: stdout 首两行「时间入参回显」「维度入参回显」+ 末尾 json 行
    (group_density 可直接断言; top_person 仅人轴分支调用时非 null)。

复用注册 SQL: pa32_defect_density (仅 version 一参; 组/人过滤在 pandas 侧完成,
    一条 SQL 同时服务组分支与人分支, 与 q2_1 双时间 demo 的复用口径一致)。
"""
import sys
import json
import pandas as pd
from _gauss_jdbc import query_gauss          # 保留 (_sql_registry 内部依赖)
from _sql_registry import run_registered_sql
from _download import print_download_csv, print_download_xlsx

SQL_ID = "pa32_defect_density"
DOWNLOAD_FILENAME = "pa32_缺陷密度demo明细.csv"


def _as_str_list(v):
    if v is None:
        return []
    if isinstance(v, str):
        v = [v]
    if not isinstance(v, list):
        return None
    return [str(x).strip() for x in v if x is not None and str(x).strip()]


def _density(num, den):
    return round(num / den, 4) if den else 0.0


def main():
    try:
        params = json.loads(sys.stdin.read() or "{}")
    except Exception as e:
        print(f"ERROR 解析 stdin JSON 失败: {e}", file=sys.stderr)
        sys.exit(1)

    versions = _as_str_list(params.get("version"))
    groups = _as_str_list(params.get("groupName"))
    per_names = _as_str_list(params.get("perName"))
    per_nos = _as_str_list(params.get("perNo"))
    top_n = params.get("topN")
    if versions is None or groups is None or per_names is None or per_nos is None:
        print(f"ERROR 参数必须是字符串或字符串数组, 收到: {params}", file=sys.stderr)
        sys.exit(1)
    if top_n is not None and not isinstance(top_n, (int, float)):
        print(f"ERROR topN 必须是数值, 收到: {top_n!r}", file=sys.stderr)
        sys.exit(1)
    if not versions:
        print("ERROR version 必填 (版本计划, 如 '2026年11月份版本')", file=sys.stderr)
        sys.exit(1)

    # 1. E2E 观察点: 回显实际收到的入参
    print(f"时间入参回显: version={versions}")
    print(f"维度入参回显: groupName={groups} perName={per_names} perNo={per_nos} "
          f"topN={top_n if top_n is not None else ''}")

    # 2. 取数 (注册 SQL 仅 version 一参; 组/人过滤在 pandas 侧, 双分支共用一条 SQL)
    try:
        rows = run_registered_sql(SQL_ID, {"version": versions})
        df = pd.DataFrame(rows)
    except SystemExit:
        raise
    except Exception as e:
        print(f"ERROR 调配注册 SQL 失败: {type(e).__name__}: {e}", file=sys.stderr)
        sys.exit(2)
    if df.empty:
        print(f"无数据: version={versions} 在 pa32_defect_density_demo_t 无匹配行")
        return

    # 3. 维度过滤 (显式过滤分支时回显过滤前后行数)
    for key, values, col in (("groupName", groups, "统计组"),
                             ("perName", per_names, "姓名"),
                             ("perNo", per_nos, "统一认证号")):
        if values:
            before = len(df)
            df = df[df[col].astype(str).isin(values)]
            print(f"维度过滤: {key} 按 {col} ∈ {values} 过滤 {before}→{len(df)} 行")

    df["缺陷数"] = pd.to_numeric(df["缺陷数"], errors="coerce").fillna(0)
    df["代码千行数"] = pd.to_numeric(df["代码千行数"], errors="coerce").fillna(0)
    df["缺陷密度"] = df.apply(lambda r: _density(r["缺陷数"], r["代码千行数"]), axis=1)

    # 4. 组级聚合 (分支①: 组维度值聚合口径)
    grp = (df.groupby("统计组", as_index=False)
             .agg(缺陷数=("缺陷数", "sum"), 代码千行数=("代码千行数", "sum")))
    grp["缺陷密度"] = grp.apply(lambda r: _density(r["缺陷数"], r["代码千行数"]), axis=1)
    grp = grp.sort_values("缺陷密度", ascending=False)

    # 5. 个人排行 (分支②: 人轴 argmax 口径, topN 截断; 仅显式人轴调用时输出)
    person_mode = bool(per_names or per_nos) or top_n is not None
    per = df.sort_values("缺陷密度", ascending=False)
    top_n_int = int(top_n) if top_n is not None else None
    per_rank = per.head(top_n_int) if top_n_int and top_n_int > 0 else per

    # 6. 输出: 回显口径 + 组级表 + json 行 + (人轴分支时) 排行表/echarts + 下载块
    scope = "、".join(versions)
    g_scope = "、".join(groups) if groups else "(全组)"
    print(f"查询口径: 版本 {scope} | 统计组 {g_scope}")
    print()
    print("### 组级缺陷密度")
    print("| 统计组 | 缺陷数 | 代码千行数 | 缺陷密度 |")
    print("|---|---:|---:|---:|")
    for _, r in grp.iterrows():
        print(f"| {r['统计组']} | {int(r['缺陷数'])} | {r['代码千行数']:g} | {r['缺陷密度']} |")
    print()

    if person_mode:
        print("### 个人缺陷密度排行")
        print("| 姓名 | 统一认证号 | 统计组 | 缺陷数 | 代码千行数 | 缺陷密度 |")
        print("|---|---|---|---:|---:|---:|")
        for _, r in per_rank.iterrows():
            print(f"| {r['姓名']} | {r['统一认证号']} | {r['统计组']} "
                  f"| {int(r['缺陷数'])} | {r['代码千行数']:g} | {r['缺陷密度']} |")
        print()

    group_density = {str(r["统计组"]): float(r["缺陷密度"]) for _, r in grp.iterrows()}
    top_person = None
    if person_mode and not per.empty:
        t = per.iloc[0]
        top_person = {"姓名": str(t["姓名"]), "统计组": str(t["统计组"]),
                      "缺陷密度": float(t["缺陷密度"])}
    print(f'json: {{"versions":{json.dumps(versions, ensure_ascii=False)},'
          f'"groupName":{json.dumps(groups, ensure_ascii=False)},'
          f'"group_density":{json.dumps(group_density, ensure_ascii=False)},'
          f'"top_person":{json.dumps(top_person, ensure_ascii=False)},'
          f'"topN":{top_n_int if top_n_int else "null"}}}')

    if person_mode and not per_rank.empty:
        option = {
            "title": {"text": "个人缺陷密度排行 (PA-32 demo)", "left": "center"},
            "tooltip": {"trigger": "axis"},
            "xAxis": {"type": "category",
                      "data": [str(x) for x in per_rank["姓名"].tolist()],
                      "axisLabel": {"interval": 0}},
            "yAxis": {"type": "value"},
            "series": [{"type": "bar",
                        "data": [float(x) for x in per_rank["缺陷密度"]],
                        "label": {"show": True, "position": "top"}}],
        }
        print("```echarts")
        print(json.dumps(option, ensure_ascii=False))
        print("```")

    print_download_csv(per.drop(columns=["缺陷密度"]), DOWNLOAD_FILENAME)
    print_download_xlsx({"明细": per, "组级汇总": grp}, "pa32_缺陷密度demo明细.xlsx")


if __name__ == "__main__":
    main()
