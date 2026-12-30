<script setup lang="ts">
/** 例会材料管理页，提供批次、上传确认、全局默认配置维护和原件下载。 */

import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import { useRouter } from 'vue-router';
import { ArrowDown, Document, Download, InfoFilled, Plus, Refresh, Search, Switch, Upload, UploadFilled, WarningFilled } from '@element-plus/icons-vue';
import { ElLoading, ElMessage, ElMessageBox } from 'element-plus';
import type { Options } from '@popperjs/core';
import { confirmPptImport, deleteBatch, setBatchArchived, downloadVersion, getPptTitleRecognitionSettings, listBatchSummaries, listPptMaterialTypes, listPptPeople, listVersions, pptSourceErrorMessage, previewPptImport, previewPptImportImage, previewPptImportRecognition, reviewPptImport, savePptImport, savePptTitleRecognitionSettings, searchPptPeople } from '../../api/pptAnomaly';
import type { PptPerson, PptImportAssignment, PptImportRecognition, PptImportRecognitionPreview, PptImportTitleMatch, PptMaterialTypeOption, PptRecognitionMode, PptRecognitionScope, PptTitleScanRule } from '../../api/pptAnomaly';
import { isPptRecognitionMode, pptAnomalyPermissions, pptManualRecognitionOptions, pptRecognitionModes } from '../../api/pptAnomaly';
import type { PptBatchSummary, PptVersion } from '../../types/pptAnomaly';
import PptListFilterBar from '../../components/ppt/PptListFilterBar.vue';
import PptReminderCopy from '../../components/ppt/PptReminderCopy.vue';
import PptSlideViewer from '../../components/ppt/PptSlideViewer.vue';
import PptBoardContactList from '../../components/ppt/PptBoardContactList.vue';
import PptPreviewPdfDialog from '../../components/ppt/PptPreviewPdfDialog.vue';
import PptReRecognitionDialog from '../../components/ppt/PptReRecognitionDialog.vue';
import PptRecognitionSettings from '../../components/ppt/PptRecognitionSettings.vue';
import PptTitleHandlerReuseDialog from '../../components/ppt/PptTitleHandlerReuseDialog.vue';
import PptDetailsDialog from '../../components/ppt/PptDetailsDialog.vue';
import { downloadPptDetails } from '../../api/pptAnomaly';
import PptVersionAssignmentsDialog from '../../components/ppt/PptVersionAssignmentsDialog.vue';
import { getLoggedInUser } from '../../utils/auth';

const router = useRouter();
// 全局默认配置和当前版本分派使用各自的权限判断。
const canMaintainDefaults = ref(false);
const titlePrefix = /^\s*(?:[一二三四五六七八九十百零]+[.．、]\s*|[0-9]+(?:(?:[.．][0-9]+)+[.．、\s]*|[.．、\s]+))/;
const batches = ref<PptBatchSummary[]>([]);
const histories = ref<Record<number, PptVersion[]>>({});
const historyLoading = ref<Record<number, boolean>>({});
const historyErrors = ref<Record<number, boolean>>({});
const historyBatch = ref<PptBatchSummary>();
const assignmentVersion = ref<{ id: number; versionNo: number | null }>();
const pdfVersion = ref<PptVersion>();
const reRecognition = ref<{ versionId: number; versionNo: number; fileName: string }>();
// 批次可能已有新上传但尚未识别的版本，入口以最近一次已识别的版本为准。
const latestAnalyzedVersion = computed(() => historyBatch.value
  ? histories.value[historyBatch.value.id]?.find(version => version.status === 'ANALYZED')?.id
  : undefined);
const loading = ref(false);
const busy = ref(false);
const deletingBatchId = ref<number>();
const archiveBatch = ref<PptBatchSummary>();
const archiveOpen = ref(false);
const archiveSaving = ref(false);
const batchActionPending = computed(() => deletingBatchId.value !== undefined || archiveOpen.value || archiveSaving.value);
const error = ref('');
const query = ref('');
const dialog = ref(false);
const detailInput = ref<HTMLInputElement>();
const detailFile = ref<File>();
const detailsDialog = ref<InstanceType<typeof PptDetailsDialog>>();
const detailTarget = ref<{ version: PptVersion; batch: string; file?: File }>();


/** 历史版本原表只通过受权限保护的下载接口取得。 */
async function downloadDetails(version: PptVersion) {
  try {
    await downloadPptDetails(version);
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : '下载明细失败');
  }
}
const uploadError = ref('');
const mode = ref<'new' | 'existing'>('new');
const fixedBatch = ref(false);
const batchId = ref<number>();
watch([mode, batchId, dialog], () => { detailFile.value = undefined; });
const batchName = ref('');
const materialTypes = ref<PptMaterialTypeOption[]>([]);
const materialType = ref('');
const notificationFields = computed(() => materialTypes.value.find(item => item.name === materialType.value)?.notificationFields);
const cloudDocFeedback = ref(false);
const newsUrl = ref('');
const detailUrl = ref('');
const contactImage = ref<File>();
const contactImageInput = ref<HTMLInputElement>();
const contactImageError = ref('');
const versionName = ref<'初稿' | '终稿'>('初稿');
const batchSearch = ref('');
const materialTypeFilter = ref('');
const file = ref<File>();
const previewPdf = ref<File>();
const pptFileInput = ref<HTMLInputElement>();
const previewPdfInput = ref<HTMLInputElement>();
/** 读取本次选择的文件，并允许再次选择同一文件。 */
function readSelectedFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const selected = input.files?.[0];
  input.value = '';
  return selected;
}

/** 清空上传表单的通知附加信息和云文档反馈选项。 */
function clearNotificationExtras() {
  cloudDocFeedback.value = false;
  newsUrl.value = '';
  detailUrl.value = '';
  clearContactImage();
}

/** 清空材料联系人图片、校验信息与文件控件状态。 */
function clearContactImage() {
  contactImage.value = undefined;
  contactImageError.value = '';
}

// 切换批次或材料类型时清空附加信息，避免把上一种材料的通知选项带进新版本。
watch([mode, batchId, materialType], clearNotificationExtras);

/** 检查上传图片并更新联系人附件。 */
function selectContactImage(event: Event) {
  const selected = readSelectedFile(event);
  if (!selected) return;
  clearContactImage();
  if (selected.size === 0) {
    contactImageError.value = '材料联系人图片不能为空';
    return;
  }
  if (selected.size > 512 * 1024) {
    contactImageError.value = '材料联系人图片不能超过 512 KB';
    return;
  }
  contactImage.value = selected;
}
const reviewTarget = ref<number>();
const reviewError = ref('');
const reviewLoaded = ref(false);
const reviewing = computed(() => dialog.value && (reviewLoaded.value || !!reviewTarget.value));
const reviewHeading = ref<HTMLHeadingElement>();
watch(reviewing, active => {
  if (active) reviewHeading.value?.focus();
}, { flush: 'post' });
const reviewSections = ref<string[]>([]);
const configuredContacts = ref(new Map<string, string>());
const contactNames = ref(new Map<string, string>());
const reviewPeople = ref<PptPerson[]>([]);
type RecognitionMethod = 'default' | 'rules';
type ReviewRow = {
  page: number;
  chapterNumber?: number | null;
  originalTitle: string;
  reviewedTitle?: string;
  initiallyExcluded: boolean;
  title: string;
  section: string;
  departmentRouted?: boolean;
  defaultRecognitionMode: PptRecognitionMode | '';
  recognitionMethod: RecognitionMethod;
  recognition?: PptImportRecognition | null;
  refreshedRecognition?: Map<string, PptImportRecognitionPreview>;
  pendingRecognition?: Set<string>;
  skip: boolean;
  titleMatch?: PptImportTitleMatch;
  titleCandidateIndex: number;
};
const reviewRows = ref<ReviewRow[]>([]);
const reviewPreviewUrl = ref('');
const reviewPreviewLoading = ref(false);
const reviewPreviewError = ref('');
const reviewPreviewCache = new Map<number, string>();
let reviewPreviewRequest: AbortController | undefined;
/** 释放导入核对页的预览资源。 */
function resetReviewPreviews() {
  reviewPreviewRequest?.abort();
  reviewPreviewRequest = undefined;
  reviewPreviewLoading.value = false;
  reviewPreviewError.value = '';
  reviewPreviewUrl.value = '';
  for (const url of reviewPreviewCache.values()) URL.revokeObjectURL(url);
  reviewPreviewCache.clear();
}
/** 当前页只请求一次清晰原图，页面内展示和查看大图复用同一图片。 */
async function loadReviewPreview(row?: ReviewRow) {
  reviewPreviewRequest?.abort();
  reviewPreviewRequest = undefined;
  reviewPreviewLoading.value = false;
  reviewPreviewError.value = '';
  reviewPreviewUrl.value = row ? reviewPreviewCache.get(row.page) ?? '' : '';
  if (!row || !dialog.value || !reviewLoaded.value || reviewPreviewUrl.value) return;
  const request = new AbortController();
  reviewPreviewRequest = request;
  reviewPreviewLoading.value = true;
  try {
    const image = await previewPptImportImage({ file: reviewTarget.value ? undefined : file.value,
      previewPdf: reviewTarget.value ? undefined : previewPdf.value,
      versionId: reviewTarget.value, pageNo: row.page }, request.signal);
    if (!request.signal.aborted) {
      const url = URL.createObjectURL(image);
      reviewPreviewCache.set(row.page, url);
      reviewPreviewUrl.value = url;
    }
  } catch (cause) {
    if (!request.signal.aborted) {
      reviewPreviewError.value = pptSourceErrorMessage(cause, '无法连接预览服务，请检查网络后重试');
    }
  } finally {
    if (reviewPreviewRequest === request) reviewPreviewLoading.value = false;
  }
}
watch([dialog, file, previewPdf, reviewTarget], resetReviewPreviews);
onBeforeUnmount(resetReviewPreviews);

type ReviewFilter = 'all' | 'pending' | 'ready' | 'untitled' | 'skipped';
const reviewFilter = ref<ReviewFilter>('all');
const reviewSearch = ref('');
const selectedPage = ref<number>();
const reviewList = ref<HTMLUListElement>();
const ownerChoices = ref(new Map<string, string>());
const savedTitleHandlers = ref(new Map<string, string[]>());
const handlerChoices = ref(new Map<string, string[]>());
const handlerPickerPage = ref<number>();
const handlerListOpen = ref(false);
const handlerListTitle = ref('');
const handlerListKey = computed(() => titleKey(handlerListTitle.value));
const handlerListIds = computed(() => titleHandlerIds(handlerListTitle.value));
const handlerListDepartments = computed(() => new Map(reviewPeople.value.map(person => [person.userId, person.department])));
const reuseHandlersOpen = ref(false);
const reuseHandlerTitle = ref('');
const reuseExistingIds = computed(() => new Set(titleHandlerIds(reuseHandlerTitle.value)));
const reuseSourceHandlers = shallowRef(new Map<string, PptPerson[]>());
const boardEditorOpen = ref(false);
const editingRow = ref<ReviewRow>();
const chapterMode = ref(false);
const noBoardMode = ref(false);
const titlePresetMode = computed(() => !chapterMode.value && !noBoardMode.value);
const canCreateBoard = computed(() => titlePresetMode.value && canMaintainDefaults.value);
const creatingBoard = ref(false);
const boardName = ref('');
const newBoards = ref(new Set<string>());
const unassignedRows = computed(() => reviewRows.value.filter(row =>
  !row.skip && !usesDepartmentAssignment(row) && !row.section));
const assigningUnassigned = ref(false);
const existingBoard = ref('');
const boardContactIds = ref<string[]>([]);
/** 每个选人控件独立管理请求，避免关闭另一个下拉框时清空正在搜索的结果。 */
function createPersonSearch() {
  const results = ref<PptPerson[]>();
  const loading = ref(false);
  const failed = ref(false);
  let requestId = 0;
  const options = computed(() => results.value ?? reviewPeople.value.slice(0, 5));
  async function search(keyword: string) {
    const id = ++requestId;
    const term = keyword.trim();
    results.value = term ? [] : undefined;
    loading.value = !!term;
    failed.value = false;
    if (!term) return;
    try {
      const people = await searchPptPeople(term);
      if (id !== requestId) return;
      results.value = people;
      const known = new Map(reviewPeople.value.map(person => [person.userId, person]));
      for (const person of people) known.set(person.userId, person);
      reviewPeople.value = [...known.values()];
    } catch {
      if (id === requestId) failed.value = true;
    } finally {
      if (id === requestId) loading.value = false;
    }
  }
  return { options, loading, failed, search };
}
const { options: matchingBoardContacts, loading: boardContactLoading,
  failed: boardContactSearchFailed, search: searchBoardContacts } = createPersonSearch();
const { options: matchingHandlers, loading: handlerLoading,
  failed: handlerSearchFailed, search: searchHandlers } = createPersonSearch();
const { options: matchingEditorContacts, loading: editorContactLoading,
  failed: editorContactSearchFailed, search: searchEditorContacts } = createPersonSearch();
const boardOptions = computed(() => [...reviewSections.value, ...newBoards.value]);
const draftSection = computed(() => creatingBoard.value ? boardName.value.trim() : existingBoard.value);
const duplicateBoard = computed(() => creatingBoard.value && boardOptions.value.includes(draftSection.value));
const draftContact = computed(() => configuredContacts.value.get(draftSection.value)
  || (reviewRows.value.some(row => row !== editingRow.value && row.section === draftSection.value)
    ? ownerChoices.value.get(draftSection.value) : undefined));
const canApplyBoard = computed(() => creatingBoard.value
  ? canCreateBoard.value && !!draftSection.value && !duplicateBoard.value
  : boardOptions.value.includes(draftSection.value));

/** 生成比较导入标题与配置标题所用的匹配键。 */
function titleKey(title: string) {
  const value = title.trim();
  return savedTitleHandlers.value.has(value) ? value : value.replace(titlePrefix, '').trim();
}

