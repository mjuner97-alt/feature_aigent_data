<script setup lang="ts">
/**
 * IFormDialog: Python 脚本分析弹窗表单 (iform 方案 §7.2, 2026/12/15 拍板定稿).
 *
 * 可嵌入弹窗: props 传 scriptId 即弹; 内部自取 config + options (默认值/选项由后端算好).
 * 槽位联动全在前端 (层级切换换对象默认值/范围切换换时间下拉/对比方式切换显隐),
 * 对比默认值 (环比/同比) 调 /api/iform/compare-default 保持业务逻辑在后端.
 * 提交 (2026/12/15 方案A 拍板): 不再走 /api/iform/execute 弹窗内回显, 改 emit
 * send-to-chat 由 ChatPanel 以 {scriptId, iformParams} 走 /ai/chat 直执行轨,
 * 结果流式渲染进主聊天页。
 * 2026/12/16 修订: 「对比指定版本」→「对比范围」; 对比范围=一级轴+二级多选级联
 * (二级选项复用统计范围三年窗口); 跨轴对比提交 compareTimeType 槽位参数。
 */
import { computed, nextTick, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import type { IformFormConfig, IformFormSchema, IformOptions } from '../types/iform';
import { IFORM_COMPARE_TYPES, IFORM_SLOT_LABELS, IFORM_STAT_LEVELS, IFORM_STAT_RANGES } from '../types/iform';
import { getCompareDefault, getOptions, getTargetDefault } from '../api/iform';

const props = defineProps<{
  scriptId: string;
  modelValue: boolean;
}>();
const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void;
  (e: 'send-to-chat', scriptId: string, params: Record<string, unknown>, summary: string): void;
}>();

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
});

const loading = ref(false);
const submitting = ref(false);
const config = ref<IformFormConfig | null>(null);
const schema = ref<IformFormSchema>({});
const options = ref<IformOptions | null>(null);

// 表单状态
const statLevel = ref('部门');
const statTarget = ref<string[]>([]);
const statRange = ref('按版本');
const analyzeRange = ref('');
const compareType = ref('环比');
const compareVersion = ref<string[]>([]);
const compareTimeType = ref('按版本'); // 对比范围一级轴 (默认跟随统计范围)
const compareLocked = ref(true); // 环比/同比锁死默认值 (方案 §5.5)

const title = computed(() => config.value?.title || '分析表单');
const statTargetOptions = computed(() =>
  options.value?.statTargetByLevel?.[statLevel.value] ?? []);
const analyzeRangeOptions = computed(() =>
  options.value?.analyzeRangeOptionsByRange?.[statRange.value] ?? []);
// 对比候选: 环比/同比在统计范围轴选项内反显; 对比范围二级按所选一级轴换源 (2026/12/16 拍板)
const compareCandidates = computed(() => {
  if (compareType.value === '对比范围') {
    return options.value?.analyzeRangeOptionsByRange?.[compareTimeType.value] ?? [];
  }
  return analyzeRangeOptions.value;
});

const metricFixed = computed(() => {
  const spec = schema.value.metricScope;
  return spec?.enabled && spec.fixed ? spec.fixed : null;
});

function parseSchema(config: IformFormConfig): IformFormSchema {
  try {
    return JSON.parse(config.formSchema || '{}') as IformFormSchema;
  } catch {
    return {};
  }
}

function slotEnabled(key: keyof IformFormSchema): boolean {
  return schema.value[key]?.enabled === true;
}

function paramOf(key: keyof IformFormSchema): string | undefined {
  return schema.value[key]?.param;
}

async function open() {
  loading.value = true;
  try {
    const [cfg, opts] = await Promise.all([
      import('../api/iform').then(m => m.getConfig(props.scriptId)),
      getOptions(),
    ]);
    config.value = cfg;
    schema.value = parseSchema(cfg);
    options.value = opts;
    applyDefaults(opts);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '表单加载失败');
    visible.value = false;
  } finally {
    loading.value = false;
  }
}

