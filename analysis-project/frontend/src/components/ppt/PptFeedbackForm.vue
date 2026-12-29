<script setup lang="ts">
/** 反馈富文本编辑器，处理草稿、截图、表格、历史反馈及提交事件。 */

import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue';
import { ElMessage } from 'element-plus';
import type { PptFinding } from '../../types/pptAnomaly';
import {
  currentFeedbackSlot, feedbackHistory, feedbackAttachmentUrl, feedbackReuseAttachmentUrl, toPptTitleDetails,
  type PptFeedbackReuseOption, type PptTitleDetail,
} from '../../api/pptAnomaly';
import { cleanFeedbackHtml, decodeFeedback, encodeFeedback, unpackFeedback, type FeedbackDraft } from './feedbackContent';
import { deleteTablePart } from './feedbackTable';
import PptFeedbackReuseDialog from './PptFeedbackReuseDialog.vue';
const props = defineProps<{
  finding: Pick<PptFinding, 'id' | 'editable' | 'ownerUserId' | 'status'>;
  handler: string;
  label: string;
  originalTitle?: string;
  showAccount?: boolean;
  draft?: FeedbackDraft;
  saving: boolean;
  readOnly?: boolean;
  department?: string;
  shared?: boolean;
  showDetailLinks?: boolean;
  requiresDraftToSave?: boolean;
}>();
const emit = defineEmits<{ draft: [FeedbackDraft]; save: [baseRevision: string, decision?: string] }>();
const canEdit = computed(() => props.finding.editable && !props.readOnly);
const fieldId = useId();
const error = ref('');
const displayedFeedback = ref<ReturnType<typeof unpackFeedback>>();
let currentFeedback: ReturnType<typeof unpackFeedback> | undefined;
let editRequest: AbortController | undefined;
const details = ref<PptTitleDetail[]>([]);
const loadingFeedback = ref(true);
const loadFailed = ref(false);
const hadCurrent = ref(false);
const baseRevision = ref('');
const entries = ref<{ id: string; explanation: string; judgement: string }[]>([]);
const entryId = ref<string>();
const needsReview = ref(false);
const decision = ref<string>();
const editor = ref<HTMLElement>();
const editorEmpty = ref(true);
const reuseOpen = ref(false);
const reuseHasContent = ref(false);
const reuseApplying = ref(false);
const reuseError = ref('');
let reuseRequest: AbortController | undefined;
let reuseWarning: ReturnType<typeof ElMessage.warning> | undefined;
const maxBytes = 16 * 1024;
const maxImages = 3;
const tablePicker = ref(false);
const editing = ref(false);
const editorDisabled = computed(() => !editing.value || props.saving || loadingFeedback.value || loadFailed.value);
const rows = ref<number>(3);
const columns = ref<number>(3);
const activeImage = ref<HTMLImageElement>();
const activeCell = ref<HTMLTableCellElement>();
const images = new Map<number, { file: File; url: string }>();
let nextImage = 0;
let caret: Range | undefined;
/** 为新增截图建立编辑器图片标识和临时预览地址。 */
function registerImage(file: File) {
  const id = nextImage++;
  images.set(id, { file, url: URL.createObjectURL(file) });
  return id;
}

// 组件销毁时释放截图临时地址，避免长期占用浏览器内存。
onBeforeUnmount(() => {
  reuseWarning?.close();
  editRequest?.abort();
  reuseRequest?.abort();
  for (const { url } of images.values()) URL.revokeObjectURL(url);
});
watch(() => props.finding.id, closeReuse);
watch(() => props.draft?.baseRevision, revision => {
  if (revision !== undefined) baseRevision.value = revision;
  else reuseWarning?.close();
});

