<script setup lang="ts">
/** 维护各部门的报告通知主送与抄送设置。 */
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import { deletePptReportRecipients, listPptReportConfigurations, listPptReportDepartments, pptConfigErrorMessage, savePptReportRecipients, searchPptReportPeople,
  type PptReportConfiguration, type PptReportRecipients } from '../../api/pptAnomaly';
import PptListFilterBar from './PptListFilterBar.vue';
import PptPeoplePreview from './PptPeoplePreview.vue';
import MailRecipientDialog from '../MailRecipientDialog.vue';

defineProps<{ materialTypes: string[]; materialTypesLoading: boolean }>();

const rows = ref<PptReportConfiguration[]>([]);
const department = ref('');
const materialType = defineModel<string>('materialType', { default: '' });
const departments = ref<Awaited<ReturnType<typeof listPptReportDepartments>>>([]);
const adding = ref(false);
const newTypes = ref<string[]>([]);
const newDepartment = ref('');
const editedTypes = ref<string[]>([]);
const configuredTypes = (row: PptReportConfiguration) => row.materialTypes ?? (row.materialType ? [row.materialType] : []);
const visibleRows = computed(() => rows.value.filter(row =>
  (!department.value || row.department === department.value)
  && (!materialType.value || configuredTypes(row).includes(materialType.value))));
const departmentOptions = computed(() => [...new Set([
  ...departments.value.map(row => row.name), ...rows.value.map(row => row.department),
])].sort());
const rowKey = (row: PptReportConfiguration) => JSON.stringify([row.department, row.materialType]);
const loading = ref(false);
const editing = ref(false);
const editingRow = ref<PptReportConfiguration>();
const saving = ref(false);
const error = ref('');
const saveError = ref('');
const groups = { to: '默认收件人', cc: '默认抄送人' } as const;
/** 将报告收件人认证号与显示名称对应起来。 */
function recipientPeople(row: PptReportConfiguration, group: keyof typeof groups) {
  return row.recipients[group].map(userId => ({ userId, name: row.recipients.names[userId] || userId }));
}

/** 读取当前筛选条件下的列表数据。 */
async function load() {
  loading.value = true;
  error.value = '';
  try {
    const [configurations, options] = await Promise.all([
      listPptReportConfigurations(), listPptReportDepartments(),
    ]);
    rows.value = configurations;
    departments.value = options;
  } catch {
    error.value = '报告通知配置加载失败，请重试';
  } finally {
    loading.value = false;
  }
}

/** 载入选中记录后打开编辑弹窗。 */
function edit(row: PptReportConfiguration) {
  editingRow.value = row;
  editedTypes.value = [...configuredTypes(row)];
  saveError.value = '';
  editing.value = true;
}

/** 初始化新增报告通知配置表单。 */
function add() {
  newTypes.value = materialType.value ? [materialType.value] : [];
  newDepartment.value = departments.value.some(row => row.editable && row.name === department.value) ? department.value : '';
  adding.value = true;
}

/** 为指定的材料类型与部门创建新的维护草稿。 */
function editNew() {
  if (!newTypes.value.length || !departments.value.some(row => row.editable && row.name === newDepartment.value)) return;
  const existing = rows.value.find(row => row.department === newDepartment.value
    && newTypes.value.length === 1 && configuredTypes(row).includes(newTypes.value[0]));
  if (!existing && rows.value.some(row => row.department === newDepartment.value
    && configuredTypes(row).some(type => newTypes.value.includes(type)))) {
    ElMessage.warning('所选材料类型已有该部门的报告通知配置，请编辑已有配置');
    return;
  }
  adding.value = false;
  edit(existing ?? {
    department: newDepartment.value, materialType: '', materialTypes: newTypes.value, editable: true,
    recipients: { to: [], cc: [], names: {} },
  });
}

/** 提交表单内容并在成功后通知父页面。 */
async function save(value: PptReportRecipients) {
  const row = editingRow.value;
  if (!row?.editable || saving.value) return;
  if (!editedTypes.value.length) {
    saveError.value = '请选择至少一种材料类型';
    return;
  }
  saving.value = true;
  saveError.value = '';
  try {
    await savePptReportRecipients(row.department, row.materialType, value, editedTypes.value);
    await load();
    editing.value = false;
    ElMessage.success('报告通知配置已保存');
  } catch (failure) {
    saveError.value = pptConfigErrorMessage(failure, '报告通知配置保存失败，请重试');
  } finally {
    saving.value = false;
  }
}

