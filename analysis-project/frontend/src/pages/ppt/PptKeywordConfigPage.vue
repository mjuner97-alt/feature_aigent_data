<script setup lang="ts">
/** 材料分解的参数配置页，按权限提供维护入口。 */

import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { isPptRecognitionMode, listPptMaterialIgnoreRules, listPptMaterialTypeSectionModes, listPptReportDepartments, PptApiError, pptAnomalyPermissions, pptConfigErrorMessage, pptManualRecognitionOptions, pptRecognitionModes as modes, searchPptPeople, type PptMaterialIgnoreRule, type PptPerson, type PptRecognitionScope, type PptSectionMode } from '../../api/pptAnomaly';
import { listPptMaterialTypes, updatePptNotificationSwitches, type PptFeedbackReminderSettings, type PptNotificationFields, type PptReminderWindow } from '../../api/pptAnomaly';
import { Clock, Document, Download, Plus, Search, UploadFilled, User } from '@element-plus/icons-vue';
import PptListFilterBar from '../../components/ppt/PptListFilterBar.vue';
import PptPeoplePreview from '../../components/ppt/PptPeoplePreview.vue';
import PptFeedbackSupervisorConfig from '../../components/ppt/PptFeedbackSupervisorConfig.vue';
import PptInlineIgnoreRules from '../../components/ppt/PptInlineIgnoreRules.vue';
import PptRecognitionSettings from '../../components/ppt/PptRecognitionSettings.vue';
import PptReportNotificationConfig from '../../components/ppt/PptReportNotificationConfig.vue';
import PptTitleHandlerReuseDialog from '../../components/ppt/PptTitleHandlerReuseDialog.vue';

/** 关键字或解析范围配置的编辑数据。 */
interface Entry {
  id?: number;
  name: string;
  target: string;
  upperLimitRatio?: number;
  firstRow?: number;
  lastRow?: number;
  createdAt?: string;
  updatedAt?: string;
  handlers?: PptPerson[];
  materialTypes?: string[];
}

/** 标题归属、解析范围及联系人组合数据。 */
type TitleRow = { name: string; materialType: string; materialTypes?: string[]; section?: Entry; scope?: Entry; contact?: Entry; ownerName?: string };

/** 板块列表使用的材料类型、默认联系人及章节序号。 */
type BoardRow = { name: string; materialType: string; materialTypes?: string[]; owner: string | null; ownerName: string | null; sortNo?: number | null; sharedSortNo?: number | null };

// 标签顺序对所有登录用户一致。
const tabs = [
  { key: 'material-type', label: '材料类型配置' },
  { key: 'board', label: '板块配置' },
  { key: 'section', label: '标题配置' },
  { key: 'department', label: '部门关键字配置' },
  { key: 'report-notification', label: '报告通知配置' },
  { key: 'feedback-supervisors', label: '部门配置' },
] as const;
const visibleTabs = tabs;
const configRowKey = (row: TitleRow | BoardRow) => JSON.stringify([row.materialType, row.name]);
/** 将标题解析范围转换成页面展示文字。 */
function titleScopeLabel(scope?: Entry) {
  return scope && isPptRecognitionMode(scope.target) ? modes[scope.target] : modes.FULL;
}
const route = useRoute();
const router = useRouter();
/** 从查询参数打开可见标签，无匹配项时显示首个可见标签。 */
const requestedTab = () => visibleTabs.find(item => item.key === route.query.tab)?.key ?? visibleTabs[0].key;
const active = ref<string>(requestedTab());
const permissions = ref<Awaited<ReturnType<typeof pptAnomalyPermissions>>>();
const editKind = ref('department');
const departmentFilter = ref('');
const departmentFilterReady = ref(false);
const directoryDepartments = ref<string[]>([]);
const departmentOptions = computed(() => [...new Set([
  ...directoryDepartments.value, ...(permissions.value?.departments ?? []),
])].sort((first, second) => first.localeCompare(second, 'zh-CN')));
const editableDepartments = computed(() => permissions.value?.editableDepartments ?? []);
// 将后端的管理员配置权限用于页面操作入口。
const canManageAllConfigurations = computed(() => permissions.value?.canManageAllConfigurations === true);
/** 判断当前用户能否维护指定配置类别或某一部门的关键字记录。 */
function canMaintain(kind: string, department?: string) {
  if (kind === 'material-type') return canManageAllConfigurations.value || permissions.value?.canManageMaterials === true;
  // 部门关键字的新增入口以是否有可维护部门为准，已有记录按归属部门判断。
  if (kind === 'department') {
    if (department === undefined) return canManageAllConfigurations.value || editableDepartments.value.length > 0;
    const target = department.trim();
    return !!target && (canManageAllConfigurations.value || editableDepartments.value.includes(target));
  }
  return permissions.value?.canManageBoardsAndTitles === true;
}
const canMaintainActive = computed(() => canMaintain(active.value));
const canMaintainEditor = computed(() => canMaintain(editKind.value));
/** 获取最新维护权限，督办关系变更时重新查询。 */
async function loadPermissions() {
  const current = await pptAnomalyPermissions().catch(() => undefined);
  permissions.value = current;
  if (departmentFilterReady.value) return;
  const ownDepartments = current?.departments ?? [];
  departmentFilter.value = ownDepartments.includes('杭州产品部') ? '' : (ownDepartments[0] ?? '');
  departmentFilterReady.value = true;
  if (active.value === 'department') search();
}
const reminderSettings = ref<Partial<Record<number, PptFeedbackReminderSettings>>>({});
// 材料类型列表的板块归属模式（按配置 ID 索引），NULL 视为标题预设。
const materialSectionModes = ref<Record<number, PptSectionMode>>({});
const materialNotificationFields = ref<Record<number, PptNotificationFields>>({});
const savingReminderRows = reactive(new Set<number>());
const defaultReminderSettings: PptFeedbackReminderSettings = {
  enabled: true,
  cutoff: '18:00',
  intervalMinutes: 60,
  weeklyStartMinute: null,
  weeklyEndMinute: null,
  notificationEnabled: true,
};

onMounted(loadPermissions);

/** 保存材料类型的通知开关并处理保存状态。 */
async function updateNotificationSwitch(id: number, field: 'enabled' | 'notificationEnabled', value: boolean) {
  if (savingReminderRows.has(id) || !canMaintain('material-type')) return;
  const current = reminderSettings.value[id];
  if (current && (current[field] ?? true) === value) return;

  savingReminderRows.add(id);
  reminderSettings.value[id] = { ...(current ?? defaultReminderSettings), [field]: value };
  try {
    await updatePptNotificationSwitches(id, { [field]: value });
    if (active.value === 'material-type') await load();
  } catch (error) {
    reminderSettings.value[id] = current;
    ElMessage.warning(pptConfigErrorMessage(error, '通知开关保存失败，请重试'));
  } finally {
    savingReminderRows.delete(id);
  }
}
const weekdays = ['周一', '周二', '周三', '周四', '周五', '周六', '周日'];

/** 将提醒时段的分钟数转换成时分文本。 */
function clockText(minute: number) {
  const withinDay = minute % 1440;
  return [Math.floor(withinDay / 60), withinDay % 60].map(value => String(value).padStart(2, '0')).join(':');
}

/** 获取材料类型实际展示的提醒时段。 */
function reminderWindows(settings: PptFeedbackReminderSettings): PptReminderWindow[] {
  if (settings.windows?.length) return settings.windows;
  const { weeklyStartMinute: start, weeklyEndMinute: end, cutoff } = settings;
  if (start != null && end != null) return [{ daily: false, startMinute: start, endMinute: end }];
  return [{ daily: true, startMinute: 600, endMinute: weekMinute(0, cutoff) }];
}

/** 格式化提醒时段及其生效范围。 */
function scheduleText({ daily, startMinute, endMinute }: PptReminderWindow) {
  if (daily) return `每天 ${clockText(startMinute)} – ${endMinute < startMinute ? '次日 ' : ''}${clockText(endMinute)}`;
  const start = `${weekdays[Math.floor(startMinute / 1440)]} ${clockText(startMinute)}`;
  const end = endMinute < startMinute ? '当周结束' : `${weekdays[Math.floor(endMinute / 1440)]} ${clockText(endMinute)}`;
  return `${start} – ${end}`;
}

/** 将星期与时分组合为一周内的分钟值。 */
function weekMinute(day: number, time: string) {
  const [hour, minute] = time.split(':').map(Number);
  return day * 1440 + hour * 60 + minute;
}

/** 检查用户填写的提醒时间段是否相互重叠。 */
function notificationWindowsOverlap(windows: PptReminderWindow[]) {
  const sorted = [...windows].sort((left, right) => left.startMinute - right.startMinute);
  return sorted.some((range, index) => index > 0 && range.startMinute < sorted[index - 1].endMinute);
}

watch(() => route.query.tab, () => {
  active.value = requestedTab();
});
const isTitleEditor = computed(() => editKind.value === 'section');
const tab = computed(() => tabs.find(item => item.key === editKind.value) ?? tabs[0]);
const keyword = ref('');
const mode = ref('');
const page = ref(1);
const size = ref(20);
const total = ref(0);
const rows = ref<Entry[]>([]);
const showConfigActions = computed(() => active.value === 'department'
  ? rows.value.some(row => canMaintain('department', row.target))
  : canMaintainActive.value);
/** 管理员编辑已有的关键字时，可保留该记录的历史部门。 */
const keywordDepartmentOptions = computed(() => {
  if (!canManageAllConfigurations.value) return editableDepartments.value;
  const configured = rows.value.map(row => row.target.trim()).filter(Boolean);
  return [...new Set([...editableDepartments.value, ...configured])];
});
const titleRows = ref<TitleRow[]>([]);
const loading = ref(false);
const people = ref<PptPerson[]>([]);
const knownBoardContacts = ref(new Map<string, string>());
const peopleLoading = ref(false);
const sections = ref<BoardRow[]>([]);
const unavailableSections = ref<{ name: string; missingTypes: string[] }[]>([]);
const boardRows = ref<BoardRow[]>([]);

/** 标题预设的经办人从标题配置维护，板块快捷入口只用于另外两种归属模式。 */
function boardRoutingType(row: BoardRow) {
  return configuredMaterialTypes(row).find(type => (!applied.materialType || type === applied.materialType)
    && (keywordSectionModes.value[type] === 'CHAPTER' || keywordSectionModes.value[type] === 'NONE'));
}