// 切换事项时恢复反馈内容，并取消上一事项尚未完成的图片读取。
watch([editor, () => props.finding.id], async ([element, findingId], _, onCleanup) => {
  if (canEdit.value && !element) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  editRequest?.abort();
  loadingFeedback.value = true;
  loadFailed.value = false;
  editing.value = false;
  error.value = '';
  displayedFeedback.value = undefined;
  currentFeedback = undefined;
  editorEmpty.value = true;
  element?.replaceChildren();
  details.value = [];
  hadCurrent.value = false;
  needsReview.value = false;
  decision.value = undefined;
  entries.value = [];
  entryId.value = props.draft?.entryId;
  baseRevision.value = '';
  caret = undefined;
  activeCell.value = undefined;
  try {
    if (element && props.draft) {
      // 切回未提交的草稿时恢复冲突判断控件，避免漏掉必选项。
      needsReview.value = !!props.draft.needsReview;
      decision.value = props.draft.decision;
      baseRevision.value = props.draft.baseRevision;
      hadCurrent.value = true;
      const ids = props.draft.files.map(registerImage);
      element.innerHTML = decodeFeedback(props.draft.explanation, index => images.get(ids[index])?.url ?? null);
      editorEmpty.value = !element.textContent?.trim() && !element.querySelector('img, table');
      return;
    }
    const history = props.showDetailLinks
      ? await feedbackHistory(findingId, controller.signal, props.handler, props.shared, props.department)
      : await currentFeedbackSlot(props.finding, controller.signal, props.handler, props.shared, props.department);
    if (controller.signal.aborted) return;
    baseRevision.value = history.baseRevision;
    details.value = toPptTitleDetails(history.detailLinks ?? []);
    hadCurrent.value = !!history.current;
    entries.value = history.entries ?? [];
    needsReview.value = !!history.needsReview;
    const note = history.current;
    if (!note) return;
    const feedback = unpackFeedback(note.explanation ?? '', name => feedbackAttachmentUrl(findingId, name, props.department));
    // 当前分栏只显示已保存的反馈，历史稿内容通过复用入口读取。
    if (!element) {
      displayedFeedback.value = feedback;
      return;
    }
    currentFeedback = feedback;
    entryId.value = entries.value[0]?.id;
    element.replaceChildren(feedbackFragment(feedback, name => feedbackAttachmentUrl(findingId, name, props.department)));
    editorEmpty.value = !element.textContent?.trim() && !element.querySelector('img, table');
  } catch {
    if (!controller.signal.aborted) {
      loadFailed.value = true;
      error.value = '补充说明或图片加载失败，请重新打开此页后重试';
    }
  } finally {
    if (!controller.signal.aborted) {
      loadingFeedback.value = false;
    }
  }
}, { immediate: true, flush: 'post' });

/** 将反馈保存格式拆成编辑器可以展示的片段。 */
function feedbackFragment(feedback: ReturnType<typeof unpackFeedback>, attachmentUrl: (name: string) => string) {
  const content = document.createElement('template');
  content.innerHTML = feedback.html;
  for (const name of feedback.files) {
    const image = document.createElement('img');
    image.src = attachmentUrl(name);
    image.alt = '反馈图片';
    content.content.append(image);
  }
  return content.content;
}

/** 进入编辑时才把已有图片转换为可提交的草稿附件。 */
async function editableFeedback(content: DocumentFragment, signal: AbortSignal) {
  const elements = Array.from(content.querySelectorAll('img'));
  const urls = [...new Set(elements.map(image => image.src))];
  const blobs = await Promise.all(urls.map(async url => {
    const response = await fetch(url, { signal });
    if (!response.ok) throw new Error('反馈图片加载失败');
    return response.blob();
  }));
  if (signal.aborted) return content;
  const ids = new Map(urls.map((url, index) => {
    const blob = blobs[index];
    const type = blob.type === 'image/jpg' ? 'image/jpeg' : blob.type;
    return [url, registerImage(new File([blob], type === 'image/jpeg' ? 'feedback.jpg' : 'feedback.png', { type }))];
  }));
  for (const image of elements) {
    const id = ids.get(image.src)!;
    image.dataset.feedbackImage = String(id);
    image.src = images.get(id)!.url;
  }
  return content;
}

