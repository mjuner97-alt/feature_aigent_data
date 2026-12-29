<script setup lang="ts">
import { detectBindings, mappedParams, isArrayType, normalizeTimeSlots, TIME_TYPES } from '../../../frontend-pm/src/qform/mapping';
import { listDimensionKeys } from '../api/dimensionKey';
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import type { QFormFeatureParam, QFormMetricScript, QFormModuleConfig } from '../types/qform';
import { QFORM_SLOT_KEYS, QFORM_SLOT_LABELS, type QFormSlotKey } from '../types/qform';
import { createModule, deleteModule, listModules, updateModule } from '../api/qform';
import { getEntry, listAllEnabledEntries } from '../api/scriptRegistry';
import type { ParamSchemaItem, ScriptRegistryListItem } from '../types/scriptRegistry';
import { listSkillRouting } from '../api/skillRouting';

interface ScriptDraft extends QFormMetricScript {
  scriptId: string;
  label: string;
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

const recognizing = ref(false);
const dimensionLabels = ref<Record<string, string>>({});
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

async function recognize(scriptId: string) {
  if (!scriptId || recognizing.value) return;
  recognizing.value = true;
  try {
    const registry = scripts.value.find(s => s.scriptId === scriptId);
    if (!registry) throw new Error('找不到已启用的脚本 ' + scriptId);
    const raw = registry.paramsSchema || (await getEntry(registry.id)).paramsSchema;
    const schema = JSON.parse(raw || '[]') as ParamSchemaItem[];
    if (!schema.length) throw new Error('脚本未声明参数，请检查 params_schema');
    const mapping: Record<string, string> = {};
    for (let page = 1; ; page++) {
      const result = await listSkillRouting(undefined, true, false, page, 100);
      for (const item of result.items) {
        if (item.scriptId !== scriptId) continue;
        for (const [param, key] of Object.entries(item.paramMapping ?? {})) {
          if (mapping[param] && mapping[param] !== key) {
            throw new Error(scriptId + ' 的参数 ' + param + ' 在多个启用技能中的维度配置冲突');
          }
          mapping[param] = key;
        }
      }
      if (!result.items.length || page * 100 >= result.total) break;
    }
    // 脚本可声明默认维度，启用的 Skill 显式映射始终优先。
    for (const item of schema) {
      if (item.dimensionKey && !mapping[item.name]) mapping[item.name] = item.dimensionKey;
    }
    const binding = detectBindings(schema, mapping);
    paramOptionsByScript.value[scriptId] = schema.map(i => i.name);
    const old = scriptDrafts.value.find(s => s.scriptId === scriptId);
    const draft: ScriptDraft = {
      scriptId, label: old?.label || registry.name || scriptId, ...binding,
      capabilities: {
        byDate: false, byHalfYear: false, ...old?.capabilities,
        drillToPerson: Object.values(binding.dimensionKeys).some(k => ['perNo', 'perName'].includes(k)),
      },
      featureParams: [],
    };
    const labels = Object.fromEntries(featureDrafts.value.map(f => [f.param, f.label]));
    detachFeatures(scriptId);
    if (old) Object.assign(old, draft);
    else scriptDrafts.value.push(draft);
    const used = mappedParams(draft.slotMapping);
    for (const { name, enum: choices, description } of schema) {
      if (used.has(name) || (!mapping[name] && !dimensionLabels.value[name])) continue;
      if (!featureDrafts.value.some(f => f.param === name)) {
        featureDrafts.value.push({param: name, label: labels[name] || dimensionLabels.value[binding.dimensionKeys[name]] || (description?.length <= 12 ? description : name),
          control: '单选下拉', appliesTo: [scriptId], options: Array.isArray(choices) ? choices : []});
      }
    }
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '识别脚本参数失败');
  } finally {
    recognizing.value = false;
  }
}

function detachFeatures(id: string) {
  featureDrafts.value = featureDrafts.value.filter(f => {
    if (!f.appliesTo.includes(id)) return true;
    f.appliesTo = f.appliesTo.filter(x => x !== id);
    return f.appliesTo.length > 0;
  });
}

function removeScript(scriptId: string) {
  detachFeatures(scriptId);
  scriptDrafts.value = scriptDrafts.value.filter(s => s.scriptId !== scriptId);
}

function targets(param: string) {
  return scriptDrafts.value.filter(s => paramOptionsByScript.value[s.scriptId]?.includes(param)
    && !mappedParams(s.slotMapping).has(param));
}

const availableFeatures = computed(() => [...new Set(scriptDrafts.value.flatMap(s =>
  paramOptionsByScript.value[s.scriptId] ?? []))].filter(p => targets(p).length));

function addFeature() {
  featureDrafts.value.push({param: '', label: '', control: '单选下拉', appliesTo: [], options: []});
}