/** 确认后删除选中的配置。 */
async function remove(row: PptReportConfiguration) {
  if (!row.materialType || !row.editable) return;
  try {
    await ElMessageBox.confirm(`删除「${configuredTypes(row).join('、')} · ${row.department}」的通知配置？`,
      '删除报告通知配置', { type: 'warning' });
    await deletePptReportRecipients(row.department, row.materialType);
    await load();
    ElMessage.success('报告通知配置已删除');
  } catch (failure) {
    if (failure !== 'cancel' && failure !== 'close') {
      ElMessage.warning(pptConfigErrorMessage(failure, '报告通知配置删除失败，请重试'));
    }
  }
}

/** 按输入查询可选人员并更新选择列表。 */
function searchPeople(keyword: string) {
  return editingRow.value ? searchPptReportPeople(editingRow.value.department, keyword) : Promise.resolve([]);
}

onMounted(load);
</script>

<template>
  <section class="report-config" v-loading="loading">
    <PptListFilterBar>
      <el-select v-model="materialType" filterable clearable aria-label="筛选材料类型"
        placeholder="全部材料类型" class="ppt-filter-select" :loading="materialTypesLoading">
        <el-option v-for="name in materialTypes" :key="name" :label="name" :value="name" />
      </el-select>
      <el-select v-model="department" filterable clearable aria-label="筛选部门"
        placeholder="全部部门" class="ppt-filter-select">
        <el-option v-for="name in departmentOptions" :key="name" :label="name" :value="name" />
      </el-select>
      <el-button v-if="departments.some(row => row.editable)" type="primary" @click="add">新增</el-button>
    </PptListFilterBar>
    <el-alert v-if="error" type="warning" :title="error" :closable="false">
      <el-button link type="primary" @click="load">重试</el-button>
    </el-alert>
    <el-table v-else :data="visibleRows" :row-key="rowKey" empty-text="暂无报告通知配置">
      <el-table-column label="材料类型" min-width="140">
        <template #default="{ row }">{{ configuredTypes(row).join('、') }}</template>
      </el-table-column>
      <el-table-column prop="department" label="部门" min-width="140" show-overflow-tooltip />
      <el-table-column v-for="group in (['to', 'cc'] as const)" :key="group"
        :label="groups[group]" min-width="230">
        <template #default="{ row }">
          <PptPeoplePreview :people="recipientPeople(row, group)" :tag-type="group === 'cc' ? 'info' : 'primary'"
            :title="`${row.department} · ${groups[group]}`" />
        </template>
      </el-table-column>
      <el-table-column label="操作" width="160">
        <template #default="{ row }">
          <template v-if="row.editable">
            <el-button link type="primary" @click="edit(row)">管理收件人</el-button>
            <el-button v-if="row.materialType" link type="danger" @click="remove(row)">删除</el-button>
          </template>
          <span v-else class="muted">仅查看</span>
        </template>
      </el-table-column>
    </el-table>
    <el-dialog v-model="adding" title="新增报告通知配置" width="440px">
      <el-form label-position="top" @submit.prevent="editNew">
        <el-form-item label="部门" required>
          <el-select v-model="newDepartment" filterable placeholder="请选择部门">
            <el-option v-for="row in departments.filter(item => item.editable)" :key="row.name" :label="row.name" :value="row.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="材料类型" required>
          <el-select v-model="newTypes" multiple filterable placeholder="请选择材料类型" :loading="materialTypesLoading">
            <el-option v-for="name in materialTypes" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
        <el-button native-type="submit" type="primary" :disabled="!newTypes.length || !newDepartment">管理收件人</el-button>
      </el-form>
    </el-dialog>
    <MailRecipientDialog v-if="editingRow" v-model:open="editing" mode="config" v-bind="editingRow.recipients"
      :description="`为${editingRow.department}设置默认收件人和抄送人。`"
      :search-users="searchPeople" :submitting="saving" @confirm="save">
      <el-alert v-if="saveError" :title="saveError" type="warning" :closable="false" />
      <el-form label-position="top" :disabled="saving">
        <el-form-item label="材料类型" required>
          <el-select v-model="editedTypes" multiple filterable :teleported="false" placeholder="请选择材料类型" :loading="materialTypesLoading">
            <el-option v-for="name in materialTypes" :key="name" :label="name" :value="name" />
          </el-select>
        </el-form-item>
      </el-form>
    </MailRecipientDialog>
  </section>
</template>

<style scoped>
.report-config { display: grid; gap: 12px; padding: 8px 0 16px; }
.muted { color: #64748b; }
</style>
