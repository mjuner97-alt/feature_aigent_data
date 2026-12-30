<script setup lang="ts">
/** 单次操作绑定一个已保存版本，允许独立重试、预检覆盖和查看逐行问题。 */
import { nextTick, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { importPptDetails, PptApiError } from '../../api/pptAnomaly';
import type { PptVersion } from '../../types/pptAnomaly';

const props = defineProps<{ version: PptVersion; batch: string; file?: File }>();
const emit = defineEmits<{ close: []; refresh: [batchId: number] }>();
const selected = ref(props.file);
const visible = ref(!props.file);
const result = ref<Awaited<ReturnType<typeof importPptDetails>>>();
const busy = ref(false);
const stale = ref(false);
const error = ref('');
const page = ref(1);
const pageSize = 5;
const issueSection = ref<HTMLElement>();

/** 长标题和窄屏会使每页高度不同，换页后从第一条问题开始核对。 */
async function showIssuePage(current: number) {
  page.value = current;
  await nextTick();
  issueSection.value?.scrollIntoView({ block: 'start' });
}

/** 更换文件后丢弃前一次预检，不能沿用确认码。 */
function choose(event: Event) {
  const input = event.target as HTMLInputElement;
  if (!input.files?.length) return;
  selected.value = input.files[0];
  input.value = '';
  result.value = undefined;
  error.value = '';
}

/** 仅重试明细请求。冲突后从历史版本重新打开，避免自动接受他人的新修订。 */
async function submit() {
  if (!selected.value || busy.value || stale.value) return;
  busy.value = true;
  error.value = '';
  page.value = 1;
  try {
    const previous = result.value?.confirmation;
    result.value = await importPptDetails(props.version, selected.value, previous);
    if (result.value.saved) {
      emit('refresh', props.version.batchId);
      if (typeof BroadcastChannel === 'function') {
        const channel = new BroadcastChannel('ppt-details');
        channel.postMessage(props.version.id);
        channel.close();
      }
    }
    else if (previous && result.value.confirmation) error.value = '匹配结果已变化，请重新核对。';
  } catch (cause) {
    result.value = undefined;
    stale.value = cause instanceof PptApiError && cause.status === 409;
    if (stale.value || !(cause instanceof PptApiError)) emit('refresh', props.version.batchId);
    error.value = (props.file ? 'PPT 已保存，明细导入失败。' : '') +
      (stale.value ? '版本已变化，请从历史版本重新打开并核对。'
        : cause instanceof PptApiError ? cause.message : '未收到导入结果，请核对历史版本后重试。');
  } finally {
    busy.value = false;
  }
}

/** 在材料提交遮罩下导入随附文件，完成后仅在需要核对或重试时打开窗口。 */
async function importAttachedFile() {
  if (!props.file || visible.value || busy.value) return;
  await submit();
  const report = result.value;
  // 已保存的文件也可能有跳过的工作表，保留这些结果供用户核对。
  if (report?.saved && !report.unmatched && !report.skippedSheets.length && !report.issues.length) {
    ElMessage.success(`材料上传成功，已导入 ${report.matched} 行明细`);
    emit('close');
    return;
  }
  visible.value = true;
}
defineExpose({ importAttachedFile });
</script>

<template>
  <el-dialog :model-value="visible" append-to-body align-center class="ppt-dialog ppt-batch-dialog" width="min(940px, 95vw)"
    :title="result?.saved ? '明细导入结果' : version.detailRevision ? '替换明细 Excel' : '上传明细 Excel'" :show-close="!busy"
    :close-on-click-modal="false" :close-on-press-escape="!busy" @close="emit('close')">
    <div class="details-import">
      <div class="file-info">
        <strong>{{ batch }} · V{{ version.versionNo }} · {{ version.fileName }}</strong>
        <span>版本 ID {{ version.id }}</span>
      </div>
      <div v-if="selected" class="file-info">
        <span>{{ result?.saved ? '明细文件' : '新文件' }}</span>{{ selected.name }}
      </div>
      <span v-if="file && !result?.saved">PPT 已保存，无需再次提交材料。</span>
      <template v-if="version.detailRevision && !result?.saved">
        <span>当前文件　{{ version.detailFileName }}</span>
        <el-alert type="warning" :closable="false" title="本次将替换该版本全部部门的明细，新文件未包含的部门和标题将不再显示明细。" />
      </template>
      <template v-if="!result?.saved && !stale">
        <span>支持 .xlsx 和 .xls 格式，文件大小不超过 10 MB。</span>
        <span>请为每个部门单独建一张工作表，表名中须包含部门全称，例如“杭州开发一部1228”。每行填写「页码」和「补充说明」。</span>
        <span>页码按 PPT 原始顺序从 1 开始计算，跳过的页面也要计入。同一页的多条说明会按填写顺序合并展示。</span>
        <input type="file" accept=".xlsx,.xls" aria-label="选择明细 Excel" :disabled="busy" @change="choose" />
      </template>
      <el-alert v-if="error" type="error" :title="error" :closable="false" />
      <template v-if="result">
        <el-alert :type="result.saved ? 'success' : 'warning'" show-icon :closable="false"
          :title="(file && !result.saved && !result.confirmation ? 'PPT 已保存，明细导入失败。' : '') + result.message"
          :description="file && result.saved ? 'PPT 已保存，无需再次提交材料。' : undefined" />
        <div class="statistics">
          <div>非空明细<strong>{{ result.total }}</strong>行</div>
          <div>已匹配<strong class="matched">{{ result.matched }}</strong>行</div>
          <div>未匹配<strong :class="{ unmatched: result.unmatched }">{{ result.unmatched }}</strong>行</div>
        </div>
        <div class="sheet-summary">
          <span>工作表共 {{ result.sheets }} 张，有效 {{ result.sheets - result.skippedSheets.length }} 张</span>
          <details v-if="result.skippedSheets.length">
            <summary>查看跳过的 {{ result.skippedSheets.length }} 张工作表</summary>
            <div class="skipped">未匹配部门、隐藏或空白的工作表<br>{{ result.skippedSheets.join('、') }}</div>
          </details>
          <span v-else>跳过 0 张</span>
        </div>
        <div v-if="result.confirmation && Object.keys(result.removed).length">
          将移除的明细
          <el-tag v-for="(count, dept) in result.removed" :key="dept" type="danger">{{ dept }} {{ count }} 条</el-tag>
        </div>
        <section v-if="result.issues.length" ref="issueSection">
          <h3>问题明细 <small v-if="result.unmatched > result.issues.length">仅列出前 {{ result.issues.length }} 条问题</small></h3>
          <table aria-label="问题明细">
            <thead><tr><th>工作表</th><th>行号</th><th>页码 / 标题</th><th>原因</th></tr></thead>
            <tbody>
              <tr v-for="(issue, index) in result.issues.slice((page - 1) * pageSize, page * pageSize)" :key="index">
                <td data-label="工作表">{{ issue.sheet }}</td>
                <td data-label="行号">{{ issue.row }}</td>
                <td data-label="页码 / 标题">{{ issue.title }}</td>
                <td data-label="原因">{{ issue.reason }}</td>
              </tr>
            </tbody>
          </table>
        </section>
      </template>
    </div>
    <template #footer>
      <div class="import-actions">
        <el-pagination v-if="result && result.issues.length > pageSize" :current-page="page"
          @update:current-page="showIssuePage"
          layout="prev, pager, next" :pager-count="5" :total="result.issues.length" :page-size="pageSize" />
        <div>
          <el-button :disabled="busy" @click="emit('close')">关闭</el-button>
          <el-button v-if="!result?.saved && !stale" :type="result?.confirmation ? 'danger' : 'primary'"
            :disabled="!selected" :loading="busy" @click="submit">
            {{ result?.confirmation ? (result.total ? '确认覆盖' : '确认清空全部明细') : version.detailRevision ? '预检更新' : error ? '重试明细' : '导入明细' }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.details-import {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
  color: #344663;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.file-info, .sheet-summary, .import-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 14px;
}
.file-info strong { font-size: 16px; color: #142441; }
.file-info span, small { color: #63748c; font-size: 13px; font-weight: 400; }
.details-import .el-tag { margin: 3px; }
.details-import summary { cursor: pointer; color: var(--el-color-primary); }
details[open] { flex-basis: 100%; }
.skipped { margin-top: 6px; padding: 8px 12px; background: #f6f8fc; }
.statistics {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  padding: 12px 0;
  border-radius: 10px;
  background: #f4f7fc;
  text-align: center;
}
.statistics div + div { border-left: 1px solid #dae3f1; }
.statistics strong { margin: 0 6px 0 12px; color: #142441; font-size: 22px; line-height: 1.3; }
.statistics .matched { color: #137752; }
.statistics .unmatched, td:last-child { color: #a44b09; }
h3 { margin: 0 0 8px; color: #142441; font-size: 16px; }
.details-import .el-alert--success { --el-color-success: #137752; }
section { scroll-margin-top: 12px; }
table { font: inherit; color: inherit; width: 100%; table-layout: fixed; border-spacing: 0; text-align: left; }
th, td { box-sizing: border-box; padding: 9px 12px; border-bottom: 1px solid #e3eaf4; }
th { background: #edf3fc; }
th:first-child { width: 26%; }
th:nth-child(2) { width: 64px; }
th:last-child { width: 24%; }
tbody tr:hover { background: #f6f9fe; }
.import-actions { justify-content: flex-end; }
.import-actions .el-pagination { margin-right: auto; }
@media (max-width: 700px) {
  .statistics strong { display: block; margin: 4px 0 0; }
  thead { display: none; }
  tr { display: block; padding: 8px 0; border-top: 1px solid #e3eaf4; }
  td { display: grid; grid-template-columns: 84px 1fr; padding: 2px 0; border: 0; }
  td::before { content: attr(data-label); color: #63748c; }
  .import-actions .el-pagination { --el-pagination-button-width: 26px; }
}
</style>
