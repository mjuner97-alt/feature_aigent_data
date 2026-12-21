<script setup lang="ts">
/** PPT 原页预览组件，处理图片加载、失败提示及重试。 */

import { computed, nextTick, ref, watch } from 'vue';
import { FullScreen } from '@element-plus/icons-vue';
import { fetchPptPreviewImage, PptApiError, pptSourceErrorMessage } from '../../api/pptAnomaly';
import type { PptSlide } from '../../types/pptAnomaly';

const props = defineProps<{
  pageNo: number;
  slide?: PptSlide;
  requestUrl?: string;
  unavailable?: boolean;
  plain?: boolean;
  wide?: boolean;
}>();
const enlarged = ref(false);
const enlargeButton = ref<HTMLButtonElement>();
const failure = ref<{ message: string; retryable: boolean }>();
const loaded = ref(false);
const attempt = ref(0);
const fetchedUrl = ref<string>();
const sourceUrl = computed(() => props.slide?.imageUrl);
const previewUrl = computed(() => {
  if (props.requestUrl) return fetchedUrl.value;
  const url = sourceUrl.value;
  if (!url || url.startsWith('blob:')) return url;
  return `${url}${url.includes('?') ? '&' : '?'}attempt=${attempt.value}`;
});
watch([sourceUrl, () => props.requestUrl], () => {
  enlarged.value = false;
  failure.value = undefined;
  loaded.value = false;
  attempt.value = 0;
});
watch([() => props.requestUrl, attempt], async ([url], _, onCleanup) => {
  fetchedUrl.value = undefined;
  if (!url) return;
  const controller = new AbortController();
  let objectUrl: string | undefined;
  onCleanup(() => {
    controller.abort();
    if (objectUrl) URL.revokeObjectURL(objectUrl);
  });
  try {
    const image = await fetchPptPreviewImage(url, controller.signal);
    if (controller.signal.aborted) return;
    objectUrl = URL.createObjectURL(image);
    fetchedUrl.value = objectUrl;
  } catch (error) {
    if (controller.signal.aborted) return;
    failure.value = {
      message: pptSourceErrorMessage(error, '无法连接预览服务，请检查网络后重试'),
      retryable: !(error instanceof PptApiError && (error.status === 403 || error.status === 404)),
    };
  }
}, { immediate: true });
/** 清除预览错误状态并重新请求 PPT 页面图片。 */
function retry() {
  failure.value = undefined;
  loaded.value = false;
  attempt.value++;
}

/** 关闭页面放大预览并清理显示状态。 */
async function closePreview() {
  enlarged.value = false;
  await nextTick();
  enlargeButton.value?.focus({ preventScroll: true });
}
</script>

<template>
  <component :is="plain || wide ? 'div' : 'details'" class="preview" :class="{ plain, wide }" :open="plain || wide ? undefined : true">
    <summary v-if="!plain && !wide">核对 PPT 原页 · P{{ pageNo }}</summary>
    <div class="preview-body">
      <div v-if="failure" class="preview-state" role="status">
        <span>{{ failure.message }}</span>
        <el-button v-if="failure.retryable" link type="primary" @click="retry">重试</el-button>
      </div>
      <p v-else-if="!requestUrl && !sourceUrl" class="preview-state" role="status">{{ unavailable || slide ? '暂无可用预览' : '正在读取预览…' }}</p>
      <template v-else>
        <p v-if="!loaded" class="preview-state" role="status">正在加载预览…</p>
        <img v-if="previewUrl" v-show="loaded" :key="previewUrl" class="preview-image" :src="previewUrl" :alt="`原始 PPT P${pageNo}`"
          @load="loaded = true" @error="failure = { message: '浏览器无法读取预览图片', retryable: true }" @click="enlarged = true" />
        <button v-if="loaded" ref="enlargeButton" type="button" class="preview-link" @click="enlarged = true"
          aria-label="放大查看 PPT 原页">
          <el-icon aria-hidden="true"><FullScreen /></el-icon>
          放大查看
        </button>
        <Teleport v-if="enlarged && previewUrl" to="body">
          <div class="ppt-slide-image-viewer">
            <el-image-viewer :url-list="[previewUrl]" hide-on-click-modal close-on-press-escape
              :scale="0.8" :z-index="5000" @close="closePreview" />
          </div>
        </Teleport>
      </template>
    </div>
  </component>
</template>

<style scoped>
.preview { border: 1px solid #e3e9f2; border-radius: 8px; background: #f8fafc; color: #475467; font-size: 13px; }
summary { padding: 9px 12px; cursor: pointer; }
.preview-body { display: grid; justify-items: start; gap: 8px; padding: 0 12px 12px; }
.preview.plain { border: 0; border-radius: 0; background: transparent; }
.plain .preview-body { padding: 0; }
.preview-body p { margin: 0; }
.preview-link {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 32px;
  padding: 0 12px;
  border: 1px solid #cbdcf8;
  border-radius: 8px;
  background: #edf4ff;
  color: #1757b8;
  font-weight: 600;
  text-decoration: none;
  cursor: pointer;
  font: inherit;
}
.preview-link:hover { background: #dceaff; border-color: #adc8f3; }
.preview-link:focus-visible { outline: 2px solid #1757b8; outline-offset: 2px; }
img { display: block; max-width: 100%; max-height: 160px; object-fit: contain; cursor: zoom-in; }
.preview.wide { border: 0; background: transparent; }
.wide .preview-body {
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: center;
  gap: 6px 12px;
  padding: 0;
}
.wide .preview-link { grid-area: 1 / 2; justify-self: end; min-height: 28px; padding: 0 8px; border-color: transparent; background: transparent; }
.wide .preview-link:hover { background: #e8f0fd; }
.wide .preview-image, .wide .preview-state { grid-column: 1 / -1; width: 100%; }
.wide .preview-image { max-height: min(37vh, 360px); border: 1px solid #dce5f1; border-radius: 7px; background: #f4f7fb; }
.wide .preview-state {
  display: grid; place-items: center; align-content: center;
  min-height: 100px; border: 1px solid #dce5f1; border-radius: 7px;
  padding: 10px; background: #f4f7fb; text-align: center;
}
:global(.ppt-slide-image-viewer .el-image-viewer__canvas) { pointer-events: none; }
:global(.ppt-slide-image-viewer .el-image-viewer__img) { pointer-events: auto; }
:global(.ppt-slide-image-viewer .el-image-viewer__close) { width: 48px; height: 48px; }
</style>
