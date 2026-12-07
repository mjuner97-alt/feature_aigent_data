<script setup lang="ts">
import { computed, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  applyRecipientSync, listRecipientSyncTasks, previewRecipientSync,
  type SyncPreview, type SyncTarget, type SyncTask, type TeamConfigOption,
} from '../api/teamConfig';

const props = defineProps<{ options: TeamConfigOption[]; initialDepartment: string; optionsLoading: boolean }>();
const emit = defineEmits<{ close: [] }>();
const MAX_SELECTED_TASKS = 50;
const department = ref(props.initialDepartment), teamKeyword = ref('');
const teamKeys = ref<string[]>([]);
const taskKeyword = ref(''), taskPage = ref(1), hasMoreTasks = ref(false);
const appliedTaskKeyword = ref('');
const taskRows = ref<SyncTask[]>([]), selectedTasks = ref<SyncTask[]>([]);
const loadingTasks = ref(false), previewing = ref(false), applying = ref(false);
const preview = ref<SyncPreview>(), message = ref('');
let taskRequest = 0;

const teamOptions = computed(() => props.options.flatMap(option => option.stat_group
  ? [{ department: option.dev_dept, team: option.stat_group, key: JSON.stringify([option.dev_dept, option.stat_group]) }]
  : []));
const departments = computed(() => [...new Set(teamOptions.value.map(team => team.department))]);
const visibleTeams = computed(() => {
  const keyword = teamKeyword.value.trim().toLowerCase();
  return teamOptions.value.filter(team => (!department.value || team.department === department.value)
    && (!keyword || `${team.department} ${team.team}`.toLowerCase().includes(keyword)));
});
const selectedTeamKeys = computed(() => new Set(teamKeys.value));
const visibleTeamKeys = computed(() => new Set(visibleTeams.value.map(team => team.key)));
const unselectedVisibleTeams = computed(() => visibleTeams.value.filter(team => !selectedTeamKeys.value.has(team.key)));
const allVisibleTeamsSelected = computed(() => visibleTeams.value.length > 0 && !unselectedVisibleTeams.value.length);
const selectedTeams = computed(() => teamOptions.value.filter(team => selectedTeamKeys.value.has(team.key)));
const selectedTaskIds = computed(() => selectedTasks.value.map(task => task.id));
const selection = computed(() => ({
  teams: selectedTeams.value.map(({ department, team }) => ({ department, team })),
  taskIds: selectedTaskIds.value,
}));
const busy = computed(() => previewing.value || applying.value);

function error(value: unknown) {
  return value instanceof Error ? value.message : '操作失败，请重试';
}

/** 团队范围变化后重新查询关联任务。批量选择也只请求一次。 */
function changeTeams(keys: string[]) {
  teamKeys.value = keys;
  selectedTasks.value = [];
  taskKeyword.value = '';
  void loadTasks(1);
}

function toggleTeam(key: string, checked: boolean) {
  if (busy.value) return;
  changeTeams(checked ? [...teamKeys.value, key] : teamKeys.value.filter(item => item !== key));
}

function toggleVisibleTeams() {
  if (busy.value || props.optionsLoading || !visibleTeams.value.length) return;
  // 只更改当前筛选结果，保留其他部门或搜索条件下已经选中的团队。
  const keys = allVisibleTeamsSelected.value
    ? teamKeys.value.filter(key => !visibleTeamKeys.value.has(key))
    : [...teamKeys.value, ...unselectedVisibleTeams.value.map(team => team.key)];
  changeTeams(keys);
}

function toggleTask(task: SyncTask, checked: boolean) {
  if (busy.value) return;
  selectedTasks.value = checked ? [...selectedTasks.value, task]
    : selectedTasks.value.filter(item => item.id !== task.id);
}

