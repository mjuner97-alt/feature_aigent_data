<script setup lang="ts">
import { computed, ref } from 'vue';

const props = withDefaults(defineProps<{
  people: { userId: string; name: string }[];
  title: string;
  emptyText?: string;
  tagType?: 'primary' | 'info';
}>(), { emptyText: '未配置', tagType: 'primary' });

const previewLimit = 2;
const detailOpen = ref(false);
const detailKeyword = ref('');
const detailPeople = computed(() => {
  const term = detailKeyword.value.trim().toLowerCase();
  return props.people.filter(({ userId, name }) => userId.toLowerCase().includes(term)
    || (name || userId).toLowerCase().includes(term));
});

function personLabel({ userId, name }: { userId: string; name: string }) {
  return name && name !== userId ? `${name}（${userId}）` : userId;
}

function showPeople() {
  detailKeyword.value = '';
  detailOpen.value = true;
}
</script>

<template>
  <el-config-provider size="default">
    <div v-if="people.length" class="people-preview">
      <el-tag v-for="person in people.slice(0, previewLimit)" :key="person.userId"
        class="person-tag" :type="tagType" :title="personLabel(person)">
        <span class="person-label">{{ personLabel(person) }}</span>
      </el-tag>
      <el-button v-if="people.length > previewLimit" link type="primary"
        :aria-label="`查看${title}全部人员，共 ${people.length} 人`"
        @click="showPeople">查看全部（{{ people.length }}）</el-button>
    </div>
    <span v-else class="muted">{{ emptyText }}</span>
    <el-dialog v-if="people.length > previewLimit" v-model="detailOpen" append-to-body
      width="min(580px, 94vw)" :title="title">
      <div class="people-detail">
        <div class="people-detail-toolbar">
          <span class="muted">共 {{ people.length }} 人</span>
          <el-input v-model="detailKeyword" clearable aria-label="搜索名单" placeholder="搜索姓名或统一认证号" />
        </div>
        <el-table :data="detailPeople" row-key="userId" max-height="min(360px, 45vh)" empty-text="未找到匹配人员">
          <el-table-column label="姓名" min-width="110" show-overflow-tooltip>
            <template #default="{ row }">{{ row.name || row.userId }}</template>
          </el-table-column>
          <el-table-column prop="userId" label="统一认证号" min-width="160" show-overflow-tooltip />
        </el-table>
      </div>
      <template #footer><el-button @click="detailOpen = false">关闭</el-button></template>
    </el-dialog>
  </el-config-provider>
</template>

<style scoped>
.people-preview { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 6px; }
.person-tag { max-width: 100%; min-width: 0; }
.person-tag :deep(.el-tag__content) { min-width: 0; }
.person-label { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.people-detail { display: grid; gap: 12px; }
.people-detail-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.people-detail-toolbar .el-input { width: min(240px, 70%); }
.muted { color: #64748b; }
</style>
