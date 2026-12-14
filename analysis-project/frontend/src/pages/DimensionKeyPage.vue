<script setup lang="ts">
/**
 * 维度键字典 (docs/history/skill-direct-exec-plan.md §9):
 * 内置 11 键只读 (提取走结构化规则); 用户新增键走词表命中提取 (alias contains → value),
 * 供 Skill 配置页 param_mapping 下拉选择。动态键仅当前问题提取, 不跨轮继承。
 * 口语值方案 §3.6 + 我X方案 §8.3: 白名单内置键开放词表编辑;
 * 词表行 type=regex 为正则条目 (alias=正则, value=用途标签), 供我X/角色提取动态配置。
 */
import { computed, onMounted, ref } from 'vue';
import { ElMessage, ElMessageBox } from 'element-plus';
import {
  createDimensionKey,
  deleteDimensionKey,
  listDimensionKeys,
  reloadDimensionKeys,
  updateDimensionKey,
  type DimensionKey,
} from '../api/dimensionKey';
import type { DimensionKeyAlias } from '../types/dimensionKey';
import { isAdmin } from '../utils/auth';
import {
  createDimensionFamily,
  deleteDimensionFamily,
  listDimensionFamilies,
  reloadDimensionFamilies,
  updateDimensionFamily,
  type DimensionFamily,
} from '../api/dimensionFamily';
import { getSignalKeys, saveSignalKeys, type SignalKeysResponse } from '../api/dimensionSignalKeys';
import {
  getResidualStripWords,
  reloadResidualStripWords,
  saveResidualStripWords,
  type StripWordsResponse,
} from '../api/residualStripWords';

/** 词表可维护的白名单内置键 (与后端 DimensionKeyConfigRepository.VOCAB_EDITABLE_BUILTIN_KEYS 同源,
 *  我X方案 §8.3: 8 键 — regex 型条目需页面可编辑, 副作用=同义词词表同步解锁) */
const VOCAB_EDITABLE_BUILTIN_KEYS = [
  'versionPlan', 'vestQuarter', 'deptName',
  'groupName', 'appName', 'productLine', 'perNo', 'perRole',
];

/** regex 型条目的 value 用途标签 (后端 PersonalDimensionResolver/DimensionStateManager 按标签分组编译) */
const REGEX_TAG_HINTS: Record<string, string> = {
  myDept: '命中 → 注入台账部门 (我部)',
  myGroup: '命中 → 注入台账统计组 (我的组)',
  myApp: '命中 → 注入台账应用 (我的应用)',
  myProductLine: '命中 → 注入台账产品线 (我的产品线)',
  myself: '命中 → 触发"我"自身代词解析 (perNo=当前用户)',
  extract: '第一捕获组 = 岗位角色值 (担任...) → 角色字典归一',
  block: '候选维度值命中此正则即拒收 (垃圾代词值屏蔽, 基线条目不可删)',
};

/** 白名单键的 value 分型提示 (后端保存期强校验, 此处仅引导) */
const VALUE_HINTS: Record<string, string> = {
  versionPlan: '版本标准值 (2026年10月份版本 / 2026年10月延后版) 或锚点 (THIS_V / YEAR_V / HALF_V:1|2 / LAST:3V / DELAYED)',
  vestQuarter: '季度标准值 (2026年4季度) 或锚点 THIS_Q / Q_ALL (全季枚举当年1~4季度, 可带年份 Q_ALL@2026)',
  deptName: '部门标准名 (杭州开发一部 / 杭州服务支持部 / 杭州技术部 / 云计算实验室)',
};

/**
 * 内置键结构化规则可提取形态 (不走词表, 代码正则/锚点, 仅展示引导)。
 * 管理员据此了解每个键除词表外还能命中什么口语词 — 这些形态不出现在词表里,
 * 但 param_mapping 传参时同样生效 (与 DimensionStateManager/各 Resolver 同源维护)。
 */