function openBoardHandlers(row: BoardRow) {
  const materialType = boardRoutingType(row);
  if (materialType) void router.push({ name: 'ppt-board-handlers', state: { pptBoardHandlers: { materialType, board: row.name } } });
}

const boardForm = ref({ originalName: '', name: '', owner: '', materialType: '', materialTypes: [] as string[], create: true, sortNo: null as number | null });
const boardFieldsVisible = computed(() => !boardForm.value.create || boardForm.value.materialTypes.length > 0);
const boardForKeywordMatching = computed(() => boardForm.value.materialTypes.length > 0
  && boardForm.value.materialTypes.every(type => keywordSectionModes.value[type] === 'NONE'));
const showOptionalBoardSortNo = ref(false);
// 所选材料类型包含章节归属类型时，板块必须维护章节序号。
const boardSortNoRequired = computed(() => boardForm.value.materialTypes
  .some(type => keywordSectionModes.value[type] === 'CHAPTER'));
const boardOwnerIds = ref<string[]>([]);
const sectionsLoading = ref(false);
const sectionsReady = ref(false);
let peopleRequestId = 0;

/** 生成联系人姓名及认证号的展示文字。 */
function contactLabel(userId: string, name?: string) {
  const ids = userId.split(',').filter(Boolean);
  const names = name?.split('、') ?? [];
  return ids.map((id, index) => names[index] && names[index] !== id ? `${names[index]}（${id}）` : id).join('、');
}
const boardOwnerOptions = computed(() => {
  const options = new Map(knownBoardContacts.value);
  for (const person of people.value) options.set(person.userId, person.name);
  return [...options];
});
/** 更新板块联系人并保留已选人员的显示名称。 */
function selectBoardOwners(ids: string[]) {
  const options = new Map(boardOwnerOptions.value);
  boardOwnerIds.value = [...ids];
  knownBoardContacts.value = new Map(ids.map(id => [id, options.get(id) ?? id]));
  boardForm.value.owner = ids.join(',');
}

/** 远程搜索可选联系人并处理加载状态。 */
async function searchPeople(keyword: string) {
  const id = ++peopleRequestId;
  const term = keyword.trim();
  people.value = [];
  peopleLoading.value = !!term;
  if (!term) return;
  try {
    const result = await searchPptPeople(term);
    if (id === peopleRequestId && editorOpen.value) people.value = result;
  } catch {
    if (id === peopleRequestId && editorOpen.value) ElMessage.warning('人员搜索失败，请重试');
  } finally {
    if (id === peopleRequestId) peopleLoading.value = false;
  }
}
const saving = ref(false);
const editorOpen = ref(false);
const form = ref<Entry>({ name: '', target: '' });
const keywordMaterialTypes = ref<string[]>([]);
const keywordMaterialTypesLoading = ref(false);
const keywordMaterialTypesError = ref(false);
let keywordMaterialTypesLoaded = false;
let keywordMaterialTypesRequest = 0;

/** 加载关键字配置所需的材料类型与板块归属设置。 */
async function loadKeywordMaterialTypes() {
  if (keywordMaterialTypesLoaded || keywordMaterialTypesLoading.value) return;
  const requestId = ++keywordMaterialTypesRequest;
  keywordMaterialTypesLoading.value = true;
  keywordMaterialTypesError.value = false;
  try {
    const [types, sectionModes] = await Promise.all([listPptMaterialTypes(), listPptMaterialTypeSectionModes().catch(() => ({}))]);
    if (requestId !== keywordMaterialTypesRequest) return;
    keywordMaterialTypes.value = types.map(type => type.name);
    feedbackAddressTypes.value = new Set(types.filter(type => type.notificationFields?.feedbackAddress).map(type => type.name));
    keywordSectionModes.value = sectionModes;
    keywordMaterialTypesLoaded = true;
  } catch {
    if (requestId === keywordMaterialTypesRequest) keywordMaterialTypesError.value = true;
  } finally {
    if (requestId === keywordMaterialTypesRequest) keywordMaterialTypesLoading.value = false;
  }
}

// 各材料类型的板块归属模式，用于章节序号的展示与必填校验。
const keywordSectionModes = ref<Record<string, PptSectionMode>>({});
const feedbackAddressTypes = ref<ReadonlySet<string>>(new Set());

/** 使材料类型缓存失效，避免配置更新后继续使用旧数据。 */
function invalidateKeywordMaterialTypes() {
  keywordMaterialTypesRequest++;
  keywordMaterialTypesLoaded = false;
  keywordMaterialTypesLoading.value = false;
  if (active.value !== 'material-type') void loadKeywordMaterialTypes();
}
const departmentHandlerPeople = ref<PptPerson[]>([]);
const departmentHandlerIds = computed(() => new Set(departmentHandlerPeople.value.map(person => person.userId)));
const departmentHandlerQuery = ref('');
const departmentHandlerMatches = ref<PptPerson[]>([]);
const departmentHandlerLoading = ref(false);
const departmentHandlerError = ref(false);
let departmentHandlerSearchId = 0;
let departmentHandlerSearchTimer: ReturnType<typeof setTimeout> | undefined;

/** 重置部门关键字经办人查询的结果与状态。 */
function resetDepartmentHandlerSearch() {
  clearTimeout(departmentHandlerSearchTimer);
  departmentHandlerSearchId++;
  departmentHandlerMatches.value = [];
  departmentHandlerLoading.value = false;
  departmentHandlerError.value = false;
}

/** 增删当前关键字选中的部门经办人。 */
function selectDepartmentHandler(person: PptPerson, selected: boolean) {
  if (selected && !departmentHandlerIds.value.has(person.userId)) {
    departmentHandlerPeople.value.push(person);
  } else if (!selected) {
    departmentHandlerPeople.value = departmentHandlerPeople.value.filter(item => item.userId !== person.userId);
  }
}

/** 按输入搜索部门关键字经办人候选项。 */
function searchDepartmentHandlers(value: string) {
  resetDepartmentHandlerSearch();
  const requestId = departmentHandlerSearchId;
  const term = value.trim();
  if (!term) return;
  departmentHandlerLoading.value = true;
  departmentHandlerSearchTimer = setTimeout(async () => {
    try {
      const result = await searchPptPeople(term);
      if (requestId === departmentHandlerSearchId && editorOpen.value) departmentHandlerMatches.value = result;
    } catch {
      if (requestId === departmentHandlerSearchId && editorOpen.value) departmentHandlerError.value = true;
    } finally {
      if (requestId === departmentHandlerSearchId) departmentHandlerLoading.value = false;
    }
  }, 200);
}

/** 处理经办人搜索框的回车，避免顺带提交配置表单。 */
function preventDepartmentHandlerSearchSubmit(event: KeyboardEvent) {
  if (!event.isComposing) event.preventDefault();
}

watch(editorOpen, open => {
  if (open) return;
  resetDepartmentHandlerSearch();
  departmentHandlerQuery.value = '';
});
onUnmounted(resetDepartmentHandlerSearch);
const materialTypeFilter = ref('');
const applied = reactive({ keyword: '', target: '', materialType: '' });
let requestId = 0;
let titleSearchTimer: ReturnType<typeof setTimeout> | undefined;
const base = '/api/ppt-anomaly/keyword-config';
const importOpen = ref(false);
const importing = ref(false);
const importFile = ref<File>();
const importError = ref('');
const materialRuleEditor = ref<InstanceType<typeof PptInlineIgnoreRules>>();
const materialEditorRules = ref<PptMaterialIgnoreRule[]>([]);
const materialEditorRulesState = ref<'ready' | 'loading' | 'failed'>('ready');
let materialEditorRulesRequest = 0;
const materialEditorReminder = reactive({ ...defaultReminderSettings, notificationEnabled: true });
// 材料类型的板块归属模式，编辑弹窗内维护。
const materialEditorSectionMode = ref<PptSectionMode>('TITLE');
const sectionModeLabels: Record<PptSectionMode, string> = {
  TITLE: '标题预设', CHAPTER: '章节归属', NONE: '不按板块匹配',
};
const sectionModeDescriptions: Record<PptSectionMode, string> = {
  TITLE: '按已配置的页面标题匹配板块。',
  CHAPTER: '按页面标题中的章节号匹配板块。',
  NONE: '可在「板块配置」中维护一个自定义名称。默认只按部门关键字匹配，可通过该板块的「设置板块经办人」维护部门预设经办人。',
};
const defaultNotificationFields: PptNotificationFields = {
  feedbackAddress: false, newsAddress: false, detailAddress: false, materialContact: false, supervisorReport: false,
};
const materialEditorNotificationFields = ref<PptNotificationFields>({ ...defaultNotificationFields });
const materialEditorWeekly = ref(false);
type ReminderWindowForm = { id: number; startDay: number; startTime: string; endDay: number; endTime: string };
const materialEditorWindows = ref<ReminderWindowForm[]>([]);
const materialEditorWindowValues = computed(() => materialEditorWindows.value.map(window => ({
  daily: !materialEditorWeekly.value,
  startMinute: weekMinute(materialEditorWeekly.value ? window.startDay : 0, window.startTime || ''),
  endMinute: weekMinute(materialEditorWeekly.value ? window.endDay : 0, window.endTime || ''),
})));
const windowTimeErrors = computed(() => materialEditorWindowValues.value.map(({ startMinute, endMinute }) => {
  if (!Number.isInteger(startMinute) || !Number.isInteger(endMinute)) return '请填写完整逾期提醒时段';
  return startMinute >= endMinute ? '开始时间必须早于结束时间' : '';
}));
let reminderWindowId = 0;

/** 在材料类型编辑器增加一个提醒时段。 */
function addReminderWindow() {
  const error = windowTimeErrors.value.find(Boolean);
  if (error) {
    ElMessage.warning(error);
    return;
  }
  materialEditorWindows.value.push({ id: ++reminderWindowId, startDay: 0, startTime: '10:00', endDay: 0, endTime: '18:00' });
}
/** 还原材料类型提醒编辑器的初始状态。 */
function resetMaterialEditorReminder() {
  Object.assign(materialEditorReminder, defaultReminderSettings);
  materialEditorWeekly.value = false;
  materialEditorWindows.value = [];
  addReminderWindow();
}

