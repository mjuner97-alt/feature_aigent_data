<script setup lang="ts">
import { computed, ref, useId, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { listSkillFlowScripts, previewBatchScriptRerun, rerunSkillFlowScripts, type BatchScript, type ScriptRerunScope } from '../api/skillFlow';

const props = defineProps<{
  open: boolean;
  scope: ScriptRerunScope | null;
  available: boolean;
  scopeLabel?: string;
}>();
const emit = defineEmits<{
  (event: 'update:open', open: boolean): void;
  (event: 'submitted', executionIds: number[]): void;
}>();

const scriptFieldId = useId();
const scripts = ref<BatchScript[]>([]);
const selectedIds = ref<string[]>([]);
const loading = ref(false);
const submitting = ref(false);
const error = ref('');
const matches = computed(() => {
  const selected = new Set(selectedIds.value);
  return scripts.value.filter(script => selected.has(script.scriptId));
});
const totalMatchedNodes = computed(() => matches.value.reduce((total, script) => total + script.nodeCount, 0));
const affectedReportIds = computed(() => [...new Set(matches.value.flatMap(script => script.executionIds))]);

watch(() => [props.open, props.scope] as const, async ([open, scope], _previous, onCleanup) => {
  if (!open || !scope) return;
  let current = true;
  onCleanup(() => { current = false; });
  scripts.value = [];
  selectedIds.value = [];
  error.value = '';
  loading.value = true;
  try {
    const result = 'batchId' in scope
      ? (await previewBatchScriptRerun(scope)).scripts
      : await listSkillFlowScripts(scope);
    if (current) scripts.value = result;
  } catch (e) {
    if (current) error.value = e instanceof Error ? e.message : '加载脚本失败';
  } finally {
    if (current) loading.value = false;
  }
}, { immediate: true });

async function submit() {
  const scope = props.scope;
  const nodeCount = totalMatchedNodes.value;
  const executionIds = affectedReportIds.value;
  if (!scope || !props.available || !nodeCount || submitting.value) return;
  submitting.value = true;
  error.value = '';
  try {
    await rerunSkillFlowScripts(scope, selectedIds.value);
    if (scope !== props.scope || !props.open) return;
    emit('update:open', false);
    emit('submitted', executionIds);
    ElMessage.success(`已提交 ${nodeCount} 个脚本节点重跑，涉及 ${executionIds.length} 份报告`);
  } catch (e) {
    if (scope === props.scope && props.open) error.value = e instanceof Error ? e.message : '按脚本重跑失败';
  } finally {
    submitting.value = false;
  }
}
</script>

<template>
  <el-dialog
    :model-value="open"
    title="重跑脚本节点"
    width="min(520px, calc(100vw - 32px))"
    append-to-body
    :close-on-click-modal="!submitting"
    :close-on-press-escape="!submitting"
    :show-close="!submitting"
    @update:model-value="emit('update:open', $event)"
  >
    <div class="rerun-content">
      <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
      <p v-if="scopeLabel" class="notification-note">{{ scopeLabel }}</p>
      <p v-if="!loading && !error && !scripts.length" class="notification-note" role="status">
        当前范围内没有可选的脚本。
      </p>
      <div class="script-field">
        <label :for="scriptFieldId">脚本 ID</label>
        <el-select
          :id="scriptFieldId"
          v-model="selectedIds"
          class="script-select"
          multiple
          filterable
          clearable
          placeholder="搜索并选择脚本 ID"
          :loading="loading"
          :disabled="submitting || loading || !scripts.length"
          no-data-text="所选执行没有脚本节点"
          no-match-text="没有匹配的脚本 ID"
        >
          <el-option v-for="script in scripts" :key="script.scriptId" :label="script.scriptId" :value="script.scriptId" />
        </el-select>
      </div>
      <p v-if="totalMatchedNodes" class="rerun-impact" role="status">
        共涉及 <strong>{{ affectedReportIds.length }}</strong> 份报告、<strong>{{ totalMatchedNodes }}</strong> 个节点
      </p>
      <p v-if="totalMatchedNodes" class="notification-note">按手动触发重跑节点，完成后重新生成汇总。</p>
    </div>
    <template #footer>
      <el-button :disabled="submitting" @click="emit('update:open', false)">取消</el-button>
      <el-button type="primary" :disabled="!totalMatchedNodes || !available" :loading="submitting" @click="submit">确认</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.rerun-content {
  display: grid;
  gap: 14px;
}

.script-field {
  display: grid;
  gap: 6px;
}

.script-field label {
  color: var(--el-text-color-primary);
  font-size: 14px;
  font-weight: 600;
}

.script-select {
  width: 100%;
}

.rerun-impact {
  margin: 0;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-regular);
  font-size: 14px;
  line-height: 1.5;
}

.rerun-impact strong {
  color: var(--el-text-color-primary);
  font-variant-numeric: tabular-nums;
}

.notification-note {
  margin: 0;
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
</style>