const RULE_HINTS: Record<string, string> = {
  versionPlan: '标准值 2026年10月份版本、2026年10月延后版；口语 202610版本、十月版、4月、2026年10月；锚点 今年以来/全年/各月(YEAR_V)、上半年/下半年(HALF_V:1|2, 可带年份如 25年上半年→HALF_V:1@2025)、近N个版本/近N个月(LAST:{n}V, 按在建最后一版月序前推)、目前/当前/在建版本(THIS_V)、延后版(DELAYED)',
  vestQuarter: '标准值 2026年4季度；口语 Q1、一季度；锚点 当季/在建季度(THIS_Q)、全季 各个季度/四个季度/各季度(Q_ALL, 执行期展开当年1~4季度; 可带年份如 2026年各个季度→Q_ALL@2026; 「近/过去四个季度」不命中)',
  deptName: '标准枚举 杭州开发一部~五部、杭州服务支持部、杭州技术部、云计算实验室；口语缩写 杭一/杭二部/杭开一 自动归一',
  timeRange: '词表封闭词 (本周/上周/今天/下周/近7天/近30天/交付周到投产 等) + 内置正则 (代码 TimeRangeExtractor, 无需配置): '
    + '近N天(含近58天)、截至X日、X日到X日、M月A日到B日、未来X周/下X周、近X周(反问历史/未来)、T-X、R-X、临近交付X周内; '
    + '口径 (2026-10-27 拍板⑦终版): 历史区间含今天、起点不变 — 本周/近一周=today-7~today、近N天=today-N~today、'
    + '近N周=today-7N~today; 上周=日历周(上周一~上周日); 未来X周含今天',
  groupName: '组名结构化识别 (XX组), 指标词表辅助修剪虚词',
  appName: '应用编号 F-xxx',
  productLine: '产品线词表识别',
  itemNo: '需求项编号 I20260208-0005',
  subItemNo: '子需求项编号',
  projectNo: '项目编号 KJ20260114 / KJ99990273-412 / CC99990073-41081-2 (KJ或CC打头+8位数字+可选-字母数字后缀段)',
  perName: '人员名识别',
  perNo: '裸"我"代词 + 我担任/我现任/我所担任 (正则 type=regex, value=myself)',
  perRole: '担任([一-龥]) 提取 (正则 type=regex, value=extract) + 角色字典扫描 (人锚共存)',
};

const admin = isAdmin();
const loading = ref(false);
const saving = ref(false);
const rows = ref<DimensionKey[]>([]);
const keyword = ref('');
const showDisabled = ref(false);

/** 四 Tab 布局 (类似 Skill 配置页): 维度键字典 / 维度家族映射 / 维度信号的动态键白名单 / 残留门通用排除词 */
const activeTab = ref('keys');
const familyLoaded = ref(false);
const signalKeysLoaded = ref(false);
const stripWordsLoaded = ref(false);

/** 维度家族映射 (同级维度消解方案 §3.2, D1 拍板): 词表值 → dim 家族,
 *  追问轮提及维度但无值时按家族删快照参数。family 是代码闭集, 下拉限定。 */
const FAMILY_OPTIONS = [
  { value: 'groupName', label: '组（团队）' },
  { value: 'appName', label: '应用' },
  { value: 'productLine', label: '产品线' },
  { value: 'perName', label: '人名' },
  { value: 'perNo', label: '统一认证号' },
  { value: 'perRole', label: '岗位角色' },
  { value: 'deptName', label: '部门' },
];
const FAMILY_LABELS: Record<string, string> = Object.fromEntries(
  FAMILY_OPTIONS.map(o => [o.value, o.label]));
const familyRows = ref<DimensionFamily[]>([]);
const familyDialogVisible = ref(false);
const familyEditing = ref<DimensionFamily | null>(null);
const familyForm = ref(emptyFamilyForm());
const familySaving = ref(false);

/** 追问信号动态键白名单 (C3): 保存后运行时立即生效 (setFollowupSignalKeys) 并落库跨重启 */
const SIGNAL_KEY_DEFAULTS = ['drillDown', 'dimension', 'timeRange'];
const signalKeysRows = ref<string[]>([]);
const signalKeysSource = ref<string>('default');
const signalKeysSaving = ref(false);

const signalKeyOptions = computed(() => {
  const known = new Set<string>([...SIGNAL_KEY_DEFAULTS, ...signalKeysRows.value]);
  rows.value.forEach(r => known.add(r.key));
  return Array.from(known).map(k => ({ value: k, label: k }));
});

/** 残留门通用排除词 (2026/12/02 第四 Tab): 管理员维护的全局剥离词, 残留门无条件消纳 */
const stripWordsRows = ref<string[]>([]);
const stripWordsSaving = ref(false);

function emptyFamilyForm() {
  return { value: '', families: [] as string[], enabled: true, remark: '' };
}

