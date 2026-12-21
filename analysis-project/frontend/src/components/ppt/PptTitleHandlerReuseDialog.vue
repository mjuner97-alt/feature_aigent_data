<script setup lang="ts">
/** 选择可复用经办人的来源标题。 */
import { computed, ref, watch } from 'vue';
import { listPptTitleHandlerSources, listPptTitleHandlers, type PptPerson } from '../../api/pptAnomaly';

const open = defineModel<boolean>({ required: true });
const props = defineProps<{
  title: string;
  materialType?: string;
  sourceHandlersByTitle?: ReadonlyMap<string, PptPerson[]>;
  existingIds: ReadonlySet<string>;
  note: string;
  saving?: boolean;
  error?: string;
  noticeType?: 'warning' | 'error';
}>();
const emit = defineEmits<{ apply: [sourceTitle: string, people: PptPerson[]]; select: [] }>();
const presetTitles = ref<string[]>([]);
const sources = computed(() => {
  const pages = props.sourceHandlersByTitle;
  return [
    ...Array.from(pages?.keys() ?? [], name => ({ name, label: `本次上传 · ${name}`, local: true })),
    ...presetTitles.value.map(name => ({ name, label: pages ? `参数配置 · ${name}` : name, local: false })),
  ];
});
const sourceWarning = ref('');
const keyword = ref('');
function searchSources(value: string) {
  keyword.value = value;
}
function normalizeTitle(value: string) {
  return value.normalize('NFKC').toLowerCase().replace(/[\s·、，,。:：()（）_—-]+/g, '');
}
const visibleSources = computed(() => {
  const terms = keyword.value.trim().split(/\s+/).map(normalizeTitle).filter(Boolean);
  if (!terms.length) return sources.value;
  return sources.value.filter(source => {
    const title = normalizeTitle(source.label);
    return terms.every(term => title.includes(term));
  });
});
const sourceTitle = ref('');
const selectedSource = computed(() => sources.value.find(source => source.label === sourceTitle.value));
const sourceHandlers = ref<PptPerson[]>([]);
const loadingSources = ref(false);
const loadingHandlers = ref(false);
const loadError = ref('');
const newHandlers = computed(() => [...new Map(sourceHandlers.value
  .filter(person => !props.existingIds.has(person.userId))
  .map(person => [person.userId, person])).values()]);

watch([open, () => props.title, () => props.materialType, () => props.sourceHandlersByTitle], async ([active, target, materialType, importedHandlers], _, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  presetTitles.value = [];
  sourceWarning.value = '';
  keyword.value = '';
  sourceTitle.value = '';
  loadError.value = '';
  loadingSources.value = active;
  if (!active) return;
  try {
    const names = await listPptTitleHandlerSources(materialType);
    // 上传草稿与参数配置是独立名单，同名预设也可能刚补充了经办人。
    if (current) presetTitles.value = importedHandlers ? names : names.filter(name => name !== target);
  } catch {
    if (!current) return;
    if (importedHandlers) sourceWarning.value = '参数配置加载失败，当前仅显示本次上传的页面。请重新打开重试。';
    else loadError.value = '来源标题加载失败，请重新打开重试。';
  } finally {
    if (current) loadingSources.value = false;
  }
});

watch([open, selectedSource, () => props.materialType], async ([active, source, materialType], _, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  sourceHandlers.value = [];
  loadingHandlers.value = active && !!source && !source.local;
  if (!active || !source) return;
  loadError.value = '';
  emit('select');
  if (source.local) {
    sourceHandlers.value = props.sourceHandlersByTitle?.get(source.name) ?? [];
    return;
  }
  try {
    const people = await listPptTitleHandlers(source.name, materialType);
    if (current) sourceHandlers.value = people;
  } catch {
    if (current) loadError.value = '来源经办人加载失败，请重新选择标题。';
  } finally {
    if (current) loadingHandlers.value = false;
  }
});
</script>

<template>
  <el-dialog v-model="open" title="复用其他标题经办人" class="ppt-dialog title-handler-reuse-dialog"
    width="min(640px, calc(100vw - 32px))" align-center append-to-body
    :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving">
    <div class="reuse-content">
      <p class="reuse-note">{{ note }}</p>
      <div class="reuse-source">
        <label for="handler-source-title">来源标题</label>
        <el-select id="handler-source-title" v-model="sourceTitle" filterable clearable placeholder="输入标题关键词，多个词用空格分隔"
          :filter-method="searchSources" @visible-change="(visible: boolean) => { if (!visible) searchSources(''); }" @clear="searchSources('')"
          placement="bottom-start" :fallback-placements="['top-start', 'bottom-end', 'top-end']"
          popper-class="ppt-title-handler-source-dropdown" no-match-text="没有匹配的来源标题"
          :disabled="saving" :loading="loadingSources" :no-data-text="keyword ? '没有匹配的来源标题' : '当前材料类型暂无其他已配置经办人的标题'">
          <el-option v-for="source in visibleSources" :key="source.label" :label="source.label" :value="source.label" :title="source.label" />
        </el-select>
      </div>
      <el-alert v-if="sourceWarning" :title="sourceWarning" type="warning" :closable="false" />
      <el-alert v-if="loadError || error" :title="loadError || error" :type="noticeType ?? 'error'" :closable="false" />
      <section v-if="sourceTitle && !loadError" class="reuse-preview" aria-labelledby="handler-preview-title">
        <h3 id="handler-preview-title">经办人预览</h3>
        <el-table v-loading="loadingHandlers" :data="sourceHandlers" empty-text="来源标题暂无经办人">
          <el-table-column prop="department" label="部门" min-width="100" />
          <el-table-column label="姓名（认证号）" min-width="145">
            <template #default="{ row }">{{ row.name }}（{{ row.userId }}）</template>
          </el-table-column>
          <el-table-column label="处理" width="86" align="center">
            <template #default="{ row }">
              <el-tag :type="existingIds.has(row.userId) ? 'info' : 'success'" size="small" round>
                {{ existingIds.has(row.userId) ? '已存在' : '将追加' }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>
      </section>
    </div>
    <template #footer>
      <el-button :disabled="saving" @click="open = false">取消</el-button>
      <el-button type="primary" :loading="saving" :disabled="loadingHandlers || !newHandlers.length"
        @click="selectedSource && emit('apply', selectedSource.name, newHandlers)">
        {{ newHandlers.length ? `追加 ${newHandlers.length} 位经办人` : '追加经办人' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.reuse-content { display: grid; gap: 16px; }
.reuse-note { margin: 0; padding: 10px 12px; border-radius: 8px; background: #f0f5fd; color: #344663; line-height: 1.6; }
.reuse-source { display: grid; gap: 8px; min-width: 0; }
.reuse-source label { color: #243b5d; font-weight: 600; }
.reuse-source :deep(.el-select__wrapper) { min-height: 40px; }
:global(.ppt-title-handler-source-dropdown .el-select-dropdown__wrap) {
  max-height: min(12rem, 35dvh);
}
.reuse-preview { min-width: 0; }
.reuse-preview h3 { margin: 0 0 10px; color: #243b5d; font-size: 14px; font-weight: 600; }
.reuse-preview :deep(.el-table) { border: 1px solid #e3eaf4; border-radius: 8px; }
:global(.title-handler-reuse-dialog .el-dialog__footer) {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 8px;
  padding: 14px var(--ppt-dialog-gutter);
  border-top: 1px solid #e3eaf4;
}
:global(.title-handler-reuse-dialog .el-dialog__footer .el-button + .el-button) { margin-left: 0; }
</style>