/** 打开历史来源选择器并初始化本次复用状态。 */
function openReuse() {
  const element = editor.value;
  if (!element || editorDisabled.value) return;
  reuseHasContent.value = Boolean(element.textContent?.trim() || element.querySelector('table, img'));
  reuseError.value = '';
  reuseOpen.value = true;
}

/** 关闭反馈复用面板并清理目标。 */
function closeReuse() {
  reuseRequest?.abort();
  reuseOpen.value = false;
  reuseApplying.value = false;
}

/** 将选中的历史反馈内容合并到当前草稿。 */
async function usePreviousFeedback(options: PptFeedbackReuseOption[]) {
  const element = editor.value;
  if (!options.length || !element || editorDisabled.value || reuseApplying.value) return;
  const findingId = props.finding.id;
  const controller = new AbortController();
  reuseRequest = controller;
  reuseApplying.value = true;
  reuseError.value = '';
  try {
    const content = document.createDocumentFragment();
    for (const [index, option] of options.entries()) {
      const attachmentUrl = (name: string) => feedbackReuseAttachmentUrl(findingId, option.source.findingId, name);
      const entry = document.createElement('div');
      entry.append(feedbackFragment(unpackFeedback(option.explanation, attachmentUrl), attachmentUrl));
      const number = document.createTextNode(`${index + 1}. `);
      const first = entry.firstChild;
      if (first instanceof HTMLElement && (first.tagName === 'P' || first.tagName === 'DIV')) {
        first.prepend(number);
      } else {
        entry.prepend(number);
      }
      content.append(entry);
    }
    const imageUrls = new Set(Array.from(content.querySelectorAll('img'), image => image.src));
    if (imageUrls.size > maxImages) {
      reuseError.value = '所选反馈的截图超过 3 张，请减少选择后重试。';
      return;
    }
    await editableFeedback(content, controller.signal);
    if (controller.signal.aborted) return;
    if (editorDisabled.value || editor.value !== element || props.finding.id !== findingId) {
      reuseError.value = '当前反馈状态已变化，请重新打开后带入。';
      return;
    }
    element.replaceChildren(content);
    activeImage.value = undefined;
    caret = undefined;
    activeCell.value = undefined;
    capture();
    closeReuse();
    reuseWarning?.close();
    reuseWarning = ElMessage.warning({ message: '历史反馈已填入，尚未保存。请点击「保存」后生效。', duration: 5000, showClose: true });
    await nextTick();
    element.focus();
  } catch {
    if (!controller.signal.aborted) reuseError.value = '历史反馈或截图加载失败，请重试。';
  } finally {
    if (!controller.signal.aborted) reuseApplying.value = false;
  }
}

/** 从已保存反馈切换到编辑状态并恢复内容。 */
async function startEditing() {
  const element = editor.value;
  if (!element || loadingFeedback.value) return;
  const entry = entries.value.find(item => item.id === entryId.value);
  // 浏览时显示完整汇总，编辑时只加载选中条目的图片。
  if (entry) currentFeedback = unpackFeedback(entry.explanation,
    name => feedbackAttachmentUrl(props.finding.id, name, props.department));
  if (currentFeedback) {
    const controller = new AbortController();
    editRequest = controller;
    const findingId = props.finding.id;
    loadingFeedback.value = true;
    error.value = '';
    try {
      const content = feedbackFragment(currentFeedback, name => feedbackAttachmentUrl(findingId, name, props.department));
      await editableFeedback(content, controller.signal);
      if (controller.signal.aborted) return;
      element.replaceChildren(content);
    } catch {
      if (!controller.signal.aborted) error.value = '反馈图片加载失败，请重试';
      return;
    } finally {
      if (!controller.signal.aborted) loadingFeedback.value = false;
    }
  }
  editing.value = true;
  await nextTick();
  editor.value?.focus();
}

