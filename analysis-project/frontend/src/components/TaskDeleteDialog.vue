<script setup lang="ts">
/** 独立任务和长任务共用删除确认框，分别说明删除对执行记录的影响。 */
import { computed, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { Clock, Delete } from '@element-plus/icons-vue';

const props = defineProps<{
  kind: '独立任务' | '长任务';
  deleteTask: (id: number) => Promise<void>;
}>();
const emit = defineEmits<{ deleted: [] }>();
const title = computed(() => '确认删除' + props.kind + '？');
type DeleteTarget = { id: number; name: string; detail: string; owner: string };
const deleteTarget = ref<DeleteTarget>();
const deleteOpen = ref(false);
const deleting = ref(false);
const deleteError = ref('');

/** 打开确认框，固定目标 ID 和展示信息，避免列表刷新改变待删对象。 */
function open(target: DeleteTarget) {
  if (deleting.value || deleteOpen.value) return;
  deleteTarget.value = { ...target };
  deleteError.value = '';
  deleteOpen.value = true;
}
defineExpose({ open });

/** 等退出动画结束再清理信息，避免关闭时弹窗内容闪烁。 */
function clearTarget() {
  if (!deleteOpen.value) deleteTarget.value = undefined;
}

/** 确认时只提交一次，失败保留任务信息供重试，成功后通知列表刷新。 */
async function confirmRemoval() {
  const target = deleteTarget.value;
  if (!target || !deleteOpen.value || deleting.value) return;
  deleting.value = true;
  deleteError.value = '';
  try {
    await props.deleteTask(target.id);
    deleteOpen.value = false;
    ElMessage.success(props.kind + '已删除，历史执行记录已保留');
    emit('deleted');
  } catch (e) {
    deleteError.value = e instanceof Error ? e.message : '删除失败，请稍后重试';
  } finally {
    deleting.value = false;
  }
}
</script>

<template>
  <el-dialog v-model="deleteOpen" :title="title" class="task-delete-dialog" append-to-body align-center
    width="min(440px, 92vw)" :close-on-click-modal="false" :close-on-press-escape="!deleting"
    :show-close="!deleting" destroy-on-close @closed="clearTarget">
    <template #header="{ titleId, titleClass }">
      <div class="task-delete-heading">
        <span aria-hidden="true"><el-icon><Delete /></el-icon></span>
        <h2 :id="titleId" :class="titleClass">{{ title }}</h2>
      </div>
    </template>
    <template v-if="deleteTarget">
      <div class="task-delete-summary">
        <strong>{{ deleteTarget.name }}</strong>
        <p>{{ deleteTarget.detail }} · 创建人 {{ deleteTarget.owner }}</p>
      </div>
      <p class="task-delete-note"><el-icon aria-hidden="true"><Clock /></el-icon>删除后，历史执行记录仍可查看。</p>
      <el-alert v-if="deleteError" :title="deleteError" type="error" :closable="false" show-icon />
    </template>
    <template #footer>
      <el-button :disabled="deleting" @click="deleteOpen = false">取消</el-button>
      <el-button type="danger" :loading="deleting" @click="confirmRemoval">{{ deleting ? '删除中' : '确认删除' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.el-dialog.task-delete-dialog) { padding: 22px 24px; border-radius: 16px; }
.task-delete-heading, .task-delete-note { display: flex; align-items: center; gap: 10px; }
.task-delete-heading > span {
  display: inline-grid; place-items: center; width: 38px; height: 38px; border-radius: 12px;
  background: #ffeded; color: #cc303a; font-size: 20px;
}
.task-delete-heading h2 { margin: 0; font-size: 18px; color: #182338; font-weight: 600; }
.task-delete-summary {
  padding: 14px 16px; border-radius: 10px; background: #f6f8fb; border: 1px solid #e7ebf1;
  overflow-wrap: anywhere; max-height: 32vh; overflow: auto; line-height: 1.6;
}
.task-delete-summary strong { color: #1e293b; font-size: 15px; }
.task-delete-summary p { margin: 4px 0 0; color: #58687e; font-size: 13px; }
.task-delete-note { align-items: flex-start; line-height: 1.6; gap: 7px; margin: 14px 0 4px; color: #52627a; font-size: 13px; }
.task-delete-note .el-icon { flex: none; margin-top: 2px; color: #52729b; font-size: 16px; }
.task-delete-note + .el-alert { margin-top: 12px; }
:global(.task-delete-dialog .el-dialog__footer .el-button) { min-width: 82px; height: 36px; border-radius: 8px; }
:global(.task-delete-dialog .el-dialog__footer .el-button--danger) {
  --el-button-bg-color: #cb303c; --el-button-border-color: #cb303c;
  --el-button-hover-bg-color: #ac202d; --el-button-hover-border-color: #ac202d;
}
</style>
