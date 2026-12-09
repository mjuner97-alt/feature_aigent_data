<script setup lang="ts">
/** 搜索历史反馈来源并选择可复用的内容。 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { Document, Loading, Search } from '@element-plus/icons-vue';
import {
  feedbackReuseAttachmentUrl, feedbackReuseOptions, feedbackReusePreviewUrl, PptApiError,
  type PptFeedbackReuseOption,
} from '../../api/pptAnomaly';
import { unpackFeedback } from './feedbackContent';
import { feedbackPageTitle } from './feedbackPageTitle';
import PptSlideViewer from './PptSlideViewer.vue';

const props = defineProps<{
  findingId: number; originalTitle?: string; hasContent: boolean; applying: boolean; applyError: string;
}>();
const emit = defineEmits<{ close: []; use: [PptFeedbackReuseOption[]] }>();
const options = ref<PptFeedbackReuseOption[]>([]);
const selected = ref(new Map<string, PptFeedbackReuseOption>());
const keyword = ref(props.originalTitle?.trim() ? feedbackPageTitle(props.originalTitle) : '');
const appliedKeyword = ref('');
const preview = ref<PptFeedbackReuseOption['source']>();
const loading = ref(true);
const failure = ref<'missing' | 'forbidden' | 'retry'>();
const unavailable = computed(() => failure.value === 'missing' || failure.value === 'forbidden');
const confirming = ref(false);
let request: AbortController | undefined;

const candidates = computed(() => options.value.map(option => {
  const attachmentUrl = (name: string) => feedbackReuseAttachmentUrl(props.findingId, option.source.findingId, name);
  return { option, attachmentUrl, feedback: unpackFeedback(option.explanation, attachmentUrl) };
}));

/** 生成反馈复用候选项的唯一选择键。 */
function optionKey(option: PptFeedbackReuseOption) {
  return JSON.stringify([option.source.findingId, option.position]);
}

/** 切换指定反馈来源的选中状态。 */
function toggle(option: PptFeedbackReuseOption) {
  const key = optionKey(option);
  if (!selected.value.delete(key)) selected.value.set(key, option);
}

/** 执行当前筛选条件下的查询。 */
async function search(value: string) {
  const initial = !request;
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const query = value.trim();
  loading.value = true;
  appliedKeyword.value = query;
  failure.value = undefined;
  preview.value = undefined;
  try {
    const result = await feedbackReuseOptions(props.findingId, query, controller.signal);
    if (controller.signal.aborted) return;
    options.value = result;
    if (initial && result.length === 1) selected.value.set(optionKey(result[0]!), result[0]!);
  } catch (error) {
    if (controller.signal.aborted) return;
    options.value = [];
    if (error instanceof PptApiError && error.status === 404) failure.value = 'missing';
    else if (error instanceof PptApiError && error.status === 403) failure.value = 'forbidden';
    else failure.value = 'retry';
    if (unavailable.value) selected.value.clear();
  } finally {
    if (!controller.signal.aborted) loading.value = false;
  }
}

/** 提交用户选定的历史反馈候选项。 */
function useSelected(replace = false) {
  if (!selected.value.size || loading.value || failure.value || props.applying) return;
  if (props.hasContent && !replace) {
    confirming.value = true;
    return;
  }
  confirming.value = false;
  const ordered = [...selected.value.values()].sort((a, b) =>
    a.source.pageNo - b.source.pageNo || a.source.findingId - b.source.findingId || a.position - b.position);
  emit('use', ordered);
}

onMounted(() => void search(keyword.value));
onBeforeUnmount(() => request?.abort());
</script>