function applyDefaults(opts: IformOptions) {
  const d = opts.defaults;
  statLevel.value = d.statLevel || '部门';
  statTarget.value = [...(d.statTarget || [])];
  statRange.value = d.statRange || '按版本';
  analyzeRange.value = d.analyzeRangeByRange?.[statRange.value] || '';
  compareType.value = d.compareType || '环比';
  if (compareType.value === '环比' || compareType.value === '同比') {
    compareVersion.value = [...(d.compareVersionByRule?.[compareType.value]?.[statRange.value] || [])];
    compareLocked.value = true;
  } else if (compareType.value === '对比范围') {
    compareTimeType.value = statRange.value;
    compareVersion.value = [];
    compareLocked.value = false;
  } else {
    compareVersion.value = [];
    compareLocked.value = true;
  }
}

// 统计层级切换 → 统计对象默认值 (研发部=全选 Q10 清单, 其余=本人归属, 拍板①②)
watch(statLevel, async (level) => {
  try {
    statTarget.value = await getTargetDefault(level);
  } catch {
    statTarget.value = [];
  }
});

// 统计范围切换 → 分析范围下拉换源 + 默认值; 对比默认值跟随
watch(statRange, async (range) => {
  analyzeRange.value = options.value?.defaults.analyzeRangeByRange?.[range] || '';
  await refreshCompareDefault();
});

// 分析范围变化 → 环比/同比默认对比版本跟随选中值
watch(analyzeRange, () => refreshCompareDefault());

watch(compareType, async (type) => {
  if (type === '环比' || type === '同比') {
    compareLocked.value = true;
    await refreshCompareDefault();
  } else if (type === '对比范围') {
    compareTimeType.value = statRange.value;
    compareLocked.value = false;
    compareVersion.value = [];
  } else {
    compareLocked.value = true;
    compareVersion.value = [];
  }
});

// 对比范围一级轴切换 → 二级候选换源, 已选值清空
watch(compareTimeType, () => {
  if (compareType.value === '对比范围') {
    compareVersion.value = [];
  }
});

async function refreshCompareDefault() {
  if (compareType.value !== '环比' && compareType.value !== '同比') return;
  if (!analyzeRange.value) return;
  try {
    compareVersion.value = await getCompareDefault(compareType.value, statRange.value, analyzeRange.value);
  } catch {
    compareVersion.value = [];
  }
}

function submit() {
  if (!config.value) return;
  if (slotEnabled('statTarget') && statLevel.value !== '研发部' && statTarget.value.length === 0) {
    ElMessage.warning('请选择统计对象');
    return;
  }
  if (slotEnabled('analyzeRange') && !analyzeRange.value) {
    ElMessage.warning('请选择分析范围');
    return;
  }
  if (compareType.value === '对比范围' && compareVersion.value.length === 0) {
    ElMessage.warning('对比范围至少选择一个值');
    return;
  }
  const params: Record<string, unknown> = {};
  const put = (key: keyof IformFormSchema, value: unknown) => {
    const param = paramOf(key);
    if (param && slotEnabled(key)) params[param] = value;
  };
  put('statLevel', statLevel.value);
  put('statTarget', [...statTarget.value]); // 研发部拍板②: 传完整部门清单
  put('statRange', statRange.value);
  put('analyzeRange', analyzeRange.value);
  put('compareType', compareType.value);
  if (compareType.value !== '不对比') {
    put('compareVersion', [...compareVersion.value]);
  }
  if (compareType.value === '对比范围') {
    put('compareTimeType', compareTimeType.value); // 跨轴对比时脚本按此轴过滤
  }
  submitting.value = true;
  try {
    emit('send-to-chat', props.scriptId, params, buildSummary(config.value.title));
  } finally {
    submitting.value = false;
  }
}