function fmtMapping(v: Record<string, string>) {
  return Object.entries(v).map(([dim, p]) => dim + ' → ' + p).join('，');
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

async function openEdit(row: QFormModuleConfig) {
  editingId.value = row.id;
  form.value = { moduleKey: row.moduleKey, title: row.title, enabled: row.enabled };
  const scriptsParsed = (() => {
    try { return JSON.parse(row.metricScripts || '[]') as QFormMetricScript[]; }
    catch { return [] as QFormMetricScript[]; }
  })();
  scriptDrafts.value = scriptsParsed.map(s => ({
    ...s,
    scriptId: s.scriptId,
    label: s.label || s.scriptId,
    slotMapping: normalizeTimeSlots(s.slotMapping || {}),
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
  await loadScripts();
  try {
    await Promise.all(scriptDrafts.value.map(async d => {
      const entry = scripts.value.find(s => s.scriptId === d.scriptId);
      if (!entry) return;
      const raw = entry.paramsSchema || (await getEntry(entry.id)).paramsSchema;
      paramOptionsByScript.value[d.scriptId] = (JSON.parse(raw || '[]') as ParamSchemaItem[]).map(i => i.name);
    }));
  } catch { ElMessage.error('获取脚本参数失败，请重试'); return; }
  dialogVisible.value = true;
}

async function save() {
  if (!form.value.moduleKey.trim()) { ElMessage.warning('请填写模块标识'); return; }
  if (!form.value.title.trim()) { ElMessage.warning('请填写模块名称'); return; }
  if (scriptDrafts.value.length === 0) { ElMessage.warning('至少配置一个指标脚本'); return; }
  for (const d of scriptDrafts.value) {
    const { timeValue, timeType } = d.slotMapping;
    if (!timeValue || (typeof timeValue === 'object' ? !TIME_TYPES.some(t => timeValue[t]) : !timeType)) {
      ElMessage.warning(`「${d.label}」未识别时间范围，请检查脚本直接执行配置后重识别`);
      return;
    }
  }
  for (const fp of featureDrafts.value) {
    if (!fp.param.trim()) { ElMessage.warning('特色化参数缺少参数名'); return; }
    const matched = targets(fp.param);
    if (matched.length && matched.every(s => !s.dimensionKeys) && fp.options.length) continue;
    if (!matched.length) { ElMessage.warning('请检查特色化参数 ' + fp.param + ' 是否已被映射'); return; }
    const keys = new Set(matched.map(s => s.dimensionKeys?.[fp.param] || fp.param));
    if (keys.size > 1) { ElMessage.warning(fp.param + ' 在不同脚本绑定了不同维度，请拆分模块'); return; }
    fp.appliesTo = matched.map(s => s.scriptId);
    if (matched.some(s => s.dimensionKeys)) {
      fp.control = isArrayType(matched[0].paramTypes?.[fp.param]) ? '多选下拉' : '单选下拉';
      // 保留脚本提供的备选枚举，运行时优先读取维度字典。
    }
  }
  saving.value = true;
  try {
    const input = {
      moduleKey: form.value.moduleKey.trim(),
      title: form.value.title.trim(),
      metricScripts: JSON.stringify(scriptDrafts.value.map(d => ({
        dimensionKeys: d.dimensionKeys, paramTypes: d.paramTypes,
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
  try {
    const keys = await listDimensionKeys();
    dimensionLabels.value = Object.fromEntries(keys.filter(k => k.enabled).map(k => [k.key, k.label]));
  } catch { ElMessage.warning('维度字典加载失败，请刷新后重试'); }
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

    <el-dialog v-model="dialogVisible" :title="editingId == null ? '新增问数模块' : '编辑问数模块'" width="min(1220px, 96vw)">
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

        <el-divider content-position="left">指标脚本（多选，按直接执行配置和脚本参数自动识别）</el-divider>
        <el-form-item label="添加脚本">
          <el-select style="width: 360px" filterable :disabled="recognizing" value="" placeholder="选择已启用脚本" @change="(v: string) => recognize(v)">
            <el-option v-for="s in scriptOptions" :key="s.scriptId" :label="s.label" :value="s.scriptId" />
          </el-select>
        </el-form-item>
        <el-table :data="scriptDrafts" border size="small">
          <el-table-column prop="scriptId" label="脚本" width="165" />
          <!-- 展示名 (2026/12/28): 弹窗指标名称/摘要气泡用, 默认取脚本名可手动改 -->
          <el-table-column label="展示名" width="180">
            <template #default="{ row }">
              <el-input v-model="row.label" size="small" placeholder="弹窗显示的指标名" />
            </template>
          </el-table-column>
          <el-table-column v-for="slot in QFORM_SLOT_KEYS" :key="slot" :label="QFORM_SLOT_LABELS[slot as QFormSlotKey]" min-width="140">
            <template #default="{ row }">
              <div v-if="slot === 'timeValue'" style="line-height: 1.6">
                <template v-if="typeof row.slotMapping.timeValue === 'object'">
                  <div v-for="t in TIME_TYPES.filter(t => row.slotMapping.timeValue[t])" :key="t">
                    {{ t }} → {{ row.slotMapping.timeValue[t] }}
                  </div>
                </template>
                <span v-else>{{ row.slotMapping.timeValue || '未识别' }}</span>
              </div>
              <div v-else-if="typeof row.slotMapping[slot] === 'object'" style="line-height: 1.6">
                {{ fmtMapping(row.slotMapping[slot]) }}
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
          <el-table-column label="操作" fixed="right" width="118">
            <template #default="{ row }">
              <el-button link size="small" @click="recognize(row.scriptId)">重识别</el-button>
              <el-button link type="danger" size="small" @click="removeScript(row.scriptId)">移除</el-button>
            </template>
          </el-table-column>
        </el-table>

        <el-divider content-position="left">特色化参数</el-divider>
        <el-button size="small" @click="addFeature">添加参数</el-button>
        <el-table v-if="featureDrafts.length > 0" :data="featureDrafts" border size="small" style="margin-top: 8px">
          <el-table-column label="参数名" width="150">
            <template #default="{ row }">
              <el-select v-model="row.param" filterable size="small" @change="row.label = row.param">
                <el-option v-for="p in availableFeatures" :key="p" :value="p" :label="p" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="展示名">
            <template #default="{ row }">
              <el-input v-model="row.label" size="small" />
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
        <el-button type="primary" :loading="saving || recognizing" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { background: #fff; border-radius: 8px; padding: 16px; }
.toolbar { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.toolbar h3 { margin: 0; color: #0f172a; }
</style>
