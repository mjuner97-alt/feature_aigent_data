<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue';
import { feedbackReuseAttachmentUrl, feedbackReuseOptions, feedbackReusePreviewUrl, type PptFeedbackReuseOption } from '../../api/pptAnomaly';
import { unpackFeedback } from './feedbackContent';
import { feedbackPageTitle } from './feedbackPageTitle';
import PptSlideViewer from './PptSlideViewer.vue';

const props = defineProps<{
  findingId: number; findingTitle: string; hasContent: boolean; applying: boolean; applyError: string;
}>();
const emit = defineEmits<{ close: []; use: [PptFeedbackReuseOption[]] }>();
const options = ref<PptFeedbackReuseOption[]>([]);
const selected = ref(new Map<string, PptFeedbackReuseOption>());
const keyword = ref(props.findingTitle?.trim() ? feedbackPageTitle(props.findingTitle) : '');
const appliedKeyword = ref('');
const preview = ref<PptFeedbackReuseOption['source']>();
const loading = ref(true);
const error = ref('');
const confirming = ref(false);
let request: AbortController | undefined;

const candidates = computed(() => options.value.map(option => {
  const attachmentUrl = (name: string) => feedbackReuseAttachmentUrl(props.findingId, option.source.findingId, name);
  return { option, attachmentUrl, feedback: unpackFeedback(option.explanation, attachmentUrl) };
}));

function optionKey(option: PptFeedbackReuseOption) {
  return JSON.stringify([option.source.findingId, option.position]);
}

function toggle(option: PptFeedbackReuseOption) {
  confirming.value = false;
  const key = optionKey(option);
  if (!selected.value.delete(key)) selected.value.set(key, option);
}

async function search(value: string) {
  const initial = !request;
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const query = value.trim();
  loading.value = true;
  error.value = '';
  preview.value = undefined;
  confirming.value = false;
  try {
    const result = await feedbackReuseOptions(props.findingId, query, controller.signal);
    if (controller.signal.aborted) return;
    appliedKeyword.value = query;
    options.value = result;
    if (initial && result.length === 1) selected.value.set(optionKey(result[0]!), result[0]!);
  } catch (failure) {
    if (!controller.signal.aborted) {
      options.value = [];
      error.value = failure instanceof Error ? failure.message : '上一版反馈加载失败';
    }
  } finally {
    if (!controller.signal.aborted) loading.value = false;
  }
}

function useSelected() {
  if (!selected.value.size) return;
  if (props.hasContent && !confirming.value) {
    confirming.value = true;
    return;
  }
  const ordered = [...selected.value.values()].sort((a, b) =>
    a.source.pageNo - b.source.pageNo || a.source.findingId - b.source.findingId || a.position - b.position);
  emit('use', ordered);
}

onMounted(() => void search(keyword.value));
onBeforeUnmount(() => request?.abort());
</script>

