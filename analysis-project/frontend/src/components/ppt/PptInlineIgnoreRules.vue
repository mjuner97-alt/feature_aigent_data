<script setup lang="ts">
import { ref } from 'vue';
import { ElMessage } from 'element-plus';
import type { PptMaterialIgnoreRule } from '../../api/pptAnomaly';

const rules = defineModel<PptMaterialIgnoreRule[]>({ required: true });
defineProps<{ state: 'ready' | 'loading' | 'failed'; readonly?: boolean; editableValues?: boolean; emptyText: string }>();
const type = ref<PptMaterialIgnoreRule['ruleType']>('KEYWORD');
const value = ref('');

function addRule() {
  let ruleValue = value.value.trim();
  if (!ruleValue) return;
  if (type.value === 'CHAPTER') {
    if (!/^\d+$/.test(ruleValue) || Number(ruleValue) < 1 || Number(ruleValue) > 2147483647) {
      ElMessage.warning('章节编号须为正整数');
      return;
    }
    ruleValue = String(Number(ruleValue));
  }
  const scope = type.value === 'CHAPTER' ? 'SECTION' : 'PAGE';
  if (rules.value.some(rule => rule.ruleType === type.value && rule.ruleValue === ruleValue && rule.ruleScope === scope)) {
    ElMessage.warning('该忽略规则已存在');
    return;
  }
  rules.value = [...rules.value, { ruleType: type.value, ruleValue, ruleScope: scope, enabled: true }];
  value.value = '';
}
</script>

<template>
  <div class="inline-rules">
    <div class="inline-rule-header">
      <div><strong>忽略规则</strong><slot name="description" /></div>
      <el-tag v-if="state === 'ready'" size="small" type="info">{{ rules.length }} 条</el-tag>
    </div>
    <slot />
    <div v-if="state === 'ready' && !readonly" class="inline-rule-add">
      <el-select v-model="type" aria-label="规则类型">
        <el-option label="关键字" value="KEYWORD" />
        <el-option label="章节编号" value="CHAPTER" />
      </el-select>
      <el-input v-model="value" :placeholder="type === 'CHAPTER' ? '例如 2 或 3' : '例如 目录'"
        aria-label="新增规则值" maxlength="512" @keydown.enter.prevent="addRule" />
      <el-button type="primary" plain @click="addRule">添加</el-button>
    </div>
    <div v-if="state === 'ready' && rules.length" class="inline-rule-list">
      <div v-for="(rule, index) in rules" :key="index" class="inline-rule-item"
        :class="{ 'editable-rule': !readonly && editableValues }">
        <el-tag size="small" effect="plain">{{ rule.ruleType === 'CHAPTER' ? '章节' : '关键字' }}</el-tag>
        <el-input v-if="!readonly && editableValues" v-model="rule.ruleValue" aria-label="规则值" maxlength="512" />
        <span v-else class="inline-rule-value">{{ rule.ruleValue }}</span>
        <span class="inline-rule-scope">{{ rule.ruleScope === 'SECTION' ? '整个章节' : '当前页' }}</span>
        <el-switch v-if="!readonly && editableValues" v-model="rule.enabled" size="small" :aria-label="`启用规则 ${index + 1}`" />
        <span v-else-if="!rule.enabled" class="inline-rule-scope">已停用</span>
        <el-button v-if="!readonly" link type="danger" @click="rules = rules.filter((_, current) => index !== current)">删除</el-button>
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
.inline-rule-value { flex: 1; min-width: 0; overflow-wrap: anywhere; color: #2f405e; }
.editable-rule :deep(.el-input) { flex: 1 1 120px; min-width: 85px; }
.inline-rule-scope { color: #7b8799; font-size: 12px; }
.inline-rule-empty { margin-top: 10px; padding: 8px 12px; border: 1px dashed #d8e0ed; border-radius: 8px; color: #64748b; font-size: 12px; text-align: center; background: #fbfcfe; }
@media (max-width: 400px) {
  .inline-rule-add { grid-template-columns: minmax(0, 1fr) auto; }
  .inline-rule-add :deep(.el-select) { grid-column: 1 / -1; }
}
</style>
