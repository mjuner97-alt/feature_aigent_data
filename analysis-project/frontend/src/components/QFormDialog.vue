<script setup lang="ts">
/**
 * QFormDialog: Python 脚本问数弹窗表单 (问数方案 §5/§6/§8.2, 2026/12/21 八项拍板).
 *
 * 一模块多指标脚本多选 (拍板⑧: 默认选第一个), 通用六槽位 + 特色化参数 (§6.2 仅渲染
 * appliesTo ∩ 已选指标 ≠ ∅)。能力联动 (§5.6 拍板②): 所选指标全部支持才可选, 否则禁用
 * + 提示; 不做拆轮执行。提交 (拍板⑤): scripts 数组逐脚本拆参; 下钻维度五项恒可选,
 * 统计组下钻的二级选人面板随「任一已选指标支持到人」显隐 (拍板⑩终版: drillToPerson 由
 * params_schema 人名参数自动识别, 非配置页手动开关), 剥人走拍板③; 由 ChatPanel 走
 * /ai/chat scripts 直执行轨, 结果复用多执行显示进会话流。
 */
import { computed, nextTick, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import type { QFormFeatureParam, QFormMetricScript, QFormModuleConfig, QFormOptions, QFormScriptPayload } from '../types/qform';
import { QFORM_DRILL_DIMS, QFORM_TIME_TYPES, QFORM_TIME_TYPE_DATE } from '../types/qform';
import { getModule, getQFormOptions } from '../api/qform';

const props = defineProps<{
  moduleKey: string;
  modelValue: boolean;
}>();
const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void;
  (e: 'send-to-chat', scripts: QFormScriptPayload[], summary: string): void;
}>();

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
});

const loading = ref(false);
const submitting = ref(false);
const config = ref<QFormModuleConfig | null>(null);
const options = ref<QFormOptions | null>(null);

// 表单状态
const metricScripts = ref<QFormMetricScript[]>([]);
const featureParams = ref<QFormFeatureParam[]>([]);
const selectedMetrics = ref<string[]>([]);
const statDim = ref<string[]>([]);
const drillDim = ref('统计组');
const drillValues = ref<string[]>([]);
const personValues = ref<string[]>([]); // 统计组下钻的二级选人 (拍板③: 仅支持到人的脚本接收)
const timeType = ref('按版本');
const timeValue = ref('');
const statDate = ref('');
const featureVals = ref<Record<string, string | string[]>>({});

const title = computed(() => config.value?.title || '问数表单');

/** 能力收敛 (拍板②): 所选指标全部支持才可选。 */
function allSupport(cap: string): boolean {
  const selected = metricScripts.value.filter(s => selectedMetrics.value.includes(s.scriptId));
  return selected.length > 0 && selected.every(s => s.capabilities?.[cap] === true);
}

// 拍板⑨ (2026/12/22 需求对齐修订): 按版本/按季度/按半年/按年度 为模块通用时间轴, 恒展示
// (不再按 byHalfYear 收敛不出现)。按日期为部分脚本独有 (仅整体缺陷密度), 且没有按脚本
// 剥离机制 (非支持脚本的 timeValue 槽位会被塞入日期串产生脏参数), 故维持拍板②「全部支持」
// 口径: 混选含非支持指标时选项收敛不渲染、已选中则失效回收回按版本。
const timeTypeOptions = computed(() => {
  const out: string[] = [...QFORM_TIME_TYPES];
  if (allSupport('byDate')) out.push(QFORM_TIME_TYPE_DATE);
  return out;
});

// 拍板⑩修订: 下钻维度五项 (统计组/产品线/应用/按人/不下钻) 恒可选, 不再按能力禁用
const drillDimOptions = computed(() =>
  QFORM_DRILL_DIMS.map(dim => ({ dim, disabled: false })));

const drillValueOptions = computed(() =>
  options.value?.drillOptionsByDim?.[drillDim.value] ?? []);
