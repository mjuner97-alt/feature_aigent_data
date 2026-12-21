<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue';
import { RouterLink, useRoute, useRouter, type HistoryState } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Plus } from '@element-plus/icons-vue';
import PptPeoplePreview from '../../components/ppt/PptPeoplePreview.vue';
import PptBoardHandlerReuseDialog from '../../components/ppt/PptBoardHandlerReuseDialog.vue';
import {
  listPptBoardHandlerGroups, listPptRoutingBoards, pptConfigErrorMessage, searchPptPeople, updatePptBoardHandler,
  type PptBoardHandlerGroup, type PptBoardHandlerPeople, type PptPerson,
} from '../../api/pptAnomaly';

const route = useRoute();
const router = useRouter();
const context = computed(() => route.path === '/ppt-anomaly/keyword-config/board-handlers'
  ? router.options.history.state.pptBoardHandlers as HistoryState | undefined : undefined);
const materialType = computed(() => typeof context.value?.materialType === 'string' ? context.value.materialType : '');
const board = computed(() => typeof context.value?.board === 'string' ? context.value.board : '');
const groups = ref<PptBoardHandlerGroup[]>([]);
const department = ref('');
const loading = ref(false);
const saving = ref(false);
const error = ref('');
const addOpen = ref(false);
const managedDepartment = ref('');
const keyword = ref('');
const results = ref<PptPerson[]>([]);
const searched = ref(false);
const searching = ref(false);
const searchError = ref('');
const saveError = ref('');
const selectedPeople = ref<PptPerson[]>([]);
const reuseOpen = ref(false);
const reuseDepartment = ref('');
const reuseBoards = ref<string[]>([]);
const reuseError = ref('');
let loadId = 0;
let searchId = 0;
let searchTimer: ReturnType<typeof setTimeout> | undefined;
const editableGroups = computed(() => groups.value.filter(group => group.list.handlerSource !== 'TITLE'));
const lists = computed(() => new Map(editableGroups.value.map(group => [group.department, group.list])));
const configuredGroups = computed(() => editableGroups.value.filter(group => group.list.handlers.length));
const current = computed(() => lists.value.get(department.value));
const handlerIds = computed(() => new Set(current.value?.handlers.map(person => person.userId)));
const selectedIds = computed(() => new Set(selectedPeople.value.map(person => person.userId)));

async function loadHandlers() {
  const id = ++loadId;
  addOpen.value = false;
  reuseOpen.value = false;
  managedDepartment.value = '';
  groups.value = [];
  error.value = '';
  loading.value = !!(materialType.value && board.value);
  if (!loading.value) return;
  try {
    const loaded = await listPptBoardHandlerGroups(materialType.value, board.value);
    if (id === loadId) groups.value = loaded;
  } catch (cause) {
    if (id === loadId) error.value = pptConfigErrorMessage(cause, '板块经办人加载失败');
  } finally {
    if (id === loadId) loading.value = false;
  }
}

watch([materialType, board], loadHandlers, { immediate: true });
watch([keyword, department], scheduleSearch, { flush: 'sync' });
watch(department, clearSelection, { flush: 'sync' });
watch(addOpen, visible => {
  if (visible) return;
  clearSearch();
  clearSelection();
}, { flush: 'sync' });
onUnmounted(() => {
  ++loadId;
  ++searchId;
  clearTimeout(searchTimer);
});

function clearSearch() {
  clearTimeout(searchTimer);
  ++searchId;
  results.value = [];
  searched.value = false;
  searching.value = false;
  searchError.value = '';
}

function clearSelection() {
  selectedPeople.value = [];
  saveError.value = '';
}

function selectPerson(person: PptPerson, selected: boolean) {
  if (saving.value || handlerIds.value.has(person.userId)) return;
  if (!selected) {
    selectedPeople.value = selectedPeople.value.filter(entry => entry.userId !== person.userId);
  } else if (!selectedIds.value.has(person.userId)) {
    selectedPeople.value.push(person);
  }
  saveError.value = '';
}

function confirmAdd() {
  if (!addOpen.value || !selectedPeople.value.length) return;
  return updateHandlers({ userIds: [...selectedIds.value], add: true }, department.value);
}

async function openReuse(departmentName: string) {
  if (saving.value || lists.value.get(departmentName)?.handlerSource !== 'BOARD') return;
  const id = loadId;
  saving.value = true;
  try {
    const boards = await listPptRoutingBoards(materialType.value);
    if (id !== loadId) return;
    reuseBoards.value = boards.map(entry => entry.name).filter(name => name !== board.value);
    if (!reuseBoards.value.length) {
      ElMessage.info('当前材料类型暂无其他板块');
      return;
    }
    reuseDepartment.value = departmentName;
    reuseError.value = '';
    managedDepartment.value = '';
    reuseOpen.value = true;
  } catch (cause) {
    if (id === loadId) ElMessage.error(pptConfigErrorMessage(cause, '板块加载失败'));
  } finally {
    saving.value = false;
  }
}

