<script setup lang="ts">
/** 搜索历史反馈来源并选择可复用的内容。 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { Document, Loading, Search, View } from '@element-plus/icons-vue';
import {
  feedbackReuseAttachmentUrl, feedbackReuseOptions, feedbackReusePreviewUrl, PptApiError,
  feedbackReuseHistory, type PptFeedbackReuseOption, type PptFeedbackReuseVersion,
} from '../../api/pptAnomaly';
import { unpackFeedback } from './feedbackContent';
import { feedbackPageTitle } from './feedbackPageTitle';
import PptSlideViewer from './PptSlideViewer.vue';

const props = defineProps<{
  findingId: number; originalTitle?: string; hasContent: boolean; applying: boolean; applyError: string;
}>();
const emit = defineEmits<{ close: []; use: [PptFeedbackReuseOption[]] }>();
const options = ref<PptFeedbackReuseOption[]>([]);
const versions = ref<PptFeedbackReuseVersion[]>([]);
const versionId = ref<number>();
const scope = ref<'mine' | 'all'>('mine');
const mine = computed(() => options.value.filter(option => option.mine));
const scopes = computed(() => [
  { value: 'mine', label: `我的 (${mine.value.length})` },
  { value: 'all', label: `全部 (${options.value.length})` },
]);
const visibleOptions = computed(() => scope.value === 'mine' ? mine.value : options.value);
const selected = ref(new Map<string, PptFeedbackReuseOption>());
const keyword = ref(props.originalTitle?.trim() ? feedbackPageTitle(props.originalTitle) : '');
const appliedKeyword = ref('');
const preview = ref<PptFeedbackReuseOption['source']>();
const loading = ref(true);
const failure = ref<'missing' | 'forbidden' | 'retry'>();
const unavailable = computed(() => failure.value === 'missing' || failure.value === 'forbidden');
const confirming = ref(false);
let request: AbortController | undefined;

// 切回“我的”时移除不可见的他人反馈，避免确认时一并写入。
watch(scope, value => {
  preview.value = undefined;
  if (value === 'mine') {
    for (const [key, option] of selected.value) {
      if (!option.mine) selected.value.delete(key);
    }
  }
});

const candidates = computed(() => visibleOptions.value.map(option => {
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

/** 切换来源时保留搜索关键词和本人筛选，清除上一个版本的选择和预览。 */
function switchVersion(id: number) {
  if (id === versionId.value || props.applying) return;
  versionId.value = id;
  selected.value.clear();
  options.value = [];
  confirming.value = false;
  void search(keyword.value);
}

