<script setup lang="ts">
/**
 * Python 脚本问数配置页 (问数方案 §8.1, 2026/12/21 八项拍板).
 *
 * 模块列表 (qform_module_config) + 编辑弹窗: 指标脚本多选 (script_registry 已启用),
 * 选中即按惯例参数名自动带出 slotMapping (读该脚本 params_schema, 拍板⑤同源直接执行配置),
 * 识别不到的槽位可人工指定; capabilities 能力开关; 特色化参数编辑 (拍板⑥四种控件)。
 * 保存期由后端校验 param 白名单与脚本存在性。
 */
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import type { QFormFeatureParam, QFormMetricScript, QFormModuleConfig } from '../types/qform';
import { QFORM_CAPABILITY_LABELS, QFORM_CONTROLS, QFORM_PERSON_PARAM_CONVENTIONS, QFORM_SLOT_KEYS, QFORM_SLOT_LABELS, type QFormSlotKey } from '../types/qform';
import { createModule, deleteModule, listModules, updateModule } from '../api/qform';
import { getEntry, listAllEnabledEntries } from '../api/scriptRegistry';
import type { ParamSchemaItem, ScriptRegistryListItem } from '../types/scriptRegistry';
import { listSkillRouting } from '../api/skillRouting';

interface ScriptDraft {
  scriptId: string;
  label: string;
  /** 拍板⑬: drillValues 可为按维度映射对象 {统计组: stat_group, ...}, 其余槽位为参数名字符串 */
  slotMapping: Record<string, string | Record<string, string>>;
  capabilities: Record<string, boolean>;
  featureParams: string[];
}

interface FeatureDraft {
  param: string;
  label: string;
  control: string;
  appliesTo: string[];
  options: string[];
}

const loading = ref(false);
const modules = ref<QFormModuleConfig[]>([]);
const scripts = ref<ScriptRegistryListItem[]>([]);

const dialogVisible = ref(false);
const saving = ref(false);
const editingId = ref<number | null>(null);
const form = ref({ moduleKey: '', title: '', enabled: 1 });
const scriptDrafts = ref<ScriptDraft[]>([]);
/** 拍板⑮: 槽位下拉可选 — 每脚本 params_schema 参数名清单 (2026/12/23 内网反馈) */
const paramOptionsByScript = ref<Record<string, string[]>>({});

async function ensureParamOptions(scriptId: string): Promise<string[]> {
  const cached = paramOptionsByScript.value[scriptId];
  if (cached) return cached;
  const names = await paramNamesOf(scriptId);
  paramOptionsByScript.value = { ...paramOptionsByScript.value, [scriptId]: names };
  return names;
}
const featureDrafts = ref<FeatureDraft[]>([]);

const scriptOptions = computed(() =>
  scripts.value.map(s => ({ scriptId: s.scriptId, name: s.name, label: `${s.scriptId}（${s.name}）` })));

async function refresh() {
  loading.value = true;
  try {
    modules.value = await listModules();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '获取模块配置失败');
  } finally {
    loading.value = false;
  }
}

async function loadScripts() {
  try {
    scripts.value = await listAllEnabledEntries();
  } catch {
    scripts.value = [];
  }
}

async function paramNamesOf(scriptId: string): Promise<string[]> {
  const script = scripts.value.find(s => s.scriptId === scriptId);
  if (!script) return [];
  try {
    const detail = script.paramsSchema
      ? ({ paramsSchema: script.paramsSchema } as never)
      : await getEntry(script.id);
    const schema = JSON.parse(detail.paramsSchema || '[]') as ParamSchemaItem[];
    return schema.map(item => item.name);
  } catch {
    return [];
  }
}

/** 惯例参数名自动识别 (方案 §4.1): stat_targets/drill_dim/drill_values/time_type/time_value。 */
function autoDetect(names: string[]): Record<string, string> {
  const conventions: Record<string, string[]> = {
    statDim: ['stat_targets'],
    drillDim: ['drill_dim'],
    drillValues: ['drill_values'],
    timeType: ['time_type'],
    timeValue: ['time_value'],
  };
  const out: Record<string, string> = {};
  for (const [slot, candidates] of Object.entries(conventions)) {
    const hit = candidates.find(c => names.includes(c));
    if (hit) out[slot] = hit;
  }
  return out;
}