/** 读取当前标题在导入草稿中的经办人名单。 */
function titleHandlerIds(title: string) {
  const key = titleKey(title);
  return [...new Set([...(savedTitleHandlers.value.get(key) ?? []), ...(handlerChoices.value.get(key) ?? [])])];
}

/** 汇总本次上传其他页面的最新名单，参数配置由弹窗独立加载。 */
function openHandlerReuse(row: ReviewRow) {
  if (busy.value || !usesTitleHandlers(row)) return;
  const target = titleKey(row.title);
  const people = new Map(reviewPeople.value.map(person => [person.userId, person]));
  const sources = new Map<string, PptPerson[]>();
  for (const page of reviewRows.value) {
    // 多个原页可以匹配同一预设标题，只排除当前页，保留其他页供核对。
    if (page.page === row.page || !usesTitleHandlers(page)) continue;
    const key = titleKey(page.title);
    const members = titleHandlerIds(page.title).map(id => people.get(id))
      .filter((person): person is PptPerson => !!person);
    if (!members.length) continue;
    const original = page.originalTitle.trim() || page.title;
    const shared = key === target ? ' · 共用当前名单' : '';
    const matched = original.includes(key) ? '' : ` · 预设：${key}`;
    sources.set(`P${page.page} · ${original}${matched}${shared}`, members);
  }
  reuseSourceHandlers.value = sources;
  reuseHandlerTitle.value = target;
  reuseHandlersOpen.value = true;
}

/** 按认证号追加经办人，沿用导入草稿，确认导入时统一保存。 */
function addReusedHandlers(_sourceTitle: string, people: PptPerson[]) {
  if (busy.value || !reuseHandlersOpen.value || !selectedReviewRow.value
      || !usesTitleHandlers(selectedReviewRow.value) || selectedHandlerTitle.value !== reuseHandlerTitle.value) return;
  const title = reuseHandlerTitle.value;
  const additions = people.filter(person => !reuseExistingIds.value.has(person.userId));
  reviewPeople.value = [...new Map([...reviewPeople.value, ...additions].map(person => [person.userId, person])).values()];
  handlerChoices.value.set(title, [...new Set([
    ...(handlerChoices.value.get(title) ?? []), ...additions.map(person => person.userId),
  ])]);
  reuseHandlersOpen.value = false;
}

/** 打开当前标题的经办人维护面板。 */
function openHandlerList(title: string) {
  handlerListTitle.value = title;
  handlerListOpen.value = true;
}

/** 从导入草稿移除一个经办人。 */
function removeDraftHandler(userId: string) {
  if (busy.value) return;
  const title = handlerListKey.value;
  handlerChoices.value.set(title, (handlerChoices.value.get(title) ?? []).filter(id => id !== userId));
}

const handlerDropdownOffset = 6;
const handlerDropdownMaxHeight = 224;
const handlerDropdownOptions: Partial<Options> = {
  modifiers: [
    { name: 'flip', enabled: false },
    {
      name: 'fitHandlerDropdown',
      enabled: true,
      phase: 'beforeMain',
      fn({ state }) {
        const reference = state.elements.reference;
        const anchor = reference.getBoundingClientRect();
        const panel = 'closest' in reference ? reference.closest('.review-detail')?.getBoundingClientRect() : undefined;
        const top = Math.max(0, panel?.top ?? 0);
        const bottom = Math.min(document.documentElement.clientHeight, panel?.bottom ?? Infinity);
        const gutter = handlerDropdownOffset + 6;
        const above = anchor.top - top - gutter;
        const below = bottom - anchor.bottom - gutter;
        const list = state.elements.popper.querySelector('.el-select-dropdown__wrap');
        const desiredHeight = Math.min(handlerDropdownMaxHeight, list?.scrollHeight ?? state.rects.popper.height);
        const openAbove = below < desiredHeight && above > below;
        const placement = openAbove ? 'top-start' : 'bottom-start';
        if (state.placement !== placement) {
          state.placement = placement;
          state.reset = true;
          return;
        }
        state.elements.popper.style.setProperty('--handler-dropdown-height',
          `${Math.max(0, Math.floor(Math.min(handlerDropdownMaxHeight, openAbove ? above : below)))}px`);
      },
    },
  ],
};

/** 组装经办人选择控件可用的候选项。 */
function handlerOptions(ids: string[]) {
  const options = new Map(matchingHandlers.value.map(person => [person.userId, person]));
  for (const id of ids) {
    const person = reviewPeople.value.find(item => item.userId === id);
    if (person && !options.has(id)) options.set(id, person);
  }
  return [...options.values()];
}

/** 根据导入页的识别和跳过状态生成显示值。 */
function pageStatus(row: ReviewRow) {
  if (row.pendingRecognition?.has(row.title.trim())) return { key: 'pending', label: '待重新匹配规则' };
  if (row.skip) return { key: 'skipped', label: '已跳过' };
  if (!reviewRecognitionMode(row)) return { key: 'pending', label: '待确认扫描规则' };
  if (usesDepartmentAssignment(row)) return { key: 'ready', label: '按部门分派' };
  if (!row.section) return { key: 'pending', label: '待分配板块' };
  if (row.departmentRouted) return { key: 'ready', label: '按部门分派' };
  if (usesTitleHandlers(row) && !titleHandlerIds(row.title).length) {
    return { key: 'pending', label: '待分派经办人', optional: true };
  }
  return { key: 'ready', label: '可识别' };
}

/** 无板块材料和已按部门分派的非章节页无需选择板块。 */
function usesDepartmentAssignment(row: ReviewRow) {
  return noBoardMode.value || (!chapterMode.value && row.departmentRouted === true);
}

/** 标题预设下，实际按标题分派且参与识别的页面可配置标题经办人。 */
function usesTitleHandlers(row: ReviewRow) {
  return titlePresetMode.value && !row.skip && !usesDepartmentAssignment(row) && !!titleKey(row.title);
}

/** 将识别方式转换为选择控件支持的值。 */
function selectableRecognitionMode(mode: string): PptRecognitionMode | '' {
  return isPptRecognitionMode(mode) ? mode : mode === 'RULE_CONFLICT' ? '' : 'FULL';
}

/** 读取当前核对页采用的识别方式。 */
function reviewRecognitionMode(row: ReviewRow) {
  return row.recognitionMethod === 'rules' && row.recognition
    ? selectableRecognitionMode(row.recognition.ruleMode) : row.defaultRecognitionMode;
}

/** 汇总列表中展示的页面识别设置。 */
function reviewRecognitionSummary(row: ReviewRow) {
  if (row.pendingRecognition?.has(row.title.trim())) return '待重新匹配当前页';
  const mode = reviewRecognitionMode(row);
  const method = row.recognitionMethod === 'rules' ? '规则识别' : '默认识别';
  return `${method} · ${mode ? pptRecognitionModes[mode] : '待确认范围'}`;
}

/** 更新核对页选用的页面识别规则来源。 */
function setRecognitionMethod(row: ReviewRow, method: RecognitionMethod) {
  row.recognitionMethod = method;
  setReviewSkip(row, reviewRecognitionMode(row) === 'NO_SCAN');
}

/** 在变更页面标题后同步依赖标题的识别配置。 */
function changeReviewTitle(row: ReviewRow, title: string) {
  if (row.title.trim() !== title.trim()) {
    const refreshed = row.refreshedRecognition?.get(title.trim());
    if (refreshed) {
      applyRefreshedRecognition(row, refreshed);
    } else if (title.trim()) {
      (row.pendingRecognition ??= new Set()).add(title.trim());
    } else {
      row.recognition = undefined;
      row.recognitionMethod = 'default';
      row.defaultRecognitionMode = 'FULL';
      setReviewSkip(row, false);
    }
  }
  row.title = title;
}

/** 应用导入预览返回的页面标题候选项。 */
function selectTitleCandidate(row: ReviewRow, index: number) {
  const match = row.titleMatch;
  if (!match) return;
  const candidate = match.candidates[index];
  row.titleCandidateIndex = index;
  row.title = candidate?.title ?? match.originalTitle;
  if (!chapterMode.value && !usesDepartmentAssignment(row)) {
    const section = candidate?.section ?? '';
    row.section = boardOptions.value.includes(section) ? section : '';
  }
  const refreshed = row.refreshedRecognition?.get(row.title.trim());
  if (refreshed) {
    applyRefreshedRecognition(row, refreshed);
    return;
  }
  row.recognition = candidate?.recognition;
  row.defaultRecognitionMode = selectableRecognitionMode(row.recognition?.defaultMode ?? candidate?.mode ?? 'FULL');
  setRecognitionMethod(row, row.recognition ? 'rules' : 'default');
}

const recognitionEditorOpen = ref(false);
const recognitionTarget = shallowRef<{ title: string }>();
const recognitionEditor = ref<InstanceType<typeof PptRecognitionSettings>>();
const recognitionScope = ref<PptRecognitionScope>({ scope: 'FULL' });
const initialScanRules = ref<PptTitleScanRule[]>();
const recognitionLoading = ref(false);
const recognitionError = ref('');
const recognitionSaved = ref(false);

/** 将重新加载的识别配置应用到当前核对页。 */
function applyRefreshedRecognition(row: ReviewRow, result: PptImportRecognitionPreview) {
  const keepSkipped = row.skip && reviewRecognitionMode(row) !== 'NO_SCAN';
  row.recognition = result.recognition;
  row.defaultRecognitionMode = selectableRecognitionMode(result.defaultMode);
  row.recognitionMethod = result.recognition ? 'rules' : 'default';
  row.skip = keepSkipped || reviewRecognitionMode(row) === 'NO_SCAN';
}

/** 打开当前核对页的识别设置编辑器。 */
function openRecognitionEditor(row: ReviewRow) {
  const title = row.title.trim();
  if (busy.value || !title || !canMaintainDefaults.value) return;
  recognitionTarget.value = { title };
  recognitionSaved.value = row.pendingRecognition?.has(title) === true;
  initialScanRules.value = undefined;
  recognitionLoading.value = false;
  recognitionError.value = '';
  recognitionEditorOpen.value = true;
  if (!recognitionSaved.value) void loadRecognitionSettings();
}

/** 根据用户选择处理远端规则与当前草稿的冲突。 */
function resolveRecognitionConflict(row: ReviewRow, mode: unknown) {
  if (typeof mode !== 'string' || !isPptRecognitionMode(mode)) return;
  row.defaultRecognitionMode = mode;
  setRecognitionMethod(row, 'default');
}

/** 载入核对页的识别及标题规则。 */
async function loadRecognitionSettings() {
  const target = recognitionTarget.value;
  if (!target) return;
  initialScanRules.value = undefined;
  recognitionError.value = '';
  recognitionLoading.value = true;
  try {
    const { scanRules, ...scope } = await getPptTitleRecognitionSettings(target.title, materialType.value);
    if (recognitionTarget.value !== target || !recognitionEditorOpen.value) return;
    recognitionScope.value = scope;
    initialScanRules.value = scanRules;
  } catch (cause) {
    if (recognitionTarget.value === target) recognitionError.value = cause instanceof Error ? cause.message : '无法加载识别规则';
  } finally {
    if (recognitionTarget.value === target) recognitionLoading.value = false;
  }
}

/** 重新获取指定页的最新识别规则。 */
async function refreshPageRecognition(row: ReviewRow, title: string) {
  const result = await previewPptImportRecognition({
    file: reviewTarget.value ? undefined : file.value, versionId: reviewTarget.value,
    pageNo: row.page, title, materialType: materialType.value,
  });
  row.pendingRecognition?.delete(title);
  (row.refreshedRecognition ??= new Map()).set(title, result);
  // 用户可能已编辑为另一个标题，只把返回结果应用到仍匹配的草稿。
  if (row.title.trim() === title) applyRefreshedRecognition(row, result);
}

/** 标题编辑结束后重新匹配识别方式。 */
async function refreshEditedTitle(row: ReviewRow) {
  const title = row.title.trim();
  if (!row.pendingRecognition?.has(title)) return;
  try {
    await refreshPageRecognition(row, title);
  } catch (cause) {
    if (row.title.trim() === title) {
      ElMessage.warning(pptSourceErrorMessage(cause, '标题识别方式匹配失败，请重新进入标题框后重试'));
    }
  }
}

/** 刷新引用同一标题的页面识别设置。 */
async function refreshTitleRecognition(title: string) {
  const failures = new Map<string, number[]>();
  for (const row of reviewRows.value) {
    if (row.title.trim() !== title || !row.pendingRecognition?.has(title)) continue;
    try {
      await refreshPageRecognition(row, title);
    } catch (cause) {
      const message = pptSourceErrorMessage(cause, '无法取得匹配结果，请稍后重试');
      const pages = failures.get(message) ?? [];
      pages.push(row.page);
      failures.set(message, pages);
    }
  }
  return failures;
}

/** 校验识别编辑器后同步对应页面草稿。 */
async function saveRecognitionSettings() {
  const target = recognitionTarget.value;
  if (!target || busy.value) return;
  const rules = recognitionSaved.value ? undefined : recognitionEditor.value?.prepareSave()?.rules;
  if (!recognitionSaved.value && !rules) return;
  busy.value = true;
  recognitionError.value = '';
  try {
    if (rules) {
      await savePptTitleRecognitionSettings(target.title, { ...recognitionScope.value, scanRules: rules }, materialType.value);
      recognitionSaved.value = true;
      // 标题配置变更后，该标题的旧匹配结果需要重新计算。
      for (const row of reviewRows.value) {
        row.refreshedRecognition?.delete(target.title);
        (row.pendingRecognition ??= new Set()).add(target.title);
      }
    }
    const failures = await refreshTitleRecognition(target.title);
    if (failures.size) {
      const reasons = [...failures].map(([message, pages]) => `第 ${pages.join('、')} 页：${message}`);
      recognitionError.value = `全局设置已保存。${reasons.join('；')}`;
      return;
    }
    recognitionEditorOpen.value = false;
    ElMessage.success('全局标题识别设置已保存，同标题页面已重新匹配');
  } catch (cause) {
    recognitionError.value = cause instanceof Error ? cause.message : '无法保存识别设置，请重试';
  } finally {
    busy.value = false;
  }
}

