<script setup lang="ts">
/** 例会反馈详情页，根据本人经办关系选择默认目录并维护反馈草稿。 */

import { computed, h, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import type { Directive } from 'vue';
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Clock, EditPen, InfoFilled, Message } from '@element-plus/icons-vue';
import { editPptDetail, deletePptFinding, feedbackHistory, downloadFeedbackDirectory, downloadVersion, feedbackDirectory, feedbackOriginalTitles, overviewContext, resolveFeedbackLink,
  searchPptPeople, sendPptFeedbackNotification, slidePreviewUrl, saveFindingFeedback, pptAnomalyPermissions, PptApiError, pptSourceErrorMessage,
  getPptReportRecipients, type PptReportRecipients } from '../../api/pptAnomaly';
import { searchSkillUsers } from '../../api/skill';
import type { PptFinding, PptVersionWork } from '../../types/pptAnomaly';
import PptSidebarIndex from '../../components/ppt/PptSidebarIndex.vue';
import PptBoardContactList from '../../components/ppt/PptBoardContactList.vue';
import PptSlideViewer from '../../components/ppt/PptSlideViewer.vue';
import { feedbackPageTitle } from '../../components/ppt/feedbackPageTitle';
import PptFeedbackForm from '../../components/ppt/PptFeedbackForm.vue';
import PptFeedbackHistoryDialog from '../../components/ppt/PptFeedbackHistoryDialog.vue';
import PptAssignmentDialog from '../../components/ppt/PptAssignmentDialog.vue';
import MailRecipientDialog from '../../components/MailRecipientDialog.vue';
import type { FeedbackDraft } from '../../components/ppt/feedbackContent';
const router = useRouter();
// 通知链接中的版本和筛选信息由路由守卫转存到 history.state，避免跳转后丢失。
const linkParams = computed(() => {
  if (router.currentRoute.value.path !== '/ppt-anomaly/overview') return new URLSearchParams();
  return new URLSearchParams(window.history.state?.pptFeedbackContext);
});
const recordOwner = computed(() => {
  const owner = linkParams.value.get('recordOwner');
  return owner && owner !== 'null' && owner !== 'undefined' ? owner : undefined;
});
const exactVersion = computed(() => linkParams.value.get('exact') === '1');
const recordMode = computed(() => linkParams.value.get('mode'));
const linkedDepartment = computed(() => linkParams.value.get('department') || undefined);
const historical = computed(() => linkParams.value.get('history') === '1');
const departmentView = computed(() => !!linkedDepartment.value || (!recordOwner.value && linkParams.value.get('scope') === 'mine'));
const scope = ref<'myAssigned' | 'all'>('myAssigned');
const versions = ref<PptVersionWork[]>([]);
const directory = ref<Awaited<ReturnType<typeof feedbackDirectory>>>();
const notificationDepartment = computed(() => directory.value?.departmentViewOnly ? linkedDepartment.value : undefined);
const readOnly = computed(() => historical.value || directory.value?.departmentViewOnly === true
  || (!!recordOwner.value && recordMode.value !== 'edit'));
const assigned = computed(() => directory.value?.assigned ?? []);
const myAssigned = computed(() => directory.value?.myAssigned ?? []);
const departmentFindings = computed(() => directory.value?.departmentFindings ?? []);
const records = computed(() => [...new Map(
  [...departmentFindings.value, ...assigned.value].map(item => [item.id, item]),
).values()]);
const selected = ref<PptFinding>();
/** 读取事项当前经办人，供正文和分派弹窗使用。 */
function handlersFor(id: number) {
  return directory.value?.handlers?.[id] ?? [];
}
const boardContacts = computed(() => directory.value?.contacts ?? {});
const content = ref<HTMLElement>();
const visibleFeedback = ref(new Set<number>());
// 草稿按事项和经办人分栏隔离。保存时只提交当前栏的修改。
const drafts = ref(new Map<string, FeedbackDraft>());
const savedEditors = ref(new Map<string, number>());
const historyDialog = ref<{
  findingId: number;
  conflict?: {
    item: PptFinding;
    editorKey: string;
    action: string;
    rows: { key: string; label: string; draft: FeedbackDraft; storedExplanation: string; revision: string }[];
  };
}>();
const addingFinding = ref(false);

/** 按保存顺序返回反馈栏，仅页面展示时包含有正文的历史栏，草稿和提交只处理当前分派。 */
function feedbackEditors(id: number, includeHistory = false) {
  const handlers = handlersFor(id);
  if (!handlers.length) return [];
  const slots = directory.value?.feedbackEditors?.[id] ?? handlers
    .map(person => ({ handler: person.userId, historical: false, shared: false }));
  // 跨稿更换经办人后，继承的正文仍属于原栏，不能用新经办人的空栏替代。
  return slots.filter(slot => includeHistory || !slot.historical).map(slot => {
    const name = handlers.find(handler => handler.userId === slot.handler)?.name;
    const historicalLabel = slot.shared ? '历史共享说明' : slot.handler ? '历史反馈' : '历史未分派反馈';
    return {
      ...slot,
      // 共享历史栏和未分派填写栏都可能传空账号，必须用不同键区分。
      key: JSON.stringify([id, slot.shared ? null : slot.handler]),
      label: slot.historical ? historicalLabel : slots.length === 1 && handlers.length === 1 ? '' : name || slot.handler,
      showAccount: slot.historical ? slot.handler.length > 0 : handlers.length > 1 && !!name && name !== slot.handler,
    };
  });
}

function assignmentHint(item: PptFinding) {
  if (readOnly.value) return '尚未分派经办人。';
  if (item.canAdjustHandlers) return '分派经办人后即可填写反馈。';
  if (canManage.value) return '请在“调整归属”中指定经办人，再填写反馈。';
  return '请联系负责人分派经办人后再填写反馈。';
}

