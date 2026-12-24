package com.agentscopea2a.v2.qform;

import com.agentscopea2a.v2.dimension.PersonLedgerRepository;
import com.agentscopea2a.v2.dimension.DimensionKeyConfig;
import com.agentscopea2a.v2.dimension.DimensionKeyConfigRepository;
import com.agentscopea2a.v2.iform.IformOptionsService;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 问数表单选项与默认值（问数方案 §5/§7.1，2026/12/21 八项拍板）。
 *
 * <p>业务默认值全部在后端算好（前端不重复实现）：
 * <ul>
 *   <li>统计维度：需求 8 部门固定清单（拍板①），默认人员所在部门（台账 Q1，不在清单
 *       内退化空 + 前端提示手工选择）；</li>
 *   <li>下钻范围选项按已选部门域过滤（台账 Q11/Q12，2026/12/21 新增）；</li>
 *   <li>时间窗口滚 3 年复用 iform IformOptionsService 公开出口（版本/季度/年度），
 *       按半年为新轴（拍板⑦，有半年列脚本才启用，capabilities 收敛在前端 §5.6）。</li>
 * </ul>
 */
@Service
public class QFormOptionsService {

    /** 统计维度选项（拍板①：需求 8 部门固定清单，不用杭研标准枚举 9 部门）。 */
    public static final List<String> STAT_DIM_OPTIONS = List.of(
            "杭州开发一部", "杭州开发二部", "杭州开发三部", "杭州开发四部", "杭州开发五部",
            "杭州技术部", "杭州服务支持部", "云计算实验室");

    /** 下钻维度取值（方案 §5.2，默认统计组）。 */
    public static final List<String> DRILL_DIM_OPTIONS =
            List.of("统计组", "产品线", "应用", "按人", "不下钻");

    public static final String DRILL_DEFAULT = "统计组";
    public static final String TIME_TYPE_DEFAULT = "按版本";

    private final PersonLedgerRepository personLedgerRepository;
    private final IformOptionsService iformOptionsService;

    private final DimensionKeyConfigRepository dictionary;

    public QFormOptionsService(PersonLedgerRepository personLedgerRepository,
                               IformOptionsService iformOptionsService,
                               DimensionKeyConfigRepository dictionary) {
        this.dictionary = dictionary;
        this.personLedgerRepository = personLedgerRepository;
        this.iformOptionsService = iformOptionsService;
    }

    /** 下钻范围选项（按维度；不下钻为空）。 */
    public record QFormDefaults(List<String> statDim, String drillDim, List<String> drillValues,
                                Map<String, List<String>> drillValuesByDim,
                                String timeType, String timeValue) {}

    /** 按人成对选项 (拍板⑪): 展示 label=姓名(统一认证号), 回传脚本仅 perNo。
     *  拍板⑭: 附 groups (所属统计组) 供左右级联选人 — 右栏按左栏所选组过滤。 */
    public record PersonOption(String name, String perNo, String label, List<String> groups) {}

    public record QFormOptions(List<String> statDimOptions,
                               List<String> statDimDefault,
                               List<String> drillDimOptions,
                               Map<String, List<String>> drillOptionsByDim,
                               List<PersonOption> personOptions,
                               Map<String, List<String>> timeOptionsByType,
                               QFormDefaults defaults,
                               Map<String, List<String>> dictionaryValues) {}