// ==================== 拍板⑬ (方案A, 2026/12/23): 直接执行配置 paramMapping 自动转换 ====================
// 参数映射不重复配置: 选脚本时反查 Skill 配置 → 直接执行配置 (skill_routing_metadata.paramMapping,
// param→维度键字典标准维度), 按下表转换成 qform 槽位; 转换不了的维度键自动落特色化参数兜底 (拍板⑥);
// 无直接执行配置/转换不出的槽位回落惯例识别 (方案 §4.1)。词汇全部取维度键字典, 不另起一套。
const DIM_KEY_TO_SLOT: Record<string, string> = { deptName: 'statDim', drillDown: 'drillDim' };
const DRILL_VALUES_DIM_KEY: Record<string, string> = {
  groupName: '统计组', productLine: '产品线', appName: '应用', perNo: '按人',
};
const STANDARD_PERSON_DIM_KEYS = ['perNo', 'perName'];

interface SlotConversion {
  slotMapping: Record<string, string | Record<string, string>>;
  personCapable: boolean;
  featureParams: { param: string; label: string; control: string; appliesTo: string[]; options: string[] }[];
}

function convertDirectExecMapping(
  paramMapping: Record<string, string>,
  schema: ParamSchemaItem[],
): SlotConversion {
  const slotMapping: Record<string, string | Record<string, string>> = {};
  const featureParams: SlotConversion['featureParams'] = [];
  let timeValueTaken = false;
  for (const [param, dimKey] of Object.entries(paramMapping)) {
    const slot = DIM_KEY_TO_SLOT[dimKey];
    if (slot) {
      slotMapping[slot] = param;
      continue;
    }
    if (dimKey === 'versionPlan') {
      if (!('timeValue' in slotMapping)) slotMapping.timeValue = param;
      continue;
    }
    const drillDim = DRILL_VALUES_DIM_KEY[dimKey];
    if (drillDim) {
      const map = (typeof slotMapping.drillValues === 'object' && slotMapping.drillValues)
        ? { ...(slotMapping.drillValues as Record<string, string>) } : {};
      if (!map[drillDim]) {
        map[drillDim] = param;
        slotMapping.drillValues = map;
        continue;
      }
      // 同维度键被第二个参数复用 (如 maxMinValue 型) → 落特色化参数
    }
    featureParams.push({
      param,
      label: param,
      control: schema.find(i => i.name === param)?.type === 'array' ? '多选下拉' : '文本',
      appliesTo: [],
      options: [],
    });
  }
  const personCapable = STANDARD_PERSON_DIM_KEYS.some(k => Object.values(paramMapping).includes(k))
    || schema.some(i => STANDARD_PERSON_DIM_KEYS.includes(i.name));
  return { slotMapping, personCapable, featureParams };
}