/** 将提醒表单转换成保存接口使用的请求结构。 */
function materialEditorReminderPayload(): PptFeedbackReminderSettings {
  return {
    ...materialEditorReminder,
    weeklyStartMinute: null,
    weeklyEndMinute: null,
    windows: materialEditorWindowValues.value,
  };
}

/** 为配置请求补充认证信息并统一处理响应错误。 */
async function request(path: string, init?: RequestInit) {
  const headers = new Headers(init?.headers);
  headers.set('X-User-Id', localStorage.getItem('skill-user-id') || '');
  if (typeof init?.body === 'string') headers.set('Content-Type', 'application/json');
  const response = await fetch(base + path, {
    ...init,
    headers,
  });
  if (!response.ok) {
    const error = await response.json().catch(() => ({}));
    throw new PptApiError(response.status, typeof error?.message === 'string' ? error.message : '');
  }
  return response;
}

/** 打开部门关键字导入窗口并清空上一次文件。 */
function openDepartmentImport() {
  importFile.value = undefined;
  importError.value = '';
  importOpen.value = true;
}

/** 更新部门关键字的导入文件选择。 */
function selectDepartmentFile(event: Event) {
  const input = event.target as HTMLInputElement;
  importFile.value = input.files?.[0];
  importError.value = '';
}

/** 上传部门关键字工作表，由服务器校验并写入整批数据。 */
async function importDepartmentKeywords() {
  const file = importFile.value;
  if (!file || importing.value) return;
  if (!/\.xlsx?$/i.test(file.name) || !file.size) {
    importError.value = '请选择非空的 .xlsx 或 .xls 文件';
    return;
  }
  const body = new FormData();
  body.append('file', file);
  importing.value = true;
  importError.value = '';
  try {
    const response = await request('/department/import', { method: 'POST', body });
    const result: { imported: number } = await response.json();
    importOpen.value = false;
    ElMessage.success(`成功导入 ${result.imported} 条部门关键字`);
    if (page.value === 1) await load();
    else page.value = 1;
  } catch (error) {
    importError.value = pptConfigErrorMessage(error, '部门关键字导入失败，请重试');
  } finally {
    importing.value = false;
  }
}

/** 读取当前配置分类及分页筛选结果。 */
async function load() {
  const id = ++requestId;
  // 报告通知和组织督办人由各自组件加载数据。
  if (active.value === 'report-notification' || active.value === 'feedback-supervisors') {
    loading.value = false;
    return;
  }
  loading.value = true;
  if (active.value === 'department' && !departmentFilterReady.value) return;
  try {
    if (active.value === 'board') {
      const boards: BoardRow[] = await (await request('/section-options?' + new URLSearchParams({ materialType: applied.materialType }))).json();
      if (id !== requestId) return;
      const term = applied.keyword.toLowerCase();
      const matches = boards.filter(row => [row.name, row.owner, row.ownerName].some(value => value?.toLowerCase().includes(term)));
      const start = (page.value - 1) * size.value;
      boardRows.value = matches.slice(start, start + size.value);
      total.value = matches.length;
      return;
    }
    const query = new URLSearchParams({ ...applied, page: String(page.value), size: String(size.value) });
    const result = await (await request(`/${active.value === 'section' ? 'titles' : active.value}?${query}`)).json();
    if (id !== requestId) return;
    if (active.value === 'section') titleRows.value = result.items;
    else {
      rows.value = active.value === 'department'
        ? (result.items as Entry[]).map(item => ({ ...item, handlers: result.departmentHandlers?.[item.id!] ?? [] }))
        : result.items;
      if (active.value === 'material-type') {
        const settings: (PptFeedbackReminderSettings & { id: number })[] = result.reminderSettings ?? [];
        reminderSettings.value = Object.fromEntries(settings.map(({ id, ...values }) => [
          id, savingReminderRows.has(id) ? reminderSettings.value[id] : { ...values, windows: result.reminderWindows?.[id] ?? [] },
        ]));
        materialSectionModes.value = result.sectionModes ?? {};
        materialNotificationFields.value = result.notificationFields ?? {};
      }
    }
    total.value = result.total;
  } catch {
    if (id === requestId) {
      rows.value = [];
      titleRows.value = [];
      boardRows.value = [];
      total.value = 0;
      ElMessage.warning('配置列表加载失败，请重新筛选');
    }
  } finally {
    if (id === requestId) loading.value = false;
  }
}

/** 按当前筛选条件查询页面数据。 */
function search() {
  clearTimeout(titleSearchTimer);
  applied.keyword = keyword.value.trim();
  applied.materialType = materialTypeFilter.value || '';
  applied.target = (active.value === 'department' ? departmentFilter.value : mode.value) || '';
  if (page.value === 1) void load();
  else page.value = 1;
}

/** 合并短时间内的多次标题搜索输入。 */
function scheduleTitleSearch() {
  if (active.value !== 'section') return;
  clearTimeout(titleSearchTimer);
  titleSearchTimer = setTimeout(search, 250);
}

onUnmounted(() => clearTimeout(titleSearchTimer));

watch(active, () => {
  keyword.value = '';
  mode.value = '';
  if (active.value !== 'material-type') void loadKeywordMaterialTypes();
  rows.value = [];
  titleRows.value = [];
  boardRows.value = [];
  total.value = 0;
  if (active.value === 'department' && !directoryDepartments.value.length) {
    void listPptReportDepartments().then(options => {
      directoryDepartments.value = options.map(item => item.name);
    }).catch(() => undefined);
  }
  search();
}, { immediate: true });
watch([page, size], () => void load());

const titleForm = ref({ originalName: undefined as string | undefined, name: '', section: '', materialType: '', materialTypes: [] as string[],
  handlerUserIds: [] as string[] });
/** 读取配置项关联的材料类型，兼容旧的单类型数据。 */
function configuredMaterialTypes(row: { materialType: string; materialTypes?: string[] }) {
  return row.materialTypes ?? (row.materialType ? [row.materialType] : []);
}
/** 按现有记录或筛选条件初始化表单的材料类型。 */
function initialMaterialTypes(row?: { materialType: string; materialTypes?: string[] }) {
  return row ? [...configuredMaterialTypes(row)] : materialTypeFilter.value ? [materialTypeFilter.value] : [];
}

const recognitionScope = ref<PptRecognitionScope>({ scope: 'FULL' });
const recognitionEditor = ref<InstanceType<typeof PptRecognitionSettings>>();
const selectedBoard = computed(() => sections.value.find(board => board.name === titleForm.value.section));
const boardConfigUrl = computed(() => router.resolve({ path: route.path, query: { tab: 'board' } }).href);
const knownTitleHandlers = ref(new Map<string, string>());
const titleHandlerReuseOpen = ref(false);
const titleHandlerReuseError = ref('');
const titleHandlerOptions = computed(() => {
  const options = new Map(titleForm.value.handlerUserIds.map(id => [id, knownTitleHandlers.value.get(id) ?? id]));
  for (const person of people.value) {
    options.set(person.userId, [contactLabel(person.userId, person.name), person.department].filter(Boolean).join(' · '));
  }
  return [...options];
});

/** 保留已选标题经办人的显示名称。 */
function rememberTitleHandlers(ids: string[]) {
  const options = new Map(titleHandlerOptions.value);
  knownTitleHandlers.value = new Map(ids.map(id => [id, options.get(id) ?? id]));
}

/** 打开标题经办人复用弹窗并清理上次操作状态。 */
function openTitleHandlerReuse() {
  titleHandlerReuseError.value = '';
  titleHandlerReuseOpen.value = true;
}

/** 合并复用所得的标题经办人并去重。 */
function applyTitleHandlerReuse(_sourceTitle: string, peopleToAdd: PptPerson[]) {
  const merged = new Map(titleForm.value.handlerUserIds.map(id => [id, knownTitleHandlers.value.get(id) ?? id]));
  for (const person of peopleToAdd) {
    merged.set(person.userId, [contactLabel(person.userId, person.name), person.department].filter(Boolean).join(' · '));
  }
  titleForm.value.handlerUserIds = [...merged.keys()];
  knownTitleHandlers.value = merged;
  titleHandlerReuseOpen.value = false;
}

/** 格式化材料或配置的维护时间。 */
function dateText(value?: string) {
  return value?.replace('T', ' ').slice(0, 19) ?? '';
}

/** 读取标题相关配置最近一次维护时间。 */
function titleUpdated(row: TitleRow) {
  return [row.section?.updatedAt, row.scope?.updatedAt]
    .filter((value): value is string => !!value).sort().pop();
}

/** 打开配置编辑窗口并初始化表单。 */
function edit(entry?: Entry) {
  if (!canMaintain(active.value, active.value === 'department' ? entry?.target : undefined)) return;
  editKind.value = active.value;
  form.value = entry ? { ...entry } : { name: '', target: '' };
  if (editKind.value === 'department') {
    form.value.materialTypes = [...(entry?.materialTypes ?? (materialTypeFilter.value ? [materialTypeFilter.value] : []))];
    void loadKeywordMaterialTypes();
    resetDepartmentHandlerSearch();
    departmentHandlerPeople.value = [...(entry?.handlers ?? [])];
  }
  materialEditorRules.value = [];
  materialEditorRulesState.value = 'ready';
  const rulesRequest = ++materialEditorRulesRequest;
  resetMaterialEditorReminder();
  materialEditorSectionMode.value = entry?.id != null ? (materialSectionModes.value[entry.id] ?? 'TITLE') : 'TITLE';
  materialEditorNotificationFields.value = {
    ...defaultNotificationFields, ...(entry?.id != null ? materialNotificationFields.value[entry.id] : {}),
  };
  if (active.value === 'material-type' && entry?.id != null) {
    const settings = reminderSettings.value[entry.id];
    if (settings) {
      Object.assign(materialEditorReminder, settings, { notificationEnabled: settings.notificationEnabled !== false });
      const windows = reminderWindows(settings);
      materialEditorWeekly.value = !windows[0].daily;
      materialEditorWindows.value = windows.map(({ startMinute, endMinute }) => ({
        id: ++reminderWindowId,
        startDay: Math.floor(startMinute / 1440), startTime: clockText(startMinute),
        endDay: Math.floor(endMinute / 1440), endTime: clockText(endMinute),
      }));
    }
  }
  if (active.value === 'material-type' && entry) {
    materialEditorRulesState.value = 'loading';
    void listPptMaterialIgnoreRules(entry.name).then(rules => {
      if (rulesRequest !== materialEditorRulesRequest) return;
      materialEditorRules.value = rules;
      materialEditorRulesState.value = 'ready';
    }).catch(() => {
      if (rulesRequest === materialEditorRulesRequest) materialEditorRulesState.value = 'failed';
    });
  }
  editorOpen.value = true;
}