    // 仅发送可供表单选择的标准值。正则捕获组和待消歧标记不能直接传给脚本。
    Map<String, List<String>> dictionaryValues(Set<String> requestedKeys) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (requestedKeys.isEmpty()) return result;
        for (var key : dictionary.findAllEnabled()) {
            if (!requestedKeys.contains(key.key())) continue;
            var values = key.aliases().stream()
                    .filter(DimensionKeyConfig.AliasMapping::valid)
                    .filter(DimensionKeyConfig.AliasMapping::isSynonym)
                    .map(DimensionKeyConfig.AliasMapping::value)
                    .filter(v -> !v.contains("$") && !v.startsWith("AMBIGUOUS:"))
                    .distinct().toList();
            result.put(key.key(), values);
        }
        return result;
    }

    /**
     * 表单选项与默认值（方案 §7.1）。
     *
     * @param statDimParam 已选统计维度（逗号分隔部门清单）；空 → 用本人部门默认域。
     *                     下钻选项随该域惰性刷新。
     */
    public QFormOptions options(String userId, List<String> statDimParam) {
        return options(userId, statDimParam, Set.of());
    }

    public QFormOptions options(String userId, List<String> statDimParam, Set<String> requestedKeys) {
        List<String> statDimDefault = personDeptDefaults(userId);
        List<String> domain = statDimParam != null && !statDimParam.isEmpty()
                ? statDimParam : statDimDefault;

        Map<String, List<String>> drillOptions = new LinkedHashMap<>();
        drillOptions.put("统计组",
                personLedgerRepository.dimensionValuesByDepts("统计组", domain));
        drillOptions.put("产品线",
                personLedgerRepository.dimensionValuesByDepts("产品线", domain));
        drillOptions.put("应用",
                personLedgerRepository.dimensionValuesByDepts("应用", domain));
        drillOptions.put("按人", personLedgerRepository.peopleByDepts(domain));
        drillOptions.put("不下钻", List.of());

        // 拍板⑪ (2026/12/22): 按人下拉展示 姓名(统一认证号), 回传脚本仅统一认证号
        List<PersonOption> personOptions = personLedgerRepository.peopleWithPerNoByDepts(domain)
                .stream()
                .map(p -> new PersonOption(p.name(), p.perNo(), p.name() + "(" + p.perNo() + ")", List.copyOf(p.groups())))
                .toList();

        Map<String, List<String>> timeOptions = new LinkedHashMap<>();
        timeOptions.put("按版本", iformOptionsService.versionWindowOptions());
        timeOptions.put("按季度", iformOptionsService.quarterWindowOptions());
        timeOptions.put("按半年", iformOptionsService.halfYearWindowOptions());
        timeOptions.put("按年度", iformOptionsService.yearWindowOptions());
        timeOptions.put("按日期", List.of());

        String defaultTimeValue = timeOptions.get(TIME_TYPE_DEFAULT).isEmpty()
                ? "" : timeOptions.get(TIME_TYPE_DEFAULT).get(0);
        List<String> defaultDrillValues =
                drillOptions.get(DRILL_DEFAULT) == null ? List.of() : drillOptions.get(DRILL_DEFAULT);

        // 拍板⑫ (2026/12/22): 下钻范围默认勾选本人所在 (台账 Q1) ∩ 部门域选项; 空交集兜底全选。
        // 按人默认=本人统一认证号 (userId 即认证号)。
        PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
        List<String> ownGroups = row == null ? List.of() : row.groups();
        List<String> ownProducts = row == null ? List.of() : row.productLines();
        List<String> ownApps = row == null ? List.of() : row.apps();
        Map<String, List<String>> drillValuesByDim = new LinkedHashMap<>();
        drillValuesByDim.put("统计组", intersectOrAll(ownGroups, drillOptions.get("统计组")));
        drillValuesByDim.put("产品线", intersectOrAll(ownProducts, drillOptions.get("产品线")));
        drillValuesByDim.put("应用", intersectOrAll(ownApps, drillOptions.get("应用")));
        boolean selfInDomain = personOptions.stream().anyMatch(p -> p.perNo().equals(userId));
        drillValuesByDim.put("按人", selfInDomain
                ? List.of(userId)
                : personOptions.stream().map(PersonOption::perNo).toList());
        drillValuesByDim.put("不下钻", List.of());
        defaultDrillValues = drillValuesByDim.get(DRILL_DEFAULT);

        QFormDefaults defaults = new QFormDefaults(statDimDefault, DRILL_DEFAULT,
                defaultDrillValues, Map.copyOf(drillValuesByDim), TIME_TYPE_DEFAULT, defaultTimeValue);
        return new QFormOptions(STAT_DIM_OPTIONS, statDimDefault, DRILL_DIM_OPTIONS,
                Map.copyOf(drillOptions), List.copyOf(personOptions), Map.copyOf(timeOptions), defaults, dictionaryValues(requestedKeys));
    }

    /** 拍板⑫: 下钻范围默认 = 本人所在 ∩ 部门域选项 (保选项域原序); 空交集兜底全选。 */
    private static List<String> intersectOrAll(List<String> own, List<String> domainOptions) {
        List<String> domain = domainOptions == null ? List.of() : domainOptions;
        if (own == null || own.isEmpty()) {
            return List.copyOf(domain);
        }
        List<String> hit = domain.stream().filter(own::contains).toList();
        return hit.isEmpty() ? List.copyOf(domain) : hit;
    }

    /** 统计维度默认值：本人所在部门 ∩ 8 部门清单（按清单序；查无此人/不在清单 → 空）。 */
    private List<String> personDeptDefaults(String userId) {
        PersonLedgerRepository.PersonLedgerRow row = personLedgerRepository.byUserId(userId);
        if (row == null || row.depts() == null) {
            return List.of();
        }
        return STAT_DIM_OPTIONS.stream().filter(row.depts()::contains).toList();
    }
}
