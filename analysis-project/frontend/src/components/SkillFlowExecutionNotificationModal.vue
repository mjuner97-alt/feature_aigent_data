<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue';
import {
  getSkillFlowExecutionNotifySettings,
  resendSkillFlowExecutionNotification,
  reportPeople,
} from '../api/skillFlow';
import { batchUserNames, searchSkillUsers } from '../api/skill';
import type { NotifySettings } from '../types/notifySettings';
import MailRecipientDialog from './MailRecipientDialog.vue';
import NotifyBodyTemplateEditor from './NotifyBodyTemplateEditor.vue';

const props = defineProps<{ open: boolean; executionId: number | null }>();
const emit = defineEmits<{ (event: 'update:open', value: boolean): void; (event: 'sent'): void }>();
const savedTo = ref<string[]>([]),
  savedCc = ref<string[]>([]),
  names = ref<Record<string, string>>({});
const savedTemplate = ref(''),
  bodyTemplate = ref(''),
  flowName = ref('');
const reportLinkTitle = ref<string | undefined>();
const recipientSource = ref<{ department: string; team: string } | null>(null);
const searchSource = computed(() =>
  recipientSource.value
    ? async (keyword: string) => {
        if (!keyword.trim()) return [];
        const found = await searchSkillUsers(keyword);
        return found.length
          ? found
          : reportPeople(recipientSource.value!.department, recipientSource.value!.team, keyword);
      }
    : undefined
);
const loading = ref(false),
  ready = ref(false),
  sending = ref(false);
const error = ref(''),
  successMessage = ref('');
const partial = ref<NotifySettings['partialReport']>();
const confirmedVersion = ref<string>();
const reviewDialog = ref<HTMLDialogElement>();
watch(reviewDialog, dialog => dialog?.showModal(), { flush: 'post' });

function confirmPartial() {
  if (partial.value?.available && partial.value.version) confirmedVersion.value = partial.value.version;
}

let generation = 0;
let successTimer: ReturnType<typeof setTimeout> | undefined;

async function loadDefaults() {
  const version = ++generation,
    id = props.executionId;
  ready.value = false;
  partial.value = null;
  confirmedVersion.value = undefined;
  error.value = '';
  savedTo.value = [];
  savedCc.value = [];
  names.value = {};
  savedTemplate.value = '';
  bodyTemplate.value = '';
  flowName.value = '';
  reportLinkTitle.value = undefined;
  recipientSource.value = null;
  if (!props.open || id == null) {
    loading.value = false;
    return;
  }
  loading.value = true;
  try {
    const settings = await getSkillFlowExecutionNotifySettings(id);
    if (version !== generation) return;
    partial.value = settings.partialReport;
    flowName.value = settings.flowName ?? '';
    if (partial.value && !partial.value.available) {
      ready.value = true;
      return;
    }
    const to = [...new Set(settings.notifyReceiversByTrigger?.AUTO_METRIC ?? settings.notifyReceivers ?? [])];
    const cc = [...new Set(settings.ccReceiversByTrigger?.AUTO_METRIC ?? settings.ccReceivers ?? [])].filter(
      (uid) => !to.includes(uid)
    );
    // Display failures must never remove saved IDs from the actual recipients.
    const source = settings.recipientDepartment
      ? { department: settings.recipientDepartment, team: settings.recipientTeam || '' }
      : null;
    const displayNames: Record<string, string> = await batchUserNames([...to, ...cc]).catch(() => ({}));
    if (source) {
      const people = await reportPeople(source.department, source.team).catch(() => []);
      for (const person of people)
        if ([...to, ...cc].includes(person.userId) && !displayNames[person.userId])
          displayNames[person.userId] = person.name;
    }
    if (version !== generation) return;
    savedTemplate.value = settings.notifyBodyTemplate ?? '';
    bodyTemplate.value = savedTemplate.value;
    reportLinkTitle.value = settings.reportLinkTitle;
    recipientSource.value = source;
    savedTo.value = to;
    savedCc.value = cc;
    names.value = displayNames;
    ready.value = true;
  } catch (e) {
    if (version === generation) error.value = e instanceof Error ? e.message : '读取已保存名单失败，请重试';
  } finally {
    if (version === generation) loading.value = false;
  }
}
watch(
  () => [props.open, props.executionId] as const,
  () => {
    sending.value = false;
    if (props.open) {
      successMessage.value = '';
      if (successTimer) clearTimeout(successTimer);
    }
    void loadDefaults();
  },
  { immediate: true }
);
function close() {
  if (!sending.value) {
    generation++;
    emit('update:open', false);
  }
}
async function send(value: { to: string[]; cc: string[] }) {
  if (sending.value || loading.value || !ready.value || !props.open || props.executionId == null) return;
  if (partial.value && !confirmedVersion.value) return;
  if (bodyTemplate.value.length > 2000) {
    error.value = '通知邮件正文模板超长（上限 2000 字符）';
    return;
  }
  if (!value.to.length) {
    error.value = '请至少选择一位收件人';
    return;
  }
  const version = generation,
    id = props.executionId;
  sending.value = true;
  error.value = '';
  try {
    await resendSkillFlowExecutionNotification(id, [...value.to], [...value.cc], bodyTemplate.value, confirmedVersion.value);
    if (version !== generation) return;
    successMessage.value = '通知已提交，请在任务详情查看结果';
    successTimer = setTimeout(() => {
      successMessage.value = '';
    }, 3000);
    emit('sent');
    emit('update:open', false);
  } catch (e) {
    if (version === generation) error.value = e instanceof Error ? e.message : '发送通知失败';
  } finally {
    if (version === generation) sending.value = false;
  }
}
onUnmounted(() => {
  generation++;
  if (successTimer) clearTimeout(successTimer);
});
</script>

