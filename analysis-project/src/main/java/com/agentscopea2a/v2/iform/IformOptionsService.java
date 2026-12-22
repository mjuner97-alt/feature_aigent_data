package com.agentscopea2a.v2.iform;

import com.agentscopea2a.v2.dimension.PersonLedgerRepository;
import com.agentscopea2a.v2.dimension.VersionPlanAnchorResolver;
import com.agentscopea2a.v2.dimension.VersionCalendarRepository;
import com.agentscopea2a.v2.hooks.VersionPlanKnowledgeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * iform 表单默认值与选项来源（iform 弹窗表单方案 §5/§6.1，2026/12/15 七项拍板）。
 *
 * <p>业务默认值全部在后端算好（前端不重复实现）：
 * <ul>
 *   <li>统计对象默认值/选项：PersonLedgerRepository Q1（按统一认证号）+ Q5-Q7 真值字典
 *       （统计组/产品线/应用）；拍板②——研发部 → 统计对象默认全选杭研标准部门枚举
 *       （VersionPlanAnchorResolver.standardDeptNames，不查台账：台账 DISTINCT 部门
 *       与标准枚举不匹配，2026/12/15 改口径），提交传完整部门清单；</li>
 *   <li>版本/季度选项（2026/12/16 拍板修订）：自然年对齐三年窗口——起点锚定
 *       (最新在建年份-2) 年的 1 月份版本 / 1 季度，终点 = 最新在建版本 / 所在季度，
 *       按时间降序；年度 = 最新在建年份往前共 3 年（在建不可用退化当前年）；</li>
 *   <li>环比/同比默认值：环比 = 选中值前移一档（上一版本/上一季度/上一年度），
 *       同比 = 去年同期（年-1 同月/同季/上一年度）；对比范围（原「对比指定版本」，
 *       2026/12/16 拍板改名）默认空必选，二级选项复用统计范围同款三年窗口。</li>
 * </ul>
 *
 * <p>降级契约：台账/日历不可用 → 相应默认值/选项为空，不阻断表单（用户手工选择）。
 */
@Service
public class IformOptionsService {

    private static final Logger log = LoggerFactory.getLogger(IformOptionsService.class);

    public static final String LEVEL_HQ = "研发部";
    public static final String LEVEL_DEPT = "部门";
    public static final String LEVEL_GROUP = "小组";
    public static final String LEVEL_PRODUCT_LINE = "产品线";
    public static final String LEVEL_APP = "应用";
    public static final String LEVEL_PROJECT = "项目";

    public static final String RANGE_VERSION = "按版本";
    public static final String RANGE_QUARTER = "按季度";
    public static final String RANGE_YEAR = "按年度";

    public static final String COMPARE_PREV = "环比";
    public static final String COMPARE_YOY = "同比";
    public static final String COMPARE_NONE = "不对比";
    public static final String COMPARE_ASSIGN = "对比范围";

    /** 标准月版名（同 VersionCalendarRepository.MONTH_VERSION_ANCHOR 口径）。 */
    private static final Pattern MONTH_VERSION = Pattern.compile("(\\d{4})年(\\d{1,2})月份版本");
    private static final Pattern QUARTER_VALUE = Pattern.compile("(\\d{4})年(\\d)季度");
    private static final Pattern YEAR_VALUE = Pattern.compile("(\\d{4})年");

    private final PersonLedgerRepository personLedgerRepository;
    private final VersionCalendarRepository versionCalendarRepository;
    private final ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider;

    public IformOptionsService(PersonLedgerRepository personLedgerRepository,
                               VersionCalendarRepository versionCalendarRepository,
                               ObjectProvider<VersionPlanKnowledgeHook> versionPlanHookProvider) {
        this.personLedgerRepository = personLedgerRepository;
        this.versionCalendarRepository = versionCalendarRepository;
        this.versionPlanHookProvider = versionPlanHookProvider;
    }

    // ==================== 默认值与选项结构 ====================

    /** 打开表单时的默认值（方案 §6.1）。compareVersionByRule: 类型 → 统计范围 → 默认值清单。 */
    public record IformDefaults(String statLevel, List<String> statTarget, String statRange,
                                Map<String, String> analyzeRangeByRange, String compareType,
                                Map<String, Map<String, List<String>>> compareVersionByRule) {
    }

    public record IformOptions(Map<String, List<String>> statTargetByLevel,
                               Map<String, List<String>> analyzeRangeOptionsByRange,
                               IformDefaults defaults) {
    }