<template>
  <el-dialog :model-value="true" title="复用上一版反馈" class="ppt-feedback-reuse-dialog"
    append-to-body destroy-on-close align-center width="min(1020px, calc(100vw - 32px))"
    :close-on-click-modal="false" @close="emit('close')">
    <form class="reuse-search" @submit.prevent="search(keyword)">
      <el-input v-model="keyword" placeholder="搜索上一版反馈标题" aria-label="搜索上一版反馈标题"
        clearable :disabled="applying" @clear="search('')" />
      <el-button native-type="submit" :disabled="applying">搜索</el-button>
    </form>
    <div class="reuse-layout" :class="{ 'with-preview': preview }">
      <div class="reuse-results" :aria-busy="loading">
        <el-alert v-if="error" :title="error" type="error" :closable="false" />
        <p v-else-if="loading" class="reuse-status" role="status">正在加载上一版反馈…</p>
        <p v-else-if="!options.length" class="reuse-status" role="status">
          {{ appliedKeyword ? '没有匹配的反馈，可更换标题或清空搜索' : '上一版暂无可复用的反馈' }}
        </p>
        <template v-else>
          <div v-for="({ option, attachmentUrl, feedback }, index) in candidates" :key="optionKey(option)" class="reuse-row">
            <button type="button" class="reuse-option" :aria-pressed="selected.has(optionKey(option))"
              :disabled="applying" @click="toggle(option)">
              <span class="reuse-check" aria-hidden="true">{{ selected.has(optionKey(option)) ? '✓' : '' }}</span>
              <span class="reuse-number">{{ index + 1 }}.</span>
              <span class="reuse-content">
                <span v-if="feedback.html" class="reuse-rich" v-html="feedback.html" />
                <img v-for="name in feedback.files" :key="name" class="reuse-image"
                  :src="attachmentUrl(name)" alt="反馈截图" loading="lazy" />
              </span>
            </button>
            <button type="button" class="reuse-preview-link" @click="preview = option.source">查看 PPT 原页</button>
          </div>
        </template>
      </div>
      <aside v-if="preview" class="reuse-preview" aria-label="上一版 PPT 原页">
        <el-button link type="primary" @click="preview = undefined">收起原页</el-button>
        <PptSlideViewer :key="preview.findingId" :page-no="preview.pageNo" wide
          :image-url="feedbackReusePreviewUrl(findingId, preview.findingId)" />
      </aside>
    </div>
    <el-alert v-if="applyError" class="reuse-error" :title="applyError" type="error" :closable="false" />
    <template #footer>
      <div class="reuse-footer">
        <span v-if="confirming" role="status">当前已有内容，确认后将替换草稿。</span>
        <span v-else-if="selected.size" role="status">已选 {{ selected.size }} 条</span>
        <el-button @click="emit('close')">取消</el-button>
        <el-button type="primary" :loading="applying" :disabled="!selected.size || loading" @click="useSelected">
          {{ confirming ? '确认替换' : '确认' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.reuse-results { display: grid; gap: 8px; max-height: 60vh; overflow: auto; padding: 2px; }
.reuse-status { margin: 0; padding: 16px 10px; color: #64758b; text-align: center; }
.reuse-option {
  display: grid; grid-template-columns: 16px max-content minmax(0, 1fr); align-items: start;
  gap: 10px; width: 100%; min-width: 0; padding: 10px 12px;
  text-align: left; background: white; color: #263a54; border: 1px solid #e3e9f2;
  border-radius: 7px; cursor: pointer; font: inherit;
}
.reuse-option:hover { background: #f5f8fd; }
.reuse-option[aria-pressed="true"] { background: #edf4ff; border-color: #8cb0ed; }
.reuse-check {
  display: grid; place-items: center; width: 16px; height: 16px; margin-top: 2px;
  border: 1px solid #899bb1; border-radius: 4px; background: white; font-size: 12px; line-height: 1;
}
.reuse-option[aria-pressed="true"] .reuse-check { background: #225ac4; border-color: #225ac4; color: white; }
.reuse-number { font-variant-numeric: tabular-nums; }
.reuse-content { display: grid; gap: 8px; min-width: 0; }
.reuse-rich { display: block; white-space: pre-wrap; overflow-wrap: anywhere; overflow-x: auto; }
.reuse-rich :deep(img), .reuse-image { display: block; max-width: 100%; max-height: 200px; object-fit: contain; }
.reuse-rich :deep(table) { border-collapse: collapse; }
.reuse-rich :deep(th), .reuse-rich :deep(td) { border: 1px solid #dce5f1; padding: 4px 7px; }
.reuse-footer { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
.reuse-footer span { margin-right: auto; }
.reuse-error { margin-top: 12px; }
.reuse-search { display: flex; gap: 8px; margin-bottom: 12px; }
.reuse-layout { display: grid; min-width: 0; }
.reuse-layout.with-preview { grid-template-columns: minmax(260px, 1fr) minmax(0, 1.2fr); gap: 16px; }
.reuse-row { display: grid; gap: 4px; }
.reuse-preview-link {
  justify-self: end; padding: 2px 8px; border: 0; background: transparent;
  color: #2451af; cursor: pointer; font: inherit; font-size: 13px;
}
.reuse-preview-link:hover { text-decoration: underline; }
.reuse-preview { display: grid; align-content: start; min-width: 0; gap: 6px; max-height: 60vh; overflow: auto; }
.reuse-preview > :first-child { justify-self: end; }
@media (max-width: 650px) {
  .reuse-layout.with-preview { grid-template-columns: minmax(0, 1fr); gap: 8px; }
  .with-preview .reuse-results { max-height: 32vh; }
  .reuse-preview { max-height: 36vh; }
}
</style>
