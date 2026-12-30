<script setup lang="ts">
/** 查看事项反馈及选定经办位置的历史修订。 */
import { onBeforeUnmount, ref } from 'vue';
import { feedbackAttachmentUrl, feedbackEdits, PptApiError, type FeedbackEdit, type FeedbackNote } from '../../api/pptAnomaly';
import { decodeFeedback, unpackFeedback, type FeedbackDraft } from './feedbackContent';

const props = defineProps<{
  findingId: number;
  department?: string;
  conflict?: { action: string; rows: { key: string; label: string; draft: FeedbackDraft; storedExplanation: string }[] };
}>();
const emit = defineEmits<{ close: []; overwrite: [] }>();

const historyLoading = ref(false);
const errorMessages = {
  unavailable: '事项已不存在或你无权查看，请关闭弹窗并刷新详情页。',
  forbidden: '当前账号无权查看该事项的修改记录。',
  retry: '暂时无法加载修改记录，请稍后重试。',
};
const historyError = ref<keyof typeof errorMessages>();
type HistoryContent = ReturnType<typeof unpackFeedback>;
type HistoryRow = Omit<FeedbackEdit, 'before' | 'after'> & {
  before: HistoryContent | null;
  after: HistoryContent | null;
};
const historyRows = ref<HistoryRow[]>([]);
const request = new AbortController();
const draftUrls: string[] = [];
onBeforeUnmount(() => {
  request.abort();
  draftUrls.forEach(url => URL.revokeObjectURL(url));
});
const attachment = (name: string) => feedbackAttachmentUrl(props.findingId, name, props.department);
const comparisonRows = props.conflict?.rows.map(row => {
  const urls = row.draft.files.map(file => URL.createObjectURL(file));
  draftUrls.push(...urls);
  return {
    key: row.key,
    label: row.label,
    current: unpackFeedback(row.storedExplanation, attachment),
    edited: decodeFeedback(row.draft.explanation, index => urls[index] ?? null),
  };
});

/** 缺少快照时保留同条记录的另一侧，已保存的空正文仍应显示为空白。 */
function historyContent(note?: FeedbackNote | null) {
  return note == null ? null : unpackFeedback(note.explanation ?? '', attachment);
}

/** 首次打开和重试都按原事项、原部门读取，只有成功返回空数组才展示暂无记录。 */
async function loadHistory() {
  if (historyLoading.value) return;
  historyLoading.value = true;
  historyError.value = undefined;
  try {
    const edits = await feedbackEdits(props.findingId, props.department, request.signal);
    if (request.signal.aborted) return;
    historyRows.value = edits.map(edit => ({
      ...edit, before: historyContent(edit.before), after: historyContent(edit.after),
    }));
  } catch (error) {
    if (request.signal.aborted) return;
    // 后端用相同的 404 保护已删除和不可见事项。旧服务缺少路由时允许稍后重试。
    if (error instanceof PptApiError && error.status === 404 && !/^No static resource /i.test(error.message)) {
      historyError.value = 'unavailable';
    } else if (error instanceof PptApiError && error.status === 403) {
      historyError.value = 'forbidden';
    } else {
      historyError.value = 'retry';
    }
  } finally {
    if (!request.signal.aborted) historyLoading.value = false;
  }
}

if (!props.conflict) void loadHistory();
</script>

<template>
  <el-dialog :model-value="true" @update:model-value="emit('close')" class="ppt-feedback-history-dialog"
    :title="conflict ? '反馈已被更新' : '反馈修改记录'"
    append-to-body align-center width="min(1120px, calc(100vw - 32px))">
    <div v-if="conflict" class="edit-history">
      <p class="edit-conflict-note">保存本次内容会替换下方栏位已经保存的反馈。也可以返回编辑，先把需要保留的内容补进来。</p>
      <article v-for="row in comparisonRows" :key="row.key" class="edit-entry">
        <header v-if="row.label" class="edit-entry-header"><strong>{{ row.label }}</strong></header>
        <div class="edit-comparison">
          <section class="edit-version">
            <h5>已保存的内容</h5>
            <div v-if="row.current.html" class="rich" v-html="row.current.html" />
            <div v-for="name in row.current.files" :key="name" class="rich">
              <img :src="attachment(name)" alt="已保存的反馈截图" />
            </div>
            <p v-if="!row.current.html && !row.current.files.length" class="edit-version-empty">未填写</p>
          </section>
          <section class="edit-version edit-version-updated">
            <h5>本次填写的内容</h5>
            <div v-if="row.edited" class="rich" v-html="row.edited" />
            <p v-else class="edit-version-empty">空白</p>
          </section>
        </div>
      </article>
    </div>
    <div v-else v-loading="historyLoading" class="edit-history">
      <el-alert v-if="historyError" :title="errorMessages[historyError]" type="error" :closable="false">
        <el-button v-if="historyError === 'retry'" link type="primary" @click="loadHistory">重试</el-button>
      </el-alert>
      <el-empty v-else-if="!historyLoading && !historyRows.length" description="暂无修改记录" />
      <article v-for="row in historyRows" :key="row.id" class="edit-entry">
        <header class="edit-entry-header">
          <strong>{{ row.changedBy }}</strong>
          <time v-if="row.changedAt" :datetime="row.changedAt">{{ row.changedAt.replace('T', ' ').slice(0, 19) }}</time>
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
            <p v-else-if="updated && !content" class="edit-version-empty">记录不完整，缺少修改后内容</p>
            <p v-else class="edit-version-empty">{{ content ? '空白' : '未填写' }}</p>
          </section>
        </div>
      </article>
    </div>
    <template v-if="conflict" #footer>
      <el-button @click="emit('close')">返回编辑</el-button>
      <el-button type="primary" @click="emit('overwrite')">{{ conflict.action }}</el-button>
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
.edit-conflict-note { margin: 0; color: #42536b; line-height: 1.6; }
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
