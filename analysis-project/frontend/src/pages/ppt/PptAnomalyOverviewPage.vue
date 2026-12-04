<script setup lang="ts">
/** 例会反馈详情页，根据本人经办关系选择默认目录并维护反馈草稿。 */

import { computed, h, nextTick, onMounted, ref, watch } from 'vue';
import type { Directive } from 'vue';
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRouter } from 'vue-router';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Message } from '@element-plus/icons-vue';
import { completePptFeedback, deletePptFinding, feedbackHistory, downloadFeedbackDirectory, downloadVersion, feedbackDirectory, feedbackOriginalTitles, overviewContext, resolveFeedbackLink,
  searchPptPeople, sendPptFeedbackNotification, slidePreviewUrl, saveFeedback, pptAnomalyPermissions, PptApiError, pptSourceErrorMessage,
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
function handlersFor(id: number) {
  return directory.value?.handlers?.[id] ?? [];
}
const boardContacts = computed(() => directory.value?.contacts ?? {});
const content = ref<HTMLElement>();
const visibleFeedback = ref(new Set<number>());
// 草稿按事项主键隔离，批量提交时只处理当前用户具有编辑权限的条目。
const drafts = ref(new Map<string, FeedbackDraft>());
const conflicts = ref(new Set<string>());
const savedEditors = ref(new Map<string, number>());
const historyDialog = ref<{ findingId: number; editor?: { key: string; handler: string; shared: boolean } }>();
const addingFinding = ref(false);

/** 按保存顺序渲染反馈栏，多位经办人用姓名和账号区分填写位置。 */
function feedbackEditors(id: number) {
  const handlers = handlersFor(id);
  const handlerIds = handlers.length ? handlers.map(handler => handler.userId) : [''];
  const slots = directory.value?.feedbackEditors?.[id] ?? handlerIds
    .map(handler => ({ handler, historical: false, shared: false }));
  return slots.filter(slot => !slot.historical).map(slot => {
    const name = handlers.find(handler => handler.userId === slot.handler)?.name;
    return {
      ...slot,
      // 共享历史栏和未分派填写栏都可能传空账号，必须用不同键区分。
      key: JSON.stringify([id, slot.shared ? null : slot.handler]),
      label: handlers.length === 1 ? '' : name || slot.handler || '待分派反馈',
      showAccount: handlers.length > 1 && !!name && name !== slot.handler,
    };
  });
}

function hasFindingDraft(id: number) {
  return feedbackEditors(id).some(editor => drafts.value.has(editor.key));
}
const canManage = ref(false);
const ownDepartments = ref<string[]>([]);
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
const notifyDefaults = ref<PptReportRecipients>({ to: [], cc: [], names: {} });
let notificationRequestId = 0;
const saveError = ref('');
const hasDrafts = computed(() => drafts.value.size > 0);
const feedbackChanges = computed(() => records.value.filter(item => item.editable).flatMap(item =>
  feedbackEditors(item.id).flatMap(({ handler, key }) => {
    const draft = drafts.value.get(key);
    return draft && !conflicts.value.has(key) ? [{ item, handler, key, ...draft }] : [];
  }),
));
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
  const label = departmentView.value && resolvedVersionNo.value ? `V${resolvedVersionNo.value} · ${fileName.value}` : fileName.value;
  return departments.length ? `${label}-${departments.join('、')}` : label;
});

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

async function searchNotificationPeople(keyword: string) {
  const sources = await Promise.allSettled([searchSkillUsers(keyword), searchPptPeople(keyword)]);
  const people = sources.flatMap(result => result.status === 'fulfilled' ? result.value : []);
  if (sources.every(result => result.status === 'rejected')) throw new Error('人员搜索失败');
  return [...new Map(people.map(person => [person.userId, person])).values()];
}

