<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { type PptBoardHandlerPeople, type PptPerson } from '../../api/pptAnomaly';

const open = defineModel<boolean>({ required: true });
const props = defineProps<{
  boards: string[];
  loadPeople: (board: string) => PptBoardHandlerPeople | Promise<PptBoardHandlerPeople>;
  existing: PptBoardHandlerPeople;
  saving?: boolean;
  error?: string;
  note?: string;
}>();
const emit = defineEmits<{ apply: [people: PptBoardHandlerPeople] }>();
const source = ref('');
const groups = ref<PptBoardHandlerPeople>({});
const selected = ref<Record<string, string[]>>({});
const loading = ref(false);
const loadError = ref('');
const selectionCount = computed(() => Object.values(selected.value).flat().length);

function alreadyAdded(department: string, person: PptPerson) {
  return (props.existing[department] ?? []).some(existing => existing.userId === person.userId);
}

watch(open, visible => {
  if (visible) source.value = '';
});
watch([open, source], async ([visible, board], _, onCleanup) => {
  let current = true;
  onCleanup(() => { current = false; });
  groups.value = {};
  selected.value = {};
  loadError.value = '';
  loading.value = visible && !!board;
  if (!loading.value) return;
  try {
    const result = await props.loadPeople(board);
    if (!current) return;
    groups.value = result;
    selected.value = Object.fromEntries(Object.entries(result).map(([department, people]) =>
      [department, people.filter(person => !alreadyAdded(department, person)).map(person => person.userId)]));
  } catch {
    if (current) loadError.value = '板块经办人加载失败，请重新选择来源板块。';
  } finally {
    if (current) loading.value = false;
  }
});

function apply() {
  const people = Object.fromEntries(Object.entries(groups.value).map(([department, members]) =>
    [department, members.filter(person => selected.value[department]?.includes(person.userId) && !alreadyAdded(department, person))])
    .filter(([, members]) => members.length));
  if (Object.keys(people).length) emit('apply', people);
}
</script>

<template>
  <el-dialog v-model="open" title="复用其他板块经办人" width="min(560px, 94vw)" append-to-body
    :close-on-click-modal="false" :show-close="!saving" :close-on-press-escape="!saving">
    <el-form-item label="来源板块">
      <el-select v-model="source" aria-label="来源板块" placeholder="选择来源板块" filterable :disabled="saving">
        <el-option v-for="board in boards" :key="board" :label="board" :value="board" />
      </el-select>
    </el-form-item>
    <div v-if="source" v-loading="loading" class="board-handler-sources">
      <el-alert v-if="loadError || error" :title="loadError || error" type="error" :closable="false" />
      <el-empty v-else-if="!loading && !Object.keys(groups).length" description="该板块暂无可复用的经办人" :image-size="64" />
      <el-form-item v-for="(people, department) in groups" :key="department" :label="department" label-position="top">
        <el-checkbox-group v-model="selected[department]" :disabled="saving">
          <el-checkbox v-for="person in people" :key="person.userId" :value="person.userId"
            :disabled="alreadyAdded(department, person)">
            {{ person.name }}（{{ person.userId }}）{{ alreadyAdded(department, person) ? ' · 已添加' : '' }}
          </el-checkbox>
        </el-checkbox-group>
      </el-form-item>
    </div>
    <p v-if="note">{{ note }}</p>
    <template #footer>
      <el-button :disabled="saving" @click="open = false">取消</el-button>
      <el-button type="primary" :loading="saving" :disabled="loading || !selectionCount" @click="apply">追加所选经办人</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.board-handler-sources { min-height: 48px; max-height: 45vh; overflow: auto; }
</style>