async function loadReusePeople(source: string): Promise<PptBoardHandlerPeople> {
  const targetDepartment = reuseDepartment.value;
  const sourceGroups = await listPptBoardHandlerGroups(materialType.value, source);
  const group = sourceGroups.find(item => item.department === targetDepartment && item.list.handlerSource === 'BOARD');
  const people = group?.list.handlers.filter(person => person.active) ?? [];
  return people.length ? { [targetDepartment]: people } : {};
}

async function applyReuse(groups: PptBoardHandlerPeople) {
  const targetDepartment = reuseDepartment.value;
  const userIds = (groups[targetDepartment] ?? []).map(person => person.userId);
  if (!userIds.length) return;
  if (await updateHandlers({ userIds, add: true }, targetDepartment)) reuseOpen.value = false;
}

function scheduleSearch() {
  clearSearch();
  if (!keyword.value.trim() || !current.value || !addOpen.value) return;
  searchTimer = setTimeout(() => { void search(); }, 250);
}

function openAdd(ruleDepartment?: string) {
  managedDepartment.value = '';
  department.value = ruleDepartment ?? (editableGroups.value.length === 1 ? editableGroups.value[0]!.department : '');
  keyword.value = '';
  clearSearch();
  addOpen.value = true;
}

async function search() {
  clearTimeout(searchTimer);
  const term = keyword.value.trim();
  if (!term || !current.value || !addOpen.value || saving.value || searching.value) return;
  const id = ++searchId;
  searching.value = true;
  searched.value = true;
  searchError.value = '';
  results.value = [];
  try {
    const matches = await searchPptPeople(term);
    if (id === searchId) results.value = matches;
  } catch {
    if (id === searchId) searchError.value = '人员搜索失败，请重试';
  } finally {
    if (id === searchId) searching.value = false;
  }
}

