<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue';
import { feedbackAttachmentUrl, feedbackEdits, feedbackHistory, type FeedbackNote } from '../../api/pptAnomaly';
import { unpackFeedback } from './feedbackContent';

const props = defineProps<{ findingId: number; handler?: string; shared?: boolean; department?: string }>();
const emit = defineEmits<{ close: []; retry: [revision: string] }>();

const historyLoading = ref(true);
const historyError = ref('');
const retryRevision = ref('');
type HistoryContent = ReturnType<typeof unpackFeedback>;
const historyRows = ref<{
  id: number; changedAt: string; changedBy: string; before: HistoryContent | null; after: HistoryContent;
}[]>([]);
const request = new AbortController();
onBeforeUnmount(() => request.abort());

async function loadHistory() {
  const { findingId, handler, shared, department } = props;
  try {
    const [edits, current] = await Promise.all([
      feedbackEdits(findingId, department),
      handler === undefined ? null : feedbackHistory(findingId, request.signal, handler, shared, department),
    ]);
    if (request.signal.aborted) return;
    const content = (note: FeedbackNote) => unpackFeedback(note.explanation ?? '', name => feedbackAttachmentUrl(findingId, name, department));
    historyRows.value = edits.map(edit => ({ ...edit, before: edit.before ? content(edit.before) : null, after: content(edit.after) }));
    retryRevision.value = current?.baseRevision ?? '';
  } catch {
    if (!request.signal.aborted) historyError.value = '修改记录加载失败，请重试';
  } finally {
    if (!request.signal.aborted) historyLoading.value = false;
  }
}

void loadHistory();
</script>

<template>
  <el-dialog :model-value="true" @update:model-value="emit('close')" class="ppt-feedback-history-dialog" title="反馈修改记录"
    append-to-body align-center width="min(1120px, calc(100vw - 32px))">
    <div v-loading="historyLoading" class="edit-history">
      <el-alert v-if="historyError" :title="historyError" type="error" :closable="false" />
      <el-empty v-else-if="!historyLoading && !historyRows.length" description="暂无修改记录" />
      <article v-for="row in historyRows" :key="row.id" class="edit-entry">
        <header class="edit-entry-header">
          <strong>{{ row.changedBy }}</strong>
          <time :datetime="row.changedAt">{{ row.changedAt?.replace('T', ' ').slice(0, 19) }}</time>
        </header>
        <div class="edit-comparison">
          <section v-for="{ label, content, updated } in [
            { label: '修改前', content: row.before, updated: false },
            { label: '修改后', content: row.after, updated: true },
          ]" :key="label" class="edit-version" :class="{ 'edit-version-updated': updated }">
            <h5>{{ label }}</h5>
            <template v-if="content?.html || content?.files.length">
              <div v-if="content.html" class="rich" v-html="content.html" />
              <div v-for="name in content.files" :key="name" class="rich">
                <img :src="feedbackAttachmentUrl(findingId, name, department)" alt="反馈截图" loading="lazy" />
              </div>
            </template>
            <p v-else class="edit-version-empty">{{ content ? '空白' : '未填写' }}</p>
          </section>
        </div>
      </article>
    </div>
    <template v-if="retryRevision" #footer>
      <el-button type="primary" @click="emit('retry', retryRevision); emit('close')">确认使用我的草稿</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.ppt-feedback-history-dialog.el-dialog) {
  --el-dialog-padding-primary: clamp(14px, 2vw, 24px);
  --el-dialog-border-radius: 14px;
  display: flex;
  flex-direction: column;
  max-height: calc(100dvh - 32px);
}
:global(.ppt-feedback-history-dialog .el-dialog__title) {
  color: #172b49;
  font-size: 20px;
  font-weight: 600;
}
:global(.ppt-feedback-history-dialog .el-dialog__body) {
  overflow: auto;
  overscroll-behavior: contain;
}
.edit-history {
  display: grid;
  gap: 14px;
  min-height: 120px;
  padding: clamp(10px, 1.5vw, 18px);
  background: #f3f6fa;
  border-radius: 10px;
}
.edit-entry {
  min-width: 0;
  padding: clamp(12px, 1.5vw, 18px);
  border: 1px solid #e0e7f0;
  border-radius: 10px;
  background: #fff;
}
.edit-entry-header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: baseline;
  gap: 4px 16px;
  margin-bottom: 12px;
  color: #172b49;
  overflow-wrap: anywhere;
}
.edit-entry-header time {
  color: #52627a;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.edit-comparison {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}
.edit-version {
  min-width: 0;
  min-height: 94px;
  border: 1px solid #e0e7f0;
  border-radius: 8px;
  background: #f8fafc;
}
.edit-version-updated {
  border-color: #bed7f7;
  background: #f1f7ff;
}
.edit-version h5 {
  margin: 0;
  padding: 9px 12px;
  border-bottom: 1px solid #e0e7f0;
  border-radius: 7px 7px 0 0;
  background: #eef2f7;
  color: #475467;
  font-size: 13px;
}
.edit-version-updated h5 {
  border-color: #bed7f7;
  background: #e3efff;
  color: #174a91;
}
.edit-version .rich {
  padding: 12px;
  color: #24364d;
  line-height: 1.65;
}
.edit-version-empty {
  margin: 0;
  padding: 12px;
  color: #52627a;
}
@media (max-width: 640px) {
  .edit-comparison { grid-template-columns: minmax(0, 1fr); }
}
.rich { white-space: pre-wrap; overflow: auto; overflow-wrap: anywhere; }
.rich :deep(img) { display: block; max-width: 100%; max-height: 320px; object-fit: contain; }
</style>
