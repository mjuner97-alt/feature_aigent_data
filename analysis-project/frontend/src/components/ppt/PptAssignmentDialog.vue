<script setup lang="ts">
/** 维护人工事项的责任部门和经办人。 */
import { computed, onMounted, ref } from 'vue';
import { OfficeBuilding, Search } from '@element-plus/icons-vue';
import {
  assignmentOptions, findingBoardHandlerSources, PptApiError, searchPptPeople, saveFindingAssignment, saveFindingHandlers,
  type PptBoardHandlerPeople, type PptPerson,
} from '../../api/pptAnomaly';
import type { PptFinding } from '../../types/pptAnomaly';
import { feedbackPageTitle } from './feedbackPageTitle';
import PptBoardHandlerReuseDialog from './PptBoardHandlerReuseDialog.vue';
import PptTitleHandlerReuseDialog from './PptTitleHandlerReuseDialog.vue';

const props = defineProps<{
  versionId: number;
  finding?: PptFinding;
  handlers: { userId: string; name: string | null }[];
  title?: string;
  fixedPage?: { page: number; title: string | null };
  fixedDepartment?: string;
  titleHandlerMaterialType?: string | null;
  newFinding?: boolean;
  originalTitles?: Record<number, string>;
  newFindingDepartment?: string;
  availableDepartments?: string[];
}>();
const emit = defineEmits<{ close: []; saved: [department: string]; reload: [] }>();

const page = ref(props.fixedPage?.page ?? props.finding?.pageNo);
const compactAssignment = computed(() => !!props.finding && !props.fixedPage);
const pageTitle = computed(() => {
  const original = page.value ? props.originalTitles?.[page.value]?.trim() : undefined;
  return feedbackPageTitle(original || undefined, props.fixedPage ? props.fixedPage.title : props.finding?.title);
});
const originalDepartment = props.finding?.departments.length === 1 ? props.finding.departments[0] : '';
const department = ref(props.newFindingDepartment ?? props.fixedDepartment ?? originalDepartment);
const requiresHandlers = computed(() => !props.newFinding);
const fixedNewDepartment = computed(() => props.newFinding && props.availableDepartments?.length === 1);
const allowsCrossDepartment = computed(() => !props.finding || !!props.fixedDepartment);
const handlers = ref(originalDepartment ? props.handlers.map(person => person.userId) : []);
const options = ref<Awaited<ReturnType<typeof assignmentOptions>>>();
// 同页可分派给不同部门，切换部门时仅排除新部门已有的页码。
const occupiedPages = computed(() => new Set<number>(props.newFinding
  ? options.value?.occupiedPages?.[department.value.trim()] : undefined));
const availablePages = computed(() => options.value?.pages.filter(entry => !occupiedPages.value.has(entry.page)));
const matchedPeople = ref<PptPerson[]>([]);
const remembered = ref(new Map(props.handlers.map(person =>
  [person.userId, person.name ? `${person.name}（${person.userId}）` : person.userId])));
const busy = ref(false);
const loadingOptions = ref(!props.fixedDepartment && (props.newFinding || props.availableDepartments === undefined));
const searching = ref(false);
const error = ref('');
const conflict = ref(false);
const searchError = ref('');
const boardReuseOpen = ref(false);
const titleReuseOpen = ref(false);
const selectedHandlerIds = computed(() => new Set(handlers.value));
const boardSources = ref<Record<string, PptPerson[]>>({});
const boardReuseError = ref('');
const boardNames = computed(() => Object.keys(boardSources.value).filter(board => board !== props.finding?.chapter));
let searchId = 0;
const departments = computed(() => props.availableDepartments ?? options.value?.departments ?? []);

const people = computed(() => {
  const found = new Map<string, string>();
  for (const id of handlers.value) found.set(id, remembered.value.get(id) ?? id);
  for (const person of matchedPeople.value) {
    if (allowsCrossDepartment.value || person.department === department.value) {
      found.set(person.userId, personLabel(person));
    }
  }
  return [...found].map(([id, label]) => ({ id, label }));
});

/** 将候选人员的姓名和认证号合并为显示文字。 */
function personLabel(person: PptPerson) {
  const name = person.name ? `${person.name}（${person.userId}）` : person.userId;
  return allowsCrossDepartment.value && person.department ? `${name} · ${person.department}` : name;
}

onMounted(async () => {
  if (props.fixedDepartment && props.finding) {
    void findingBoardHandlerSources(props.versionId, props.finding.id, props.fixedDepartment)
      .then(sources => { boardSources.value = sources; })
      .catch(() => { boardReuseError.value = '暂时无法读取可复用的板块经办人。'; });
  }
  try {
    if (loadingOptions.value) {
      // 产品部读取全部部门；普通成员用初始所属部门获取页面，选择范围由人员权限给出。
      const scopeDepartment = props.newFinding && props.availableDepartments !== undefined ? props.newFindingDepartment : undefined;
      options.value = await assignmentOptions(props.versionId, !props.fixedPage && !props.finding, scopeDepartment);
      loadingOptions.value = false;
    }
    if (department.value) await searchPeople('');
  } catch (cause) {
    error.value = cause instanceof PptApiError ? cause.message : '页面或部门加载失败，请重新打开后重试';
  } finally {
    loadingOptions.value = false;
  }
});