/** 执行当前筛选条件下的查询。 */
async function search(value: string) {
  const initial = versionId.value === undefined;
  request?.abort();
  const controller = new AbortController();
  request = controller;
  const query = value.trim();
  loading.value = true;
  appliedKeyword.value = query;
  failure.value = undefined;
  preview.value = undefined;
  try {
    if (versionId.value === undefined) {
      const history = await feedbackReuseHistory(props.findingId, query, controller.signal);
      if (controller.signal.aborted) return;
      versions.value = history.versions;
      versionId.value = history.versions[0]?.id;
      options.value = history.options;
    } else {
      const result = await feedbackReuseOptions(props.findingId, query, controller.signal, versionId.value);
      if (controller.signal.aborted) return;
      options.value = result;
    }
    const [only] = visibleOptions.value;
    if (initial && only && visibleOptions.value.length === 1) selected.value.set(optionKey(only), only);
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
  <el-dialog :model-value="true" title="复用历史反馈" class="ppt-feedback-reuse-dialog"
    append-to-body destroy-on-close align-center
    width="min(960px, calc(100vw - 32px))"
    :close-on-click-modal="false" :close-on-press-escape="!confirming" @close="emit('close')">
    <form v-if="!unavailable" class="reuse-search" role="search" aria-label="搜索历史反馈"
      @submit.prevent="search(keyword)">
      <el-select class="reuse-version" :model-value="versionId" aria-label="历史版本" placeholder="历史版本"
        :disabled="applying || !versions.length" @change="switchVersion">
        <el-option v-for="(version, index) in versions" :key="version.id" :value="version.id"
          :label="['V' + version.versionNo, version.versionName, index === 0 ? '（上一稿）' : ''].filter(Boolean).join(' ')" />
      </el-select>
      <el-segmented v-model="scope" class="reuse-scope" :options="scopes" :disabled="applying" aria-label="反馈人范围" />
      <el-input v-model="keyword" :prefix-icon="Search" placeholder="按 PPT 原页标题搜索" aria-label="搜索历史反馈标题"
        clearable :disabled="applying" @clear="search('')" />
      <el-button native-type="submit" type="primary" plain :disabled="applying">搜索</el-button>
    </form>
    <div class="reuse-layout" :class="{ 'with-preview': preview }">
      <div :key="scope" class="reuse-results" :aria-busy="loading">
        <div v-if="loading || failure || !visibleOptions.length" class="reuse-state">
          <el-icon v-if="loading" class="reuse-state-icon is-loading" aria-hidden="true"><Loading /></el-icon>
          <el-icon v-else class="reuse-state-icon" aria-hidden="true"><Document /></el-icon>
          <div class="reuse-state-copy" role="status">
            <strong v-if="loading">正在加载历史反馈…</strong>
            <template v-else-if="failure === 'missing'">
              <strong>当前事项已不可用</strong>
              <p>请关闭弹窗并刷新反馈页。</p>
            </template>
            <strong v-else-if="failure === 'forbidden'">当前账号无权复用该事项的反馈</strong>
            <strong v-else-if="failure === 'retry'">暂时无法加载历史反馈</strong>
            <strong v-else-if="!versions.length">当前批次暂无更早的已识别稿件</strong>
            <template v-else-if="scope === 'mine' && options.length">
              <strong>暂无我的反馈</strong>
              <p>切换到“全部”可查看同部门其他人的反馈。</p>
            </template>
            <template v-else-if="appliedKeyword">
              <strong>没有匹配的反馈</strong>
              <p>可更换关键词、清除搜索条件或切换历史版本。</p>
            </template>
            <strong v-else>该版本暂无可复用的反馈</strong>
          </div>
          <el-button v-if="!loading && failure === 'retry'" link type="primary" @click="search(appliedKeyword)">
            重试
          </el-button>
          <el-button v-else-if="!loading && !failure && options.length" link type="primary"
            @click="scope = 'all'">查看全部反馈</el-button>
          <el-button v-else-if="!loading && !failure && versions.length && appliedKeyword" link type="primary"
            @click="keyword = ''; search('')">清除搜索条件</el-button>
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
                <span class="reuse-field">
                  <span class="reuse-label">反馈人：</span>
                  <span>{{ option.authorName }}<span v-if="option.mine" class="reuse-me">我</span></span>
                </span>
                <span class="reuse-field">
                  <span class="reuse-label">反馈内容：</span>
                  <span class="reuse-body">
                    <span v-if="feedback.html" class="reuse-rich" v-html="feedback.html" />
                    <img v-for="name in feedback.files" :key="name" class="reuse-image"
                      :src="attachmentUrl(name)" alt="反馈截图" loading="lazy" />
                  </span>
                </span>
              </span>
            </button>
            <el-button class="reuse-preview-link" :icon="View" link type="primary" @click="preview = option.source">
              查看 PPT 原页
            </el-button>
          </div>
        </template>
      </div>
      <aside v-if="preview" class="reuse-preview" aria-label="历史版本 PPT 原页">
        <div class="reuse-preview-header">
          <strong>V{{ preview.versionNo }} · PPT 原页</strong>
          <el-button link type="primary" @click="preview = undefined">收起</el-button>
        </div>
        <PptSlideViewer :key="preview.findingId" :page-no="preview.pageNo" wide
          :request-url="feedbackReusePreviewUrl(findingId, preview.findingId)" />
      </aside>
    </div>
    <el-alert v-if="applyError" class="reuse-error" :title="applyError" type="error" :closable="false" />
    <template #footer>
      <div class="reuse-footer">
        <span v-if="!unavailable" role="status">已选 {{ selected.size }} 条</span>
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
.reuse-scope {
  --el-segmented-bg-color: #edf2fa;
  --el-segmented-item-selected-bg-color: #275bc5;
  --el-segmented-color: #475d78;
  --el-border-radius-base: 8px;
  height: 36px;
  font-weight: 500;
}
.reuse-scope :deep(.el-segmented__item) { min-width: 94px; }
/* 切换范围或加载结果时保持弹窗位置稳定，长列表只在内容区滚动。 */
.reuse-layout {
  display: grid; grid-template-columns: minmax(0, 1fr); grid-template-rows: minmax(0, 1fr);
  height: min(54dvh, 540px, max(160px, 100dvh - 280px));
}
.reuse-results { display: flex; flex-direction: column; gap: 12px; overflow: auto; }
.reuse-results > * { flex-shrink: 0; }
.reuse-state {
  flex-grow: 1;
  display: grid;
  justify-items: center;
  align-content: center;
  gap: 8px;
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
  gap: 12px; width: 100%; min-width: 0; padding: 16px 18px;
  text-align: left; background: transparent; color: #263a54; border: 0;
  border-radius: 8px; cursor: pointer; font: inherit;
}
.reuse-option:focus-visible { outline: 2px solid #3268bd; outline-offset: -2px; }
.reuse-check {
  display: grid; place-items: center; width: 16px; height: 16px; margin-top: 2px;
  border: 1px solid #899bb1; border-radius: 4px; background: white; font-size: 12px; line-height: 1;
}
.is-selected .reuse-check { background: #225ac4; border-color: #225ac4; color: white; }
.reuse-content { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; min-width: 0; }
.reuse-source {
  display: flex; align-items: baseline; gap: 10px; color: #172b49; overflow-wrap: anywhere;
  font-size: 15px; font-weight: 600; line-height: 22px; margin: 0 116px 4px 0;
}
.reuse-page { flex: none; color: #2451af; background: #e6efff; padding: 0 8px; border-radius: 5px; font-size: 13px; }
.reuse-field { display: grid; grid-template-columns: 5em minmax(0, 1fr); line-height: 1.6; overflow-wrap: anywhere; }
.reuse-label { color: #60728c; }
.reuse-me { color: #2359b9; background: #e6efff; font-size: 12px; margin-left: 8px; padding: 2px 6px; border-radius: 4px; }
.reuse-body { min-width: 0; }
.reuse-rich :deep(> :first-child) { margin-top: 0; }
.reuse-rich :deep(> :last-child) { margin-bottom: 0; }
.reuse-rich { display: block; white-space: pre-wrap; overflow-wrap: anywhere; overflow-x: auto; line-height: 1.55; }
.reuse-rich :deep(img), .reuse-image { display: block; max-width: 100%; max-height: 200px; object-fit: contain; }
.reuse-rich :deep(table) { border-collapse: collapse; }
.reuse-rich :deep(th), .reuse-rich :deep(td) { border: 1px solid #dce5f1; padding: 4px 7px; }
.reuse-footer { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
.reuse-footer > span { margin-right: auto; color: #52627a; text-align: left; }
.reuse-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; }
.reuse-actions > .el-button + .el-button { margin-left: 0; }
.reuse-error { margin-top: 12px; }
.reuse-search { display: grid; grid-template-columns: 184px auto minmax(0, 1fr) auto; gap: 10px; margin-bottom: 18px; }
.reuse-version :deep(.el-select__wrapper) { min-height: 36px; }
.reuse-search > .el-input { min-width: 0; width: min(100%, 420px); justify-self: end; }
.reuse-search > .el-button { height: 36px; }
.reuse-layout.with-preview { grid-template-columns: minmax(0, 1fr) minmax(0, 1.2fr); gap: 16px; }
.reuse-row { position: relative; border: 1px solid #dbe4f0; border-radius: 10px; }
.reuse-row:hover { border-color: #b5c7df; }
.reuse-row.is-selected { background: #f0f6ff; border-color: #86a8df; }
.reuse-row .reuse-preview-link { position: absolute; right: 14px; top: 15px; }
.reuse-preview {
  display: grid; align-content: start; min-width: 0; gap: 10px; overflow: auto;
  padding: 12px; border: 1px solid #e0e7f0; border-radius: 8px; background: #f7f9fc;
}
.reuse-preview-header { display: flex; align-items: center; justify-content: space-between; gap: 8px; color: #263a54; }
@media (max-width: 800px) {
  .reuse-search { grid-template-columns: minmax(0, 1fr) auto; }
  .reuse-version, .reuse-scope { grid-column: 1 / -1; }
  .reuse-search > .el-input { width: 100%; }
  .reuse-layout { height: min(48dvh, max(128px, 100dvh - 330px)); }
}
@media (max-width: 680px) {
  .reuse-layout.with-preview { grid-template-columns: minmax(0, 1fr); grid-template-rows: repeat(2, minmax(0, 1fr)); gap: 8px; }
  .reuse-option { padding: 12px; gap: 8px; }
  .reuse-source { margin-right: 0; }
  .reuse-row .reuse-preview-link { position: static; display: flex; margin: 0 10px 10px auto; }
}
</style>
