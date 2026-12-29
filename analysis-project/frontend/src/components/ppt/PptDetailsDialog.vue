<script setup lang="ts">
/** 单次操作绑定一个已保存版本，允许独立重试、预检覆盖和查看逐行问题。 */
import { ref } from 'vue';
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
  <el-dialog :model-value="visible" append-to-body align-center width="min(680px, 95vw)"
    :title="result?.saved ? '明细导入结果' : version.detailRevision ? '替换明细 Excel' : '上传明细 Excel'" :show-close="!busy"
    :close-on-click-modal="false" :close-on-press-escape="!busy" @close="emit('close')">
    <div class="details-import">
      <strong>{{ batch }} · V{{ version.versionNo }} · {{ version.fileName }}（版本 ID {{ version.id }}）</strong>
      <span v-if="file">PPT 已保存，无需再次提交材料。</span>
      <template v-if="version.detailRevision && !result?.saved">
        <span>原表　{{ version.detailFileName }}</span>
        <el-alert type="warning" :closable="false" title="本次将替换该版本全部部门的明细，新文件未包含的部门和标题将不再显示明细。" />
      </template>
      <template v-if="!result?.saved && !stale">
        <span>工作表名须包含当前材料类型配置的完整部门名，例如“杭州开发一部1228”。每张表只写一个部门，填写「页码」「补充说明」。同页多行按顺序合并展示。Excel 最大 10 MB。</span>
        <span>请按当前版本的 PPT 原始页码填写（从 1 开始，含跳过页）。调整页面后请更新页码并重新上传。未填页码时仅匹配唯一标题。</span>
        <input type="file" accept=".xlsx,.xls" aria-label="选择明细 Excel" :disabled="busy" @change="choose" />
      </template>
      <span v-if="selected">新文件　{{ selected.name }}</span>
      <el-alert v-if="error" type="error" :title="error" :closable="false" />
      <template v-if="result">
        <el-alert :type="result.saved ? 'success' : 'warning'" :closable="false"
          :title="(file && !result.saved && !result.confirmation ? 'PPT 已保存，明细导入失败。' : '') + result.message" />
        <span>工作表共 {{ result.sheets }} 张　有效 {{ result.sheets - result.skippedSheets.length }} 张　跳过 {{ result.skippedSheets.length }} 张</span>
        <details v-if="result.skippedSheets.length">
          <summary>查看跳过的工作表（未匹配部门、隐藏或空白）</summary>
          {{ result.skippedSheets.join('、') }}
        </details>
        <span>非空明细 {{ result.total }} 行　匹配 {{ result.matched }} 行　未匹配 {{ result.unmatched }} 行</span>
        <div v-if="result.confirmation && Object.keys(result.removed).length">
          将移除的旧明细
          <el-tag v-for="(count, dept) in result.removed" :key="dept" type="danger">{{ dept }} {{ count }} 条</el-tag>
        </div>
        <template v-if="result.issues.length">
          <span v-if="result.unmatched > result.issues.length">仅列出前 {{ result.issues.length }} 条问题</span>
          <el-table :data="result.issues.slice((page - 1) * 10, page * 10)" max-height="260" size="small">
            <el-table-column prop="sheet" label="工作表" />
            <el-table-column prop="row" label="行号" width="65" />
            <el-table-column prop="title" label="页码 / 标题" show-overflow-tooltip />
            <el-table-column prop="reason" label="原因" width="190" />
          </el-table>
          <el-pagination v-model:current-page="page" hide-on-single-page layout="prev, pager, next" :total="result.issues.length" :page-size="10" />
        </template>
      </template>
    </div>
    <template #footer>
      <el-button :disabled="busy" @click="emit('close')">关闭</el-button>
      <el-button v-if="!result?.saved && !stale" :type="result?.confirmation ? 'danger' : 'primary'"
        :disabled="!selected" :loading="busy" @click="submit">
        {{ result?.confirmation ? (result.total ? '确认覆盖' : '确认清空全部明细') : version.detailRevision ? '预检更新' : error ? '重试明细' : '导入明细' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.details-import { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; overflow-wrap: anywhere; max-height: 65vh; overflow-y: auto; }
.details-import .el-tag { margin: 3px; }
.details-import summary { cursor: pointer; color: var(--el-color-primary); }
</style>
