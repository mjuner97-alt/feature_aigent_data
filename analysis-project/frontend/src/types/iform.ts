/** Python 脚本分析弹窗表单 (iform) 相关类型 (对应后端 com.agentscopea2a.v2.iform) */

export interface IformSlotSpec {
  enabled: boolean;
  param?: string;
  fixed?: string;
}

export interface IformFormSchema {
  metricScope?: IformSlotSpec;
  statLevel?: IformSlotSpec;
  statTarget?: IformSlotSpec;
  statRange?: IformSlotSpec;
  analyzeRange?: IformSlotSpec;
  compareType?: IformSlotSpec;
  compareVersion?: IformSlotSpec;
  /** 对比范围的一级轴 (按版本/按季度/按年度)，无独立 UI，级联一级下拉承载 */
  compareTimeType?: IformSlotSpec;
}

export interface IformFormConfig {
  id: number;
  scriptId: string;
  title: string;
  formSchema: string;
  enabled: number;
  createdBy: string;
  createdAt?: string;
  updatedAt?: string;
  /** join script_registry 得出的展示字段 */
  scriptName?: string;
  scriptDesc?: string;
}

export interface IformFormConfigInput {
  scriptId: string;
  title: string;
  formSchema: string;
  enabled?: number;
}

export interface IformDefaults {
  statLevel: string;
  statTarget: string[];
  statRange: string;
  analyzeRangeByRange: Record<string, string>;
  compareType: string;
  compareVersionByRule: Record<string, Record<string, string[]>>;
}

export interface IformOptions {
  statTargetByLevel: Record<string, string[]>;
  analyzeRangeOptionsByRange: Record<string, string[]>;
  defaults: IformDefaults;
}

/** 表单 8 槽位 key (与后端 IformFormSchema.SLOT_KEYS 一致) */
export const IFORM_SLOT_KEYS = [
  'metricScope', 'statLevel', 'statTarget', 'statRange',
  'analyzeRange', 'compareType', 'compareVersion', 'compareTimeType',
] as const;

export type IformSlotKey = (typeof IFORM_SLOT_KEYS)[number];

export const IFORM_SLOT_LABELS: Record<IformSlotKey, string> = {
  metricScope: '指标范围',
  statLevel: '统计层级',
  statTarget: '统计对象',
  statRange: '统计范围',
  analyzeRange: '分析范围',
  compareType: '对比方式',
  compareVersion: '对比范围',
  compareTimeType: '对比范围轴',
};

export const IFORM_STAT_LEVELS = ['研发部', '部门', '小组', '产品线', '应用', '项目'];
export const IFORM_STAT_RANGES = ['按版本', '按季度', '按年度'];
export const IFORM_COMPARE_TYPES = ['环比', '同比', '不对比', '对比范围'];