/** 团队切换和任务翻页可能先后返回，只展示最新请求的结果。 */
async function loadTasks(page: number) {
  if (busy.value) return;
  const request = ++taskRequest;
  if (page === 1) appliedTaskKeyword.value = taskKeyword.value.trim();
  message.value = '';
  taskRows.value = [];
  hasMoreTasks.value = false;
  taskPage.value = page;
  loadingTasks.value = selection.value.teams.length > 0;
  if (!loadingTasks.value) return;
  try {
    const result = await listRecipientSyncTasks(selection.value.teams, appliedTaskKeyword.value, page);
    if (request !== taskRequest) return;
    taskRows.value = result.items;
    hasMoreTasks.value = result.hasMore;
  } catch (value) {
    if (request === taskRequest) message.value = error(value);
  } finally {
    if (request === taskRequest) loadingTasks.value = false;
  }
}

async function openPreview(page = 1) {
  if (busy.value || !selectedTasks.value.length) return;
  previewing.value = true;
  message.value = '';
  try {
    preview.value = await previewRecipientSync({ ...selection.value, token: preview.value?.token }, page);
  } catch (value) {
    message.value = error(value);
  } finally {
    previewing.value = false;
  }
}

function back() {
  preview.value = undefined;
  message.value = '';
}

function closeDialog(open: boolean) {
  if (!open && !busy.value) emit('close');
}

async function sync() {
  if (!preview.value || busy.value) return;
  applying.value = true;
  message.value = '';
  try {
    const result = await applyRecipientSync({ ...selection.value, token: preview.value.token });
    ElMessage.success(`已同步 ${result.updated} 个报告对象的通知名单`);
    emit('close');
  } catch (value) {
    message.value = error(value);
  } finally {
    applying.value = false;
  }
}

function person(id: string) {
  const name = preview.value?.names[id];
  return name && name !== id ? `${name}（${id}）` : id;
}

function difference(target: SyncTarget, kind: 'to' | 'cc') {
  const before = target.before[kind], after = target.after[kind];
  const previous = new Set(before), next = new Set(after);
  const added = after.filter(id => !previous.has(id));
  const removed = before.filter(id => !next.has(id));
  if (before.length && !after.length) return `同步后清空 · 移除 ${removed.length} 人`;
  if (added.length || removed.length) return [added.length && `新增 ${added.length} 人`, removed.length && `移除 ${removed.length} 人`].filter(Boolean).join(' · ');
  return JSON.stringify(before) === JSON.stringify(after) ? '无变化' : '顺序调整';
}
</script>