async function sendNotification({ to, cc }: { to: string[]; cc: string[] }) {
  if (notifying.value || !to.length) return;
  notifying.value = true;
  notifyError.value = '';
  try {
    await sendPptFeedbackNotification(versionId.value, recordOwner.value, { to, cc }, notifyDepartment.value);
    notifyOpen.value = false;
    ElMessage.success('通知已发送');
  } catch (failure) {
    notifyError.value = failure instanceof Error ? failure.message : '通知发送失败，请重试';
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

function openNotification() {
  if (notifyLoading.value || !notifyDepartments.value.length) return;
  notifyDepartment.value = notifyDepartments.value.length === 1 ? notifyDepartments.value[0] : '';
  if (notifyDepartments.value.length > 1) notifyDepartmentOpen.value = true;
  else void loadNotificationDefaults();
}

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
/** 草稿和冲突按事项及经办人分栏保存。 */
function setDraft(key: string, draft: FeedbackDraft) {
  if (!readOnly.value) drafts.value.set(key, draft);
}

function pageList(items: PptFinding[]) {
  return [...new Set(items.map(item => `P${item.pageNo} ${item.title}`))].join('；');
}

function updateFindingStatus(id: number, status: string) {
  const current = directory.value;
  if (!current) return;
  const update = (item: PptFinding) => item.id === id && item.status !== status ? { ...item, status } : item;
  const myAssigned = current.myAssigned.map(update);
  directory.value = {
    ...current, assigned: current.assigned.map(update), departmentFindings: current.departmentFindings.map(update),
    myAssigned, myPending: myAssigned.filter(item => item.status === 'PENDING_FEEDBACK'),
  };
}

async function submitFeedback(editorKey?: string) {
  if (readOnly.value || saving.value || loading.value) return;
  const changes = feedbackChanges.value.filter(change => editorKey === undefined || change.key === editorKey);
  if (!changes.length) return;
  const oversized = changes.filter(({ explanation }) => new TextEncoder().encode(explanation).length > 16 * 1024);
  if (oversized.length) {
    saveError.value = `请先缩减以下页面的补充说明（每位经办人最多 16 KB）：${pageList(oversized.map(change => change.item))}`;
    return;
  }
  saving.value = true;
  saveError.value = '';
  try {
    const failed: string[] = [];
    for (const { item, key, handler, explanation, files, baseRevision } of changes) {
      try {
        const result = await saveFeedback(item.id, {
          judgement: item.status === 'ADJUSTED' ? 'NON_ANOMALY' : 'CONFIRMED', explanation, baseRevision, handler,
        }, files);
        drafts.value.delete(key);
        savedEditors.value.set(key, (savedEditors.value.get(key) ?? 0) + 1);
        if (result.findingStatus) updateFindingStatus(item.id, result.findingStatus);
      } catch (cause) {
        const apiError = cause instanceof PptApiError ? cause : undefined;
        if (apiError?.status === 409) conflicts.value.add(key);
        const reason = apiError?.message || '提交失败，请重试';
        failed.push(`${pageList([item])}（${reason}）`);
      }
    }
    if (failed.length) {
      saveError.value = `草稿已保留：${[...new Set(failed)].join('；')}`;
    } else ElMessage.success(editorKey === undefined ? `已保存 ${changes.length} 条反馈` : '反馈已保存');
  } finally { saving.value = false; }
}

function retryFeedback(key: string, revision: string) {
  const draft = drafts.value.get(key);
  if (!draft) return;
  drafts.value.set(key, { ...draft, baseRevision: revision });
  conflicts.value.delete(key);
  void submitFeedback(key);
}

function isFeedbackComplete(item: PptFinding) {
  return ['CONFIRMED', 'ADJUSTED'].includes(item.status);
}

async function finishFeedback(item: PptFinding) {
  if (saving.value || loading.value || readOnly.value || isFeedbackComplete(item)) return;
  saving.value = true;
  try {
    const { current, baseRevision } = await feedbackHistory(item.id);
    const question = current?.explanation?.trim()
      ? '确认将此事项标记为已反馈？'
      : '此事项尚未填写反馈，是否仍标记为已反馈？';
    try {
      await ElMessageBox.confirm(question + (hasFindingDraft(item.id) ? ' 当前还有未保存的编辑。' : ''), '反馈完成', {
        type: 'warning', confirmButtonText: '确认完成', cancelButtonText: '取消',
      });
    } catch { return; }
    const result = await completePptFeedback(item.id, baseRevision);
    updateFindingStatus(item.id, result.findingStatus);
    ElMessage.success('已标记为已反馈');
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '标记反馈完成失败，请重试');
  } finally { saving.value = false; }
}

function findingAdded() {
  addingFinding.value = false;
  scope.value = 'all';
  ElMessage.success('事项已新增');
  void reload(new Set());
}

function refreshAssignment() {
  assignmentDialog.value = undefined;
  void reload();
}

function assignmentSaved() {
  ElMessage.success(assignmentDialog.value?.handlersOnly ? '经办人已更新' : '归属已保存');
  refreshAssignment();
}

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
      conflicts.value.delete(key);
      savedEditors.value.delete(key);
    }
    await reload();
    ElMessage.success('事项已删除');
  } catch (cause) {
    ElMessage.error(cause instanceof Error ? cause.message : '删除失败，请重试');
  } finally { saving.value = false; }
}

