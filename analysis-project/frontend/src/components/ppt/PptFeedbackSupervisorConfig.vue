<script setup lang="ts">
/** 维护各材料类型下部门的组织督办、忽略规则及云文档反馈地址。 */
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import PptListFilterBar from './PptListFilterBar.vue';
import PptInlineIgnoreRules from './PptInlineIgnoreRules.vue';
import {
  listPptMaterialIgnoreRules, listPptReportDepartments, listPptScopedDepartmentSettings, pptConfigErrorMessage,
  searchPptDirectoryPeople, switchPptSupervisorNotification, updatePptScopedDepartmentSettings,
  type PptMaterialIgnoreRule, type PptPerson, type PptScopedDepartmentSettings,
} from '../../api/pptAnomaly';

const props = defineProps<{
  canManageAllConfigurations: boolean;
  materialTypes: string[];
  materialTypesLoading: boolean;
  feedbackAddressTypes: ReadonlySet<string>;
}>();
const emit = defineEmits<{ changed: [] }>();
const departments = ref<string[]>([]);
const editableDepartments = ref<string[]>([]);
const departmentSwitches = [
  { field: 'supervisorNotification', label: '督办通知' },
  { field: 'keywordHandlers', label: '关键字经办人' },
] as const;
type DepartmentSwitch = typeof departmentSwitches[number];
// 同一行只允许一次保存，避免编辑或删除时覆盖正在提交的开关状态。
const pendingSwitches = ref(new Map<string, { field: DepartmentSwitch['field']; enabled: boolean }>());
const department = ref('');
const typeFilter = defineModel<string>('materialType', { default: '' });
const scopedSettings = ref<PptScopedDepartmentSettings[]>([]);
type DepartmentRow = {
  name: string;
  materialType: string;
  people: Pick<PptPerson, 'userId' | 'name'>[];
  keywordHandlers: boolean;
  supervisorNotification: boolean;
  feedbackUrl?: string | null;
};
const rowKey = (row: DepartmentRow) => JSON.stringify([row.name, row.materialType]);
const loading = ref(true);
const loadError = ref('');
const deleting = ref(false);
const visibleDepartments = computed(() => {
  return scopedSettings.value.map(row => ({
    name: row.department, materialType: row.materialType, people: row.supervisors,
    supervisorNotification: row.supervisorNotification, keywordHandlers: row.keywordHandlers, feedbackUrl: row.feedbackUrl,
  })).filter(row =>
    (!department.value || department.value === row.name) && (!typeFilter.value || typeFilter.value === row.materialType));
});

const editorOpen = ref(false);
const editing = ref(false);
const selectedDepartment = ref('');
const selectedType = ref('');
const feedbackUrl = ref('');
const feedbackAddressEnabled = computed(() => props.feedbackAddressTypes.has(selectedType.value));
const selected = ref<string[]>([]);
const choices = ref(new Map<string, PptPerson>());
const results = ref<PptPerson[]>([]);
const searching = ref(false);
const searchError = ref('');
const saving = ref(false);
const saveError = ref('');
let searchId = 0;

const custom = ref(false);
const materialRules = ref<PptMaterialIgnoreRule[]>([]);
const draftRules = ref<PptMaterialIgnoreRule[]>([]);
const ruleEditor = ref<InstanceType<typeof PptInlineIgnoreRules>>();
const ruleState = ref<'ready' | 'loading' | 'failed'>('ready');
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

/** 将候选人员的姓名和认证号合并为显示文字。 */
function personLabel(person: Pick<PptPerson, 'userId' | 'name'>) {
  return person.name && person.name !== person.userId ? `${person.name}（${person.userId}）` : person.userId;
}

/** 检查当前账号能否维护该部门配置。 */
function canMaintain(name: string) {
  return props.canManageAllConfigurations || editableDepartments.value.includes(name);
}