/** 判断事项当前是否有尚未保存的反馈。 */
function hasFindingDraft(id: number) {
  return feedbackEditors(id).some(editor => drafts.value.has(editor.key));
}
const canManage = ref(false);
const ownDepartments = ref<string[]>([]);
const canAddFinding = computed(() => !!directory.value && !readOnly.value && (canManage.value || ownDepartments.value.length > 0));
const newFindingDepartment = computed(() => {
  const department = linkedDepartment.value;
  if (canManage.value || (department && ownDepartments.value.includes(department))) return department;
  return ownDepartments.value[0];
});
const assignmentDialog = ref<{ finding: PptFinding; handlersOnly?: boolean }>();
const saving = ref(false);
const downloading = ref(false);
const exporting = ref(false);
const notifyOpen = ref(false);
const notifying = ref(false);
const notifyError = ref('');
const notifyLoading = ref(false);
const notifyDepartmentOpen = ref(false);
const notifyDepartment = ref('');
/** 预览按部门全部事项计算，与当前选中的“我的事项”及经办人数无关。 */
const reportPreview = computed(() => {
  const department = notifyDepartment.value;
  const items = departmentFindings.value.filter(item => item.departments.includes(department));
  const total = items.length;
  const pending = items.filter(item => !isFeedbackComplete(item)).length;
  const progress = pending ? `，存在${pending}项待分析反馈` : '';
  const prefix = total ? `【涉及我部内容${total}个${progress}】` : '【暂不涉及我部内容】';
  // 服务端 mailLabel 末尾固定为“-初稿”或“-终稿”，材料名本身也可能包含连字符。
  const label = directory.value?.materialMailLabel ?? '';
  const title = label.replace(/^(.*)-(初稿|终稿)$/, '（$2材料分析）$1');
  return { total, subject: `${prefix}${title}-${department}` };
});
const notifyDefaults = ref<PptReportRecipients>({ to: [], cc: [], names: {} });
let notificationRequestId = 0;
const saveError = ref('');
const hasDrafts = computed(() => drafts.value.size > 0);
const loading = ref(false);
const error = ref<{ message: string; unavailableNotification?: boolean }>();
const linkNotice = ref('');
const resolvedVersionId = ref<number>();
const resolvedVersionNo = ref<number>();
const resolvedFindingId = ref<number>();
let loadId = 0;
const linkedVersionId = computed(() => Number(linkParams.value.get('version')));
const linkedFindingId = computed(() => Number(linkParams.value.get('finding')));
const requestedVersionId = computed(() => {
  if (Number.isSafeInteger(linkedVersionId.value) && linkedVersionId.value > 0) return linkedVersionId.value;
  return (versions.value.find(item => item.myPending > 0) ?? versions.value.find(item => item.mine > 0) ?? versions.value[0])?.id ?? 0;
});
const versionId = computed(() => resolvedVersionId.value ?? requestedVersionId.value);
const fileName = computed(() => directory.value?.fileName ?? versions.value.find(version => version.id === versionId.value)?.fileName);
const pageTitle = computed(() => {
  if (!fileName.value) return '异常反馈';
  const departments = directory.value?.departments ?? [];
  const name = fileName.value.replace(/\.pptx$/i, '');
  const label = departmentView.value && resolvedVersionNo.value ? `V${resolvedVersionNo.value} · ${name}` : name;
  return departments.length ? `${label}-${departments.join('、')}` : label;
});
const notificationSentAt = computed(() => directory.value?.notificationSentAt);
const notificationTimeLabel = computed(() => notificationSentAt.value?.slice(0, 19).replace('T', ' '));

/** 下载当前反馈详情页对应的 PPT 原件。 */
async function downloadOriginal() {
  const id = versionId.value;
  if (!id || loading.value || downloading.value) return;
  downloading.value = true;
  try {
    await downloadVersion({ id, fileName: fileName.value });
  } catch (failure) {
    ElMessage({ type: 'error', grouping: true,
      message: pptSourceErrorMessage(failure, '无法连接下载服务，请检查网络后重试') });
  } finally {
    downloading.value = false;
  }
}

/** 按当前选中版本、部门及反馈范围导出分析稿。 */
async function exportFeedback() {
  if (exporting.value || directory.value?.departmentViewOnly || !findings.value.length) return;
  exporting.value = true;
  try {
    await downloadFeedbackDirectory(versionId.value, scope.value, recordOwner.value, linkedDepartment.value);
  } catch (failure) {
    ElMessage.error(failure instanceof Error ? failure.message : '导出反馈失败');
  } finally {
    exporting.value = false;
  }
}

/** 合并常用收件人和人员目录的搜索结果。 */
async function searchNotificationPeople(keyword: string) {
  const sources = await Promise.allSettled([searchSkillUsers(keyword), searchPptPeople(keyword)]);
  const people = sources.flatMap(result => result.status === 'fulfilled' ? result.value : []);
  if (sources.every(result => result.status === 'rejected')) throw new Error('人员搜索失败');
  return [...new Map(people.map(person => [person.userId, person])).values()];
}

/** 提交用户确认的收件人和抄送人。 */
async function sendNotification({ to, cc }: { to: string[]; cc: string[] }) {
  if (notifying.value || !to.length) return;
  notifying.value = true;
  notifyError.value = '';
  const currentLoad = loadId;
  try {
    const { originalAttached } = await sendPptFeedbackNotification(versionId.value, recordOwner.value, { to, cc }, notifyDepartment.value);
    notifyOpen.value = false;
    if (originalAttached) ElMessage.success('通知已发送');
    else ElMessage.warning('通知已发送，邮件附有反馈汇总。PPT 原件缺失，未随邮件附送。');
    if (currentLoad === loadId) await reload(new Set());
  } catch (failure) {
    const reason = pptSourceErrorMessage(failure, '');
    notifyError.value = reason ? `通知未发送。原因：${reason}` : '通知发送失败，请重试。';
  } finally {
    notifying.value = false;
  }
}
const feedbackStatuses: Record<string, string> = {
  PENDING_FEEDBACK: '待反馈',
  CONFIRMED: '已反馈',
  ADJUSTED: '已反馈',
  UNASSIGNED: '待分派',
};
const findings = computed(() => {
  if (scope.value === 'myAssigned') return myAssigned.value;
  if (!departmentView.value || linkedDepartment.value) return departmentFindings.value;
  return departmentFindings.value.filter(item =>
    item.departments.some(name => directory.value?.departments.includes(name)));
});
const notifyDepartments = computed(() => {
  if (linkedDepartment.value) {
    return canManage.value || ownDepartments.value.includes(linkedDepartment.value) ? [linkedDepartment.value] : [];
  }
  const own = ownDepartments.value;
  const linked = records.value.find(item => item.id === resolvedFindingId.value);
  const related = [...new Set((linked ? [linked] : findings.value)
    .flatMap(item => item.departments.map(name => name.trim())).filter(Boolean))];
  if (canManage.value && !recordOwner.value && related.length) return related;
  const matched = own.filter(name => related.includes(name));
  return [...new Set(related.length ? matched : own)];
});

// 提示文案和通知入口共用权限条件，避免引导只读用户点击不可见的按钮。
const canNotify = computed(() => findings.value.length > 0 && notifyDepartments.value.length > 0
  && !readOnly.value && !error.value);

/** 初始化手动通知表单并载入部门默认名单。 */
function openNotification() {
  if (notifyLoading.value || !notifyDepartments.value.length) return;
  notifyDepartment.value = notifyDepartments.value.length === 1 ? notifyDepartments.value[0] : '';
  if (notifyDepartments.value.length > 1) notifyDepartmentOpen.value = true;
  else void loadNotificationDefaults();
}

/** 读取当前版本及部门的默认通知收件人。 */
async function loadNotificationDefaults() {
  const id = ++notificationRequestId;
  notifyLoading.value = true;
  notifyError.value = '';
  notifyDefaults.value = { to: [], cc: [], names: {} };
  try {
    if (notifyDepartment.value) {
      const result = await getPptReportRecipients(notifyDepartment.value, versionId.value);
      if (id !== notificationRequestId) return;
      notifyDefaults.value = result;
    }
  } catch {
    if (id !== notificationRequestId) return;
    ElMessage.warning('默认名单读取失败，请手动选择收件人');
  } finally {
    if (id === notificationRequestId) notifyLoading.value = false;
  }
  notifyDepartmentOpen.value = false;
  notifyOpen.value = true;
}