    public IformOptions options(String userId) {
        Map<String, List<String>> statTargetByLevel = statTargetOptions();
        Map<String, List<String>> analyzeRangeOptions = analyzeRangeOptions();

        String defaultLevel = LEVEL_DEPT;
        List<String> defaultTarget = personTargetDefaults(userId, defaultLevel);
        String latestVersion = latestVersion();
        String latestQuarter = latestQuarter();
        String currentYear = LocalDate.now().getYear() + "年";
        Map<String, String> analyzeDefaults = Map.of(
                RANGE_VERSION, latestVersion == null ? "" : latestVersion,
                RANGE_QUARTER, latestQuarter == null ? "" : latestQuarter,
                RANGE_YEAR, currentYear);

        Map<String, Map<String, List<String>>> compareByRule = new LinkedHashMap<>();
        compareByRule.put(COMPARE_PREV, Map.of(
                RANGE_VERSION, List.copyOf(compareDefault(COMPARE_PREV, RANGE_VERSION,
                        latestVersion == null ? "" : latestVersion)),
                RANGE_QUARTER, List.copyOf(compareDefault(COMPARE_PREV, RANGE_QUARTER,
                        latestQuarter == null ? "" : latestQuarter)),
                RANGE_YEAR, List.copyOf(compareDefault(COMPARE_PREV, RANGE_YEAR, currentYear))));
        compareByRule.put(COMPARE_YOY, Map.of(
                RANGE_VERSION, List.copyOf(compareDefault(COMPARE_YOY, RANGE_VERSION,
                        latestVersion == null ? "" : latestVersion)),
                RANGE_QUARTER, List.copyOf(compareDefault(COMPARE_YOY, RANGE_QUARTER,
                        latestQuarter == null ? "" : latestQuarter)),
                RANGE_YEAR, List.copyOf(compareDefault(COMPARE_YOY, RANGE_YEAR, currentYear))));
        compareByRule.put(COMPARE_NONE, Map.of(RANGE_VERSION, List.of(), RANGE_QUARTER, List.of(),
                RANGE_YEAR, List.of()));
        compareByRule.put(COMPARE_ASSIGN, Map.of(RANGE_VERSION, List.of(), RANGE_QUARTER, List.of(),
                RANGE_YEAR, List.of()));

        IformDefaults defaults = new IformDefaults(defaultLevel,
                List.copyOf(defaultTarget), RANGE_VERSION,
                Map.copyOf(analyzeDefaults), COMPARE_PREV, Map.copyOf(compareByRule));
        return new IformOptions(Map.copyOf(statTargetByLevel),
                Map.copyOf(analyzeRangeOptions),
                defaults);
    }

    /**
     * 对比方式默认值（方案 §5.5）：按选中统计范围的具体值前移。
     * 环比 = 上一版本/上一季度/上一年度；同比 = 去年同期；不对比/对比范围 = 空。
     */
    public List<String> compareDefault(String compareType, String statRange, String analyzeValue) {
        if (analyzeValue == null || analyzeValue.isBlank()) {
            return List.of();
        }
        String value = analyzeValue.trim();
        switch (compareType == null ? "" : compareType) {
            case COMPARE_PREV -> {
                return switch (statRange) {
                    case RANGE_VERSION -> previousVersion(value);
                    case RANGE_QUARTER -> shiftQuarter(value, -1);
                    case RANGE_YEAR -> shiftYear(value, -1);
                    default -> List.of();
                };
            }
            case COMPARE_YOY -> {
                return switch (statRange) {
                    case RANGE_VERSION -> sameMonthPreviousYear(value);
                    case RANGE_QUARTER -> sameQuarterPreviousYear(value);
                    case RANGE_YEAR -> shiftYear(value, -1);
                    default -> List.of();
                };
            }
            default -> {
                return List.of();
            }
        }
    }

    // ==================== 统计对象选项与默认值 ====================

