<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import PptListFilterBar from './PptListFilterBar.vue';
import PptInlineIgnoreRules from './PptInlineIgnoreRules.vue';
import {
  listPptMaterialIgnoreRules, listPptMaterialTypes, listPptReportDepartments, listPptScopedDepartmentSettings,
  searchPptDirectoryPeople, updatePptScopedDepartmentSettings,
  type PptMaterialIgnoreRule, type PptPerson, type PptScopedDepartmentSettings,
} from '../../api/pptAnomaly';

const props = defineProps<{ canManageAllConfigurations: boolean }>();
const emit = defineEmits<{ changed: [] }>();
const departments = ref<string[]>([]);
const editableDepartments = ref<string[]>([]);
const pendingKeywordHandlers = ref(new Map<string, boolean>());
const department = ref('');
const typeFilter = defineModel<string>('materialType', { default: '' });
const typeOptions = ref<string[]>([]);
const scopedSettings = ref<PptScopedDepartmentSettings[]>([]);
type DepartmentRow = {
  name: string;
  materialType: string;
  people: Pick<PptPerson, 'userId' | 'name'>[];
  keywordHandlers: boolean;
};
const rowKey = (row: DepartmentRow) => JSON.stringify([row.name, row.materialType]);
const loading = ref(true);
const loadError = ref('');
const deleting = ref(false);
const visibleDepartments = computed(() => {
  return scopedSettings.value.map(row => ({
    name: row.department, materialType: row.materialType, people: row.supervisors,
    keywordHandlers: row.keywordHandlers,
  })).filter(row =>
    (!department.value || department.value === row.name) && (!typeFilter.value || typeFilter.value === row.materialType));
});

const editorOpen = ref(false);
const editing = ref(false);
const selectedDepartment = ref('');
const selectedType = ref('');
const selected = ref<string[]>([]);
const choices = ref(new Map<string, PptPerson>());
const results = ref<PptPerson[]>([]);
const searching = ref(false);
const searchError = ref('');
const saving = ref(false);
const saveError = ref('');
let searchId = 0;

const custom = ref(false);
const initialRules = ref('[]');
const draftRules = ref<PptMaterialIgnoreRule[]>([]);
const ruleEditor = ref<InstanceType<typeof PptInlineIgnoreRules>>();
const rulesChanged = computed(() => JSON.stringify(draftRules.value) !== initialRules.value);
const hasDepartmentRules = computed(() => custom.value || rulesChanged.value);
const ruleStatus = computed(() => {
  if (!hasDepartmentRules.value) return { label: '沿用材料类型', type: 'info' as const };
  if (draftRules.value.length) return { label: '部门自定义', type: 'primary' as const };
  return { label: rulesChanged.value ? '待清空部门规则' : '部门规则已清空', type: 'warning' as const };
});
const ruleEmptyText = computed(() => {
  if (!selectedDepartment.value || !selectedType.value) return '选择材料类型和部门后可配置忽略规则。';
  if (!hasDepartmentRules.value) return '当前材料类型暂无忽略规则。';
  return rulesChanged.value ? '保存后，该部门处理此类材料时将不应用任何忽略规则。'
    : '该部门处理此类材料时，不应用任何忽略规则。';
});
const ruleState = ref<'ready' | 'loading' | 'failed'>('ready');
const editorLoading = ref(false);
let editorRequest = 0;
let sourceRequest = 0;
const rulesEditable = computed(() => !!selectedDepartment.value && !!selectedType.value
  && canMaintain(selectedDepartment.value) && !saving.value);

const personOptions = computed(() => {
  const people = new Map(results.value.map(person => [person.userId, person]));
  for (const id of selected.value) {
    const person = choices.value.get(id);
    if (person) people.set(id, person);
  }
  return [...people.values()];
});

function personLabel(person: Pick<PptPerson, 'userId' | 'name'>) {
  return person.name && person.name !== person.userId ? `${person.name}（${person.userId}）` : person.userId;
}

function canMaintain(name: string) {
  return props.canManageAllConfigurations || editableDepartments.value.includes(name);
}

async function load() {
  loading.value = true;
  loadError.value = '';
  try {
    const [options, types, scoped] = await Promise.all([
      listPptReportDepartments(),
      listPptMaterialTypes(), listPptScopedDepartmentSettings(),
    ]);
    typeOptions.value = types.map(item => item.name);
    scopedSettings.value = scoped;
    departments.value = [...new Set([
      ...options.map(item => item.name), ...scoped.map(row => row.department),
    ])].sort();
    editableDepartments.value = options.filter(item => item.editable).map(item => item.name);
  } catch (cause) {
    loadError.value = cause instanceof Error ? cause.message : '部门配置加载失败';
  } finally {
    loading.value = false;
  }
}

function openEditor(row?: DepartmentRow) {
  editing.value = !!row;
  selectedDepartment.value = row?.name ?? (editableDepartments.value.includes(department.value) ? department.value : '');
  selectedType.value = row?.materialType ?? (typeFilter.value || '');
  editorOpen.value = true;
  void loadEditor();
}