// 拍板⑪: 按人走结构化成对选项 — 展示 姓名(统一认证号), 选中值/回传脚本仅统一认证号
const personEntries = computed(() => options.value?.personOptions ?? []);
const personLabelByNo = computed(() => {
  const m: Record<string, string> = {};
  for (const o of personEntries.value) m[o.perNo] = o.label;
  return m;
});

/** 任一已选指标支持到人 (drillToPerson 由配置页按 params_schema 人名参数自动识别, 非手动开关)。
 * 统计组下钻时: 有支持方在场才显示二级选人面板 (需求 1.1: 仅整体缺陷密度类指标可选人)。 */
const showPersonPanel = computed(() => drillDim.value === '统计组' && metricScripts.value.some(
  s => selectedMetrics.value.includes(s.scriptId) && s.capabilities?.drillToPerson === true));

/** 拍板⑭ (左右级联): 右栏组内人员按左栏所选统计组过滤 — 人员台账 groups 交集; 未选组=部门域全量。 */
const effectivePersons = computed(() => {
  if (drillDim.value !== '统计组') return personEntries.value;
  const sel = drillValues.value;
  if (sel.length === 0) return personEntries.value;
  const filtered = personEntries.value.filter(p => (p.groups ?? []).some(g => sel.includes(g)));
  return filtered.length > 0 ? filtered : personEntries.value;
});

/** 可渲染的特色化参数 (appliesTo ∩ 已选指标 ≠ ∅, 方案 §6.2)。 */
const visibleFeatureParams = computed(() => {
  const selected = new Set(selectedMetrics.value);
  return featureParams.value.filter(fp =>
    fp.appliesTo == null || fp.appliesTo.length === 0
    || fp.appliesTo.some(id => selected.has(id)));
});

const dateValue = computed({
  get: () => statDate.value,
  set: (v: string) => { statDate.value = v || ''; },
});

function parseJson<T>(raw: string | undefined, fallback: T): T {
  try {
    const parsed = raw ? JSON.parse(raw) as T : fallback;
    return parsed ?? fallback;
  } catch {
    return fallback;
  }
}

async function open() {
  loading.value = true;
  try {
    const [cfg, opts] = await Promise.all([
      getModule(props.moduleKey),
      getQFormOptions(props.moduleKey),
    ]);
    config.value = cfg;
    metricScripts.value = parseJson<QFormMetricScript[]>(cfg.metricScripts, []);
    featureParams.value = parseJson<QFormFeatureParam[]>(cfg.featureParams, []);
    options.value = opts;
    applyDefaults(opts);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '问数表单加载失败');
    visible.value = false;
  } finally {
    loading.value = false;
  }
}

function applyDefaults(opts: QFormOptions) {
  // 拍板⑧: 指标名称默认选中第一个 (单指标起步, 用户自行加勾)
  const first = metricScripts.value[0]?.scriptId;
  selectedMetrics.value = first ? [first] : [];
  statDim.value = [...(opts.defaults.statDim || [])];
  drillDim.value = opts.defaults.drillDim || '统计组';
  drillValues.value = [...(opts.defaults.drillValues || [])]; // 默认全选当前选项域
  personValues.value = [];
  timeType.value = opts.defaults.timeType || '按版本';
  timeValue.value = opts.defaults.timeValue || '';
  statDate.value = todayStr();
  featureVals.value = {};
}

function todayStr(): string {
  const d = new Date();
  const mm = `${d.getMonth() + 1}`.padStart(2, '0');
  const dd = `${d.getDate()}`.padStart(2, '0');
  return `${d.getFullYear()}-${mm}-${dd}`;
}

// 统计维度变化 → 下钻选项随部门域惰性刷新 (方案 §7.1), 默认按拍板⑫本人所在∩新域
watch(statDim, async (next) => {
  try {
    const opts = await getQFormOptions(props.moduleKey, next);
    options.value = opts;
    drillValues.value = ownDefaultsFor(drillDim.value, opts);
  } catch {
    /* 保留原选项 */
  }
});