watch([versionId, recordOwner, scope, resolvedFindingId], () => {
  notificationRequestId++;
  notifyLoading.value = false;
  notifyDepartmentOpen.value = false;
  notifyOpen.value = false;
});

const displayedFindings = computed(() => {
  const items = scope.value === 'all' ? findings.value : selected.value ? [selected.value] : [];
  return items.map(item => readOnly.value && item.editable ? { ...item, editable: false } : item);
});
// 仅去重当前可见卡片间重复的部门，切换到单事项时仍能看到该事项的全部授权明细。
const visibleDetails = computed(() => {
  const seen = new Set<string>();
  const groups = directory.value?.details;
  return Object.fromEntries(displayedFindings.value.map(item => [item.id,
    // 隐去部门后按原顺序连续编号，保留 Excel 中重复的说明行。
    (groups?.[item.id] ?? []).flatMap(group => {
      const key = item.pageNo + '/' + group.department;
      if (seen.has(key)) return [];
      seen.add(key);
      return group.lines.map((text, index) => ({ text, index, department: group.department, page: item.pageNo }));
    }),
  ]));
});
/** 草稿和冲突按事项及经办人分栏保存。 */
function setDraft(key: string, draft: FeedbackDraft) {
  if (!readOnly.value) drafts.value.set(key, draft);
}

/** 将保存后返回的事项状态同步到当前页面。 */
function updateFindingStatus(id: number, status: string, completed?: string[]) {
  const current = directory.value;
  if (!current) return;
  const update = (item: PptFinding) => item.id === id && item.status !== status ? { ...item, status } : item;
  const myAssigned = current.myAssigned.map(update);
  const completedHandlers = completed ? { ...current.completedHandlers, [id]: completed } : current.completedHandlers;
  const owner = recordOwner.value ?? current.viewerId;
  directory.value = {
    ...current, assigned: current.assigned.map(update), departmentFindings: current.departmentFindings.map(update),
    completedHandlers, myAssigned, myPending: myAssigned.filter(item => item.status === 'PENDING_FEEDBACK'
      && !completedHandlers[item.id]?.includes(owner)),
  };
}

/** 在用户确认冲突后以最新修订重新提交反馈。 */
function overwriteFeedback() {
  const conflict = historyDialog.value?.conflict;
  if (!conflict || saving.value) return;
  for (const { key, draft, revision } of conflict.rows) {
    drafts.value.set(key, { ...draft, baseRevision: revision });
  }
  historyDialog.value = undefined;
  void submitFeedback(conflict.item, conflict.editorKey);
}

/** 判断当前事项的反馈是否完成。 */
function isFeedbackComplete(item: PptFinding) {
  return ['CONFIRMED', 'ADJUSTED'].includes(item.status);
}

/** 计算反馈列表应展示的事项状态。 */
function findingFeedbackStatus(item: PptFinding) {
  const handlers = handlersFor(item.id);
  if (item.status === 'PENDING_FEEDBACK' && handlers.length > 0) {
    const completed = directory.value?.completedHandlers[item.id] ?? [];
    return `待反馈（${handlers.filter(handler => completed.includes(handler.userId)).length}/${handlers.length}）`;
  }
  return feedbackStatuses[item.status] || '-';
}

/** 根据当前账号和经办关系决定反馈位置可否编辑。 */
function feedbackSlotReadOnly(item: PptFinding, handler: string) {
  return readOnly.value || !handler.trim() || !handlersFor(item.id).some(person => person.userId === handler)
    || (handler !== directory.value?.viewerId
    && !canManage.value && !item.departments.some(department => ownDepartments.value.includes(department)));
}

/** 保存当前反馈位置的内容及其修订值。 */
async function submitFeedback(item: PptFinding, editorKey: string, baseRevision?: string, decision?: string) {
  if (!item || saving.value || loading.value || readOnly.value) return;
  const editors = feedbackEditors(item.id).filter(editor => editor.key === editorKey);
  const editor = editors[0];
  if (!editor || feedbackSlotReadOnly(item, editor.handler)) return;
  const changes = editors.flatMap(({ handler, key, label }) => {
    const draft = drafts.value.get(key);
    return draft ? [{ ...draft, handler, key, label }] : [];
  });
  if (changes.some(change => new TextEncoder().encode(change.explanation).length > 16 * 1024)) {
    saveError.value = '请缩减补充说明，每条反馈最多 16 KB。';
    return;
  }
  const unchangedSlot = baseRevision
    ? { handler: editor.handler, explanation: null, baseRevision, files: [] }
    : undefined;
  if (!changes.length && !unchangedSlot) return;

  saveError.value = '';
  saving.value = true;
  const openedAt = loadId;
  try {
    const submissions = changes.length ? changes : unchangedSlot ? [unchangedSlot] : [];
    const result = await saveFindingFeedback(item.id, submissions.map(row => ({ ...row, decision })), false);
    if (openedAt !== loadId) return;
    for (const { key } of changes) drafts.value.delete(key);
    // 保存后刷新各栏的显示内容和编辑起点。
    for (const { key } of editors) savedEditors.value.set(key, (savedEditors.value.get(key) ?? 0) + 1);
    updateFindingStatus(item.id, result.findingStatus, result.completedHandlers);
    ElMessage.success('反馈已保存');
  } catch (cause) {
    if (openedAt !== loadId) return;
    if (changes.length && cause instanceof PptApiError && cause.status === 409) {
      try {
        const latest = await Promise.all(changes.map(({ handler }) =>
          feedbackHistory(item.id, undefined, handler, false, notificationDepartment.value)));
        if (openedAt !== loadId) return;
        const rows = changes.flatMap((draft, index) => {
          const saved = latest[index];
          return saved.baseRevision === draft.baseRevision ? [] : [{
            key: draft.key, label: draft.label, draft, revision: saved.baseRevision,
            storedExplanation: saved.current?.explanation ?? '',
          }];
        });
        // 修订号最后一段表示该栏内容，前缀变动表示识别或责任归属已变。
        const prefix = (revision: string) => revision.slice(0, revision.lastIndexOf(':'));
        if (rows.some(row => prefix(row.revision) !== prefix(row.draft.baseRevision))) {
          saveError.value = '事项的识别结果或归属已变化，本次填写的内容已保留。';
          return;
        }
        if (rows.length) {
          historyDialog.value = { findingId: item.id, conflict: {
            item, editorKey, rows, action: '保存本次修改',
          } };
          return;
        }
      } catch {
        // 无法读取本栏时沿用保存接口的提示，编辑内容仍保留。
      }
    }
    if (openedAt !== loadId) return;
    const reason = cause instanceof Error ? cause.message : '保存失败，请重试';
    saveError.value = changes.length ? `草稿已保留。${reason}` : reason;
  } finally { saving.value = false; }
}

/** 刷新列表并定位到刚新增的事项。 */
function findingAdded(department: string) {
  addingFinding.value = false;
  scope.value = 'all';
  ElMessage.success(linkedDepartment.value && department !== linkedDepartment.value
    ? `已为${department}新增事项` : '事项已新增');
  void reload(new Set());
}