const pendingRows = computed(() => reviewRows.value.filter(row => pageStatus(row).key === 'pending'));
const missingHandlerCount = computed(() => reviewRows.value.filter(
  row => usesTitleHandlers(row) && !titleHandlerIds(row.title).length).length);
// 匹配预设只决定识别和分派，查重从用户核对的页标题提取比较文本。
function pageTitle(row: ReviewRow) {
  return row.titleCandidateIndex >= 0 ? row.reviewedTitle ?? row.originalTitle : row.title;
}

/** 修改实际页标题时保留已选预设及其分派配置。 */
function editPageTitle(row: ReviewRow, value: string) {
  if (row.titleCandidateIndex >= 0) row.reviewedTitle = value;
  else changeReviewTitle(row, value);
}

// 与 PptImportSnapshotWriter 同步。编号可能在独立文本框中，分组始终使用原件章节号。
const chapterPrefix = /^(?:第\s*([0-9０-９一二三四五六七八九十百零]+)\s*章|([一二三四五六七八九十百零]+)(?=[.．、：:\s]|$)|([0-9０-９]{1,3})(?:(?:\s*[-－–—‑.．]\s*[0-9０-９]+)+|(?=[.．、：:\s]|$)))[.．、：:\s]*/;
const duplicateTitles = computed(() => {
  const groups = new Map<string, { title: string; pages: number[] }>();
  for (const row of reviewRows.value) {
    if (row.skip || (row.initiallyExcluded && reviewRecognitionMode(row) === 'NO_SCAN')) continue;
    const fullTitle = pageTitle(row).trim().replace(/（/g, '(').replace(/）/g, ')');
    if (!fullTitle) continue;
    const chapter = chapterMode.value ? row.chapterNumber ?? null : null;
    const title = chapterMode.value ? fullTitle.replace(chapterPrefix, '') || fullTitle : fullTitle;
    const key = JSON.stringify([chapter, title]);
    const scope = chapter == null ? '未识别章节' : `第 ${chapter} 章`;
    const group = groups.get(key) ?? { title: chapterMode.value ? `${scope} · ${title}` : title, pages: [] as number[] };
    group.pages.push(row.page);
    groups.set(key, group);
  }
  return [...groups.values()].filter(group => group.pages.length > 1);
});
const duplicatePages = computed(() => new Set(duplicateTitles.value.flatMap(group => group.pages)));
const conflictsCollapsed = ref(false);
watch(() => reviewLoaded.value && duplicateTitles.value.length > 0, active => {
  if (active) conflictsCollapsed.value = false;
});

/** 先解除筛选，保证从冲突提示定位的页面在左侧目录可见。 */
function locateDuplicate(page: number) {
  reviewFilter.value = 'all';
  reviewSearch.value = '';
  selectedPage.value = page;
}

const emptyTitlePages = computed(() => new Set(reviewRows.value.filter(row =>
  !row.initiallyExcluded && row.originalTitle.trim() && !pageTitle(row).trim()).map(row => row.page)));
const canConfirm = computed(() => reviewLoaded.value && !emptyTitlePages.value.size && !duplicateTitles.value.length && pendingRows.value.every(row => pageStatus(row).optional));
const reviewFilters = computed(() => {
  const skippedCount = reviewRows.value.filter(row => row.skip).length;
  return [
    { key: 'all', label: '全部', count: reviewRows.value.length },
    { key: 'pending', label: '待处理', count: pendingRows.value.length },
    { key: 'ready', label: '可识别', count: reviewRows.value.length - pendingRows.value.length - skippedCount },
    { key: 'untitled', label: '无标题', count: reviewRows.value.filter(row => !row.skip && !row.title.trim()).length },
    { key: 'skipped', label: '已跳过', count: skippedCount },
  ] satisfies { key: ReviewFilter; label: string; count: number }[];
});
const visibleReviewRows = computed(() => {
  const term = reviewSearch.value.trim().toLowerCase();
  const pageNumber = /^(?:p\s*|第\s*)?(\d+)(?:\s*页)?$/i.exec(term);
  return reviewRows.value.filter(row => {
    // 多选期间保留正在编辑的页面，避免选中第一人就切到下一页。
    const included = reviewFilter.value === 'untitled' ? !row.skip && !row.title.trim()
      : reviewFilter.value === 'all' || reviewFilter.value === pageStatus(row).key
        || (reviewFilter.value === 'pending' && handlerPickerPage.value === row.page);
    return included && (!term || (pageNumber ? row.page === Number(pageNumber[1])
      : pageTitle(row).toLowerCase().includes(term) || row.title.toLowerCase().includes(term) || row.section.toLowerCase().includes(term)
        || row.originalTitle.toLowerCase().includes(term)));
  });
});
const selectedReviewRow = computed(() => visibleReviewRows.value.find(row => row.page === selectedPage.value));
watch(selectedPage, () => { handlerPickerPage.value = undefined; });
const selectedHandlerTitle = computed(() => titleKey(selectedReviewRow.value?.title ?? ''));
const savedHandlersForReview = computed(() => savedTitleHandlers.value.get(selectedHandlerTitle.value) ?? []);
const draftHandlersForReview = computed(() => handlerChoices.value.get(selectedHandlerTitle.value) ?? []);
const selectedBoardContacts = computed(() => configuredContacts.value.get(selectedReviewRow.value?.section ?? ''));
const selectedContactIds = computed(() => ownerChoices.value.get(selectedReviewRow.value?.section ?? '')?.split(',') ?? []);
watch([dialog, file, previewPdf, reviewTarget, reviewLoaded, () => selectedReviewRow.value?.page], () => {
  void loadReviewPreview(selectedReviewRow.value);
});
const previousReviewRow = computed(() => {
  const preceding = visibleReviewRows.value.filter(row => row.page < (selectedPage.value ?? 0));
  return preceding[preceding.length - 1];
});
const nextReviewRow = computed(() => visibleReviewRows.value.find(row => row.page > (selectedPage.value ?? 0)));

/** 跳过当前页后，优先预览下一张符合当前筛选且未跳过的页面。 */
function setReviewSkip(row: ReviewRow, skip: boolean) {
  if (row.skip === skip) return;
  row.skip = skip;
  if (!reviewLoaded.value || selectedPage.value !== row.page) return;

  const visible = visibleReviewRows.value;
  const stillVisible = visible.some(item => item.page === row.page);
  if (!skip && stillVisible) return;
  const candidates = skip ? visible.filter(item => !item.skip) : visible;
  const adjacent = candidates.find(item => item.page > row.page) ?? candidates[candidates.length - 1];
  selectedPage.value = adjacent?.page ?? (stillVisible ? row.page : undefined);
}

watch([visibleReviewRows, reviewFilter, reviewSearch], ([rows, filter, search], [, previousFilter, previousSearch]) => {
  const page = selectedPage.value;
  if (rows.some(row => row.page === page)) return;
  if (page === undefined || filter !== previousFilter || search !== previousSearch) {
    selectedPage.value = rows[0]?.page;
    return;
  }
  // 当前页因配置变更离开目录时，优先接着处理后面的页面。
  selectedPage.value = rows.find(row => row.page > page)?.page ?? rows[rows.length - 1]?.page;
});

watch([selectedPage, reviewList, reviewFilter, reviewSearch], () => {
  const list = reviewList.value;
  const current = list?.querySelector<HTMLElement>('[aria-current="page"]');
  if (!list || !current) return;
  const viewport = list.getBoundingClientRect();
  const row = current.getBoundingClientRect();
  if (row.top < viewport.top) list.scrollTop += row.top - viewport.top;
  if (row.bottom > viewport.bottom) list.scrollTop += row.bottom - viewport.bottom;
}, { flush: 'post' });

/** 选择已有板块，或在有全局维护权限时暂存一个新板块。 */
function openBoardEditor(row: ReviewRow, assignUnassigned = false, create = false) {
  if (create && (!canCreateBoard.value || row.skip || usesDepartmentAssignment(row))) return;
  editingRow.value = row;
  assigningUnassigned.value = assignUnassigned;
  creatingBoard.value = create;
  boardName.value = '';
  existingBoard.value = boardOptions.value.includes(row.section) ? row.section : '';
  boardContactIds.value = create ? [] : ownerChoices.value.get(existingBoard.value)?.split(',') ?? [];
  void searchEditorContacts('');
  boardEditorOpen.value = true;
}

/** 将选定板块和联系人应用到当前待归属页面组。 */
function applyBoard() {
  const row = editingRow.value;
  if (!row || !canApplyBoard.value) return;
  const previousSection = row.section;
  const section = draftSection.value;
  if (creatingBoard.value) newBoards.value.add(section);
  if (chapterMode.value && !draftContact.value) {
    if (boardContactIds.value.length) ownerChoices.value.set(section, boardContactIds.value.join(','));
    else ownerChoices.value.delete(section);
  }
  const rows = assigningUnassigned.value ? unassignedRows.value : [row];
  for (const item of rows) item.section = section;
  if (previousSection !== section && !newBoards.value.has(previousSection)
      && !reviewRows.value.some(item => item.section === previousSection)) {
    ownerChoices.value.delete(previousSection);
  }
  boardEditorOpen.value = false;
}

/** 将板块联系人认证号转换为可读姓名。 */
function boardContactName(userId: string) {
  return contactNames.value.get(userId) || reviewPeople.value.find(person => person.userId === userId)?.name || userId;
}

/** 组成板块联系人在核对页面的显示文字。 */
function boardContactLabel(userId: string) {
  const name = boardContactName(userId);
  return name === userId ? userId : `${name}（${userId}）`;
}

/** 更新导入核对页选中的联系人。 */
function selectReviewContacts(ids: string[]) {
  const row = selectedReviewRow.value;
  if (!row) return;
  if (ids.length) ownerChoices.value.set(row.section, ids.join(','));
  else ownerChoices.value.delete(row.section);
}

/** 已保存的名单来自接口，本次导入中新选的人员来自搜索结果。 */
function boardContactNames(userIds: string) {
  return contactNames.value.get(userIds) ?? userIds.split(',').map(boardContactName).join('、');
}

const selectedBatch = computed(() => batches.value.find(batch => batch.id === batchId.value));
/** 选择已有批次时，导入类型必须跟随批次保存的材料类型。 */
watch([mode, () => selectedBatch.value?.materialType], () => {
  if (mode.value === 'existing') {
    materialType.value = selectedBatch.value?.materialType || '';
  } else {
    materialType.value = '';
  }
});
/** 按批次名称和文件信息判断是否符合搜索条件。 */
function matches(batch: PptBatchSummary, search: string) {
  const term = search.trim().toLowerCase();
  return batch.name.toLowerCase().includes(term) || !!batch.fileNames?.toLowerCase().includes(term);
}
const matchingBatches = computed(() => batches.value.filter(batch => matches(batch, batchSearch.value)));
const visible = computed(() => batches.value.filter(batch => matches(batch, query.value)
  && (!materialTypeFilter.value || batch.materialType === materialTypeFilter.value)));
const canSubmit = computed(() => !!file.value && !contactImageError.value
  && (mode.value === 'new' ? !!batchName.value.trim() && !!materialType.value : !!selectedBatch.value));
const batchNameTaken = computed(() => mode.value === 'new' && !!batchName.value.trim()
  && batches.value.some(batch => batch.name.trim() === batchName.value.trim()));
/** 将材料上传时间格式化为分钟精度，空时间显示占位符。 */
const dateText = (value?: string | null) => value?.replace('T', ' ').slice(0, 16) || '—';
/** 兼容历史数据中将默认稿件类型保存为 v1 的记录。 */
function versionTypeLabel(versionNo: number | null | undefined, versionName?: string | null) {
  const name = versionName?.trim();
  if (name && name !== `v${versionNo}`) return name;
  return versionNo === 1 ? '初稿' : '';
}

/** 刷新材料批次摘要并更新页面加载状态。 */
async function refresh() {
  loading.value = true;
  try {
    batches.value = await listBatchSummaries();
  } catch {
    error.value ||= '材料列表加载失败，请重试';
  } finally {
    loading.value = false;
  }
}
/** 读取可上传和筛选的材料类型。 */
async function loadMaterialTypes() {
  materialTypes.value = await listPptMaterialTypes().catch(() => []);
}

/** 加载指定批次的历史版本。 */
async function loadHistory(id: number) {
  if (historyLoading.value[id]) return;
  historyLoading.value[id] = true;
  historyErrors.value[id] = false;
  try {
    histories.value[id] = await listVersions(id);
  } catch {
    historyErrors.value[id] = true;
  } finally {
    historyLoading.value[id] = false;
  }
}

/** 展开批次历史版本列表。 */
function openHistory(batch: PptBatchSummary) {
  historyBatch.value = batch;
  void loadHistory(batch.id);
}

/** 打开指定材料版本的重识别预览。 */
function openReRecognition(versionId: number | null, versionNo: number | null, fileName: string | null) {
  if (versionId === null || versionNo === null || fileName === null) return;
  reRecognition.value = { versionId, versionNo, fileName };
}

/** 初始化新批次或已有批次的材料上传窗口。 */
function openUpload(batch?: PptBatchSummary) {
  reviewTarget.value = undefined;
  reviewLoaded.value = false;
  uploadError.value = '';
  file.value = undefined;
  previewPdf.value = undefined;
  clearNotificationExtras();
  batchName.value = '';
  versionName.value = '初稿';
  batchSearch.value = '';
  batchId.value = batch?.id;
  materialType.value = batch?.materialType || '';
  fixedBatch.value = !!batch;
  mode.value = batch ? 'existing' : 'new';
  dialog.value = true;
}


