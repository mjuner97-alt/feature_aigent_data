package com.agentscopea2a.v2.pptanomaly;

import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import java.util.*;

/** 将工作簿中的说明关联到当前版本已分派的页面，不创建或修改事项。 */
final class PptDetailWorkbook {
    /** 当前有效事项的匹配字段。 */
    record Target(int page, String title, List<String> departments) {}
    /** 同页同部门的展示键。 */
    record Key(int page, String department) {}
    /** 保留原行号，重复说明也逐行展示。 */
    record Line(int row, String text) {}
    /** 版本内按页面和部门存储的正文。 */
    record Group(int page, String title, String department, List<Line> lines) {}
    /** 未命中的原始位置及原因。 */
    record Issue(String sheet, int row, String title, String reason) {}
    /** 完整计数与有界的问题样本。 */
    record Parsed(int sheets, List<String> skippedSheets, int total, int matched, List<Issue> issues, Collection<Group> groups) {}

    private final Map<String, Map<Integer, Set<String>>> pages = new HashMap<>();
    private final List<String> configured;
    private final Map<Key, Group> groups = new LinkedHashMap<>();
    private final List<Issue> issues = new ArrayList<>();
    private final DataFormatter formatter = new DataFormatter(Locale.CHINA);
    private int rows, cells, chars, total, matched;

    PptDetailWorkbook(List<Target> targets, Collection<String> departments) {
        configured = departments.stream().map(String::strip).filter(name -> !name.isEmpty()).distinct()
                .sorted(Comparator.comparingInt(String::length).reversed()).toList();
        // 只取公式缓存值，避免触发计算和外部引用。
        formatter.setUseCachedValuesForFormulaCells(true);
        for (var target : targets) {
            pages.computeIfAbsent(PptImportSnapshotWriter.titleKey(target.title()), k -> new HashMap<>())
                    .computeIfAbsent(target.page(), k -> new HashSet<>()).addAll(target.departments());
        }
    }

    /** 校验实际文件类型，限制整版解析量，空工作表不参与模板校验。 */
    Parsed parse(byte[] bytes, boolean xlsx) {
        if (xlsx) checkExpansion(bytes);
        InputStream input = new ByteArrayInputStream(bytes);
        try (Workbook book = WorkbookFactory.create(input)) {
            if (xlsx ? !(book instanceof XSSFWorkbook xml) || xml.isMacroEnabled() : !(book instanceof HSSFWorkbook))
                throw invalid("文件格式与扩展名不符或包含宏");
            if (book.getNumberOfSheets() > 50) throw invalid("工作表不能超过 50 张");
            var skipped = new ArrayList<String>();
            for (int i = 0; i < book.getNumberOfSheets(); i++) {
                String name = book.getSheetName(i);
                // 先筛选工作表，避免汇总、说明等辅助页参与模板校验和明细计数。
                if (book.isSheetHidden(i) || book.isSheetVeryHidden(i)) {
                    skipped.add(name);
                    continue;
                }
                String department = departmentFor(name);
                if (department == null || !readSheet(book.getSheetAt(i), department)) skipped.add(name);
            }
            return new Parsed(book.getNumberOfSheets(), skipped, total, matched, issues, groups.values());
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无法读取 Excel，请检查是否损坏、加密或格式错误", e);
        }
    }