function applyReusedBoardHandlers(groups: PptBoardHandlerPeople) {
  appendHandlers(groups[department.value] ?? []);
  boardReuseOpen.value = false;
}

function applyReusedTitleHandlers(_title: string, added: PptPerson[]) {
  appendHandlers(added);
  titleReuseOpen.value = false;
}

function appendHandlers(added: PptPerson[]) {
  for (const person of added) remembered.value.set(person.userId, personLabel(person));
  handlers.value = [...new Set([...handlers.value, ...added.map(person => person.userId)])];
}

/** 切换责任部门并清理依赖该部门的分派选择。 */
function changeDepartment() {
  if (page.value && occupiedPages.value.has(page.value)) page.value = undefined;
  ++searchId;
  searching.value = false;
  matchedPeople.value = [];
  searchError.value = '';
  handlers.value = department.value === originalDepartment ? props.handlers.map(person => person.userId) : [];
  void searchPeople('');
}

/** 按输入查询可选人员并更新选择列表。 */
async function searchPeople(keyword: string) {
  const request = ++searchId;
  matchedPeople.value = [];
  searchError.value = '';
  if (!department.value) return;
  searching.value = true;
  try {
    const rows = await searchPptPeople(keyword.trim(), allowsCrossDepartment.value ? '' : department.value);
    if (request !== searchId) return;
    matchedPeople.value = rows;
    for (const person of matchedPeople.value) remembered.value.set(person.userId, personLabel(person));
  } catch {
    if (request === searchId) searchError.value = '人员搜索失败，请重试';
  } finally {
    if (request === searchId) searching.value = false;
  }
}