/** 加载解析预览并组合待确认的页面板块归属。 */
async function loadReview(load: () => ReturnType<typeof reviewPptImport>) {
  reviewLoaded.value = false;
  reuseHandlersOpen.value = false;
  newBoards.value.clear();
  reviewError.value = '';
  try {
    const [review, people] = await Promise.all([load(), listPptPeople()]);
    const known = new Map(people.map(person => [person.userId, person]));
    chapterMode.value = review.chapterMode;
    noBoardMode.value = review.noBoardMode;
    const handlers = Object.entries(review.titleHandlers ?? {});
    for (const [, members] of handlers) {
      for (const person of members) {
        known.set(person.userId, {
          userId: person.userId, name: person.name, department: person.depts.join('、'),
        });
      }
    }
    reviewPeople.value = [...known.values()];
    savedTitleHandlers.value = new Map(handlers.map(([title, members]) => [title, members.map(person => person.userId)]));
    handlerChoices.value = new Map();
    configuredContacts.value = new Map(Object.entries(review.contacts));
    contactNames.value = new Map(Object.entries(review.contactNames ?? {}));
    reviewSections.value = review.boards;
    reviewRows.value = review.pages.map(page => {
      const titleMatch = review.titleMatches?.[page.page];
      const titleCandidateIndex = titleMatch?.candidates.findIndex(candidate => candidate.title === page.title) ?? -1;
      const recognition = review.recognitionByPage?.[page.page] ?? titleMatch?.candidates[titleCandidateIndex]?.recognition;
      const useRules = recognition != null && recognition.ruleMode === page.mode;
      const row: ReviewRow = {
        page: page.page,
        chapterNumber: page.chapterNumber,
        originalTitle: titleMatch?.originalTitle ?? page.title ?? '',
        title: page.title ?? '',
        section: noBoardMode.value || ((!page.departmentRouted || chapterMode.value) && boardOptions.value.includes(page.section ?? ''))
          ? page.section ?? '' : '',
        departmentRouted: page.departmentRouted,
        defaultRecognitionMode: selectableRecognitionMode((useRules ? recognition?.defaultMode : page.mode) ?? 'FULL'),
        recognitionMethod: useRules ? 'rules' : 'default',
        recognition,
        initiallyExcluded: page.excluded || page.mode === 'NO_SCAN' || (page.skipped && page.title === '目录'),
        skip: page.excluded || page.mode === 'NO_SCAN' || (page.skipped && page.title === '目录'),
        titleMatch,
        titleCandidateIndex,
      };
      if (titleMatch && !page.excluded) {
        if (page.mode === 'OUT_OF_SCOPE') selectTitleCandidate(row, 0);
        else if (titleCandidateIndex >= 0) row.title = titleMatch.candidates[titleCandidateIndex].title;
      }
      return row;
    });
    ownerChoices.value = new Map();
    reviewSearch.value = '';
    reviewFilter.value = pendingRows.value.length ? 'pending' : 'all';
    selectedPage.value = (pendingRows.value[0] ?? reviewRows.value[0])?.page;
    reviewLoaded.value = true;
  } catch (cause) {
    reviewError.value = cause instanceof Error && cause.message !== 'Failed to fetch'
      ? cause.message : '无法读取页面归属或联系人，请检查 PPT 文件及网络连接。';
  }
}

/** 保存当前版本分派及有权限维护的全局配置，完成识别后刷新批次列表。 */
async function confirmReview() {
  if (busy.value || !canConfirm.value) return;
  const target = reviewTarget.value;
  const selectedFile = file.value;
  const selectedBatchId = batchId.value;
  busy.value = true;
  reviewError.value = '';
  // 保存导入快照和跨稿反馈匹配共用一次遮罩，避免处理期间重复操作。
  const recognitionMask = ElLoading.service({
    lock: true, text: '正在识别中，请稍等…', background: 'rgba(255, 255, 255, 0.88)',
  });
  try {
    const assignments: PptImportAssignment[] = reviewRows.value.map(row => {
      const departmentAssignment = usesDepartmentAssignment(row);
      const section = departmentAssignment ? '' : row.section.trim();
      const owner = !chapterMode.value || row.skip || departmentAssignment || configuredContacts.value.has(section)
        ? null : ownerChoices.value.get(section) || null;
      // 页面归属随版本保存，只有具备全局维护权限时才维护默认联系人。
      const recognitionMode = row.skip && departmentAssignment ? 'NO_SCAN' : reviewRecognitionMode(row) || (row.skip ? 'NO_SCAN' : undefined);
      return { page: row.page, title: row.title, pageTitle: pageTitle(row), recognitionMode,
        useDefaultRecognition: row.recognition && row.recognitionMethod === 'default' ? true : undefined,
        refreshRecognition: reviewTarget.value && row.refreshedRecognition?.has(row.title.trim()) ? true : undefined,
        section, owner, rememberOwner: canMaintainDefaults.value && !!owner, skip: row.skip, remember: false,
        handlers: usesTitleHandlers(row) ? titleHandlerIds(row.title) : undefined,
        createBoard: canCreateBoard.value && !row.skip && newBoards.value.has(section) ? true : undefined };
    });
    if (target) {
      await confirmPptImport(target, assignments);
    } else if (selectedFile && (mode.value === 'new' || selectedBatchId !== undefined)) {
      const batch = mode.value === 'new' ? { batchName: batchName.value.trim() } : { batchId: selectedBatchId! };
      // 已有批次由服务端读取其材料类型，避免上传表单覆盖批次配置。
      const saved = await savePptImport(selectedFile, batch, assignments, previewPdf.value, versionName.value,
        mode.value === 'new' ? materialType.value : undefined, {
        cloudDocFeedback: notificationFields.value?.feedbackAddress && cloudDocFeedback.value,
        newsUrl: notificationFields.value?.newsAddress ? newsUrl.value.trim() : undefined,
        detailUrl: notificationFields.value?.detailAddress ? detailUrl.value.trim() : undefined,
        contactImage: notificationFields.value?.materialContact ? contactImage.value : undefined,
      });
      // PPT 已独立提交，后续失败只重试此版本的 Excel。
      if (detailFile.value) {
        detailTarget.value = { version: saved, batch: mode.value === 'new' ? batchName.value : selectedBatch.value?.name || '', file: detailFile.value };
      }
    } else {
      return;
    }
    query.value = '';
    dialog.value = false;
    // 沿用材料提交遮罩，列表刷新与明细导入并行，避免出现第二次选文件的弹窗。
    if (detailTarget.value?.file) {
      recognitionMask.setText('材料已保存，正在导入明细…');
      await nextTick();
      await Promise.all([refresh(), detailsDialog.value?.importAttachedFile()]);
    } else {
      await refresh();
    }
  } catch (cause) {
    if (cause instanceof TypeError || cause instanceof SyntaxError) {
      dialog.value = false;
      await refresh();
      ElMessage.warning('保存结果未收到，请核对材料列表和历史版本，避免重复上传。已保存的版本可从历史版本补传明细。');
    } else {
      reviewError.value = cause instanceof Error ? cause.message : '保存失败，请稍后重试。';
    }
  } finally {
    recognitionMask.close();
    busy.value = false;
  }
}

/** 将所选 PPT 提交解析预览并进入导入确认步骤。 */
async function submit() {
  const selectedFile = file.value;
  if (!canSubmit.value || !selectedFile || busy.value) return;
  if (batchNameTaken.value) return;
  busy.value = true;
  uploadError.value = '';
  try {
    await loadReview(() => previewPptImport(selectedFile, mode.value === 'existing' ? batchId.value : undefined,
      previewPdf.value, mode.value === 'new' ? materialType.value : undefined));
    if (!reviewLoaded.value) uploadError.value = reviewError.value;
  } finally {
    busy.value = false;
  }
}

/** 打开已上传但尚未识别版本的导入确认窗口。 */
async function openPendingVersion(id: number, type: string | null) {
  if (busy.value) return;
  reviewTarget.value = id;
  materialType.value = type ?? '';
  file.value = undefined;
  previewPdf.value = undefined;
  dialog.value = true;
  busy.value = true;
  try {
    await loadReview(() => reviewPptImport(id));
  } finally {
    busy.value = false;
  }
}

/** 下载所选历史版本的 PPT 原件。 */
async function download(version: PptVersion) {
  try {
    await downloadVersion(version);
  } catch (cause) {
    ElMessage({ type: 'error', grouping: true,
      message: pptSourceErrorMessage(cause, '无法连接下载服务，请检查网络后重试') });
  }
}

/** 保留目标批次直到弹窗关闭动画结束，避免标题和提示在关闭时闪烁。 */
function openArchive(batch: PptBatchSummary) {
  if (batchActionPending.value) return;
  archiveBatch.value = { ...batch };
  archiveOpen.value = true;
}

/** 提交当前批次的归档变更，保存失败时保留弹窗供重试。 */
async function confirmBatchArchive() {
  const batch = archiveBatch.value;
  if (!batch || archiveSaving.value) return;
  const archived = !batch.archived;
  archiveSaving.value = true;
  try {
    const result = await setBatchArchived(batch.id, archived);
    const row = batches.value.find(item => item.id === batch.id);
    if (row) row.archived = result.archived;
    archiveOpen.value = false;
    ElMessage.success(result.archived ? '材料已归档' : '材料已取消归档');
    await refresh();
  } catch (cause) {
    ElMessage.error(pptSourceErrorMessage(cause, archived ? '归档失败，请重试' : '取消归档失败，请重试'));
  } finally {
    archiveSaving.value = false;
  }
}

/** 显示批次删除确认并在成功后刷新列表。 */
async function confirmDeleteBatch(batch: PptBatchSummary) {
  if (batchActionPending.value) return;
  deletingBatchId.value = batch.id;
  try {
    const confirmed = await ElMessageBox.confirm(
      `确定删除「${batch.name}」？该批次的所有上传版本、识别结果和补充说明都将删除，且无法恢复。`,
      '删除批次',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' },
    ).then(() => true, () => false);
    if (!confirmed) return;

    await deleteBatch(batch.id);
    batches.value = batches.value.filter(row => row.id !== batch.id);
    if (historyBatch.value?.id === batch.id) historyBatch.value = undefined;
    delete histories.value[batch.id];
    ElMessage.success('批次已删除');
    await refresh();
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? `删除批次失败：${cause.message}` : '删除批次失败，请重试');
  } finally {
    deletingBatchId.value = undefined;
  }
}

onMounted(refresh);
onMounted(loadMaterialTypes);
/** 从配置权限接口获取导入中的全局维护权限。 */
onMounted(async () => {
  canMaintainDefaults.value = (await pptAnomalyPermissions().catch(() => undefined))?.canManageBoardsAndTitles === true;
});
</script>