async function updateHandlers(change: { userIds: string[]; add: true } | { userId: string; add: false }, departmentName: string) {
  const list = lists.value.get(departmentName);
  if (!list || saving.value) return;
  const id = loadId;
  const scope = { materialType: materialType.value, board: board.value, department: departmentName };
  const message = reuseOpen.value ? reuseError : change.add ? saveError : error;
  saving.value = true;
  message.value = '';
  try {
    if (list.switchesSource) {
      const fallbackLabel = list.handlerSource === 'PRESET' ? '部门预设经办人' : '板块经办人';
      const confirmed = await ElMessageBox.confirm(
        `继续后，${scope.department}将改用${fallbackLabel}兜底，原兜底名单将被清除。`,
        '切换经办人兜底方式', { type: 'warning', confirmButtonText: '继续', cancelButtonText: '取消' },
      ).then(() => true, () => false);
      if (!confirmed || id !== loadId) return;
    }
    const updated = await updatePptBoardHandler(scope.materialType, scope.board, scope.department, {
      ...change, handlerSource: list.handlerSource, switchSource: list.switchesSource,
    });
    if (id !== loadId) return;
    groups.value = groups.value.map(group => group.department === departmentName ? { ...group, list: updated } : group);
    if (change.add) addOpen.value = false;
    if (!updated.handlers.length && managedDepartment.value === departmentName) managedDepartment.value = '';
    ElMessage.success(change.add ? '已添加经办人' : '已移除经办人');
    return true;
  } catch (cause) {
    if (id === loadId) {
      message.value = pptConfigErrorMessage(cause, change.add ? '添加经办人失败' : '移除经办人失败');
      if (!change.add) ElMessage.error(message.value);
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <section class="handlers-page" v-loading="loading">
    <header v-if="board && materialType" class="handlers-header">
      <div>
        <RouterLink class="back-link" :to="{ path: '/ppt-anomaly/keyword-config', query: { tab: 'board' } }">
          返回板块配置
        </RouterLink>
        <h2>{{ board }}</h2>
      </div>
      <el-button v-if="editableGroups.length" class="add-handler" type="primary" :icon="Plus" :disabled="saving" @click="openAdd()">
        新增经办人
      </el-button>
    </header>
    <el-alert v-if="error" :title="error" type="warning" :closable="false">
      <el-button link type="primary" :disabled="saving" @click="loadHandlers">刷新列表</el-button>
    </el-alert>
    <el-alert v-if="groups.length && !editableGroups.length" title="当前可维护部门使用标题规则，请到标题配置维护经办人。"
      type="info" :closable="false" />
    <el-table v-if="board && materialType" :data="configuredGroups" row-key="department" empty-text="暂无经办人">
      <el-table-column prop="department" label="规则部门" width="180" />
      <el-table-column label="经办人" min-width="220">
        <template #default="{ row }">
          <PptPeoplePreview :people="row.list.handlers" :title="`${row.department} · 经办人`" stacked
            :open="managedDepartment === row.department"
            @update:open="open => { if (open || managedDepartment === row.department) managedDepartment = open ? row.department : ''; }">
            <template #detail-columns>
              <el-table-column label="人员所属部门" min-width="110" show-overflow-tooltip>
                <template #default="{ row: person }">{{ person.personDepartments?.join('、') || '—' }}</template>
              </el-table-column>
              <el-table-column label="操作" width="64">
                <template #default="{ row: person }">
                  <el-button link type="danger" :disabled="saving" :aria-label="`移除${person.name}`"
                    @click="updateHandlers({ userId: person.userId, add: false }, row.department)">移除</el-button>
                </template>
              </el-table-column>
            </template>
            <template #detail-actions>
              <el-button v-if="row.list.handlerSource === 'BOARD'" :disabled="saving"
                @click="openReuse(row.department)">复用其他板块经办人</el-button>
              <el-button type="primary" :disabled="saving" @click="openAdd(row.department)">添加人员</el-button>
            </template>
          </PptPeoplePreview>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="120">
        <template #default="{ row }">
          <el-button link type="primary" :disabled="saving" :aria-label="`管理${row.department}经办人`"
            @click="managedDepartment = row.department">管理经办人</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else description="请从板块配置选择一个板块" />
    <PptBoardHandlerReuseDialog v-if="reuseOpen" v-model="reuseOpen" :boards="reuseBoards" :load-people="loadReusePeople"
      :existing="{ [reuseDepartment]: lists.get(reuseDepartment)?.handlers ?? [] }" :saving="saving" :error="reuseError"
      note="所选经办人追加到此板块的默认名单，供后续导入使用。" @apply="applyReuse" />
    <el-dialog v-model="addOpen" title="新增经办人" width="min(600px, 94vw)" destroy-on-close
      :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving">
      <el-form-item label="规则部门">
        <el-select v-model="department" aria-label="部门" placeholder="选择可维护部门" filterable :disabled="saving">
          <el-option v-for="group in editableGroups" :key="group.department" :label="group.department" :value="group.department" />
        </el-select>
      </el-form-item>
      <el-alert v-if="current?.handlerSource === 'PRESET'" title="添加到该部门在当前材料类型下的预设经办人名单。"
        type="info" :closable="false" />
      <el-button v-if="current?.handlerSource === 'BOARD'" link type="primary" :disabled="saving"
        @click="openReuse(department)">复用其他板块经办人</el-button>
      <form class="person-search" @submit.prevent="search">
        <el-input v-model="keyword" clearable placeholder="输入姓名或 userID，可跨部门搜索" aria-label="搜索经办人"
          :disabled="saving || !current" />
        <el-button type="primary" native-type="submit" :loading="searching"
          :disabled="saving || !current || !keyword.trim()">搜索</el-button>
      </form>
      <div v-if="selectedPeople.length" class="selected-people" aria-label="已选人员">
        <span>已选 {{ selectedPeople.length }} 人</span>
        <el-tag v-for="person in selectedPeople" :key="person.userId" :closable="!saving" @close="selectPerson(person, false)">
          {{ person.name }}（{{ person.userId }}）
        </el-tag>
      </div>
      <el-alert v-if="searchError" :title="searchError" type="warning" :closable="false" />
      <el-alert v-if="saveError" :title="saveError" type="warning" :closable="false" />
      <el-table v-if="searched && (!searchError || results.length)" v-loading="searching || saving" :data="results"
        row-key="userId" empty-text="未找到匹配的人员">
        <el-table-column prop="department" label="部门" min-width="120" />
        <el-table-column label="姓名（userID）" min-width="165">
          <template #default="{ row }">{{ row.name }}（{{ row.userId }}）</template>
        </el-table-column>
        <el-table-column label="选择" width="88">
          <template #default="{ row }">
            <span v-if="handlerIds.has(row.userId)">已添加</span>
            <el-checkbox v-else :model-value="selectedIds.has(row.userId)" :aria-label="`选择${row.name}`"
            :disabled="saving" @change="(checked: unknown) => selectPerson(row, checked === true)" />
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button :disabled="saving" @click="addOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" :disabled="!current || !selectedPeople.length" @click="confirmAdd">
          确认
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.handlers-page { padding: clamp(14px, 2vw, 24px); }
.handlers-header { display: flex; justify-content: space-between; align-items: flex-end; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
.handlers-header h2 { margin: 8px 0 0; overflow-wrap: anywhere; }
.back-link { color: #2855c4; font-size: 14px; }
.add-handler { flex-shrink: 0; padding: 0 16px; height: 38px; border-radius: 8px; font-weight: 600; }
.person-search { display: flex; gap: 8px; margin-bottom: 12px; }
.selected-people { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin-bottom: 12px; }
.el-alert { margin-bottom: 12px; }
</style>