/** 重新加载事项分派和经办信息。 */
function refreshAssignment() {
  const id = assignmentDialog.value?.finding.id;
  assignmentDialog.value = undefined;
  void reload(id === undefined ? undefined : new Set([id]));
}

/** 将分派编辑结果同步到当前视图。 */
function assignmentSaved() {
  ElMessage.success(assignmentDialog.value?.handlersOnly ? '经办人已更新' : '归属已保存');
  refreshAssignment();
}

/** 确认删除后刷新对应事项列表。 */
async function removeFinding(item: PptFinding) {
  const targetVersion = versionId.value;
  const title = feedbackPageTitle(directory.value?.originalTitles?.[item.pageNo], item.title);
  try {
    await ElMessageBox.confirm(h('div', { class: 'ppt-finding-delete-content' }, [
      h('div', { class: 'ppt-finding-delete-target' }, [
        h('span', `P${item.pageNo}`),
        h('strong', title),
      ]),
      h('p', '删除后，此事项将从当前清单、汇总和导出中移出。操作历史仍会保留。'),
      hasFindingDraft(item.id) ? h('p', { class: 'ppt-finding-delete-draft' }, '此事项的未提交草稿也会清除。') : null,
    ]), '删除事项', {
      type: 'warning', customClass: 'ppt-finding-delete-box', autofocus: false, closeOnClickModal: false,
      confirmButtonType: 'danger', confirmButtonText: '确认删除', cancelButtonText: '取消',
    });
  } catch { return; }
  if (saving.value || versionId.value !== targetVersion) return;
  saving.value = true;
  try {
    await deletePptFinding(targetVersion, item.id);
    for (const { key } of feedbackEditors(item.id)) {
      drafts.value.delete(key);
      savedEditors.value.delete(key);
    }
    await reload();
    ElMessage.success('事项已删除');
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '删除失败，请重试');
  } finally { saving.value = false; }
}

/** 关闭标签页、刷新或退出浏览器时请求原生确认，浏览器自行决定提示文案。 */
function warnUnsavedFeedback(event: BeforeUnloadEvent) {
  if (!hasDrafts.value) return;
  event.preventDefault();
  event.returnValue = true;
}

// 只在存在草稿时注册，最后一栏保存成功或离开组件后即移除。
watch(hasDrafts, (dirty, _, onCleanup) => {
  if (!dirty) return;
  window.addEventListener('beforeunload', warnUnsavedFeedback);
  onCleanup(() => window.removeEventListener('beforeunload', warnUnsavedFeedback));
}, { flush: 'sync' });

/** 离开页面前确认尚未提交的反馈草稿。 */
async function allowNavigation() {
  if (saving.value) return false;
  if (!hasDrafts.value) return true;
  try {
    await ElMessageBox.confirm('编辑或复用的反馈需要点击「保存」后才会生效。现在离开将丢失未保存的内容。', '反馈尚未保存', {
      type: 'warning', confirmButtonText: '放弃修改并离开', cancelButtonText: '返回保存',
      closeOnClickModal: false, autofocus: false,
    });
    return true;
  } catch { return false; }
}

onBeforeRouteLeave(allowNavigation);
onBeforeRouteUpdate(allowNavigation);

/** 选中目录项，连续展示时将该事项的标题滚入视野。 */
function select(item: PptFinding) {
  selected.value = item;
  if (scope.value === 'all') void scrollToFinding(item.id);
}
/** 展开并定位到目标事项。 */
async function scrollToFinding(id: number) {
  await nextTick();
  if (scope.value === 'all' && selected.value?.id === id) {
    content.value?.querySelector(`[data-finding-id="${id}"]`)?.scrollIntoView({ block: 'start' });
  }
}

const previewObservers = new WeakMap<HTMLElement, IntersectionObserver>();
// 原页和反馈编辑区随事项滚动加载，首屏只请求进入可视范围的事项。
const vPreviewVisible: Directive<HTMLElement, number> = {
  mounted(element, { value }) {
    const activate = () => {
      visibleFeedback.value.add(value);
    };
    if (!('IntersectionObserver' in window)) {
      activate();
      return;
    }
    const observer = new IntersectionObserver(([entry]) => {
      if (!entry?.isIntersecting || !previewObservers.has(element)) return;
      observer.disconnect();
      previewObservers.delete(element);
      activate();
    }, { rootMargin: '200px 0px' });
    previewObservers.set(element, observer);
    observer.observe(element);
  },
  unmounted(element) {
    previewObservers.get(element)?.disconnect();
    previewObservers.delete(element);
  },
};

/** 指定历史版本和反馈记录直接打开，普通通知允许跟随到后续版本。 */
async function resolveDirectoryVersion(id: number, targetVersion: number) {
  if (recordOwner.value || historical.value || exactVersion.value) {
    resolvedFindingId.value = linkedFindingId.value || undefined;
    return targetVersion;
  }

  const findingId = linkedFindingId.value;
  const fromFinding = targetVersion === linkedVersionId.value && findingId > 0;
  const fromDepartment = departmentView.value && !findingId;
  if (!fromFinding && !fromDepartment) return targetVersion;

  const link = fromFinding
    ? await resolveFeedbackLink(targetVersion, findingId)
    : await resolveFeedbackLink(targetVersion, 0, linkedDepartment.value);
  if (id !== loadId) return undefined;

  resolvedVersionId.value = link.versionId;
  resolvedVersionNo.value = link.versionNo;
  if (fromFinding) {
    resolvedFindingId.value = link.findingId ?? undefined;
    if (link.findingId === null) {
      linkNotice.value = link.titlePresent
        ? `这条通知无法定位到 v${link.versionNo} 中的反馈事项。`
        : `此页面已从 v${link.versionNo} 移除，当前版本无需填写此项。`;
    }
  }
  return link.versionId;
}