<template>
  <div class="batch-page" :class="{ 'is-reviewing': reviewing }">
    <header v-if="!reviewing" class="page-header upload-header">
      <div>
        <h2>材料上传</h2>
        <p>按批次上传例会材料和查看历史版本。</p>
      </div>
      <PptListFilterBar class="upload-header-actions">
        <el-button v-if="error" :loading="loading" @click="error = ''; refresh()">刷新列表</el-button>
        <el-input v-model="query" class="ppt-filter-search" :prefix-icon="Search" clearable
          placeholder="搜索批次名称或文件名" aria-label="搜索批次名称或文件名" />
      <el-select v-model="materialTypeFilter" clearable placeholder="材料类型" class="ppt-filter-select">
        <el-option v-for="item in materialTypes" :key="item.name" :label="item.name" :value="item.name" />
      </el-select>
        <PptReminderCopy :batches="batches" :disabled="busy || loading" />
        <el-button class="add-material" type="primary" :icon="Plus" :disabled="busy" @click="openUpload()">新增材料</el-button>
      </PptListFilterBar>
    </header>
    <el-alert v-if="!reviewing && error" :title="error" type="error" class="notice" @close="error = ''" />
    <section v-if="!reviewing" class="material-list" aria-label="材料批次">
      <el-table v-loading="loading" :data="visible" row-key="id"
        :empty-text="batches.length ? '没有匹配的材料' : '暂无材料，点击新增材料开始上传'">
        <el-table-column prop="name" label="批次名称" min-width="175" show-overflow-tooltip />
        <el-table-column prop="materialType" label="材料类型" min-width="130" show-overflow-tooltip>
          <template #default="{ row }">{{ row.materialType || '—' }}</template>
        </el-table-column>
        <el-table-column label="最新文件" min-width="215" show-overflow-tooltip>
          <template #default="{ row }">{{ [row.fileName, versionTypeLabel(row.versionNo, row.versionName)].filter(Boolean).join(' · ') || '—' }}</template>
        </el-table-column>
        <el-table-column label="上传时间" width="155">
          <template #default="{ row }">{{ dateText(row.uploadedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" min-width="430">
          <template #default="{ row }">
            <el-button v-if="row.versionId && row.status !== 'ANALYZED'"
              link type="primary" :disabled="busy" @click="openPendingVersion(row.versionId, row.materialType)">配置并识别</el-button>
            <el-button v-if="row.versionId" link type="primary" @click="openHistory(row)">查看历史版本</el-button>
            <!-- 暂时隐藏批次列表中的调整经办人入口。
            <el-button v-if="row.versionId && row.status === 'ANALYZED'" link type="primary"
              @click="openVersionAssignments(row.versionId, row.versionNo)">调整经办人</el-button> -->
            <el-button v-if="row.status === 'ANALYZED'" link type="primary"
              @click="router.push({ path: '/ppt-anomaly/feedback-records', state: { pptFeedbackFilter: { batch: row.id } } })">反馈记录</el-button>
            <el-button v-if="row.versionId && row.status === 'ANALYZED'" link type="primary" :disabled="busy"
              @click="openReRecognition(row.versionId, row.versionNo, row.fileName)">重新识别</el-button>
            <!-- 暂时隐藏生成结果入口。
            <el-button v-if="row.versionId" link type="primary"
              @click="router.push(`/ppt-anomaly/materials/${row.id}/result`)">生成结果</el-button>
            -->
            <el-button v-if="!row.versionId" link type="primary" :disabled="busy" @click="openUpload(row)">上传材料</el-button>
            <el-button link type="primary" :disabled="busy || batchActionPending" @click="openArchive(row)">{{ row.archived ? '取消归档' : '归档' }}</el-button>
            <el-button link type="danger" :loading="deletingBatchId === row.id"
              :disabled="busy || batchActionPending" @click="confirmDeleteBatch(row)">删除批次</el-button>
          </template>
        </el-table-column>
      </el-table>
    </section>
    <el-dialog v-model="archiveOpen" class="ppt-dialog ppt-batch-dialog" append-to-body align-center
      :title="archiveBatch?.archived ? '取消归档' : '归档材料'" width="min(500px, 94vw)"
      :show-close="!archiveSaving" :close-on-click-modal="!archiveSaving" :close-on-press-escape="!archiveSaving"
      @closed="archiveBatch = undefined">
      <template v-if="archiveBatch">
        <div class="archive-target"><span>材料批次</span><strong>{{ archiveBatch.name }}</strong></div>
        <div class="archive-impact" :class="{ restoring: archiveBatch.archived }">
          <el-icon aria-hidden="true"><InfoFilled v-if="archiveBatch.archived" /><WarningFilled v-else /></el-icon>
          <div v-if="archiveBatch.archived">
            <strong>恢复自动逾期催办和反馈完成通知</strong>
            <p>仍未反馈的事项将按原配置恢复催办。归档期间已完成的反馈不会补发完成通知。上传新稿后，系统才会重新计算 5 天的归档期限。</p>
          </div>
          <div v-else>
            <strong>停止自动逾期催办和反馈完成通知</strong>
            <p>归档后，所有版本仍可正常反馈和手动发送通知。手动归档后，即使上传新稿，也需手动取消归档才能恢复自动通知。</p>
          </div>
        </div>
      </template>
      <template #footer>
        <el-button :disabled="archiveSaving" @click="archiveOpen = false">返回</el-button>
        <el-button type="primary" :loading="archiveSaving" @click="confirmBatchArchive">
          {{ archiveBatch?.archived ? '确认取消归档' : '确认归档' }}
        </el-button>
      </template>
    </el-dialog>
    <el-drawer :model-value="!!historyBatch" title="历史版本" size="min(960px, 100%)"
      @update:model-value="(open: boolean) => { if (!open) historyBatch = undefined }">
      <template v-if="historyBatch">
        <div class="history-summary">
          <span>材料批次</span>
          <strong>{{ historyBatch.name }}</strong>
        </div>
        <div v-if="historyErrors[historyBatch.id]" class="history-error">
          <el-alert title="历史版本加载失败" type="error" :closable="false" show-icon />
          <el-button @click="loadHistory(historyBatch.id)">重新加载</el-button>
        </div>
        <el-table v-else v-loading="historyLoading[historyBatch.id]" class="history-table" stripe
          :data="histories[historyBatch.id] || []" row-key="id" empty-text="暂无上传版本">
          <el-table-column label="版本" width="150">
            <template #default="{ row, $index }">
              <div class="history-version">
                <strong>{{ [versionTypeLabel(row.versionNo, row.versionName), `v${row.versionNo}`].filter(Boolean).join(' ') }}</strong>
                <el-tag v-if="$index === 0" size="small" effect="light">最新</el-tag>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="fileName" label="PPT 原文件" min-width="140" show-overflow-tooltip />
          <el-table-column label="上传时间" width="185">
            <template #default="{ row }">{{ dateText(row.uploadedAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="168" fixed="right">
            <template #default="{ row }">
              <div class="history-actions">
                <!-- 暂时隐藏历史版本中的调整经办人入口。
                <el-button v-if="row.status === 'ANALYZED'" link type="primary"
                  @click="openVersionAssignments(row.id, row.versionNo)">调整经办人</el-button> -->
                <el-button link type="primary" :title="row.fileName" @click="download(row)">下载原件</el-button>
                <el-dropdown v-if="row.status === 'ANALYZED' || row.detailFileName || row.uploadedBy === getLoggedInUser()?.userId"
                  trigger="click" placement="bottom-end" :show-arrow="false" popper-class="ppt-version-menu">
                  <el-button link type="primary" class="history-more">更多<el-icon class="el-icon--right"><ArrowDown /></el-icon></el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="row.status === 'ANALYZED'" :icon="row.detailRevision ? Switch : Upload"
                        @click="detailTarget = { version: row, batch: historyBatch?.name || '' }">
                        {{ row.detailRevision ? '替换明细 Excel' : '上传明细 Excel' }}
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.detailFileName" :title="row.detailFileName" :icon="Download"
                        @click="downloadDetails(row)">下载明细 Excel</el-dropdown-item>
                      <el-dropdown-item v-if="row.uploadedBy === getLoggedInUser()?.userId" :icon="Document"
                        @click="pdfVersion = row">上传 PPT 预览文件（PDF）</el-dropdown-item>
                      <el-dropdown-item v-if="row.id === latestAnalyzedVersion" :icon="Refresh" divided
                        @click="openReRecognition(row.id, row.versionNo, row.fileName)">按当前规则重新识别事项</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </el-drawer>
    <PptReRecognitionDialog v-if="reRecognition" :key="reRecognition.versionId" v-bind="reRecognition"
      @applied="refresh" @close="reRecognition = undefined" />
    <PptDetailsDialog v-if="detailTarget" ref="detailsDialog" :key="detailTarget.version.id" v-bind="detailTarget" @close="detailTarget = undefined"
      @refresh="loadHistory" />
    <PptPreviewPdfDialog v-if="pdfVersion" :key="pdfVersion.id" :version="pdfVersion" @close="pdfVersion = undefined" />
    <PptVersionAssignmentsDialog v-if="assignmentVersion" :key="assignmentVersion.id"
      :version-id="assignmentVersion.id" :version-no="assignmentVersion.versionNo"
      @close="assignmentVersion = undefined" />

    <el-dialog v-if="!reviewing" v-model="dialog" class="ppt-dialog ppt-batch-dialog material-upload-dialog" title="新增材料"
      width="min(880px, 96vw)" align-center append-to-body
      destroy-on-close :show-close="!busy" :close-on-click-modal="false" :close-on-press-escape="!busy">
      <el-steps :active="0" finish-status="success" simple class="import-steps">
        <el-step title="上传 PPT" />
        <el-step title="核对页面" />
      </el-steps>
      <el-alert v-if="uploadError" :title="uploadError" type="error" :closable="false" class="notice" />
      <el-form id="material-upload-form" class="material-upload-form" label-position="top" :disabled="busy" @submit.prevent="submit">
        <el-form-item v-if="!fixedBatch" label="批次归属">
          <el-radio-group v-model="mode">
            <el-radio-button value="new">新建批次</el-radio-button>
            <el-radio-button value="existing" :disabled="!batches.length">加入已有批次</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="mode === 'new'" label="材料类型" required>
          <el-select v-model="materialType" filterable clearable placeholder="选择材料类型">
            <el-option v-for="item in materialTypes" :key="item.name" :label="item.name" :value="item.name" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="mode === 'new'" label="批次名称"
          :error="batchNameTaken ? '批次名称已存在，请更换名称或选择已有批次' : ''">
          <el-input v-model="batchName" placeholder="例如 11 月第 2 周例会" maxlength="255" />
        </el-form-item>
        <el-form-item v-else label="材料批次">
          <strong v-if="fixedBatch">{{ selectedBatch?.name || batchName }}</strong>
          <el-select v-else v-model="batchId" filterable placeholder="搜索批次名称或文件名"
            :filter-method="(term: string) => batchSearch = term" @visible-change="batchSearch = ''">
            <el-option v-for="batch in matchingBatches" :key="batch.id" :label="batch.name" :value="batch.id" />
          </el-select>
          <div v-if="selectedBatch?.fileName" class="last-upload">最近上传 {{ selectedBatch.fileName }} · {{ dateText(selectedBatch.uploadedAt) }}</div>
        </el-form-item>
        <el-form-item v-if="mode === 'existing' && selectedBatch" label="材料类型">
          <span>{{ selectedBatch.materialType || '历史默认' }}</span>
        </el-form-item>
        <el-form-item label="稿件类型">
          <el-radio-group v-model="versionName" aria-label="稿件类型">
            <el-radio-button value="初稿">初稿</el-radio-button>
            <el-radio-button value="终稿">终稿</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="notificationFields?.feedbackAddress">
          <el-checkbox v-model="cloudDocFeedback" class="cloud-feedback-option">
            <span class="cloud-feedback-title">通过云文档反馈</span>
            <span class="cloud-feedback-hint">勾选后，通知会附上收件部门已配置的云文档链接。</span>
          </el-checkbox>
        </el-form-item>
        <el-form-item v-if="notificationFields?.newsAddress" label="网讯地址（选填）">
          <el-input v-model="newsUrl" maxlength="1024" placeholder="填写网讯地址" />
        </el-form-item>
        <el-form-item v-if="notificationFields?.detailAddress" label="明细地址（选填）">
          <el-input v-model="detailUrl" maxlength="1024" placeholder="填写明细地址" />
        </el-form-item>
        <el-form-item v-if="notificationFields?.materialContact" label="材料联系人（选填）" :error="contactImageError">
          <div>
            <input ref="contactImageInput" type="file" accept=".png,.jpg,.jpeg,image/png,image/jpeg,image/jpg" hidden :disabled="busy"
              @change="selectContactImage" />
            <div class="file-picker-row">
              <button type="button" class="file-picker-button" aria-label="选择材料联系人图片"
                :disabled="busy" @click="contactImageInput?.click()">选择图片</button>
              <span v-if="contactImage" class="file-picker-name">{{ contactImage.name }}</span>
              <el-button v-if="contactImage || contactImageError" link type="danger" @click="clearContactImage">
                {{ contactImage ? '移除' : '清除' }}
              </el-button>
            </div>
            <div class="file-hint">支持 PNG、JPG、JPEG，最大 512 KB 和 400 万像素。</div>
          </div>
        </el-form-item>
        <el-form-item>
          <input ref="pptFileInput" type="file" accept=".pptx" hidden :disabled="busy"
            @change="file = readSelectedFile($event) ?? file" />
          <button type="button" class="file-picker" :class="{ 'has-file': file }"
            :disabled="busy" @click="pptFileInput?.click()">
            <el-icon class="upload-icon" aria-hidden="true"><UploadFilled /></el-icon>
            <span class="ppt-file-info" aria-live="polite">
              <strong>{{ file?.name || '点击选择 PPT 文件' }}</strong>
              <span>{{ file ? '点击更换文件' : '支持 .pptx 格式' }}</span>
            </span>
          </button>
        </el-form-item>
        <el-form-item label="明细 Excel（可选）" class="upload-field">
          <div class="attachment">
            <input ref="detailInput" type="file" accept=".xlsx,.xls" hidden :disabled="busy"
              @change="detailFile = readSelectedFile($event) ?? detailFile" />
            <div class="file-picker-row">
              <button type="button" class="file-picker-button" aria-label="选择明细 Excel" aria-describedby="detail-file-hint detail-format"
                :disabled="busy" @click="detailInput?.click()">{{ detailFile ? '更换文件' : '选择文件' }}</button>
              <span class="file-picker-name">{{ detailFile?.name || '未选择文件' }}</span>
              <el-button v-if="detailFile" link type="danger" :disabled="busy" @click="detailFile = undefined">移除</el-button>
              <span id="detail-format" class="file-format">.xlsx / .xls · 最大 10 MB</span>
            </div>
            <div id="detail-file-hint" class="attachment-guide">
              <el-icon aria-hidden="true"><InfoFilled /></el-icon>
              <div>
                <p>每个部门一张表，表名包含部门全称。每行填写「页码」和「补充说明」。</p>
                <p>从 PPT 第 1 页开始计数，跳过的页面也算在内。同页说明按顺序合并。</p>
                <p v-if="mode === 'existing'">新版本如需明细，请核对页码后重新上传 Excel。</p>
              </div>
            </div>
          </div>
        </el-form-item>
        <el-form-item label="预览 PDF（可选）" class="upload-field">
          <div class="attachment">
            <input ref="previewPdfInput" type="file" accept=".pdf,application/pdf" hidden :disabled="busy"
              @change="previewPdf = readSelectedFile($event) ?? previewPdf" />
            <div class="file-picker-row">
              <button type="button" class="file-picker-button" aria-label="选择文件（预览 PDF）"
                aria-describedby="preview-pdf-hint pdf-format" :disabled="busy" @click="previewPdfInput?.click()">选择文件</button>
              <span class="file-picker-name" aria-live="polite">{{ previewPdf?.name || '未选择文件' }}</span>
              <span id="pdf-format" class="file-format">.pdf · 最大 50 MB</span>
            </div>
            <div id="preview-pdf-hint" class="attachment-guide">
              <el-icon aria-hidden="true"><InfoFilled /></el-icon>
              <p>请从本次 PPT 导出完整 PDF，保持页数和顺序一致。PDF 仅用于预览。</p>
            </div>
            <el-button v-if="previewPdf" link type="primary" :disabled="busy" @click="previewPdf = undefined">取消 PDF，使用 PPT 预览</el-button>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button :disabled="busy" @click="dialog = false">取消</el-button>
        <el-button type="primary" native-type="submit" form="material-upload-form" :loading="busy"
          :disabled="!canSubmit || batchNameTaken">解析 PPT</el-button>
      </template>
    </el-dialog>
    <section v-if="reviewing" class="review-screen" aria-labelledby="ppt-review-heading">
      <header class="page-header">
        <div>
          <h2 id="ppt-review-heading" ref="reviewHeading" tabindex="-1">核对页面</h2>
          <p v-if="file">{{ file.name }}</p>
          <p v-if="previewPdf">预览来源：{{ previewPdf.name }}</p>
        </div>
      </header>
        <section v-if="reviewLoaded && duplicateTitles.length" class="title-conflicts" aria-label="重复标题">
          <div class="conflict-summary">
            <el-icon aria-hidden="true"><WarningFilled /></el-icon>
            <div>
              <strong role="status">发现 {{ duplicateTitles.length }} 组重复标题，涉及 {{ duplicatePages.size }} 页</strong>
              <p>{{ chapterMode ? '同一章内的标题去掉编号后不能重复。' : '' }}点击页码修改标题，或跳过无需导入的页面。</p>
            </div>
            <button type="button" aria-controls="ppt-conflict-list" :aria-expanded="!conflictsCollapsed"
              @click="conflictsCollapsed = !conflictsCollapsed">
              {{ conflictsCollapsed ? '展开' : '收起' }}<el-icon><ArrowDown /></el-icon>
            </button>
          </div>
          <ul v-show="!conflictsCollapsed" id="ppt-conflict-list" class="conflict-list">
            <li v-for="group in duplicateTitles" :key="group.pages[0]">
              <span>{{ group.title }}</span>
              <div>
                <button v-for="page in group.pages" :key="page" type="button" :disabled="busy"
                  :aria-current="selectedPage === page ? 'page' : undefined"
                  :aria-label="'定位到第 ' + page + ' 页'" @click="locateDuplicate(page)">第 {{ page }} 页</button>
              </div>
            </li>
          </ul>
        </section>
        <el-alert v-if="reviewLoaded && emptyTitlePages.size" type="error" :closable="false" class="review-error"
          :title="'请填写第 ' + [...emptyTitlePages].join('、') + ' 页的标题'" />
        <el-alert v-if="reviewError" :title="reviewError" type="error" :closable="false" class="review-error" />
        <p v-if="!reviewLoaded && busy" role="status">正在解析页面标题…</p>
        <template v-if="reviewLoaded">
          <div class="review-toolbar">
            <div class="review-filters" role="group" aria-label="页面筛选">
              <button v-for="filter in reviewFilters" :key="filter.key" type="button" class="review-filter"
                :aria-pressed="reviewFilter === filter.key" @click="reviewFilter = filter.key">
                {{ filter.label }} <span>{{ filter.count }}</span>
              </button>
            </div>
            <el-button v-if="unassignedRows.length" :disabled="busy"
              @click="openBoardEditor(unassignedRows[0], true)">
              批量分配全部 {{ unassignedRows.length }} 个未归属页
            </el-button>
          </div>
          <div class="review-workspace">
            <section class="review-index" aria-label="PPT 页面列表">
              <div class="review-search">
                <el-input v-model="reviewSearch" :prefix-icon="Search" clearable
                  placeholder="搜索页码、标题或板块" aria-label="搜索页码、标题或板块" />
              </div>
              <ul v-if="visibleReviewRows.length" ref="reviewList" class="review-list">
                <li v-for="row in visibleReviewRows" :key="row.page">
                  <button type="button" class="review-page" :aria-current="row.page === selectedPage ? 'page' : undefined"
                    @click="selectedPage = row.page">
                    <span class="review-page-number" :class="{ 'page-conflict': duplicatePages.has(row.page) }"
                      :title="duplicatePages.has(row.page) ? '标题重复' : undefined">P{{ row.page }}</span>
                    <span class="review-page-text">
                      <strong :title="pageTitle(row)">{{ pageTitle(row).trim() || '无标题' }}</strong>
                      <small :title="row.section">{{ row.section || '—' }}</small>
                    </span>
                    <span class="review-status" :data-status="pageStatus(row).key">{{ pageStatus(row).label }}</span>
                  </button>
                </li>
              </ul>
              <div v-else class="review-empty">
                <span>没有符合条件的页面</span>
                <el-button v-if="reviewFilter !== 'all'" link type="primary" @click="reviewFilter = 'all'">
                  在全部页面中查看
                </el-button>
              </div>
            </section>
            <section v-if="selectedReviewRow" :key="selectedReviewRow.page" class="review-detail" aria-label="当前页设置">
              <header class="review-detail-header">
                <h3>第 {{ selectedReviewRow.page }} 页 <small>/ {{ reviewRows.length }}</small></h3>
                <span class="review-status" :data-status="pageStatus(selectedReviewRow).key">
                  {{ pageStatus(selectedReviewRow).label }}
                </span>
              </header>
              <div class="review-page-content">
                <div class="review-preview">
                  <p v-if="reviewPreviewLoading" role="status">正在加载原页预览…</p>
                  <div v-else-if="reviewPreviewError" role="status">
                    {{ reviewPreviewError }}
                    <el-button link type="primary" @click="loadReviewPreview(selectedReviewRow)">重试预览</el-button>
                  </div>
                  <PptSlideViewer v-else plain :page-no="selectedReviewRow.page" :unavailable="true"
                    :slide="reviewPreviewUrl ? { id: selectedReviewRow.page, pageNo: selectedReviewRow.page,
                      imageUrl: reviewPreviewUrl, renderStatus: 'READY' } : undefined" />
                </div>
                <div class="review-fields">
                  <div v-if="selectedReviewRow.titleMatch" class="review-field">
                    <label id="ppt-review-title-match-label">匹配标题</label>
                    <el-select :model-value="selectedReviewRow.titleCandidateIndex" :disabled="busy"
                      class="review-title-match-select"
                      aria-labelledby="ppt-review-title-match-label"
                      @update:model-value="(index: number) => selectTitleCandidate(selectedReviewRow!, index)">
                      <el-option v-for="(candidate, index) in selectedReviewRow.titleMatch.candidates" :key="candidate.title"
                        :label="[candidate.section, candidate.title].filter(Boolean).join(' · ')" :value="index" />
                      <el-option label="使用原始标题并手动配置" :value="-1" />
                    </el-select>
                    <p class="review-field-hint review-original-title">原始标题：{{ selectedReviewRow.titleMatch.originalTitle }}</p>
                  </div>
                  <label class="review-field" for="ppt-review-title">
                    <span>页面标题</span>
                    <el-input id="ppt-review-title" :model-value="pageTitle(selectedReviewRow)" maxlength="512"
                      :placeholder="selectedReviewRow.originalTitle.trim() ? '请输入页面标题' : '无标题，可留空'"
                      :disabled="busy" @update:model-value="editPageTitle(selectedReviewRow, $event)"
                      @blur="selectedReviewRow.titleCandidateIndex < 0 && refreshEditedTitle(selectedReviewRow)" />
                    <span v-if="duplicatePages.has(selectedReviewRow.page)" class="title-warning">标题重复，请修改，可在末尾添加（1）、（2）等序号。</span>
                    <span v-else-if="emptyTitlePages.has(selectedReviewRow.page)" class="title-warning">请填写页面标题。</span>
                  </label>
                  <div class="review-field">
                    <div class="review-field-heading">
                      <span>识别方式</span>
                      <el-button v-if="canMaintainDefaults" type="primary" plain size="small"
                        :disabled="busy || !selectedReviewRow.title.trim()"
                        @click="openRecognitionEditor(selectedReviewRow)">
                        {{ selectedReviewRow.pendingRecognition?.has(selectedReviewRow.title.trim()) ? '重新匹配规则' : '配置识别方式' }}
                      </el-button>
                    </div>
                    <p class="review-field-hint">{{ reviewRecognitionSummary(selectedReviewRow) }}</p>
                    <el-select v-if="selectedReviewRow.recognition?.ruleMode === 'RULE_CONFLICT' && !selectedReviewRow.skip
                      && !selectedReviewRow.pendingRecognition?.has(selectedReviewRow.title.trim())"
                      :model-value="selectedReviewRow.recognitionMethod === 'default' ? selectedReviewRow.defaultRecognitionMode : ''"
                      :disabled="busy" placeholder="多条规则命中，请选择本页识别范围" aria-label="规则冲突时的识别范围"
                      @update:model-value="resolveRecognitionConflict(selectedReviewRow, $event)">
                      <el-option v-for="[value, label] in pptManualRecognitionOptions" :key="value" :label="label" :value="value" />
                    </el-select>
                  </div>
                  <div v-if="!usesDepartmentAssignment(selectedReviewRow)" class="review-field">
                    <div class="review-field-heading">
                      <label id="ppt-review-board-label">所属板块</label>
                      <el-button v-if="canCreateBoard && !selectedReviewRow.skip" link type="primary" :disabled="busy"
                        @click="openBoardEditor(selectedReviewRow, false, true)">新建板块</el-button>
                    </div>
                    <el-select v-model="selectedReviewRow.section" filterable placeholder="选择已有板块"
                      no-data-text="请先在参数配置中维护板块"
                      aria-labelledby="ppt-review-board-label" :disabled="busy || selectedReviewRow.skip">
                      <el-option v-for="section in boardOptions" :key="section" :label="section" :value="section" />
                    </el-select>
                  </div>
                  <p v-if="noBoardMode && selectedReviewRow.section && !selectedReviewRow.skip" class="review-field-hint">
                    所属板块：{{ selectedReviewRow.section }}
                  </p>
                  <div v-if="!noBoardMode && selectedReviewRow.section && !selectedReviewRow.skip
                    && (chapterMode || selectedBoardContacts)" :key="selectedReviewRow.section"
                    class="review-field review-contact">
                    <label id="ppt-review-contact-label">板块联系人</label>
                    <PptBoardContactList v-if="selectedBoardContacts" :user-ids="selectedBoardContacts"
                      :names="boardContactNames(selectedBoardContacts)" />
                    <template v-else>
                      <el-select :model-value="selectedContactIds" class="board-contact-picker" multiple filterable remote
                        :reserve-keyword="false"
                        aria-labelledby="ppt-review-contact-label" placeholder="搜索姓名或认证号，可多选" :disabled="busy"
                        :remote-method="searchBoardContacts" :loading="boardContactLoading"
                        :no-data-text="boardContactSearchFailed ? '搜索失败，请重试' : '未找到联系人'"
                        @update:model-value="selectReviewContacts"
                        @visible-change="(open: boolean) => { if (!open) searchBoardContacts(''); }">
                        <template #label="{ value }">{{ boardContactLabel(value) }}</template>
                        <el-option v-for="person in matchingBoardContacts" :key="person.userId"
                          :label="boardContactLabel(person.userId)" :value="person.userId" />
                      </el-select>
                      <p v-if="selectedContactIds.length" class="review-field-hint" aria-live="polite">已选择 {{ selectedContactIds.length }} 位联系人</p>
                      <small v-else>可补充板块联系人。</small>
                    </template>
                  </div>
                  <div v-if="usesTitleHandlers(selectedReviewRow)" :key="`handlers-${selectedHandlerTitle}`"
                    class="review-field review-contact review-title-handlers">
                    <div class="review-field-heading">
                      <label id="ppt-review-handlers-label">标题经办人</label>
                      <el-button link type="primary" :disabled="busy" @click="openHandlerReuse(selectedReviewRow)">
                        复用其他标题经办人
                      </el-button>
                    </div>
                    <div v-if="savedHandlersForReview.length" class="review-saved-handlers">
                      <span>已配置</span>
                      <strong :title="boardContactLabel(savedHandlersForReview[0])">{{ boardContactName(savedHandlersForReview[0]) }}</strong>
                      <button v-if="savedHandlersForReview.length > 1" type="button" class="review-handler-count"
                        :aria-label="`查看全部 ${savedHandlersForReview.length} 位已配置经办人`" aria-haspopup="dialog"
                        @click="openHandlerList(selectedReviewRow.title)">+{{ savedHandlersForReview.length - 1 }}</button>
                    </div>
                    <el-select :model-value="draftHandlersForReview" class="review-handler-picker" multiple filterable remote remote-show-suffix
                      fit-input-width :reserve-keyword="false" :offset="handlerDropdownOffset"
                      popper-class="ppt-review-handler-dropdown" :popper-options="handlerDropdownOptions"
                      aria-labelledby="ppt-review-handlers-label" placeholder="搜索并补充经办人，可多选"
                      :disabled="busy" :remote-method="searchHandlers" :loading="handlerLoading"
                      :no-data-text="handlerSearchFailed ? '搜索失败，请重试' : '未找到经办人'"
                      @update:model-value="handlerChoices.set(selectedHandlerTitle, $event)"
                      @visible-change="(open: boolean) => { handlerPickerPage = open ? selectedPage : undefined; if (!open) searchHandlers(''); }">
                      <template #tag>
                        <div v-if="draftHandlersForReview.length" class="review-handler-selection">
                          <button type="button" class="review-handler-count review-handler-first" aria-haspopup="dialog"
                            :title="boardContactLabel(draftHandlersForReview[0])"
                            :aria-label="`查看全部 ${draftHandlersForReview.length} 位补选经办人`" :disabled="busy"
                            @click.stop="openHandlerList(selectedReviewRow.title)">{{ boardContactName(draftHandlersForReview[0]) }}</button>
                          <button v-if="draftHandlersForReview.length > 1" type="button" class="review-handler-count"
                            :aria-label="`还有 ${draftHandlersForReview.length - 1} 位补选经办人，查看完整名单`"
                            aria-haspopup="dialog" :disabled="busy"
                            @click.stop="openHandlerList(selectedReviewRow.title)">+{{ draftHandlersForReview.length - 1 }}</button>
                        </div>
                      </template>
                      <el-option v-for="person in handlerOptions(titleHandlerIds(selectedReviewRow.title))" :key="person.userId"
                        :label="person.name || person.userId" :value="person.userId"
                        :disabled="!person.department || savedHandlersForReview.includes(person.userId)">
                        <div class="review-handler-option" :title="[boardContactLabel(person.userId), person.department].filter(Boolean).join(' · ')">
                          <strong>{{ person.name || person.userId }}</strong>
                          <span>{{ [person.department, person.userId].filter(Boolean).join(' · ') }}</span>
                        </div>
                      </el-option>
                    </el-select>
                    <small v-if="!titleHandlerIds(selectedReviewRow.title).length">暂未配置经办人，部门事项将保留为待分派。</small>
                    <p class="review-field-hint">按标题和部门分派。缺少同部门经办人的事项会保留为待分派。</p>
                  </div>
                </div>
              </div>
              <footer class="review-detail-footer">
                <span v-if="duplicatePages.has(selectedReviewRow.page)" class="title-warning">标题重复，请修改或跳过本页</span>
                <el-checkbox :model-value="selectedReviewRow.skip" :disabled="busy"
                  @update:model-value="setReviewSkip(selectedReviewRow, $event === true)">跳过本页</el-checkbox>
                <div class="review-navigation">
                  <el-button size="small" :disabled="!previousReviewRow"
                    @click="selectedPage = previousReviewRow?.page">上一页</el-button>
                  <el-button size="small" :disabled="!nextReviewRow"
                    @click="selectedPage = nextReviewRow?.page">下一页</el-button>
                </div>
              </footer>
            </section>
            <div v-else class="review-empty">选择页面后可核对原页和识别设置</div>
          </div>
        </template>
        <div class="dialog-actions import-actions">
          <div v-if="reviewLoaded && pendingRows.length" class="review-blockers" role="status">
            <span v-if="unassignedRows.length">{{ unassignedRows.length }} 页待分配板块</span>
            <span v-if="missingHandlerCount">{{ missingHandlerCount }} 页未配置经办人，可先导入</span>
          </div>
          <el-button v-if="!reviewTarget" :disabled="busy" @click="reviewLoaded = false">上一步</el-button>
          <el-button :disabled="busy" @click="dialog = false">取消</el-button>
          <el-button v-if="reviewLoaded" type="primary" :loading="busy" :disabled="!canConfirm" @click="confirmReview">
            保存并识别
          </el-button>
        </div>
    </section>
    <el-dialog v-model="handlerListOpen" title="标题经办人" class="ppt-dialog" width="min(520px, 94vw)"
      align-center append-to-body :close-on-click-modal="false">
      <div class="review-handler-list-content">
        <p class="review-handler-list-title">{{ handlerListTitle }}</p>
        <ul v-if="handlerListIds.length" class="review-handler-list">
          <li v-for="id in handlerListIds" :key="id">
            <div class="review-handler-list-person">
              <strong>{{ boardContactName(id) }}</strong>
              <div class="review-handler-list-details">
                <span>{{ handlerListDepartments.get(id) || '部门未登记' }}</span>
                <span v-if="boardContactName(id) !== id">{{ id }}</span>
              </div>
            </div>
            <span v-if="savedTitleHandlers.get(handlerListKey)?.includes(id)" class="review-handler-list-status">已配置</span>
            <el-button v-else plain size="small" type="danger" class="review-handler-list-remove"
              :disabled="busy" :aria-label="`移除 ${boardContactName(id)}`"
              @click="removeDraftHandler(id)">移除</el-button>
          </li>
        </ul>
        <p v-else class="review-handler-list-empty" role="status">暂无经办人</p>
      </div>
    </el-dialog>
    <PptTitleHandlerReuseDialog v-model="reuseHandlersOpen" :title="reuseHandlerTitle" :material-type="materialType"
      :source-handlers-by-title="reuseSourceHandlers"
      :existing-ids="reuseExistingIds" :saving="busy"
      :note="`可搜索本次上传的页面和「${materialType || '历史默认'}」参数配置中的标题。经办人自动去重，随导入一起保存。`"
      @apply="addReusedHandlers" />
    <el-dialog v-model="recognitionEditorOpen" title="配置识别方式" class="ppt-dialog" width="min(680px, 94vw)"
      align-center append-to-body destroy-on-close :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy">
      <el-form label-position="top" :disabled="busy || recognitionSaved" @submit.prevent="saveRecognitionSettings">
        <el-form-item label="页面标题">{{ recognitionTarget?.title }}</el-form-item>
        <p v-if="!recognitionSaved" class="review-field-hint">设置对该标题全局生效，保存后会重新匹配本次导入中的同标题页面。</p>
        <p v-else-if="!recognitionError" class="review-field-hint">全局设置已保存，可以重新匹配尚未刷新的页面。</p>
        <p v-if="recognitionLoading" role="status">正在加载识别设置…</p>
        <el-alert v-if="recognitionError" :title="recognitionError" type="error" :closable="false" />
        <el-button v-if="recognitionError && !initialScanRules && !recognitionSaved" link type="primary" @click="loadRecognitionSettings">重新加载识别设置</el-button>
        <PptRecognitionSettings v-if="recognitionEditorOpen && initialScanRules" ref="recognitionEditor"
          v-model="recognitionScope" :initial-rules="initialScanRules" :editable="!recognitionSaved" />
      </el-form>
      <template #footer>
        <el-button :disabled="busy" @click="recognitionEditorOpen = false">{{ recognitionSaved ? '关闭' : '取消' }}</el-button>
        <el-button type="primary" :disabled="!initialScanRules && !recognitionSaved" :loading="busy" @click="saveRecognitionSettings">
          {{ recognitionSaved ? '重新匹配同标题页面' : '保存全局设置' }}
        </el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="boardEditorOpen" :title="creatingBoard ? '新建板块' : '分配板块'" class="ppt-dialog" width="min(480px, 92vw)"
      align-center append-to-body destroy-on-close :close-on-click-modal="false">
      <p class="board-editor-title">{{ assigningUnassigned ? '为未归属页面指定同一板块' : editingRow?.title || '无标题' }}</p>
      <el-form label-position="top" @submit.prevent="applyBoard">
        <el-form-item v-if="creatingBoard" label="板块名称" required :error="duplicateBoard ? '板块已存在，请选择已有板块' : ''">
          <el-input v-model="boardName" maxlength="512" />
        </el-form-item>
        <el-form-item v-else label="已有板块">
          <el-select v-model="existingBoard" placeholder="选择板块" no-data-text="请先在参数配置中维护板块" filterable @change="boardContactIds = []">
            <el-option v-for="section in boardOptions" :key="section" :value="section" :label="section" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="draftSection && (chapterMode || draftContact)" label="板块联系人">
          <PptBoardContactList v-if="draftContact" :user-ids="draftContact" :names="boardContactNames(draftContact)" />
          <el-select v-else v-model="boardContactIds" class="board-contact-picker" multiple
            :reserve-keyword="false"
            placeholder="搜索姓名或认证号，可多选" filterable remote
            :remote-method="searchEditorContacts" :loading="editorContactLoading"
            :no-data-text="editorContactSearchFailed ? '搜索失败，请重试' : '未找到联系人'"
            @visible-change="(open: boolean) => { if (!open) searchEditorContacts(''); }">
            <template #label="{ value }">
              {{ boardContactLabel(value) }}
            </template>
            <el-option v-for="person in matchingEditorContacts" :key="person.userId"
              :label="boardContactLabel(person.userId)" :value="person.userId" />
          </el-select>
          <p v-if="!draftContact" class="board-contact-hint" aria-live="polite">
            {{ boardContactIds.length ? `已选择 ${boardContactIds.length} 位联系人` : '可补充板块联系人。' }}
          </p>
        </el-form-item>
        <div class="dialog-actions">
          <el-button @click="boardEditorOpen = false">取消</el-button>
          <el-button type="primary" native-type="submit" :disabled="!canApplyBoard">确定</el-button>
        </div>
      </el-form>
    </el-dialog>
  </div>