/** 离开页面前确认尚未提交的反馈草稿。 */
async function allowNavigation() {
  if (saving.value) return false;
  if (!hasDrafts.value) return true;
  try {
    await ElMessageBox.confirm('还有未提交的反馈草稿，确定离开吗？', '未提交的反馈', {
      type: 'warning', confirmButtonText: '离开', cancelButtonText: '继续填写',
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
async function scrollToFinding(id: number) {
  await nextTick();
  if (scope.value === 'all' && selected.value?.id === id) {
    content.value?.querySelector(`[data-finding-id="${id}"]`)?.scrollIntoView({ block: 'start' });
  }
}

const previewObservers = new WeakMap<HTMLElement, IntersectionObserver>();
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
    let targetVersion = requestedVersionId.value;
    if (recordOwner.value || historical.value || exactVersion.value) {
      resolvedFindingId.value = linkedFindingId.value || undefined;
    } else if (!historical.value && targetVersion === linkedVersionId.value && linkedFindingId.value > 0) {
      const link = await resolveFeedbackLink(targetVersion, linkedFindingId.value);
      if (id !== loadId) return;
      targetVersion = link.versionId;
      resolvedVersionId.value = targetVersion;
      resolvedVersionNo.value = link.versionNo;
      resolvedFindingId.value = link.findingId ?? undefined;
      if (linkedFindingId.value > 0 && link.findingId === null) {
        linkNotice.value = link.titlePresent
          ? `这条通知无法定位到 v${link.versionNo} 中的反馈事项。`
          : `此页面已从 v${link.versionNo} 移除，当前版本无需填写此项。`;
      }
    }
    if (!historical.value && !exactVersion.value && !recordOwner.value && departmentView.value && !linkedFindingId.value) {
      const link = await resolveFeedbackLink(targetVersion, 0, linkedDepartment.value);
      if (id !== loadId) return;
      targetVersion = link.versionId;
      resolvedVersionId.value = targetVersion;
      resolvedVersionNo.value = link.versionNo;
    }
    const reuse = previous && targetVersion === previousVersion ? previous : undefined;
    const result = await feedbackDirectory(targetVersion, recordOwner.value, linkedDepartment.value, false);
    if (id === loadId) {
      if (reuse) {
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
  scope.value = 'myAssigned';
  directory.value = undefined;
  visibleFeedback.value.clear();
  drafts.value.clear();
  conflicts.value.clear();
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
function openNotificationHistory() {
  const params = new URLSearchParams({ version: String(linkedVersionId.value), history: '1', scope: 'mine' });
  if (linkedFindingId.value) params.set('finding', String(linkedFindingId.value));
  return router.push({ path: '/ppt-anomaly/overview', query: { department: linkedDepartment.value }, hash: '#' + params });
}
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
      </div>
      <div class="page-actions">
        <el-button v-if="canManage && linkedDepartment && directory && !readOnly && !error" type="primary"
          :disabled="loading || saving" @click="addingFinding = true">新增事项</el-button>
        <el-button v-if="findings.length && notifyDepartments.length && !readOnly && !error" :disabled="loading || notifying"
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
            <el-radio-button v-if="myAssigned.length" value="myAssigned">待我分析（共{{ myAssigned.length }}项）</el-radio-button>
            <el-radio-button value="all">全部</el-radio-button>
          </el-radio-group>
        </template>
      </PptSidebarIndex>
      <section v-if="displayedFindings.length" ref="content" class="content">
        <article v-for="item in displayedFindings" :key="item.id" :data-finding-id="item.id" class="feedback-column">
          <header class="finding-header">
            <h3 class="finding-title">{{ feedbackPageTitle(directory?.originalTitles?.[item.pageNo], item.title) }}</h3>
            <div class="finding-actions">
              <span class="feedback-status">{{ feedbackStatuses[item.status] || '-' }}</span>
              <el-button v-if="!readOnly && !isFeedbackComplete(item)" type="primary" size="small"
                :disabled="saving || loading" @click="finishFeedback(item)">反馈完成</el-button>
              <el-button v-if="item.canAdjustHandlers && !readOnly" size="small" link type="primary" :disabled="saving || hasFindingDraft(item.id)"
                @click="assignmentDialog = { finding: item, handlersOnly: true }">调整经办人</el-button>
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
          <section v-if="visibleFeedback.has(item.id) || selected?.id === item.id" class="feedback-editors"
            :aria-labelledby="`feedback-title-${item.id}`">
            <header class="feedback-header">
              <h4 :id="`feedback-title-${item.id}`" class="feedback-title">补充说明：</h4>
              <el-button size="small" @click="historyDialog = { findingId: item.id }">修改记录</el-button>
            </header>
            <PptFeedbackForm v-for="editor in feedbackEditors(item.id)"
              :key="editor.key + ':' + (savedEditors.get(editor.key) ?? 0)"
              :finding="item" :handler="editor.handler" :label="editor.label" :show-account="editor.showAccount"
              :draft="drafts.get(editor.key)" :saving="saving"
              :read-only="readOnly" :department="notificationDepartment" :shared="editor.shared" :conflict="conflicts.has(editor.key)"
              @draft="setDraft(editor.key, $event)" @save="submitFeedback(editor.key)"
              @review-conflict="historyDialog = { findingId: item.id, editor }" />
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
      :handler="historyDialog.editor?.handler" :shared="historyDialog.editor?.shared"
      @close="historyDialog = undefined"
      @retry="historyDialog.editor && retryFeedback(historyDialog.editor.key, $event)" />
    <PptAssignmentDialog v-if="addingFinding && linkedDepartment" :version-id="versionId" :handlers="[]"
      :new-finding-department="linkedDepartment" title="新增事项" @close="addingFinding = false" @saved="findingAdded" />
    <PptAssignmentDialog v-if="assignmentDialog" :version-id="versionId" :finding="assignmentDialog.finding"
      :handlers="handlersFor(assignmentDialog.finding.id)"
      :fixed-department="assignmentDialog.handlersOnly ? assignmentDialog.finding.departments[0] : undefined"
      @close="assignmentDialog = undefined" @saved="assignmentSaved" @reload="refreshAssignment" />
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
          <strong>【材料分析】《{{ directory.materialMailLabel }}》-{{ notifyDepartment }}</strong>
        </div>
        <div class="report-mail-preview__body">
          <p>各位好：</p>
          <p class="report-mail-preview__paragraph">《{{ directory.materialMailLabel }}》材料分析如下，本期材料涉及到部门关注事项共{事项数}项，请点击链接参阅。</p>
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