/** 加载通知指定版本的反馈目录，并按本人经办情况选择视图。 */
async function reload(refreshIds?: ReadonlySet<number>) {
  const id = ++loadId;
  const previous = refreshIds ? directory.value : undefined;
  const previousVersion = versionId.value;
  if (!requestedVersionId.value) {
    loading.value = false;
    return;
  }
  loading.value = !previous;
  error.value = undefined;
  linkNotice.value = '';
  try {
    const targetVersion = await resolveDirectoryVersion(id, requestedVersionId.value);
    if (targetVersion === undefined || id !== loadId) return;
    const reuse = previous && targetVersion === previousVersion ? previous : undefined;
    const result = await feedbackDirectory(targetVersion, recordOwner.value, linkedDepartment.value, false);
    if (id === loadId) {
      if (reuse) {
        // 局部刷新保留未变化的事项引用和已读取的原始标题。
        result.originalTitles = reuse.originalTitles;
        const previousItems = new Map(reuse.departmentFindings.map(item => [item.id, item]));
        const retainUnchanged = (item: PptFinding) => {
          const prior = previousItems.get(item.id);
          return prior && !refreshIds?.has(item.id) && JSON.stringify(prior) === JSON.stringify(item) ? prior : item;
        };
        result.departmentFindings = result.departmentFindings.map(retainUnchanged);
        result.myAssigned = result.myAssigned.map(retainUnchanged);
      }
      const linkedFinding = resolvedFindingId.value;
      const linkedDepartmentItem = !directory.value && linkedFinding !== undefined
        && result.departmentFindings.some(item => item.id === linkedFinding)
        && !result.myAssigned.some(item => item.id === linkedFinding);
      if (!result.myAssigned.length || linkedDepartmentItem) {
        scope.value = 'all';
      }
      directory.value = result;
      // 加人也可能补回原经办人的空栏，目录返回后再刷新目标事项，保留其他事项和本地草稿。
      refreshIds?.forEach(findingId => {
        for (const { key } of feedbackEditors(findingId, true)) {
          savedEditors.value.set(key, (savedEditors.value.get(key) ?? 0) + 1);
        }
      });
      // 原始标题需要读取 PPT，目录先展示，标题随后补齐。
      if (!result.originalTitles || !Object.keys(result.originalTitles).length) {
        void feedbackOriginalTitles(targetVersion, notificationDepartment.value).then(titles => {
          if (id === loadId && directory.value) directory.value.originalTitles = titles;
        }).catch(() => {});
      }
    }
  } catch (failure) {
    if (id === loadId) {
      if (linkedVersionId.value > 0 && linkedVersionId.value === requestedVersionId.value
          && failure instanceof PptApiError && failure.status === 404) {
        error.value = { message: '通知对应的材料或事项已不可用，原材料批次可能已删除。', unavailableNotification: true };
      } else if (previous) {
        ElMessage.warning('反馈状态刷新失败，请重新打开详情查看最新状态');
      } else {
        error.value = { message: '异常列表加载失败，请重试' };
      }
    }
  } finally {
    if (id === loadId) loading.value = false;
  }
}
// 切换版本或反馈记录时清空旧目录与草稿，使用请求序号屏蔽过期响应。
watch([requestedVersionId, linkedFindingId, linkedDepartment, historical, exactVersion, recordOwner, recordMode], () => {
  // 部门目录默认展示全部事项，包含尚未分派给本人的人工新增项。
  scope.value = linkedDepartment.value && !linkedFindingId.value ? 'all' : 'myAssigned';
  directory.value = undefined;
  visibleFeedback.value.clear();
  drafts.value.clear();
  savedEditors.value.clear();
  historyDialog.value = undefined;
  addingFinding.value = false;
  assignmentDialog.value = undefined;
  resolvedVersionId.value = undefined;
  resolvedVersionNo.value = undefined;
  resolvedFindingId.value = undefined;
  saveError.value = '';
  void reload();
}, { immediate: true });
watch([findings, resolvedFindingId, scope], ([items, findingId, currentScope], [, previousId, previousScope]) => {
  const linked = items.find(item => item.id === findingId);
  const next = (findingId !== previousId || !selected.value ? linked : undefined)
    ?? items.find(item => item.id === selected.value?.id)
    ?? items.find(item => item.editable && item.status === 'PENDING_FEEDBACK') ?? items[0];
  const followLink = next === linked && (findingId !== previousId || !selected.value || currentScope !== previousScope);
  selected.value = next;
  if (next && followLink) void scrollToFinding(next.id);
});
/** 打开当前材料版本的通知历史。 */
function openNotificationHistory() {
  return router.push({ path: '/ppt-anomaly/overview', force: true, state: { pptFeedbackContext: {
    version: String(linkedVersionId.value), history: '1', scope: 'mine',
    ...(linkedFindingId.value ? { finding: String(linkedFindingId.value) } : {}),
    ...(linkedDepartment.value ? { department: linkedDepartment.value } : {}),
  } } });
}
const detailEdit = ref<{ page: number; department: string; index: number; original: string; text: string }>();
const detailSaving = ref(false);
watch(versionId, () => { detailEdit.value = undefined; });

/** 保存后同步同页其他事项共享的明细，不重载正在编辑的反馈表单。 */
async function saveDetail() {
  const edit = detailEdit.value;
  const current = directory.value;
  const version = versionId.value;
  if (!edit || !current?.canEditDetails || readOnly.value || detailSaving.value) return;
  detailSaving.value = true;
  try {
    const saved = await editPptDetail(version, edit);
    detailChannel?.postMessage(version);
    if (version !== versionId.value) return;
    ++detailRequest;
    for (const item of departmentFindings.value) {
      if (item.pageNo !== edit.page) continue;
      const group = directory.value?.details[item.id]?.find(g => g.department === edit.department);
      if (group?.lines[edit.index] === edit.original) group.lines[edit.index] = saved.text;
    }
    detailEdit.value = undefined;
    ElMessage.success('明细已保存');
  } catch (cause) {
    ElMessage.error(cause instanceof PptApiError ? cause.message : '明细保存失败，请稍后重试');
  } finally {
    detailSaving.value = false;
  }
}