// 下钻维度变化 → 换选项源并按拍板⑫默认勾本人所在 (空交集后端已兜底全选); 人员选择清空
watch(drillDim, (next) => {
  personValues.value = [];
  drillValues.value = ownDefaultsFor(next, options.value);
});

/** 拍板⑫: 取后端算好的各维度默认勾选 (本人所在 ∩ 域); 兜底域内全选。 */
function ownDefaultsFor(dim: string, opts: QFormOptions | undefined): string[] {
  const own = opts?.defaults?.drillValuesByDim?.[dim];
  if (own && own.length > 0) return [...own];
  return dim === '按人'
    ? (opts?.personOptions ?? []).map(o => o.perNo)
    : [...(opts?.drillOptionsByDim?.[dim] ?? [])];
}

// 时间维度变化 → 换选项源并回默认; 按日期回今天
watch(timeType, (next) => {
  if (next === QFORM_TIME_TYPE_DATE) {
    statDate.value = todayStr();
  } else {
    timeValue.value = options.value?.timeOptionsByType?.[next]?.[0] ?? '';
  }
});

// 指标勾选变化 → 能力可行域重算, 失效值清空回默认 (方案 §5.6)
watch(selectedMetrics, () => {
  // 拍板⑨: 按日期维持「全部支持」口径 (无剥离机制, 见 timeTypeOptions 注); 按半年恒可用
  if (timeType.value === QFORM_TIME_TYPE_DATE && !allSupport('byDate')) {
    timeType.value = '按版本';
  }
});

/** 单脚本的参数拆装 (方案 §7.2): 按该脚本 slotMapping 拆参, 选人经拍板③按脚本能力收发。 */
function buildParams(script: QFormMetricScript): Record<string, unknown> | null {
  const params: Record<string, unknown> = {};
  const mapping = script.slotMapping || {};
  const mapOf = (slot: string) => mapping[slot] as string | undefined;

  const statDimParam = mapOf('statDim');
  if (statDimParam) params[statDimParam] = [...statDim.value];

  const drillDimParam = mapOf('drillDim');
  if (drillDimParam && drillDim.value !== '不下钻') {
    params[drillDimParam] = drillDim.value;
    // 拍板⑬ (方案A1): drillValues 槽位可为按维度映射 {统计组: stat_group, ...} — 按当前下钻维度取参数;
    // String = 所有维度共用同一参数 (拍板③剥人口径不变)
    const dvRaw = mapping.drillValues;
    const dvMap = (typeof dvRaw === 'object' && dvRaw !== null ? dvRaw : null) as Record<string, string> | null;
    const drillValuesParam = dvMap ? dvMap[drillDim.value] : (dvRaw as string | undefined);
    const personCapable = script.capabilities?.drillToPerson === true;
    const withPersons = drillDim.value === '统计组' && personCapable
      ? [...drillValues.value, ...personValues.value]
      : [...drillValues.value];
    if (drillValuesParam) {
      params[drillValuesParam] = withPersons;
    } else if (personCapable && drillDim.value === '统计组' && personValues.value.length > 0 && dvMap?.['按人']) {
      // 拍板⑬投递补丁: 当前维度无参数时, 选人写标准人名参数 (维度键 perNo)
      params[dvMap['按人']] = [...personValues.value];
    }
  }

  const timeTypeParam = mapOf('timeType');
  const timeValueParam = mapOf('timeValue');
  if (timeTypeParam) params[timeTypeParam] = timeType.value;
  if (timeValueParam) {
    params[timeValueParam] = timeType.value === QFORM_TIME_TYPE_DATE ? statDate.value : timeValue.value;
  }

  // 特色化参数 (§6.2): 仅 appliesTo 命中的脚本带上; 文本/日期空值不传
  for (const fp of visibleFeatureParams.value) {
    const val = featureVals.value[fp.param];
    if (val == null || (Array.isArray(val) && val.length === 0)
      || (typeof val === 'string' && val.trim() === '')) continue;
    if (fp.appliesTo?.length && !fp.appliesTo.includes(script.scriptId)) continue;
    params[fp.param] = Array.isArray(val) ? [...val] : val;
  }
  // 该脚本私有的特色化参数（metricScripts.featureParams）若模块级未声明且无值则不传
  return params;
}