const dialogVisible = ref(false);
const editing = ref<DimensionKey | null>(null);
const form = ref(emptyForm());
const aliasRows = ref<DimensionKeyAlias[]>([]);

function emptyForm() {
  return { key: '', label: '', enabled: true, remark: '' };
}

/** 词表是否可编辑: 非内置键, 或白名单内置键 (口语值方案 §3.6) */
const canEditAliases = computed(() =>
  !editing.value?.builtin || VOCAB_EDITABLE_BUILTIN_KEYS.includes(editing.value.key));

const valueHint = computed(() =>
  editing.value && VOCAB_EDITABLE_BUILTIN_KEYS.includes(editing.value.key)
    ? VALUE_HINTS[editing.value.key]
    : '');

const filteredRows = computed(() => rows.value.filter(row => {
  const matchKeyword = !keyword.value
    || [row.key, row.label, row.remark || '',
        ...row.aliases.map(a => `${a.alias} ${a.value}`)].join(' ').toLowerCase().includes(keyword.value.toLowerCase());
  const matchEnabled = showDisabled.value || row.enabled;
  return matchKeyword && matchEnabled;
}));

async function load() {
  loading.value = true;
  try {
    rows.value = await listDimensionKeys();
    if (familyLoaded.value) {
      familyRows.value = await listDimensionFamilies();
    }
  } catch (error: any) {
    ElMessage.error(error.message || '加载失败');
  } finally {
    loading.value = false;
  }
}

async function loadFamily() {
  loading.value = true;
  try {
    familyRows.value = await listDimensionFamilies();
    familyLoaded.value = true;
  } catch (error: any) {
    ElMessage.error(error.message || '加载失败');
  } finally {
    loading.value = false;
  }
}

async function loadSignalKeys() {
  loading.value = true;
  try {
    const resp: SignalKeysResponse = await getSignalKeys();
    signalKeysRows.value = resp.keys || [];
    signalKeysSource.value = resp.source || 'default';
    signalKeysLoaded.value = true;
  } catch (error: any) {
    ElMessage.error(error.message || '加载失败');
  } finally {
    loading.value = false;
  }
}

/** element-plus 无 tab-enter 事件, 用 tab-change 做首次懒加载 */
function onTabChange(name: string | number) {
  if (String(name) === 'family' && !familyLoaded.value) loadFamily();
  if (String(name) === 'signalKeys' && !signalKeysLoaded.value) loadSignalKeys();
  if (String(name) === 'stripWords' && !stripWordsLoaded.value) loadStripWords();
}

async function loadStripWords() {
  loading.value = true;
  try {
    const resp: StripWordsResponse = await getResidualStripWords();
    stripWordsRows.value = resp.words || [];
    stripWordsLoaded.value = true;
  } catch (error: any) {
    ElMessage.error(error.message || '加载失败');
  } finally {
    loading.value = false;
  }
}

async function saveStripWords() {
  stripWordsSaving.value = true;
  try {
    const resp = await saveResidualStripWords(stripWordsRows.value);
    stripWordsRows.value = resp.words || [];
    await reloadResidualStripWords().catch(() => undefined);
    ElMessage.success('已保存并立即生效 (TTL 快照已失效, 跨重启持久化)');
  } catch (error: any) {
    ElMessageBox.alert(error.message || '保存失败', '操作失败', { type: 'error' });
  } finally {
    stripWordsSaving.value = false;
  }
}

async function saveSignalKeysSetting() {
  if (!signalKeysRows.value.length) {
    ElMessage.warning('至少保留一个信号键 (默认 drillDown / dimension / timeRange)');
    return;
  }
  signalKeysSaving.value = true;
  try {
    const resp = await saveSignalKeys(signalKeysRows.value);
    signalKeysRows.value = resp.keys || [];
    signalKeysSource.value = resp.source || 'database';
    ElMessage.success('已保存并立即生效 (运行时白名单已更新, 跨重启持久化)');
  } catch (error: any) {
    ElMessageBox.alert(error.message || '保存失败', '操作失败', { type: 'error' });
  } finally {
    signalKeysSaving.value = false;
  }
}

function openFamilyCreate() {
  familyEditing.value = null;
  familyForm.value = emptyFamilyForm();
  familyDialogVisible.value = true;
}