/** 提交表单内容并在成功后通知父页面。 */
async function save() {
  if (!page.value || !department.value || (requiresHandlers.value && !handlers.value.length) || busy.value) return;
  const target = department.value;
  busy.value = true;
  error.value = '';
  try {
    if (props.fixedDepartment && props.finding) {
      await saveFindingHandlers(props.versionId, props.finding.id, {
        expectedDepartment: props.fixedDepartment,
        expectedHandlers: props.handlers.map(person => person.userId),
        handlers: handlers.value,
      });
    } else {
      await saveFindingAssignment(props.versionId, {
        findingId: props.finding?.id, page: page.value, department: target, handlers: handlers.value,
      });
    }
    emit('saved', target);
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存分派失败，请重试';
    conflict.value = !!(props.fixedPage || props.fixedDepartment) && cause instanceof PptApiError && cause.status === 409;
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="title ?? (fixedDepartment ? '调整经办人' : finding ? '调整归属' : '补建事项')" append-to-body
    :class="{ 'ppt-add-finding-dialog': newFinding, 'ppt-handler-dialog': compactAssignment }"
    width="min(540px, 94vw)" align-center :close-on-click-modal="false" :before-close="() => { if (!busy) emit('close') }">
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-form :class="{ 'add-finding-form': newFinding }" label-position="top" :disabled="busy" @submit.prevent="save">
      <el-form-item v-if="!compactAssignment" label="PPT 页面" :required="!!newFinding">
        <span v-if="fixedPage || finding">P{{ page }} {{ pageTitle }}</span>
        <el-select v-else v-model="page" filterable :loading="loadingOptions"
          :placeholder="loadingOptions ? '正在加载页面…' : '请选择 PPT 页面'"
          :no-data-text="occupiedPages.size ? '该部门所有页面均已有事项' : '暂无可选页面'" no-match-text="没有匹配的页面" style="width: 100%">
          <el-option v-for="entry in availablePages" :key="entry.page" :value="entry.page"
            :label="`P${entry.page} ${feedbackPageTitle(originalTitles?.[entry.page]?.trim() || options?.originalTitles?.[entry.page]?.trim(), entry.title)}`" />
        </el-select>
      </el-form-item>
      <el-form-item v-if="fixedNewDepartment" label="反馈部门">
        <span class="finding-department"><OfficeBuilding aria-hidden="true" />{{ department }}</span>
      </el-form-item>
      <el-form-item v-else-if="!fixedDepartment" label="反馈部门" :required="compactAssignment || !!newFinding"
        :class="{ 'assignment-field': compactAssignment }">
        <el-select v-model="department" filterable :allow-create="availableDepartments === undefined"
          :size="compactAssignment ? 'large' : undefined"
          default-first-option :placeholder="availableDepartments ? '选择反馈部门' : '选择或输入部门全称'"
          style="width: 100%" @change="changeDepartment">
          <template v-if="compactAssignment" #prefix><el-icon><OfficeBuilding /></el-icon></template>
          <el-option v-for="name in departments" :key="name" :value="name" :label="name" />
        </el-select>
      </el-form-item>
      <el-form-item :label="newFinding ? '经办人（选填）' : fixedDepartment ? '选择经办人' : '经办人'" :required="requiresHandlers" :class="{ 'assignment-field handler-field': compactAssignment }">
        <el-select v-model="handlers" multiple filterable remote :reserve-keyword="false" :remote-method="searchPeople" :loading="searching"
          :size="compactAssignment ? 'large' : undefined"
          :disabled="!department" :placeholder="allowsCrossDepartment ? '搜索姓名或认证号，可跨部门选择' : '请搜索并选择至少一位经办人'" style="width: 100%">
          <template v-if="compactAssignment" #prefix><el-icon><Search /></el-icon></template>
          <el-option v-for="person in people" :key="person.id" :value="person.id" :label="person.label" />
        </el-select>
        <span v-if="searchError" class="handler-error" role="alert">{{ searchError }}</span>
        <span v-else-if="newFinding" class="finding-field-hint">留空可稍后分派。</span>
        <div v-if="fixedDepartment" class="handler-actions">
          <span>{{ handlers.length ? `已选 ${handlers.length} 人，可跨部门添加` : '请至少选择一位经办人' }}</span>
          <el-button v-if="titleHandlerMaterialType != null" link type="primary" :disabled="busy" @click="titleReuseOpen = true">复用其他标题经办人</el-button>
          <el-button v-if="boardNames.length" link type="primary" :disabled="busy" @click="boardReuseOpen = true">复用其他板块经办人</el-button>
          <span v-else-if="boardReuseError" class="handler-error">{{ boardReuseError }}</span>
        </div>
      </el-form-item>
      <p v-if="!fixedDepartment && finding && department && department !== originalDepartment" class="transfer-hint">
        转给新部门后，原反馈保留在原部门的历史记录里，新部门需重新填写。
      </p>
    </el-form>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">取消</el-button>
      <el-button v-if="conflict" type="primary" @click="emit('reload')">重新加载分派</el-button>
      <el-button v-else type="primary" :loading="busy" :disabled="!page || !department || (requiresHandlers && !handlers.length)"
        @click="save">{{ newFinding ? '新增事项' : '保存' }}</el-button>
    </template>
  </el-dialog>
  <PptTitleHandlerReuseDialog v-if="fixedDepartment && titleHandlerMaterialType != null" v-model="titleReuseOpen"
    title="" :material-type="titleHandlerMaterialType" :existing-ids="selectedHandlerIds" :saving="busy"
    note="从当前材料类型的预设标题中选择经办人。已有人员自动去重，保存后仅对当前事项生效。"
    @apply="applyReusedTitleHandlers" />
  <PptBoardHandlerReuseDialog v-if="boardReuseOpen" v-model="boardReuseOpen" :boards="boardNames"
    :load-people="board => ({ [department]: boardSources[board] ?? [] })"
    :existing="{ [department]: handlers.map(userId => ({ userId, name: remembered.get(userId) ?? userId, department })) }"
    note="所选经办人追加到当前事项，保存后生效。" @apply="applyReusedBoardHandlers" />
</template>

<style scoped>
:global(:is(.ppt-add-finding-dialog, .ppt-handler-dialog).el-dialog) {
  --el-dialog-padding-primary: clamp(16px, 4vw, 24px);
  --el-dialog-border-radius: 14px;
  display: flex;
  flex-direction: column;
  max-height: calc(100dvh - 24px);
}
:global(:is(.ppt-add-finding-dialog, .ppt-handler-dialog) .el-dialog__title) { color: #172b49; font-size: 20px; font-weight: 700; }
:global(:is(.ppt-add-finding-dialog, .ppt-handler-dialog) .el-dialog__body) { min-height: 0; padding-block: 0; overflow: auto; }
:global(:is(.ppt-add-finding-dialog, .ppt-handler-dialog) .el-dialog__footer) { margin-top: 16px; border-top: 1px solid #e4ebf4; }
:global(.ppt-handler-dialog .el-dialog__header) { padding: 0; }
:global(.ppt-handler-dialog .el-dialog__title) { display: none; }
:global(.ppt-handler-dialog .el-dialog__headerbtn) { z-index: 1; }
.handler-field { margin-bottom: 0; }
.assignment-field :deep(.el-form-item__label) { color: #243b5a; font-weight: 600; }
.assignment-field :deep(.el-select__wrapper) { border-radius: 8px; }
.transfer-hint { margin: 10px 0 0; color: #53647b; font-size: 13px; line-height: 1.6; }
.handler-actions { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 6px; width: 100%; margin-top: 10px; color: #53647b; font-size: 13px; line-height: 22px; }
.handler-error { color: var(--el-color-danger); }
.add-finding-form { padding: 16px; border: 1px solid #e4ebf4; border-radius: 10px; background: #f7f9fc; }
.add-finding-form :deep(.el-form-item) { margin-bottom: 16px; }
.add-finding-form :deep(.el-form-item:last-child) { margin-bottom: 0; }
.add-finding-form :deep(.el-form-item__label) { color: #243b5a; font-weight: 600; }
.finding-department {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 4px 10px;
  border: 1px solid #d8e5f7;
  border-radius: 6px;
  background: #ecf3ff;
  color: #245087;
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.finding-department svg { flex: none; width: 15px; height: 15px; }
.finding-field-hint { margin-top: 6px; color: #53647b; font-size: 13px; line-height: 1.5; }
</style>