<template>
  <MailRecipientDialog
    v-if="open && ready && (!partial || confirmedVersion)"
    mode="send"
    :open="open"
    :to="savedTo"
    :cc="savedCc"
    :names="names"
    :search-users="searchSource"
    :submitting="sending"
    :error="error"
    :dirty="bodyTemplate !== savedTemplate"
    @update:open="close"
    @confirm="send"
    ><NotifyBodyTemplateEditor
      v-model="bodyTemplate"
      :flow-name="flowName"
      :report-link-title="reportLinkTitle"
      :disabled="sending"
  /></MailRecipientDialog>
  <Teleport to="body">
    <dialog v-if="open && ready && partial && !confirmedVersion" ref="reviewDialog"
      class="partial-review" aria-labelledby="partial-title" aria-describedby="partial-note" @cancel.prevent="close">
      <header>
        <span class="paper" aria-hidden="true">
          <svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round">
            <path d="M13 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h7M13 3l6 6v2M13 3v6h6M8 13h4M8 17h2"/>
            <path d="m15 17 2 2 4-5"/>
          </svg>
        </span>
        <div>
          <h3 id="partial-title">{{ partial.available ? '是否剔除失败节点后发送报告？' : '暂无可发送的报告' }}</h3>
          <div v-if="flowName" class="task-name">{{ flowName }}</div>
        </div>
      </header>
      <div v-if="partial.available" class="review-body">
        <div v-if="partial.failed || partial.blocked" class="counts">
          <span v-if="partial.failed"><i></i>执行失败 <b>{{ partial.failed }}</b> 个</span>
          <span v-if="partial.blocked"><i></i>依赖阻塞 <b>{{ partial.blocked }}</b> 个</span>
        </div>
        <p id="partial-note">报告仅保留成功节点的有效内容，章节将自动重新编号。原始节点和执行记录会保留，稍后仍可重试。</p>
      </div>
      <p v-else id="partial-note">没有可用的节点内容，请重试失败节点后再发送。</p>
      <footer>
        <button type="button" autofocus @click="close">{{ partial.available ? '取消' : '知道了' }}</button>
        <button v-if="partial.available" class="primary" type="button" @click="confirmPartial">确认并选择收件人</button>
      </footer>
    </dialog>
    <div v-if="successMessage" class="success-toast" role="status">{{ successMessage }}</div>
    <div v-if="open && !ready" class="loading-mask" @click.self="close">
      <section class="loading-dialog" role="dialog" aria-modal="true" aria-label="发送通知" :aria-busy="loading">
        <h3>发送通知</h3>
        <p v-if="loading" role="status">正在加载已保存名单…</p>
        <p v-else role="alert">{{ error }}</p>
        <footer
          ><button type="button" @click="close">取消</button
          ><button v-if="!loading" type="button" @click="loadDefaults">重试</button></footer
        >
      </section>
    </div>
  </Teleport>
