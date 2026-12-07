package com.agentscopea2a.v2.probe;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Probe 证据 prompt 视图转换器（docs/202612/Probe证据注入prompt瘦身方案.md §5.1）：
 * T1 表格→管道表 / T2 段落 / T3 混排按文档顺序 / T4 无 HTML 逐字节透传；
 * 下载链接行整体剥离；列/行超限截断+提示；病态 HTML fail-open；开关关闭=原文。
 */
class PromptStdoutViewTest {

    private static final String TABLE_HTML =
            "<div class=\"unified-table\"><table><thead><tr>"
                    + "<th>部门</th><th>缺陷密度</th><th>环比</th></tr></thead><tbody>"
                    + "<tr><td>杭州开发一部</td><td>3.1</td><td>-0.2</td></tr>"
                    + "<tr><td>杭州开发二部</td><td>2.8</td><td>+0.1</td></tr>"
                    + "</tbody></table></div>";

    // ------------------------------------------------- T1 纯表格

    @Test
    void pureHtmlTableBecomesMarkdownPipeTable() {
        String view = PromptStdoutView.toPromptView(TABLE_HTML);
        assertTrue(view.contains("| 部门 | 缺陷密度 | 环比 |"));
        assertTrue(view.contains("| --- | --- | --- |"));
        assertTrue(view.contains("| 杭州开发一部 | 3.1 | -0.2 |"));
        assertTrue(view.contains("| 杭州开发二部 | 2.8 | +0.1 |"));
        assertFalse(view.contains("<table"));
        assertFalse(view.contains("<div"));
        assertFalse(view.contains("unified-table"));
    }

    // ------------------------------------------------- T2 纯文本段落

    @Test
    void pureParagraphPreserved() {
        String html = "<p>本期 defect_density 为 3.1，环比下降 0.2。</p>";
        String view = PromptStdoutView.toPromptView(html);
        assertEquals("本期 defect_density 为 3.1，环比下降 0.2。", view);
    }

    @Test
    void bareTextInDivPreserved() {
        String html = "<div>本期代码行 12000 行，环比增长 5%。</div>";
        assertEquals("本期代码行 12000 行，环比增长 5%。",
                PromptStdoutView.toPromptView(html));
    }

    // ------------------------------------------------- T3 混排

    @Test
    void mixedParagraphThenTableKeepsOrder() {
        String html = "<p>本期整体质量向好，明细如下。</p>" + TABLE_HTML;
        String view = PromptStdoutView.toPromptView(html);
        int paraAt = view.indexOf("本期整体质量向好");
        int tableAt = view.indexOf("| 部门 |");
        assertTrue(paraAt >= 0 && tableAt > paraAt);
        assertTrue(view.contains("| 杭州开发一部 | 3.1 | -0.2 |"));
    }

    @Test
    void mixedTableThenParagraphKeepsOrder() {
        String html = TABLE_HTML + "<p>结论：两部密度均低于阈值。</p>";
        String view = PromptStdoutView.toPromptView(html);
        int tableAt = view.indexOf("| 部门 |");
        int paraAt = view.indexOf("结论：两部密度均低于阈值");
        assertTrue(tableAt >= 0 && paraAt > tableAt);
    }

    // ------------------------------------------------- T4 无 HTML 透传

    @Test
    void plainTextPassesThroughByteIdentical() {
        String raw = "部门|缺陷密度\n杭州开发一部|3.1\n杭州开发二部|2.8";
        assertEquals(raw, PromptStdoutView.toPromptView(raw));
    }

    @Test
    void markdownTablePassesThroughByteIdentical() {
        String raw = "| 部门 | 值 |\n| --- | --- |\n| 一部 | 3.1 |";
        assertEquals(raw, PromptStdoutView.toPromptView(raw));
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertEquals(null, PromptStdoutView.toPromptView(null));
        assertEquals("", PromptStdoutView.toPromptView(""));
    }

    // ------------------------------------------------- 下载链接剥离

