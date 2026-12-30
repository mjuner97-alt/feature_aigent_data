package com.agentscopea2a.v2.pptanomaly;

import com.agentscopea2a.mapper.gauss.PptAnomalyMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 供确认导入和重识别共用的关键词匹配逻辑，负责生成并写入事项及经办人快照。 */
final class PptImportSnapshotWriter {
    private static final Comparator<Hit> HIT_ORDER = Comparator.comparingInt(Hit::fragment).thenComparing(Hit::keyword);
    private final PptAnomalyMapper persistence;
    private final ObjectMapper mapper;

    PptImportSnapshotWriter(PptAnomalyMapper persistence, ObjectMapper mapper) {
        this.persistence = persistence;
        this.mapper = mapper;
    }

    /** 确认导入时，为尚未发布的版本生成完整的事项和经办人快照。 */
    int save(long versionId, Map<String, List<PptAnomalyService.DirectoryPerson>> confirmedHandlers,
             Map<PptAnomalyMapper.DepartmentMapping, List<String>> keywordHandlers,
             Map<String, Set<Integer>> ignoredPagesByDepartment, boolean chapterSectionMode,
             Map<String, List<String>> sectionContacts, PptDepartmentRouting routing,
             Map<String, Map<String, List<String>>> versionBoardHandlers) {
        var slides = persistence.analysisSlides(versionId);
        validateTitles(slides, chapterSectionMode);
        var findings = recognize(slides, confirmedHandlers, keywordHandlers,
                ignoredPagesByDepartment, chapterSectionMode, sectionContacts, routing, versionBoardHandlers);
        persistence.deleteFindings(versionId);
        int sequence = 0;
        for (var finding : findings) insert(versionId, ++sequence, finding);
        persistence.markImportConfirmed(versionId);
        return sequence;
    }

    /** 按本次核对结果排除跳过页，恢复参与识别的页面重新检查标题。 */
    static void validateReviewTitles(List<PptAnomalyMapper.PageAssignment> pages,
                                     List<PptAnomalyService.ImportAssignment> assignments, boolean chapterMode) {
        var submitted = new LinkedHashMap<Integer, PptAnomalyService.ImportAssignment>();
        for (var assignment : assignments) if (assignment != null) submitted.put(assignment.page(), assignment);
        var titles = new LinkedHashMap<ReviewTitle, List<Integer>>();
        for (var page : pages) {
            var assignment = submitted.get(page.page());
            if (assignment == null ? page.skipped() : assignment.skip()) continue;
            boolean excluded = page.excluded() || "NO_SCAN".equals(page.mode())
                    || (page.skipped() && "目录".equals(page.title()));
            if (excluded && (assignment == null || "NO_SCAN".equals(assignment.recognitionMode()))) continue;
            String title = page.title();
            if (assignment != null && assignment.recognitionMode() != null) {
                title = assignment.pageTitle() == null ? assignment.title() : assignment.pageTitle();
            }
            if (!excluded && !titleKey(page.title()).isEmpty() && titleKey(title).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请填写第 " + page.page() + " 页的标题");
            }
            addTitle(titles, chapterMode, page.chapterNumber(), title, page.page());
        }
        rejectDuplicates(titles, chapterMode);
    }

    /** 复核最终保存的页面，避免重新解析后产生新的重复标题。 */
    static void validateTitles(List<PptAnomalyMapper.AnalysisSlide> slides, boolean chapterMode) {
        var pages = new LinkedHashMap<ReviewTitle, List<Integer>>();
        for (var slide : slides) addTitle(pages, chapterMode, slide.chapterNumber(), slide.title(), slide.pageNo());
        rejectDuplicates(pages, chapterMode);
    }

    static String titleKey(String title) {
        return title == null ? "" : title.replace('（', '(').replace('）', ')')
                .replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
    }