/** 读取编辑器内容和图片顺序，生成可提交的反馈草稿。 */
function capture() {
  if (editorDisabled.value) return;
  const element = editor.value;
  if (!element) return;
  if (activeImage.value && !element.contains(activeImage.value)) activeImage.value = undefined;
  const snapshot = element.cloneNode(true) as HTMLElement;
  const files: File[] = [];
  const slots = new Map<number, number>();
  for (const image of snapshot.querySelectorAll<HTMLImageElement>('img[data-feedback-image]')) {
    const id = Number(image.dataset.feedbackImage);
    const attachment = images.get(id);
    if (!attachment) { image.remove(); continue; }
    if (!slots.has(id)) {
      slots.set(id, files.length);
      files.push(attachment.file);
    }
    image.dataset.feedbackImage = String(slots.get(id));
  }
  editorEmpty.value = !files.length && !snapshot.textContent?.trim() && !snapshot.querySelector('table');
  const explanation = !editorEmpty.value || hadCurrent.value
    ? encodeFeedback(snapshot.innerHTML) : '';
  error.value = new TextEncoder().encode(explanation).length > maxBytes
    ? '补充说明过长，请缩减到 16 KB 以内' : '';
  emit('draft', { explanation, files, entryId: entryId.value, needsReview: needsReview.value, decision: decision.value, baseRevision: baseRevision.value });
}

/** 记录当前编辑器光标位置，供插入内容后恢复。 */
function rememberCaret() {
  const selection = window.getSelection();
  if (editor.value && selection?.rangeCount && editor.value.contains(selection.getRangeAt(0).commonAncestorContainer)) {
    caret = selection.getRangeAt(0).cloneRange();
    const node = caret.commonAncestorContainer;
    activeCell.value = (node instanceof Element ? node : node.parentElement)?.closest<HTMLTableCellElement>('td, th') ?? undefined;
    if (activeCell.value && !editor.value.contains(activeCell.value)) activeCell.value = undefined;
  }
}

/** 移除反馈草稿中指定的表格片段。 */
function removeTablePart(part: 'row' | 'column') {
  const element = editor.value;
  const cell = activeCell.value;
  const table = cell?.closest('table');
  if (editorDisabled.value || !element || !cell || !table || !element.contains(table)) return;

  const range = document.createRange();
  range.setStartBefore(table);
  range.collapse(true);
  const nextCell = deleteTablePart(table, cell, part);
  if (nextCell) {
    range.selectNodeContents(nextCell);
    range.collapse(true);
  }
  caret = range;
  restoreCaret();
  rememberCaret();
  capture();
}

/** 恢复编辑器焦点及最近一次光标位置。 */
function restoreCaret() {
  const element = editor.value!;
  element.focus();
  const range = caret && element.contains(caret.commonAncestorContainer) ? caret : document.createRange();
  if (range !== caret) {
    range.selectNodeContents(element);
    range.collapse(false);
  }
  const selection = window.getSelection();
  selection?.removeAllRanges();
  selection?.addRange(range);
  return range;
}

/** 将粘贴的表格插入编辑器并保留行列结构。 */
function insertTables(html: string) {
  const element = editor.value;
  if (!element) return;
  const range = restoreCaret();
  const template = document.createElement('template');
  template.innerHTML = html;
  const fragment = template.content;
  if (!fragment.querySelector('table')) return;
  let block = range.startContainer;
  while (block !== element && block.parentNode !== element) block = block.parentNode!;
  const insideTable = block instanceof Element && (block.matches('table') || block.querySelector('table'));
  if (block !== element && insideTable) {
    range.setStartAfter(block);
    range.collapse(true);
  } else if (block !== element && block instanceof HTMLElement) {
    range.collapse(true);
    if (block.matches('p, div') && !block.textContent && !block.querySelector(':not(br)')) {
      block.before(fragment);
      range.setStart(block, 0);
      range.collapse(true);
      rememberCaret();
      capture();
      return;
    }
    const tail = range.cloneRange();
    tail.setEnd(block, block.childNodes.length);
    const continuation = block.cloneNode(false);
    continuation.appendChild(tail.extractContents());
    if (continuation.hasChildNodes()) block.after(continuation);
    range.setStartAfter(block);
    range.collapse(true);
  } else {
    range.collapse(true);
  }
  const paragraph = document.createElement('p');
  paragraph.append(document.createElement('br'));
  fragment.append(paragraph);
  range.insertNode(fragment);
  range.selectNodeContents(paragraph);
  range.collapse(true);
  const selection = window.getSelection();
  selection?.removeAllRanges();
  selection?.addRange(range);
  rememberCaret();
  capture();
}