</template>

<style scoped>
.partial-review {
  box-sizing: border-box; width: min(468px, calc(100vw - 32px)); margin: auto; padding: 26px;
  background: white; color: #172b46; border: 0; border-radius: 18px; box-shadow: 0 24px 80px #0f24452e;
}
.partial-review::backdrop { background: rgb(15 30 52 / 42%); backdrop-filter: blur(4px); }
.partial-review header { display: flex; align-items: center; gap: 14px; overflow-wrap: anywhere; }
.paper { flex: none; display: grid; place-items: center; width: 46px; height: 46px; border-radius: 14px; color: #2563d8; background: #eaf2ff; }
.partial-review h3 { margin: 0; font-size: 18px; line-height: 1.5; font-weight: 650; }
.task-name { margin-top: 3px; font-size: 13px; color: #64748b; }
.review-body { background: #f6f8fc; padding: 16px 18px; border-radius: 12px; margin-top: 20px; }
.counts, .counts span { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; font-size: 13px; }
.counts { gap: 8px 26px; margin-bottom: 9px; }
.counts i { width: 7px; height: 7px; border-radius: 50%; background: #e38723; }
.counts span:first-child i { background: #e35a50; }
.counts b { font-size: 17px; }
.partial-review p { color: #52647e; font-size: 14px; line-height: 1.75; margin: 16px 0 0; }
.review-body p { margin: 0; }
.partial-review footer { display: flex; justify-content: flex-end; gap: 10px; margin-top: 24px; }
.partial-review button { background: white; color: #374a64; border: 1px solid #d6dfec; border-radius: 9px; padding: 9px 16px; font: inherit; font-size: 14px; cursor: pointer; }
.partial-review button:hover { background: #f3f6fb; }
.partial-review .primary { color: white; background: #2465dd; border-color: transparent; box-shadow: 0 3px 7px #2465dd26; }
.partial-review .primary:hover { background: #1854c6; }
.partial-review button:focus-visible { outline: 3px solid #93bafd; outline-offset: 2px; }
@media (max-width: 420px) { .partial-review { padding: 20px; } .partial-review button { padding-inline: 11px; } }
.loading-mask{box-sizing:border-box;position:fixed;inset:0;background:rgba(15,23,42,.46);z-index:2200;display:flex;align-items:center;justify-content:center;padding:24px;backdrop-filter:blur(3px)}
.loading-dialog{box-sizing:border-box;background:white;border:1px solid #e2e8f0;border-radius:16px;padding:28px;width:min(520px,100%);color:#243247;box-shadow:0 20px 60px #0003}.loading-dialog h3{margin:0 0 18px;font-size:20px}.loading-dialog footer{display:flex;justify-content:flex-end;gap:10px;margin-top:24px}.loading-dialog button{border:1px solid #cbd5e1;border-radius:5px;background:#f8fafc;padding:6px 10px;cursor:pointer}.loading-dialog p{font-size:14px;line-height:1.7;color:#64748b;padding:16px;background:#f8fafc;border-radius:8px}.loading-dialog [role="alert"]{color:#b91c1c}
.success-toast{position:fixed;top:20px;left:50%;z-index:2300;transform:translateX(-50%);padding:8px 20px;border-radius:8px;background:#16a34a;box-shadow:0 4px 12px #0003;color:#fff;font-size:14px}
@media(max-width:1100px){.loading-mask{padding:16px}}
</style>