function openFamilyEdit(row: DimensionFamily) {
  familyEditing.value = row;
  familyForm.value = {
    value: row.value,
    families: row.family.split(',').map((f: string) => f.trim()).filter(Boolean),
    enabled: row.enabled,
    remark: row.remark || '',
  };
  familyDialogVisible.value = true;
}

async function saveFamily() {
  if (!familyForm.value.value.trim() || familyForm.value.families.length === 0) {
    ElMessage.warning('词表值 / 家族不能为空');
    return;
  }
  familySaving.value = true;
  try {
    const input = {
      value: familyForm.value.value.trim(),
      family: familyForm.value.families.join(','),
      enabled: familyForm.value.enabled,
      remark: familyForm.value.remark.trim() || null,
    };
    if (familyEditing.value) {
      await updateDimensionFamily(familyEditing.value.id, input);
    } else {
      await createDimensionFamily(input);
    }
    await reloadDimensionFamilies().catch(() => undefined);
    familyDialogVisible.value = false;
    await load();
    ElMessage.success('已保存并刷新解析快照');
  } catch (error: any) {
    ElMessageBox.alert(error.message || '保存失败', '操作失败', { type: 'error' });
  } finally {
    familySaving.value = false;
  }
}

async function toggleFamilyEnabled(row: DimensionFamily) {
  const enabled = !row.enabled;
  try {
    await updateDimensionFamily(row.id, {
      value: row.value,
      family: row.family,
      enabled,
      remark: row.remark,
    });
    await reloadDimensionFamilies().catch(() => undefined);
    await load();
    ElMessage.success(enabled ? '已启用' : '已停用');
  } catch (error: any) {
    ElMessage.error(error.message || '更新失败');
  }
}

async function removeFamily(row: DimensionFamily) {
  try {
    await ElMessageBox.confirm(
      `确认停用家族映射「${row.value} → ${row.family}」? (软删, 停用后该值不再参与消解)`,
      '删除确认',
      { type: 'warning' },
    );
  } catch {
    return;
  }
  try {
    await deleteDimensionFamily(row.id);
    await reloadDimensionFamilies().catch(() => undefined);
    await load();
    ElMessage.success('已删除');
  } catch (error: any) {
    ElMessage.error(error.message || '删除失败');
  }
}

function openCreate() {
  editing.value = null;
  form.value = emptyForm();
  aliasRows.value = [];
  dialogVisible.value = true;
}

function openEdit(row: DimensionKey) {
  editing.value = row;
  form.value = { key: row.key, label: row.label, enabled: row.enabled, remark: row.remark || '' };
  aliasRows.value = row.aliases.map(a => ({ alias: a.alias, value: a.value, type: a.type || null }));
  dialogVisible.value = true;
}

async function save() {
  if (!form.value.key.trim() || !form.value.label.trim()) {
    ElMessage.warning('维度键 / 展示名不能为空');
    return;
  }
  saving.value = true;
  try {
    const input = {
      key: form.value.key.trim(),
      label: form.value.label.trim(),
      aliases: aliasRows.value.filter(a => a.alias.trim() && a.value.trim())
        .map(a => ({
          alias: a.alias.trim(),
          value: a.value.trim(),
          type: a.type === 'regex' ? 'regex' : null,
        })),
      enabled: form.value.enabled,
      remark: form.value.remark.trim() || null,
    };
    if (editing.value) {
      await updateDimensionKey(editing.value.id, input);
    } else {
      await createDimensionKey(input);
    }
    await reloadDimensionKeys().catch(() => undefined);
    dialogVisible.value = false;
    await load();
    ElMessage.success('已保存并刷新解析快照');
  } catch (error: any) {
    ElMessageBox.alert(error.message || '保存失败', '操作失败', { type: 'error' });
  } finally {
    saving.value = false;
  }
}

async function toggleEnabled(row: DimensionKey) {
  const enabled = !row.enabled;
  try {
    await updateDimensionKey(row.id, {
      key: row.key, label: row.label, aliases: row.aliases, enabled, remark: row.remark,
    });
    await reloadDimensionKeys().catch(() => undefined);
    await load();
    ElMessage.success(enabled ? '已启用' : '已停用');
  } catch (error: any) {
    ElMessage.error(error.message || '更新失败');
  }
}