function submit() {
  if (selectedMetrics.value.length === 0) {
    ElMessage.warning('请选择指标名称');
    return;
  }
  if (statDim.value.length === 0) {
    ElMessage.warning('请选择统计维度（部门）');
    return;
  }
  if (drillDim.value !== '不下钻' && drillValues.value.length === 0) {
    ElMessage.warning('请选择下钻范围');
    return;
  }
  if (timeType.value !== QFORM_TIME_TYPE_DATE && !timeValue.value) {
    ElMessage.warning('请选择时间范围');
    return;
  }
  if (timeType.value === QFORM_TIME_TYPE_DATE && !statDate.value) {
    ElMessage.warning('请选择统计日期');
    return;
  }
  const scripts: QFormScriptPayload[] = [];
  for (const scriptId of selectedMetrics.value) {
    const script = metricScripts.value.find(s => s.scriptId === scriptId);
    if (!script) continue;
    const params = buildParams(script);
    if (params) scripts.push({ scriptId, params });
  }
  if (scripts.length === 0) {
    ElMessage.warning('没有可执行的指标脚本');
    return;
  }
  submitting.value = true;
  try {
    emit('send-to-chat', scripts, buildSummary());
  } finally {
    submitting.value = false;
  }
}

/** 用户气泡摘要 (方案 §7.2): 表单值拼可读文案, 随 chat 请求进聊天记录。 */
function buildSummary(): string {
  const lines: string[] = [`【问数表单】${config.value?.title || ''}`];
  const labels = metricScripts.value
    .filter(s => selectedMetrics.value.includes(s.scriptId))
    .map(s => s.label || s.scriptId);
  lines.push(`指标: ${labels.join('、')}`);
  lines.push(`统计维度: ${statDim.value.join('、')}`);
  if (drillDim.value === '不下钻') {
    lines.push('下钻维度: 不下钻');
  } else {
    // 拍板⑪: 选人值为统一认证号, 摘要里回显 姓名(认证号) 便于人读
    const noLabel = (v: string) => personLabelByNo.value[v] || v;
    const rangeText = drillDim.value === '按人'
      ? drillValues.value.map(noLabel).join('、')
      : drillValues.value.join('、');
    const parts = [`下钻维度: ${drillDim.value}`, `下钻范围: ${rangeText}`];
    if (showPersonPanel.value && personValues.value.length > 0) {
      parts.push(`人员: ${personValues.value.map(noLabel).join('、')}`);
    }
    lines.push(parts.join('，'));
  }
  const tv = timeType.value === QFORM_TIME_TYPE_DATE
    ? statDate.value : timeValue.value;
  lines.push(`时间维度: ${timeType.value}，时间范围: ${tv}`);
  return lines.join('\n');
}

watch(visible, (v) => {
  if (v) {
    nextTick(() => open());
  }
});
</script>