    private Map<String, List<String>> statTargetOptions() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        // 部门轴字典（研发部/部门层级）：杭研标准部门枚举，不查台账
        // （台账 DISTINCT 部门与标准枚举不匹配，2026/12/15 拍板）。
        List<String> depts = VersionPlanAnchorResolver.standardDeptNames();
        out.put(LEVEL_HQ, depts);
        out.put(LEVEL_DEPT, depts);
        out.put(LEVEL_GROUP, sorted(personLedgerRepository.dimensionTruthDictionary("统计组")));
        out.put(LEVEL_PRODUCT_LINE, sorted(personLedgerRepository.dimensionTruthDictionary("产品线")));
        out.put(LEVEL_APP, sorted(personLedgerRepository.dimensionTruthDictionary("应用")));
        out.put(LEVEL_PROJECT, List.of());
        return out;
    }

    /** 统计对象默认值（按层级）：研发部 → 标准部门字典全清单（拍板②，2026/12/15 改枚举口径）；其余 → 台账 Q1 本人归属。 */
    public List<String> personTargetDefaults(String userId, String statLevel) {
        return switch (statLevel == null ? "" : statLevel) {
            case LEVEL_HQ -> VersionPlanAnchorResolver.standardDeptNames();
            case LEVEL_DEPT -> {
                PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
                yield row == null ? List.of() : sorted(row.depts());
            }
            case LEVEL_GROUP -> {
                PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
                yield row == null ? List.of() : sorted(row.groups());
            }
            case LEVEL_PRODUCT_LINE -> {
                PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
                yield row == null ? List.of() : sorted(row.productLines());
            }
            case LEVEL_APP -> {
                PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
                yield row == null ? List.of() : sorted(row.apps());
            }
            case LEVEL_PROJECT -> List.of();
            default -> List.of();
        };
    }

    private static List<String> sorted(Set<String> values) {
        return values == null ? List.of() : values.stream().sorted().toList();
    }

    private static List<String> sorted(List<String> values) {
        return values == null ? List.of() : values.stream().sorted().toList();
    }

    // ==================== 时间选项 ====================

    private Map<String, List<String>> analyzeRangeOptions() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        out.put(RANGE_VERSION, versionOptions());
        out.put(RANGE_QUARTER, quarterOptions());
        out.put(RANGE_YEAR, yearOptions());
        return out;
    }

    /**
     * 版本选项（2026/12/16 拍板）：自然年对齐三年窗口——(最新在建年份-2)年1月份版本
     * → 最新在建版本，按月降序（最新在前）。在建不可用退化日历近 36 个月 ∩ (当前年-2)年1月起。
     */
    private List<String> versionOptions() {
        List<String> inBuild = currentVersions();
        YearMonth latest = latestInBuildMonth();
        if (latest == null) {
            YearMonth floor = YearMonth.of(LocalDate.now().getYear() - 2, 1);
            return versionCalendarRepository.lastVersions(36, null).stream()
                    .map(IformOptionsService::monthKey)
                    .filter(Objects::nonNull)
                    .filter(m -> !m.isBefore(floor))
                    .sorted(Comparator.reverseOrder())
                    .map(m -> m.getYear() + "年" + m.getMonthValue() + "月份版本")
                    .toList();
        }
        List<String> out = new ArrayList<>();
        YearMonth floor = YearMonth.of(latest.getYear() - 2, 1);
        for (YearMonth m = latest; !m.isBefore(floor); m = m.minusMonths(1)) {
            out.add(m.getYear() + "年" + m.getMonthValue() + "月份版本");
        }
        // 在建清单兜底并入（非标准名无法进窗口序列；窗口内标准名已在序列中不重复）
        for (String v : inBuild) {
            YearMonth m = monthKey(v);
            if ((m == null || !m.isBefore(floor)) && !out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** 最新在建版本的年月（无在建或名字不可解析 → null）。 */
    private YearMonth latestInBuildMonth() {
        YearMonth latest = null;
        for (String v : currentVersions()) {
            YearMonth m = monthKey(v);
            if (m != null && (latest == null || m.isAfter(latest))) {
                latest = m;
            }
        }
        return latest;
    }

    /**
     * 季度选项（2026/12/16 拍板）：自然年对齐三年窗口——(最新在建季度年份-2)年1季度
     * → 最新在建季度，降序。在建不可用退化 (当前年-2)年1季度 → 当前季度。
     */
    private List<String> quarterOptions() {
        List<String> inBuildQuarters = VersionPlanKnowledgeHook.deriveQuarters(currentVersions());
        Integer maxKey = inBuildQuarters.stream()
                .map(IformOptionsService::quarterKey)
                .filter(Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(null);
        int endY;
        int endQ;
        if (maxKey != null) {
            endY = maxKey / 10;
            endQ = maxKey % 10;
        } else {
            LocalDate now = LocalDate.now();
            endY = now.getYear();
            endQ = (now.getMonthValue() - 1) / 3 + 1;
        }
        List<String> out = new ArrayList<>();
        for (int y = endY; y >= endY - 2; y--) {
            int qStart = (y == endY) ? endQ : 4;
            for (int q = qStart; q >= 1; q--) {
                out.add(y + "年" + q + "季度");
            }
        }
        // 在建推导季度兜底并入（异常形态/窗口外）
        for (String v : inBuildQuarters) {
            if (!out.contains(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** 年度选项：最新在建版本年份往前共 3 年（在建不可用退化当前年）。 */
    private List<String> yearOptions() {
        YearMonth latest = latestInBuildMonth();
        int year = latest != null ? latest.getYear() : LocalDate.now().getYear();
        return List.of(year + "年", (year - 1) + "年", (year - 2) + "年");
    }

    // ==================== 窗口公开出口（qform 问数弹窗复用，2026/12/21 qform 方案 §5.5） ====================

    /** 版本三年窗口（qform「按版本」时间范围选项），同 §5.4 口径。 */
    public List<String> versionWindowOptions() {
        return versionOptions();
    }

    /** 季度三年窗口（qform「按季度」时间范围选项），同 §5.4 口径。 */
    public List<String> quarterWindowOptions() {
        return quarterOptions();
    }

    /** 年度三年窗口（qform「按年度」时间范围选项），同 §5.4 口径。 */
    public List<String> yearWindowOptions() {
        return yearOptions();
    }

    /**
     * 半年窗口（qform 新增轴「按半年」，2026/12/21 拍板⑦）：自然年对齐三年窗口——
     * (最新在建年份-2)年上半年 → 最新在建半年，降序；在建不可用退化当前年锚点。
     * 值域原样中文：「2026年上半年」「2026年下半年」。
     */
    public List<String> halfYearWindowOptions() {
        YearMonth latest = latestInBuildMonth();
        int endY;
        int endH;
        if (latest != null) {
            endY = latest.getYear();
            endH = latest.getMonthValue() <= 6 ? 1 : 2;
        } else {
            LocalDate now = LocalDate.now();
            endY = now.getYear();
            endH = now.getMonthValue() <= 6 ? 1 : 2;
        }
        List<String> out = new ArrayList<>();
        for (int y = endY; y >= endY - 2; y--) {
            int hStart = (y == endY) ? endH : 2;
            for (int h = hStart; h >= 1; h--) {
                out.add(y + "年" + (h == 1 ? "上" : "下") + "半年");
            }
        }
        return out;
    }

    private List<String> currentVersions() {
        VersionPlanKnowledgeHook hook = versionPlanHookProvider.getIfAvailable();
        return hook == null ? List.of() : hook.currentVersions();
    }

    private String latestVersion() {
        List<String> versions = currentVersions();
        return versions.isEmpty() ? null : versions.get(versions.size() - 1);
    }

    private String latestQuarter() {
        List<String> quarters = VersionPlanKnowledgeHook.deriveQuarters(currentVersions());
        return quarters.isEmpty() ? null : quarters.get(quarters.size() - 1);
    }

    // ==================== 值前移工具（拍板③：值域原样中文） ====================

    /** 环比版本：选中月版名前移 1 个月（跨年进位）；非标准名退化日历按月序回推。 */
    private List<String> previousVersion(String value) {
        Matcher m = MONTH_VERSION.matcher(value);
        if (m.matches()) {
            int y = Integer.parseInt(m.group(1));
            int mo = Integer.parseInt(m.group(2));
            LocalDate prev = LocalDate.of(y, mo, 1).minusMonths(1);
            return List.of(prev.getYear() + "年" + prev.getMonthValue() + "月份版本");
        }
        List<String> two = versionCalendarRepository.lastVersions(2, value);
        return two.size() == 2 ? List.of(two.get(0)) : List.of();
    }

    /** 同比版本：年-1 同月；非标准名退化空（不做方向假设）。 */
    private List<String> sameMonthPreviousYear(String value) {
        Matcher m = MONTH_VERSION.matcher(value);
        if (!m.matches()) {
            return List.of();
        }
        int y = Integer.parseInt(m.group(1));
        int mo = Integer.parseInt(m.group(2));
        return List.of((y - 1) + "年" + mo + "月份版本");
    }

    /** 季度前移 shift（-1 = 上一季度，Q1 → 去年 Q4）。 */
    private List<String> shiftQuarter(String value, int shift) {
        Matcher m = QUARTER_VALUE.matcher(value);
        if (!m.matches()) {
            return List.of();
        }
        int y = Integer.parseInt(m.group(1));
        int q = Integer.parseInt(m.group(2)) + shift;
        while (q < 1) {
            q += 4;
            y -= 1;
        }
        while (q > 4) {
            q -= 4;
            y += 1;
        }
        return List.of(y + "年" + q + "季度");
    }

    /** 同比季度：年-1 同季。 */
    private List<String> sameQuarterPreviousYear(String value) {
        Matcher m = QUARTER_VALUE.matcher(value);
        if (!m.matches()) {
            return List.of();
        }
        return List.of((Integer.parseInt(m.group(1)) - 1) + "年" + m.group(2) + "季度");
    }

    /** 年度前移 shift。 */
    private List<String> shiftYear(String value, int shift) {
        Matcher m = YEAR_VALUE.matcher(value);
        if (!m.matches()) {
            return List.of();
        }
        return List.of((Integer.parseInt(m.group(1)) + shift) + "年");
    }

    private static YearMonth monthKey(String value) {
        Matcher m = MONTH_VERSION.matcher(value == null ? "" : value.trim());
        if (!m.matches()) {
            return null;
        }
        return YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    private static Integer quarterKey(String value) {
        Matcher m = QUARTER_VALUE.matcher(value == null ? "" : value.trim());
        if (!m.matches()) {
            return null;
        }
        return Integer.parseInt(m.group(1)) * 10 + Integer.parseInt(m.group(2));
    }
}
