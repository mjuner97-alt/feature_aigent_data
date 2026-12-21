<script setup lang="ts">
/**
 * Python 脚本分析配置页 (iform 弹窗表单方案 §6, 2026/12/15 拍板定稿).
 *
 * 列表展示 iform_form_config 全量配置; 新增/编辑弹窗选脚本 (script_registry 已启用),
 * 按 7 固定槽位配置「启用 + 脚本参数名 + 可选固定值」; 保存期由后端校验
 * param 必须在 params_schema 白名单内。
 */
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import type { IformFormConfig, IformFormSchema, IformSlotSpec } from '../types/iform';
import { IFORM_SLOT_KEYS, IFORM_SLOT_LABELS, type IformSlotKey } from '../types/iform';
import { createConfig, deleteConfig, listConfigs, updateConfig } from '../api/iform';
import { getEntry, listAllEnabledEntries } from '../api/scriptRegistry';
import type { ParamSchemaItem, ScriptRegistryListItem } from '../types/scriptRegistry';

interface SlotDraft { enabled: boolean; param: string; fixed: string }

const loading = ref(false);
const configs = ref<IformFormConfig[]>([]);
const scripts = ref<ScriptRegistryListItem[]>([]);

const dialogVisible = ref(false);
const saving = ref(false);
const editingId = ref<number | null>(null);
const form = ref({ scriptId: '', title: '', enabled: 1 });
const slots = ref<Record<string, SlotDraft>>({});
const paramOptions = ref<string[]>([]);

const scriptOptions = computed(() =>
  scripts.value.map(s => ({ id: s.id, scriptId: s.scriptId, name: s.name, label: `${s.name}（${s.scriptId}）` })));

function blankSlots(): Record<string, SlotDraft> {
  const out: Record<string, SlotDraft> = {};
  for (const key of IFORM_SLOT_KEYS) out[key] = { enabled: false, param: '', fixed: '' };
  return out;
}

