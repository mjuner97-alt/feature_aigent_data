<script setup lang="ts">
/** 材料批次的历史明细链接维护页面。 */

import { computed, ref, watch } from 'vue';
import { useRoute, useRouter, type HistoryState } from 'vue-router';

const route = useRoute();
const router = useRouter();
const batchId = computed(() => route.path === '/ppt-anomaly/detail-links'
  ? Number((router.options.history.state.pptDetailLinkContext as HistoryState | undefined)?.batchId || 0) : 0);
const links = ref<Record<string, unknown>[]>([]);
const alias = ref('');
const targetUrl = ref('');
const pptTitle = ref('');

/** 加载当前页面展示所需的后台数据。 */
async function load(id: number) {
  const response = await fetch(`/api/ppt-anomaly/batches/${id}/detail-links`, {
    headers: { 'X-User-Id': localStorage.getItem('skill-user-id') || 'demo-user' },
  });
  const data = await response.json();
  if (id === batchId.value) links.value = data;
}

/** 保存当前批次的明细链接并刷新列表。 */
async function save() {
  const id = batchId.value;
  if (!id) return;
  await fetch(`/api/ppt-anomaly/batches/${id}/detail-links`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-User-Id': localStorage.getItem('skill-user-id') || 'demo-user' },
    body: JSON.stringify({ aliasName: alias.value, targetUrl: targetUrl.value, pptTitle: pptTitle.value }),
  });
  if (id !== batchId.value) return;
  alias.value = targetUrl.value = pptTitle.value = '';
  await load(id);
}

watch(batchId, id => {
  links.value = [];
  if (id) void load(id);
}, { immediate: true });
</script>
<template><div class="detail-page"><h2>明细链接</h2><div class="form"><input v-model="alias" placeholder="明细别名"><input v-model="targetUrl" placeholder="明细链接地址"><input v-model="pptTitle" placeholder="PPT 标题"><button @click="save">新增</button></div><table><thead><tr><th>别名</th><th>PPT 标题</th><th>链接</th></tr></thead><tbody><tr v-for="link in links" :key="String(link.id)"><td><a :href="String(link.targetUrl)" target="_blank">{{ link.aliasName }}</a></td><td>{{ link.pptTitle }}</td><td>{{ link.aliasName }}</td></tr></tbody></table></div></template>
<style scoped>.detail-page{padding:28px}.form{display:flex;gap:8px;margin:16px 0}.form input{padding:8px;border:1px solid #d0d5dd;border-radius:6px;min-width:220px}.form button{padding:8px 18px;background:#2563eb;color:#fff;border:0;border-radius:6px}table{width:100%;border-collapse:collapse}th,td{padding:10px;border-bottom:1px solid #e6e8ef;text-align:left}</style>