    @Test
    void downloadLinkLineStrippedEntirely() {
        String html = TABLE_HTML + "\n📥 <!DOCTYPE html><html><body>"
                + "<a href=\"http://127.0.0.1/dl/result.csv\">result.csv</a>"
                + "</body></html>";
        String view = PromptStdoutView.toPromptView(html);
        assertTrue(view.contains("| 杭州开发一部 | 3.1 | -0.2 |"));
        assertFalse(view.contains("📥"));
        assertFalse(view.contains("DOCTYPE"));
        assertFalse(view.contains("result.csv"));
        assertFalse(view.contains("href"));
    }

    // ------------------------------------------------- 列数上限

    @Test
    void wideTableKeepsFirstSixteenColsWithMarker() {
        StringBuilder th = new StringBuilder();
        StringBuilder td = new StringBuilder();
        for (int c = 1; c <= 20; c++) {
            th.append("<th>列").append(c).append("</th>");
            td.append("<td>v").append(c).append("</td>");
        }
        String html = "<table><tr>" + th + "</tr><tr>" + td + "</tr></table>";
        String view = PromptStdoutView.toPromptView(html);
        assertTrue(view.contains("| 列1 |"));
        assertTrue(view.contains("| 列16 "));
        assertFalse(view.contains("列17"));
        assertTrue(view.contains("…(共 20 列) |"));
    }

    // ------------------------------------------------- 行数上限 + 提示

    @Test
    void longTableKeepsFirstTwentyRowsWithHint() {
        StringBuilder rows = new StringBuilder();
        for (int r = 1; r <= 30; r++) {
            rows.append("<tr><td>部门").append(r).append("</td><td>").append(r)
                    .append(".0</td></tr>");
        }
        String html = "<table><tr><th>部门</th><th>值</th></tr>" + rows + "</table>";
        String view = PromptStdoutView.toPromptView(html);
        assertTrue(view.contains("| 部门20 | 20.0 |"));
        assertFalse(view.contains("部门21"));
        assertTrue(view.contains("| …(共 30 行，仅展示前 20 行，"
                + "如需完整数据请重新调用该脚本) |"));
    }

    @Test
    void customLimitsFromOptions() {
        String html = "<table><tr><th>a</th><th>b</th><th>c</th><th>d</th></tr>"
                + "<tr><td>1</td><td>2</td><td>3</td><td>4</td></tr>"
                + "<tr><td>5</td><td>6</td><td>7</td><td>8</td></tr>"
                + "<tr><td>9</td><td>10</td><td>11</td><td>12</td></tr></table>";
        String view = PromptStdoutView.toPromptView(
                html, new PromptStdoutView.Options(true, 2, 2));
        assertTrue(view.contains("| a | b | …(共 4 列) |"));
        assertTrue(view.contains("| 1 | 2 | …(共 4 列) |"));
        assertTrue(view.contains("| 5 | 6 | …(共 4 列) |"));
        assertFalse(view.contains("| 9 |"));
        assertTrue(view.contains("仅展示前 2 行"));
    }

    // ------------------------------------------------- 开关关闭 = 原文

    @Test
    void disabledOptionsReturnRawVerbatim() {
        assertEquals(TABLE_HTML, PromptStdoutView.toPromptView(TABLE_HTML,
                PromptStdoutView.Options.DISABLED));
    }

    // ------------------------------------------------- fail-open

    @Test
    void malformedHtmlDoesNotThrowAndKeepsData() {
        String broken = "<div class=\"unified-table\"><table><tr><th>部门</th>"
                + "<td>杭州开发一部<td>3.1";
        String view = PromptStdoutView.toPromptView(broken);
        assertTrue(view.contains("杭州开发一部") || view.contains("3.1"));
    }

    @Test
    void cellTextFoldedAndTrimmed() {
        String html = "<table><tr><th>说明</th></tr>"
                + "<tr><td>第一行\n第二行   多空格</td></tr></table>";
        String view = PromptStdoutView.toPromptView(html);
        assertTrue(view.contains("第一行 第二行 多空格"));
        assertFalse(view.contains("\n第二行"));
    }
}