async function loadEditor() {
  const request = ++editorRequest;
  sourceRequest++;
  searchId++;
  selected.value = [];
  choices.value.clear();
  results.value = [];
  searching.value = false;
  searchError.value = '';
  saveError.value = '';
  initialRules.value = '[]';
  draftRules.value = [];
  custom.value = false;
  ruleState.value = 'ready';
  const name = selectedDepartment.value;
  const type = selectedType.value;
  editorLoading.value = !!name && !!type;
  if (!editorLoading.value) return;
  const scoped = scopedSettings.value.find(row => row.department === name && row.materialType === type);
  const people = scoped?.supervisors.map(person => ({ ...person, department: person.depts[0] || '' })) ?? [];
  selected.value = people.map(person => person.userId);
  for (const person of people) choices.value.set(person.userId, person);
  custom.value = scoped?.ignoreSettings.custom ?? false;
  draftRules.value = scoped?.ignoreSettings.rules.map(rule => ({ ...rule })) ?? [];
  if (custom.value) initialRules.value = JSON.stringify(draftRules.value);
  else await loadMaterialRules();
  if (request === editorRequest) editorLoading.value = false;
}

async function loadMaterialRules() {
  const request = ++sourceRequest;
  ruleState.value = 'loading';
  try {
    const rules = await listPptMaterialIgnoreRules(selectedType.value);
    if (request !== sourceRequest) return;
    draftRules.value = rules.map(rule => ({ ...rule }));
    initialRules.value = JSON.stringify(draftRules.value);
    ruleState.value = 'ready';
  } catch {
    if (request === sourceRequest) ruleState.value = 'failed';
  }
}

async function search(keyword: string) {
  const id = ++searchId;
  const term = keyword.trim();
  results.value = [];
  searchError.value = '';
  searching.value = Boolean(term);
  if (!term) return;
  try {
    const people = await searchPptDirectoryPeople(term);
    if (id !== searchId) return;
    people.forEach(person => choices.value.set(person.userId, person));
    results.value = people;
  } catch {
    if (id === searchId) searchError.value = '人员搜索失败，请重试';
  } finally {
    if (id === searchId) searching.value = false;
  }
}

async function save() {
  const name = selectedDepartment.value;
  const type = selectedType.value;
  if (!name || !type || !rulesEditable.value || editorLoading.value || ruleState.value === 'loading') return;
  const customRules = hasDepartmentRules.value;
  const rules = customRules ? ruleEditor.value?.prepareSave() : [];
  if (!rules) return;
  saving.value = true;
  saveError.value = '';
  try {
    const ignoreSettings = { custom: customRules, rules };
    await updatePptScopedDepartmentSettings(name, type, { supervisorIds: selected.value, ignoreSettings });
    editorOpen.value = false;
    emit('changed');
    await load();
    ElMessage.success('部门配置已保存');
  } catch (cause) {
    saveError.value = cause instanceof Error ? cause.message : '部门配置保存失败';
  } finally {
    saving.value = false;
  }
}

async function toggleKeywordHandlers(row: DepartmentRow, enabled: boolean) {
  const { name, materialType } = row;
  const key = rowKey(row);
  if (pendingKeywordHandlers.value.has(key)) return;
  pendingKeywordHandlers.value.set(key, enabled);
  try {
    await updatePptScopedDepartmentSettings(name, materialType, { enabled });
    const saved = scopedSettings.value.find(item => item.department === name && item.materialType === materialType);
    if (saved) saved.keywordHandlers = enabled;
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '关键字经办人开关保存失败');
  } finally {
    pendingKeywordHandlers.value.delete(key);
  }
}

async function remove({ name, materialType }: DepartmentRow) {
  if (deleting.value) return;
  deleting.value = true;
  try {
    const message = `删除「${materialType} · ${name}」的部门配置？`;
    await ElMessageBox.confirm(message, '删除部门配置', {
      type: 'warning', customClass: 'ppt-confirm-box', confirmButtonText: '删除', cancelButtonText: '取消',
    });
    await updatePptScopedDepartmentSettings(name, materialType);
    emit('changed');
    await load();
    ElMessage.success('部门配置已删除');
  } catch (cause) {
    if (cause !== 'cancel' && cause !== 'close') {
      ElMessage.error(cause instanceof Error ? cause.message : '部门配置删除失败');
      await load();
    }
  } finally {
    deleting.value = false;
  }
}

onMounted(load);
</script>