/** 用户气泡摘要 (2026/12/15 拍板): 按启用槽位拼可读文案, 随 chat 请求进聊天记录。 */
function buildSummary(title: string): string {
  const lines: string[] = [`【分析表单】${title}`];
  if (slotEnabled('statLevel')) lines.push(`统计层级: ${statLevel.value}`);
  if (slotEnabled('statTarget') && statTarget.value.length > 0) {
    lines.push(`统计对象: ${statTarget.value.join('、')}`);
  }
  if (slotEnabled('statRange')) lines.push(`统计范围: ${statRange.value}`);
  if (slotEnabled('analyzeRange') && analyzeRange.value) lines.push(`分析范围: ${analyzeRange.value}`);
  if (slotEnabled('compareType')) {
    let cmp = compareType.value;
    if (compareType.value !== '不对比' && compareVersion.value.length > 0) {
      const axis = compareType.value === '对比范围' && compareTimeType.value !== statRange.value
        ? `(${compareTimeType.value})` : '';
      cmp = `${compareType.value}${axis} ${compareVersion.value.join('、')}`;
    }
    lines.push(`对比方式: ${cmp}`);
  }
  return lines.join('\n');
}

watch(visible, (v) => {
  if (v) {
    nextTick(() => open());
  }
});
</script>

<template>
  <el-dialog v-model="visible" :title="title" width="720px" destroy-on-close>
    <div v-loading="loading">
      <div v-if="metricFixed" class="metric-line">指标范围：{{ metricFixed }}</div>

      <el-form label-width="90px">
        <template v-if="slotEnabled('statLevel')">
          <el-form-item label="统计层级">
            <el-select v-model="statLevel" style="width: 220px">
              <el-option v-for="lv in IFORM_STAT_LEVELS" :key="lv" :label="lv" :value="lv" />
            </el-select>
          </el-form-item>
          <el-form-item label="统计对象">
            <el-select
              v-if="statLevel !== '项目'"
              v-model="statTarget" multiple filterable style="width: 100%"
              :placeholder="statLevel === '研发部' ? '杭研所有部门（默认全选）' : '可多选'">
              <el-option v-for="opt in statTargetOptions" :key="opt" :label="opt" :value="opt" />
            </el-select>
            <el-select
              v-else
              v-model="statTarget" multiple filterable allow-create default-first-option
              style="width: 100%" placeholder="手工输入项目编号，回车确认，可多选">
            </el-select>
          </el-form-item>
        </template>

        <template v-if="slotEnabled('statRange')">
          <el-form-item label="统计范围">
            <el-radio-group v-model="statRange">
              <el-radio v-for="r in IFORM_STAT_RANGES" :key="r" :value="r">{{ r }}</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="分析范围">
            <el-select v-model="analyzeRange" filterable style="width: 300px">
              <el-option v-for="opt in analyzeRangeOptions" :key="opt" :label="opt" :value="opt" />
            </el-select>
          </el-form-item>
        </template>

        <template v-if="slotEnabled('compareType')">
          <el-form-item label="对比方式">
            <el-radio-group v-model="compareType">
              <el-radio v-for="t in IFORM_COMPARE_TYPES" :key="t" :value="t">{{ t }}</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item v-if="compareType === '对比范围'" label="对比范围">
            <div style="display: flex; gap: 8px; width: 100%">
              <el-select v-model="compareTimeType" style="width: 140px">
                <el-option v-for="r in IFORM_STAT_RANGES" :key="r" :label="r" :value="r" />
              </el-select>
              <el-select
                v-model="compareVersion" multiple filterable style="flex: 1"
                placeholder="可多选，最新在建版本往前滚动三年">
                <el-option v-for="opt in compareCandidates" :key="opt" :label="opt" :value="opt" />
              </el-select>
            </div>
          </el-form-item>
          <el-form-item v-else-if="compareType !== '不对比'" label="对比范围">
            <el-select
              v-model="compareVersion" multiple filterable style="width: 100%"
              :disabled="compareLocked"
              :placeholder="compareLocked ? '默认值自动计算' : '可多选'">
              <el-option v-for="opt in compareCandidates" :key="opt" :label="opt" :value="opt" />
            </el-select>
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
.metric-line { color: #64748b; font-size: 0.85rem; margin-bottom: 12px; }
.actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 8px; }
</style>