/** 允许 PNG、JPG 和 JPEG 文件进入服务端内容校验。 */
function isScreenshot(file: File) {
  // 部分 Windows 浏览器上传 JPG 时不提供标准 MIME，服务端仍验证文件头。
  return /^image\/(?:png|jpe?g|pjpeg)$/i.test(file.type)
    || ((!file.type || file.type === 'application/octet-stream') && /\.(png|jpe?g)$/i.test(file.name));
}

/** 校验并插入本条反馈的图片。 */
function addFiles(incoming: File[]) {
  if (!incoming.length || !editor.value) return;
  const existing = new Set(Array.from(editor.value.querySelectorAll<HTMLImageElement>('img[data-feedback-image]'),
    image => image.dataset.feedbackImage));
  if (incoming.some(file => !isScreenshot(file))) {
    error.value = '图片须为 PNG、JPG 或 JPEG。请将 Excel 或 PowerPoint 图表截图后粘贴。';
    return;
  }
  if (incoming.some(file => file.size === 0 || file.size > 2 * 1024 * 1024)) {
    error.value = '图片为空或超过 2 MB，请重新截图或压缩图片。';
    return;
  }
  if (existing.size + incoming.length > maxImages) {
    error.value = '每项反馈最多添加 3 张图片，请先移除已有图片。';
    return;
  }
  const range = restoreCaret();
  range.collapse(false);
  for (const file of incoming) {
    const id = registerImage(file);
    const image = document.createElement('img');
    image.dataset.feedbackImage = String(id);
    image.src = images.get(id)!.url;
    image.alt = '反馈图片';
    range.insertNode(image);
    range.setStartAfter(image);
    range.collapse(true);
  }
  rememberCaret();
  capture();
}

/** 读取文件选择控件中的截图并加入编辑器。 */
function chooseFiles(event: Event) {
  const input = event.target as HTMLInputElement;
  addFiles(Array.from(input.files ?? []));
  input.value = '';
}

/** 选中点击的反馈图片，供删除或调整位置。 */
function selectImage(event: MouseEvent) {
  if (editorDisabled.value) return;
  if (event.target instanceof HTMLImageElement && event.target.dataset.feedbackImage !== undefined) activeImage.value = event.target;
  rememberCaret();
}

watch(activeImage, (image, previousImage) => {
  previousImage?.removeAttribute('data-selected');
  image?.setAttribute('data-selected', '');
});

/** 删除当前选中的图片并更新草稿。 */
function removeImage() {
  activeImage.value?.remove();
  activeImage.value = undefined;
  capture();
}

/** 调整选中图片在反馈内容中的位置。 */
function moveImage() {
  const image = activeImage.value;
  if (!image || !editor.value?.contains(image)) return;
  const range = restoreCaret();
  range.collapse(true);
  range.insertNode(image);
  range.setStartAfter(image);
  range.collapse(true);
  rememberCaret();
  activeImage.value = undefined;
  capture();
}