// 其他标签页导入或编辑后只更新明细，避免覆盖正在填写的反馈草稿。
const detailChannel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('ppt-details') : undefined;
let detailRequest = 0;
detailChannel?.addEventListener('message', async event => {
  const current = directory.value;
  if (!current || event.data !== versionId.value) return;
  const request = ++detailRequest;
  try {
    const result = await feedbackDirectory(versionId.value, recordOwner.value, linkedDepartment.value, false);
    if (request === detailRequest && current === directory.value) {
      current.details = result.details;
      current.canEditDetails = result.canEditDetails;
    }
  } catch {
    ElMessage.warning('明细刷新失败，请稍后重新打开详情。');
  }
});
onBeforeUnmount(() => detailChannel?.close());
onMounted(async () => {
  void pptAnomalyPermissions().then(permissions => {
    canManage.value = permissions.canManageMaterials;
    ownDepartments.value = permissions.departments;
  }).catch(() => {});
  if (requestedVersionId.value) return;
  loading.value = true;
  try {
    const context = await overviewContext();
    versions.value = context.versions;
  } catch {
    if (!requestedVersionId.value) error.value = { message: '无法加载材料版本和部门信息' };
  } finally {
    if (!requestedVersionId.value) loading.value = false;
  }
});
</script>
<template>
  <div class="ppt-page" v-loading="loading">
    <header class="page-header">
      <div>
        <h2>{{ pageTitle }}</h2>
        <div v-if="directory?.archived && !error" class="archive-note">
          <strong><el-icon aria-hidden="true"><InfoFilled /></el-icon>材料已归档</strong>
          <span>系统已停止自动逾期催办和反馈完成通知。<template v-if="canNotify">可点击「通知」手动发送。</template></span>
        </div>
      </div>
      <div class="page-actions">
        <span v-if="notificationSentAt && !error" class="notification-time">
          <el-icon aria-hidden="true"><Clock /></el-icon>
          <span>分析结果通知时间</span>
          <time :datetime="notificationSentAt">{{ notificationTimeLabel }}</time>
        </span>
        <el-button v-if="canAddFinding && !error" type="primary"
          :disabled="loading || saving" @click="addingFinding = true">新增事项</el-button>
        <el-button v-if="canNotify" :disabled="loading || notifying"
          :loading="notifyLoading" @click="openNotification">通知</el-button>
        <el-button v-if="findings.length && !error && !directory?.departmentViewOnly" :disabled="loading" :loading="exporting"
          @click="exportFeedback">导出</el-button>
        <el-button v-if="directory?.canDownloadOriginal && !error" :loading="downloading" :disabled="loading" @click="downloadOriginal">下载原件</el-button>
      </div>
    </header>
    <el-alert v-if="saveError" :title="saveError" type="error" :closable="false" />
    <el-result v-if="error?.unavailableNotification" icon="warning" title="通知链接已失效" :sub-title="error.message">
      <template #extra>
        <el-button type="primary" @click="router.push('/ppt-anomaly/feedback-records')">返回反馈记录</el-button>
      </template>
    </el-result>
    <el-alert v-else-if="error" :title="error.message" type="error" :closable="false" />
    <el-alert v-if="linkNotice && !error" :title="linkNotice" type="info" :closable="false" show-icon />
    <el-alert v-if="departmentView && !historical && !loading && !error && !findings.length"
      title="本版本暂无该部门的反馈事项" type="info" :closable="false" />
    <el-button v-if="departmentView && !historical && !loading && !error && linkedVersionId !== versionId"
      link type="primary" @click="openNotificationHistory">查看原版本历史反馈</el-button>
    <main v-if="!error && (!departmentView || findings.length)">
      <PptSidebarIndex :pages="findings" :original-titles="directory?.originalTitles" :selected-id="selected?.id" @select="select">
        <template #filters>
          <el-radio-group v-model="scope" size="small" aria-label="异常筛选">
            <el-radio-button v-if="myAssigned.length" value="myAssigned">我的事项（待反馈 {{ directory?.myPending.length ?? 0 }} 项）</el-radio-button>
            <el-radio-button value="all">全部</el-radio-button>
          </el-radio-group>
        </template>
      </PptSidebarIndex>
      <section v-if="displayedFindings.length" ref="content" class="content">
        <article v-for="item in displayedFindings" :key="item.id" :data-finding-id="item.id" class="feedback-column">
          <header class="finding-header">
            <h3 class="finding-title">{{ feedbackPageTitle(directory?.originalTitles?.[item.pageNo], item.title) }}</h3>
            <div class="finding-actions">
              <span class="feedback-status">{{ findingFeedbackStatus(item) }}</span>
              <el-button v-if="item.canAdjustHandlers && !readOnly" size="small" link type="primary" :disabled="saving || hasFindingDraft(item.id)"
                @click="assignmentDialog = { finding: item, handlersOnly: true }">{{ handlersFor(item.id).length ? '调整经办人' : '分派经办人' }}</el-button>
              <el-button v-if="canManage && !readOnly" size="small" link type="primary" :disabled="saving || hasFindingDraft(item.id)"
                @click="assignmentDialog = { finding: item }">调整归属</el-button>
              <el-button v-if="canManage && !readOnly" size="small" link type="danger" :disabled="saving || loading"
                @click="removeFinding(item)">删除事项</el-button>
            </div>
            <dl class="finding-meta">
              <dt>识别关键字</dt>
              <dd>
                <span v-if="item.anomalyKeyword?.trim()" class="keyword-tag">{{ item.anomalyKeyword }}</span>
                <span v-else class="meta-empty">无关键字记录</span>
              </dd>
              <dt>经办人</dt>
              <dd>
                <span v-for="handler in handlersFor(item.id)" :key="handler.userId" class="handler-tag">
                  <strong>{{ handler.name || handler.userId }}</strong>
                  <span v-if="handler.name && handler.name !== handler.userId" class="handler-id">{{ handler.userId }}</span>
                </span>
                <span v-if="!handlersFor(item.id).length" class="meta-empty">未分派</span>
              </dd>
            </dl>
          </header>
          <div :key="`${versionId}:${item.pageNo}`" v-preview-visible="item.id">
            <PptSlideViewer :page-no="item.pageNo"
              :request-url="visibleFeedback.has(item.id) || selected?.id === item.id ? slidePreviewUrl(versionId, item.pageNo, notificationDepartment) : undefined" />
          </div>
          <section v-if="visibleDetails[item.id]?.length" class="slide-details">
            <h4>明细 <small>仅供分析时查看，不随 Word 导出</small></h4>
            <ol>
              <li v-for="(line, index) in visibleDetails[item.id]" :key="index">
                <span v-if="visibleDetails[item.id].length > 1" class="detail-number" aria-hidden="true">{{ index + 1 }}</span>
                <p>{{ line.text }}</p>
                <el-button v-if="directory?.canEditDetails && !readOnly" link type="primary" :icon="EditPen"
                  @click="detailEdit = { ...line, original: line.text }">编辑</el-button>
              </li>
            </ol>
          </section>
          <section v-if="visibleFeedback.has(item.id) || selected?.id === item.id" class="feedback-editors"
            :class="{ 'is-unassigned': !handlersFor(item.id).length }"
            :aria-labelledby="`feedback-title-${item.id}`">
            <header class="feedback-header">
              <h4 v-if="handlersFor(item.id).length" :id="`feedback-title-${item.id}`" class="feedback-title">补充说明：</h4>
              <p v-else :id="`feedback-title-${item.id}`" class="assignment-notice">
                <el-icon aria-hidden="true"><InfoFilled /></el-icon>
                {{ assignmentHint(item) }}
              </p>
              <div class="feedback-header-actions">
                <el-button size="small" @click="historyDialog = { findingId: item.id }">修改记录</el-button>
              </div>
            </header>
            <PptFeedbackForm v-for="editor in feedbackEditors(item.id, true)"
              :key="editor.key + ':' + (savedEditors.get(editor.key) ?? 0)"
              :finding="item" :handler="editor.handler" :label="editor.label" :show-account="editor.showAccount"
              :original-title="directory?.originalTitles?.[item.pageNo]"
              :draft="editor.historical ? undefined : drafts.get(editor.key)" :saving="saving"
              :read-only="editor.historical || feedbackSlotReadOnly(item, editor.handler)"
              :requires-draft-to-save="editor.handler ? editor.handler !== directory?.viewerId : isFeedbackComplete(item)"
              :department="notificationDepartment" :shared="editor.shared"
              @draft="setDraft(editor.key, $event)" @save="(revision, decision) => submitFeedback(item, editor.key, revision, decision)" />
          </section>
          <div class="board-contact">
            <template v-if="boardContacts[item.id]?.userId">
              <p>如对材料内容有疑问，请联系以下板块联系人。</p>
              <PptBoardContactList :user-ids="boardContacts[item.id]!.userId" :names="boardContacts[item.id]?.name" />
            </template>
            <p v-else>当前板块暂无联系人配置。</p>
          </div>
        </article>
      </section>
      <section v-else-if="!loading" class="content">
        <el-empty description="暂无反馈事项" />
      </section>
    </main>
    <PptFeedbackHistoryDialog v-if="historyDialog" :department="notificationDepartment" :finding-id="historyDialog.findingId"
      :conflict="historyDialog.conflict" @close="historyDialog = undefined" @overwrite="overwriteFeedback" />
    <PptAssignmentDialog v-if="addingFinding && canAddFinding" :version-id="versionId" :handlers="[]" new-finding
      :original-titles="directory?.originalTitles"
      :new-finding-department="newFindingDepartment" :available-departments="canManage ? undefined : ownDepartments"
      title="新增事项" @close="addingFinding = false" @saved="findingAdded" />
    <PptAssignmentDialog v-if="assignmentDialog" :version-id="versionId" :finding="assignmentDialog.finding"
      :original-titles="directory?.originalTitles"
      :handlers="handlersFor(assignmentDialog.finding.id)"
      :title-handler-material-type="directory?.titleHandlerMaterialType"
      :fixed-department="assignmentDialog.handlersOnly ? assignmentDialog.finding.departments[0] : undefined"
      @close="assignmentDialog = undefined" @saved="assignmentSaved" @reload="refreshAssignment" />
    <el-dialog :model-value="!!detailEdit" title="编辑明细" class="ppt-dialog ppt-batch-dialog"
      width="min(720px, 95vw)" align-center append-to-body
      :close-on-click-modal="false" :show-close="!detailSaving" :close-on-press-escape="!detailSaving"
      @close="detailEdit = undefined">
      <div v-if="detailEdit" class="detail-editor">
        <div class="detail-context">
          <el-tag type="primary" effect="light">第 {{ detailEdit.page }} 页</el-tag>
          <strong>{{ detailEdit.department }}</strong>
        </div>
        <label for="ppt-detail-text">明细内容</label>
        <el-input id="ppt-detail-text" v-model="detailEdit.text" type="textarea" :rows="9"
          placeholder="请输入明细内容" :disabled="detailSaving" maxlength="10000" show-word-limit />
        <div class="detail-hint">
          <el-icon aria-hidden="true"><InfoFilled /></el-icon>
          保存后仅更新页面明细，Excel 原件保持不变。
        </div>
      </div>
      <template #footer>
        <el-button :disabled="detailSaving" @click="detailEdit = undefined">取消</el-button>
        <el-button type="primary" :loading="detailSaving" :disabled="!detailEdit?.text.trim() || readOnly || !directory?.canEditDetails"
          @click="saveDetail">保存</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="notifyDepartmentOpen" title="选择通知部门" width="min(420px, 94vw)" append-to-body
      :show-close="!notifyLoading" :close-on-click-modal="false" :close-on-press-escape="!notifyLoading">
      <el-select v-model="notifyDepartment" filterable placeholder="请选择部门" aria-label="通知部门"
        :disabled="notifyLoading" style="width: 100%">
        <el-option v-for="name in notifyDepartments" :key="name" :label="name" :value="name" />
      </el-select>
      <template #footer>
        <el-button :disabled="notifyLoading" @click="notifyDepartmentOpen = false">取消</el-button>
        <el-button type="primary" :disabled="!notifyDepartment" :loading="notifyLoading"
          @click="loadNotificationDefaults">继续</el-button>
      </template>
    </el-dialog>
    <MailRecipientDialog v-model:open="notifyOpen" mode="send" v-bind="notifyDefaults"
      :description="notifyDepartment
        ? `默认显示${notifyDepartment}已保存的名单。本次调整仅用于此次发送，通知附带当前材料的反馈页链接。`
        : '本次选择仅用于此次发送，通知附带当前材料的反馈页链接。'"
      :search-users="searchNotificationPeople" :submitting="notifying" :error="notifyError"
      @confirm="sendNotification">
      <section v-if="notifyDepartment && directory" class="report-mail-preview" aria-label="通知预览">
        <header class="report-mail-preview__header">
          <el-icon aria-hidden="true"><Message /></el-icon>
          <h3>通知预览</h3>
        </header>
        <div class="report-mail-preview__subject">
          <span>标题</span>
          <strong>{{ reportPreview.subject }}</strong>
        </div>
        <div class="report-mail-preview__body">
          <p>各位好：</p>
          <p class="report-mail-preview__paragraph">《{{ directory.materialMailLabel }}》材料分析如下，本期材料涉及到部门关注事项共{{ reportPreview.total }}项，请点击链接参阅。</p>
        </div>
      </section>
    </MailRecipientDialog>
  </div>
