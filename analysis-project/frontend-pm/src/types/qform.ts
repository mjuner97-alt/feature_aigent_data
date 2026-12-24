/**
 * qform 问数弹窗表单类型 — pm 子应用 React 版 (与 Vue 端 src/types/qform.ts 同一后端契约).
 * 问数方案 docs/202612/Python脚本问数弹窗表单iform方案.md (2026/12/21 八项拍板 + 12/22 拍板⑨⑩⑪⑫).
 */

/** 单指标脚本 (模块 metricScripts JSON 元素): slotMapping + 能力 + 脚本私有特色化参数 */
export interface QFormMetricScript {
  dimensionKeys?: Record<string, string>;
  paramTypes?: Record<string, string>;
  scriptId: string;
  label: string;
  /** drillValues 按下钻维度、timeValue 按时间类型映射到脚本参数。 */
  slotMapping: Record<string, string | Record<string, string>>;
  capabilities: Record<string, boolean>;
  featureParams: string[];
}

/** 特色化参数定义 (模块级, §6.1) */
export interface QFormFeatureParam {
  param: string;
  label?: string;
  control: string;
  options?: string[];
  appliesTo?: string[];
}

export interface QFormModuleConfig {
  id: number;
  moduleKey: string;
  title: string;
  metricScripts: string;
  featureParams: string;
  enabled: number;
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

export interface QFormOptions {
  dictionaryValues?: Record<string, string[]>;
  statDimOptions: string[];
  statDimDefault: string[];
  drillDimOptions: string[];
  /** 下钻范围选项, key ∈ 统计组/产品线/应用/不下钻 (按已选部门域过滤); 按人走 personOptions */
  drillOptionsByDim: Record<string, string[]>;
  /** 按人成对选项 (拍板⑪): 展示 姓名(认证号), 回传仅统一认证号; 随已选部门域过滤 */
  personOptions: QFormPersonOption[];
  timeOptionsByType: Record<string, string[]>;
  defaults: QFormDefaults;
}

/** 提交载荷 (问数方案 §7.2 拍板⑤): scripts 数组走 chat 直执行轨 */
export interface QFormScriptPayload {
  scriptId: string;
  params: Record<string, unknown>;
}

export const QFORM_DRILL_DIMS = ['统计组', '产品线', '应用', '按人', '不下钻'];
export const QFORM_CONTROLS = ['单选下拉', '多选下拉', '文本', '日期'];

// 拍板⑩终版: 「下钻到人」不是手动开关 — 由脚本 params_schema 惯例人名参数自动识别;
// 能力开关 UI 仅保留 按日期/按半年 两项。
export const QFORM_CAPABILITY_LABELS: Record<string, string> = {
  byDate: '按日期',
  byHalfYear: '按半年',
};
/** 惯例人名参数 (drillToPerson 自动识别依据): params_schema 含其一即视为支持统计组下钻到人。 */
export const QFORM_PERSON_PARAM_CONVENTIONS = ['perNo', 'perName'];

export const QFORM_SLOT_KEYS = ['statDim', 'drillDim', 'drillValues', 'timeType', 'timeValue'] as const;
export type QFormSlotKey = (typeof QFORM_SLOT_KEYS)[number];

export const QFORM_SLOT_LABELS: Record<QFormSlotKey, string> = {
  statDim: '统计维度',
  drillDim: '下钻维度',
  drillValues: '下钻范围',
  timeType: '时间维度',
  timeValue: '时间范围',
};
