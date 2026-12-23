<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { Calendar, Coin } from '@element-plus/icons-vue';
import type { FlowMetricPrecheck } from '../types/skillFlow';

const open = defineModel<boolean>({ required: true });
const props = defineProps<{ name: string; rows: FlowMetricPrecheck[]; loading: boolean; error: string }>();
const readyCount = computed(() => props.rows.filter(row => row.status === 'READY').length);
const selectedMetric = ref<FlowMetricPrecheck | null>(null);
const nodesOpen = ref(false);
const previewLimit = 3;
// 切换流程或关闭主弹窗时，避免继续展示上一次查询的节点。
watch([open, () => props.rows], () => { nodesOpen.value = false; });

function nodeSuffix(item: FlowMetricPrecheck, key: string) {
  const name = item.affectedNodeNames?.[key];
  return typeof name === 'string' && name.trim() && name.trim() !== key ? `（${name.trim()}）` : '';
}

function showNodes(item: FlowMetricPrecheck) {
  selectedMetric.value = item;
  nodesOpen.value = true;
}
</script>

<template>
  <el-dialog v-model="open" class="flow-metric-dialog" width="min(1000px, 94vw)" align-center
    append-to-body :title="name + ' · 依赖数据'">
    <template #header="{ titleId }">
      <div class="heading">
        <span class="symbol"><Coin /></span>
        <h2 :id="titleId">{{ name }} <span>·</span> 依赖数据</h2>
      </div>
    </template>
    <div v-if="loading" class="message" role="status">正在加载依赖指标…</div>
    <div v-else-if="error" class="message error" role="alert">{{ error }}</div>
    <div v-else-if="!rows.length" class="message">该流程没有配置依赖指标</div>
    <template v-else>
      <div class="summary">
        <span class="date"><Calendar />状态日期 {{ rows[0].dataDate || '—' }}</span>
        <div class="counts">
          <span>共 <b>{{ rows.length }}</b> 项</span>
          <span class="ready">已就绪 <b>{{ readyCount }}</b></span>
          <span class="waiting">未就绪 <b>{{ rows.length - readyCount }}</b></span>
        </div>
      </div>
      <div class="table-scroll">
        <table aria-label="依赖指标就绪情况">
          <colgroup><col style="width:25%"><col style="width:108px"><col style="width:184px"><col></colgroup>
          <thead><tr><th>指标</th><th>状态</th><th>就绪时间</th><th>影响节点</th></tr></thead>
          <tbody>
            <tr v-for="item in rows" :key="item.metricId">
              <td>
                <strong>{{ item.metricName || item.metricCode || '指标 #' + item.metricId }}</strong>
                <code v-if="item.metricCode && item.metricName">{{ item.metricCode }}</code>
              </td>
              <td>
                <span class="badge" :class="item.status === 'READY' ? 'ready' : 'waiting'">
                  {{ item.status === 'READY' ? '已就绪' : '未就绪' }}
                </span>
              </td>
              <td>
                <time v-if="item.status === 'READY' && item.readyAt" :datetime="item.readyAt.replace(' ', 'T')">
                  {{ item.readyAt.replace('T', ' ').slice(0, 19) }}
                </time>
                <span v-else class="dash">—</span>
              </td>
              <td>
                <div v-if="item.affectedNodeKeys?.length" class="nodes">
                  <span v-for="key in item.affectedNodeKeys.slice(0, previewLimit)"
                    :key="key" :title="key + nodeSuffix(item, key)"><b>{{ key }}</b>{{ nodeSuffix(item, key) }}</span>
                  <button v-if="item.affectedNodeKeys.length > previewLimit" type="button"
                    aria-haspopup="dialog" @click="showNodes(item)">
                    +{{ item.affectedNodeKeys.length - previewLimit }} 展开
                  </button>
                </div>
                <span v-else class="dash">—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </el-dialog>
  <el-dialog v-model="nodesOpen" class="flow-node-dialog" width="min(520px, 92vw)"
    align-center append-to-body destroy-on-close title="影响节点">
    <template v-if="selectedMetric">
      <div class="node-summary">
        <strong>{{ selectedMetric.metricName || selectedMetric.metricCode || '指标 #' + selectedMetric.metricId }}</strong>
        <span>共 {{ selectedMetric.affectedNodeKeys?.length }} 个节点</span>
      </div>
      <ul class="node-list" tabindex="0" aria-label="全部影响节点">
        <li v-for="key in selectedMetric.affectedNodeKeys" :key="key">
          <code>{{ key }}</code>
          <span>{{ selectedMetric.affectedNodeNames?.[key]?.trim() || '—' }}</span>
        </li>
      </ul>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.el-dialog.flow-metric-dialog) {
  --el-dialog-padding-primary: 24px;
  --el-dialog-border-radius: 14px;
  max-height: 92vh;
  overflow: auto;
}
:global(.flow-metric-dialog .el-dialog__headerbtn) { top: 15px; right: 12px; }
.heading, .summary, .date, .counts, .nodes, .symbol { display: flex; align-items: center; }
.heading { gap: 11px; }
.symbol { flex: none; justify-content: center; background: #eaf2ff; color: #2464d6; width: 36px; height: 36px; border-radius: 10px; }
.symbol svg { width: 22px; }
h2 { margin: 0; font-size: 18px; line-height: 1.5; color: #16263e; font-weight: 600; overflow-wrap: anywhere; }
h2 span { color: #94a3b8; }
.summary { justify-content: space-between; flex-wrap: wrap; gap: 10px; margin-bottom: 15px; color: #576980; font-size: 13px; }
.date { gap: 6px; }
.date svg { width: 16px; }
.counts { gap: 16px; }
.counts b { font-size: 15px; font-variant-numeric: tabular-nums; }
.table-scroll { overflow: auto; max-height: 60vh; border: 1px solid #dfe6ef; border-radius: 10px; }
table { table-layout: fixed; border-spacing: 0; width: 100%; min-width: 720px; font-size: 14px; color: #24354d; }
th, td { text-align: left; padding: 15px 14px; line-height: 1.5; overflow-wrap: anywhere; }
th { position: sticky; top: 0; color: #50617a; background: #f3f6fb; font-size: 13px; padding-block: 11px; font-weight: 600; }
td { border-top: 1px solid #e8edf4; }
tbody tr:hover { background: #fafcff; }
strong { font-weight: 600; }
code { display: block; color: #697c94; font: 12px/1.5 Consolas, monospace; margin-top: 3px; }
.ready { color: #087558; --tint: #e6f7f0; }
.waiting { color: #a05a09; --tint: #fff3db; }
.badge { display: inline-flex; align-items: center; gap: 6px; background: var(--tint); border-radius: 16px; padding: 3px 10px; font-size: 13px; white-space: nowrap; }
.badge::before { content: ''; background: currentColor; width: 6px; height: 6px; border-radius: 50%; }
time { font-size: 13px; font-variant-numeric: tabular-nums; white-space: nowrap; }
.dash { color: #8999ac; }
.nodes { gap: 4px; flex-direction: column; align-items: flex-start; }
.nodes span, .nodes button { border-radius: 5px; padding: 2px 8px; font-size: 13px; line-height: 19px; }
.nodes span {
  box-sizing: border-box;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  background: #f1f5fa;
  color: #26374d;
}
.nodes b { font: 12px Consolas, monospace; color: #50698a; }
.nodes button { border: 0; background: #edf4ff; color: #205bc3; cursor: pointer; }
.nodes button:hover { background: #dbeaff; }
:global(.el-dialog.flow-node-dialog) {
  --el-dialog-padding-primary: 22px;
  --el-dialog-border-radius: 14px;
  max-height: 90vh;
  overflow: auto;
}
:global(.flow-node-dialog .el-dialog__title) { font-weight: 600; color: #16263e; }
.node-summary { display: flex; justify-content: space-between; gap: 12px; align-items: center; margin-bottom: 12px; }
.node-summary strong { color: #26374d; overflow-wrap: anywhere; }
.node-summary span { flex: none; color: #63748a; font-size: 13px; }
.node-list {
  margin: 0;
  padding: 0;
  list-style: none;
  max-height: min(52vh, 420px);
  overflow-y: auto;
  overscroll-behavior: contain;
  border: 1px solid #dfe6ef;
  border-radius: 9px;
}
.node-list li {
  display: grid;
  grid-template-columns: minmax(80px, 26%) 1fr;
  align-items: center;
  gap: 12px;
  padding: 11px 14px;
  overflow-wrap: anywhere;
  color: #26374d;
  line-height: 1.6;
}
.node-list li + li { border-top: 1px solid #e8edf4; }
.node-list code { margin: 0; justify-self: start; background: #edf4ff; color: #2559a8; padding: 3px 8px; border-radius: 5px; }
.message { padding: 44px 0; color: #63748a; text-align: center; }
.error { color: #b42318; }
@media (max-width: 640px) {
  :global(.el-dialog.flow-metric-dialog) { --el-dialog-padding-primary: 14px; }
  :global(.flow-metric-dialog .el-dialog__headerbtn) { top: 6px; right: 4px; }
  .table-scroll { max-height: 55vh; }
}
</style>
