package com.agentscopea2a.v2.trace.service;

import com.agentscopea2a.mapper.ck.TraceCkMapper;
import com.agentscopea2a.v2.auth.mapper.DeveloperPlPersonInfoMapper;
import com.agentscopea2a.v2.trace.model.TraceConversation;
import com.agentscopea2a.v2.trace.model.TraceFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/** 分批读取会话轮次及对应事件，将每轮的原始问答写入流式 Excel，避免整份报表驻留内存。 */
@Service
public class TraceExportService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int BATCH = 200;
    private static final String[] HEADERS = {"对话ID","用户ID","用户名","意图","问题","答案","失败原因","创建时间","耗时（秒）","路由到的子智能体"};
    private final TraceCkMapper traces;
    private final DeveloperPlPersonInfoMapper people;
    private final ObjectMapper json;

    /** 注入会话数据源 traces、人员台账 people 和事件解析器 json。 */
    public TraceExportService(TraceCkMapper traces, DeveloperPlPersonInfoMapper people, ObjectMapper json) {
        this.traces = traces;
        this.people = people;
        this.json = json;
    }

    /** 将 filter 匹配的全部轮次写入 out，不关闭调用方的流。无数据返回 false，写入异常抛出 IOException。 */
    public boolean write(TraceFilter filter, OutputStream out) throws IOException {
        var rounds = traces.exportRounds(filter, null, BATCH);
        if (rounds.isEmpty()) return false;
        Map<String,String> names = new HashMap<>();
        try (var book = new SXSSFWorkbook(50)) {
            book.setCompressTempFiles(true);
            var header = book.createCellStyle();
            var font = book.createFont();
            font.setBold(true);
            header.setFont(font);
            var date = book.createCellStyle();
            date.setDataFormat(book.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
            var seconds = book.createCellStyle();
            seconds.setDataFormat(book.createDataFormat().getFormat("0.0"));
            var wrap = book.createCellStyle();
            wrap.setWrapText(true);
            wrap.setVerticalAlignment(VerticalAlignment.TOP);
            Sheet sheet = null;
            int page = 0;
            while (!rounds.isEmpty()) {
                TraceUserNames.load(people, rounds, names);
                var events = loadEvents(rounds);
                for (var r : rounds) {
                    if (sheet == null || sheet.getLastRowNum() >= 1048575) {
                        sheet = book.createSheet(++page == 1 ? "会话历史" : "会话历史" + page);
                        sheet.createFreezePane(0, 1);
                        int[] widths = {40,18,15,16,48,78,32,23,14,24};
                        var titles = sheet.createRow(0);
                        for (int i = 0; i < HEADERS.length; i++) {
                            sheet.setColumnWidth(i, widths[i] * 256);
                            titles.createCell(i).setCellValue(HEADERS[i]);
                            titles.getCell(i).setCellStyle(header);
                        }
                    }
                    var data = events.getOrDefault(new Key(r.getConversationId(), r.getTraceId()), new Answers());
                    var row = sheet.createRow(sheet.getLastRowNum()+1);
                    String[] fields = {r.getConversationId(),r.getUserId(),names.get(r.getUserId()),"",
                            data.question,data.answer,data.failure(r)};
                    for (int i = 0; i < fields.length; i++) {
                        var cell = row.createCell(i);
                        if (i >= 4) cell.setCellStyle(wrap);
                        cell.setCellValue(fit(book, row, i, fields[i]));
                    }
                    row.createCell(7).setCellValue(r.getStartTs().toInstant().atZone(ZONE).toLocalDateTime());
                    row.getCell(7).setCellStyle(date);
                    row.createCell(8).setCellValue(Math.round(r.getDurationMs()/100.0)/10.0);
                    row.getCell(8).setCellStyle(seconds);
                    row.createCell(9).setCellValue("");
                }
                if (rounds.size() < BATCH) break;
                rounds = traces.exportRounds(filter, rounds.get(rounds.size()-1), BATCH);
            }
            for (Sheet tab : book) {
                tab.setAutoFilter(new CellRangeAddress(0, tab.getLastRowNum(), 0,
                        tab.getSheetName().equals("长文本") ? 3 : HEADERS.length-1));
            }
            book.write(out);
            return true;
        }
    }

    /** 事件分区覆盖本批最早开始到最晚结束，保证跨午夜完成的回答也能取到。 */
    private Map<Key,Answers> loadEvents(List<TraceConversation> rounds) throws IOException {
        LocalDate first = LocalDate.MAX, last = LocalDate.MIN;
        for (var r : rounds) {
            var start = r.getStartTs().toInstant().atZone(ZONE).toLocalDate();
            var end = r.getEndTs() == null ? start : r.getEndTs().toInstant().atZone(ZONE).toLocalDate();
            if (start.isBefore(first)) first = start;
            if (end.isAfter(last)) last = end;
            if (start.isAfter(last)) last = start;
        }
        Map<Key,Answers> result = new HashMap<>();
        for (var event : traces.exportEvents(rounds, first.minusDays(1).toString(), last.plusDays(1).toString())) {
            var key = new Key(event.get("cid"), event.get("tid"));
            var data = result.computeIfAbsent(key, k -> new Answers());
            data.accept(json.readTree(event.get("payload")));
        }
        return result;
    }

    /** Excel 每格最多 32767 个 UTF-16 单元；长文按主表行和字段分段保存，避免截断及拆开代理对。 */
    private static String fit(Workbook book, Row row, int column, String value) {
        if (value == null) return "";
        if (value.length() <= 32767) return value;
        var extra = book.getSheet("长文本");
        if (extra == null) {
            extra = book.createSheet("长文本");
            extra.createFreezePane(0, 1);
            extra.setColumnWidth(3, 100 * 256);
            var title = extra.createRow(0);
            String[] labels = {"主表位置","字段","片段序号","原文"};
            for (int i=0;i<labels.length;i++) title.createCell(i).setCellValue(labels[i]);
        }
        int from = extra.getLastRowNum()+2;
        for (int pos=0, part=1; pos<value.length(); part++) {
            int end = Math.min(pos+32000, value.length());
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end-1))) end--;
            var line = extra.createRow(extra.getLastRowNum()+1);
            line.createCell(0).setCellValue(row.getSheet().getSheetName()+"!"+(row.getRowNum()+1));
            line.createCell(1).setCellValue(HEADERS[column]);
            line.createCell(2).setCellValue(part);
            line.createCell(3).setCellValue(value.substring(pos,end));
            pos = end;
        }
        return "见长文本第" + from + "至" + (extra.getLastRowNum()+1) + "行";
    }

    /** 组合标识保证同一会话的不同提问不会串行。 */
    private record Key(String conversation, String trace) {}

    /** 按事件时间归并一轮问答，最终消息保留原始标签，不拼接中间推理。 */
    private static class Answers {
        String question = "", answer = "", error = "";

        /** 仅用最终消息中的内容。部分模型将最终回复放在 thinking 块中，沿用详情页的文本优先顺序。 */
        void accept(JsonNode event) {
            switch (event.path("type").asText()) {
                case "USER_INPUT" -> question = event.path("text").asText();
                case "POST_CALL" -> {
                    var msg = event.path("final_message");
                    var content = msg.isTextual() ? msg : msg.path("content");
                    if (content.isTextual()) answer = content.asText();
                    else {
                        var text = new StringJoiner("\n");
                        var fallback = new StringJoiner("\n");
                        for (var block : content) {
                            if (block.isTextual()) text.add(block.asText());
                            else if (block.hasNonNull("text")) text.add(block.get("text").asText());
                            else if (block.hasNonNull("thinking")) fallback.add(block.get("thinking").asText());
                        }
                        answer = text.length() > 0 ? text.toString() : fallback.toString();
                    }
                }
                case "ERROR" -> error = event.path("error_message").asText();
                case "CANCELLED" -> error = event.path("message").asText(event.path("reason").asText());
            }
        }

        String failure(TraceConversation r) {
            if ("SUCCESS".equals(r.getStatus())) return "";
            if (r.getErrorMessage() != null && !r.getErrorMessage().isBlank()) return r.getErrorMessage();
            if (!error.isBlank()) return error;
            return switch (Objects.toString(r.getStatus(),"")) {
                case "CANCELLED" -> "用户取消";
                case "TIMEOUT" -> "超时";
                case "ERROR", "FAILED" -> "执行失败";
                default -> "";
            };
        }
    }
}
