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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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
 *   <li>版本/季度选项：VersionPlanKnowledgeHook.currentVersions()（在建，投产序）
 *       + VersionCalendarRepository.lastVersions(24)（近 2 年月序版本，拍板③中文原样值域）；</li>
 *   <li>环比/同比默认值：环比 = 选中值前移一档（上一版本/上一季度/上一年度），
 *       同比 = 去年同期（年-1 同月/同季/上一年度），对比指定版本默认空必选。</li>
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
    public static final String COMPARE_ASSIGN = "对比指定版本";

    /** 标准月版名（同 VersionCalendarRepository.MONTH_VERSION_ANCHOR 口径）。 */
    private static final Pattern MONTH_VERSION = Pattern.compile("(\\d{4})年(\\d{1,2})月份版本");
    private static final Pattern QUARTER_VALUE = Pattern.compile("(\\d{4})年(\\d)季度");
    private static final Pattern YEAR_VALUE = Pattern.compile("(\\d{4})年");

    /** 对比指定版本候选窗口：从最新在建版本按月序往前推 24 个月（≈2 年）。 */
    private static final int COMPARE_VERSION_WINDOW_MONTHS = 24;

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
                               List<String> compareVersionOptions,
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
                List.copyOf(compareVersionOptions()),
                defaults);
    }

    /**
     * 对比方式默认值（方案 §5.5）：按选中统计范围的具体值前移。
     * 环比 = 上一版本/上一季度/上一年度；同比 = 去年同期；不对比/对比指定版本 = 空。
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

    /** 版本选项：在建版本 ∪ 近 2 年月序版本，按月降序（最新在前）。 */
    private List<String> versionOptions() {
        LinkedHashSet<String> union = new LinkedHashSet<>();
        List<String> inBuild = currentVersions();
        union.addAll(inBuild);
        String anchor = inBuild.isEmpty() ? null : inBuild.get(inBuild.size() - 1);
        if (anchor == null) {
            // 在建查询不可用时退化：日历快照按投产日取近 24 个
            union.addAll(versionCalendarRepository.lastVersions(COMPARE_VERSION_WINDOW_MONTHS, null));
        } else {
            union.addAll(versionCalendarRepository.lastVersions(COMPARE_VERSION_WINDOW_MONTHS, anchor));
        }
        return sortByMonthDesc(new ArrayList<>(union));
    }

    /** 季度选项：在建版本推算季度 ∪ 最新季度往前推 8 个季度，降序。 */
    private List<String> quarterOptions() {
        LinkedHashSet<String> union = new LinkedHashSet<>();
        union.addAll(VersionPlanKnowledgeHook.deriveQuarters(currentVersions()));
        String latest = latestQuarter();
        if (latest != null) {
            union.addAll(shiftQuarterSequence(latest, 8));
        }
        return sortByQuarterDesc(new ArrayList<>(union));
    }

    private List<String> yearOptions() {
        int year = LocalDate.now().getYear();
        return List.of(year + "年", (year - 1) + "年", (year - 2) + "年");
    }

    private List<String> compareVersionOptions() {
        List<String> inBuild = currentVersions();
        String anchor = inBuild.isEmpty() ? null : inBuild.get(inBuild.size() - 1);
        List<String> window = anchor == null
                ? versionCalendarRepository.lastVersions(COMPARE_VERSION_WINDOW_MONTHS, null)
                : versionCalendarRepository.lastVersions(COMPARE_VERSION_WINDOW_MONTHS, anchor);
        return sortByMonthDesc(new ArrayList<>(new LinkedHashSet<>(window)));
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

    /** 最新季度往前推 count 个季度（含最新，降序生成）。 */
    private List<String> shiftQuarterSequence(String latest, int count) {
        List<String> out = new ArrayList<>();
        String current = latest;
        for (int i = 0; i < count; i++) {
            List<String> shifted = shiftQuarter(current, -1);
            if (shifted.isEmpty()) {
                break;
            }
            current = shifted.get(0);
            out.add(current);
        }
        return out;
    }

    private static List<String> sortByMonthDesc(List<String> values) {
        return values.stream()
                .sorted(Comparator.comparing(
                                (String v) -> monthKey(v) == null ? java.time.YearMonth.of(0, 1) : monthKey(v))
                        .reversed())
                .toList();
    }

    private static java.time.YearMonth monthKey(String value) {
        Matcher m = MONTH_VERSION.matcher(value == null ? "" : value.trim());
        if (!m.matches()) {
            return null;
        }
        return java.time.YearMonth.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }

    private static List<String> sortByQuarterDesc(List<String> values) {
        return values.stream()
                .sorted(Comparator.comparing(
                                (String v) -> {
                                    Integer key = quarterKey(v);
                                    return key == null ? Integer.MIN_VALUE : key;
                                })
                        .reversed())
                .toList();
    }

    private static Integer quarterKey(String value) {
        Matcher m = QUARTER_VALUE.matcher(value == null ? "" : value.trim());
        if (!m.matches()) {
            return null;
        }
        return Integer.parseInt(m.group(1)) * 10 + Integer.parseInt(m.group(2));
    }
}