<template>
  <section v-loading="loading" class="supervisor-settings">
    <PptListFilterBar>
      <template #leading><p class="supervisor-note">待反馈通知和逾期提醒邮件会抄送组织督办人。</p></template>
      <el-select v-model="typeFilter" filterable clearable aria-label="筛选材料类型"
        placeholder="全部材料类型" class="ppt-filter-select" :disabled="loading || !!loadError">
        <el-option v-for="name in typeOptions" :key="name" :label="name" :value="name" />
      </el-select>
      <el-select v-model="department" filterable clearable aria-label="筛选部门"
        placeholder="全部部门" class="ppt-filter-select" :disabled="loading || !!loadError">
        <el-option v-for="name in departments" :key="name" :label="name" :value="name" />
      </el-select>
      <el-button v-if="editableDepartments.length" type="primary" :disabled="loading || !!loadError || deleting" @click="openEditor()">
        新增
      </el-button>
    </PptListFilterBar>
    <el-alert v-if="loadError" :title="loadError" type="error" :closable="false">
      <el-button link type="primary" @click="load">重新加载</el-button>
    </el-alert>
    <el-table v-else :data="visibleDepartments" :row-key="rowKey" empty-text="暂无部门配置">
      <el-table-column label="材料类型" min-width="140">
        <template #default="{ row }">{{ row.materialType }}</template>
      </el-table-column>
      <el-table-column label="部门" min-width="150">
        <template #default="{ row }">{{ row.name || '未配置' }}</template>
      </el-table-column>
      <el-table-column label="组织督办人（统一认证号）" min-width="260">
        <template #default="{ row }">
          <div v-if="row.people.length" class="supervisor-people">
            <el-tag v-for="person in row.people" :key="person.userId">{{ personLabel(person) }}</el-tag>
          </div>
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
      <el-table-column label="关键字经办人" width="145">
        <template #default="{ row }">
          <el-switch v-if="row.name" :model-value="pendingKeywordHandlers.get(rowKey(row)) ?? row.keywordHandlers"
            :aria-label="`${row.name}关键字经办人`" :loading="pendingKeywordHandlers.has(rowKey(row))"
            :disabled="!canMaintain(row.name) || deleting"
            @change="toggleKeywordHandlers(row, $event === true)" />
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <div v-if="canMaintain(row.name)" class="supervisor-actions">
            <el-button v-if="row.name" link type="primary" :disabled="deleting || pendingKeywordHandlers.has(rowKey(row))"
              @click="openEditor(row)">编辑</el-button>
            <el-button link type="danger" :disabled="deleting || pendingKeywordHandlers.has(rowKey(row))"
              @click="remove(row)">删除</el-button>
          </div>
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="editorOpen" class="ppt-dialog department-settings-dialog"
      :title="editing ? '编辑部门配置' : '新增部门配置'" width="min(760px, 94vw)" append-to-body destroy-on-close
      :show-close="!saving" :close-on-click-modal="false" :close-on-press-escape="!saving"
      @closed="editorRequest++; sourceRequest++; searchId++">
      <el-form id="ppt-department-settings-form" label-position="top" :disabled="saving" @submit.prevent="save">
        <el-alert v-if="saveError" :title="saveError" type="error" :closable="false" />
        <el-form-item label="材料类型" required>
          <el-select v-model="selectedType" filterable :disabled="editing" placeholder="请选择材料类型" @change="loadEditor">
            <el-option v-for="name in typeOptions" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-form-item label="部门" required>
          <el-select v-model="selectedDepartment" filterable :disabled="editing" placeholder="选择部门" @change="loadEditor">
            <el-option v-if="editing && !editableDepartments.includes(selectedDepartment)" :value="selectedDepartment" :label="selectedDepartment" />
            <el-option v-for="name in editableDepartments" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-form-item label="组织督办人" :error="searchError">
          <el-select v-model="selected" multiple filterable remote :reserve-keyword="false" :remote-method="search"
            :loading="searching" :disabled="!selectedType || !selectedDepartment || editorLoading || !editableDepartments.includes(selectedDepartment)"
            placeholder="输入姓名或统一认证号搜索">
            <el-option v-for="person in personOptions" :key="person.userId" :value="person.userId" :label="personLabel(person)" />
          </el-select>
        </el-form-item>
        <PptInlineIgnoreRules ref="ruleEditor" v-model="draftRules" :key="JSON.stringify([selectedType, selectedDepartment])"
          :state="ruleState" :readonly="!rulesEditable" :empty-text="ruleEmptyText">
          <template #status>
            <el-tag v-if="selectedDepartment && selectedType" size="small" :type="ruleStatus.type">{{ ruleStatus.label }}</el-tag>
          </template>
          <template #description>
            <small v-if="selectedDepartment && selectedType && ruleState === 'ready' && !hasDepartmentRules">
              修改并保存后，将使用部门自己的规则。
            </small>
          </template>
          <el-button v-if="ruleState === 'failed'" link type="primary" native-type="button"
            :disabled="!rulesEditable" @click="loadMaterialRules">重新加载</el-button>
        </PptInlineIgnoreRules>
      </el-form>
      <template #footer>
        <el-button :disabled="saving" @click="editorOpen = false">取消</el-button>
        <el-button type="primary" form="ppt-department-settings-form" native-type="submit" :loading="saving"
          :disabled="!rulesEditable || editorLoading || ruleState === 'loading'">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.supervisor-settings { display: grid; gap: 14px; }
.supervisor-note { margin: 0; }
.unavailable-action { color: #64748b; }
.supervisor-actions, .supervisor-people { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.supervisor-actions :deep(.el-button) { margin: 0; }
:global(.department-settings-dialog.el-dialog .el-dialog__footer) {
  padding: 12px var(--ppt-dialog-gutter);
  border-top: 1px solid #e3eaf4;
  background: #f5f8fd;
}
</style>