/** 初始化标题配置弹窗，供查看或维护板块、解析范围和经办人。 */
async function editTitle(row?: TitleRow) {
  editKind.value = 'section';
  titleForm.value = {
    originalName: row?.name, name: row?.name ?? '', section: row?.section?.target ?? '',
    materialType: row?.materialType ?? (materialTypeFilter.value || ''),
    materialTypes: initialMaterialTypes(row),
    handlerUserIds: [],
  };
  titleHandlerReuseOpen.value = false;
  titleHandlerReuseError.value = '';
  recognitionScope.value = {
    scope: row?.scope?.target && isPptRecognitionMode(row.scope.target) ? row.scope.target : 'FULL',
    upperLimitRatio: row?.scope?.upperLimitRatio, firstRow: row?.scope?.firstRow, lastRow: row?.scope?.lastRow,
  };
  editorOpen.value = true;
  sectionsReady.value = false;
  if (!row) {
    knownTitleHandlers.value.clear();
    void searchPeople('');
  }
  await loadSections();
}

/** 打开正式板块及默认联系人的编辑窗口。 */
function editBoard(row?: BoardRow) {
  editKind.value = 'board';
  const sortNo = row?.sortNo ?? row?.sharedSortNo ?? null;
  boardForm.value = { originalName: row?.name ?? '', name: row?.name ?? '', owner: row?.owner ?? '', materialType: row?.materialType ?? '', materialTypes: initialMaterialTypes(row), create: !row, sortNo };
  showOptionalBoardSortNo.value = sortNo != null;
  const ids = row?.owner?.split(',') ?? [];
  boardOwnerIds.value = ids;
  const names = row?.ownerName?.split('、') ?? [];
  knownBoardContacts.value = new Map(ids.map((id, index) => [id, names[index] ?? id]));
  editorOpen.value = true;
  void searchPeople('');
}

function changeBoardMaterialType(type?: string) {
  boardForm.value.materialTypes = type ? [type] : [];
  boardForm.value.sortNo = null;
  showOptionalBoardSortNo.value = false;
}

/** 打开指定标题的经办人列表，列表页根据权限提供维护操作。 */
function openHandlers(row: TitleRow) {
  void router.push({ path: '/ppt-anomaly/keyword-config/title-handlers', state: { pptHandlerTitle: row.name, pptMaterialType: row.materialType } });
}

/** 刷新正式板块及默认联系人选项。 */
let sectionRequestId = 0;
/** 加载选中材料类型共同可用的板块。 */
async function loadSections() {
  const id = ++sectionRequestId;
  const { materialTypes, originalName, materialType } = titleForm.value;
  const legacy = originalName !== undefined && !materialType;
  sectionsReady.value = false;
  sections.value = [];
  unavailableSections.value = [];
  if (!materialTypes.length && !legacy) {
    sectionsLoading.value = false;
    return;
  }
  sectionsLoading.value = true;
  try {
    const byType = await Promise.all((legacy ? [''] : materialTypes).map(async type => {
      const query = new URLSearchParams({ materialType: type, legacy: String(legacy) });
      return (await request('/section-options?' + query)).json() as Promise<BoardRow[]>;
    }));
    if (id !== sectionRequestId) return;
    const namesByType = byType.map(rows => new Set(rows.map(board => board.name)));
    sections.value = byType[0].filter(board => namesByType.every(options => options.has(board.name)));
    if (!sections.value.length && materialTypes.length > 1) {
      unavailableSections.value = [...new Set(namesByType.flatMap(names => [...names]))]
        .map(name => ({ name, missingTypes: materialTypes.filter((_, index) => !namesByType[index].has(name)) }));
    }
    if (!sections.value.some(board => board.name === titleForm.value.section)) titleForm.value.section = '';
    sectionsReady.value = true;
  } catch {
    if (id === sectionRequestId && editorOpen.value && editKind.value === 'section') ElMessage.warning('所属板块加载失败，请重试');
  } finally {
    if (id === sectionRequestId) sectionsLoading.value = false;
  }
}

/** 提交当前材料类型、关键字、标题或板块的表单，并刷新对应列表。 */
async function save() {
  if (saving.value || !canMaintainEditor.value) return;
  if (editKind.value === 'department' && (keywordMaterialTypesLoading.value || keywordMaterialTypesError.value)) return;
  if (editKind.value === 'department' && !form.value.materialTypes?.length) {
    ElMessage.warning('请选择至少一种材料类型');
    return;
  }
  const entry = form.value;
  const isTitle = editKind.value === 'section';
  const isBoard = editKind.value === 'board';
  const isMaterialType = editKind.value === 'material-type';
  const legacyTitle = isTitle && titleForm.value.originalName !== undefined && !titleForm.value.materialType;
  if ((isBoard && !boardFieldsVisible.value)
    || (isTitle && !legacyTitle && !titleForm.value.materialTypes.length)) {
    ElMessage.warning('请选择材料类型');
    return;
  }
  if (isBoard && !boardForKeywordMatching.value && !boardForm.value.owner?.trim()) {
    ElMessage.warning('请选择板块联系人');
    return;
  }
  if (isBoard && boardSortNoRequired.value
      && (boardForm.value.sortNo == null || !Number.isInteger(boardForm.value.sortNo) || boardForm.value.sortNo < 1)) {
    ElMessage.warning('章节归属材料类型的板块须填写正整数章节序号');
    return;
  }
  const reminder = isMaterialType ? materialEditorReminderPayload() : undefined;
  if (reminder) {
    const error = windowTimeErrors.value.find(Boolean);
    if (error) {
      ElMessage.warning(error);
      return;
    }
    if (reminder.windows && notificationWindowsOverlap(reminder.windows)) {
      ElMessage.warning('逾期提醒时段不能重叠，请调整后再保存');
      return;
    }
    if (!Number.isInteger(reminder.intervalMinutes) || reminder.intervalMinutes < 1) {
      ElMessage.warning('提醒间隔须为正整数分钟');
      return;
    }
  }
  // 材料类型只要求名称，部门关键字还需选中有权维护的目标部门。
  const valid = isTitle ? titleForm.value.name.trim() && sectionsReady.value && selectedBoard.value
    : isBoard ? boardForm.value.name.trim() : entry.name.trim() && (isMaterialType || canMaintain('department', entry.target));
  if (!valid) {
    ElMessage.warning('请填写完整配置');
    return;
  }
  const recognition = isTitle ? recognitionEditor.value?.prepareSave() : undefined;
  if (isTitle && !recognition) return;
  let ignoreRules: PptMaterialIgnoreRule[] | undefined;
  if (isMaterialType && materialEditorRulesState.value === 'ready') {
    ignoreRules = materialRuleEditor.value?.prepareSave();
    if (!ignoreRules) return;
  }
  const payload = isTitle ? { ...titleForm.value, materialTypes: legacyTitle ? undefined : titleForm.value.materialTypes,
    ...recognitionScope.value, scanRules: recognition?.changedRules }
    : isBoard ? { ...boardForm.value, materialTypes: boardForm.value.create ? boardForm.value.materialTypes : undefined,
      sortNo: boardForKeywordMatching.value ? null : boardForm.value.sortNo }
    : isMaterialType
      ? { name: entry.name, reminder, ignoreRules, sectionMode: materialEditorSectionMode.value, notificationFields: materialEditorNotificationFields.value }
      : { ...entry, handlerUserIds: [...departmentHandlerIds.value] };
  saving.value = true;
  try {
    const path = isTitle ? '/titles' : isBoard ? '/boards'
      : `/${isMaterialType ? 'material-types' : editKind.value}` + (entry.id ? '/' + entry.id : '');
    await request(path, {
      method: !isTitle && !isBoard && entry.id ? 'PUT' : 'POST', body: JSON.stringify(payload),
    });
    if (isMaterialType) invalidateKeywordMaterialTypes();
    editorOpen.value = false;
    ElMessage.success('已保存');
    await load();
  } catch (error) {
    const message = pptConfigErrorMessage(error, '配置保存失败，请重试');
    ElMessage.warning(message === '已有相同的页面标题' && isTitle ? '存在相同的页面标题'
      : message === '已有相同的配置键' && isMaterialType ? '已存在同名材料类型' : message);
  } finally {
    saving.value = false;
  }
}

/** 确认并删除所选配置或标题。 */
async function remove(entry: Entry | TitleRow | BoardRow) {
  const kind = active.value;
  // 部门关键字使用被删除记录的归属部门校验操作入口。
  if (!canMaintain(kind, kind === 'department' ? (entry as Entry).target : undefined)) return;
  if (kind === 'material-type') {
    try {
      const response = await request(`/material-types/${(entry as Entry).id}/department-keyword-references`);
      const { referenced } = await response.json() as { referenced: boolean };
      if (active.value !== kind) return;
      if (referenced) {
        await showMaterialTypeInUse(entry.name);
        return;
      }
    } catch (error) {
      ElMessage.warning(pptConfigErrorMessage(error, '无法确认材料类型是否被引用，请重试'));
      return;
    }
  }
  const types = kind === 'board' || kind === 'section' ? configuredMaterialTypes(entry as BoardRow) : [];
  const label = types.length > 1 ? types.join('、') + '中的「' + entry.name + '」' : '「' + entry.name + '」';
  try {
    await ElMessageBox.confirm('删除' + label + '？', '删除配置', { type: 'warning', customClass: 'ppt-confirm-box' });
  } catch {
    return;
  }
  try {
    await request(kind === 'board' ? '/boards?' + new URLSearchParams({ name: entry.name, materialType: (entry as BoardRow).materialType })
      : kind === 'section' ? '/titles?' + new URLSearchParams({ name: entry.name, materialType: (entry as TitleRow).materialType })
      : `/${kind}/${(entry as Entry).id}`, { method: 'DELETE' });
    if (kind === 'material-type') invalidateKeywordMaterialTypes();
    if (active.value !== kind) return;
    if ((kind === 'board' ? boardRows.value.length : kind === 'section' ? titleRows.value.length : rows.value.length) === 1 && page.value > 1) page.value--;
    else await load();
  } catch (error) {
    ElMessage.warning(pptConfigErrorMessage(error, '配置删除失败，请重试'));
  }
}

