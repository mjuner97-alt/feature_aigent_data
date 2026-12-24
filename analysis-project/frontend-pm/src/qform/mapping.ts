// 两个聊天端共享参数转换。slotMapping 的值均为真实参数名，枚举值不能进入参数白名单。
type Slots = Record<string, string | Record<string, string>>;
interface Metric {
  scriptId: string;
  slotMapping?: Slots;
  dimensionKeys?: Record<string, string>;
  paramTypes?: Record<string, string>;
  capabilities?: Record<string, boolean>;
}
interface Feature {
  param: string;
  control?: string;
  options?: string[];
  appliesTo?: string[];
}
type Dictionary = Record<string, string[]>;

const ranges: Record<string, string> = {
  groupName: '统计组', productLine: '产品线', appName: '应用', perNo: '按人', perName: '按人',
};
const periods: Record<string, string> = {
  versionPlan: '按版本', vestQuarter: '按季度', quarterPlan: '按季度',
  halfYearPlan: '按半年', vestYear: '按年度', yearPlan: '按年度',
};

export function detectBindings(schema: {name: string; type: string}[], mapping: Record<string, string>) {
  const slots: Slots = {};
  const axes: Record<string, string> = {};
  const drill: Record<string, string> = {};
  const dimensionKeys: Record<string, string> = {};
  const paramTypes: Record<string, string> = {};
  for (const {name, type} of schema) {
    paramTypes[name] = type;
    const key = mapping[name] || name;
    dimensionKeys[name] = key;
    if (key === 'deptName') slots.statDim = name;
    else if (key === 'dimension' || key === 'drillDown') slots.drillDim = name;
    else if (ranges[key]) drill[ranges[key]] = name;
    else if (key === 'timeRange') axes['按日期'] = name;
    else {
      // 年度和半年共享 YearPlan 字典，目标字段必须按脚本参数名拆开。
      const axis = key === 'YearPlan' || key === 'vestYear'
        ? (/half|半年/i.test(name) ? '按半年' : '按年度') : periods[key];
      if (axis) axes[axis] = name;
    }
  }
  if (Object.keys(drill).length) slots.drillValues = drill;
  if (Object.keys(axes).length) slots.timeValue = axes;
  else if ('time_value' in paramTypes) {
    slots.timeValue = 'time_value';
    if ('time_type' in paramTypes) slots.timeType = 'time_type';
  }
  for (const [slot, name] of Object.entries({
    statDim: 'stat_targets', drillDim: 'drill_dim', drillValues: 'drill_values',
  })) {
    if (!slots[slot] && name in paramTypes && !mappedParams(slots).has(name)) slots[slot] = name;
  }
  return { slotMapping: slots, dimensionKeys, paramTypes };
}

export function mappedParams(slots: Slots) {
  return new Set(Object.values(slots).flatMap(v => typeof v === 'string' ? [v] : Object.values(v || {})));
}

export function isArrayType(type?: string) {
  return type === 'array' || !!type?.endsWith('[]');
}

export const TIME_TYPES = ['按版本', '按季度', '按半年', '按年度', '按日期'];

// 兼容上一版把周期映射放在 timeType、快照参数放在 timeValue 的配置。
export function normalizeTimeSlots(slots: Slots): Slots {
  const { timeType, timeValue, ...rest } = slots;
  if (timeType && typeof timeType === 'object') {
    const axes = { ...timeType };
    if (typeof timeValue === 'string' && timeValue) axes['按日期'] = timeValue;
    return { ...rest, timeValue: axes };
  }
  if (timeValue && typeof timeValue === 'object') return { ...rest, timeValue };
  // 旧配置可能错误地把两个字段都选成 time_value。
  if (timeType === 'time_value' && timeValue === 'time_value') return { ...slots, timeType: 'time_type' };
  return slots;
}

export function timeChoices(selected: Metric[]) {
  return TIME_TYPES.filter(t => selected.every(s => {
    const { timeValue, timeType } = normalizeTimeSlots(s.slotMapping ?? {});
    if (timeValue && typeof timeValue === 'object') return !!timeValue[t];
    if (!timeValue || !timeType) return false;
    return t !== '按日期' || !!s.capabilities?.byDate;
  }));
}

