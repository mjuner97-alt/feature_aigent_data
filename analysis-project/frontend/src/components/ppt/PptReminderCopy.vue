<script setup lang="ts">
/** 材料上传页的催办文案预览和复制入口，编辑仅在本次弹窗内有效。 */
import { computed, ref, watch } from 'vue';
import { CircleCheckFilled, CopyDocument, Loading, WarningFilled } from '@element-plus/icons-vue';
import { ElMessage, type InputInstance } from 'element-plus';
import { getFeedbackReminderText } from '../../api/pptAnomaly';
import type { PptBatchSummary } from '../../types/pptAnomaly';

const props = defineProps<{ batches: PptBatchSummary[]; disabled: boolean }>();
// 批次摘要按上传时间倒序返回，沿用列表的已识别条件，避免催办历史稿件。
const options = computed(() => props.batches.filter(item => item.status === 'ANALYZED' && item.versionId !== null));
const visible = ref(false);
const version = ref<number>();
const draft = ref('');
const loading = ref(false);
const error = ref('');
const hasPending = ref(false);
const editor = ref<InputInstance>();
const retry = ref(0);

/** 默认选择最新可用稿件，每次重新打开都刷新反馈进度。 */
function open() {
  version.value = options.value[0]?.versionId ?? undefined;
  visible.value = true;
}

watch([visible, version, retry], async ([show, id], _, onCleanup) => {
  draft.value = '';
  hasPending.value = false;
  error.value = '';
  loading.value = false;
  if (!show || !id) return;
  const request = new AbortController();
  // 快速切换或关闭弹窗后，旧请求不能覆盖新稿件或解除其加载状态。
  onCleanup(() => request.abort());
  loading.value = true;
  try {
    const result = await getFeedbackReminderText(id, request.signal);
    if (request.signal.aborted) return;
    draft.value = result.text;
    hasPending.value = !!result.text.trim();
  } catch (cause) {
    if (!request.signal.aborted) error.value = cause instanceof Error ? cause.message : '加载催办文案失败';
  } finally {
    if (!request.signal.aborted) loading.value = false;
  }
});

/** 复制编辑后的纯文本，内网 HTTP 环境或剪贴板权限受限时回退到选区复制。 */
async function copy() {
  try {
    await navigator.clipboard.writeText(draft.value);
  } catch {
    if (!editor.value) return;
    editor.value.focus();
    editor.value.select();
    try {
      if (!document.execCommand('copy')) throw new Error();
    } catch {
      ElMessage.warning('自动复制失败，请手动复制选中的文案');
      return;
    }
  }
  ElMessage.success('催办文案已复制');
}
</script>

<template>
  <el-button type="primary" plain :icon="CopyDocument" :disabled="disabled || !options.length" @click="open">
    复制催办文案
  </el-button>
  <el-dialog v-model="visible" class="ppt-dialog ppt-batch-dialog" title="复制催办文案"
    width="min(620px, 94vw)" append-to-body align-center>
    <el-form label-position="top">
      <el-form-item label="材料批次">
        <el-select v-model="version" filterable style="width: 100%" placeholder="选择已识别批次">
          <el-option v-for="item in options" :key="item.id" :value="item.versionId!" :label="item.name" />
        </el-select>
      </el-form-item>
      <div class="preview-title">
        <strong>催办文案</strong>
        <span v-if="hasPending">可直接编辑，修改仅本次有效</span>
      </div>
      <el-input v-if="hasPending" ref="editor" v-model="draft" type="textarea" class="reminder-editor"
        aria-label="催办文案" :autosize="{ minRows: 7, maxRows: 13 }" resize="none" />
      <div v-else class="preview-state" :class="{ failed: error }" role="status">
        <template v-if="loading">
          <el-icon class="is-loading"><Loading /></el-icon>正在加载待反馈人员…
        </template>
        <template v-else-if="error">
          <el-icon><WarningFilled /></el-icon>
          <span>{{ error }}</span>
          <el-button link type="primary" @click="retry++">重试</el-button>
        </template>
        <template v-else>
          <el-icon><CircleCheckFilled /></el-icon>该批次暂无待催办人员
        </template>
      </div>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :icon="CopyDocument" :disabled="!draft.trim()" @click="copy">一键复制</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.preview-title {
  display: flex; justify-content: space-between; align-items: baseline; flex-wrap: wrap;
  gap: 4px 12px; margin-bottom: 9px; color: #344663;
}
.preview-title span { font-size: 12px; color: #64758e; }
.reminder-editor :deep(.el-textarea__inner), .preview-state {
  border-radius: 10px; background: #f7f9fd; padding: 14px 16px;
  line-height: 1.8; color: #263c59; font-size: 14px;
}
.reminder-editor :deep(.el-textarea__inner:focus) { background: white; }
.preview-state {
  display: flex; flex-direction: column; align-items: center; justify-content: center;
  min-height: 170px; gap: 8px; color: #586d89; overflow-wrap: anywhere; text-align: center;
}
.preview-state .el-icon { font-size: 24px; color: #26936f; }
.preview-state .is-loading { color: var(--el-color-primary); }
.preview-state.failed .el-icon { color: #c8730b; }
</style>
