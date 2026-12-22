package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import org.springframework.web.util.HtmlUtils;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 分析通知、催办和结果报告共用的部门经办人反馈进度表。 */
final class PptFeedbackMailTable {
    private PptFeedbackMailTable() {}

    /** 根据当前报告或预览范围渲染展示内容。 */
    static String render(List<PptAnomalyMapper.FindingRow> findings,
                         List<PptAnomalyMapper.ResultHandler> handlers, Map<String, String> names, boolean showPending) {
        var items = new LinkedHashMap<Long, PptAnomalyMapper.FindingRow>();
        findings.forEach(item -> items.putIfAbsent(item.id(), item));
        // 多事项可能有不同的人员顺序，部门汇总以首次出现为准。
        var rows = new LinkedHashMap<String, Map<Long, PptAnomalyMapper.FindingRow>>();
        var assigned = new java.util.HashSet<Long>();
        for (var handler : handlers) {
            var item = items.get(handler.findingId());
            if (item == null || handler.userId() == null || handler.userId().isBlank()) continue;
            rows.computeIfAbsent(handler.userId(), key -> new LinkedHashMap<>()).putIfAbsent(item.id(), item);
            assigned.add(item.id());
        }
        var unassigned = items.values().stream().filter(item -> !assigned.contains(item.id())).toList();
        var html = new StringBuilder("<table cellpadding=\"10\" cellspacing=\"0\" border=\"1\" style=\"border-collapse:collapse;width:100%;max-width:800px;border:1px solid #cbd5e1;font-family:Arial,Microsoft YaHei,sans-serif;font-size:14px;text-align:center\">")
                .append("<thead><tr style=\"background:#edf2f7\"><th scope=\"col\">人员</th><th scope=\"col\">共涉及分析数</th><th scope=\"col\">已分析反馈数</th>");
        if (showPending) html.append("<th scope=\"col\">待分析数</th>");
        html.append("</tr></thead><tbody>");
        var progress = new ArrayList<Progress>();
        rows.forEach((user, tasks) -> progress.add(summarize(
                names.containsKey(user) ? names.get(user) + "（" + user + "）" : user, tasks.values(), false)));
        if (!unassigned.isEmpty()) progress.add(summarize("待分派", unassigned, true));
        // 稳定排序保留同数量人员的首次出现顺序，合计按去重后的事项单独计算。
        if (showPending) progress.sort(Comparator.comparingLong(Progress::pending).reversed());
        progress.forEach(item -> html.append(row(item, false, showPending)));
        html.append("</tbody><tfoot>").append(row(summarize("合计", items.values(), false), true, showPending))
                .append("</tfoot></table>");
        return html.append("<p style=\"font-size:12px;color:#64748b\">按当前事项反馈状态统计。共同经办的事项分别计入各经办人，合计按事项去重；待分派事项单独列示。</p>").toString();
    }

    /** 识别已完成反馈或分析的事项状态。 */
    static boolean isAnalyzed(String status) {
        return "CONFIRMED".equals(status) || "ADJUSTED".equals(status);
    }

    /** 每行只统计一次，排序与邮件展示使用相同的待分析数。 */
    private record Progress(String name, int count, long pending, boolean unassigned) {}

    private static Progress summarize(String name, Collection<PptAnomalyMapper.FindingRow> items, boolean unassigned) {
        long pending = items.stream().filter(item -> !isAnalyzed(item.status())).count();
        return new Progress(name, items.size(), pending, unassigned);
    }

    /** 保留待分派的原有醒目样式，待分析列仅对正数使用邮件兼容的内联红色。 */
    private static String row(Progress item, boolean total, boolean showPending) {
        String cell = item.unassigned() ? "<td style=\"color:#b91c1c\">" : "<td>";
        String pendingCell = item.pending() > 0
                ? "<td><strong style=\"color:#b91c1c\">" + item.pending() + "</strong></td>" : "<td>0</td>";
        return "<tr" + (total ? " style=\"font-weight:bold;background:#f8fafc\"" : "") + ">"
                + cell + HtmlUtils.htmlEscape(item.name()) + "</td>" + cell + item.count() + "</td>"
                + cell + (item.count() - item.pending()) + "</td>"
                + (showPending ? pendingCell : "") + "</tr>";
    }
}