export function rangeOptions(axis: string, periods?: Dictionary, dictionary?: Dictionary) {
  return (axis === '按日期' ? dictionary?.timeRange : periods?.[axis]) ?? [];
}

// 指定日期只接受真实的日历日期，不把任意文本当作字典值放行。
export function validTimeRange(axis: string, value: string, options: string[], calendar: boolean) {
  if (!calendar) return !!value && options.includes(value);
  if (axis !== '按日期' || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return false;
  const day = new Date(value + 'T00:00:00Z');
  return Number.isFinite(day.getTime()) && day.toISOString().slice(0, 10) === value;
}

export function featureChoices<T extends Feature>(features: T[], selected: Metric[], dict: Dictionary) {
  return features.flatMap(fp => {
    const targets = selected.filter(s => !fp.appliesTo?.length || fp.appliesTo.includes(s.scriptId));
    if (!targets.length) return [];
    const bound = targets.find(s => s.dimensionKeys?.[fp.param]);
    if (!bound) return [fp];
    const key = bound.dimensionKeys![fp.param];
    const options = dict[key] ?? fp.options ?? [];
    return [{ ...fp, options, control: isArrayType(bound.paramTypes?.[fp.param]) ? '多选下拉' : '单选下拉' }];
  });
}

const drillValues: Record<string, Record<string, string[]>> = {
  dimension: { 统计组: ['统计组'], 产品线: ['产品线'], 应用: ['应用'], 按人: ['人员'], 不下钻: ['部门'] },
  drillDown: { 统计组: ['组维度'], 产品线: ['产品线维度'], 应用: ['应用维度'], 按人: ['个人维度', '人维度'], 不下钻: ['杭研维度'] },
};

interface Selection {
  statDim: string[];
  drillDim: string;
  drillValues: string[];
  personValues: string[];
  timeType: string;
  timeValue: string;
  featureVals: Record<string, string | string[]>;
}

export function buildScriptParams(s: Metric, input: Selection, features: Feature[], dict: Dictionary) {
  const result: Record<string, unknown> = {};
  const slots = normalizeTimeSlots(s.slotMapping ?? {});
  const put = (param: string | undefined, value: string | string[]) => {
    if (!param || !value.length) return;
    const type = s.paramTypes?.[param];
    if (isArrayType(type)) result[param] = Array.isArray(value) ? value : [value];
    else if (type === 'string' && Array.isArray(value)) result[param] = value.join(',');
    else result[param] = value;
  };
  if (typeof slots.statDim === 'string') put(slots.statDim, input.statDim);
  const dim = input.drillDim;
  const dv = slots.drillValues;
  const persons = dim === '统计组' && s.capabilities?.drillToPerson ? input.personValues : [];
  // 下钻维度只由用户选择决定，范围和组内人员仅用于过滤。
  if (typeof slots.drillDim === 'string') {
    const key = s.dimensionKeys?.[slots.drillDim] || slots.drillDim;
    const candidates = drillValues[key]?.[dim];
    if (candidates) put(slots.drillDim, candidates.find(v => dict[key]?.includes(v)) ?? candidates[0]);
    else if (dim !== '不下钻') put(slots.drillDim, dim);
  }
  if (dim !== '不下钻') {
    if (typeof dv === 'object' && dv) {
      put(dv[dim], input.drillValues);
      if (persons.length) put(dv['按人'], persons);
    } else if (typeof dv === 'string') {
      put(dv, [...input.drillValues, ...persons]);
    }
  }
  if (typeof slots.timeValue === 'object' && slots.timeValue) {
    put(slots.timeValue[input.timeType], input.timeValue);
  } else {
    // 旧通用脚本需要类型和取值两个参数，配置页不再单独编辑类型。
    if (typeof slots.timeType === 'string') put(slots.timeType, input.timeType);
    put(slots.timeValue, input.timeValue);
  }
  const reserved = mappedParams(slots);
  for (const fp of features) {
    if (reserved.has(fp.param)) continue;
    if (fp.appliesTo?.length && !fp.appliesTo.includes(s.scriptId)) continue;
    const value = input.featureVals[fp.param];
    if (value?.length && !(fp.param in result)) put(fp.param, value);
  }
  return result;
}
