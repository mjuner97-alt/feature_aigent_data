/** Python 脚本问数弹窗表单 (qform) 相关类型 (对应后端 com.agentscopea2a.v2.qform, 问数方案 §4/§5) */

/** 问数模块下的单个指标脚本 (后端 QFormMetricScript) */
export interface QFormMetricScript {
  scriptId: string;
  label?: string;
  /** 通用槽位→该脚本参数名映射; key ∈ statDim/drillDim/drillValues/timeType/timeValue;
   *  值为空 = 该脚本不消费此槽位 (不传参) */
  /** 拍板⑬: drillValues 可为按维度映射对象 {统计组: stat_group, ...}, 其余槽位为参数名 */
  slotMapping?: Record<string, string | Record<string, string>>;
  /** 能力开关 (拍板②/⑦): drillToPerson 下钻到人 / byDate 按日期 / byHalfYear 按半年 */
  capabilities?: Record<string, boolean>;
  /** 该脚本私有特色化参数名清单 */
  featureParams?: string[];
}

/** 模块级特色化参数 (后端 QFormFeatureParam, 拍板⑥) */
export interface QFormFeatureParam {
  param: string;
  label?: string;
  /** 单选下拉/多选下拉/文本/日期 */
  control?: string;
  /** 适用的指标脚本 scriptId 清单 (空=全部) */
  appliesTo?: string[];
  options?: string[];
}

/** 问数模块配置行 (后端 qform_module_config) */
export interface QFormModuleConfig {
  id: number;
  moduleKey: string;
  title: string;
  /** 指标脚本清单 JSON 字符串 (QFormMetricScript[]) */
  metricScripts: string;
  /** 特色化参数 JSON 字符串 (QFormFeatureParam[]) */
  featureParams: string;
  enabled: number;
  createdBy: string;
  createdAt?: string;
  updatedAt?: string;
}

export interface QFormModuleConfigInput {
  moduleKey: string;
  title: string;
  metricScripts: string;
  featureParams: string;
  enabled?: number;
}

export interface QFormDefaults {
  statDim: string[];
  drillDim: string;
  drillValues: string[];
  /** 拍板⑫: 各下钻维度的默认勾选 (本人所在 ∩ 部门域, 空交集兜底全选, 后端算好) */
  drillValuesByDim: Record<string, string[]>;
  timeType: string;
  timeValue: string;
}

/** 按人成对选项 (拍板⑪): 展示 姓名(统一认证号), 回传脚本仅 perNo */
export interface QFormPersonOption {
  name: string;
  perNo: string;
  label: string;
  /** 拍板⑭: 所属统计组清单 — 左右级联选人时右栏按左栏所选组过滤 */
  groups: string[];
}

/** 表单选项与默认值 (后端 QFormOptionsService.QFormOptions, 默认值后端算好) */
export interface QFormOptions {
  statDimOptions: string[];
  statDimDefault: string[];
  drillDimOptions: string[];
  /** 下钻范围选项, key ∈ 统计组/产品线/应用/不下钻 (按已选部门域过滤); 按人走 personOptions */
  drillOptionsByDim: Record<string, string[]>;
  /** 按人成对选项 (拍板⑪): 展示 姓名(认证号), 回传仅统一认证号; 随已选部门域过滤 */
  personOptions: QFormPersonOption[];
  /** 时间范围选项, key ∈ 按版本/按季度/按半年/按年度/按日期 (按日期恒空=日历控件) */
  timeOptionsByType: Record<string, string[]>;
  defaults: QFormDefaults;
}

/** 提交载荷 (问数方案 §7.2 拍板⑤): scripts 数组走 /ai/chat 直执行轨 */
export interface QFormScriptPayload {
  scriptId: string;
  params: Record<string, unknown>;
}

export const QFORM_SLOT_KEYS = ['statDim', 'drillDim', 'drillValues', 'timeType', 'timeValue'] as const;
export type QFormSlotKey = (typeof QFORM_SLOT_KEYS)[number];

export const QFORM_SLOT_LABELS: Record<QFormSlotKey, string> = {
  statDim: '统计维度',
  drillDim: '下钻维度',
  drillValues: '下钻范围',
  timeType: '时间维度',
  timeValue: '时间范围',
};

export const QFORM_DRILL_DIMS = ['统计组', '产品线', '应用', '按人', '不下钻'];
export const QFORM_TIME_TYPES = ['按版本', '按季度', '按半年', '按年度'];
export const QFORM_TIME_TYPE_DATE = '按日期';
export const QFORM_CONTROLS = ['单选下拉', '多选下拉', '文本', '日期'];
// 拍板⑩终版 (2026/12/22): 「下钻到人」不是配置页手动开关 — 由脚本 params_schema 的
// 惯例人名参数自动识别 (新增脚本零操作); 能力开关 UI 仅保留 按日期/按半年 两项。
export const QFORM_CAPABILITY_LABELS: Record<string, string> = {
  byDate: '按日期',
  byHalfYear: '按半年',
};
/** 标准人名维度键 (维度键字典, 拍板⑬: 不另起词汇 — params_schema 含其一即支持到人)。 */
export const QFORM_PERSON_PARAM_CONVENTIONS = ['perNo', 'perName'];
