<script setup lang="ts">
/** 标题经办人列表，供登录用户查看，系统管理员和产品部人员可维护。 */

import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { RouterLink, useRouter } from 'vue-router';
import { ElMessage } from 'element-plus';
import { Plus } from '@element-plus/icons-vue';
import { listPptTitleHandlers, updatePptTitleHandler, reusePptTitleHandlers, pptAnomalyPermissions, pptConfigErrorMessage, type PptPerson } from '../../api/pptAnomaly';
import { searchSkillUsers, type SkillUserSearchItem } from '../../api/skill';
import PptTitleHandlerReuseDialog from '../../components/ppt/PptTitleHandlerReuseDialog.vue';

const router = useRouter();
const materialType = computed(() => router.currentRoute.value.path === '/ppt-anomaly/keyword-config/title-handlers'
  ? String(window.history.state?.pptMaterialType ?? '') : '');
const title = computed(() => router.currentRoute.value.path === '/ppt-anomaly/keyword-config/title-handlers'
  ? String(window.history.state?.pptHandlerTitle ?? '') : '');
const fromFeedback = computed(() => !!title.value && window.history.state?.pptHandlerFromFeedback === true);
const handlers = ref<PptPerson[]>([]);
const loading = ref(false);
const saving = ref(false);
const ready = ref(false);
const canMaintain = ref(false);
/** 获取全局标题维护权限，用于控制维护入口。 */
onMounted(async () => {
  canMaintain.value = (await pptAnomalyPermissions().catch(() => undefined))?.canManageBoardsAndTitles === true;
});
const error = ref('');
const addOpen = ref(false);
const keyword = ref('');
const results = ref<SkillUserSearchItem[]>([]);
const searched = ref(false);
const searching = ref(false);
const searchError = ref('');
let searchTimer: ReturnType<typeof setTimeout> | undefined;
const handlerIds = computed(() => new Set(handlers.value.map(person => person.userId)));
const reuseOpen = ref(false);
const reuseError = ref('');
/** 打开历史来源选择器并初始化本次复用状态。 */
function openReuse() {
  reuseError.value = '';
  reuseOpen.value = true;
}
/** 将来源标题的经办人追加到当前标题。 */
async function applyReuse(sourceTitle: string) {
  // 列表可查看时仍需单独确认维护权限。
  if (!canMaintain.value || saving.value || !sourceTitle) return;
  const target = title.value;
  saving.value = true;
  reuseError.value = '';
  try {
    const updated = await reusePptTitleHandlers(target, sourceTitle, materialType.value);
    if (title.value !== target) return;
    handlers.value = updated;
    reuseOpen.value = false;
    ElMessage.success('已追加复用经办人，已有人员自动去重');
  } catch (cause) { reuseError.value = pptConfigErrorMessage(cause, '经办人复用失败，请重试。'); }
  finally { saving.value = false; }
}
let searchRequestId = 0;

// 标题变化后读取相应经办人，清理回调阻止旧标题响应覆盖当前页面。
watch(title, async (name, _, onCleanup) => {
  let active = true;
  onCleanup(() => { active = false; });
  ready.value = false;
  loading.value = !!name;
  handlers.value = [];
  addOpen.value = false;
  reuseOpen.value = false;
  error.value = '';
  if (!name) return;
  try {
    const current = await listPptTitleHandlers(name, materialType.value);
    if (!active) return;
    handlers.value = current;
    ready.value = true;
  } catch {
    if (active) error.value = '经办人加载失败，请重新打开此页面。';
  } finally {
    if (active) loading.value = false;
  }
}, { immediate: true });

/** 打开标题经办人新增窗口并清空搜索条件。 */
function openAdd() {
  searchRequestId++;
  keyword.value = '';
  results.value = [];
  searched.value = false;
  searching.value = false;
  searchError.value = '';
  addOpen.value = true;
}

/** 按关键字搜索可添加到当前标题的经办人。 */
async function search() {
  const term = keyword.value.trim();
  if (!term || searching.value) return;
  const id = ++searchRequestId;
  searching.value = true;
  searched.value = true;
  results.value = [];
  searchError.value = '';
  try {
    const matches = await searchSkillUsers(term);
    if (id === searchRequestId) results.value = matches;
  } catch {
    if (id === searchRequestId) searchError.value = '人员搜索失败，请重试。';
  } finally {
    if (id === searchRequestId) searching.value = false;
  }
}

/** 延迟提交搜索输入，合并连续的查询操作。 */
function scheduleSearch() {
  clearTimeout(searchTimer);
  const term = keyword.value.trim();
  if (!term) {
    results.value = [];
    searched.value = false;
    searchError.value = '';
    return;
  }
  searchTimer = setTimeout(() => { void search(); }, 250);
}