/** 处理剪贴板中的截图、表格、富文本和纯文字。 */
function paste(event: ClipboardEvent) {
  if (editorDisabled.value) return;
  event.preventDefault();
  const data = event.clipboardData;
  if (!data) return;
  rememberCaret();
  const html = data.getData('text/html');
  const tableHtml = html && cleanFeedbackHtml(html, false);
  if (tableHtml && /<table[>\s]/i.test(tableHtml)) {
    insertTables(tableHtml);
    return;
  }
  const files = Array.from(data.files);
  const supported = files.filter(isScreenshot);
  if (supported.length || files.length) {
    addFiles(supported.length ? supported : files);
    return;
  }
  // Office 图表可能以嵌入图片形式提供，剪贴板文件列表中未必包含该图片。
  const clipboardMarkup = document.createElement('template');
  clipboardMarkup.innerHTML = html;
  const chartSource = clipboardMarkup.content.querySelector('img')?.getAttribute('src') ?? '';
  const embedded = /^data:(image\/(?:png|jpe?g));base64,([a-z0-9+/]+={0,2})$/i.exec(chartSource);
  if (embedded) {
    const [, type, payload] = embedded;
    if (payload.length > Math.ceil(2 * 1024 * 1024 / 3) * 4) {
      error.value = '图片超过 2 MB，请压缩后重试。';
      return;
    }
    try {
      const bytes = Uint8Array.from(atob(payload), character => character.charCodeAt(0));
      addFiles([new File([bytes], type.endsWith('png') ? 'chart.png' : 'chart.jpg', { type })]);
    } catch {
      error.value = '无法读取剪贴板中的图片，请重新截图后粘贴。';
    }
    return;
  }
  const plain = data.getData('text/plain');
  if (plain.includes('\t')) {
    const table = document.createElement('table');
    const body = table.createTBody();
    for (const line of plain.replace(/\r?\n$/, '').split(/\r?\n/)) {
      const row = body.insertRow();
      for (const value of line.split('\t')) row.insertCell().textContent = value;
    }
    insertTables(table.outerHTML);
  } else if (plain) {
    document.execCommand('insertText', false, plain);
    capture();
  } else if (html) {
    error.value = '剪贴板没有可插入的图片或表格，请将图表截图后粘贴。';
  }
}

