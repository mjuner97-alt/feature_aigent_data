<script setup lang="ts">
/** 例会反馈记录页，同一材料版本的每个部门只展示一条反馈记录。 */

import { computed, onMounted, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { feedbackAttachmentUrl, feedbackHistory, feedbackOriginalTitles, listFeedbackRecords, type PptFeedbackRecord } from '../../api/pptAnomaly';
import PptListFilterBar from '../../components/ppt/PptListFilterBar.vue';
import { unpackFeedback } from '../../components/ppt/feedbackContent';
import { feedbackPageTitle } from '../../components/ppt/feedbackPageTitle';
import PptVersionAssignmentsDialog from '../../components/ppt/PptVersionAssignmentsDialog.vue';

/** 反馈列表中的一条原始事项记录。 */
type Page = PptFeedbackRecord['page'] & {
  pendingForMe: boolean;
  configurableTitle: string | null; recipientNames: string[]; recipientIds: string[]; completedIds: string[];
};
const feedbackStatusOrder = ['待分派', '待反馈', '已反馈', '已移出', '—'] as const;
const removedFromRecognition = (page: Page) => page.status === 'NOT_MATCHED';

/** 为反馈状态排序提供稳定的优先级。 */
function feedbackStatusRank(page: Page) {
  if (removedFromRecognition(page)) return 3;
  if (page.recipient === null || page.status === 'UNASSIGNED') return 0;
  if (page.status === 'PENDING_FEEDBACK') return 1;
  return page.status ? 2 : 4;
}
/** 按版本和责任部门聚合，人员只作为通知对象，不拆分反馈任务。 */
type Recipient = {
  key: string; batchId: number; batchName: string; versionId: number; versionNo: number; fileName: string;
  departments: string[]; pages: Page[]; analysisNotificationAt: string | null; configuredDepartment: boolean;
  noFeedbackNotifiedAt: string | null;
};

const router = useRouter();
const versionAssignments = ref<{ versionId: number; versionNo: number; section: string | null; pageNo: number | null }>();
const emptyVersion = ref<Recipient>();
const archivedPage = ref<Page>();
const archivedFeedback = ref<ReturnType<typeof unpackFeedback>>();
const archivedLoading = ref(false);
const archivedError = ref('');
const records = ref<PptFeedbackRecord[]>([]);
const originalTitles = ref(new Map<number, Record<number, string> | null>());
const loadingTitles = new Set<number>();

/** 加载原稿页标题供反馈记录展示。 */
async function loadOriginalTitles(row: Recipient, expanded: Recipient[]) {
  const id = row.versionId;
  if (!row.pages.length || !expanded.some(item => item.key === row.key)
      || originalTitles.value.get(id) || loadingTitles.has(id)) return;
  loadingTitles.add(id);
  originalTitles.value.delete(id);
  try {
    originalTitles.value.set(id, await feedbackOriginalTitles(id));
  } catch {
    // 原件读取失败时继续显示事项标题，下次展开可以重试。
    originalTitles.value.set(id, null);
  } finally {
    loadingTitles.delete(id);
  }
}
const loading = ref(false);
const recentWeek = ref(true);
let requestId = 0;
const error = ref('');
const batch = ref<number>();
const version = ref<number>();
const department = ref<string>();
const progress = ref<string>();
const pageNumber = ref(1);
const pageSize = 20;

// 从批次入口接收筛选上下文，并同步反馈记录页的选中条件。
watch(router.currentRoute, route => {
  if (route.path !== '/ppt-anomaly/feedback-records') return;
  const { batch: batchId } = window.history.state?.pptFeedbackFilter ?? {};
  batch.value = Number(batchId) || undefined;
  version.value = undefined;
}, { immediate: true });

const batches = computed(() => [...new Map(records.value.map(({ page }) => [page.batchId, page.batchName]))]);
const hasSelectedBatch = computed(() => batches.value.some(([id]) => id === batch.value));
const versions = computed(() => [...new Map(records.value
  .filter(({ page }) => !batch.value || page.batchId === batch.value)
  .map(({ page }) => [page.versionId, `${batch.value ? '' : page.batchName + ' · '}v${page.versionNo} · ${page.fileName}`]))]);
const departments = computed(() => [...new Set(records.value.flatMap(record => record.departments))].sort());

const recipients = computed(() => {
  const groups = new Map<string, Recipient>();
  for (const { page: recordPage, departments, configurableTitle, recipientName, analysisNotificationTimes,
    noFeedbackNotifiedAt, pendingForMe } of records.value) {
    const page = { ...recordPage, configurableTitle, pendingForMe,
      recipientIds: recordPage.recipient ? [recordPage.recipient] : [],
      completedIds: recordPage.recipient && recordPage.recipientCompleted ? [recordPage.recipient] : [],
      recipientNames: recordPage.recipient ? [recipientName && recipientName !== recordPage.recipient
        ? `${recipientName}（${recordPage.recipient}）` : recordPage.recipient] : [] };
    const departmentNames = [...new Set(departments.map(name => name.trim()).filter(Boolean))];
    for (const departmentName of departmentNames.length ? departmentNames : ['']) {
      const key = JSON.stringify([page.versionId, departmentName]);
      const sentAt = analysisNotificationTimes?.[departmentName];
      const analysisNotificationAt = typeof sentAt === 'string' ? sentAt : null;
      const group = groups.get(key);
      if (group) {
        if (page.findingId !== null) group.pages.push(page);
        else group.configuredDepartment = true;
        group.analysisNotificationAt = latest([group.analysisNotificationAt, analysisNotificationAt]);
        group.noFeedbackNotifiedAt = latest([group.noFeedbackNotifiedAt, noFeedbackNotifiedAt ?? null]);
      }
      else groups.set(key, {
        key, batchId: page.batchId, batchName: page.batchName, versionId: page.versionId, versionNo: page.versionNo,
        fileName: page.fileName, departments: departmentName ? [departmentName] : [],
        pages: page.findingId === null ? [] : [page],
        analysisNotificationAt, configuredDepartment: page.findingId === null,
        noFeedbackNotifiedAt: noFeedbackNotifiedAt ?? null,
      });
    }
  }
  // 保留接口返回的批次上传顺序，按部门聚合后仍从最近上传的批次开始。
  return [...groups.values()].map(group => {
    const pages = new Map<number, Page>();
    for (const page of group.pages) {
      if (page.findingId === null) continue;
      const previous = pages.get(page.findingId);
      if (!previous) pages.set(page.findingId, { ...page });
      else pages.set(page.findingId, {
        ...previous, status: page.status ?? previous.status,
        // 共同经办人返回顺序不固定，合并同一事项时保留本人的待反馈标记。
        pendingForMe: previous.pendingForMe || page.pendingForMe,
        recipientNames: [...new Set([...previous.recipientNames, ...page.recipientNames])],
        recipientIds: [...new Set([...previous.recipientIds, ...page.recipientIds])],
        // 同一经办人可能对应多条通知，分子和分母都按账号去重。
        completedIds: [...new Set([...previous.completedIds, ...page.completedIds])],
        notifiedAt: latest([previous.notifiedAt, page.notifiedAt]),
        feedbackAt: latest([previous.feedbackAt, page.feedbackAt]),
        noticeKind: previous.noticeKind ?? page.noticeKind,
      });
    }
    const detailPages = [...pages.values()].sort((a, b) =>
      feedbackStatusRank(a) - feedbackStatusRank(b)
      || (a.pageNo ?? Number.MAX_SAFE_INTEGER) - (b.pageNo ?? Number.MAX_SAFE_INTEGER));
    // 已移出的事项继续列在明细中，当前反馈进度只统计仍在清单内的事项。
    const currentPages = detailPages.filter(page => !removedFromRecognition(page));
    const completed = currentPages.filter(page => page.status === 'CONFIRMED' || page.status === 'ADJUSTED').length;
    return {
      ...group, pages: [...pages.values()], detailPages, total: currentPages.length, completed,
      myPending: currentPages.filter(page => page.pendingForMe).length,
      noFeedback: group.configuredDepartment && currentPages.length === 0,
      archived: detailPages.length - currentPages.length,
      hasNotice: group.pages.some(page => page.noticeKind),
      unassigned: currentPages.some(page => page.recipient === null),
      unassignedTitles: [...new Set(group.pages
        .filter(page => !removedFromRecognition(page) && page.recipient === null && page.configurableTitle)
        .map(page => page.configurableTitle!))],
      notifiedAt: currentPages.length === 0 && group.configuredDepartment
        ? group.noFeedbackNotifiedAt : latest(group.pages.map(page => page.notifiedAt)),
    };
  });
});
const filtered = computed(() => recipients.value.filter(row =>
  (row.total > 0 || row.noFeedback)
  && (!batch.value || row.batchId === batch.value) && (!version.value || row.versionId === version.value)
  && (!department.value || row.departments.includes(department.value))
  && (!progress.value
    || (progress.value === 'unassigned' && row.unassigned)
    || (progress.value === 'archived' && !row.noFeedback && row.archived > 0)
    || (progress.value === 'done' && row.total > 0 && row.completed === row.total)
    || (progress.value === 'none' && row.noFeedback)
    || (progress.value === 'pending' && row.completed < row.total)),
));
const visible = computed(() => filtered.value.slice((pageNumber.value - 1) * pageSize, pageNumber.value * pageSize));
watch(filtered, () => { pageNumber.value = 1; });

/** 配置部门没有当前事项时，隐藏展开入口。 */
function feedbackRowClass({ row }: { row: { noFeedback: boolean } }) {
  return row.noFeedback ? 'feedback-row-without-items' : '';
}

/** 从多个通知或反馈时间中选取最新时间。 */
function latest(values: Array<string | null>) {
  return values.reduce<string | null>((result, value) => value && (!result || value > result) ? value : result, null);
}

/** 将记录时间格式化为列表展示文字。 */
function date(value: string | null) {
  return value ? value.replace('T', ' ').slice(0, 16) : '—';
}

/** 通知时间统一展示到秒，不附加通知类型。 */
function notificationTime(value: string | null) {
  return value ? value.replace('T', ' ').slice(0, 19) : '—';
}

/** 统一打开反馈详情，实际编辑权限由详情接口决定，正文通过内部编辑按钮修改。 */
function openDetail(row: Recipient) {
  const page = row.pages.find(item => item.status === 'PENDING_FEEDBACK')
    ?? row.pages.find(item => !removedFromRecognition(item)) ?? row.pages[0];
  if (page) openPage(page, row.departments[0], true);
  else if (row.departments[0]) openDepartmentDetail(row.versionId, row.departments[0]);
  else emptyVersion.value = row;
}

/** 带上版本和部门范围打开反馈详情。 */
function openDepartmentDetail(versionId: number, department: string) {
  void router.push({
    path: '/ppt-anomaly/overview',
    state: { pptFeedbackContext: { version: String(versionId), mode: 'edit', exact: '1', department } },
  });
}

/** 当前事项进入反馈页，已移出的事项打开只读反馈。 */
function openPage(page: Page, department?: string, fromDetail = false) {
  if (removedFromRecognition(page)) {
    archivedPage.value = page;
    return;
  }
  const context: Record<string, string> = {
    version: String(page.versionId), mode: 'edit', exact: '1',
  };
  if (!fromDetail) {
    context.finding = String(page.findingId);
  }
  if (department) context.department = department;
  void router.push({ path: '/ppt-anomaly/overview', state: { pptFeedbackContext: context } });
}

// 切换或关闭原反馈弹窗时取消旧请求，避免把上一条反馈回显到当前事项。
watch(archivedPage, async (page, _, onCleanup) => {
  archivedFeedback.value = undefined;
  archivedError.value = '';
  const findingId = page?.findingId;
  archivedLoading.value = findingId != null;
  if (findingId == null) return;
  const request = new AbortController();
  onCleanup(() => request.abort());
  try {
    const { current } = await feedbackHistory(findingId, request.signal);
    if (!request.signal.aborted && current?.explanation) {
      archivedFeedback.value = unpackFeedback(current.explanation, name => feedbackAttachmentUrl(findingId, name));
    }
  } catch (cause) {
    if (!request.signal.aborted) archivedError.value = cause instanceof Error ? cause.message : '历史反馈加载失败';
  } finally {
    if (!request.signal.aborted) archivedLoading.value = false;
  }
});

/** 打开当前版本的经办人配置弹窗。 */
function openVersionAssignments(row: Page) {
  versionAssignments.value = {
    versionId: row.versionId, versionNo: row.versionNo, section: row.section, pageNo: row.pageNo,
  };
}

/** 关闭版本分派弹窗并清除当前目标。 */
function closeVersionAssignments(changed: boolean) {
  versionAssignments.value = undefined;
  if (changed) void load();
}

/** 切换上传时间时重置依赖记录集的筛选项，保留反馈状态。 */
function changeRange() {
  batch.value = undefined;
  version.value = undefined;
  department.value = undefined;
  records.value = [];
  void load();
}

/** 读取反馈记录并构建批次、版本及接收人的汇总展示。 */
async function load() {
  const id = ++requestId;
  loading.value = true;
  error.value = '';
  try {
    // 查询当前用户权限范围内的所有记录，包括已完成的反馈。
    const result = await listFeedbackRecords(recentWeek.value, false);
    // 快速切换时，较慢的全量请求不能覆盖最新选择。
    if (id === requestId) records.value = result;
  } catch {
    if (id === requestId) error.value = '反馈记录加载失败，请重试。';
  } finally {
    if (id === requestId) loading.value = false;
  }
}

onMounted(load);
</script>

<template>
  <section class="records-page">
    <PptListFilterBar class="records-filters">
      <template #leading>
        <div class="records-heading">
          <h2>反馈记录</h2>
          <el-radio-group v-model="recentWeek" aria-label="材料上传时间" @change="changeRange">
            <el-radio-button :value="true" title="按材料上传时间，含今天及前六天">近一周</el-radio-button>
            <el-radio-button :value="false">全部时间</el-radio-button>
          </el-radio-group>
        </div>
      </template>
      <el-select class="ppt-filter-select" filterable v-model="batch" clearable placeholder="全部批次" aria-label="批次" @change="version = undefined">
        <el-option v-for="[id, name] in batches" :key="id" :label="name" :value="id" />
        <el-option v-if="batch && !hasSelectedBatch" label="当前批次" :value="batch" />
      </el-select>
      <el-select class="ppt-filter-select" filterable v-model="version" clearable placeholder="全部版本" aria-label="版本">
        <el-option v-for="[id, label] in versions" :key="id" :label="label" :value="id" />
      </el-select>
      <el-select class="ppt-filter-select" filterable v-model="department" clearable placeholder="全部部门" aria-label="部门">
        <el-option v-for="name in departments" :key="name" :label="name" :value="name" />
      </el-select>
      <el-select class="ppt-filter-select" filterable v-model="progress" clearable placeholder="全部反馈状态" aria-label="反馈状态">
        <el-option label="未完成" value="pending" />
        <el-option label="已完成" value="done" />
        <el-option label="待分派" value="unassigned" />
        <el-option label="无需反馈" value="none" />
        <el-option label="已移出" value="archived" />
      </el-select>
    </PptListFilterBar>
    <el-alert v-if="error" :title="error" type="error" :closable="false">
      <el-button link type="primary" @click="load">重试</el-button>
    </el-alert>
    <el-table v-loading="loading" :data="visible" row-key="key" empty-text="暂无匹配的反馈记录"
      :row-class-name="feedbackRowClass"
      @expand-change="loadOriginalTitles">
      <el-table-column type="expand" width="42">
        <template #default="{ row }">
          <el-table v-if="!row.noFeedback" class="page-details" :data="row.detailPages" row-key="findingId" size="small" empty-text="暂无反馈任务">
            <el-table-column label="页面" min-width="180">
              <template #default="{ row: item }">
                P{{ item.pageNo }} · {{ feedbackPageTitle(originalTitles.get(row.versionId)?.[item.pageNo], item.title) }}
              </template>
            </el-table-column>
            <el-table-column prop="section" label="板块" min-width="100" />
            <el-table-column label="经办人" min-width="180" show-overflow-tooltip>
              <template #default="{ row: item }">{{ item.recipientNames.join('、') || '待分派' }}</template>
            </el-table-column>
            <el-table-column label="通知时间" min-width="175">
              <template #default="{ row: item }">{{ notificationTime(item.notifiedAt) }}</template>
            </el-table-column>
            <el-table-column label="反馈状态" width="140">
              <template #default="{ row: item }">
                <span v-if="item.status === 'PENDING_FEEDBACK' && item.recipientIds.length && item.recipientCompleted != null"
                  title="已反馈经办人数 / 全部经办人数">待反馈（{{ item.completedIds.length }}/{{ item.recipientIds.length }}）</span>
                <template v-else>{{ feedbackStatusOrder[feedbackStatusRank(item)] }}</template>
              </template>
            </el-table-column>
            <el-table-column label="反馈时间" min-width="135">
              <template #default="{ row: item }">{{ date(item.feedbackAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="150">
              <template #default="{ row: item }">
                <el-button link type="primary" @click="openPage(item, row.departments[0])">
                  {{ removedFromRecognition(item) ? '查看原反馈' : '查看' }}
                </el-button>
                <el-button v-if="item.configurableTitle && !removedFromRecognition(item)" link type="primary" @click="openVersionAssignments(item)">
                  调整分派
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </template>
      </el-table-column>
      <el-table-column prop="batchName" label="批次" min-width="236">
        <template #default="{ row }"><span class="batch-name">{{ row.batchName }}</span></template>
      </el-table-column>
      <el-table-column prop="fileName" label="文件名" min-width="180" show-overflow-tooltip />
      <el-table-column label="部门" min-width="140" show-overflow-tooltip>
        <template #default="{ row }">{{ row.departments.join('、') || '—' }}</template>
      </el-table-column>
      <el-table-column label="通知时间" width="166" align="center">
        <template #default="{ row }">
          <time v-if="row.notifiedAt" :datetime="row.notifiedAt" :title="notificationTime(row.notifiedAt)">
            {{ notificationTime(row.notifiedAt).slice(0, 16) }}<span class="seconds">{{ notificationTime(row.notifiedAt).slice(16) }}</span>
          </time>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column label="反馈进度" width="104" align="center">
        <template #default="{ row }">
          {{ row.noFeedback ? '无需反馈' : `${row.completed}/${row.total}` }}
        </template>
      </el-table-column>
      <el-table-column label="待我反馈" width="104" align="center">
        <template #default="{ row }">{{ row.myPending > 0 ? `${row.myPending}项` : '—' }}</template>
      </el-table-column>
      <el-table-column label="分析结果通知时间" width="166" align="center">
        <template #default="{ row }">
          <time v-if="row.analysisNotificationAt" :datetime="row.analysisNotificationAt" :title="notificationTime(row.analysisNotificationAt)">
            {{ notificationTime(row.analysisNotificationAt).slice(0, 16) }}<span class="seconds">{{ notificationTime(row.analysisNotificationAt).slice(16) }}</span>
          </time>
          <span v-else>—</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="84" align="center" fixed="right">
        <template #default="{ row }">
          <el-button v-if="!row.noFeedback" link type="primary" @click="openDetail(row)">详情</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="filtered.length > pageSize" v-model:current-page="pageNumber"
      :page-size="pageSize" :total="filtered.length" layout="prev, pager, next" />
    <el-dialog :model-value="!!emptyVersion" title="版本反馈详情" width="min(480px, 94vw)"
      @update:model-value="(open: boolean) => { if (!open) emptyVersion = undefined }">
      <template v-if="emptyVersion">
        <p>{{ emptyVersion.batchName }} · v{{ emptyVersion.versionNo }}</p>
        <p>{{ emptyVersion.fileName }}</p>
        <el-empty description="此版本暂无反馈任务" />
      </template>
    </el-dialog>
    <el-dialog :model-value="!!archivedPage" title="原反馈" width="min(680px, 94vw)"
      @update:model-value="(open: boolean) => { if (!open) archivedPage = undefined }">
      <template v-if="archivedPage">
        <p>第 {{ archivedPage.pageNo }} 页 · {{ archivedPage.title || '未命名' }}</p>
        <p>该事项重识别后已移出当前清单。</p>
        <p v-if="archivedLoading" role="status">正在加载原反馈…</p>
        <el-alert v-else-if="archivedError" :title="archivedError" type="error" :closable="false" />
        <div v-else-if="archivedFeedback" class="archived-feedback">
          <div v-html="archivedFeedback.html" />
          <img v-for="file in archivedFeedback.files" :key="file" :src="feedbackAttachmentUrl(archivedPage.findingId!, file)" alt="反馈图片" />
        </div>
        <el-empty v-else description="此事项没有已保存的反馈" />
      </template>
    </el-dialog>
    <PptVersionAssignmentsDialog v-if="versionAssignments" :version-id="versionAssignments.versionId"
      :version-no="versionAssignments.versionNo" :initial-section="versionAssignments.section"
      :initial-page-no="versionAssignments.pageNo" @close="closeVersionAssignments" />
  </section>
</template>

<style scoped>
.records-page { padding: clamp(12px, 2vw, 24px); container-type: inline-size; }
h2 { margin: 0; color: #142441; font-size: 24px; }
.records-filters { --ppt-filter-width: 156px; margin-bottom: 12px; }
.records-heading { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
.batch-name { display: block; white-space: normal; overflow-wrap: anywhere; line-height: 1.5; }
.records-page time { font-variant-numeric: tabular-nums; white-space: nowrap; font-size: 13px; }
@container (max-width: 1150px) {
  .seconds { display: none; }
}
.page-details { padding-inline: 12px; box-sizing: border-box; }
.records-page :deep(.feedback-row-without-items .el-table__expand-icon) { display: none; }
.archived-feedback { overflow-wrap: anywhere; white-space: pre-wrap; }
.archived-feedback :deep(img) { display: block; max-width: 100%; height: auto; margin: 8px 0; }
.el-pagination { margin-top: 12px; justify-content: flex-end; }
</style>