async function onScriptAdd(scriptId: string) {
  if (!scriptId || scriptDrafts.value.some(s => s.scriptId === scriptId)) return;
  const registry = scripts.value.find(s => s.scriptId === scriptId);
  const schema: ParamSchemaItem[] = (() => {
    const raw = registry?.paramsSchema;
    if (raw) { try { return JSON.parse(raw) as ParamSchemaItem[]; } catch { /* fallthrough */ } }
    return [];
  })();
  const names = schema.map(i => i.name);
  paramOptionsByScript.value = { ...paramOptionsByScript.value, [scriptId]: names };

  // 反查直接执行配置 (同脚本可能挂多个 skill → 合并 paramMapping, 首见优先)
  let conversion: SlotConversion | null = null;
  try {
    const allItems: { scriptId: string | null; paramMapping: Record<string, string> }[] = [];
    for (let pg = 1; pg <= 5; pg++) {
      const r = await listSkillRouting(undefined, undefined, false, pg, 100);
      allItems.push(...(r.items || []));
      if (!r.items || r.items.length < 100 || allItems.length >= r.total) break;
    }
    const matched = allItems.filter(
      m => m.scriptId === scriptId && m.paramMapping && Object.keys(m.paramMapping).length > 0);
    if (matched.length > 0) {
      const merged: Record<string, string> = {};
      for (const m of matched) {
        for (const [p, k] of Object.entries(m.paramMapping)) {
          if (!merged[p]) merged[p] = k;
        }
      }
      conversion = convertDirectExecMapping(merged, schema);
    }
  } catch { /* 直接执行配置不可得 → 惯例识别兜底 */ }

  // 合成 slotMapping: 转换结果优先, 空槽位由惯例识别兜底 (转换已占用的参数不重复绑定)
  const conv = conversion?.slotMapping ?? {};
  const usedParams = new Set(Object.values(conv).flatMap(v => (typeof v === 'string' ? [v] : Object.values(v))));
  const auto = autoDetect(names);
  const slotMapping: Record<string, string | Record<string, string>> = { ...auto, ...conv };
  for (const slot of QFORM_SLOT_KEYS) {
    if (slotMapping[slot] !== undefined) continue;
    const hit = auto[slot];
    if (hit && !usedParams.has(hit)) slotMapping[slot] = hit;
  }

  // 自动特色化参数: 转换兜底产物, 同名去重, appliesTo 指向本脚本
  const newFeatures = (conversion?.featureParams ?? [])
    .filter(fp => !featureDrafts.value.some(f => f.param === fp.param))
    .map(fp => ({ ...fp, appliesTo: [scriptId] }));
  featureDrafts.value = [...featureDrafts.value, ...newFeatures];

  scriptDrafts.value = [...scriptDrafts.value, {
    scriptId,
    label: registry?.name || scriptId,
    slotMapping,
    // 拍板⑩终版+⑬: 「下钻到人」由标准人名维度键 (直接执行映射/params_schema) 自动识别
    capabilities: {
      drillToPerson: conversion ? conversion.personCapable
        : QFORM_PERSON_PARAM_CONVENTIONS.some(p => names.includes(p)),
      byDate: false,
      byHalfYear: false,
    },
    featureParams: [],
  }];
}

async function refreshScriptParams(scriptId: string) {
  const names = await paramNamesOf(scriptId);
  const auto = autoDetect(names);
  scriptDrafts.value = scriptDrafts.value.map(d => d.scriptId === scriptId
    ? { ...d, slotMapping: { ...auto, ...d.slotMapping } } : d);
}

function removeScript(scriptId: string) {
  scriptDrafts.value = scriptDrafts.value.filter(s => s.scriptId !== scriptId);
}

/** 拍板⑬: drillValues 按维度映射对象的只读展示文案 (统计组→stat_group，产品线→product_line)。 */
function fmtDrillValuesMap(v: unknown): string {
  if (!v || typeof v !== 'object') return '';
  return Object.entries(v as Record<string, string>).map(([dim, p]) => `${dim}→${p}`).join('，');
}

function addFeature() {
  featureDrafts.value = [...featureDrafts.value, {
    param: '', label: '', control: '单选下拉', appliesTo: [], options: [],
  }];
}

function removeFeature(index: number) {
  featureDrafts.value = featureDrafts.value.filter((_, i) => i !== index);
}

function openCreate() {
  editingId.value = null;
  form.value = { moduleKey: '', title: '', enabled: 1 };
  scriptDrafts.value = [];
  featureDrafts.value = [];
  void loadScripts();
  dialogVisible.value = true;
}

function openEdit(row: QFormModuleConfig) {
  editingId.value = row.id;
  form.value = { moduleKey: row.moduleKey, title: row.title, enabled: row.enabled };
  const scriptsParsed = (() => {
    try { return JSON.parse(row.metricScripts || '[]') as QFormMetricScript[]; }
    catch { return [] as QFormMetricScript[]; }
  })();
  scriptDrafts.value = scriptsParsed.map(s => ({
    scriptId: s.scriptId,
    label: s.label || s.scriptId,
    slotMapping: { ...(s.slotMapping || {}) },
    capabilities: { drillToPerson: false, byDate: false, byHalfYear: false, ...(s.capabilities || {}) },
    featureParams: [...(s.featureParams || [])],
  }));
  const featuresParsed = (() => {
    try { return JSON.parse(row.featureParams || '[]') as QFormFeatureParam[]; }
    catch { return [] as QFormFeatureParam[]; }
  })();
  featureDrafts.value = featuresParsed.map(fp => ({
    param: fp.param,
    label: fp.label || '',
    control: fp.control || '单选下拉',
    appliesTo: [...(fp.appliesTo || [])],
    options: [...(fp.options || [])],
  }));
  void loadScripts();
  // 拍板⑮: 存量脚本槽位下拉需要 params_schema 参数选项
  for (const d of scriptDrafts.value) void ensureParamOptions(d.scriptId);

  dialogVisible.value = true;
}