/** 在当前光标位置插入用户指定行列的表格。 */
function insertTable() {
  const cells = '<td><br></td>'.repeat(columns.value);
  insertTables(`<table><tbody>${`<tr>${cells}</tr>`.repeat(rows.value)}</tbody></table>`);
  tablePicker.value = false;
}
</script>
<template>
  <section class="feedback" :class="{ 'feedback-with-handler': label }" :aria-labelledby="label ? fieldId : undefined">
    <div v-if="label" class="feedback-handler">
      <span :id="fieldId">{{ label }}<span v-if="showAccount" class="feedback-handler-account">({{ handler }})</span></span><span aria-hidden="true">：</span>
    </div>
    <div v-if="displayedFeedback?.html || displayedFeedback?.files.length" class="previous-feedback">
      <div class="rich" v-html="displayedFeedback.html" />
      <div v-for="name in displayedFeedback.files" :key="name" class="rich">
        <img :src="feedbackAttachmentUrl(finding.id, name, department)" alt="反馈截图" loading="lazy" />
      </div>
    </div>
    <template v-if="canEdit">
      <div class="composer" :class="{ 'composer-editing': editing }">
        <div v-if="editing" class="tools">
          <label class="tool" :class="{ disabled: editorDisabled }">
            插入图片
            <input type="file" accept=".png,.jpg,.jpeg,image/png,image/jpeg,image/jpg" multiple :disabled="editorDisabled" @change="chooseFiles" />
          </label>
          <button class="tool" type="button" :disabled="editorDisabled" :aria-expanded="tablePicker" :aria-controls="`${fieldId}-table`" @click="tablePicker = !tablePicker">插入表格</button>
          <button class="tool" type="button" :disabled="editorDisabled || !activeCell" @mousedown.prevent @click="removeTablePart('row')">删除行</button>
          <button class="tool" type="button" :disabled="editorDisabled || !activeCell" @mousedown.prevent @click="removeTablePart('column')">删除列</button>
          <template v-if="activeImage">
            <button class="tool" type="button" :disabled="editorDisabled" @click="moveImage">移动图片到光标处</button>
            <button class="tool" type="button" :disabled="editorDisabled" @click="removeImage">移除图片</button>
          </template>
        </div>
        <div v-if="editing && tablePicker" :id="`${fieldId}-table`" class="tools">
          <label>行数 <select v-model.number="rows" :disabled="editorDisabled"><option v-for="size in 20" :key="size" :value="size">{{ size }}</option></select></label>
          <label>列数 <select v-model.number="columns" :disabled="editorDisabled"><option v-for="size in 12" :key="size" :value="size">{{ size }}</option></select></label>
          <button class="tool" type="button" :disabled="editorDisabled" @click="insertTable">插入 {{ rows }} × {{ columns }}</button>
        </div>
        <div ref="editor" class="rich editor" :class="{ 'editor-empty': editorEmpty }" :contenteditable="!editorDisabled"
          role="textbox" aria-multiline="true" :aria-busy="loadingFeedback" :aria-readonly="editorDisabled"
          :aria-labelledby="label ? fieldId : undefined" :aria-label="label ? undefined : '补充说明'"
          :aria-describedby="editing ? `${fieldId}-help` : undefined"
          :data-placeholder="loadingFeedback ? '正在加载反馈…' : loadFailed ? undefined : '待补充说明'"
          @input="rememberCaret(); capture()" @click="selectImage" @keyup="rememberCaret" @mouseup="rememberCaret" @focusout="rememberCaret" @paste="paste" @drop.prevent />
      </div>
      <p v-if="editing" :id="`${fieldId}-help`" class="help">清空当前条目并保存即可删除。将光标放入单元格后可删除所在行或列。支持粘贴 Excel 单元格和图表截图。图片限 PNG、JPG 或 JPEG，每张最多 2 MB，最多 3 张。</p>
      <p v-if="editing && activeImage" class="help">已选中图片。将光标放到目标位置，再点「移动图片到光标处」。</p>
    </template>
    <div v-else-if="!displayedFeedback?.html && !displayedFeedback?.files.length && !error" class="composer">
      <div class="editor" role="textbox" aria-readonly="true" :aria-busy="loadingFeedback"
        :aria-labelledby="label ? fieldId : undefined" :aria-label="label ? undefined : '补充说明'">
        <span v-if="loadingFeedback">正在加载反馈…</span>
        <span v-else class="feedback-placeholder">待补充说明</span>
      </div>
    </div>
    <div v-if="canEdit" class="feedback-actions">
      <span v-if="draft" class="draft-status" role="status">尚未保存，点击「保存」后生效</span>
      <el-button v-if="editing" size="small" plain type="primary" :disabled="editorDisabled"
        @click="openReuse">复用历史反馈</el-button>
      <label v-if="needsReview">来源判断不一致
        <select v-model="decision" :disabled="saving">
          <option :value="undefined" disabled>请选择本事项判断</option>
          <option value="CONFIRMED">确认异常</option>
          <option value="NON_ANOMALY">调整为非异常</option>
        </select>
      </label>
      <select v-if="entries.length > 1" v-model="entryId" aria-label="选择要编辑的反馈" :disabled="editing || saving || loadingFeedback">
        <option v-for="(entry, index) in entries" :key="entry.id" :value="entry.id">
          第 {{ index + 1 }} 条{{ entry.judgement === 'NON_ANOMALY' ? '（非异常）' : '' }}
        </option>
      </select>
      <el-button v-if="!editing" size="small" :disabled="saving || loadingFeedback || loadFailed"
        @click="startEditing">编辑</el-button>
      <el-button type="primary" size="small"
        :disabled="saving || loadingFeedback || loadFailed || !baseRevision || (needsReview && !decision) || (requiresDraftToSave && !draft)"
        @click="emit('save', baseRevision, decision)">保存</el-button>
    </div>
    <PptFeedbackReuseDialog v-if="reuseOpen" :finding-id="finding.id" :original-title="originalTitle" :has-content="reuseHasContent"
      :applying="reuseApplying" :apply-error="reuseError" @close="closeReuse" @use="usePreviousFeedback" />
    <section v-if="showDetailLinks && details.length" class="detail-links">
      <h4 class="field-label">明细地址</h4>
      <ul>
        <li v-for="(detail, index) in details" :key="index">
          <el-link :href="detail.url" type="primary" target="_blank" rel="noopener noreferrer">{{ detail.name }}</el-link>
        </li>
      </ul>
    </section>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
  </section>