<template>
  <el-dialog v-model="visible" :title="title" width="760px" destroy-on-close>
    <div v-loading="loading">
      <el-form label-width="90px">
        <el-form-item label="指标名称">
          <el-select v-model="selectedMetrics" multiple filterable style="width: 100%"
            placeholder="可多选（默认选第一个，拍板⑧）">
            <el-option v-for="s in metricScripts" :key="s.scriptId"
              :label="s.label || s.scriptId" :value="s.scriptId" />
          </el-select>
        </el-form-item>

        <el-form-item label="统计维度">
          <div style="display: flex; gap: 8px; width: 100%; align-items: center">
            <el-select v-model="statDim" multiple filterable style="flex: 1"
              placeholder="部门多选，默认本人所在部门">
              <el-option v-for="opt in options?.statDimOptions ?? []" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-button size="small" @click="statDim = [...(options?.statDimOptions ?? [])]">全选</el-button>
          </div>
        </el-form-item>

        <el-form-item label="下钻维度">
          <el-select v-model="drillDim" style="width: 220px">
            <el-option v-for="d in drillDimOptions" :key="d.dim" :label="d.dim" :value="d.dim"
              :disabled="d.disabled" />
          </el-select>
        </el-form-item>

        <el-form-item v-if="drillDim !== '不下钻'" label="下钻范围">
          <!-- 拍板⑭ (左右多级别展示): 左=维度值(统计组), 右=组内人员按左栏所选组级联过滤 -->
          <div style="display: flex; gap: 8px; width: 100%; align-items: flex-start">
            <el-select v-model="drillValues" multiple filterable style="flex: 1; min-width: 0"
              :placeholder="drillDim === '按人' ? '人员多选（姓名/认证号模糊搜索），默认本人' : '默认本人所在，可多选'">
              <template v-if="drillDim === '按人'">
                <el-option v-for="o in personEntries" :key="o.perNo" :label="o.label" :value="o.perNo" />
              </template>
              <template v-else>
                <el-option v-for="opt in drillValueOptions" :key="opt" :label="opt" :value="opt" />
              </template>
            </el-select>
            <el-select v-if="showPersonPanel" v-model="personValues" multiple filterable style="flex: 1; min-width: 0"
              :placeholder="`组内人员（按所选${'统计组'}级联，姓名/认证号模糊搜索）`">
              <el-option v-for="o in effectivePersons" :key="o.perNo" :label="o.label" :value="o.perNo" />
            </el-select>
          </div>
        </el-form-item>

        <el-form-item label="时间维度">
          <el-radio-group v-model="timeType">
            <el-radio v-for="t in timeTypeOptions" :key="t" :value="t">{{ t }}</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-form-item label="时间范围">
          <el-date-picker
            v-if="timeType === QFORM_TIME_TYPE_DATE"
            v-model="dateValue" type="date" value-format="YYYY-MM-DD"
            placeholder="数据统计日期（支持历史日期）" style="width: 300px" />
          <el-select v-else v-model="timeValue" filterable style="width: 300px">
            <el-option v-for="opt in options?.timeOptionsByType?.[timeType] ?? []"
              :key="opt" :label="opt" :value="opt" />
          </el-select>
        </el-form-item>

        <template v-if="visibleFeatureParams.length > 0">
          <el-divider content-position="left">特色化参数</el-divider>
          <el-form-item v-for="fp in visibleFeatureParams" :key="fp.param" :label="fp.label || fp.param">
            <el-select
              v-if="fp.control === '单选下拉'"
              v-model="(featureVals[fp.param] as string)" filterable clearable style="width: 300px">
              <el-option v-for="opt in fp.options ?? []" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-select
              v-else-if="fp.control === '多选下拉'"
              v-model="(featureVals[fp.param] as string[])" multiple filterable style="width: 100%">
              <el-option v-for="opt in fp.options ?? []" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-date-picker
              v-else-if="fp.control === '日期'"
              v-model="(featureVals[fp.param] as string)" type="date" value-format="YYYY-MM-DD"
              style="width: 300px" />
            <el-input
              v-else
              v-model="(featureVals[fp.param] as string)" style="width: 300px" />
          </el-form-item>
        </template>
      </el-form>

      <div class="actions">
        <el-button @click="visible = false">关闭</el-button>
        <el-button type="primary" :loading="submitting" @click="submit">发送到对话执行</el-button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 8px; }
</style>