</template>

<style>
/* 弹窗挂载到 body，单独调整可用高度，让常用上传项和底栏同时可见。 */
.material-upload-dialog.ppt-dialog.el-dialog { max-height: 96dvh; }
.material-upload-dialog.ppt-dialog .el-dialog__body { padding-block: 14px; }
.material-upload-dialog .material-upload-form .el-form-item__label { margin-bottom: 4px; }
.material-upload-dialog .material-upload-form .upload-field .el-form-item__label { margin-bottom: 0; }
/* 下拉层挂载到 body，仅为历史版本菜单设置样式。 */
.el-popper.ppt-version-menu {
  border: 1px solid #dfe6f1;
  border-radius: 10px;
  box-shadow: 0 8px 24px #1836631a, 0 2px 6px #1836630a;
}
.ppt-version-menu .el-dropdown-menu { padding: 6px; border-radius: 10px; }
.ppt-version-menu .el-dropdown-menu__item {
  padding: 9px 12px;
  border-radius: 6px;
  color: #30435f;
  font-size: 14px;
  line-height: 20px;
}
.ppt-version-menu .el-dropdown-menu__item .el-icon { margin-right: 10px; font-size: 16px; color: #607899; }
.ppt-version-menu .el-dropdown-menu__item:not(.is-disabled):is(:hover, :focus) {
  background: #edf3ff;
  color: #2454c6;
}
.ppt-version-menu .el-dropdown-menu__item:is(:hover, :focus) .el-icon { color: inherit; }
.ppt-version-menu .el-dropdown-menu__item--divided { margin: 5px 10px; border-color: #e5ebf4; }
</style>

<style scoped>
.history-summary {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-bottom: 16px;
  padding: 12px 16px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  background: var(--el-fill-color-light);
  overflow-wrap: anywhere;
}
.history-summary span { color: var(--el-text-color-secondary); font-size: 13px; }
.history-error { display: flex; flex-wrap: wrap; gap: 12px; }
.history-table { border: 1px solid var(--el-border-color-light); border-radius: 8px; }
.history-version { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.history-actions { display: flex; align-items: center; gap: 12px; white-space: nowrap; }
.history-actions :deep(.el-button) { flex: none; margin-left: 0; white-space: nowrap; }
.history-more[aria-expanded="true"] { background: #edf3ff; color: #2454c6; }
.history-more[aria-expanded="true"] .el-icon { transform: rotate(180deg); }
.import-steps { margin-bottom: 12px; padding-block: 10px; }
#ppt-review-heading:focus { outline: none; }
.review-error { margin-bottom: 12px; }
.title-warning { color: #a5420b; font-size: 13px; line-height: 1.5; }
.title-conflicts {
  margin-bottom: 12px; border: 1px solid #f2cd93; border-radius: 12px; background: #fffbf2;
  color: #783b0d; font-size: 13px; line-height: 1.5;
}
.conflict-summary { display: flex; align-items: center; gap: 10px; padding: 10px 14px; }
.conflict-summary > .el-icon { flex: none; color: #cb6908; font-size: 20px; }
.conflict-summary strong { font-size: 14px; }
.conflict-summary p { margin: 2px 0 0; color: #82542b; }
.title-conflicts button {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px; padding: 4px 9px;
  color: #884205; background: transparent; border: 1px solid transparent; border-radius: 6px;
  cursor: pointer; font: inherit; white-space: nowrap;
}
.conflict-summary button { margin-left: auto; }
.conflict-summary button[aria-expanded="true"] .el-icon { transform: rotate(180deg); }
.conflict-list {
  max-height: min(17vh, 154px); overflow: auto; list-style: none; margin: 0 14px; padding: 0;
  border-top: 1px solid #f4dfbc; overscroll-behavior: contain;
}
.conflict-list li { display: flex; align-items: center; gap: 8px 18px; flex-wrap: wrap; padding: 7px 0; }
.conflict-list li + li { border-top: 1px dashed #f4dfbc; }
.conflict-list li > span { overflow-wrap: anywhere; font-weight: 600; }
.conflict-list li > div { display: flex; gap: 6px; flex-wrap: wrap; }
.conflict-list button { border-color: #eec58a; background: white; font-variant-numeric: tabular-nums; }
.title-conflicts button:hover { background: #ffedcb; }
.conflict-list button[aria-current="page"] { background: #9a4b09; border-color: #9a4b09; color: white; }
.title-conflicts button:focus-visible { outline: 2px solid #2855c4; outline-offset: -1px; }
.review-page .page-conflict { background: #ffedcb; color: #8b4305; padding: 3px 0; text-align: center; border-radius: 5px; }
.review-toolbar, .review-detail-header, .review-detail-footer {
  display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px;
}
.review-toolbar { margin-bottom: 12px; }
.review-filters { display: flex; flex-wrap: wrap; gap: 4px; }
.review-filter {
  display: inline-flex; align-items: center; gap: 5px; min-height: 34px; padding: 4px 8px; border: 1px solid transparent;
  border-radius: 6px; color: #455670; background: transparent; cursor: pointer; font: inherit; white-space: nowrap;
}
.review-filter span { font-size: 12px; font-variant-numeric: tabular-nums; }
.review-filter:hover { background: #f0f4fa; }
.review-filter[aria-pressed='true'] { border-color: #cbdaf7; color: #234ba9; background: #eaf1ff; font-weight: 600; }
.review-workspace {
  display: grid; grid-template-columns: clamp(220px, 18vw, 290px) minmax(0, 1fr);
  border: 1px solid #dfe6f0; border-radius: 12px; background: #fff; overflow: hidden;
}
.review-index { display: grid; grid-template-rows: auto minmax(0, 1fr); min-height: 0; border-right: 1px solid #dfe6f0; }
.review-search { padding: 10px; border-bottom: 1px solid #e9eef6; }
.review-list {
  min-height: 0; margin: 0; padding: 0; list-style: none; overflow: auto;
  overscroll-behavior-y: contain; scrollbar-gutter: stable;
}
.review-list li + li { border-top: 1px solid #ebeff5; }
.review-page {
  display: grid; grid-template-columns: 38px minmax(0, 1fr) auto; gap: 8px; align-items: center; width: 100%;
  min-height: 49px; padding: 6px 10px; border: 0; border-left: 3px solid transparent; background: #fff;
  color: #243651; cursor: pointer; text-align: left; font: inherit;
}
.review-page:hover { background: #f4f7fb; }
.review-page[aria-current='page'] { border-left-color: #2855c4; background: #eaf1ff; }
.review-page:focus-visible, .review-filter:focus-visible { outline: 2px solid #2855c4; outline-offset: -2px; }
.review-page-number { color: #455670; font-size: 12px; font-variant-numeric: tabular-nums; }
.review-page-text { display: grid; gap: 3px; min-width: 0; }
.review-page-text > * { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.review-page-text small, .review-detail h3 small { color: #52627a; }
.review-status {
  justify-self: end; padding: 3px 6px; border-radius: 4px; color: #4a596e; background: #edf0f5;
  font-size: 12px; white-space: nowrap;
}
.review-status[data-status='pending'] { color: #805016; background: #fff1d8; }
.review-status[data-status='ready'] { color: #236344; background: #e7f4ec; }
.review-detail {
  display: grid; grid-template-rows: auto minmax(min-content, 1fr) auto; gap: 14px;
  min-width: 0; min-height: 0; padding: 16px; overflow: auto;
  container-type: inline-size;
}
.review-detail h3 { margin: 0; color: #243651; font-size: 16px; }
.review-detail h3 small { margin-left: 4px; font-weight: 400; }
.review-preview, .review-empty {
  display: grid; min-width: 0; place-content: center; justify-items: center; gap: 8px; padding: 12px;
  color: #52627a; text-align: center;
}
.review-page-content { display: grid; grid-template-columns: minmax(0, 1.55fr) minmax(260px, 1fr); gap: 16px; }
.review-preview { position: relative; min-height: 200px; border: 1px solid #e5ebf4; border-radius: 8px; background: #f3f6fb; }

.review-preview :deep(img) { max-height: 400px; }
.review-fields { display: grid; align-content: start; gap: 14px; padding: 16px; border: 1px solid #e5ebf4; border-radius: 8px; }
.review-field { display: grid; align-content: start; gap: 6px; min-width: 0; }
.review-field > span, .review-field > label, .review-field-heading { color: #243651; font-size: 13px; font-weight: 600; }
.review-required::before { content: '*'; color: var(--el-color-danger); margin-right: 4px; }
.review-field-heading { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.review-field :deep(.el-input__wrapper), .review-field :deep(.el-select__wrapper) { min-height: 36px; box-sizing: border-box; }
.review-title-match-select {
  --el-fill-color-blank: #f5f8ff;
  --el-border-color: #ccd9f2;
  --el-text-color-regular: #243651;
  font-weight: 600;
}
.review-original-title { overflow-wrap: anywhere; }
.review-contact-name { padding: 8px 11px; color: #243651; background: #f3f6fb; border-radius: 6px; overflow-wrap: anywhere; }
.review-contact small { color: #805016; font-size: 12px; }
.review-title-handlers { grid-template-columns: minmax(0, 1fr); }
.review-title-handlers .review-field-heading { flex-wrap: wrap; }
.review-saved-handlers, .review-handler-selection {
  display: flex; align-items: center; gap: 6px; min-width: 0;
}
.review-saved-handlers { padding: 5px 9px; border-radius: 6px; background: #f3f6fb; color: #52627a; }
.review-saved-handlers > span { flex-shrink: 0; }
.review-saved-handlers strong, .review-handler-first { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.review-handler-count {
  padding: 2px 6px; border: 0; border-radius: 4px; color: #234ba9;
  background: #eaf1ff; cursor: pointer; font: inherit; white-space: nowrap;
}
.review-handler-count:not(.review-handler-first) { flex-shrink: 0; }
.review-handler-count:hover, .review-handler-count:focus-visible { background: #dce8ff; }
.review-handler-count:disabled { cursor: default; }
.review-handler-picker :deep(.el-select__selection) { flex-wrap: nowrap; }
.review-handler-picker :deep(.el-select__input-wrapper) { flex: 1; min-width: 48px; }
.review-handler-picker :deep(.review-handler-selection + .el-select__input-wrapper.is-hidden) {
  position: static; opacity: 1; z-index: auto;
}
.review-handler-selection { max-width: calc(100% - 54px); }
:global(.ppt-review-handler-dropdown .el-select-dropdown__wrap) {
  max-height: var(--handler-dropdown-height, 224px);
}
:global(.ppt-review-handler-dropdown .el-select-dropdown__item) {
  display: flex; align-items: center; height: 44px; padding: 0 36px 0 12px; line-height: normal;
}
:global(.ppt-review-handler-dropdown .el-select-dropdown__item.is-selected::after) { right: 12px; }
.review-handler-option { display: grid; gap: 2px; min-width: 0; }
.review-handler-option > * { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.review-handler-option span { color: #52627a; font-size: 12px; }
.review-handler-list-content { display: grid; gap: 12px; }
.review-handler-list-title { margin: 0; color: #344663; font-size: 14px; font-weight: 600; overflow-wrap: anywhere; }
.review-handler-list {
  max-height: min(360px, 48dvh); overflow: auto; margin: 0; padding: 0;
  border: 1px solid #e3eaf4; border-radius: 10px; list-style: none;
}
.review-handler-list li {
  display: flex; justify-content: space-between; align-items: center; gap: 12px;
  padding: 10px 12px;
}
.review-handler-list li + li { border-top: 1px solid #e9eef6; }
.review-handler-list-person { display: grid; gap: 3px; min-width: 0; color: #273953; line-height: 1.45; overflow-wrap: anywhere; }
.review-handler-list-person strong { font-size: 14px; font-weight: 650; }
.review-handler-list-details { display: flex; flex-wrap: wrap; gap: 2px 10px; color: #52627a; font-size: 12px; }
.review-handler-list-details span { min-width: 0; }
.review-handler-list-status { flex: none; padding: 3px 8px; border-radius: 6px; background: #edf3fc; color: #2855a5; font-size: 12px; white-space: nowrap; }
.review-handler-list-remove { flex: none; }
.review-handler-list-empty { margin: 0; padding: 20px 12px; border-radius: 10px; background: #f5f8fd; color: #52627a; text-align: center; }
.board-contact-picker :deep(.el-tag) { max-width: 100%; height: auto; min-height: 24px; padding-block: 3px; }
.board-contact-picker :deep(.el-tag__content) { white-space: normal; overflow-wrap: anywhere; }
.board-contact-hint { width: 100%; margin: 5px 0 0; color: #52627a; font-size: 12px; line-height: 1.5; }
.review-field-hint { margin: 0; color: #52627a; font-size: 12px; line-height: 1.5; }
.review-detail-footer { border-top: 1px solid #e9eef6; padding-top: 8px; }
.review-navigation { display: flex; gap: 6px; }
.review-navigation :deep(.el-button + .el-button) { margin-left: 0; }
.import-actions { flex-wrap: wrap; margin-top: 12px; }
.review-blockers { display: flex; flex-wrap: wrap; gap: 4px 12px; margin-right: auto; color: #805016; font-size: 13px; }
@container (max-width: 580px) {
  .review-page-content { grid-template-columns: minmax(0, 1fr); }
  .review-preview { min-height: 175px; }
}
  @media not all and (max-width: 700px) {
  .batch-page.is-reviewing, .review-screen { height: 100%; }
  .review-screen { display: flex; flex-direction: column; }
  .review-screen > :not(.review-workspace) { flex: none; }
  .review-workspace {
    flex: 1 1 0; grid-template-rows: minmax(0, 1fr);
    min-height: 160px;
    max-height: min(62vh, 580px);
    max-height: min(62dvh, 580px);
  }
}
@media (max-width: 700px) {
  .review-workspace { grid-template-columns: minmax(0, 1fr); }
  .review-index { height: 215px; border-right: 0; border-bottom: 1px solid #dfe6f0; }
  .review-detail { padding-inline: 10px; }
  .review-blockers { flex-basis: 100%; }
}
.board-editor-title { margin: 0 0 16px; color: #243651; font-weight: 600; overflow-wrap: anywhere; }
.batch-page { --el-color-primary: #2855c4; padding: clamp(16px, 3vw, 36px); min-height: 100%; box-sizing: border-box; background: #f3f6fb; }
.batch-page:not(.is-reviewing) { padding: clamp(12px, 1.5vw, 20px); }
.page-header, .dialog-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.page-header { margin-bottom: 24px; flex-wrap: wrap; }
.page-header h2 { margin: 0; font-size: 28px; color: #142441; }
.page-header p { margin: 6px 0 0; color: #52627a; font-size: 14px; line-height: 1.6; }
.page-header.upload-header { margin-bottom: 14px; gap: 8px 12px; }
.page-header.upload-header h2 { font-size: 22px; line-height: 1.35; }
.page-header.upload-header p { margin-top: 3px; font-size: 13px; line-height: 1.4; }
.upload-header-actions { margin-inline-start: auto; max-width: 100%; }
.upload-header-actions :deep(.toolbar-controls) { flex-wrap: wrap; }
.add-material { min-height: 32px; padding-inline: 12px; }
.batch-page :deep(.el-button) { border-radius: 8px; }
.archive-target { display: flex; align-items: baseline; gap: 16px; margin-bottom: 16px; }
.archive-target span { flex: none; color: #63748c; }
.archive-target strong { color: #172e50; font-size: 16px; line-height: 1.5; overflow-wrap: anywhere; }
.archive-impact {
  display: flex; gap: 10px; padding: 14px 16px; line-height: 1.65;
  border-radius: 10px; background: #fff7e9; color: #894908;
}
.archive-impact .el-icon { flex: none; margin-top: 2px; font-size: 18px; color: #cf770b; }
.archive-impact.restoring { background: #eef5ff; color: #234fa6; }
.archive-impact.restoring .el-icon { color: #3464cf; }
.archive-impact p { margin: 4px 0 0; color: #485971; }
.material-list { background: #fff; border: 1px solid #dfe6f0; border-radius: 14px; overflow: hidden; box-shadow: 0 4px 16px #22375c0a; }
.material-list :deep(.el-table__cell) { padding-block: 11px; }
.material-list :deep(.el-button.is-link) { padding: 5px 7px; }
.material-list :deep(.el-button.is-link + .el-button.is-link) { margin-left: 2px; }
.material-list :deep(.el-button.is-link:not(:disabled):hover) { background: #e9f0ff; color: #2049b0; }
.notice { margin-bottom: 16px; }
.last-upload { width: 100%; margin-top: 6px; color: #667085; overflow-wrap: anywhere; }
.dialog-actions { justify-content: flex-end; padding-top: 16px; border-top: 1px solid #e9eef6; }
.dialog-actions :deep(.el-button) { min-height: 38px; margin-left: 0; border-radius: 8px; }
.material-upload-form { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; }
.material-upload-form :deep(.el-form-item) { margin: 0; min-width: 0; overflow-wrap: anywhere; }
.material-upload-form :deep(.el-form-item__content) { min-width: 0; }
.upload-field.el-form-item { display: grid; grid-template-columns: 150px minmax(0, 1fr); align-items: start; }
.upload-field :deep(.el-form-item__label) { margin: 0; line-height: 32px; }
.attachment { width: 100%; }
.file-format { margin-left: auto; color: #526783; font-size: 13px; line-height: 1.5; white-space: nowrap; }
.attachment-guide {
  display: flex;
  gap: 8px;
  margin-top: 6px;
  padding: 8px 12px;
  border-radius: 8px;
  background: #f4f7fc;
  color: #425674;
  font-size: 14px;
  line-height: 22px;
}
.attachment-guide .el-icon { flex: none; margin-top: 4px; color: #5274b3; }
.attachment-guide p { margin: 0; }
@media (max-width: 740px) {
  .upload-field.el-form-item { grid-template-columns: minmax(0, 1fr); gap: 6px; }
  .attachment .file-picker-row { flex-wrap: wrap; }
  .attachment .file-format { flex-basis: 100%; }
}
.cloud-feedback-option.el-checkbox {
  box-sizing: border-box;
  width: 100%;
  height: auto;
  min-height: 58px;
  margin: 0;
  padding: 10px 14px;
  gap: 12px;
  border: 1px solid #b5c9ed;
  border-radius: 8px;
  background: #f3f7ff;
  white-space: normal;
}
.cloud-feedback-option:not(.is-disabled):hover,
.cloud-feedback-option.is-checked {
  border-color: #2855c4;
  background: #e8f0ff;
}
.cloud-feedback-option:has(input:focus-visible) { outline: 2px solid #2855c4; outline-offset: 2px; }
.cloud-feedback-option :deep(.el-checkbox__inner) { width: 18px; height: 18px; border-color: #7895c8; }
.cloud-feedback-option :deep(.el-checkbox__input.is-checked .el-checkbox__inner) { border-color: #2855c4; background: #2855c4; }
/* 沿用 Element Plus 的居中定位和选中动画，仅按 18px 方框放大对勾。 */
.cloud-feedback-option :deep(.el-checkbox__inner::after) { width: 4px; height: 8px; border-width: 0 2px 2px 0; }
.cloud-feedback-option :deep(.el-checkbox__label) { display: grid; gap: 3px; padding: 0; line-height: 1.4; }
.cloud-feedback-title { color: #173b92; font-size: 15px; font-weight: 700; }
.cloud-feedback-hint { color: #465b7c; font-size: 13px; }
.cloud-feedback-option.is-disabled { opacity: .65; }
.file-picker {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
  width: 100%;
  min-height: 88px;
  padding: 14px 20px;
  border: 1px dashed #91ade3;
  border-radius: 10px;
  background: #f5f8ff;
  cursor: pointer;
  text-align: left;
  font: inherit;
}
.file-picker:hover:not(:disabled) { background: #edf3ff; border-color: #2855c4; }
.file-picker:focus-visible { outline: 2px solid #2855c4; outline-offset: 2px; }
.file-picker:disabled { cursor: not-allowed; opacity: .65; }
.file-picker.has-file { border-color: #2855c4; }
.ppt-file-info { display: grid; min-width: 0; gap: 2px; color: #526783; font-size: 13px; line-height: 1.5; }
.ppt-file-info strong { overflow-wrap: anywhere; font-size: 16px; color: #2049b0; }
.upload-icon { width: 44px; height: 44px; flex: none; border-radius: 12px; color: #2855c4; background: #e3edff; font-size: 25px; }
.file-picker-row { display: flex; align-items: center; gap: 8px; }
.file-picker-button { flex: none; padding: 5px 10px; border: 1px solid #c3d2ee; border-radius: 6px; background: #fff; color: #2049b0; cursor: pointer; font: inherit; line-height: 1.35; }
.file-picker-button:not(:disabled):hover { background: #e6eeff; }
.file-picker-button:disabled { cursor: not-allowed; opacity: .65; }
.file-picker-name { min-width: 0; color: #314661; line-height: 1.35; overflow-wrap: anywhere; }
.file-hint { margin: 8px 0 0; color: #52627a; font-size: 14px; line-height: 1.65; }
@media (max-width: 640px) {
  .page-header h2 { font-size: 24px; }
}
</style>
