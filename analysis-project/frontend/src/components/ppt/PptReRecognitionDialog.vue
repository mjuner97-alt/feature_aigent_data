<script setup lang="ts">
/** 根据当前规则重新识别材料，在校验预览修订后直接应用差异。 */
import { computed, onBeforeUnmount, ref } from 'vue';
import { CircleCheckFilled, Document, Loading } from '@element-plus/icons-vue';
import { confirmPptReRecognition, previewPptReRecognition, type PptReRecognitionPreview } from '../../api/pptAnomaly';

const props = defineProps<{ versionId: number; versionNo: number; fileName: string }>();
const emit = defineEmits<{ close: []; applied: [PptReRecognitionPreview] }>();
const result = ref<PptReRecognitionPreview>();
const running = ref(false);
const error = ref('');
const reviewCount = computed(() => result.value?.changes.filter(change => change.action === 'REVIEW').length ?? 0);
const appliedCount = computed(() => (result.value?.changes.length ?? 0) - reviewCount.value);
let request: AbortController | undefined;

/** 提交重识别确认并处理返回的识别结果。 */
async function runRecognition() {
  if (request || result.value) return;
  const active = new AbortController();
  request = active;
  running.value = true;
  error.value = '';
  try {
    const preview = await previewPptReRecognition(props.versionId, active.signal);
    if (active.signal.aborted) return;
    if (preview.changes.some(change => change.action !== 'REVIEW')) {
      const applied = await confirmPptReRecognition(props.versionId, preview.revision);
      if (active.signal.aborted) return;
      result.value = applied;
      emit('applied', applied);
    } else {
      result.value = preview;
    }
  } catch (cause) {
    if (!active.signal.aborted) error.value = cause instanceof Error ? cause.message : '重新识别失败，请重试';
  } finally {
    request = undefined;
    running.value = false;
  }
}

onBeforeUnmount(() => request?.abort());
</script>

<template>
  <el-dialog :model-value="true" title="重新识别" class="re-recognition-dialog" align-center append-to-body
    width="min(510px, calc(100vw - 24px))"
    :close-on-click-modal="false" :show-close="!running" :close-on-press-escape="!running"
    @update:model-value="(open: boolean) => { if (!open && !running) emit('close') }">
    <div class="material">
      <Document class="material-icon" aria-hidden="true" />
      <span class="material-name">{{ fileName }}</span>
      <span class="material-version">v{{ versionNo }}</span>
    </div>
    <div v-if="running" class="result-panel" role="status">
      <Loading class="result-icon spinner" aria-hidden="true" />
      <div>
        <h3>正在重新识别，请稍等…</h3>
        <p>正在按当前规则核对材料并应用变更。</p>
      </div>
    </div>
    <el-alert v-else-if="error" class="result-alert" :title="error" type="error" :closable="false" show-icon />
    <div v-else-if="result" class="result-panel success-panel" role="status">
      <CircleCheckFilled class="result-icon" aria-hidden="true" />
      <div>
        <h3>{{ result.changes.length ? '重新识别完成' : '识别结果无变化' }}</h3>
        <p v-if="appliedCount">已应用 {{ appliedCount }} 项变更，保留已有反馈。</p>
        <p v-if="result.unchanged">{{ result.unchanged }} 条事项无变化。</p>
        <p v-if="reviewCount" class="review-note">{{ reviewCount }} 项需人工核对，已保留原处理结果。</p>
        <p v-if="!result.unchanged && !result.changes.length">当前材料没有需处理的识别事项。</p>
      </div>
    </div>
    <div v-else class="confirmation">
      <h3>确认重新识别这份材料？</h3>
      <p>将按当前规则重新识别并更新本版本的自动识别事项。各部门手动新增的事项及已有反馈会保留。</p>
    </div>
    <template #footer>
      <div class="buttons">
        <el-button v-if="running" type="primary" loading disabled>正在识别</el-button>
        <template v-else>
          <el-button :type="result ? 'primary' : 'default'" @click="emit('close')">
            {{ result ? '完成' : error ? '关闭' : '取消' }}
          </el-button>
          <el-button v-if="error" type="primary" @click="runRecognition">重试</el-button>
          <el-button v-else-if="!result" type="primary" @click="runRecognition">确认识别</el-button>
        </template>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.re-recognition-dialog.el-dialog) {
  --el-dialog-padding-primary: clamp(16px, 3vw, 26px);
  --el-dialog-border-radius: 14px;
  display: flex;
  flex-direction: column;
  max-height: calc(100dvh - 24px);
  overflow: hidden;
}
:global(.re-recognition-dialog .el-dialog__title) {
  color: #172b49;
  font-size: 20px;
  font-weight: 700;
}
:global(.re-recognition-dialog .el-dialog__body) {
  min-height: 0;
  padding-top: 0;
  padding-bottom: 0;
  overflow: auto;
  overscroll-behavior: contain;
}
:global(.re-recognition-dialog .el-dialog__footer) {
  border-top: 1px solid #e8edf5;
  padding-block: 14px;
  margin-top: 14px;
}
.material {
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 10px 12px;
  border: 1px solid #e4ebf5;
  border-radius: 8px;
  background: #f7f9fc;
  color: #243b5a;
}
.material-icon { flex: 0 0 17px; width: 17px; height: 17px; color: #45699b; }
.material-name { flex: 1; min-width: 0; font-weight: 600; overflow-wrap: anywhere; }
.material-version {
  flex: none;
  padding: 2px 8px;
  border-radius: 5px;
  background: #eaf1fb;
  color: #28558c;
  font-size: 12px;
  font-weight: 600;
}
.result-panel {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  margin-top: 14px;
  padding: 16px;
  border: 1px solid #cfe0fb;
  border-radius: 10px;
  background: #f0f6ff;
  color: #214c8c;
}
.success-panel { border-color: #cbe7d7; background: #f0faf4; color: #176042; }
.result-icon { flex: 0 0 23px; width: 23px; height: 23px; }
.result-panel h3 { margin: 0; font-size: 16px; line-height: 1.45; }
.result-panel p { margin: 4px 0 0; line-height: 1.5; }
.result-alert { margin-top: 14px; }
.confirmation { margin-top: 16px; color: #243b5a; }
.confirmation h3 { margin: 0; font-size: 16px; line-height: 1.45; }
.confirmation p { margin: 6px 0 0; color: #52627a; line-height: 1.6; }
.spinner { animation: recognize-spin 1s linear infinite; }
@keyframes recognize-spin { to { transform: rotate(360deg); } }
.review-note { color: #73550e; }
.buttons { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: 8px; margin-inline-start: auto; }
.buttons .el-button { margin: 0; }
@media (prefers-reduced-motion: reduce) {
  .spinner { animation: none; }
}
</style>
