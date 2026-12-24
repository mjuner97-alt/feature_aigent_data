"""质量模块 E2E。沿用内网参数，数值为可复现的模拟数据，不访问业务库。"""
import json
import re
import sys
from random import Random

PERIODS = ("versionPlan", "quarterPlan", "halfYearPlan", "yearPlan")
FIELDS = {"部门": "deptName", "统计组": "groupName", "产品线": "productLine",
          "应用": "appName", "人员": "perName"}
SAMPLES = {"统计组": ["监控告警组", "质量保障组", "基础服务组"],
           "产品线": ["财富产品线", "信贷产品线"], "应用": ["F-GCMS", "QA-DEMO"],
           "人员": ["DEMO001", "DEMO002", "DEMO003"]}


def values(p, key):
    raw = p.get(key) or []
    if isinstance(raw, str):
        raw = re.split("[,，、]", raw)
    return list(dict.fromkeys(str(x).strip() for x in raw if str(x).strip()))


def number(p, key):
    raw = p.get(key)
    if not raw:
        return 0
    match = re.search(r"\d+", str(raw))
    if not match:
        raise ValueError(f"{key} 请填写数字")
    return int(match.group())


def report(p):
    # 历史聊天记录中的通用字段仍可重放。
    axis = (values(p, "dimension") or values(p, "drill_dim") or ["部门"])[0]
    axis = {"按人": "人员", "不下钻": "部门"}.get(axis, axis)
    if axis not in FIELDS:
        raise ValueError(f"不支持的统计维度 {axis}")
    depts = values(p, "deptName") or values(p, "stat_targets") or ["杭州开发一部", "杭州开发二部"]
    periods = [v for key in PERIODS for v in values(p, key)]
    dates = values(p, "timeRange")
    if p.get("time_value"):
        (dates if p.get("time_type") == "按日期" else periods).append(p["time_value"])
    snapshot = "、".join(dates) or "最新"
    periods = periods or ["在建版本"]
    selected = values(p, FIELDS[axis]) or values(p, "drill_values")
    people = values(p, "perName")
    groups = values(p, "groupName")
    extra = values(p, "defectLevel") + values(p, "discoveryActivity")
    if "是" in values(p, "isPerfIssue"):
        extra.append("性能问题")
    rows = []
    for dept in depts:
        entities = [dept] if axis == "部门" else selected or SAMPLES[axis]
        for entity in entities:
            cells, total = [], 0
            for period in periods:
                # 单个实体数据只由查询口径决定，切换排序和筛选不会重算随机值。
                filters = [people if axis == "统计组" else [], groups if axis == "人员" else []]
                seed = json.dumps([dept, axis, entity, period, snapshot, filters], ensure_ascii=False)
                rng = Random(seed)
                defects, size = rng.randint(1, 60), rng.randint(10, 160)
                total += defects
                cells += [defects, size, round(defects / size, 4)]
                cells += [Random(seed + item).randint(0, defects) for item in extra]
            rows.append((total, [dept] + ([] if axis == "部门" else [entity]) + cells))
    rows = sorted((r for r in rows if r[0] >= number(p, "minCount")), reverse=True)
    top = number(p, "topN")
    if 0 < top < len(rows):
        rows = [r for r in rows if r[0] >= rows[top - 1][0]]
    headers = ["部门"] + ([] if axis == "部门" else [axis])
    for period in periods:
        headers.extend(f"{period} {k}" for k in ["缺陷数", "代码千行数", "缺陷密度", *extra])

    def line(cells):
        return "| " + " | ".join(str(x).replace("|", "｜").replace("\n", " ") for x in cells) + " |"

    return "\n".join([
        "### 整体缺陷密度（模拟数据）",
        f"统计维度：{axis}，快照：{snapshot}。未指定下钻范围时展示示例对象。",
        "本次参数 " + chr(96) + json.dumps(p, ensure_ascii=False) + chr(96), "",
        line(headers), line(["---"] * len(headers)), *[line(row) for _, row in rows],
        "" if rows else "没有符合条件的模拟数据。",
    ])


if __name__ == "__main__":
    print(report(json.load(sys.stdin)))
