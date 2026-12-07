package com.agentscopea2a.v2.probe;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;

import java.util.ArrayList;
import java.util.List;

/**
 * Probe 证据 prompt 视图转换器（docs/202612/Probe证据注入prompt瘦身方案.md §3）。
 *
 * <p>把 sanitize 后仍含 HTML 表格标记的脚本 stdout 转成 prompt 友好的文本视图：
 * T1 纯表格 → Markdown 管道表；T2 纯文本段落 → 段落保留；T3 段落+表格混排 →
 * 按文档顺序交替；T4 无 HTML → 逐字节透传（零转换）。下载链接行（📥）整体剥离；
 * 列/行超限截断并附提示行（Agent 可重跑脚本取全量）。
 *
 * <p>无状态静态工具；{@code ProbeEvidence.resultSummary} 仍是单一真相源（存原文），
 * 本转换是注入侧渲染时函数，用户渲染路径不经过这里。
 */
public final class PromptStdoutView {

    private PromptStdoutView() {
    }

    /** prompt 视图选项（enabled + 截断阈值），hook/judge 装配同款透传。 */
    public record Options(boolean enabled, int maxRows, int maxCols) {
        public static final Options DISABLED = new Options(false, 20, 16);
        public static final Options DEFAULT = new Options(true, 20, 16);
    }

    private static final String DOWNLOAD_MARK = "📥";

    /** 快速探测: 含表格/段落 HTML 标记才走转换; 否则逐字节透传 (T4 零开销)。 */
    public static String toPromptView(String stdout) {
        return toPromptView(stdout, Options.DEFAULT);
    }

    public static String toPromptView(String stdout, Options options) {
        if (stdout == null || stdout.isEmpty() || options == null || !options.enabled()) {
            return stdout;
        }
        String lower = stdout.toLowerCase();
        if (!lower.contains("<table") && !lower.contains("<p") && !lower.contains("<div")) {
            return stdout;
        }
        try {
            String view = convert(stdout, options);
            return view == null || view.isBlank() ? stdout : view;
        } catch (Exception e) {
            // fail-open: 解析失败退化为剥标签取文本，宁可多给不吞数据
            try {
                String text = Jsoup.parse(stdout).text();
                return text == null || text.isBlank() ? stdout : text;
            } catch (Exception ignored) {
                return stdout;
            }
        }
    }

    private static String convert(String stdout, Options options) {
        Element body = Jsoup.parse(stdout).body();
        List<String> blocks = new ArrayList<>();
        collect(body, blocks, options);
        StringBuilder sb = new StringBuilder();
        for (String block : blocks) {
            if (block.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(block.strip());
        }
        return sb.toString();
    }

    /** 按文档顺序收集顶层块：表格 → 管道表，文本容器 → 段落；含表格的容器递归展开。 */
    private static void collect(Element element, List<String> blocks, Options options) {
        boolean skipElements = false;
        for (Node node : element.childNodes()) {
            if (node instanceof TextNode tn) {
                skipElements = false;
                String text = fold(tn.getWholeText());
                if (!text.isBlank()) {
                    if (text.contains(DOWNLOAD_MARK)) {
                        // 下载链接行（📥）整体剥离，连同紧随的链接文档壳
                        skipElements = true;
                    } else {
                        blocks.add(text);
                    }
                }
            } else if (node instanceof Element el) {
                if (skipElements) {
                    continue;
                }
                if ("table".equalsIgnoreCase(el.tagName())) {
                    String table = toMarkdownTable(el, options);
                    if (!table.isBlank()) {
                        blocks.add(table);
                    }
                } else if (!el.select("table").isEmpty()) {
                    collect(el, blocks, options);
                } else {
                    String text = fold(el.wholeText());
                    if (!text.isBlank() && !text.contains(DOWNLOAD_MARK)) {
                        blocks.add(text);
                    }
                }
            }
        }
    }

    private static String toMarkdownTable(Element table, Options options) {
        Elements rows = table.select("tr");
        if (rows.isEmpty()) {
            return "";
        }
        List<List<String>> matrix = new ArrayList<>();
        boolean hasHeader = false;
        for (Element tr : rows) {
            Elements allCells = tr.select("th,td");
            if (allCells.isEmpty()) {
                continue;
            }
            // 病态 HTML（th/td 同行混排）fail-open：全部单元格保留，不吞数据
            boolean isHeader = matrix.isEmpty() && !tr.select("th").isEmpty();
            hasHeader |= isHeader;
            matrix.add(cells(allCells));
        }
        if (matrix.isEmpty()) {
            return "";
        }
        int colLimit = Math.max(1, options.maxCols());
        int totalCols = matrix.stream().mapToInt(List::size).max().orElse(0);
        int keepCols = Math.min(totalCols, colLimit);
        boolean colTruncated = totalCols > keepCols;

        StringBuilder sb = new StringBuilder();
        int rowStart = 0;
        if (hasHeader) {
            appendRow(sb, matrix.get(0), keepCols, colTruncated, totalCols);
            sb.append("|");
            for (int c = 0; c < keepCols; c++) {
                sb.append(" --- |");
            }
            if (colTruncated) {
                sb.append(" …(共 ").append(totalCols).append(" 列) |");
            }
            sb.append('\n');
            rowStart = 1;
        }
        List<List<String>> dataRows = matrix.subList(rowStart, matrix.size());
        int rowLimit = Math.max(1, options.maxRows());
        int keepRows = Math.min(dataRows.size(), rowLimit);
        for (int r = 0; r < keepRows; r++) {
            appendRow(sb, dataRows.get(r), keepCols, colTruncated, totalCols);
        }
        if (dataRows.size() > keepRows) {
            sb.append("| …(共 ").append(dataRows.size())
                    .append(" 行，仅展示前 ").append(keepRows)
                    .append(" 行，如需完整数据请重新调用该脚本) |\n");
        }
        return sb.toString();
    }

    private static void appendRow(StringBuilder sb, List<String> cells, int keepCols,
                                  boolean colTruncated, int totalCols) {
        sb.append("|");
        for (int c = 0; c < keepCols; c++) {
            sb.append(' ').append(c < cells.size() ? escapeCell(cells.get(c)) : "").append(" |");
        }
        if (colTruncated) {
            sb.append(" …(共 ").append(totalCols).append(" 列) |");
        }
        sb.append('\n');
    }

    private static List<String> cells(Elements rowCells) {
        List<String> out = new ArrayList<>(rowCells.size());
        rowCells.forEach(c -> out.add(fold(c.wholeText())));
        return out;
    }

    /** trim + 内部换行/连续空白折叠为单个空格。 */
    private static String fold(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String escapeCell(String cell) {
        return cell.replace("|", "\\|");
    }
}
