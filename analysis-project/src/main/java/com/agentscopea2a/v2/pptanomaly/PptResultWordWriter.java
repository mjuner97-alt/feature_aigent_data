package com.agentscopea2a.v2.pptanomaly;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.util.Units;
import org.apache.poi.xwpf.usermodel.*;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STMerge;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STTabJc;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 例会反馈 Word 导出器，将页面预览、富文本说明、表格及附件图片写入文档。 */
@Component
@ConditionalOnProperty(prefix = "spring.datasource.hikari.gauss-customer", name = "enabled", havingValue = "true")
public class PptResultWordWriter {
    private static final String FILE_PREFIX = "ppt-feedback-files:v1\n";
    private static final String HTML_PREFIX = "ppt-feedback-html:v1\n";
    private static final String FEEDBACK_BLUE = "0000FF";
    private final PptAnomalyService service;
    private final ObjectMapper mapper;

    /** 装配原页和附件读取服务及反馈 JSON 解析依赖。 */
    public PptResultWordWriter(PptAnomalyService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    /** 将批次反馈汇总导出为包含预览图片、反馈说明及附件的 Word 字节流。 */
    public byte[] write(PptResultService.Report report, String userId) {
        return write(report, userId, true);
    }

    /** 原件缺失时使用已保存的页标题和反馈内容生成邮件汇总。 */
    byte[] write(PptResultService.Report report, String userId, boolean includeOriginalPages) {
        return write(report, userId, includeOriginalPages, Map.of());
    }

    /** 手动导出显式传入授权明细，邮件沿用空映射。 */
    byte[] write(PptResultService.Report report, String userId, boolean includeOriginalPages,
                 Map<Integer, List<PptDetailService.View>> details) {
        try (var document = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            document.createStyles();
            var section = document.getDocument().getBody().addNewSectPr();
            var size = section.addNewPgSz();
            size.setW(BigInteger.valueOf(11906));
            size.setH(BigInteger.valueOf(16838));
            var margins = section.addNewPgMar();
            margins.setTop(BigInteger.valueOf(1080));
            margins.setBottom(BigInteger.valueOf(1080));
            margins.setLeft(BigInteger.valueOf(1080));
            margins.setRight(BigInteger.valueOf(1080));
            String documentTitle = report.fileName().replaceFirst("(?i)\\.pptx$", "");
            heading(document, documentTitle, 20).setAlignment(ParagraphAlignment.CENTER);
            var originalTitles = includeOriginalPages
                    ? service.originalSlideTitlesByPage(report.versionId(), report.pages().stream().map(PptResultService.Page::pageNo).toList())
                    : Map.<Integer, String>of();
            for (var page : report.pages()) {
                var title = document.createParagraph();
                title.setSpacingBefore(240);
                title.setKeepNext(true);
                var run = title.createRun();
                font(run);
                run.setBold(true);
                run.setFontSize(15);
                String originalTitle = label(originalTitles.get(page.pageNo()), label(page.title(), "未命名页面"));
                String titleWithoutNumber = originalTitle.replaceFirst(
                        "^\\s*[0-9]+(?:[.．。\\-－–—][0-9]+)+[.．。、\\s]*", "").strip();
                run.setText("P" + page.pageNo() + " · " + label(titleWithoutNumber, originalTitle));
                if (includeOriginalPages) {
                    try (var input = service.slidePreview(report.versionId(), page.pageNo(), userId, true).getInputStream()) {
                        picture(document.createParagraph(), input.readAllBytes(), "P" + page.pageNo(), 470);
                    }
                }
                writeDetails(document, details.getOrDefault(page.pageNo(), List.of()));
                if (!page.items().isEmpty()) {
                    heading(document, "补充说明：", 12).getRuns().get(0).setColor(FEEDBACK_BLUE);
                }
                for (var item : page.items()) {
                    if (item.feedbackEntries().isEmpty() && !report.currentHandlersOnly()) {
                        String status = PptFeedbackMailTable.isAnalyzed(item.status()) ? "已反馈，未填写说明" : "待反馈";
                        text(document.createParagraph(), status).setColor(FEEDBACK_BLUE);
                    }
                    for (var entry : item.feedbackEntries()) {
                        feedback(document, item.findingId(), entry, userId);
                    }
                }
            }
            if (report.pages().isEmpty()) text(document.createParagraph(), "该版本暂无需反馈的事项");
            document.write(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "生成 Word 失败，请检查原始 PPT 和反馈图片后重试", e);
        }
    }

    /** 按授权分组的原始顺序连续输出明细，省略部门名，保留重复行和单元格内换行。 */
    private void writeDetails(XWPFDocument document, List<PptDetailService.View> groups) {
        int count = groups.stream().mapToInt(group -> group.lines().size()).sum();
        if (count == 0) return;
        var title = heading(document, "明细", 12);
        // 使用段距代替空段落，避免分页时标题和首条明细分离。
        title.setSpacingBefore(320);
        title.getRuns().get(0).setColor("1E4782");
        int indent = 240 + 140 * Integer.toString(count).length();
        int index = 0;
        for (var group : groups) {
            for (String line : group.lines()) {
                index++;
                var paragraph = document.createParagraph();
                paragraph.setSpacingBetween(1.35);
                paragraph.setSpacingAfter(index == count ? 240 : 80);
                if (count > 1) {
                    // 制表位和悬挂缩进共用正文起点，使手动换行和自动折行都避开序号。
                    paragraph.setIndentationLeft(indent);
                    paragraph.setIndentationHanging(indent);
                    var tab = paragraph.getCTP().getPPr().addNewTabs().addNewTab();
                    tab.setVal(STTabJc.LEFT);
                    tab.setPos(BigInteger.valueOf(indent));
                    var number = text(paragraph, index + ".");
                    number.setBold(true);
                    number.setColor("2856B8");
                    number.addTab();
                }
                text(paragraph, line).setColor("263954");
            }
        }
    }

    /** 解包反馈说明和附件索引，将富文本及图片写入 Word。 */
    private void feedback(XWPFDocument document, long findingId, PptResultService.Feedback entry, String userId) throws IOException {
        String value = entry.explanation();
        List<String> files = List.of();
        // 先拆出附件索引，再按说明版本标记处理富文本或历史纯文字。
        if (value.startsWith(FILE_PREFIX)) {
            var content = mapper.readTree(value.substring(FILE_PREFIX.length()));
            value = content.path("explanation").asText();
            files = mapper.convertValue(content.path("files"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        }
        var context = new Images(findingId, userId, files, new HashSet<>());
        var first = document.createParagraph();
        var name = text(first, entry.label());
        name.setColor(FEEDBACK_BLUE);
        name.setBold(true);
        text(first, "：").setColor(FEEDBACK_BLUE);
        if (value.startsWith(HTML_PREFIX)) {
            var body = Jsoup.parseBodyFragment(value.substring(HTML_PREFIX.length())).body();
            body.select("script,style,iframe,object,svg").remove();
            first = blocks(document, body.childNodes(), context, first);
        } else {
            text(first, label(value, "已反馈，未填写说明")).setColor(FEEDBACK_BLUE);
            first = null;
        }
        for (int index = 0; index < files.size(); index++) {
            if (!context.used().contains(index)) {
                attachment(first == null ? document.createParagraph() : first, context, index, 470);
                first = null;
            }
        }
    }

    /** 递归将反馈 HTML 的块级内容转换为 Word 段落及表格。 */
    private XWPFParagraph blocks(XWPFDocument document, List<Node> nodes, Images images, XWPFParagraph first) throws IOException {
        XWPFParagraph inline = null;
        for (var node : nodes) {
            if (node instanceof Element element && element.tagName().equals("table")) {
                if (element.selectFirst("tr") == null) continue;
                if (first != null) {
                    // 反馈以表格开头时，署名段落只有文字，POI 设置与下段同页前需要先初始化段落属性。
                    if (!first.getCTP().isSetPPr()) first.getCTP().addNewPPr();
                    first.setKeepNext(true);
                }
                first = null;
                table(document, element, images);
                inline = null;
            } else if (node instanceof Element element && Set.of("div", "ul", "ol").contains(element.tagName())) {
                first = blocks(document, element.childNodes(), images, first);
                inline = null;
            } else if (node instanceof Element element && Set.of("p", "li").contains(element.tagName())) {
                var paragraph = first == null ? document.createParagraph() : first;
                first = null;
                if (element.tagName().equals("li")) text(paragraph, "• ").setColor(FEEDBACK_BLUE);
                for (var child : element.childNodes()) {
                    inline(paragraph, child, images, false, false, false, 470);
                }
                inline = null;
            } else if (!(node instanceof TextNode textNode && textNode.isBlank())) {
                if (inline == null) {
                    inline = first == null ? document.createParagraph() : first;
                    first = null;
                }
                inline(inline, node, images, false, false, false, 470);
            }
        }
        return first;
    }

    /** Word 表格跨行单元格的结束行及列跨度。 */
    private record Span(int lastRow, int columns) {}

    /** 将反馈 HTML 表格转换为 Word 表格并处理跨行跨列单元格。 */
    private void table(XWPFDocument document, Element html, Images images) throws IOException {
        var rows = html.select("tr").stream().filter(row -> row.closest("table") == html).toList();
        if (rows.isEmpty()) return;
        var table = document.createTable();
        table.setWidth("100%");
        table.removeRow(0);
        // 记录跨行单元格占用的列，后续行继续写入对应 Word 合并标记。
        Map<Integer, Span> spans = new HashMap<>();
        int totalColumns = 0;
        for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
            var row = table.createRow();
            while (!row.getTableCells().isEmpty()) row.removeCell(0);
            var cells = rows.get(rowIndex).children().stream()
                    .filter(cell -> Set.of("td", "th").contains(cell.tagName())).toList();
            int column = 0;
            int nextCell = 0;
            while (nextCell < cells.size() || spans.containsKey(column)) {
                var cell = row.createCell();
                var properties = cell.getCTTc().addNewTcPr();
                var span = spans.get(column);
                int width;
                if (span != null) {
                    width = span.columns();
                    properties.addNewVMerge().setVal(STMerge.CONTINUE);
                    if (span.lastRow() == rowIndex) spans.remove(column);
                } else {
                    var source = cells.get(nextCell++);
                    width = span(source, "colspan");
                    int height = span(source, "rowspan");
                    if (height > 1) {
                        spans.put(column, new Span(rowIndex + height - 1, width));
                        properties.addNewVMerge().setVal(STMerge.RESTART);
                    }
                    inline(cell.getParagraphs().get(0), source, images, source.tagName().equals("th"), false, false, 150);
                }
                if (width > 1) properties.addNewGridSpan().setVal(BigInteger.valueOf(width));
                column += width;
            }
            totalColumns = Math.max(totalColumns, column);
        }
        var grid = table.getCTTbl().addNewTblGrid();
        for (int column = 0; column < totalColumns; column++) {
            grid.addNewGridCol().setW(BigInteger.valueOf(9746L / totalColumns));
        }
        document.createParagraph();
    }

    /** 读取单元格合并跨度，异常属性使用一格。 */
    private int span(Element cell, String attribute) {
        String value = cell.attr(attribute);
        return value.matches("[1-9]\\d{0,2}") ? Integer.parseInt(value) : 1;
    }

    /** 递归转换文字样式、换行及图片，保留反馈内容的展示顺序。 */
    private void inline(XWPFParagraph paragraph, Node node, Images images,
                        boolean bold, boolean italic, boolean underline, int imageWidth) throws IOException {
        if (node instanceof TextNode value) {
            var run = text(paragraph, value.getWholeText());
            run.setColor(FEEDBACK_BLUE);
            run.setBold(bold);
            run.setItalic(italic);
            if (underline) run.setUnderline(UnderlinePatterns.SINGLE);
            return;
        }
        if (!(node instanceof Element element)) return;
        String tag = element.tagName();
        if (tag.equals("br")) {
            paragraph.createRun().addBreak();
            return;
        }
        if (tag.equals("img")) {
            // 编辑器图片占位按附件索引读取，附件由业务服务执行归属和权限校验。
            String slot = element.attr("data-feedback-image");
            if (slot.matches("[0-2]")) {
                attachment(paragraph, images, Integer.parseInt(slot), imageWidth);
            } else if (element.attr("src").matches("(?i)data:image/(png|jpeg|gif|webp);base64,[a-z0-9+/=]+")) {
                String source = element.attr("src");
                try {
                    picture(paragraph, Base64.getDecoder().decode(source.substring(source.indexOf(',') + 1)), "反馈图片", imageWidth);
                } catch (IllegalArgumentException e) {
                    throw new IOException("反馈图片数据无效", e);
                }
            }
            return;
        }
        for (var child : element.childNodes()) {
            inline(paragraph, child, images, bold || Set.of("b", "strong").contains(tag),
                    italic || Set.of("i", "em").contains(tag), underline || tag.equals("u"), imageWidth);
        }
        if (Set.of("p", "div", "li", "tr").contains(tag)) paragraph.createRun().addBreak();
    }

    /** Word 导出中单条反馈的附件索引及已嵌入位置。 */
    private record Images(long findingId, String userId, List<String> files, Set<Integer> used) {}

    /** 按附件索引读取授权图片并嵌入 Word，记录已使用的附件位置。 */
    private void attachment(XWPFParagraph paragraph, Images context, int index, int width) throws IOException {
        if (index >= context.files().size()) return;
        String name = context.files().get(index);
        try (var input = service.feedbackAttachment(context.findingId(), name, context.userId(), true).getInputStream()) {
            picture(paragraph, input.readAllBytes(), name, width);
        }
        context.used().add(index);
    }

    /** 直接嵌入 PNG 和 JPEG，按原始尺寸等比设置在 Word 中的显示大小。 */
    private void picture(XWPFParagraph paragraph, byte[] bytes, String name, int maxWidth) throws IOException {
        try (var source = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(source);
            if (!readers.hasNext()) throw new IOException("无法读取图片 " + name);
            var reader = readers.next();
            try {
                reader.setInput(source, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                double scale = Math.min(1, Math.min((double) maxWidth / width, 500d / height));
                int format = switch (reader.getFormatName().toLowerCase(java.util.Locale.ROOT)) {
                    case "png" -> Document.PICTURE_TYPE_PNG;
                    case "jpeg", "jpg" -> Document.PICTURE_TYPE_JPEG;
                    default -> 0;
                };
                if (format == 0) {
                    var png = new ByteArrayOutputStream();
                    if (!ImageIO.write(reader.read(0), "png", png)) throw new IOException("无法转换图片 " + name);
                    bytes = png.toByteArray();
                    format = Document.PICTURE_TYPE_PNG;
                }
                paragraph.createRun().addPicture(new ByteArrayInputStream(bytes), format, name,
                        Units.toEMU(width * scale), Units.toEMU(height * scale));
            } finally {
                reader.dispose();
            }
        } catch (org.apache.poi.openxml4j.exceptions.InvalidFormatException e) {
            throw new IOException("无法导出图片 " + name, e);
        }
    }

    /** 创建指定字号的 Word 标题段落。 */
    private XWPFParagraph heading(XWPFDocument document, String value, int size) {
        var paragraph = document.createParagraph();
        paragraph.setSpacingAfter(120);
        paragraph.setKeepNext(true);
        var run = text(paragraph, value);
        run.setBold(true);
        run.setFontSize(size);
        return paragraph;
    }

    /** 创建应用统一字体的 Word 文本片段。 */
    private XWPFRun text(XWPFParagraph paragraph, String value) {
        var run = paragraph.createRun();
        font(run);
        String[] lines = value.split("\\R", -1);
        for (int index = 0; index < lines.length; index++) {
            if (index > 0) run.addBreak();
            run.setText(lines[index]);
        }
        return run;
    }

    /** 设置 Word 文本片段的中文及西文字体。 */
    private void font(XWPFRun run) {
        run.setFontFamily("宋体");
        run.setFontFamily("宋体", XWPFRun.FontCharRange.eastAsia);
        run.setFontSize(11);
    }

    /** 规范化展示文字，空值使用给定占位文本。 */
    private String label(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