async function save() {
  if (!form.value.moduleKey.trim()) { ElMessage.warning('请填写模块标识'); return; }
  if (!form.value.title.trim()) { ElMessage.warning('请填写模块名称'); return; }
  if (scriptDrafts.value.length === 0) { ElMessage.warning('至少配置一个指标脚本'); return; }
  for (const d of scriptDrafts.value) {
    if (!d.slotMapping.timeType || !d.slotMapping.timeValue) {
      ElMessage.warning(`「${d.label}」时间维度/时间范围槽位未映射参数名`);
      return;
    }
  }
  for (const fp of featureDrafts.value) {
    if (!fp.param.trim()) { ElMessage.warning('特色化参数缺少参数名'); return; }
    if ((fp.control === '单选下拉' || fp.control === '多选下拉') && fp.options.length === 0) {
      ElMessage.warning(`特色化参数「${fp.label || fp.param}」下拉控件需配置选项`);
      return;
    }
  }
  saving.value = true;
  try {
    const input = {
      moduleKey: form.value.moduleKey.trim(),
      title: form.value.title.trim(),
      metricScripts: JSON.stringify(scriptDrafts.value.map(d => ({
        scriptId: d.scriptId,
        label: d.label,
        slotMapping: d.slotMapping,
        capabilities: d.capabilities,
        featureParams: d.featureParams,
      }))),
      featureParams: JSON.stringify(featureDrafts.value.map(fp => ({
        param: fp.param.trim(),
        label: fp.label,
        control: fp.control,
        appliesTo: fp.appliesTo,
        options: fp.options,
      }))),
      enabled: form.value.enabled,
    };
    if (editingId.value == null) {
      await createModule(input);
    } else {
      await updateModule(editingId.value, input);
    }
    ElMessage.success('保存成功');
    dialogVisible.value = false;
    await refresh();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '保存失败');
  } finally {
    saving.value = false;
  }
}

async function remove(row: QFormModuleConfig) {
  try {
    await ElMessageBox.confirm(`确认删除问数模块「${row.title}」?`, '删除确认', { type: 'warning' });
  } catch { return; }
  try {
    await deleteModule(row.id);
    ElMessage.success('已删除');
    await refresh();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '删除失败');
  }
}

async function toggleEnabled(row: QFormModuleConfig) {
  try {
    await updateModule(row.id, {
      moduleKey: row.moduleKey,
      title: row.title,
      metricScripts: row.metricScripts,
      featureParams: row.featureParams,
      enabled: row.enabled,
    });
  } catch (e) {
    row.enabled = row.enabled === 1 ? 0 : 1;
    ElMessage.error(e instanceof Error ? e.message : '切换失败');
  }
}

function metricLabelsOf(row: QFormModuleConfig): string {
  try {
    return (JSON.parse(row.metricScripts || '[]') as QFormMetricScript[])
      .map(s => s.label || s.scriptId).join('、');
  } catch { return ''; }
}

function featureCountOf(row: QFormModuleConfig): number {
  try { return (JSON.parse(row.featureParams || '[]') as QFormFeatureParam[]).length; }
  catch { return 0; }
}