<template>
  <el-dialog :model-value="true" title="同步到团队报告" class="team-recipient-sync-dialog"
    append-to-body :close-on-click-modal="false" :close-on-press-escape="!busy"
    :show-close="!busy" @update:model-value="closeDialog">
    <div class="sync-content" :aria-busy="busy">
      <nav class="sync-steps" aria-label="同步进度">
        <span :class="{ current: !preview }" :aria-current="!preview ? 'step' : undefined">选择团队和任务</span>
        <span aria-hidden="true">›</span>
        <span :class="{ current: preview }" :aria-current="preview ? 'step' : undefined">预览并确认</span>
      </nav>

      <template v-if="!preview">
        <p class="sync-description">将团队配置中已保存的收件人和抄送人应用到所选任务中的对应团队。</p>
        <div class="selection-grid">
          <section class="selection-panel" aria-labelledby="sync-team-label">
            <header>
              <div><h3 id="sync-team-label">选择团队</h3><p>可跨部门选择多个团队</p></div>
              <div class="team-selection-actions">
                <span class="count">已选 {{ selectedTeams.length }}</span>
                <el-button size="small" :type="allVisibleTeamsSelected ? 'default' : 'primary'" plain
                  :disabled="busy || optionsLoading || !visibleTeams.length"
                  @click="toggleVisibleTeams">
                  {{ allVisibleTeamsSelected ? '取消全选筛选结果' : '全选筛选结果' }}
                </el-button>
              </div>
            </header>
            <div class="filters">
              <el-select v-model="department" filterable clearable aria-label="筛选部门" placeholder="全部部门">
                <el-option v-for="name in departments" :key="name" :label="name" :value="name" />
              </el-select>
              <el-input v-model="teamKeyword" clearable aria-label="搜索团队" placeholder="搜索团队" />
            </div>
            <div v-if="selectedTeams.length" class="selected-items" aria-label="已选团队">
              <el-tag v-for="team in selectedTeams" :key="team.key" :closable="!busy" :disable-transitions="true"
                :title="`${team.department} / ${team.team}`" :aria-label="`移除团队 ${team.department} / ${team.team}`"
                @close="toggleTeam(team.key, false)">{{ team.department }} / {{ team.team }}</el-tag>
            </div>
            <div class="choices" v-loading="optionsLoading">
              <label v-for="team in visibleTeams" :key="team.key" class="choice" :class="{ checked: selectedTeamKeys.has(team.key) }">
                <input type="checkbox" :checked="selectedTeamKeys.has(team.key)"
                  :disabled="busy"
                  @change="toggleTeam(team.key, ($event.target as HTMLInputElement).checked)">
                <span><strong>{{ team.team }}</strong><small>{{ team.department }}</small></span>
              </label>
              <p v-if="!visibleTeams.length && !optionsLoading" class="empty-state">没有匹配的团队</p>
            </div>
          </section>

          <section class="selection-panel" aria-labelledby="sync-task-label">
            <header>
              <div><h3 id="sync-task-label">选择任务</h3><p>显示包含所选团队且你有权编辑的任务</p></div>
              <span class="count">已选 {{ selectedTasks.length }}</span>
            </header>
            <div class="filters">
              <el-input v-model="taskKeyword" clearable aria-label="搜索任务" placeholder="搜索任务名称或编码"
                :disabled="!selectedTeams.length || busy" @keyup.enter="loadTasks(1)" @clear="loadTasks(1)" />
              <el-button :disabled="!selectedTeams.length || busy" @click="loadTasks(1)">搜索</el-button>
            </div>
            <div v-if="selectedTasks.length" class="selected-items" aria-label="已选任务">
              <el-tag v-for="task in selectedTasks" :key="task.id" :closable="!busy" :disable-transitions="true"
                :aria-label="`移除任务 ${task.name}`" @close="toggleTask(task, false)">{{ task.name }}</el-tag>
            </div>
            <div class="choices" v-loading="loadingTasks">
              <label v-for="task in taskRows" :key="task.id" class="choice" :class="{ checked: selectedTaskIds.includes(task.id) }">
                <input type="checkbox" :checked="selectedTaskIds.includes(task.id)"
                  :disabled="busy || (selectedTasks.length >= MAX_SELECTED_TASKS && !selectedTaskIds.includes(task.id))"
                  @change="toggleTask(task, ($event.target as HTMLInputElement).checked)">
                <span><strong>{{ task.name }}</strong><small>匹配 {{ task.teamCount }} 个已选团队</small></span>
              </label>
              <p v-if="!taskRows.length && !loadingTasks" class="empty-state">
                {{ selectedTeams.length ? '没有匹配的可编辑任务' : '先选择至少一个团队' }}
              </p>
            </div>
            <div v-if="taskPage > 1 || hasMoreTasks" class="task-pages">
              <el-button size="small" :disabled="taskPage === 1 || loadingTasks || busy" @click="loadTasks(taskPage - 1)">上一页</el-button>
              <span>第 {{ taskPage }} 页</span>
              <el-button size="small" :disabled="!hasMoreTasks || loadingTasks || busy" @click="loadTasks(taskPage + 1)">下一页</el-button>
            </div>
          </section>
        </div>
      </template>

      <template v-else>
        <div class="preview-summary">
          <strong>{{ preview.total }} 个匹配对象 · {{ preview.changed }} 个名单有变化</strong>
          <span>同步从下一次提交批次起生效，已提交批次使用提交时的名单。</span>
        </div>
        <el-alert v-if="preview.clears" class="clear-alert" type="warning" show-icon :closable="false"
          :title="`${preview.clears} 个报告对象的收件人或抄送人将被清空，请核对下方名单。`" />
        <div class="preview-list" :key="preview.page" v-loading="previewing">
          <article v-for="target in preview.targets" :key="`${target.taskId}:${target.teamId}`" class="target">
            <header><div><h3>{{ target.taskName }}</h3><small>{{ target.team.department }} / {{ target.team.team }}</small></div></header>
            <section v-for="kind in (['to', 'cc'] as const)" :key="kind" class="recipient-section">
              <div class="recipient-heading"><strong>{{ kind === 'to' ? '收件人' : '抄送人' }}</strong>
                <span :class="{ 'clear-warning': target.before[kind].length && !target.after[kind].length }">{{ difference(target, kind) }}</span></div>
              <div class="comparison">
                <div v-for="side in (['before', 'after'] as const)" :key="side" class="comparison-side">
                  <small>{{ side === 'before' ? '当前名单' : '同步后名单' }}（{{ target[side][kind].length }}）</small>
                  <div class="people">
                    <span v-for="(id, index) in target[side][kind]" :key="`${id}:${index}`" class="person"
                      :class="{ removed: side === 'before' && !target.after[kind].includes(id), added: side === 'after' && !target.before[kind].includes(id) }">
                      {{ side === 'before' && !target.after[kind].includes(id) ? '− ' : side === 'after' && !target.before[kind].includes(id) ? '+ ' : '' }}{{ person(id) }}
                    </span>
                    <span v-if="!target[side][kind].length" class="empty-list">空名单</span>
                  </div>
                </div>
              </div>
            </section>
          </article>
        </div>
        <el-pagination v-if="preview.total > preview.pageSize" :current-page="preview.page"
          :page-size="preview.pageSize" :total="preview.total" :disabled="busy" layout="prev, pager, next"
          @update:current-page="openPreview" />
      </template>

      <el-alert v-if="message" type="error" show-icon :closable="false" :title="message" />
    </div>

    <template #footer>
      <div class="sync-footer">
        <span>{{ preview ? `将更新 ${preview.changed} 个报告对象` : `已选 ${selectedTeams.length} 个团队、${selectedTasks.length} 个任务` }}</span>
        <el-button :disabled="busy" @click="preview ? back() : emit('close')">{{ preview ? '返回修改' : '取消' }}</el-button>
        <el-button v-if="preview" type="primary" :loading="applying" :disabled="previewing || !preview.changed" @click="sync">确认同步</el-button>
        <el-button v-else type="primary" :loading="previewing" :disabled="!selectedTasks.length || loadingTasks" @click="openPreview()">预览名单差异</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.team-recipient-sync-dialog) {
  --el-dialog-width: min(1180px, calc(100vw - 48px));
  --el-dialog-margin-top: 5vh;
  --el-dialog-padding-primary: 24px;
  --el-dialog-border-radius: 14px;
  padding: 0;
  overflow: hidden;
  box-shadow: 0 20px 70px rgb(21 40 68 / 22%);
}
:global(.team-recipient-sync-dialog .el-dialog__header) {
  margin: 0;
  padding: 20px var(--el-dialog-padding-primary) 16px;
  border-bottom: 1px solid #e7edf5;
  background: linear-gradient(110deg, #f3f8ff, #fff 60%);
}
:global(.team-recipient-sync-dialog .el-dialog__title) { color: #172b45; font-size: 21px; font-weight: 650; }
:global(.team-recipient-sync-dialog .el-dialog__body) { padding: 16px var(--el-dialog-padding-primary); }
:global(.team-recipient-sync-dialog .el-dialog__footer) {
  padding: 13px var(--el-dialog-padding-primary);
  border-top: 1px solid #e7edf5;
  background: #f9fbfe;
}
.sync-content { display: grid; gap: 12px; color: #263950; max-height: calc(90dvh - 130px); overflow: auto; padding: 1px 2px; }
.sync-steps { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; color: #526581; }
.sync-steps span { padding: 5px 10px; }
.sync-steps .current { background: #eaf3ff; color: #1c5eac; border-radius: 7px; font-weight: 650; }
.sync-description { margin: 0; color: #526581; line-height: 1.55; }
.selection-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.selection-panel { display: flex; flex-direction: column; min-width: 0; border: 1px solid #dde7f2; border-radius: 12px; background: #f7faff; padding: 16px; }
.selection-panel > header, .recipient-heading, .sync-footer, .task-pages {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
}
.selection-panel > header { align-items: flex-start; }
.selection-panel > header p { margin: 4px 0 0; color: #526581; font-size: 13px; }
.team-selection-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 6px 8px; }
h3 { margin: 0; color: #172b45; font-size: 16px; line-height: 1.4; overflow-wrap: anywhere; }
.count { padding: 4px 9px; border-radius: 16px; background: #e8f1fd; color: #285b95; white-space: nowrap; font-size: 12px; }
.filters { display: flex; gap: 8px; margin: 12px 0; }
.filters > .el-select { flex: 0 1 44%; min-width: 0; }
.selected-items { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; max-height: 76px; overflow: auto; }
.selected-items :deep(.el-tag) { max-width: 100%; }
.selected-items :deep(.el-tag__content) { overflow: hidden; text-overflow: ellipsis; }
.choices {
  height: clamp(220px, calc(100dvh - 420px), 480px);
  overflow: auto;
  scrollbar-gutter: stable;
  display: grid;
  align-content: start;
  gap: 6px;
}
.choices:has(.empty-state) { align-content: center; }
.choice { display: flex; align-items: center; gap: 11px; padding: 9px 12px; border: 1px solid #e1eaf6; border-radius: 8px; background: white; cursor: pointer; }
.choice:hover, .choice:focus-within { border-color: #8eb8e8; background: #fafdff; }
.choice.checked { background: #eaf3ff; border-color: #afcef5; }
.choice input { margin: 0; width: 15px; height: 15px; flex-shrink: 0; accent-color: #286dc4; }
.choice span { display: grid; gap: 2px; overflow-wrap: anywhere; }
.choice small, .target header small, .task-pages, .sync-footer > span { color: #526581; font-size: 12px; }
.empty-state { margin: 0 12px; padding: 22px 12px; border: 1px dashed #ccdbee; border-radius: 9px; background: #fbfdff; text-align: center; color: #526581; }
.task-pages { margin-top: 10px; justify-content: flex-end; }
.preview-summary { display: grid; gap: 5px; padding: 12px 15px; border-radius: 9px; background: #edf5ff; }
.preview-summary span { color: #395779; font-size: 13px; }
.clear-alert :deep(.el-alert__title) { color: #8d4819; }
.preview-list { display: grid; gap: 12px; max-height: min(52dvh, 600px); overflow: auto; scrollbar-gutter: stable; padding-right: 4px; }
.target { border: 1px solid #dde7f2; border-radius: 10px; padding: 14px 16px; }
.target header { margin-bottom: 10px; }
.recipient-section + .recipient-section { margin-top: 10px; }
.recipient-heading { margin-bottom: 5px; font-size: 13px; }
.recipient-heading span { color: #526581; }
.recipient-heading .clear-warning { color: #94461c; font-weight: 600; }
.comparison { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
.comparison-side { background: #f5f8fc; border-radius: 6px; padding: 8px; }
.comparison-side > small, .empty-list { color: #526581; }
.people { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 4px; }
.person { padding: 3px 6px; border-radius: 4px; background: #e8eef7; font-size: 12px; overflow-wrap: anywhere; }
.person.added { background: #e2f5e9; color: #135a35; }
.person.removed { background: #fce9e7; color: #992e29; }
.sync-footer { justify-content: flex-end; flex-wrap: wrap; }
.sync-footer > span { margin-right: auto; }
.sync-footer :deep(.el-button + .el-button) { margin-left: 0; }
@media (max-width: 680px) {
  :global(.team-recipient-sync-dialog) {
    --el-dialog-width: calc(100vw - 20px);
    --el-dialog-margin-top: 3vh;
    --el-dialog-padding-primary: 14px;
  }
  .selection-grid, .comparison { grid-template-columns: minmax(0, 1fr); }
  .choices { height: clamp(135px, 24dvh, 200px); }
  .selection-panel { padding: 12px; }
}
</style>