onUnmounted(() => clearTimeout(searchTimer));

/** 提交标题经办人的新增或删除操作并刷新列表。 */
async function updateHandler(userId: string, method: 'POST' | 'DELETE') {
  const name = title.value;
  const adding = method === 'POST';
  if (!canMaintain.value || !name || !ready.value || saving.value) return;
  saving.value = true;
  const message = adding ? searchError : error;
  message.value = '';
  try {
    const updated = await updatePptTitleHandler(name, userId, method, materialType.value);
    if (title.value !== name) return;
    handlers.value = updated;
    if (adding) addOpen.value = false;
    ElMessage.success(adding ? '已添加经办人' : '已移除经办人');
  } catch {
    if (title.value === name) message.value = adding ? '添加经办人失败，请重试。' : '移除经办人失败，请重试。';
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <section class="handlers-page" v-loading="loading">
    <header class="handlers-header">
      <div>
        <el-button v-if="fromFeedback" class="back-link" link type="primary" @click="router.back()">返回反馈记录</el-button>
        <RouterLink v-else class="back-link" :to="{ path: '/ppt-anomaly/keyword-config', query: { tab: 'section' } }">返回标题配置</RouterLink>
        <h2>{{ title || '设置经办人' }}</h2>
      </div>
      <div v-if="ready && canMaintain" class="handler-actions">
      <el-button :disabled="saving" @click="openReuse">复用其他标题经办人</el-button>
      <el-button class="add-handler" type="primary" :icon="Plus" :disabled="saving" @click="openAdd">
        新增经办人
      </el-button>
      </div>
    </header>
    <el-alert v-if="error" :title="error" type="warning" :closable="false" />
    <el-table v-if="title" :data="handlers" empty-text="暂无经办人">
      <el-table-column prop="department" label="部门" min-width="150" />
      <el-table-column label="姓名（userID）" min-width="200">
        <template #default="{ row }">{{ row.name }}（{{ row.userId }}）</template>
      </el-table-column>
      <el-table-column v-if="canMaintain" label="操作" width="88">
        <template #default="{ row }">
          <el-button link type="danger" :disabled="saving" @click="updateHandler(row.userId, 'DELETE')">移除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-else description="请从标题配置选择一个标题" />
    <PptTitleHandlerReuseDialog v-model="reuseOpen" :title="title" :material-type="materialType" :existing-ids="handlerIds"
      :saving="saving" :error="reuseError" notice-type="warning" note="将来源标题的经办人追加到当前标题，已有人员自动去重。仅影响后续导入。"
      @apply="applyReuse" @select="reuseError = ''" />
    <el-dialog v-model="addOpen" title="新增经办人" width="min(600px, 94vw)" destroy-on-close
      :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving">
      <form class="person-search" @submit.prevent="search">
        <el-input v-model="keyword" clearable placeholder="输入姓名或 userID" aria-label="搜索经办人" :disabled="saving" @input="scheduleSearch" />
        <el-button type="primary" native-type="submit" :loading="searching" :disabled="saving || !keyword.trim()">搜索</el-button>
      </form>
      <el-alert v-if="searchError" :title="searchError" type="warning" :closable="false" />
      <el-table v-if="searched && (!searchError || results.length)" v-loading="searching || saving" :data="results" row-key="userId" empty-text="未找到匹配的人员">
        <el-table-column prop="department" label="部门" min-width="120" />
        <el-table-column label="姓名（userID）" min-width="165">
          <template #default="{ row }">{{ row.name }}（{{ row.userId }}）</template>
        </el-table-column>
        <el-table-column label="操作" width="88">
          <template #default="{ row }">
            <el-button link type="primary" :disabled="saving || handlerIds.has(row.userId)" @click="updateHandler(row.userId, 'POST')">
              {{ handlerIds.has(row.userId) ? '已添加' : '添加' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer><el-button :disabled="saving" @click="addOpen = false">关闭</el-button></template>
    </el-dialog>
  </section>
</template>

<style scoped>
.handlers-page { padding: clamp(14px, 2vw, 24px); }
.handlers-header { display: flex; justify-content: space-between; align-items: flex-end; gap: 12px; margin-bottom: 16px; }
.handlers-header h2 { margin: 8px 0 0; overflow-wrap: anywhere; }
.back-link { color: #2855c4; font-size: 14px; }
.add-handler { flex-shrink: 0; padding: 0 16px; height: 38px; border-radius: 8px; font-weight: 600; }
.handler-actions { display: flex; gap: 12px; flex-wrap: wrap; align-items: center; }
.person-search { display: flex; gap: 8px; margin-bottom: 12px; }
</style>