onMounted(async () => {
  await Promise.all([refresh(), loadScripts()]);
});
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="toolbar">
      <h3>Python 脚本问数配置</h3>
      <el-button type="primary" @click="openCreate">新增问数模块</el-button>
    </div>

    <el-table :data="modules" border size="small">
      <el-table-column prop="title" label="模块名称" min-width="140" />
      <el-table-column prop="moduleKey" label="模块标识" min-width="110" />
      <el-table-column label="指标脚本" min-width="220">
        <template #default="{ row }">{{ metricLabelsOf(row) }}</template>
      </el-table-column>
      <el-table-column label="特色化参数" width="100">
        <template #default="{ row }">{{ featureCountOf(row) }} 项</template>
      </el-table-column>
      <el-table-column label="启用" width="70">
        <template #default="{ row }">
          <el-switch :model-value="row.enabled === 1" @change="toggleEnabled(row)" />
        </template>
      </el-table-column>
      <el-table-column prop="createdBy" label="创建人" width="110" />
      <el-table-column prop="updatedAt" label="更新时间" width="160" />
      <el-table-column label="操作" width="130" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editingId == null ? '新增问数模块' : '编辑问数模块'" width="860px">
      <el-form label-width="90px">
        <el-form-item label="模块标识">
          <el-input v-model="form.moduleKey" :disabled="editingId != null"
            placeholder="如 quality（英文标识，唯一）" maxlength="60" style="width: 300px" />
        </el-form-item>
        <el-form-item label="模块名称">
          <el-input v-model="form.title" placeholder="如：质量模块" maxlength="60" style="width: 300px" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" :active-value="1" :inactive-value="0" />
        </el-form-item>

        <el-divider content-position="left">指标脚本（多选，参数映射自动识别自 params_schema）</el-divider>
        <el-form-item label="添加脚本">
          <el-select style="width: 360px" filterable value="" placeholder="选择已启用脚本" @change="(v: string) => onScriptAdd(v)">
            <el-option v-for="s in scriptOptions" :key="s.scriptId" :label="s.label" :value="s.scriptId" />
          </el-select>
        </el-form-item>
        <el-table :data="scriptDrafts" border size="small">
          <el-table-column prop="scriptId" label="脚本" width="170" />
          <el-table-column v-for="slot in QFORM_SLOT_KEYS" :key="slot" :label="QFORM_SLOT_LABELS[slot as QFormSlotKey]" min-width="110">
            <template #default="{ row }">
              <div v-if="slot === 'drillValues' && row.slotMapping.drillValues && typeof row.slotMapping.drillValues === 'object'"
                style="font-size: 0.78rem; color: #475569; line-height: 1.5">
                {{ fmtDrillValuesMap(row.slotMapping.drillValues) }}
                <div style="color: #94a3b8">(拍板⑬ 按维度自动映射)</div>
              </div>
              <el-select
                v-else
                v-model="row.slotMapping[slot as QFormSlotKey]" filterable allow-create default-first-option
                size="small" clearable style="width: 100%" placeholder="自动">
                <!-- 拍板⑮: 下拉可选 = 该脚本 params_schema 参数名 (与分析配置一致) -->
                <el-option v-for="p in (paramOptionsByScript[row.scriptId] || [])" :key="p" :label="p" :value="p" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="能力" width="200">
            <template #default="{ row }">
              <el-checkbox
                v-for="(labelText, cap) in QFORM_CAPABILITY_LABELS" :key="cap"
                v-model="row.capabilities[cap]" :label="labelText" style="margin-right: 4px" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="90">
            <template #default="{ row }">
              <el-button link size="small" @click="refreshScriptParams(row.scriptId)">重识别</el-button>
              <el-button link type="danger" size="small" @click="removeScript(row.scriptId)">移除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <el-divider content-position="left">特色化参数</el-divider>
        <el-button size="small" @click="addFeature">添加参数</el-button>
        <el-table v-if="featureDrafts.length > 0" :data="featureDrafts" border size="small" style="margin-top: 8px">
          <el-table-column label="参数名" width="150">
            <template #default="{ row }">
              <el-input v-model="row.param" size="small" placeholder="如 stat_date" />
            </template>
          </el-table-column>
          <el-table-column label="展示名" width="130">
            <template #default="{ row }">
              <el-input v-model="row.label" size="small" />
            </template>
          </el-table-column>
          <el-table-column label="控件" width="110">
            <template #default="{ row }">
              <el-select v-model="row.control" size="small">
                <el-option v-for="c in QFORM_CONTROLS" :key="c" :label="c" :value="c" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="适用指标（空=全部）" min-width="160">
            <template #default="{ row }">
              <el-select v-model="row.appliesTo" multiple size="small" style="width: 100%">
                <el-option v-for="d in scriptDrafts" :key="d.scriptId"
                  :label="d.label" :value="d.scriptId" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="选项（下拉控件，逗号分隔）" min-width="200">
            <template #default="{ row }">
              <el-input
                v-model="row.optionsText" size="small"
                :model-value="row.options.join(',')"
                @update:model-value="(v: string) => row.options = v.split(/[,，]/).map((s: string) => s.trim()).filter(Boolean)"
                placeholder="选项1,选项2（文本/日期控件留空）" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="70">
            <template #default="{ $index }">
              <el-button link type="danger" size="small" @click="removeFeature($index)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { background: #fff; border-radius: 8px; padding: 16px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.toolbar h3 { margin: 0; color: #0f172a; }
</style>