    /** POI 在返回工作簿前就会分配对象，先流式限制 XLSX 解压总量。 */
    private static void checkExpansion(byte[] bytes) {
        try (var zip = new ZipArchiveInputStream(new ByteArrayInputStream(bytes))) {
            byte[] buffer = new byte[8192];
            int size = 0, entries = 0;
            // SXSSF 等导出工具默认写入 ZIP64，使用与 POI 一致的解压器读取数据描述符。
            while (zip.getNextEntry() != null) {
                if (++entries > 2000) throw invalid("Excel 内部文件过多");
                int n;
                while ((n = zip.read(buffer)) >= 0) {
                    if ((size += n) > 32 * 1024 * 1024) throw invalid("Excel 解压后超过 32 MB");
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw invalid("无法解压 Excel，请检查文件格式");
        }
    }

    /** 优先识别完整长名称，避免“杭州开发一部”同时被归到“开发一部”。 */
    private String departmentFor(String name) {
        String department = null;
        String remaining = name;
        for (String candidate : configured) {
            if (!remaining.contains(candidate)) continue;
            if (department == null) {
                department = candidate;
                // 屏蔽已匹配的名称，仍需检测表名其他位置是否明确写了第二个部门。
                remaining = name.replace(candidate, "\u0000");
            } else {
                throw invalid("工作表“" + name + "”同时包含“" + department + "”和“" + candidate + "”，请每张表只保留一个部门名");
            }
        }
        return department;
    }

    /** 返回是否找到有效模板。允许表头前有说明行，合并标题仅在实际合并范围内生效。 */
    private boolean readSheet(Sheet sheet, String department) {
        String name = sheet.getSheetName();
        int title = -1, note = -1;
        boolean nonempty = false;
        var merges = new TreeMap<Integer, Integer>();
        for (Row row : sheet) {
            if (++rows > 20000 || (cells += row.getPhysicalNumberOfCells()) > 400000)
                throw invalid("工作簿超过 2 万行或 40 万个单元格");
            if (title < 0) {
                for (Cell cell : row) {
                    String label = value(cell);
                    nonempty |= !label.isEmpty();
                    if ("标题".equals(label)) {
                        if (title >= 0) throw invalid(name + " 重复表头：标题");
                        title = cell.getColumnIndex();
                    }
                    if ("补充说明".equals(label)) {
                        if (note >= 0) throw invalid(name + " 重复表头：补充说明");
                        note = cell.getColumnIndex();
                    }
                }
                if (title < 0 && note < 0) continue;
                if (title < 0 || note < 0) throw invalid(name + " 缺少表头：" + (title < 0 ? "标题" : "补充说明"));
                for (var region : sheet.getMergedRegions()) {
                    if (region.getFirstColumn() == title && region.getFirstRow() > row.getRowNum())
                        merges.put(region.getFirstRow(), region.getLastRow());
                }
                continue;
            }
            String text = value(row.getCell(note));
            if (text.isEmpty()) continue;
            int index = row.getRowNum();
            var range = merges.floorEntry(index);
            Row source = range != null && range.getValue() >= index ? sheet.getRow(range.getKey()) : row;
            String raw = source == null ? "" : value(source.getCell(title));
            if (text.length() > 10000 || raw.length() > 1024 || (chars += text.length() + raw.length()) > 2000000)
                throw invalid(name + " 第 " + (index + 1) + " 行超限（说明 1 万字、标题 1024 字、总计 200 万字）");
            match(name, department, index + 1, raw, text);
        }
        if (nonempty && title < 0) throw invalid(name + " 缺少表头：标题、补充说明");
        return title >= 0;
    }

    /** 先核对标题唯一性，再限定部门，避免历史重名页面误挂。 */
    private void match(String sheet, String department, int row, String title, String text) {
        total++;
        String key = PptImportSnapshotWriter.titleKey(title);
        var candidates = pages.get(key);
        String reason;
        if (key.isEmpty()) reason = "标题缺失";
        else if (candidates == null) reason = "标题不存在";
        else if (candidates.size() > 1) reason = "标题歧义";
        else {
            var page = candidates.entrySet().iterator().next();
            if (page.getValue().contains(department)) {
                matched++;
                groups.computeIfAbsent(new Key(page.getKey(), department),
                        k -> new Group(k.page(), key, department, new ArrayList<>())).lines().add(new Line(row, text));
                return;
            }
            reason = "该部门未分配此页";
        }
        if (issues.size() < 200) issues.add(new Issue(sheet, row, title, reason));
    }

    private String value(Cell cell) {
        return formatter.formatCellValue(cell).replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