/** 提示材料类型仍被部门关键字引用。 */
async function showMaterialTypeInUse(name: string) {
  await ElMessageBox.alert(
    `「${name}」正在被部门关键字使用。请到「部门关键字配置」调整相关关键字的材料类型后，再删除此类型。`,
    '材料类型无法删除',
    { type: 'warning', customClass: 'ppt-confirm-box ppt-material-type-in-use', confirmButtonText: '知道了' },
  ).catch(() => undefined);
}
</script>

<template>
  <section class="config-page">
    <h2>参数配置</h2>
    <el-card shadow="never" body-class="config-card-body">
      <el-tabs v-model="active">
        <el-tab-pane v-for="item in visibleTabs" :key="item.key" :name="item.key" :label="item.label" />
      </el-tabs>
      <div v-if="active === 'department' || active === 'feedback-supervisors'" class="department-routing-note">
        <el-icon aria-hidden="true"><User /></el-icon>
        <p>启用「关键字经办人」后优先使用命中关键字的经办人。开关关闭或没有可用经办人时，使用「板块配置」中为该材料类型和命中部门设置的兜底规则。</p>
      </div>
      <el-button v-if="(active === 'report-notification' || active === 'feedback-supervisors') && keywordMaterialTypesError"
        link type="primary" @click="loadKeywordMaterialTypes">重新加载材料类型</el-button>
      <PptReportNotificationConfig v-if="active === 'report-notification'" v-model:material-type="materialTypeFilter"
        :material-types="keywordMaterialTypes" :material-types-loading="keywordMaterialTypesLoading" />
      <!-- 督办关系增减可能改变当前账号的可维护部门。 -->
      <PptFeedbackSupervisorConfig v-else-if="active === 'feedback-supervisors'" v-model:material-type="materialTypeFilter"
        :material-types="keywordMaterialTypes" :material-types-loading="keywordMaterialTypesLoading"
        :feedback-address-types="feedbackAddressTypes"
        :can-manage-all-configurations="canManageAllConfigurations" @changed="loadPermissions" />
      <el-config-provider v-else size="small">
        <form class="config-filters" @submit.prevent="search">
          <PptListFilterBar>
            <el-input v-model="keyword" class="ppt-filter-search" :prefix-icon="Search" clearable aria-label="搜索配置"
              @input="scheduleTitleSearch"
              :placeholder="active === 'section' ? '搜索页面标题或所属板块' : active === 'board' ? '搜索板块或负责人'
                : active === 'material-type' ? '搜索材料类型' : '搜索匹配关键字'" />
            <el-select v-if="active !== 'material-type'" v-model="materialTypeFilter" class="ppt-filter-select"
              filterable clearable placeholder="全部材料类型" aria-label="筛选材料类型"
              :loading="keywordMaterialTypesLoading" @change="search">
              <el-option v-for="name in keywordMaterialTypes" :key="name" :label="name" :value="name" />
            </el-select>
            <el-button v-if="active !== 'material-type' && keywordMaterialTypesError" link type="primary"
              @click="loadKeywordMaterialTypes">重新加载材料类型</el-button>
            <el-select v-if="active === 'department'" v-model="departmentFilter" class="ppt-filter-select"
              filterable clearable :disabled="!departmentFilterReady" placeholder="全部部门" aria-label="筛选部门" @change="search">
              <el-option v-for="name in departmentOptions" :key="name" :label="name" :value="name" />
            </el-select>
            <el-select v-if="active === 'section'" v-model="mode" class="ppt-filter-select" clearable
              placeholder="全部识别范围" aria-label="识别范围" @change="search">
              <el-option v-for="[key, label] in pptManualRecognitionOptions" :key="key" :label="label" :value="key" />
            </el-select>
            <el-button v-if="active !== 'section'" native-type="submit">筛选</el-button>
            <el-button v-if="active === 'department' && canMaintainActive" @click="openDepartmentImport">导入</el-button>
            <el-button v-if="canMaintainActive" type="primary" @click="active === 'section' ? editTitle() : active === 'board' ? editBoard() : edit()">新增</el-button>
          </PptListFilterBar>
        </form>
        <el-table v-if="active === 'section'" v-loading="loading" :data="titleRows" :row-key="configRowKey">
          <el-table-column label="材料类型" min-width="130">
            <template #default="{ row }">{{ configuredMaterialTypes(row).join('、') || '历史默认' }}</template>
          </el-table-column>
          <el-table-column prop="name" label="页面标题" min-width="124" show-overflow-tooltip />
          <el-table-column label="识别范围" min-width="140">
            <template #default="{ row }">{{ titleScopeLabel(row.scope) }}</template>
          </el-table-column>
          <el-table-column label="所属板块" min-width="76" show-overflow-tooltip>
            <template #default="{ row }">{{ row.section?.target }}</template>
          </el-table-column>
          <el-table-column label="板块联系人" min-width="112" show-overflow-tooltip>
            <template #default="{ row }">{{ row.contact ? contactLabel(row.contact.target, row.ownerName) : '—' }}</template>
          </el-table-column>
          <el-table-column label="更新时间" width="168" class-name="config-date">
            <template #default="{ row }">{{ dateText(titleUpdated(row)) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="195" fixed="right">
            <template #default="{ row }">
              <div class="row-actions">
                <el-button link type="primary" @click="editTitle(row)">{{ canMaintainActive ? '编辑' : '查看' }}</el-button>
                <el-button link type="primary" @click="openHandlers(row)">{{ canMaintainActive ? '设置标题经办人' : '查看标题经办人' }}</el-button>
                <el-button v-if="canMaintainActive" link type="danger" @click="remove(row)">删除</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
        <el-table v-else-if="active === 'board'" v-loading="loading" :data="boardRows" :row-key="configRowKey"
          :empty-text="canMaintainActive && !applied.keyword && keywordSectionModes[applied.materialType] === 'NONE'
            ? '暂无板块，可点击「新增」自定义板块名称' : undefined">
          <el-table-column label="材料类型" min-width="130">
            <template #default="{ row }">{{ configuredMaterialTypes(row).join('、') || '历史默认' }}</template>
          </el-table-column>
          <el-table-column prop="name" label="板块名称" min-width="180" />
          <el-table-column label="章节序号" width="96" align="center">
            <template #default="{ row }">{{ row.sortNo ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="板块联系人" min-width="180">
            <template #default="{ row }">{{ row.owner ? contactLabel(row.owner, row.ownerName) : '—' }}</template>
          </el-table-column>
          <el-table-column v-if="canMaintainActive || canMaintain('department')" label="操作" min-width="215">
            <template #default="{ row }">
              <div class="row-actions">
                <el-button v-if="canMaintainActive" link type="primary" @click="editBoard(row)">编辑</el-button>
                <el-button v-if="canMaintainActive" link type="danger" @click="remove(row)">删除</el-button>
                <el-button v-if="canMaintain('department') && boardRoutingType(row)"
                  link type="primary" @click="openBoardHandlers(row)">设置板块经办人</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
        <el-table v-else v-loading="loading" :data="rows" row-key="id">
          <el-table-column v-if="active === 'department'" label="材料类型" min-width="180">
            <template #default="{ row }">{{ row.materialTypes?.length ? row.materialTypes.join('、') : '未配置' }}</template>
          </el-table-column>
          <el-table-column prop="name" :label="active === 'material-type' ? '材料类型' : '匹配关键字'" min-width="180" />
          <el-table-column v-if="active === 'material-type'" label="默认板块归属" width="120">
            <template #default="{ row }">{{ sectionModeLabels[materialSectionModes[row.id] ?? 'TITLE'] }}</template>
          </el-table-column>
          <el-table-column v-if="active === 'material-type'" label="逾期提醒时段" min-width="286">
            <template #default="{ row }">
              <div v-if="reminderSettings[row.id]">
                <div v-for="window in reminderWindows(reminderSettings[row.id]!)" :key="`${window.startMinute}-${window.endMinute}`" class="schedule-display">
                  <el-icon><Clock /></el-icon> {{ scheduleText(window) }}
                </div>
                <span class="schedule-interval-summary">
                  {{ reminderSettings[row.id]?.intervalMinutes }} 分钟/次
                </span>
              </div>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="active === 'material-type'" label="通知总开关" width="108" align="center">
            <template #default="{ row }">
              <el-switch v-if="reminderSettings[row.id]" :model-value="reminderSettings[row.id]?.notificationEnabled !== false"
                size="default" :width="50" inline-prompt active-text="开启" inactive-text="关闭"
                :loading="savingReminderRows.has(row.id)" :disabled="!canMaintainActive"
                :aria-label="`${row.name}通知总开关`"
                @change="(value: unknown) => updateNotificationSwitch(row.id, 'notificationEnabled', value === true)" />
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="active === 'material-type'" label="自动逾期提醒" width="118" align="center">
            <template #default="{ row }">
              <el-switch v-if="reminderSettings[row.id]" :model-value="reminderSettings[row.id]?.enabled"
                size="default" :width="50" inline-prompt active-text="开启" inactive-text="关闭"
                :loading="savingReminderRows.has(row.id)" :disabled="!canMaintainActive || reminderSettings[row.id]?.notificationEnabled === false"
                :aria-label="`${row.name}自动逾期提醒`"
                @change="(value: unknown) => updateNotificationSwitch(row.id, 'enabled', value === true)" />
              <el-button v-else-if="canMaintainActive" link type="primary" :loading="savingReminderRows.has(row.id)"
                :aria-label="`${row.name}设置自动逾期提醒`" @click="updateNotificationSwitch(row.id, 'enabled', true)">—</el-button>
              <span v-else>—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="active === 'department'" prop="target" label="部门" min-width="160" />
          <el-table-column v-if="active === 'department'" label="关键字经办人" min-width="230">
            <template #default="{ row }">
              <PptPeoplePreview :people="row.handlers ?? []" :title="`${row.name} · 关键字经办人`" empty-text="" />
            </template>
          </el-table-column>
          <el-table-column label="更新时间" width="168" class-name="config-date">
            <template #default="{ row }">{{ dateText(row.updatedAt) }}</template>
          </el-table-column>
          <el-table-column v-if="showConfigActions" label="操作" width="96" fixed="right">
            <template #default="{ row }">
              <div v-if="active !== 'department' || canMaintain('department', row.target)" class="row-actions">
                <el-button link type="primary" @click="edit(row)">编辑</el-button>
                <el-button link type="danger" @click="remove(row)">删除</el-button>
              </div>
              <span v-else class="unavailable-action">—</span>
            </template>
          </el-table-column>
        </el-table>
        <el-pagination v-model:current-page="page" v-model:page-size="size" :total="total"
          :page-sizes="[10, 20, 50, 100]" layout="total, sizes, prev, pager, next" />
      </el-config-provider>
    </el-card>
    <el-dialog v-model="importOpen" title="导入部门关键字" width="min(540px, 94vw)"
      class="ppt-dialog department-import-dialog"
      align-center append-to-body destroy-on-close :close-on-click-modal="false"
      :show-close="!importing" :close-on-press-escape="!importing">
      <div class="department-import-content">
        <div class="department-import-template">
          <el-link :href="`${base}/department/template`" :icon="Download" type="primary">下载 Excel 模板</el-link>
          <p>在第一个工作表填写「匹配关键字」和「部门」，每行一条。已有关键字会提示冲突。</p>
          <p>「经办人统一认证号」可留空，支持跨部门填写。多人用逗号分隔，留空时使用命中部门的兜底规则。</p>
          <p>「材料类型」必填。多个已配置的类型用逗号或单元格内换行分隔。旧模板若无此列，按导入时已有的材料类型填写。</p>
        </div>
        <label class="department-file-picker"
          :class="{ 'is-selected': importFile, 'is-importing': importing }">
          <input type="file" accept=".xlsx,.xls"
            :aria-label="importFile ? '更换部门关键字 Excel 文件' : '选择部门关键字 Excel 文件'"
            aria-describedby="department-import-file-detail" :disabled="importing" @change="selectDepartmentFile" />
          <el-icon class="department-file-icon" aria-hidden="true">
            <Document v-if="importFile" />
            <UploadFilled v-else />
          </el-icon>
          <strong>{{ importFile ? '更换文件' : '选择 Excel 文件' }}</strong>
          <span id="department-import-file-detail" class="department-file-detail" aria-live="polite">
            {{ importFile?.name || '支持 .xlsx 和 .xls 格式' }}
          </span>
        </label>
        <el-alert v-if="importError" :title="importError" type="warning" :closable="false" />
      </div>
      <template #footer>
        <el-button :disabled="importing" @click="importOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!importFile" :loading="importing" @click="importDepartmentKeywords">确认导入</el-button>
      </template>
    </el-dialog>
    <el-dialog
      v-model="editorOpen"
      :title="`${!canMaintainEditor ? '查看' : (isTitleEditor ? titleForm.originalName !== undefined : editKind === 'board' ? !boardForm.create : form.id) ? '编辑' : '新增'}${tab.label}`"
      class="ppt-dialog"
      :class="{ 'material-type-editor': editKind === 'material-type' }"
      :width="editKind === 'material-type' ? 'min(760px, 94vw)' : isTitleEditor ? 'min(680px, 94vw)' : 'min(540px, 94vw)'"
      align-center append-to-body destroy-on-close
      :show-close="!saving" :close-on-press-escape="!saving" :close-on-click-modal="false"
    >
      <el-form :id="editKind === 'material-type' ? 'material-type-form' : undefined"
        label-position="top" :disabled="saving || !canMaintainEditor" @submit.prevent="save">
        <template v-if="editKind === 'section'">
          <el-form-item label="页面标题" required><el-input v-model="titleForm.name" maxlength="512" /></el-form-item>
          <el-form-item label="材料类型" required>
            <span v-if="titleForm.originalName !== undefined && !titleForm.materialType">历史默认</span>
            <el-select v-else v-model="titleForm.materialTypes" multiple filterable clearable
              placeholder="请选择材料类型" @change="loadSections">
              <el-option v-for="name in keywordMaterialTypes" :key="name" :label="name" :value="name" />
            </el-select>
          </el-form-item>
          <el-form-item label="所属板块" required>
            <el-select v-if="sectionsReady || sectionsLoading" v-model="titleForm.section" filterable
              :disabled="sectionsLoading || (!sections.length && !unavailableSections.length)" :loading="sectionsLoading"
              :placeholder="sectionsReady && !sections.length ? '暂无可用板块' : '搜索或选择已有板块'">
              <el-option v-for="section in sections" :key="section.name" :value="section.name" :label="section.name" />
              <el-option v-for="section in unavailableSections" :key="section.name" :value="section.name"
                :label="`${section.name}（未关联 ${section.missingTypes.join('、')}）`" disabled />
            </el-select>
            <el-button v-else-if="titleForm.materialTypes.length || titleForm.originalName !== undefined" @click="loadSections">重新加载板块</el-button>
            <span v-else>请先选择材料类型</span>
            <div v-if="sectionsReady && !sections.length" class="title-board-empty">
              <span v-if="titleForm.materialTypes.length > 1">所选材料类型没有共同板块。请在板块配置中让同一个板块覆盖全部所选类型。</span>
              <span v-else>当前材料类型暂无板块，请先配置板块。</span>
              <div v-if="canMaintainEditor" class="title-board-actions">
                <el-button tag="a" :href="boardConfigUrl" target="_blank" rel="noopener" link type="primary">打开板块配置</el-button>
                <el-button link type="primary" native-type="button" @click="loadSections">刷新板块</el-button>
              </div>
            </div>
          </el-form-item>
          <el-form-item v-if="sectionsReady && titleForm.section" label="板块联系人">
            <span aria-live="polite">{{ selectedBoard?.owner ? contactLabel(selectedBoard.owner, selectedBoard.ownerName ?? undefined) : '—' }}</span>
          </el-form-item>
          <PptRecognitionSettings v-if="editorOpen" ref="recognitionEditor" v-model="recognitionScope"
            :original-title="titleForm.originalName" :material-type="titleForm.materialType" :editable="canMaintainEditor" notice-type="warning" />
          <el-form-item v-if="titleForm.originalName === undefined" label="标题经办人">
            <div class="title-handler-editor">
              <el-select v-model="titleForm.handlerUserIds" multiple filterable remote :reserve-keyword="false" :remote-method="searchPeople"
                :loading="peopleLoading" placeholder="搜索姓名或用户 ID，可稍后补充" @change="rememberTitleHandlers">
                <el-option v-for="[id, label] in titleHandlerOptions" :key="id" :value="id" :label="label" />
              </el-select>
              <el-button class="title-handler-reuse-button" plain type="primary" @click="openTitleHandlerReuse">复用其他标题经办人</el-button>
            </div>
            <small class="title-handler-hint">可直接搜索添加，也可从已有标题追加经办人，人员会随标题一起保存。</small>
          </el-form-item>
        </template>
        <template v-else-if="editKind === 'board'">
          <el-form-item label="材料类型" :required="boardForm.create">
            <el-select v-if="boardForm.create" :model-value="boardForm.materialTypes[0] ?? ''" filterable clearable
              :loading="keywordMaterialTypesLoading" placeholder="请选择材料类型"
              @update:model-value="changeBoardMaterialType">
              <el-option v-for="name in keywordMaterialTypes" :key="name" :label="name" :value="name" />
            </el-select>
            <span v-else>{{ boardForm.materialTypes.join('、') || '历史默认' }}</span>
            <el-button v-if="boardForm.create && keywordMaterialTypesError" link type="primary"
              @click="loadKeywordMaterialTypes">加载失败，重试</el-button>
          </el-form-item>
          <template v-if="boardFieldsVisible">
            <el-form-item label="板块名称" required>
              <el-input v-model="boardForm.name" maxlength="512" />
              <small v-if="boardForKeywordMatching">每种材料类型最多配置一个板块。名称仅用于展示，识别按部门关键字匹配。</small>
            </el-form-item>
            <el-form-item v-if="!boardForKeywordMatching && (boardSortNoRequired || showOptionalBoardSortNo || boardForm.sortNo != null)"
              label="章节序号" :required="boardSortNoRequired">
              <el-input-number v-model="boardForm.sortNo" :min="1" :max="2147483647" :precision="0"
                aria-label="板块章节序号" />
              <small>部门按章节归属时，第 N 章归属到章节序号为 N 的板块。</small>
              <small>同一材料类型的各版本共用章节归属配置，每个章节序号只能对应一个板块。</small>
              <small v-if="boardForm.materialTypes.some(type => keywordSectionModes[type] === 'NONE')">
                序号仅应用于支持章节归属的关联材料类型。
              </small>
            </el-form-item>
            <el-form-item label="板块联系人" :required="!boardForKeywordMatching">
              <el-select :model-value="boardOwnerIds" multiple filterable remote clearable :reserve-keyword="false"
                :remote-method="searchPeople" :loading="peopleLoading" placeholder="搜索并选择一位或多位联系人"
                @update:model-value="selectBoardOwners">
                <el-option v-for="[id, name] in boardOwnerOptions" :key="id" :value="id" :label="contactLabel(id, name)" />
              </el-select>
              <small>材料内容的咨询对象。</small>
            </el-form-item>
            <el-form-item v-if="!boardForKeywordMatching && !boardSortNoRequired && !showOptionalBoardSortNo && boardForm.sortNo == null">
              <el-button link type="primary" @click="showOptionalBoardSortNo = true">设置部门章节序号</el-button>
            </el-form-item>
          </template>
        </template>
        <template v-else>
          <el-form-item :label="editKind === 'material-type' ? '材料类型名称' : '匹配关键字'" required>
            <el-input v-model="form.name" maxlength="512" />
          </el-form-item>
          <template v-if="editKind === 'material-type'">
            <el-form-item label="默认板块归属">
              <el-radio-group v-model="materialEditorSectionMode" class="section-mode-options" aria-label="默认板块归属">
                <el-radio v-for="(label, value) in sectionModeLabels" :key="value" :value="value" border>
                  {{ label }}
                </el-radio>
              </el-radio-group>
              <p class="material-option-hint">{{ sectionModeDescriptions[materialEditorSectionMode] }} 已单独配置的部门优先使用自己的规则。</p>
            </el-form-item>
            <PptInlineIgnoreRules ref="materialRuleEditor" :key="materialEditorRulesRequest" v-model="materialEditorRules"
              :state="materialEditorRulesState" :readonly="!canMaintainEditor || saving" empty-text="材料类型暂无忽略规则。">
              <template #description><small>可选，创建后也可以单独维护</small></template>
            </PptInlineIgnoreRules>
            <fieldset class="material-notice-options">
              <legend>通知附加信息</legend>
              <div class="material-notice-grid" aria-describedby="material-notice-hint">
                <el-checkbox v-model="materialEditorNotificationFields.feedbackAddress" border>云文档反馈地址</el-checkbox>
                <el-checkbox v-model="materialEditorNotificationFields.newsAddress" border>网讯地址</el-checkbox>
                <el-checkbox v-model="materialEditorNotificationFields.detailAddress" border>明细地址</el-checkbox>
                <el-checkbox v-model="materialEditorNotificationFields.materialContact" border>材料联系人</el-checkbox>
              </div>
              <p id="material-notice-hint" class="material-option-hint">请在「部门配置」中维护云文档反馈地址，再在上传时勾选「通过云文档反馈」。其他已勾选的信息可在上传时填写。</p>
            </fieldset>
            <fieldset class="material-notice-options">
              <legend>组织督办通知</legend>
              <el-checkbox v-model="materialEditorNotificationFields.supervisorReport">材料分解完成后通知组织督办人</el-checkbox>
              <p class="material-option-hint">按部门发送分析稿和 PPT 原稿，受下方通知总开关控制。</p>
            </fieldset>
            <div class="material-reminder-editor">
              <div class="notification-heading">
                <div>
                  <strong>通知设置</strong>
                  <span>控制此类型的自动分析通知、组织督办通知、完成报告和逾期提醒</span>
                </div>
                <el-switch v-model="materialEditorReminder.notificationEnabled" aria-label="通知总开关"
                  size="default" :width="50" inline-prompt active-text="开启" inactive-text="关闭" />
              </div>
              <div class="reminder-editor-fields">
                <div class="notification-period">
                  <div>
                    <strong>逾期提醒时段</strong>
                    <small>仅限制逾期提醒，按北京时间计算</small>
                  </div>
                  <el-radio-group v-model="materialEditorWeekly" aria-label="逾期提醒时段设置方式">
                    <el-radio-button :value="false">当周每天</el-radio-button>
                    <el-radio-button :value="true">按星期设置</el-radio-button>
                  </el-radio-group>
                </div>
                <div class="reminder-windows">
                  <div v-for="(window, index) in materialEditorWindows" :key="window.id" class="reminder-window"
                    :class="{ 'has-weekday': materialEditorWeekly, 'can-remove': materialEditorWindows.length > 1,
                      'invalid-notice-window': windowTimeErrors[index] }">
                    <div class="schedule-endpoint">
                      <span>开始</span>
                      <el-select v-if="materialEditorWeekly" v-model="window.startDay" :aria-label="`时段 ${index + 1} 开始星期`">
                        <el-option v-for="(day, dayIndex) in weekdays" :key="day" :label="day" :value="dayIndex" />
                      </el-select>
                      <el-time-picker v-model="window.startTime" format="HH:mm" value-format="HH:mm" :clearable="false" :aria-label="`时段 ${index + 1} 开始时间`" />
                    </div>
                    <div class="schedule-endpoint">
                      <span>结束</span>
                      <el-select v-if="materialEditorWeekly" v-model="window.endDay" :aria-label="`时段 ${index + 1} 结束星期`">
                        <el-option v-for="(day, dayIndex) in weekdays" :key="day" :label="day" :value="dayIndex" />
                      </el-select>
                      <el-time-picker v-model="window.endTime" format="HH:mm" value-format="HH:mm" :clearable="false" :aria-label="`时段 ${index + 1} 结束时间`" />
                    </div>
                    <el-button v-if="materialEditorWindows.length > 1" class="remove-notice-window" link type="danger"
                      :aria-label="`删除时段 ${index + 1}`" @click="materialEditorWindows.splice(index, 1)">删除</el-button>
                    <small v-if="windowTimeErrors[index]" class="notice-window-error" role="status">{{ windowTimeErrors[index] }}</small>
                  </div>
                </div>
                <div class="notification-period-actions">
                  <el-button plain type="primary" :icon="Plus" @click="addReminderWindow">添加时段</el-button>
                  <div class="schedule-interval-field">
                    <label for="material-editor-reminder-interval">提醒间隔</label>
                    <el-input-number id="material-editor-reminder-interval" v-model="materialEditorReminder.intervalMinutes" :min="1" :max="2147483647" :precision="0" class="reminder-interval" />
                    <span>分钟</span>
                  </div>
                </div>
              </div>
            </div>
          </template>
          <el-form-item v-if="editKind === 'department'" label="部门" required>
            <el-select v-model="form.target" filterable placeholder="选择可维护的部门">
              <el-option v-for="name in keywordDepartmentOptions" :key="name" :label="name" :value="name" />
            </el-select>
          </el-form-item>
          <el-form-item v-if="editKind === 'department'" label="材料类型" required>
            <el-select v-model="form.materialTypes" multiple filterable clearable
              :loading="keywordMaterialTypesLoading" :disabled="keywordMaterialTypesLoading || keywordMaterialTypesError"
              placeholder="请选择材料类型">
              <el-option v-for="name in keywordMaterialTypes" :key="name" :label="name" :value="name" />
            </el-select>
            <el-button v-if="keywordMaterialTypesError" link type="primary" @click="loadKeywordMaterialTypes">加载失败，重试</el-button>
          </el-form-item>
          <div v-if="editKind === 'department'" class="keyword-handler-editor">
            <div class="keyword-handler-picker-heading">
              <label for="keyword-handler-search">关键字经办人</label>
              <span aria-live="polite">已选 {{ departmentHandlerPeople.length }} 人</span>
            </div>
            <el-input id="keyword-handler-search" v-model="departmentHandlerQuery" :prefix-icon="Search" clearable
              placeholder="搜索姓名或认证号" @input="searchDepartmentHandlers" @keydown.enter="preventDepartmentHandlerSearchSubmit" />
            <div v-if="departmentHandlerQuery.trim()" class="keyword-handler-search-results">
              <p v-if="departmentHandlerLoading" class="keyword-handler-status" role="status">正在搜索人员…</p>
              <p v-else-if="departmentHandlerError" class="keyword-handler-status" role="status">
                人员搜索失败
                <el-button link type="primary" @click="searchDepartmentHandlers(departmentHandlerQuery)">重试</el-button>
              </p>
              <p v-else-if="!departmentHandlerMatches.length" class="keyword-handler-status" role="status">没有匹配的人员</p>
              <ul v-else class="keyword-handler-search-list" aria-label="人员搜索结果">
                <li v-for="person in departmentHandlerMatches" :key="person.userId">
                  <el-checkbox :model-value="departmentHandlerIds.has(person.userId)"
                    @change="selectDepartmentHandler(person, $event === true)">
                    {{ contactLabel(person.userId, person.name) }}
                  </el-checkbox>
                  <span v-if="person.department" class="keyword-handler-person-department">{{ person.department }}</span>
                </li>
              </ul>
            </div>
            <ul v-if="departmentHandlerPeople.length" class="keyword-handler-selected" aria-label="已选经办人">
              <li v-for="person in departmentHandlerPeople" :key="person.userId">
                <span>{{ contactLabel(person.userId, person.name) }}</span>
                <el-button link :aria-label="`移除 ${contactLabel(person.userId, person.name)}`"
                  @click="selectDepartmentHandler(person, false)">移除</el-button>
              </li>
            </ul>
            <p class="keyword-handler-hint">可跨部门选择多人。留空时使用命中部门的兜底规则。</p>
          </div>
        </template>
        <div v-if="editKind !== 'material-type'" class="editor-actions" :class="{ 'title-editor-actions': isTitleEditor }">
          <el-button :disabled="saving" @click="editorOpen = false">{{ canMaintainEditor ? '取消' : '关闭' }}</el-button>
          <el-button v-if="canMaintainEditor" native-type="submit" type="primary" :loading="saving"
            :disabled="(isTitleEditor && recognitionEditor?.loading) || (editKind === 'board' && !boardFieldsVisible)
              || (editKind === 'department' && (keywordMaterialTypesLoading || keywordMaterialTypesError))">保存</el-button>
        </div>
      </el-form>
      <template v-if="editKind === 'material-type'" #footer>
        <el-button :disabled="saving" @click="editorOpen = false">{{ canMaintainEditor ? '取消' : '关闭' }}</el-button>
        <el-button v-if="canMaintainEditor" form="material-type-form" native-type="submit" type="primary" :loading="saving">保存</el-button>
      </template>
    </el-dialog>
    <PptTitleHandlerReuseDialog v-model="titleHandlerReuseOpen" title="" :material-type="titleForm.materialTypes[0] || titleForm.materialType" :existing-ids="new Set(titleForm.handlerUserIds)"
      :saving="saving" :error="titleHandlerReuseError" notice-type="warning"
      note="选择一个已配置经办人的标题，将其人员追加到当前新标题。已有人员会自动去重。"
      @apply="applyTitleHandlerReuse" @select="titleHandlerReuseError = ''" />
  </section>