async function remove(row: DimensionKey) {
  try {
    await ElMessageBox.confirm(
      `确认停用并归档维度键「${row.key} (${row.label})」? (软删, 可由管理员在库中重新启用)`,
      '删除确认',
      { type: 'warning' },
    );
  } catch {
    return;
  }
  try {
    await deleteDimensionKey(row.id);
    await reloadDimensionKeys().catch(() => undefined);
    await load();
    ElMessage.success('已删除');
  } catch (error: any) {
    ElMessage.error(error.message || '删除失败');
  }
}

async function refreshSnapshot() {
  try {
    await reloadDimensionKeys();
    ElMessage.success('已立即失效缓存快照 (否则最长等 TTL 5 分钟)');
  } catch (error: any) {
    ElMessage.error(error.message || '刷新失败');
  }
}

onMounted(load);
</script>

<template>
  <div class="page">
    <div class="header">
      <div>
        <h2>维度配置</h2>
        <div class="subtitle">维度键字典 / 维度家族映射 / 追问信号动态键白名单 / 残留门通用排除词</div>
      </div>
    </div>
    <el-tabs v-model="activeTab" @tab-change="onTabChange">
    <el-tab-pane label="维度键字典" name="keys">
    <div class="tab-header">
      <div class="subtitle">Skill 直接执行参数映射的维度键全集; 新增键走词表命中提取 (alias 出现即取标准值), 快照 TTL 5 分钟</div>
      <el-input v-model="keyword" placeholder="搜索 key / 展示名 / 词表" clearable size="small" style="width: 220px" />
      <el-checkbox v-model="showDisabled" label="显示已停用" size="small" />
      <el-button size="small" :loading="loading" @click="load">刷新</el-button>
      <el-button v-if="admin" size="small" type="warning" plain @click="refreshSnapshot">刷新解析快照</el-button>
      <el-button v-if="admin" size="small" type="primary" @click="openCreate">新增维度键</el-button>
    </div>
    <el-table :data="filteredRows" v-loading="loading" stripe border size="small">
      <el-table-column prop="key" label="维度键" width="160" show-overflow-tooltip>
        <template #default="{ row }">
          <span>{{ row.key }}</span>
          <el-tag v-if="row.builtin" size="small" type="info" style="margin-left: 6px">内置</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="label" label="展示名" width="140" show-overflow-tooltip />
      <el-table-column label="词表 (alias → 标准值) / 规则形态" min-width="420">
        <template #default="{ row }">
          <div>{{ row.aliases.map((a: DimensionKeyAlias) =>
            a.type === 'regex' ? `${a.alias}⇒${a.value}[正则]` : `${a.alias}→${a.value}`).join('、')
            || (row.builtin
              ? (VOCAB_EDITABLE_BUILTIN_KEYS.includes(row.key) ? '结构化规则 + 词表 (可维护, 当前未配置)' : '结构化规则提取 (不走词表)')
              : '-') }}</div>
          <div v-if="row.builtin && RULE_HINTS[row.key]" class="rule-hint">规则: {{ RULE_HINTS[row.key] }}</div>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.remark || '-' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="80" align="center">
        <template #default="{ row }">
          <el-switch v-if="admin" :model-value="row.enabled" size="small" @change="toggleEnabled(row)" />
          <span v-else>{{ row.enabled ? '已启用' : '已停用' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="openEdit(row)">查看</el-button>
          <el-button v-if="admin" size="small" type="primary" plain @click="openEdit(row)">配置</el-button>
          <el-button v-if="admin && !row.builtin" size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    </el-tab-pane>

    <el-tab-pane label="维度家族映射" name="family">
    <div class="tab-header">
      <div class="subtitle">
        词表值 → 维度家族 (同级维度消解): 追问轮提及某维度但该家族无值时, 删除快照中该家族参数。
        family 为固定集 (代码闭集); 查不到的值不参与消解
      </div>
      <el-button v-if="admin" size="small" type="primary" plain @click="openFamilyCreate">新增映射</el-button>
    </div>
    <el-table :data="familyRows" v-loading="loading" stripe border size="small">
      <el-table-column prop="value" label="词表值" width="180" show-overflow-tooltip />
      <el-table-column label="维度家族" min-width="280">
        <template #default="{ row }">
          <el-tag v-for="f in row.family.split(',').map((s: string) => s.trim()).filter(Boolean)"
                  :key="f" size="small" style="margin-right: 6px">
            {{ FAMILY_LABELS[f] || f }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="remark" label="备注" min-width="160" show-overflow-tooltip>
        <template #default="{ row }">{{ row.remark || '-' }}</template>
      </el-table-column>
      <el-table-column label="状态" width="80" align="center">
        <template #default="{ row }">
          <el-switch v-if="admin" :model-value="row.enabled" size="small" @change="toggleFamilyEnabled(row)" />
          <span v-else>{{ row.enabled ? '已启用' : '已停用' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="150" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="openFamilyEdit(row)">查看</el-button>
          <el-button v-if="admin" size="small" type="primary" plain @click="openFamilyEdit(row)">配置</el-button>
          <el-button v-if="admin" size="small" type="danger" plain @click="removeFamily(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    </el-tab-pane>

    <el-tab-pane label="维度信号的动态键白名单" name="signalKeys">
    <div class="tab-header">
      <div class="subtitle">
        追问轮 (「…的呢」) 进入直接执行轨时, 允许按新提取值重跑的动态键白名单 (C3)。
        默认 drillDown (下钻粒度词) / dimension (统计维度词) / timeRange (时间范围锚点);
        保存后立即生效并跨重启持久化。语义上不是维度形态的传参键 (如 qGate) 不要加入,
        否则追问轮会按快照原参数重跑
      </div>
      <div class="subtitle">
        当前来源: {{ signalKeysSource === 'database' ? '管理页配置 (数据库)' : '内置默认' }}
      </div>
      <el-select v-model="signalKeysRows" multiple filterable allow-create default-first-option
                 :disabled="!admin" placeholder="添加或选择动态键" style="width: 420px" size="small">
        <el-option v-for="o in signalKeyOptions" :key="o.value" :label="o.label" :value="o.value" />
      </el-select>
      <el-button v-if="admin" size="small" type="primary" :loading="signalKeysSaving"
                 @click="saveSignalKeysSetting">保存白名单</el-button>
    </div>
    </el-tab-pane>

    <el-tab-pane label="残留门通用排除词" name="stripWords">
    <div class="tab-header">
      <div class="subtitle">
        直接执行路由的残留门检查中, 这些词被无条件视为已消纳 (不要求任何维度键出场);
        用于脚本未配 drillDown/dimension 等键时的变体词兜底 (如 杭研 / 杭州三部 / fmbm 类裸码)。
        ⚠️ 只配确认无害的口语变体词 — 配了真实业务词会把本该转 Probe 探测的问题放成直执
      </div>
      <el-select v-model="stripWordsRows" multiple filterable allow-create default-first-option
                 :disabled="!admin" placeholder="输入排除词后回车, 如 杭研" style="width: 420px" size="small">
      </el-select>
      <el-button v-if="admin" size="small" type="primary" :loading="stripWordsSaving"
                 @click="saveStripWords">保存排除词</el-button>
    </div>
    </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="dialogVisible" :title="editing ? `维度键: ${editing.key}` : '新增维度键'" width="760px" destroy-on-close>
      <el-form label-width="110px" size="small">
        <el-form-item label="维度键">
          <el-input v-model="form.key" :disabled="!!editing?.builtin" placeholder="字母开头的 camelCase, 如 qGate (内置键不可改)" maxlength="64" />
        </el-form-item>
        <el-form-item label="展示名"><el-input v-model="form.label" placeholder="如 卡口" maxlength="128" /></el-form-item>
        <el-form-item label="词表">
          <div class="alias-editor">
            <div v-if="canEditAliases">
              <div v-for="(row, idx) in aliasRows" :key="idx" class="alias-row">
                <el-select v-model="row.type" size="small" style="width: 96px" placeholder="同义词">
                  <el-option label="同义词" :value="null" />
                  <el-option label="正则" value="regex" />
                </el-select>
                <el-input v-model="row.alias"
                  :placeholder="row.type === 'regex' ? '正则表达式, 如 我部|我们部门' : '问题中的词, 如 Q1卡口 / 杭一 / 今年以来'"
                  maxlength="1000" style="width: 360px" />
                <span class="arrow">{{ row.type === 'regex' ? '⇒' : '→' }}</span>
                <el-input v-model="row.value"
                  :placeholder="row.type === 'regex'
                    ? '用途标签: myDept / myGroup / myApp / myProductLine / myself / extract'
                    : (valueHint ? `标准值, ${valueHint}` : '标准值, 如 Q1 或正则捕获模板 $1')"
                  maxlength="128" style="width: 280px" />
                <span v-if="row.type === 'regex' && REGEX_TAG_HINTS[row.value]" class="tag-hint">{{ REGEX_TAG_HINTS[row.value] }}</span>
                <el-button size="small" text type="danger" @click="aliasRows.splice(idx, 1)">删除</el-button>
              </div>
              <el-button size="small" @click="aliasRows.push({ alias: '', value: '', type: null })">+ 添加词表行</el-button>
            </div>
            <template v-else>
              <div v-for="(row, idx) in aliasRows" :key="idx" class="alias-row">
                <el-input :model-value="`${row.alias} → ${row.value}`" disabled style="width: 380px" />
              </div>
              <div class="hint">内置键提取走结构化规则, 词表只读</div>
            </template>
            <div class="hint">
              避免配置裸短词 (如裸 Q1), 防止在其他语境误命中; 触发词条件行为后续版本规划
              <template v-if="valueHint">; 锚点值 (THIS_V/YEAR_V 等) 执行期按火车日历动态展开, 具体版本以日历为准</template>
            </div>
            <div class="hint">
              正则捕获: 标准值含 $1~$9 时, 触发词按正则匹配并用捕获组替换产出维度值。
              例: 触发词 流转次数\s*>\s*(\d+), 标准值 $1 → 「流转次数>3」提取出 3
            </div>
            <div class="hint">
              正则条目 (type=正则): alias 必须是合法正则串 (保存时校验), value 是用途标签而非参数值 —
              myDept/myGroup/myApp/myProductLine 控制我部/我的组等口语词命中, myself 控制自身代词变体,
              extract 第一捕获组作为岗位角色值。命中即叠加硬编码规则 (§8.2), 删除条目重启会自动补回基线。
            </div>
            <div v-if="editing?.key === 'timeRange'" class="hint">
              timeRange 内置正则形态 (代码 TimeRangeExtractor, 不在词表、无需也不能配置):
              近N天 (近7天/近30天之外, 近58天/最近十五天 也命中)→LAST:{n}d、
              截至X日→UNTIL、X日到X日/M月A日到B日→DATE、未来X周/下X周→NEXT:{n}w、
              近X周 (含近一周/近两周)→反问历史还是未来、T-X/R-X/临近交付X周内→透传给脚本。
              口径 (2026-10-27 拍板⑦终版): 历史区间含今天、起点不变 — 本周/近一周(历史)=today-7~today、
              近N天=today-N~today、近N周=today-7N~today; 上周=日历周(上周一~上周日);
              下周/未来X周含今天。
            </div>
          </div>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="form.remark" maxlength="255" /></el-form-item>
        <el-form-item label="启用"><el-switch v-model="form.enabled" :disabled="editing?.builtin" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button v-if="admin" type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="familyDialogVisible"
               :title="familyEditing ? `家族映射: ${familyEditing.value}` : '新增家族映射'"
               width="560px" destroy-on-close>
      <el-form label-width="110px" size="small">
        <el-form-item label="词表值">
          <el-input v-model="familyForm.value" maxlength="64"
                    placeholder="drillDown / dimension 词表中的标准值, 如 组维度 / 部门" />
        </el-form-item>
        <el-form-item label="维度家族">
          <el-select v-model="familyForm.families" multiple style="width: 100%"
                     placeholder="固定集, 可多选 (如 个人维度 → 人名+统一认证号+岗位角色)">
            <el-option v-for="o in FAMILY_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注"><el-input v-model="familyForm.remark" maxlength="255" /></el-form-item>
        <el-form-item label="启用"><el-switch v-model="familyForm.enabled" /></el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="familyDialogVisible = false">取消</el-button>
        <el-button v-if="admin" type="primary" :loading="familySaving" @click="saveFamily">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { padding: 20px; height: 100%; overflow: auto; }
.header { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; flex-wrap: wrap; }
h2 { margin: 0; font-size: 1.2rem; }
.subtitle { color: #64748b; font-size: 0.8rem; }
.tab-header { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; flex-wrap: wrap; }
.alias-editor { width: 100%; }
.alias-row { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; flex-wrap: wrap; }
.alias-row .arrow { color: #64748b; }
.tag-hint { color: #94a3b8; font-size: 0.72rem; }
.hint { color: #94a3b8; font-size: 0.75rem; margin-top: 4px; }
.rule-hint { color: #94a3b8; font-size: 0.72rem; margin-top: 2px; line-height: 1.5; white-space: normal; }
</style>
