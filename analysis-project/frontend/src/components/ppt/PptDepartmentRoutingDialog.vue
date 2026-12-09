<script setup lang="ts">
/** 维护指定材料类型与部门的板块归属及经办分派。 */
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import {
  getPptDepartmentRouting, listPptReportDepartments, listPptRoutingBoards, savePptDepartmentRouting,
  searchPptPeople, type PptDepartmentRoutingSettings, type PptPerson,
} from '../../api/pptAnomaly';

const open = defineModel<boolean>({ required: true });
const props = defineProps<{
  materialTypes: string[];
  initialType: string;
  legacyModes: Record<string, string>;
}>();
const emit = defineEmits<{ titles: [materialType: string, department: string] }>();

const materialType = ref('');
const department = ref('');
const departments = ref<string[]>([]);
const boards = ref<{ name: string; sortNo?: number }[]>([]);
const board = ref('');
const settings = ref<PptDepartmentRoutingSettings | null>(null);
const configured = ref(false);
const loading = ref(false);
const saving = ref(false);
const error = ref('');
const directoryError = ref('');
const searching = ref(false);
const people = ref(new Map<string, PptPerson>());
let loadId = 0;
let searchId = 0;

const handlerSource = computed(() => settings.value?.handlerSource);
const invalidBoardHandlerSource = computed(() => handlerSource.value === 'BOARD' && settings.value?.sectionMode !== 'CHAPTER');

const selectedHandlers = computed({
  get() {
    const rule = settings.value;
    if (!rule) return [];
    return handlerSource.value === 'BOARD' ? rule.boardHandlers[board.value] ?? [] : rule.presetHandlers;
  },
  set(ids: string[]) {
    const rule = settings.value;
    if (!rule) return;
    if (handlerSource.value === 'BOARD') {
      rule.boardHandlers = { ...rule.boardHandlers, [board.value]: ids };
    } else {
      rule.presetHandlers = ids;
    }
  },
});
const options = computed(() => [...new Set([...selectedHandlers.value, ...people.value.keys()])]);

function personLabel(id: string) {
  const person = people.value.get(id);
  if (!person) return id;
  const name = person.name === id ? id : `${person.name}（${id}）`;
  return person.department ? `${name} · ${person.department}` : name;
}

/** 读取当前材料类型可用的部门。 */
async function loadDepartments() {
  directoryError.value = '';
  try {
    departments.value = (await listPptReportDepartments()).filter(item => item.editable).map(item => item.name);
    if (departments.value.length === 1) department.value = departments.value[0]!;
  } catch {
    directoryError.value = '部门列表加载失败';
  }
}

watch(open, (visible) => {
  if (!visible) return;
  materialType.value = props.initialType || (props.materialTypes.length === 1 ? props.materialTypes[0]! : '');
  department.value = '';
  departments.value = [];
  void loadDepartments();
});

/** 读取选中材料类型和部门的归属及分派规则。 */
async function loadSettings() {
  const requestId = ++loadId;
  searchId++;
  searching.value = false;
  people.value = new Map();
  settings.value = null;
  boards.value = [];
  error.value = '';
  if (!open.value || !materialType.value || !department.value) { loading.value = false; return; }
  loading.value = true;
  try {
    const [existing, available] = await Promise.all([
      getPptDepartmentRouting(materialType.value, department.value),
      listPptRoutingBoards(materialType.value),
    ]);
    if (requestId !== loadId) return;
    const mode = props.legacyModes[materialType.value] === 'CHAPTER' ? 'CHAPTER'
      : props.legacyModes[materialType.value] === 'NONE' ? 'NONE' : 'TITLE';
    settings.value = existing ?? {
      sectionMode: mode,
      handlerSource: mode === 'NONE' ? 'PRESET' : mode === 'CHAPTER' ? 'BOARD' : 'TITLE',
      presetHandlers: [], boardHandlers: {},
    };
    configured.value = existing !== null;
    boards.value = available;
    board.value = available[0]?.name ?? '';
  } catch (cause) {
    if (requestId === loadId) error.value = cause instanceof Error ? cause.message : '经办人规则加载失败';
  } finally {
    if (requestId === loadId) loading.value = false;
  }
}

watch([open, materialType, department], () => { void loadSettings(); });

/** 切换归属方式并更新相关的分派设置。 */
function changeSectionMode(mode: PptDepartmentRoutingSettings['sectionMode']) {
  if (!settings.value) return;
  settings.value.handlerSource = mode === 'NONE' ? 'PRESET' : mode === 'CHAPTER' ? 'BOARD' : 'TITLE';
}

/** 按输入查询可选人员并更新选择列表。 */
async function searchPeople(query: string) {
  const requestId = ++searchId;
  if (!query.trim()) { searching.value = false; return; }
  searching.value = true;
  try {
    const result = await searchPptPeople(query);
    if (requestId === searchId) {
      const previous = people.value;
      people.value = new Map([
        ...selectedHandlers.value.flatMap(id => previous.has(id) ? [[id, previous.get(id)!] as const] : []),
        ...result.map(person => [person.userId, person] as const),
      ]);
    }
  } catch {
    if (requestId === searchId) ElMessage.warning('人员搜索失败，请重试');
  } finally {
    if (requestId === searchId) searching.value = false;
  }
}