</template>
<style scoped>
:global(.ppt-finding-delete-box.el-message-box) {
  --el-messagebox-width: min(480px, calc(100vw - 24px));
  --el-messagebox-border-radius: 14px;
  --el-messagebox-padding-primary: clamp(16px, 4vw, 24px);
}
:global(.ppt-finding-delete-box .el-message-box__title) { color: #172b49; font-size: 20px; font-weight: 700; }
:global(.ppt-finding-delete-box .el-message-box__container) { align-items: flex-start; }
:global(.ppt-finding-delete-box .el-message-box__status) { margin-top: 6px; }
:global(.ppt-finding-delete-box .el-message-box__message) { min-width: 0; }
:global(.ppt-finding-delete-box .el-message-box__btns) { margin-top: 14px; }
:global(.ppt-finding-delete-target) {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 9px 11px;
  border: 1px solid #f4d7db;
  border-radius: 8px;
  background: #fff4f4;
  color: #7c2932;
}
:global(.ppt-finding-delete-target span) { flex: none; font-weight: 600; }
:global(.ppt-finding-delete-target strong) { min-width: 0; overflow-wrap: anywhere; }
:global(.ppt-finding-delete-content p) { margin: 10px 0 0; color: #52627a; line-height: 1.6; }
:global(.ppt-finding-delete-content .ppt-finding-delete-draft) { color: #8b303a; }
:global(.ppt-feedback-confirm.el-message-box) {
  --el-messagebox-width: 400px;
  --el-messagebox-padding-primary: 20px;
  --el-border-radius-base: 12px;
  --el-color-primary: #254ebc;
}

.report-mail-preview {
  margin-block: 16px 2px;
  border: 1px solid #dfe6f0;
  border-radius: 12px;
  background: #fff;
  overflow: hidden;
  color: #24344d;
}
.report-mail-preview__header {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 11px 16px;
  background: #eef4fd;
  color: #244a82;
}
.report-mail-preview__header h3 { margin: 0; font-size: 14px; font-weight: 650; }
.report-mail-preview__subject {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-inline: 16px;
  padding-block: 12px;
  border-bottom: 1px solid #e8edf5;
}
.report-mail-preview__subject > span { flex: none; color: #53657d; font-size: 12px; }
.report-mail-preview__subject strong { min-width: 0; color: #172c4a; overflow-wrap: anywhere; }
.report-mail-preview__body { display: grid; gap: 5px; padding: 12px 16px; overflow-wrap: anywhere; }
.report-mail-preview__body p { margin: 0; color: #263951; line-height: 1.65; }
.report-mail-preview__paragraph { text-indent: 2em; }
.ppt-page {
  box-sizing: border-box;
  max-width: 1440px;
  margin-inline: auto;
  height: 100%;
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: clamp(12px, 2vw, 24px);
  background: #f3f6fb;
}
.page-header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
.page-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; margin-inline-start: auto; }
.page-actions .el-button { margin: 0; }
.notification-time {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  min-block-size: 32px;
  padding: 4px 10px;
  border: 1px solid #dbe5f1;
  border-radius: 7px;
  background: #f8fbff;
  color: #52627a;
  font-size: 12px;
}
.notification-time .el-icon { color: #466587; font-size: 14px; }
.notification-time time { color: #233d60; font-weight: 600; font-variant-numeric: tabular-nums; white-space: nowrap; }
.archive-note {
  display: flex; align-items: center; gap: 14px; width: fit-content;
  margin: 12px 0 4px; padding: 9px 15px; border-radius: 8px;
  background: #fff7e8; color: #625443; font-size: 13px; line-height: 22px;
}
.archive-note strong {
  display: inline-flex; align-items: center; gap: 7px; flex: none;
  color: #914c08; font-weight: 600;
}
.archive-note .el-icon { color: #ba680c; font-size: 16px; }
.archive-note span { padding-left: 14px; border-left: 1px solid #ecd6b2; }
@media (max-width: 640px) {
  .archive-note { flex-direction: column; align-items: flex-start; gap: 4px; }
  .archive-note span { padding-left: 23px; border-left: 0; }
}
.page-header h2 { margin: 0; font-size: 24px; color: #142441; }
.page-header > div:first-child { min-width: 0; overflow-wrap: anywhere; }
.ppt-page p { margin: 0; color: #52627a; font-size: 13px; }
.ppt-page main {
  min-height: 0;
  flex: 1;
  display: flex;
  overflow: hidden;
  border: 1px solid #dfe6f0;
  border-radius: 14px;
  background: #fff;
  box-shadow: 0 4px 16px #22375c0a;
}
.content { min-width: 0; flex: 1; overflow: auto; padding: clamp(12px, 1.8vw, 22px); }
.feedback-column { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; }
.feedback-column + .feedback-column { margin-top: 24px; padding-top: 20px; border-top: 1px solid #dfe6f0; }
.detail-editor { color: #263954; line-height: 1.6; }
.detail-context {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 18px;
  padding: 12px 14px;
  border-radius: 8px;
  background: #f4f7fc;
  overflow-wrap: anywhere;
  font-size: 16px;
}
.detail-context .el-tag { flex-shrink: 0; }
.detail-editor label { display: block; margin-bottom: 8px; font-weight: 600; }
.detail-editor :deep(.el-textarea__inner) {
  padding: 12px 14px 30px;
  border-radius: 8px;
  font-size: 15px;
  line-height: 1.7;
}
.detail-hint { display: flex; gap: 6px; margin-top: 10px; color: #5b6e88; font-size: 13px; }
.detail-hint .el-icon { margin-top: 3px; color: var(--el-color-primary); }
.slide-details {
  padding: 12px clamp(12px, 1.5vw, 18px);
  border: 1px solid #dce6f6;
  border-radius: 8px;
  background: #f7faff;
  color: #263954;
}
.slide-details h4 { display: flex; align-items: center; gap: 8px; margin: 0 0 8px; font-size: 15px; line-height: 22px; }
.slide-details h4 small { color: var(--el-text-color-secondary); font-size: 13px; font-weight: normal; }
.slide-details li p { flex: 1; min-width: 0; }
.slide-details h4::before { content: ''; width: 3px; height: 14px; border-radius: 2px; background: #2856cb; }
.slide-details ol { margin: 0; padding: 0; list-style: none; }
.slide-details li { display: flex; align-items: flex-start; gap: 10px; }
.slide-details li + li { margin-top: 6px; }
.detail-number {
  flex: none;
  min-width: 20px;
  box-sizing: border-box;
  margin-top: 2px;
  padding: 0 4px;
  border-radius: 5px;
  background: #e3edff;
  color: #244fb9;
  text-align: center;
  font: 600 12px/20px system-ui, sans-serif;
}
.slide-details p { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 14px; line-height: 24px; }
.feedback-editors {
  display: grid;
  /* 共用姓名列，使多行输入框对齐，同时按实际文字宽度收紧。 */
  grid-template-columns: fit-content(12rem) minmax(0, 1fr);
  gap: 16px 8px;
  padding: clamp(12px, 1.5vw, 18px);
  background: #fff;
  border: 1px solid #e3e9f2;
  border-radius: 9px;
}
.feedback-header { grid-column: 1 / -1; display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.feedback-header-actions { display: flex; flex-shrink: 0; gap: 8px; }
.feedback-editors.is-unassigned { padding: 10px 14px; background: #f3f7ff; border-color: #dae6fa; }
.assignment-notice { display: flex; align-items: center; gap: 8px; margin: 0; color: #38547e; font-size: 14px; line-height: 1.6; }
.assignment-notice .el-icon { flex-shrink: 0; color: #3668cb; font-size: 16px; }
.feedback-title { margin: 0; color: #0000ff; font-size: 17px; font-weight: 600; }
.board-contact { display: grid; gap: 8px; padding: 0 4px; overflow-wrap: anywhere; }
.finding-header { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 16px; }
.finding-title { flex: 1 1 10rem; min-width: 0; margin: 0; font-size: 20px; color: #142441; overflow-wrap: anywhere; }
.finding-meta { display: grid; flex: 1 0 100%; min-width: 0; grid-template-columns: auto minmax(0, 1fr); align-items: start; gap: 8px 12px; margin: 0; font-size: 13px; }
.finding-meta dt { padding-top: 4px; color: #52627a; }
.finding-meta dd { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin: 0; overflow-wrap: anywhere; }
.keyword-tag { max-width: 100%; padding: 3px 8px; border-radius: 6px; background: #e8f0ff; color: #2252a3; }
.handler-tag { display: flex; flex-wrap: wrap; align-items: baseline; gap: 2px 8px; max-width: 100%; padding: 3px 8px; border: 1px solid #dce6f5; border-radius: 6px; background: #f6f8fc; }
.handler-tag strong { color: #253b60; font-weight: 600; }
.handler-id { color: #52627a; font-size: 12px; }
.meta-empty { padding-block: 4px; color: #66758b; }
.finding-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 6px 12px; margin-inline-start: auto; }
.finding-actions .el-button { min-height: 24px; margin: 0; }
.feedback-status { display: inline-flex; align-items: center; min-height: 24px; padding-inline: 9px; border-radius: 12px; background: #e8f0ff; color: #225bb7; font-size: 13px; white-space: nowrap; }
@media (max-width: 900px), (max-height: 480px) {
  .ppt-page { height: auto; min-height: 100%; }
  .ppt-page main { flex: 0 0 auto; flex-direction: column; }
  .ppt-page main :deep(.ppt-sidebar) { flex: 0 0 auto; max-height: 180px; border-right: 0; border-bottom: 1px solid #e3eaf4; }
  .content { overflow: visible; }
}
</style>