/** 读取当前筛选条件下的列表数据。 */
async function load() {
  loading.value = true;
  loadError.value = '';
  try {
    const [options, scoped] = await Promise.all([
      listPptReportDepartments(), listPptScopedDepartmentSettings(),
    ]);
    scopedSettings.value = scoped;
    departments.value = [...new Set([
      ...options.map(item => item.name), ...scoped.map(row => row.department),
    ])].sort();
    editableDepartments.value = options.filter(item => item.editable).map(item => item.name);
  } catch {
    loadError.value = '部门配置加载失败，请重试';
  } finally {
    loading.value = false;
  }
}

/** 初始化部门配置编辑器并打开弹窗。 */
function openEditor(row?: DepartmentRow) {
  editing.value = !!row;
  selectedDepartment.value = row?.name ?? (editableDepartments.value.includes(department.value) ? department.value : '');
  selectedType.value = row?.materialType ?? (typeFilter.value || '');
  editorOpen.value = true;
  void loadEditor();
}

/** 加载当前部门与材料类型组合的配置。 */
function loadEditor() {
  sourceRequest++;
  searchId++;
  selected.value = [];
  choices.value.clear();
  results.value = [];
  searching.value = false;
  searchError.value = '';
  saveError.value = '';
  materialRules.value = [];
  ruleState.value = 'ready';
  const name = selectedDepartment.value;
  const type = selectedType.value;
  const scoped = scopedSettings.value.find(row => row.department === name && row.materialType === type);
  feedbackUrl.value = scoped?.feedbackUrl ?? '';
  const people = scoped?.supervisors.map(person => ({ ...person, department: person.depts[0] || '' })) ?? [];
  selected.value = people.map(person => person.userId);
  for (const person of people) choices.value.set(person.userId, person);
  custom.value = scoped?.ignoreSettings.custom ?? false;
  draftRules.value = scoped?.ignoreSettings.rules.map(rule => ({ ...rule })) ?? [];
  if (type) void loadMaterialRules();
}

/** 读取材料类型默认的忽略规则。 */
async function loadMaterialRules() {
  const request = ++sourceRequest;
  ruleState.value = 'loading';
  try {
    const rules = await listPptMaterialIgnoreRules(selectedType.value);
    if (request !== sourceRequest) return;
    materialRules.value = rules;
    ruleState.value = 'ready';
  } catch {
    if (request === sourceRequest) ruleState.value = 'failed';
  }
}

/** 切换是否使用部门自定义的忽略规则。 */
function customizeRules() {
  if (!rulesEditable.value || ruleState.value !== 'ready') return;
  draftRules.value = [];
  custom.value = true;
}

/** 执行当前筛选条件下的查询。 */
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

/** 提交表单内容并在成功后通知父页面。 */
async function save() {
  const name = selectedDepartment.value;
  const type = selectedType.value;
  if (!name || !type || !rulesEditable.value) return;
  const customRules = custom.value;
  const rules = customRules ? ruleEditor.value?.prepareSave() : [];
  if (!rules) return;
  saving.value = true;
  saveError.value = '';
  try {
    const ignoreSettings = { custom: customRules, rules };
    await updatePptScopedDepartmentSettings(name, type,
      { supervisorIds: selected.value, ignoreSettings, feedbackUrl: feedbackAddressEnabled.value ? feedbackUrl.value.trim() : undefined });
    editorOpen.value = false;
    emit('changed');
    await load();
    ElMessage.success('部门配置已保存');
  } catch (cause) {
    saveError.value = pptConfigErrorMessage(cause, '部门配置保存失败，请重试');
  } finally {
    saving.value = false;
  }
}