/** 提交表单内容并在成功后通知父页面。 */
async function save(reset = false, openTitles = false) {
  const rule = settings.value;
  if (!rule || saving.value || (!reset && invalidBoardHandlerSource.value)) return;
  saving.value = true;
  error.value = '';
  try {
    await savePptDepartmentRouting(materialType.value, department.value, reset ? undefined : rule);
    ElMessage.success(reset ? '已恢复材料类型默认规则' : '部门经办人规则已保存');
    if (openTitles) emit('titles', materialType.value, department.value);
    open.value = false;
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '保存失败，请重试';
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <el-dialog v-model="open" title="部门经办人规则" append-to-body width="min(600px, 94vw)"
    :close-on-click-modal="false" :before-close="(done: () => void) => { if (!saving) done(); }">
    <el-form label-position="top" :disabled="saving">
      <el-form-item label="材料类型">
        <el-select v-model="materialType" filterable aria-label="材料类型" placeholder="选择材料类型">
          <el-option v-for="name in materialTypes" :key="name" :value="name" :label="name" />
        </el-select>
      </el-form-item>
      <el-form-item label="部门">
        <el-select v-model="department" filterable aria-label="部门" placeholder="选择可维护部门">
          <el-option v-for="name in departments" :key="name" :value="name" :label="name" />
        </el-select>
        <el-button v-if="directoryError" link type="primary" @click="loadDepartments">{{ directoryError }}，重试</el-button>
      </el-form-item>
      <p v-if="loading" role="status">正在加载部门规则…</p>
      <template v-if="settings">
        <el-form-item label="板块归属模式">
          <el-select v-model="settings.sectionMode" aria-label="板块归属模式" @change="changeSectionMode">
            <el-option value="TITLE" label="按标题" />
            <el-option value="CHAPTER" label="按章节" />
            <el-option value="NONE" label="不按板块匹配" />
          </el-select>
          <small v-if="settings.sectionMode === 'CHAPTER' && !boards.some(item => item.sortNo)">
            当前材料类型下尚无板块设置章节序号。
          </small>
        </el-form-item>
        <el-form-item label="经办人兜底方式">
          <el-select v-model="settings.handlerSource" aria-label="经办人兜底方式">
            <el-option value="TITLE" label="标题经办人" />
            <el-option value="BOARD" label="板块经办人" :disabled="settings.sectionMode !== 'CHAPTER'" />
            <el-option value="PRESET" label="预设经办人" />
          </el-select>
          <small v-if="invalidBoardHandlerSource">板块经办人仅适用于按章节归属，请重新选择经办人兜底方式。</small>
          <small v-else>仅在命中本部门且关键字没有可用经办人时使用。</small>
        </el-form-item>
        <el-form-item v-if="settings.handlerSource === 'TITLE'">
          <el-button link type="primary" @click="save(false, true)">
            保存并去标题配置
          </el-button>
        </el-form-item>
        <el-form-item v-if="settings.handlerSource === 'BOARD' && !invalidBoardHandlerSource" label="板块">
          <el-select v-model="board" filterable aria-label="板块" :placeholder="boards.length ? '选择板块' : '当前材料类型暂无板块'">
            <el-option v-for="item in boards" :key="item.name" :value="item.name"
              :label="settings.boardHandlers[item.name]?.length ? `${item.name}（${settings.boardHandlers[item.name]!.length} 人）` : item.name" />
          </el-select>
        </el-form-item>
      </template>
      <el-form-item v-if="settings && (handlerSource === 'PRESET' || (handlerSource === 'BOARD' && !invalidBoardHandlerSource && board))"
        :label="handlerSource === 'PRESET' ? '预设经办人' : '板块经办人'">
        <el-select v-model="selectedHandlers" multiple filterable remote :remote-method="searchPeople" :loading="searching"
          :reserve-keyword="false" aria-label="选择经办人" placeholder="搜索姓名或认证号，可跨部门选择">
          <el-option v-for="id in options" :key="id" :value="id" :label="personLabel(id)" />
        </el-select>
      </el-form-item>
      <el-alert v-if="error" type="warning" :closable="false" :title="error">
        <el-button v-if="!settings" link type="primary" @click="loadSettings">重新加载</el-button>
      </el-alert>
    </el-form>
    <template #footer>
      <el-button v-if="configured && settings" :disabled="saving" @click="save(true)">恢复材料类型默认</el-button>
      <el-button :disabled="saving" @click="open = false">取消</el-button>
      <el-button type="primary" :disabled="!settings || loading || invalidBoardHandlerSource"
        :loading="saving" @click="save()">保存</el-button>
    </template>
  </el-dialog>
</template>