<template>
  <el-dialog :model-value="true" title="复用上一版反馈" class="ppt-feedback-reuse-dialog"
    append-to-body destroy-on-close align-center
    :width="preview ? 'min(1040px, calc(100vw - 32px))' : 'min(720px, calc(100vw - 32px))'"
    :close-on-click-modal="false" :close-on-press-escape="!confirming" @close="emit('close')">
    <form v-if="!unavailable" class="reuse-search" role="search" aria-label="搜索上一版反馈"
      @submit.prevent="search(keyword)">
      <el-input v-model="keyword" :prefix-icon="Search" placeholder="按 PPT 原页标题搜索" aria-label="搜索上一版反馈标题"
        clearable :disabled="applying" @clear="search('')" />
      <el-button native-type="submit" :disabled="applying">搜索</el-button>
    </form>
    <div class="reuse-layout" :class="{ 'with-preview': preview }">
      <div class="reuse-results" :aria-busy="loading">
        <div v-if="loading || failure || !options.length" class="reuse-state">
          <el-icon v-if="loading" class="reuse-state-icon is-loading" aria-hidden="true"><Loading /></el-icon>
          <el-icon v-else class="reuse-state-icon" aria-hidden="true"><Document /></el-icon>
          <div class="reuse-state-copy" role="status">
            <strong v-if="loading">正在加载上一版反馈…</strong>
            <template v-else-if="failure === 'missing'">
              <strong>当前事项已不可用</strong>
              <p>请关闭弹窗并刷新反馈页。</p>
            </template>
            <strong v-else-if="failure === 'forbidden'">当前账号无权复用该事项的反馈</strong>
            <strong v-else-if="failure === 'retry'">暂时无法加载上一版反馈</strong>
            <template v-else-if="appliedKeyword">
              <strong>没有匹配的反馈</strong>
              <p>可更换关键词，或查看上一版的全部反馈。</p>
            </template>
            <strong v-else>上一版暂无可复用的反馈</strong>
          </div>
          <el-button v-if="!loading && failure === 'retry'" link type="primary" @click="search(appliedKeyword)">
            重试
          </el-button>
          <el-button v-else-if="!loading && !failure && appliedKeyword" link type="primary"
            @click="keyword = ''; search('')">查看全部反馈</el-button>
        </div>
        <template v-else>
          <div v-for="{ option, attachmentUrl, feedback } in candidates" :key="optionKey(option)" class="reuse-row"
            :class="{ 'is-selected': selected.has(optionKey(option)) }">
            <button type="button" class="reuse-option" :aria-pressed="selected.has(optionKey(option))"
              :disabled="applying" @click="toggle(option)">
              <span class="reuse-check" aria-hidden="true">{{ selected.has(optionKey(option)) ? '✓' : '' }}</span>
              <span class="reuse-content">
                <span class="reuse-source">
                  <span class="reuse-page">P{{ option.source.pageNo }}</span>
                  <span>{{ option.source.originalTitle?.trim() ? feedbackPageTitle(option.source.originalTitle) : '原始标题不可用' }}</span>
                </span>
                <span v-if="feedback.html" class="reuse-rich" v-html="feedback.html" />
                <img v-for="name in feedback.files" :key="name" class="reuse-image"
                  :src="attachmentUrl(name)" alt="反馈截图" loading="lazy" />
              </span>
            </button>
            <el-button class="reuse-preview-link" link type="primary" @click="preview = option.source">
              查看 PPT 原页
            </el-button>
          </div>
        </template>
      </div>
      <aside v-if="preview" class="reuse-preview" aria-label="上一版 PPT 原页">
        <div class="reuse-preview-header">
          <strong>上一版 PPT 原页</strong>
          <el-button link type="primary" @click="preview = undefined">收起</el-button>
        </div>
        <PptSlideViewer :key="preview.findingId" :page-no="preview.pageNo" wide
          :request-url="feedbackReusePreviewUrl(findingId, preview.findingId)" />
      </aside>
    </div>
    <el-alert v-if="applyError" class="reuse-error" :title="applyError" type="error" :closable="false" />
    <template #footer>
      <div class="reuse-footer">
        <span v-if="selected.size" role="status">已选 {{ selected.size }} 条</span>
        <div class="reuse-actions">
          <el-button @click="emit('close')">{{ unavailable ? '关闭' : '取消' }}</el-button>
          <el-button v-if="!unavailable" type="primary" :loading="applying" :disabled="!selected.size || loading || !!failure"
            @click="useSelected()">
            确认
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
  <el-dialog v-model="confirming" title="确认替换" append-to-body destroy-on-close align-center
    width="min(400px, calc(100vw - 32px))" :close-on-click-modal="false">
    确认后将替换当前内容。
    <template #footer>
      <el-button @click="confirming = false">取消</el-button>
      <el-button type="primary" @click="useSelected(true)">确认替换</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.ppt-feedback-reuse-dialog) {
  --el-dialog-padding-primary: clamp(16px, 3vw, 24px);
  --el-dialog-border-radius: 12px;
}
:global(.ppt-feedback-reuse-dialog .el-dialog__title) { font-weight: 600; color: #172b49; }
:global(.ppt-feedback-reuse-dialog .el-dialog__footer) {
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid #e7edf5;
}
.reuse-results { display: grid; gap: 8px; max-height: 52vh; overflow: auto; padding: 3px; margin: -3px; }
.reuse-state {
  display: grid;
  justify-items: center;
  align-content: center;
  gap: 8px;
  min-height: 166px;
  padding: 16px;
  border: 1px solid #e7edf5;
  border-radius: 8px;
  background: #f7f9fc;
  text-align: center;
}
.reuse-state-icon {
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: #eaf0f8;
  color: #45648a;
  font-size: 19px;
}
.reuse-state-copy strong { color: #263a54; font-size: 15px; }
.reuse-state-copy p { margin: 5px 0 0; color: #52627a; line-height: 1.5; }
.reuse-option {
  display: grid; grid-template-columns: 18px minmax(0, 1fr); align-items: start;
  gap: 10px; width: 100%; min-width: 0; padding: 12px 14px 6px;
  text-align: left; background: transparent; color: #263a54; border: 0;
  border-radius: 8px; cursor: pointer; font: inherit;
}
.reuse-option:focus-visible { outline: 2px solid #3268bd; outline-offset: -2px; }
.reuse-check {
  display: grid; place-items: center; width: 16px; height: 16px; margin-top: 2px;
  border: 1px solid #899bb1; border-radius: 4px; background: white; font-size: 12px; line-height: 1;
}
.is-selected .reuse-check { background: #225ac4; border-color: #225ac4; color: white; }
.reuse-content { display: grid; gap: 8px; min-width: 0; }
.reuse-source { display: flex; align-items: baseline; gap: 8px; color: #475d78; overflow-wrap: anywhere; }
.reuse-page { flex: none; color: #2451af; font-weight: 600; }
.reuse-rich { display: block; white-space: pre-wrap; overflow-wrap: anywhere; overflow-x: auto; line-height: 1.55; }
.reuse-rich :deep(img), .reuse-image { display: block; max-width: 100%; max-height: 200px; object-fit: contain; }
.reuse-rich :deep(table) { border-collapse: collapse; }
.reuse-rich :deep(th), .reuse-rich :deep(td) { border: 1px solid #dce5f1; padding: 4px 7px; }
.reuse-footer { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
.reuse-footer > span { margin-right: auto; color: #52627a; text-align: left; }
.reuse-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; }
.reuse-actions > .el-button + .el-button { margin-left: 0; }
.reuse-error { margin-top: 12px; }
.reuse-search { display: flex; gap: 8px; margin-bottom: 14px; }
.reuse-search > .el-input { min-width: 0; }
.reuse-layout { display: grid; align-items: start; min-width: 0; }
.reuse-layout.with-preview { grid-template-columns: minmax(0, 1fr) minmax(0, 1.2fr); gap: 16px; }
.reuse-row { display: grid; border: 1px solid #e0e7f0; border-radius: 8px; }
.reuse-row:hover { border-color: #b5c7df; }
.reuse-row.is-selected { background: #f0f6ff; border-color: #86a8df; }
.reuse-preview-link { justify-self: end; margin: 0 14px 10px; }
.reuse-preview {
  display: grid; align-content: start; min-width: 0; gap: 10px; max-height: 52vh; overflow: auto;
  padding: 12px; border: 1px solid #e0e7f0; border-radius: 8px; background: #f7f9fc;
}
.reuse-preview-header { display: flex; align-items: center; justify-content: space-between; gap: 8px; color: #263a54; }
@media (max-width: 680px) {
  .reuse-layout.with-preview { grid-template-columns: minmax(0, 1fr); gap: 8px; }
  .with-preview .reuse-results, .reuse-preview { max-height: 29vh; }
}
</style>