</template>

<style scoped>
.unavailable-action { color: #64748b; }
.config-page { padding: clamp(16px, 2.2vw, 32px); background: #f4f7fb; min-height: 100%; }
h2 { margin: 0 0 14px; font-size: 22px; color: #142441; }
.config-page :deep(.el-card) { border: 1px solid #dfe6f0; border-radius: 14px; box-shadow: 0 4px 16px #22375c0a; }
.config-page :deep(.config-card-body) { padding: clamp(14px, 1.6vw, 24px); }
.config-page :deep(.el-tabs__header) { margin-bottom: 16px; }
.config-page :deep(.el-tabs__item) { height: 42px; font-size: 14px; }
.config-page :deep(.el-table .el-table__cell) { padding-block: 11px; }
.config-page :deep(.el-table .cell) { padding-inline: 12px; }
.config-page :deep(.config-date .cell) { white-space: nowrap; font-variant-numeric: tabular-nums; }
.config-filters { --ppt-filter-width: 186px; margin-bottom: 14px; }
.department-routing-note {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 10px 12px;
  margin-bottom: 14px;
  border: 1px solid #dce8f7;
  border-radius: 8px;
  color: #35547c;
  background: #f3f8ff;
}
.department-routing-note .el-icon { flex-shrink: 0; align-self: center; }
.department-routing-note p { margin: 0; font-size: 13px; line-height: 1.55; }
.keyword-handler-picker-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.keyword-handler-picker-heading span { color: #596980; font-size: 12px; white-space: nowrap; }
.keyword-handler-search-list,
.keyword-handler-selected {
  margin: 0;
  padding: 0;
  overflow-y: auto;
  overflow-wrap: anywhere;
  list-style: none;
}
.keyword-handler-editor {
  display: grid;
  gap: 8px;
  padding: 12px 14px;
  margin-bottom: 16px;
  border: 1px solid #e0e5ed;
  border-radius: 10px;
  background: #fff;
}
.keyword-handler-picker-heading label { color: #26354c; font-size: 14px; font-weight: 600; }
.keyword-handler-search-results { border: 1px solid #e0e5ed; border-radius: 8px; }
.keyword-handler-search-list { max-height: 152px; }
.keyword-handler-search-list li,
.keyword-handler-selected li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 9px;
}
.keyword-handler-search-list li + li,
.keyword-handler-selected li + li { border-top: 1px solid #eef1f5; }
.keyword-handler-search-list :deep(.el-checkbox) { flex: 1; min-width: 0; height: auto; min-height: 28px; }
.keyword-handler-search-list :deep(.el-checkbox__label) { white-space: normal; overflow-wrap: anywhere; }
.keyword-handler-person-department { max-width: 32%; color: #596980; font-size: 12px; text-align: right; }
.keyword-handler-selected { max-height: 136px; border: 1px solid #e8ecf2; border-radius: 8px; }
.keyword-handler-selected .el-button { flex-shrink: 0; }
.keyword-handler-status,
.keyword-handler-hint { margin: 0; color: #52647d; font-size: 12px; line-height: 1.5; }
.keyword-handler-status { min-height: 36px; padding: 8px 10px; }
.row-actions { display: flex; align-items: center; gap: 8px; white-space: nowrap; }
.row-actions .el-button { flex-shrink: 0; margin: 0; }
.title-handler-editor { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 10px; align-items: start; width: 100%; }
.title-handler-reuse-button { min-height: 40px; }
.title-handler-hint { display: block; margin-top: 6px; color: #7b8799; font-size: 12px; line-height: 1.5; }
@media (max-width: 640px) { .title-handler-editor { grid-template-columns: 1fr; } .title-handler-reuse-button { justify-self: start; } }
:global(.material-type-editor.el-dialog .el-dialog__footer) {
  flex-shrink: 0;
  padding: 12px var(--ppt-dialog-gutter);
  border-top: 1px solid #e3eaf4;
  background: #fff;
}
.section-mode-options {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  width: 100%;
}
.section-mode-options :deep(.el-radio),
.material-notice-grid :deep(.el-checkbox) {
  height: auto;
  min-height: 40px;
  margin: 0;
  padding: 8px 12px;
  border-radius: 8px;
  background: #fff;
}
.section-mode-options :deep(.el-radio.is-checked),
.material-notice-grid :deep(.el-checkbox.is-checked) {
  background: #eef4ff;
}
.material-option-hint {
  width: 100%;
  margin: 8px 0 0;
  color: #52647d;
  font-size: 12px;
  line-height: 1.55;
}
.material-notice-options {
  min-width: 0;
  margin: 18px 0 0;
  padding: 10px 12px 12px;
  border: 1px solid #dce6f3;
  border-radius: 12px;
  background: #f7faff;
}
.material-notice-options legend {
  padding: 0 5px;
  color: #243858;
  font-weight: 600;
}
.material-notice-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
@media (max-width: 620px) {
  .material-notice-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 420px) {
  .section-mode-options { grid-template-columns: 1fr; }
}
.material-reminder-editor {
  margin-top: 18px;
  border: 1px solid #dce6f3;
  border-radius: 12px;
  background: #f7faff;
}
.notification-heading,
.notification-period,
.notification-period-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
}
.notification-heading {
  padding: 12px 16px;
  border-bottom: 1px solid #dce6f3;
  color: #243858;
}
.notification-heading > div,
.notification-period > div:first-child {
  display: grid;
  min-width: 0;
  gap: 2px;
}
.notification-heading span,
.notification-period small {
  color: #52647d;
  font-size: 12px;
  line-height: 1.5;
}
.notification-heading :deep(.el-switch) { flex: none; }
.reminder-editor-fields { display: grid; gap: 12px; padding: 14px 16px; }
.notification-period { flex-wrap: wrap; color: #243858; }
.reminder-windows { display: grid; gap: 8px; }
.reminder-window {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  align-items: center;
  gap: 8px 16px;
  padding: 10px 12px;
  border: 1px solid #dce6f3;
  border-radius: 8px;
  background: #fff;
}
.reminder-window.can-remove { grid-template-columns: repeat(2, minmax(0, 1fr)) auto; }
.invalid-notice-window { border-color: var(--el-color-warning-light-5); }
.notice-window-error { grid-column: 1 / -1; color: var(--el-color-warning-dark-2); font-size: 12px; }
.notification-period-actions { flex-wrap: wrap; }
.el-pagination { margin-top: 10px; justify-content: flex-end; flex-wrap: wrap; }
.title-board-empty { display: grid; width: 100%; gap: 4px; margin-top: 6px; color: #52627a; line-height: 1.5; }
.title-board-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 12px; }
.title-board-actions .el-button { min-height: 24px; margin: 0; }
.title-board-actions a.el-button { text-decoration: none; }
.editor-actions { display: flex; justify-content: flex-end; padding-top: 16px; border-top: 1px solid #e3eaf4; }
.title-editor-actions { position: sticky; bottom: -20px; z-index: 1; padding-bottom: 10px; background: var(--el-dialog-bg-color, #fff); }
.department-import-content { display: grid; gap: 16px; }
.department-import-template {
  padding: 12px 14px;
  border: 1px solid #e3eaf4;
  border-radius: 10px;
  background: #f5f8fd;
}
.department-import-template .el-link { font-weight: 600; }
.department-import-template p { margin: 6px 0 0; color: #52647c; line-height: 1.6; }
.department-file-picker {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  justify-items: center;
  gap: 6px;
  padding: 18px 14px;
  border: 1px dashed #a6b8d3;
  border-radius: 10px;
  text-align: center;
  color: var(--el-color-primary);
  background: #fafcff;
}
.department-file-picker input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  margin: 0;
  opacity: 0;
  cursor: pointer;
}
.department-file-picker:focus-within { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.department-file-picker:not(.is-importing):hover,
.department-file-picker.is-selected { border-color: var(--el-color-primary); background: #eff5ff; }
.department-file-picker.is-importing input { cursor: wait; }
.department-file-icon {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: #e6eeff;
  font-size: 21px;
}
.department-file-detail { min-width: 0; max-width: 100%; color: #52647c; overflow-wrap: anywhere; }
:global(.department-import-dialog .el-dialog__footer) {
  flex-shrink: 0;
  padding: 12px var(--ppt-dialog-gutter) 16px;
  border-top: 1px solid #e3eaf4;
}
.config-page :deep(.el-table) {
  border: 1px solid #e2eaf5;
  border-radius: 10px;
  --el-table-header-bg-color: #f0f5fc;
  --el-table-row-hover-bg-color: #f5f9ff;
}

.schedule-trigger {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 9px;
  color: #1e50a4;
  background: #eef5ff;
  border: 1px solid #dce8fb;
  border-radius: 7px;
  font: inherit;
  font-variant-numeric: tabular-nums;
  cursor: pointer;
}

.schedule-trigger:hover,
.schedule-trigger:focus-visible {
  border-color: #81a9e8;
  background: #e1edff;
}
.schedule-empty-trigger { min-width: 42px; justify-content: center; }

:global(.el-popper.ppt-schedule-popper) {
  max-width: calc(100vw - 24px);
  padding: 0;
  border: 1px solid #dce6f3;
  border-radius: 12px;
  box-shadow: 0 12px 32px #16355724, 0 2px 6px #16355710;
}

.schedule-editor {
  overflow-y: auto;
  overscroll-behavior: contain;
  border-radius: 11px;
}

.schedule-fields {
  display: grid;
  gap: 10px;
  padding: 12px 16px;
}

.schedule-endpoint {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  align-items: center;
  gap: 8px;
}
.has-weekday .schedule-endpoint { grid-template-columns: auto 76px minmax(0, 1fr); }
.schedule-endpoint > span { color: #435673; font-size: 13px; white-space: nowrap; }
.schedule-endpoint :deep(.el-date-editor),
.schedule-endpoint :deep(.el-select) { min-width: 0; width: 100%; }
@media (max-width: 660px) {
  .reminder-window,
  .reminder-window.can-remove { grid-template-columns: minmax(0, 1fr); }
  .remove-notice-window { justify-self: end; }
}
@media (max-width: 400px) {
  .notification-heading,
  .reminder-editor-fields { padding-inline: 10px; }
  .has-weekday .schedule-endpoint { grid-template-columns: auto 66px minmax(0, 1fr); }
}

.schedule-actions {
  display: flex;
  justify-content: flex-end;
  padding: 10px 16px;
  border-top: 1px solid #e8eef7;
  background: #f7faff;
}

.schedule-interval-summary {
  margin-left: 3px;
  padding-left: 8px;
  border-left: 1px solid #d0dff3;
  color: #486387;
  white-space: nowrap;
}

.schedule-editor-header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid #e8eef7;
  background: #f7faff;
  color: #162b49;
}

.schedule-editor-header > span,
.schedule-interval-field > span {
  color: #536884;
  font-size: 12px;
}

.schedule-interval-field {
  display: flex;
  align-items: center;
  gap: 8px;
}

.schedule-interval-field > label {
  color: #334965;
  white-space: nowrap;
}

.reminder-interval {
  width: 106px;
}
</style>