async function refresh() {
  loading.value = true;
  try {
    configs.value = await listConfigs();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '获取配置失败');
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

async function onScriptChange() {
  paramOptions.value = [];
  const script = scripts.value.find(s => s.scriptId === form.value.scriptId);
  if (!script) return;
  try {
    const detail = script.paramsSchema
      ? ({ paramsSchema: script.paramsSchema } as never)
      : await getEntry(script.id);
    const schema = JSON.parse(detail.paramsSchema || '[]') as ParamSchemaItem[];
    paramOptions.value = schema.map(item => item.name);
  } catch {
    paramOptions.value = [];
  }
}

function openCreate() {
  editingId.value = null;
  form.value = { scriptId: '', title: '', enabled: 1 };
  slots.value = blankSlots();
  paramOptions.value = [];
  dialogVisible.value = true;
}

async function openEdit(row: IformFormConfig) {
  editingId.value = row.id;
  form.value = { scriptId: row.scriptId, title: row.title, enabled: row.enabled };
  let schema: IformFormSchema = {};
  try {
    schema = JSON.parse(row.formSchema || '{}') as IformFormSchema;
  } catch { /* 旧脏数据按空配置打开 */ }
  const draft = blankSlots();
  for (const key of IFORM_SLOT_KEYS) {
    const spec: IformSlotSpec | undefined = schema[key];
    if (spec) draft[key] = { enabled: spec.enabled === true, param: spec.param || '', fixed: spec.fixed || '' };
  }
  slots.value = draft;
  await loadScripts();
  await onScriptChange();
  dialogVisible.value = true;
}

function buildFormSchema(): string {
  const schema: Record<string, IformSlotSpec> = {};
  for (const key of IFORM_SLOT_KEYS) {
    const d = slots.value[key];
    schema[key] = { enabled: d.enabled, param: d.param || undefined, fixed: d.fixed || undefined };
  }
  return JSON.stringify(schema);
}

async function save() {
  if (!form.value.scriptId) { ElMessage.warning('请选择脚本'); return; }
  if (!form.value.title.trim()) { ElMessage.warning('请填写表单标题'); return; }
  const enabledSlots = IFORM_SLOT_KEYS.filter(k => slots.value[k].enabled);
  if (enabledSlots.length === 0) { ElMessage.warning('至少启用一个槽位'); return; }
  for (const key of enabledSlots) {
    const d = slots.value[key];
    if (!d.param) { ElMessage.warning(`槽位「${IFORM_SLOT_LABELS[key]}」未选参数名`); return; }
    if (d.fixed !== '' && !d.param) return;
  }
  saving.value = true;
  try {
    const input = {
      scriptId: form.value.scriptId,
      title: form.value.title.trim(),
      formSchema: buildFormSchema(),
      enabled: form.value.enabled,
    };
    if (editingId.value == null) {
      await createConfig(input);
    } else {
      await updateConfig(editingId.value, input);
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

async function remove(row: IformFormConfig) {
  try {
    await ElMessageBox.confirm(`确认删除表单「${row.title}」?`, '删除确认', { type: 'warning' });
  } catch { return; }
  try {
    await deleteConfig(row.id);
    ElMessage.success('已删除');
    await refresh();
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '删除失败');
  }
}

async function toggleEnabled(row: IformFormConfig) {
  try {
    await updateConfig(row.id, { scriptId: row.scriptId, title: row.title, formSchema: row.formSchema, enabled: row.enabled });
  } catch (e) {
    row.enabled = row.enabled === 1 ? 0 : 1;
    ElMessage.error(e instanceof Error ? e.message : '切换失败');
  }
}

onMounted(async () => {
  await Promise.all([refresh(), loadScripts()]);
});
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="toolbar">
      <h3>Python 脚本分析配置</h3>
      <el-button type="primary" @click="openCreate">新增表单</el-button>
    </div>

    <el-table :data="configs" border size="small">
      <el-table-column prop="title" label="表单标题" min-width="160" />
      <el-table-column prop="scriptName" label="脚本名称" min-width="140">
        <template #default="{ row }">{{ row.scriptName || row.scriptId }}</template>
      </el-table-column>
      <el-table-column prop="scriptId" label="脚本ID" min-width="140" />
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

    <el-dialog v-model="dialogVisible" :title="editingId == null ? '新增分析表单' : '编辑分析表单'" width="760px">
      <el-form label-width="90px">
        <el-form-item label="脚本">
          <el-select
            v-model="form.scriptId" filterable style="width: 100%"
            placeholder="选择已启用脚本" @change="onScriptChange">
            <el-option v-for="s in scriptOptions" :key="s.scriptId" :label="s.label" :value="s.scriptId" />
          </el-select>
        </el-form-item>
        <el-form-item label="表单标题">
          <el-input v-model="form.title" placeholder="如：整体缺陷密的分析" maxlength="60" />
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" :active-value="1" :inactive-value="0" />
        </el-form-item>

        <el-divider content-position="left">槽位配置（启用后可出现在弹窗表单）</el-divider>
        <el-table :data="IFORM_SLOT_KEYS" border size="small">
          <el-table-column label="槽位" width="110">
            <template #default="{ row }">{{ IFORM_SLOT_LABELS[row as IformSlotKey] }}</template>
          </el-table-column>
          <el-table-column label="启用" width="70">
            <template #default="{ row }">
              <el-switch v-model="slots[row].enabled" />
            </template>
          </el-table-column>
          <el-table-column label="脚本参数名">
            <template #default="{ row }">
              <el-select
                v-show="slots[row].enabled" v-model="slots[row].param"
                filterable allow-create default-first-option style="width: 100%" placeholder="选择或输入参数名">
                <el-option v-for="p in paramOptions" :key="p" :label="p" :value="p" />
              </el-select>
            </template>
          </el-table-column>
          <el-table-column label="固定值（可选）" width="200">
            <template #default="{ row }">
              <el-input
                v-show="slots[row].enabled" v-model="slots[row].fixed"
                placeholder="填了则不出表单、恒传此值" />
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
