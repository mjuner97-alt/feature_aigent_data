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
import { buildScriptParams, featureChoices, rangeOptions, timeChoices, TIME_TYPES, validTimeRange } from '../../../frontend-pm/src/qform/mapping';
import type { QFormFeatureParam, QFormMetricScript, QFormModuleConfig, QFormOptions, QFormScriptPayload } from '../types/qform';
import { QFORM_DRILL_DIMS } from '../types/qform';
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
const calendar = ref(false);
const featureVals = ref<Record<string, string | string[]>>({});

const title = computed(() => config.value?.title || '问数表单');

/** 能力收敛 (拍板②): 所选指标全部支持才可选。 */
const selectedScripts = computed(() => metricScripts.value.filter(s => selectedMetrics.value.includes(s.scriptId)));
const dictionary = computed(() => options.value?.dictionaryValues ?? {});
const timeTypeOptions = computed(() => timeChoices(selectedScripts.value));
const timeValueOptions = computed(() => rangeOptions(timeType.value, options.value?.timeOptionsByType, dictionary.value));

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
  return filtered;
});
watch(effectivePersons, people => {
  const allowed = new Set(people.map(p => p.perNo));
  personValues.value = personValues.value.filter(no => allowed.has(no));
});

/** 可渲染的特色化参数 (appliesTo ∩ 已选指标 ≠ ∅, 方案 §6.2)。 */
const visibleFeatureParams = computed(() =>
  featureChoices(featureParams.value, selectedScripts.value, dictionary.value));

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
  calendar.value = false;
  timeType.value = opts.defaults.timeType || '按版本';
  timeValue.value = opts.defaults.timeValue || '';
  featureVals.value = {};
}

// 统计维度变化 → 下钻选项随部门域惰性刷新 (方案 §7.1), 默认按拍板⑫本人所在∩新域
watch(statDim, async (next) => {
  try {
    const opts = await getQFormOptions(props.moduleKey, next);
    options.value = opts;
    personValues.value = [];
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
function ownDefaultsFor(dim: string, opts: QFormOptions | null): string[] {
  const own = opts?.defaults?.drillValuesByDim?.[dim];
  if (own && own.length > 0) return [...own];
  return dim === '按人'
    ? (opts?.personOptions ?? []).map(o => o.perNo)
    : [...(opts?.drillOptionsByDim?.[dim] ?? [])];
}

function selectDateMode(useCalendar: boolean) {
  calendar.value = useCalendar;
  timeValue.value = useCalendar ? '' : timeValueOptions.value[0] ?? '';
}

watch(timeType, axis => selectDateMode(axis === '按日期' && !timeValueOptions.value.length));

watch(timeTypeOptions, choices => {
  if (!choices.includes(timeType.value)) timeType.value = choices[0] ?? '';
});

function buildParams(script: QFormMetricScript) {
  return buildScriptParams(script, {
    statDim: statDim.value, drillDim: drillDim.value, drillValues: drillValues.value,
    personValues: personValues.value, timeType: timeType.value, timeValue: timeValue.value,
    featureVals: featureVals.value,
  }, visibleFeatureParams.value, dictionary.value);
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
  if (!timeTypeOptions.value.includes(timeType.value)) {
    ElMessage.warning('所选指标没有共同时间维度，请分开查询');
    return;
  }
  if (!validTimeRange(timeType.value, timeValue.value, timeValueOptions.value, calendar.value)) {
    ElMessage.warning('请选择有效时间范围');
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
    const parts = [`下钻维度: ${drillDim.value}`, `下钻范围: ${rangeText || '不限'}`];
    if (showPersonPanel.value && personValues.value.length > 0) {
      parts.push(`人员: ${personValues.value.map(noLabel).join('、')}`);
    }
    lines.push(parts.join('，'));
  }
  lines.push('时间维度: ' + timeType.value + '，时间范围: ' + timeValue.value);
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
            <el-select v-model="drillValues" multiple clearable filterable style="flex: 1; min-width: 0"
              :placeholder="drillDim === '按人' ? '按姓名或认证号搜索，留空不限' : '可多选，留空不限'">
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
            <el-radio v-for="t in TIME_TYPES" :disabled="!timeTypeOptions.includes(t)" :key="t" :value="t">{{ t }}</el-radio>
          </el-radio-group>
        </el-form-item>

        <el-form-item label="时间范围">
          <el-radio-group v-if="timeType === '按日期'" :model-value="calendar" style="margin-right: 12px"
            @change="(v: unknown) => selectDateMode(v === true)">
            <el-radio-button :value="false" :disabled="!timeValueOptions.length">快捷选项</el-radio-button>
            <el-radio-button :value="true">指定日期</el-radio-button>
          </el-radio-group>
          <el-date-picker v-if="calendar" v-model="timeValue" type="date" value-format="YYYY-MM-DD"
            placeholder="请选择日期" style="width: 220px" />
          <el-select v-else v-model="timeValue" filterable style="width: 300px" placeholder="请选择时间范围">
            <el-option v-for="opt in timeValueOptions" :key="opt" :label="opt" :value="opt" />
          </el-select>
          <span v-if="!timeTypeOptions.length">所选指标没有共同时间维度</span>
          <span v-else-if="!calendar && !timeValueOptions.length">该维度暂无可用时间范围</span>
        </el-form-item>

        <template v-if="visibleFeatureParams.length > 0">
          <el-divider content-position="left">特色化参数</el-divider>
          <el-form-item v-for="fp in visibleFeatureParams" :key="fp.param" :label="fp.label || fp.param">
            <el-select
              v-if="fp.control === '单选下拉'"
              v-model="featureVals[fp.param]" :allow-create="!fp.options?.length" default-first-option filterable clearable style="width: 300px">
              <el-option v-for="opt in fp.options ?? []" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-select
              v-else-if="fp.control === '多选下拉'"
              v-model="featureVals[fp.param]" :allow-create="!fp.options?.length" default-first-option multiple filterable style="width: 100%">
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