    /** 章节模式按原件一级章节号分组，未识别章节的页面共享一组。 */
    private record ReviewTitle(Integer chapter, String title) {
        /** 在冲突提示中显示章节范围，方便定位同名页。 */
        private String label(boolean chapterMode) {
            if (!chapterMode) return "";
            return chapter == null ? "未识别章节 · " : "第 " + chapter + " 章 · ";
        }
    }

    /** 预检和最终保存共用同一查重口径，非章节模式按完整页标题在整份材料中查重。 */
    private static void addTitle(Map<ReviewTitle, List<Integer>> pages, boolean chapterMode,
                                 Integer chapter, String title, int page) {
        String key = titleKey(title);
        if (key.isEmpty()) return;
        if (chapterMode) {
            String text = PptMaterialIgnoreRule.REVIEW_PREFIX.matcher(key).replaceFirst("");
            // 纯编号页保留原值，避免全部变为空标题。
            if (!text.isEmpty()) key = text;
        }
        var group = new ReviewTitle(chapterMode ? chapter : null, key);
        pages.computeIfAbsent(group, ignored -> new java.util.ArrayList<>()).add(page);
    }

    private static void rejectDuplicates(Map<ReviewTitle, List<Integer>> pages, boolean chapterMode) {
        var conflicts = pages.entrySet().stream().filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey().label(chapterMode) + "“" + e.getKey().title() + "”页码 " + e.getValue()).toList();
        if (!conflicts.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "页面标题重复，请修改标题后再导入：" + String.join("；", conflicts));
    }

    /** 按已提取的页面内容匹配部门关键词，每页每个责任部门生成一个候选事项。 */
    List<RecognizedFinding> recognize(List<PptAnomalyMapper.AnalysisSlide> slides,
             Map<String, List<PptAnomalyService.DirectoryPerson>> confirmedHandlers,
             Map<PptAnomalyMapper.DepartmentMapping, List<String>> keywordHandlers,
             Map<String, Set<Integer>> ignoredPagesByDepartment, boolean chapterSectionMode,
             Map<String, List<String>> sectionContacts) {
        return recognize(slides, confirmedHandlers, keywordHandlers, ignoredPagesByDepartment, chapterSectionMode,
                sectionContacts, PptDepartmentRouting.EMPTY);
    }

    /** 部门规则仅在该部门有关键词命中时生效。 */
    List<RecognizedFinding> recognize(List<PptAnomalyMapper.AnalysisSlide> slides,
             Map<String, List<PptAnomalyService.DirectoryPerson>> confirmedHandlers,
             Map<PptAnomalyMapper.DepartmentMapping, List<String>> keywordHandlers,
             Map<String, Set<Integer>> ignoredPagesByDepartment, boolean chapterSectionMode,
             Map<String, List<String>> sectionContacts, PptDepartmentRouting routing) {
        return recognize(slides, confirmedHandlers, keywordHandlers, ignoredPagesByDepartment, chapterSectionMode,
                sectionContacts, routing, Map.of());
    }

    List<RecognizedFinding> recognize(List<PptAnomalyMapper.AnalysisSlide> slides,
             Map<String, List<PptAnomalyService.DirectoryPerson>> confirmedHandlers,
             Map<PptAnomalyMapper.DepartmentMapping, List<String>> keywordHandlers,
             Map<String, Set<Integer>> ignoredPagesByDepartment, boolean chapterSectionMode,
             Map<String, List<String>> sectionContacts, PptDepartmentRouting routing,
             Map<String, Map<String, List<String>>> versionBoardHandlers) {
        var departmentMappings = keywordHandlers.keySet().stream()
                .filter(mapping -> mapping.keyword() != null && !mapping.keyword().isBlank())
                .sorted(Comparator.comparingInt((PptAnomalyMapper.DepartmentMapping mapping) -> mapping.keyword().length())
                        .reversed().thenComparing(PptAnomalyMapper.DepartmentMapping::keyword)
                        .thenComparing(PptAnomalyMapper.DepartmentMapping::department))
                .toList();
        var findings = new java.util.ArrayList<RecognizedFinding>();
        for (var slide : slides) {
            String title = slide.title() == null ? "" : slide.title();
            var titleHandlers = confirmedHandlers.getOrDefault(title,
                    confirmedHandlers.getOrDefault(PptAnomalyService.unnumberedTitle(title), List.of()));
            Map<String, Match> matchesByDepartment = new LinkedHashMap<>();
            // 标题用于定位经办配置；部门关键词扫描整页，不能因存在标题而跳过正文和表格。
            var matchTexts = matchTexts(slide.title(), slide.texts());
            for (int index = 0; index < matchTexts.size(); index++) {
                String text = matchTexts.get(index);
                for (var mapping : departmentMappings) {
                    if (text.contains(mapping.keyword())
                            && !ignoredPagesByDepartment.getOrDefault(mapping.department(), Set.of()).contains(slide.pageNo())) {
                        var match = matchesByDepartment.computeIfAbsent(mapping.department(),
                                ignored -> new Match(text, new LinkedHashSet<>(), new java.util.ArrayList<>()));
                        match.keywords().add(mapping.keyword());
                        match.hits().add(new Hit(index, text, mapping.keyword()));
                    }
                }
            }
            for (var entry : matchesByDepartment.entrySet()) {
                String department = entry.getKey();
                var policy = routing.policy(department);
                String section = policy == null ? (chapterSectionMode || slide.section() != null ? slide.section() : slide.title())
                        : chapterSectionMode && slide.section() != null && "CHAPTER".equals(policy.sectionMode())
                            ? slide.section() : routing.section(policy, slide);
                Match match = entry.getValue();
                var handlers = match.keywords().stream()
                        .map(keyword -> new PptAnomalyMapper.DepartmentMapping(keyword, department))
                        .flatMap(mapping -> keywordHandlers.getOrDefault(mapping, List.of()).stream())
                        .distinct().toList();
                if (handlers.isEmpty()) {
                    String source = policy == null ? (chapterSectionMode ? "BOARD" : "TITLE") : policy.handlerSource();
                    handlers = switch (source) {
                        case "PRESET" -> policy.presetHandlers();
                        case "BOARD" -> section == null ? List.of()
                                : boardHandlers(department, section, policy, sectionContacts, versionBoardHandlers);
                        default -> titleHandlers.stream().filter(handler -> handler.depts().contains(department))
                                .map(PptAnomalyService.DirectoryPerson::userId).distinct().toList();
                    };
                }
                // 用全部命中片段和关键词计算指纹，固定排序以排除配置顺序的影响。
                var hits = match.hits().stream().sorted(HIT_ORDER).toList();
                var evidence = hits.stream().map(Hit::text).distinct().toList();
                findings.add(new RecognizedFinding(slide.id(), slide.pageNo(), title, section, department,
                        match.text(), List.copyOf(match.keywords()), handlers.stream().sorted().toList(),
                        hitFingerprint(hits), evidence));
            }
        }
        return findings;
    }

    private List<String> boardHandlers(String department, String section, PptDepartmentRouting.Policy policy,
            Map<String, List<String>> sectionContacts, Map<String, Map<String, List<String>>> versionBoardHandlers) {
        var added = versionBoardHandlers.getOrDefault(section, Map.of()).getOrDefault(department, List.of());
        if (policy == null) return added.isEmpty() ? sectionContacts.getOrDefault(section, List.of()) : added;
        var configured = policy.boardHandlers().getOrDefault(section, List.of());
        if (added.isEmpty()) return configured;
        var combined = new LinkedHashSet<>(configured);
        combined.addAll(added);
        return List.copyOf(combined);
    }

    /** 只有每个命中事项都可按部门配置自动确定归属时，才允许跳过页面级板块确认。 */
    Set<Integer> automaticallyRoutedPages(List<PptAnomalyMapper.AnalysisSlide> slides,
            Map<PptAnomalyMapper.DepartmentMapping, List<String>> keywords, Map<String, Set<Integer>> ignored,
            PptDepartmentRouting routing) {
        if (!routing.isEnabled()) return Set.of();
        var matches = recognize(slides, Map.of(), keywords, ignored, false, Map.of(), routing);
        var ready = new java.util.HashSet<Integer>();
        var unresolved = new java.util.HashSet<Integer>();
        // 全部参与识别的部门均采用部门规则时，未命中任何部门的页面也无需人工添加板块。
        if (routing.defaultPolicy() != null || (!keywords.isEmpty()
                && keywords.keySet().stream().allMatch(key -> routing.policy(key.department()) != null))) {
            slides.forEach(slide -> ready.add(slide.pageNo()));
        }
        for (var finding : matches) {
            var policy = routing.policy(finding.department());
            if (policy != null && (finding.section() != null || "NONE".equals(policy.sectionMode()))) {
                ready.add(finding.pageNo());
            } else {
                unresolved.add(finding.pageNo());
            }
        }
        ready.removeAll(unresolved);
        return ready;
    }

    /** 老记录只存了展示词。按候选词重算旧页命中指纹，排除“一个词含顿号”和“多个词”的歧义。 */
    boolean matchesLegacyKeywords(String title, String texts, Set<String> keywords, String previousFingerprint) {
        if (texts == null || previousFingerprint == null || !previousFingerprint.startsWith("scan:")) return false;
        var fragments = matchTexts(title, texts);
        var hits = new java.util.ArrayList<Hit>();
        for (int index = 0; index < fragments.size(); index++) {
            String fragment = fragments.get(index);
            for (String keyword : keywords) {
                if (fragment.contains(keyword)) hits.add(new Hit(index, fragment, keyword));
            }
        }
        hits.sort(HIT_ORDER);
        return keywords.equals(hits.stream().map(Hit::keyword).collect(java.util.stream.Collectors.toSet()))
                && previousFingerprint.equals(hitFingerprint(hits));
    }

    /** 检查候选文本是否满足当前关键字识别规则。 */
    private List<String> matchTexts(String title, String texts) {
        var fragments = new java.util.ArrayList<String>();
        if (title != null && !title.isBlank()) fragments.add(title);
        fragments.addAll(read(texts));
        return fragments;
    }

    /** 生成命中事项在导入快照中用于比较的特征值。 */
    private String hitFingerprint(List<Hit> hits) {
        return "scan:" + fingerprint(write(hits));
    }

    /** 保存一条新事项及其经办人，未匹配到经办人时保留为待分派。 */
    void insert(long versionId, int sequence, RecognizedFinding finding) {
        persistence.createDepartmentFinding(versionId, finding.slideId(), sequence, finding.title(), finding.section(),
                finding.evidenceText(), finding.keywordLabel(), write(finding.sortedKeywords()),
                write(List.of(finding.department())), finding.department(),
                finding.handlers().isEmpty() ? "UNASSIGNED" : "PENDING_FEEDBACK", finding.fingerprint());
        for (String handler : finding.handlers()) persistence.addFindingHandler(versionId, sequence, handler);
    }

    /** 某页某责任部门的识别结果，首段原文用于比对只保存首段的旧事项。 */
    record RecognizedFinding(long slideId, int pageNo, String title, String section, String department, String text,
                             List<String> keywords, List<String> handlers, String fingerprint, List<String> evidence) {
        String keywordLabel() { return String.join("、", keywords); }
        List<String> sortedKeywords() { return keywords.stream().sorted().toList(); }
        String evidenceText() { return String.join("\n", evidence); }
    }

    private record Match(String text, LinkedHashSet<String> keywords, List<Hit> hits) {}

    private record Hit(int fragment, String text, String keyword) {}

    /** 读取已提取的页面文本，解析失败时中止，避免误把识别失败当成未命中。 */
    private List<String> read(String json) {
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("无法读取已提取的页面文本", e);
        }
    }
    /** 将责任部门或有序命中片段序列化为 JSON。 */
    private String write(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    /** 计算事项内容的 SHA-256 指纹。 */
    static String fingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