</template>
<style scoped>
.detail-links { margin-top: 16px; overflow-wrap: anywhere; }
.detail-links ul { list-style: none; margin: 4px 0 0; padding: 0; }
.detail-links li + li { margin-top: 4px; }
.feedback {
  display: grid;
  grid-column: 1 / -1;
  grid-template-columns: minmax(0, 1fr);
  gap: 8px;
  align-items: start;
  font-size: 14px;
}
.feedback-with-handler {
  grid-template-columns: fit-content(12rem) minmax(0, 1fr);
  grid-template-columns: subgrid;
}
.feedback-handler { grid-area: 1 / 1; padding-top: 12px; color: #172b49; font-weight: 600; text-align: end; overflow-wrap: anywhere; }
.feedback-handler-account { margin-inline-start: 2px; color: #52627a; font-size: 12px; font-weight: 400; }
.feedback > * { min-width: 0; }
.feedback-with-handler > :not(.feedback-handler) { grid-column: 2; }
.previous-feedback { color: #475467; font-size: 13px; min-height: 94px; }
.previous-feedback { border: 1px solid #e3e9f2; border-radius: 6px; background: #f8fafc; }
.composer { border: 1px solid #cbd5e1; border-radius: 8px; overflow: hidden; }
.composer-editing:focus-within { border-color: #2563eb; box-shadow: 0 0 0 2px #dbeafe; }
.feedback-actions { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; }
.feedback-actions .el-button { margin: 0; }
.draft-status { margin-right: auto; padding: 5px 10px; border-radius: 5px; background: #fff4d9; color: #874409; font-size: 13px; font-weight: 600; }
.tools { display: flex; flex-wrap: wrap; gap: 8px; padding: 8px 10px; background: #f8fafc; align-items: center; border-bottom: 1px solid #e3e9f2; }
.tool { position: relative; background: #fff; color: #344054; border: 1px solid #d0d5dd; border-radius: 4px; padding: 4px 8px; font: inherit; cursor: pointer; }
.tool input { position: absolute; inset: 0; opacity: 0; width: 100%; cursor: pointer; }
.tool.disabled, .tool:disabled { opacity: .55; cursor: default; }
.tool:focus-within { outline: 2px solid #2563eb; outline-offset: -2px; }
.editor:focus { outline: none; }
.rich { padding: 10px; white-space: pre-wrap; overflow: auto; overflow-wrap: anywhere; color: #0000FF; }
.field-label { margin: 0; font-size: 17px; font-weight: 600; color: #172b49; }
.help { margin: 0 0 4px; font-size: 13px; color: #52627a; }
.editor { position: relative; min-height: 94px; padding: 14px; background: #f8fafc; line-height: 1.65; }
.composer-editing .editor { min-height: clamp(120px, 24dvh, 200px); background: #fff; }
.editor-empty[data-placeholder]::before { content: attr(data-placeholder); position: absolute; color: #ff0000; pointer-events: none; }
.editor-empty[aria-busy="true"]::before { color: #667085; }
.feedback-placeholder { color: #ff0000; }
.rich :deep(img) { display: block; max-width: 100%; max-height: 320px; object-fit: contain; }
.composer-editing .editor :deep(img) { cursor: pointer; }
.editor :deep(img[data-selected]) { outline: 2px solid #2563eb; outline-offset: 2px; }
.rich :deep(table) { border-collapse: collapse; margin: 8px 0; }
.rich :deep(td), .rich :deep(th) { border: 1px solid #aab6c7; padding: 6px 10px; min-width: 70px; }
</style>
