<script setup lang="ts">
/** 在配置表单内编辑并校验忽略规则。 */
import { ref } from 'vue';
import { ElMessage } from 'element-plus';
import type { PptMaterialIgnoreRule } from '../../api/pptAnomaly';

const rules = defineModel<PptMaterialIgnoreRule[]>({ required: true });
defineProps<{ state: 'ready' | 'loading' | 'failed'; readonly?: boolean; emptyText: string; title?: string }>();
const type = ref<PptMaterialIgnoreRule['ruleType']>('KEYWORD');
const value = ref('');

/** 按忽略规则类型清理并校验输入值。 */
function normalizeRuleValue(ruleType: PptMaterialIgnoreRule['ruleType'], value: string) {
  const trimmed = value.trim();
  if (!trimmed) throw new Error('请填写规则值');
  if (ruleType === 'KEYWORD') return trimmed;
  if (!/^\d+$/.test(trimmed) || Number(trimmed) < 1 || Number(trimmed) > 2147483647) {
    throw new Error('章节编号须为正整数');
  }
  return String(Number(trimmed));
}

/** 生成经过校验、可用于提交的当前编辑内容。 */
function prepareSave(draft = rules.value) {
  try {
    const normalized = draft.map(rule => ({ ...rule, ruleValue: normalizeRuleValue(rule.ruleType, rule.ruleValue) }));
    const keys = normalized.map(rule => JSON.stringify([rule.ruleType, rule.ruleValue, rule.ruleScope]));
    if (new Set(keys).size !== keys.length) throw new Error('该忽略规则已存在');
    return normalized;
  } catch (error) {
    ElMessage.warning(error instanceof Error ? error.message : '请检查忽略规则');
  }
}

defineExpose({ prepareSave });

/** 校验当前规则并添加到待保存列表。 */
function addRule() {
  if (!value.value.trim()) return;
  const scope = type.value === 'CHAPTER' ? 'SECTION' : 'PAGE';
  const draft = prepareSave([...rules.value, { ruleType: type.value, ruleValue: value.value, ruleScope: scope, enabled: true }]);
  if (!draft) return;
  rules.value = draft;
  value.value = '';
}
</script>

<template>
  <div class="inline-rules">
    <div class="inline-rule-header">
      <div><strong>{{ title ?? '忽略规则' }}</strong><slot name="description" /></div>
      <slot v-if="state === 'ready'" name="status" />
    </div>
    <slot />
    <div v-if="state === 'ready' && !readonly" class="inline-rule-add">
      <el-select v-model="type" aria-label="规则类型">
        <el-option label="关键字" value="KEYWORD" />
        <el-option label="章节编号" value="CHAPTER" />
      </el-select>
      <el-input v-model="value" :placeholder="type === 'CHAPTER' ? '例如 2 或 3' : '例如 目录'"
        aria-label="新增规则值" maxlength="512" @keydown.enter.prevent="addRule" />
      <el-button type="primary" plain native-type="button" @click="addRule">添加</el-button>
    </div>
    <div v-if="state === 'ready' && rules.length" class="inline-rule-list">
      <div v-for="(rule, index) in rules" :key="index" class="inline-rule-item">
        <el-tag class="inline-rule-type" effect="plain">{{ rule.ruleType === 'CHAPTER' ? '章节编号' : '关键字' }}</el-tag>
        <el-input v-if="!readonly" v-model="rule.ruleValue" aria-label="规则值" maxlength="512" />
        <span v-else class="inline-rule-value">{{ rule.ruleValue }}</span>
        <span v-if="!rule.enabled" class="inline-rule-disabled">已停用</span>
        <el-button v-if="!readonly" link type="danger" native-type="button" @click="rules = rules.filter((_, current) => index !== current)">删除</el-button>
      </div>
    </div>
    <div v-else class="inline-rule-empty">
      {{ state === 'ready' ? emptyText : state === 'loading' ? '正在加载忽略规则…' : '忽略规则加载失败' }}
    </div>
  </div>
</template>

<style scoped>
.inline-rule-header { display: flex; align-items: center; justify-content: space-between; margin: 4px 0 10px; padding-top: 14px; border-top: 1px solid #edf1f7; color: #253858; }
.inline-rule-header > div { display: flex; flex-direction: column; gap: 3px; }
.inline-rule-header :deep(small) { color: #64748b; font-size: 12px; }
.inline-rule-add { display: grid; grid-template-columns: 118px minmax(0, 1fr) auto; gap: 8px; align-items: center; }
.inline-rule-list { display: grid; gap: 6px; margin-top: 10px; max-height: 180px; overflow-y: auto; }
.inline-rule-item { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-height: 34px; padding: 5px 8px; border: 1px solid #e7ecf4; border-radius: 7px; background: #f8faff; }
.inline-rule-type {
  --el-tag-font-size: var(--el-font-size-base);
  --el-tag-border-radius: 8px;
  align-self: stretch;
  height: auto;
  min-height: 24px;
}
.inline-rule-value { flex: 1; min-width: 0; overflow-wrap: anywhere; color: #2f405e; font-size: var(--el-font-size-base); }
.inline-rule-item :deep(.el-input) { flex: 1; min-width: 85px; }
.inline-rule-disabled { color: #7b8799; font-size: 12px; }
.inline-rule-empty { margin-top: 10px; padding: 8px 12px; border: 1px dashed #d8e0ed; border-radius: 8px; color: #64748b; font-size: 12px; text-align: center; background: #fbfcfe; }
@media (max-width: 400px) {
  .inline-rule-add { grid-template-columns: minmax(0, 1fr) auto; }
  .inline-rule-add :deep(.el-select) { grid-column: 1 / -1; }
}
</style>