/** 按材料类型切换部门设置，保存失败时恢复原值。 */
async function toggleDepartmentSwitch(row: DepartmentRow, option: DepartmentSwitch, enabled: boolean) {
  const { name, materialType } = row;
  const key = rowKey(row);
  if (pendingSwitches.value.has(key)) return;
  pendingSwitches.value.set(key, { field: option.field, enabled });
  try {
    if (option.field === 'supervisorNotification') {
      await switchPptSupervisorNotification(name, materialType, enabled);
    } else {
      await updatePptScopedDepartmentSettings(name, materialType, { enabled });
    }
    const saved = scopedSettings.value.find(item => item.department === name && item.materialType === materialType);
    if (saved) saved[option.field] = enabled;
  } catch (cause) {
    ElMessage.warning(pptConfigErrorMessage(cause, option.label + '开关保存失败，请重试'));
  } finally {
    pendingSwitches.value.delete(key);
  }
}

/** 确认后删除选中的配置。 */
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
      ElMessage.warning(pptConfigErrorMessage(cause, '部门配置删除失败，请重试'));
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
      <el-select v-model="typeFilter" filterable clearable aria-label="筛选材料类型"
        placeholder="全部材料类型" class="ppt-filter-select" :disabled="loading || !!loadError" :loading="materialTypesLoading">
        <el-option v-for="name in materialTypes" :key="name" :label="name" :value="name" />
      </el-select>
      <el-select v-model="department" filterable clearable aria-label="筛选部门"
        placeholder="全部部门" class="ppt-filter-select" :disabled="loading || !!loadError">
        <el-option v-for="name in departments" :key="name" :label="name" :value="name" />
      </el-select>
      <el-button v-if="editableDepartments.length" type="primary" :disabled="loading || !!loadError || deleting" @click="openEditor()">
        新增
      </el-button>
    </PptListFilterBar>
    <el-alert v-if="loadError" :title="loadError" type="warning" :closable="false">
      <el-button link type="primary" @click="load">重新加载</el-button>
    </el-alert>
    <el-table v-else :data="visibleDepartments" :row-key="rowKey" empty-text="暂无部门配置">
      <el-table-column label="材料类型" min-width="140">
        <template #default="{ row }">{{ row.materialType }}</template>
      </el-table-column>
      <el-table-column label="部门" min-width="150">
        <template #default="{ row }">{{ row.name || '未配置' }}</template>
      </el-table-column>
      <el-table-column v-if="feedbackAddressTypes.size" label="云文档反馈地址" min-width="180" show-overflow-tooltip>
        <template #default="{ row }">
          {{ feedbackAddressTypes.has(row.materialType) ? (row.feedbackUrl || '未配置') : '—' }}
        </template>
      </el-table-column>
      <el-table-column label="组织督办人（统一认证号）" min-width="260">
        <template #default="{ row }">
          <div v-if="row.people.length" class="supervisor-people">
            <el-tag v-for="person in row.people" :key="person.userId">{{ personLabel(person) }}</el-tag>
          </div>
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
      <el-table-column v-for="option in departmentSwitches" :key="option.field" :label="option.label" width="145">
        <template #default="{ row }">
          <el-switch v-if="row.name" :model-value="pendingSwitches.get(rowKey(row))?.field === option.field
            ? pendingSwitches.get(rowKey(row))?.enabled : row[option.field]"
            size="default" :width="50" inline-prompt active-text="开启" inactive-text="关闭"
            :aria-label="`${row.name}${option.label}`" :loading="pendingSwitches.get(rowKey(row))?.field === option.field"
            :disabled="!canMaintain(row.name) || deleting || pendingSwitches.has(rowKey(row))"
            @change="toggleDepartmentSwitch(row, option, $event === true)" />
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <div v-if="canMaintain(row.name)" class="supervisor-actions">
            <el-button v-if="row.name" link type="primary" :disabled="deleting || pendingSwitches.has(rowKey(row))"
              @click="openEditor(row)">编辑</el-button>
            <el-button link type="danger" :disabled="deleting || pendingSwitches.has(rowKey(row))"
              @click="remove(row)">删除</el-button>
          </div>
          <span v-else class="unavailable-action">—</span>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="editorOpen" class="ppt-dialog department-settings-dialog"
      :title="editing ? '编辑部门配置' : '新增部门配置'" width="min(760px, 94vw)" append-to-body destroy-on-close
      :show-close="!saving" :close-on-click-modal="false" :close-on-press-escape="!saving"
      @closed="sourceRequest++; searchId++">
      <el-form id="ppt-department-settings-form" label-position="top" :disabled="saving" @submit.prevent="save">
        <el-alert v-if="saveError" :title="saveError" type="warning" :closable="false" />
        <el-form-item label="材料类型" required>
          <el-select v-model="selectedType" filterable :disabled="editing" placeholder="请选择材料类型"
            :loading="materialTypesLoading" @change="loadEditor">
            <el-option v-for="name in materialTypes" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-form-item label="部门" required>
          <el-select v-model="selectedDepartment" filterable :disabled="editing" placeholder="选择部门" @change="loadEditor">
            <el-option v-if="editing && !editableDepartments.includes(selectedDepartment)" :value="selectedDepartment" :label="selectedDepartment" />
            <el-option v-for="name in editableDepartments" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="feedbackAddressEnabled && selectedDepartment" label="云文档反馈地址">
          <el-input v-model="feedbackUrl" maxlength="1024" clearable
            placeholder="请输入以 http:// 或 https:// 开头的地址" />
          <small>用于该部门的通知邮件，留空时邮件省略此项。</small>
        </el-form-item>
        <el-form-item label="组织督办人">
          <el-select v-model="selected" multiple filterable remote :reserve-keyword="false" :remote-method="search"
            :loading="searching" :disabled="!selectedType || !selectedDepartment || !editableDepartments.includes(selectedDepartment)"
            placeholder="输入姓名或统一认证号搜索">
            <el-option v-for="person in personOptions" :key="person.userId" :value="person.userId" :label="personLabel(person)" />
          </el-select>
          <el-alert v-if="searchError" :title="searchError" type="warning" :closable="false" />
        </el-form-item>
        <PptInlineIgnoreRules v-if="selectedType" :model-value="materialRules" title="材料类型忽略规则"
          :state="ruleState" readonly empty-text="当前材料类型暂无忽略规则。">
          <template #status>
            <el-tag v-if="selectedDepartment" size="small" :type="custom ? 'primary' : 'info'">
              {{ custom ? '同时应用部门规则' : '沿用材料类型' }}
            </el-tag>
          </template>
          <el-button v-if="ruleState === 'failed'" link type="primary" native-type="button"
            :disabled="saving" @click="loadMaterialRules">重新加载</el-button>
        </PptInlineIgnoreRules>
        <el-button v-if="rulesEditable && ruleState === 'ready' && !custom" class="customize-rules"
          type="primary" plain native-type="button" @click="customizeRules">添加部门自定义规则</el-button>
        <PptInlineIgnoreRules v-if="custom" ref="ruleEditor" v-model="draftRules"
          :key="JSON.stringify([selectedType, selectedDepartment])" title="部门忽略规则" state="ready"
          :readonly="!rulesEditable" empty-text="暂无部门忽略规则，仍应用材料类型忽略规则。" />
      </el-form>
      <template #footer>
        <el-button :disabled="saving" @click="editorOpen = false">取消</el-button>
        <el-button type="primary" form="ppt-department-settings-form" native-type="submit" :loading="saving"
          :disabled="!rulesEditable">保存</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.supervisor-settings { display: grid; gap: 14px; }
.customize-rules { margin: 10px 0 0; }
.unavailable-action { color: #64748b; }
.supervisor-actions, .supervisor-people { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.supervisor-actions :deep(.el-button) { margin: 0; }
:global(.department-settings-dialog.el-dialog .el-dialog__footer) {
  padding: 12px var(--ppt-dialog-gutter);
  border-top: 1px solid #e3eaf4;
  background: #f5f8fd;
}
</style>
