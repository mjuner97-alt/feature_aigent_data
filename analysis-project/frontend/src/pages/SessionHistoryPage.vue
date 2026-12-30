<template>
  <div class="history-shell">
    <aside class="history-nav" aria-label="历史记录导航">
      <div class="history-nav-title">历史记录</div>
      <button type="button" class="history-nav-item" :class="{ active: activeTab === 'sessions' }" @click="activeTab = 'sessions'">会话历史</button>
      <button type="button" class="history-nav-item" :class="{ active: activeTab === 'nodeLogs' }" @click="activeTab = 'nodeLogs'">节点执行日志</button>
      <button type="button" class="history-nav-item" :class="{ active: activeTab === 'cases' }" @click="activeTab = 'cases'">案例信息</button>
      <button type="button" class="history-nav-item" :class="{ active: activeTab === 'behavior' }" @click="activeTab = 'behavior'; loadCurrentOperationRecords()">操作记录</button>
    </aside>

    <main class="history-content" :style="rootStyle">
      <header v-show="activeTab === 'sessions'" class="session-header">
        <div class="session-heading">
          <h2>会话历史</h2>
          <span v-if="error" class="session-error" role="alert">{{ error }}</span>
          <span v-else-if="lastUpdated" class="session-updated">上次更新 {{ lastUpdated }}</span>
          <div class="session-actions">
            <el-button :icon="Refresh" :loading="loading" @click="syncQuery">刷新</el-button>
            <el-button type="primary" :icon="Download" :loading="exportingSessions" @click="downloadSessions">导出 Excel</el-button>
          </div>
        </div>
        <div class="session-filters">
          <el-radio-group v-model="scope" aria-label="会话范围" @change="handleUserFilter">
            <el-radio-button label="mine">我的</el-radio-button>
            <el-radio-button label="all">全部</el-radio-button>
          </el-radio-group>
          <el-select v-model="sessionEnvironment" class="session-environment" aria-label="环境" @change="handleUserFilter">
            <el-option label="生产环境" value="prod" />
            <el-option label="开发环境" value="dev" />
            <el-option label="全部环境" value="ALL" />
          </el-select>
          <el-input v-if="scope === 'all'" v-model="selectedUserId" class="session-user"
            placeholder="提问人" clearable @keyup.enter="handleUserFilter" @clear="handleUserFilter" />
          <el-input v-model="searchKeyword" class="session-keyword" :prefix-icon="Search"
            placeholder="搜索会话 ID 或 Agent 名称" clearable @keyup.enter="handleUserFilter" @clear="handleUserFilter" />
          <div class="session-date-actions">
            <el-date-picker v-model="sessionDates" type="daterange" value-format="YYYY-MM-DD"
              start-placeholder="提问开始日期" end-placeholder="结束日期" range-separator="至"
              @change="handleUserFilter" />
            <div class="session-actions">
              <el-button type="primary" @click="handleUserFilter">查询</el-button>
              <el-button @click="resetSessions">重置</el-button>
            </div>
          </div>
        </div>
      </header>

      <!-- 会话历史 Table -->
      <div v-show="activeTab === 'sessions'" :style="tableContainerStyle">
        <el-table :data="conversations" v-loading="loading" style="width: 100%" @row-click="handleRowClick" :row-style="{ cursor: 'pointer' }" stripe border>
          <el-table-column label="会话ID" min-width="180">
            <template #default="{ row }"><span :style="idStyle" :title="row.conversationId">{{ row.conversationId?.slice(0, 12) }}…</span></template>
          </el-table-column>
          <el-table-column label="提问人" min-width="220" show-overflow-tooltip>
            <template #default="{ row }"><span>{{ row.userName ? `${row.userName}（${row.userId}）` : (row.userId || '-') }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="100" align="center">
            <template #default="{ row }"><el-tag :type="statusTagType(row.status)" size="small" effect="dark">{{ statusLabel(row.status) }}</el-tag></template>
          </el-table-column>
          <el-table-column label="开始时间" min-width="170">
            <template #default="{ row }"><span :style="timeStyle">{{ formatTime(row.startTime) }}</span></template>
          </el-table-column>
          <el-table-column label="耗时" width="100" align="right">
            <template #default="{ row }"><span :style="durationStyle(row.durationMs)">{{ formatDuration(row.durationMs) }}</span></template>
          </el-table-column>
          <el-table-column label="操作" width="180" align="center" fixed="right">
            <template #default="{ row }">
              <div class="action-buttons">
                <el-button type="primary" link size="small" @click.stop="goDetail(row.conversationId)">查看详情</el-button>
                <el-button v-if="caseConversationIds.has(row.conversationId) || row.status === 'SUCCESS'" :type="caseConversationIds.has(row.conversationId) ? 'danger' : 'success'" link size="small" :disabled="caseLoadingId !== null" :loading="caseLoadingId === row.conversationId" @click.stop="caseConversationIds.has(row.conversationId) ? cancelCase(row) : setAsCase(row)">{{ caseConversationIds.has(row.conversationId) ? '取消案例' : '设为案例' }}</el-button>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div v-show="activeTab === 'sessions'" :style="paginationStyle">
        <el-pagination v-model:current-page="currentPage" :page-size="pageSize" :total="total" layout="total, prev, pager, next, jumper" @current-change="handlePageChange" />
      </div>

      <LongTaskNodeLogPanel v-if="activeTab === 'nodeLogs'" style="flex:1;overflow:auto" />
      <div v-if="activeTab === 'behavior'" class="case-panel operation-panel">
        <div class="case-header access-header">
          <div><div class="case-title">操作记录</div><div class="case-subtitle">访问与配置变更</div></div>
          <div class="record-type-switch">
            <span class="record-type-hint">记录类型</span>
            <el-select v-model="recordType" aria-label="记录类型" class="record-type-select" @change="handleRecordTypeChange">
              <el-option label="访问记录" value="access"/>
              <el-option label="资源变更" value="behavior"/>
            </el-select>
          </div>
        </div>
        <template v-if="recordType === 'access'">
          <div class="record-filters">
            <div class="filter-fields">
              <div class="filter-field"><span class="filter-label">任务</span><el-input v-model="accessTask" aria-label="任务" placeholder="请输入任务名称" clearable @keyup.enter="accessPage = 1; loadAccess()"/></div>
              <div class="filter-field"><span class="filter-label">执行 ID</span><el-input v-model="accessExecutionId" aria-label="执行 ID" placeholder="请输入执行 ID" clearable @keyup.enter="accessPage = 1; loadAccess()"/></div>
              <div class="filter-field"><span class="filter-label">访问人</span><el-input v-model="accessUser" aria-label="访问人" placeholder="姓名 / 统一号（模糊）" clearable @keyup.enter="accessPage = 1; loadAccess()"/></div>
              <div class="filter-field"><span class="filter-label">执行日期</span><el-date-picker v-model="executionDateRange" aria-label="执行日期" type="daterange" value-format="YYYY-MM-DD" start-placeholder="开始日期" end-placeholder="结束日期" class="access-date"/></div>
              <div class="filter-field"><span class="filter-label">访问日期</span><el-date-picker v-model="accessDateRange" aria-label="访问日期" type="daterange" value-format="YYYY-MM-DD" start-placeholder="开始日期" end-placeholder="结束日期" class="access-date"/></div>
              <div class="filter-field"><span class="filter-label">环境</span><el-select v-model="accessEnvironment" aria-label="访问记录环境"><el-option label="生产环境" value="prod"/><el-option label="开发环境" value="dev"/><el-option label="全部环境" value="ALL"/></el-select></div>
            </div>
            <div class="filter-footer"><span class="filter-hint">页面与通知访问记录</span><div class="filter-buttons">
              <el-button type="primary" :loading="accessLoading" @click="accessPage = 1; loadAccess()">查询</el-button>
              <el-button :loading="accessLoading" @click="accessPage = 1; loadAccess()">刷新</el-button>
              <el-button @click="exportAccess">导出记录</el-button>
            </div></div>
          </div>
          <div class="operation-table-wrap"><el-table height="100%" class="access-table" :data="accessRows" v-loading="accessLoading" stripe border empty-text="暂无访问埋点"><el-table-column label="任务类型" min-width="120"><template #default="s">{{ s.row.executionType === 'LONG_TASK' ? '长任务流程' : '独立任务' }}</template></el-table-column><el-table-column label="任务" min-width="220" show-overflow-tooltip><template #default="s">{{ s.row.taskDisplayName || '-' }}{{ s.row.executionAt ? `（${dayjs(s.row.executionAt).format('YYYY-MM-DD')}）` : '' }}</template></el-table-column><el-table-column prop="executionId" label="执行ID" min-width="100"/><el-table-column label="执行时间" min-width="185"><template #default="s">{{ formatAccessDateTime(s.row.executionAt) }}</template></el-table-column><el-table-column label="人员" min-width="180"><template #default="s">{{ s.row.userName ? `${s.row.userName}(${s.row.userId})` : (s.row.userId || '-') }}</template></el-table-column><el-table-column label="来源" min-width="130"><template #default="s">{{s.row.source === 'PAGE' ? '页面点击' : '通知点击'}}</template></el-table-column><el-table-column label="状态" min-width="155"><template #default="s"><span :class="['access-status', s.row.loggedIn || s.row.eventType === 'LOGIN_VIEW' ? 'is-success' : 'is-muted']">{{s.row.eventType === 'LOGIN_VIEW' ? '登录后查看' : s.row.loggedIn ? '已登录点击' : '仅点击未登录'}}</span></template></el-table-column><el-table-column label="访问时间" min-width="210"><template #default="s">{{ formatAccessDateTime(s.row.latestEventAt) }}</template></el-table-column></el-table>
          </div>
          <div class="behavior-pagination access-pagination"><el-pagination v-model:current-page="accessPage" :page-size="accessPageSize" :total="accessTotal" :page-sizes="[10, 20, 50, 100]" :disabled="accessLoading" layout="total, sizes, prev, pager, next, jumper" @size-change="changeAccessPageSize" @current-change="loadAccess"/></div>
        </template>
        <template v-else>
          <div class="record-filters">
            <div class="filter-fields">
              <div class="filter-field"><span class="filter-label">资源范围</span><el-select v-model="behavior.resourceType" aria-label="资源范围" @change="behavior.page = 1; loadBehavior()"><el-option label="长任务和 Python 脚本" value="all"/><el-option label="Python 脚本" value="python_page"/><el-option label="长任务" value="long_task_flow"/></el-select></div>
              <div class="filter-field"><span class="filter-label">操作类型</span><el-select v-model="behavior.operationType" aria-label="操作类型" clearable placeholder="全部操作类型"><el-option label="新增" value="create"/><el-option label="编辑" value="update"/><el-option label="删除" value="delete"/></el-select></div>
              <div class="filter-field"><span class="filter-label">修改人</span><el-input v-model="behavior.operatorKeyword" aria-label="修改人" placeholder="姓名 / 工号" clearable @keyup.enter="behavior.page = 1; loadBehavior()"/></div>
              <div class="filter-field"><span class="filter-label">资源名称</span><el-input v-model="behavior.resourceKeyword" aria-label="资源名称" placeholder="长任务名称 / Python 脚本" clearable @keyup.enter="behavior.page = 1; loadBehavior()"/></div>
              <div class="filter-field"><span class="filter-label">修改日期</span><el-date-picker v-model="behaviorDateRange" aria-label="修改日期" type="daterange" value-format="YYYY-MM-DD" start-placeholder="开始日期" end-placeholder="结束日期" class="access-date"/></div>
              <div class="filter-field"><span class="filter-label">环境</span><el-select v-model="behavior.environment" aria-label="资源变更环境"><el-option label="生产环境" value="prod"/><el-option label="开发环境" value="dev"/><el-option label="全部环境" value="ALL"/></el-select></div>
            </div>
            <div class="filter-footer"><span class="filter-hint">按次统计修改记录，历史数据保留两个月；修改内容仅展示两行摘要，完整前后值可查看详情</span><div class="filter-buttons">
              <el-button type="primary" :loading="behaviorLoading" @click="behavior.page=1; loadBehavior()">查询</el-button>
              <el-button plain :loading="behaviorLoading" @click="behavior.page = 1; loadBehavior()">刷新</el-button>
              <el-button :loading="behaviorExporting" @click="exportBehavior">导出筛选结果</el-button>
            </div></div>
          </div>
          <div class="behavior-table-wrap">
            <el-table height="100%" class="behavior-table" :data="behavior.items" v-loading="behaviorLoading" stripe border empty-text="暂无修改记录">
              <el-table-column label="修改时间" width="180"><template #default="s">{{ formatBehaviorTime(s.row.modification_time || s.row.created_at) }}</template></el-table-column>
              <el-table-column prop="operatorDisplayName" label="修改人" min-width="170" show-overflow-tooltip/>
              <el-table-column label="长任务名称 / Python脚本" min-width="240"><template #default="s"><span class="behavior-resource-type">{{ s.row.resource_type === 'long_task_flow' ? '长任务' : 'Python脚本' }}</span>{{ s.row.resource_name }}</template></el-table-column>
              <el-table-column label="修改内容" min-width="420"><template #default="s"><div class="behavior-content-summary">{{ s.row.change_summary || s.row.operation_summary || '-' }}</div></template></el-table-column>
              <el-table-column label="操作类型" width="90"><template #default="s">{{ operationLabel(s.row.operation_type) }}</template></el-table-column>
              <el-table-column label="详情" width="100" fixed="right"><template #default="s"><el-button link type="primary" @click="openBehaviorDetail(s.row)">查看详情</el-button></template></el-table-column>
            </el-table>
          </div>
          <div class="behavior-pagination"><el-pagination v-model:current-page="behavior.page" :page-size="behavior.pageSize" :total="behavior.total" :page-sizes="[10, 20, 50, 100]" :disabled="behaviorLoading" layout="total, sizes, prev, pager, next, jumper" @size-change="changeBehaviorPageSize" @current-change="loadBehavior"/></div>
        </template>
        <el-dialog v-model="behaviorDetailVisible" title="变更详情" width="780px" class="behavior-detail-dialog"><div v-loading="behaviorDetailLoading" class="behavior-detail"><template v-if="behaviorDetail.event"><div class="behavior-detail-head"><div class="behavior-detail-resource">{{ behaviorDetail.event.resource_name }}</div><el-tag size="small" :type="operationTagType(behaviorDetail.event.operation_type)">{{ operationLabel(behaviorDetail.event.operation_type) }}</el-tag><span class="behavior-detail-time">{{ formatBehaviorTime(behaviorDetail.event.created_at) }}</span></div><div v-if="behaviorDetail.details?.length" class="behavior-detail-summary">{{ behaviorSummary(behaviorDetail.event, behaviorDetail.details) }}</div><el-empty v-if="!behaviorDetail.details?.length" description="该操作未产生字段级变更" :image-size="70"/><template v-else><div class="behavior-change-list"><div v-for="(item, index) in behaviorDetail.details.filter((x:any) => !isSnapshot(x))" :key="index" class="behavior-change-item"><div class="behavior-change-title"><span class="behavior-change-index">{{ String(Number(index) + 1).padStart(2, '0') }}</span><span>{{ fieldLabel(item) }}</span><span class="behavior-change-type">{{ changeAction(item) }}</span></div><div class="behavior-change-values"><div class="behavior-before"><span class="behavior-change-label">修改前</span><span class="behavior-change-value">{{ displayChangeValue(item.before_value, '空') }}</span></div><div class="behavior-change-arrow">→</div><div class="behavior-after"><span class="behavior-change-label">修改后</span><span class="behavior-change-value">{{ displayChangeValue(item.after_value, '空') }}</span></div></div></div><div v-for="item in behaviorDetail.details.filter((x:any) => isSnapshot(x))" :key="'summary-' + item.detail_no" class="behavior-change-item"><div class="behavior-change-title"><span class="behavior-change-index">配置</span><span>配置变更摘要</span><span class="behavior-change-type">已解析</span></div><div class="behavior-readable-diff"><div v-for="line in snapshotDiff(item)" :key="line">{{ line }}</div><div v-if="!snapshotDiff(item).length">未识别到可读字段变化，请展开完整快照查看。</div></div></div></div><el-collapse v-if="behaviorDetail.details.some((x:any) => isSnapshot(x))" class="behavior-raw-collapse"><el-collapse-item title="查看完整配置快照" name="raw"><div v-for="item in behaviorDetail.details.filter((x:any) => isSnapshot(x))" :key="item.detail_no" class="behavior-raw-snapshot"><div class="behavior-raw-title">{{ item.before_value === '（初始）' ? '修改后完整配置' : '修改前 / 修改后完整配置' }}</div><div class="behavior-change-values"><pre class="behavior-change-value behavior-before">{{ displayChangeValue(item.before_value, '空') }}</pre><div class="behavior-change-arrow">→</div><pre class="behavior-change-value behavior-after">{{ displayChangeValue(item.after_value, '空') }}</pre></div></div></el-collapse-item></el-collapse></template></template></div></el-dialog>
      </div>

      <!-- 案例信息面板 -->
      <div v-if="activeTab === 'cases'" class="case-panel">
        <div class="case-header">
          <div>
            <div class="case-title">案例信息</div>
            <div class="case-subtitle">Conversation Cases</div>
          </div>
          <div class="case-actions">
            <span v-if="caseError" class="case-error">⚠ {{ caseError }}</span>
            <el-button size="small" :loading="caseLoading" @click="loadCases">刷新</el-button>
          </div>
        </div>

        <div class="case-table-wrap">
          <el-table :data="cases" v-loading="caseLoading" stripe border style="width: 100%" empty-text="暂无案例信息">
            <el-table-column prop="caseName" label="案例名称" min-width="150" show-overflow-tooltip />
            <el-table-column label="创建时间" width="180">
              <template #default="{ row }">{{ formatCaseTime(row.createdAt) }}</template>
            </el-table-column>

            <!-- 最近比较时间 -->
            <el-table-column label="最近比较时间" width="180">
              <template #default="{ row }">
                {{ row.executeRecords && row.executeRecords.length > 0 ? formatCaseTime(row.executeRecords[0].executeTime) : '-' }}
              </template>
            </el-table-column>

            <!-- 比较结果 -->
            <el-table-column label="比较结果" width="120" align="center">
              <template #default="{ row }">
                <template v-if="row.executeRecords && row.executeRecords.length > 0">
                  <el-tag :type="getResultTagType(row.executeRecords[0].result)" size="small" effect="light">
                    {{ getResultLabel(row.executeRecords[0].result) }}
                  </el-tag>
                </template>
                <span v-else>-</span>
              </template>
            </el-table-column>

            <el-table-column label="操作" width="260" align="center" fixed="right">
              <template #default="{ row }">
                <!-- 查看最近执行情况 -->
                <el-dropdown v-if="row.executeRecords && row.executeRecords.length > 0" trigger="click" @command="(cmd: ExecuteRecord) => handleViewExecution(row, cmd)">
                  <el-button type="primary" link size="small">查看最近执行情况<el-icon class="el-icon--right"><arrow-down /></el-icon></el-button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-for="record in row.executeRecords" :key="record.compareResultID" :command="record">
                        <div class="dropdown-item-content">
                          <span>{{ formatCaseTime(record.executeTime) }}</span>
                          <span v-if="record.result" class="record-result" :class="record.result === '成功' ? 'text-success' : 'text-danger'">
                            ({{ record.result }})
                          </span>
                        </div>
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <el-button v-else type="primary" link size="small" disabled>暂无执行记录</el-button>

                <!-- 删除按钮 -->
                <el-button
                    type="danger"
                    link
                    size="small"
                    @click="removeCase(row)"
                >删除</el-button>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>
    </main>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { listConversations, exportConversations } from '../api/trace';
import { setConversationAsCase, listConversationCases, deleteConversationCase } from '../api/skillRecord';
import type { Conversation, TraceStatus } from '../types/trace';
import { STATUS_TAG_TYPE } from '../types/trace';
import dayjs from 'dayjs';
import { getLoggedInUserId } from '../utils/auth';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Download, Refresh, Search } from '@element-plus/icons-vue';
import LongTaskNodeLogPanel from '../components/LongTaskNodeLogPanel.vue';

const router = useRouter();
const route = useRoute();

// ==================== 通用状态 ====================
const activeTab = ref<'sessions' | 'nodeLogs' | 'cases' | 'access' | 'behavior'>('sessions');
const recordType = ref<'access' | 'behavior'>('access');
const recordTypeHint = ref('记录用户从页面或通知点击进入任务时的来源、登录状态与访问时间');
function handleRecordTypeChange(type: 'access' | 'behavior') {
  if (type === 'access') {
    recordTypeHint.value = '记录用户从页面或通知点击进入任务时的来源、登录状态与访问时间';
    loadAccess();
  } else {
    recordTypeHint.value = '记录 Python 脚本与长任务配置的新增、编辑、删除等变更操作';
    behavior.value.page = 1;
    loadBehavior();
  }
}
function loadCurrentOperationRecords() {
  if (recordType.value === 'access') loadAccess();
  else loadBehavior();
}
const behaviorLoading = ref(false);
const behaviorDetailVisible = ref(false);
const behaviorDetailLoading = ref(false);
const behaviorDetail = ref<any>({ event: null, details: [] });
const operationLabel = (value: string) => ({ create: '新增', update: '编辑', delete: '删除' }[value] || value || '-');
const resultLabel = (value: string) => ({ success: '成功', failed: '失败' }[value] || value || '-');
const operationTagType = (value: string) => ({ create: 'success', update: 'warning', delete: 'danger' }[value] || 'info');
function displayChangeValue(value: unknown, emptyText = '空') {
  if (value === null || value === undefined || value === '') return emptyText;
  const raw = String(value);
  if (!raw.trim() || raw === '（初始）') return emptyText;
  try {
    const parsed = JSON.parse(raw);
    return typeof parsed === 'object' ? JSON.stringify(parsed, null, 2) : String(parsed);
  } catch { return raw; }
}
function fieldLabel(item: any) {
  return ({ name: '流程名称', description: '描述', task_question: '任务问题', triggers: '触发关键词', nodes: '执行节点', enabled: '启用状态', script_content: '脚本内容', script_id: '脚本标识', params_schema: '参数配置', definition: '完整配置' } as Record<string, string>)[item.field_name] || item.field_label || item.field_name;
}
function isSnapshot(item: any) { return item.field_name === 'definition' || item.field_name === 'script_content'; }
function auditComparable(value: unknown): string {
  return value == null || (typeof value === 'string' && (!value.trim() || value === '（初始）')) ? '' : JSON.stringify(value);
}
function snapshotDiff(item: any): string[] {
  if (item.field_name === 'script_content') return ['脚本源码已修改（完整内容请展开快照查看）'];
  let before: any, after: any;
  try { before = JSON.parse(item.before_value); after = JSON.parse(item.after_value); } catch { return []; }
  const lines: string[] = [];
  const labels: Record<string, string> = { name: '流程名称', description: '描述', taskQuestion: '任务问题', enabled: '启用状态', scheduleRules: '调度规则', summaryQuestionTemplate: '汇总问题模板' };
  Object.keys(labels).forEach(k => { if (auditComparable(before?.[k]) !== auditComparable(after?.[k])) lines.push(`${labels[k]}：${displayChangeValue(before?.[k], '空')} → ${displayChangeValue(after?.[k], '空')}`); });
  const nodeMap = (nodes: any[]) => new Map<string, any>(nodes.map((n: any) => [String(n.nodeKey), n] as [string, any]));
  const bn = nodeMap(before?.nodes || []);
  const an = nodeMap(after?.nodes || []);
  an.forEach((n: any, key: string) => { if (!bn.has(key)) lines.push(`新增执行节点：${n.nodeName || key}`); else if (JSON.stringify(bn.get(key)) !== JSON.stringify(n)) lines.push(`修改执行节点：${n.nodeName || key}`); });
  bn.forEach((n: any, key: string) => { if (!an.has(key)) lines.push(`删除执行节点：${n.nodeName || key}`); });
  if (JSON.stringify(before?.triggers) !== JSON.stringify(after?.triggers)) lines.push('触发关键词已修改');
  return lines;
}
function changeAction(item: any) {
  const type = item.change_type;
  if (type === 'create') return '已新增';
  if (type === 'delete') return '已删除';
  return '已修改';
}
function behaviorSummary(event: any, details: any[]) {
  const action = operationLabel(event.operation_type);
  const names = details.slice(0, 3).map(fieldLabel).join('、');
  const suffix = details.length > 3 ? `等 ${details.length} 个字段` : `${details.length} 个字段`;
  return `${action}“${event.resource_name}”，${action === '删除' ? '原记录已移除' : `共${suffix}：${names}`}`;
}
const formatBehaviorTime = (value: string) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '-';
async function openBehaviorDetail(row: any) {
  behaviorDetailVisible.value = true;
  behaviorDetailLoading.value = true;
  behaviorDetail.value = { event: row, details: [] };
  try {
    const r = await fetch('/api/session-records/behavior/' + encodeURIComponent(row.event_id));
    if (!r.ok) throw new Error('详情加载失败');
    const detail = await r.json();
    detail.details = (detail.details || []).filter((item: any) => isSnapshot(item) || auditComparable(item.before_value) !== auditComparable(item.after_value));
    behaviorDetail.value = detail;
  } catch (e) { ElMessage.error(e instanceof Error ? e.message : '详情加载失败'); }
  finally { behaviorDetailLoading.value = false; }
}
const behavior = ref({ resourceType: 'all', environment: '', operationType: 'update', operatorKeyword: '', resourceKeyword: '', keyword: '', page: 1, pageSize: 20, total: 0, items: [] as any[] });
const behaviorDateRange = ref<string[] | null>([]);
const behaviorExporting = ref(false);
let behaviorRequest = 0;
function behaviorQuery(includePage = true) {
  const b = behavior.value;
  const query = new URLSearchParams({ resourceType: b.resourceType, environment: b.environment });
  if (includePage) { query.set('page', String(b.page)); query.set('pageSize', String(b.pageSize)); }
  if (b.operationType) query.set('operationType', b.operationType);
  if (b.operatorKeyword.trim()) query.set('operatorKeyword', b.operatorKeyword.trim());
  if (b.resourceKeyword.trim()) query.set('resourceKeyword', b.resourceKeyword.trim());
  if (b.keyword.trim()) query.set('keyword', b.keyword.trim());
  if (behaviorDateRange.value?.length === 2) {
    query.set('startTime', behaviorDateRange.value[0]); query.set('endTime', behaviorDateRange.value[1]);
  }
  return query;
}
async function loadBehavior() {
  const request = ++behaviorRequest;
  behaviorLoading.value = true;
  try {
    const response = await fetch('/api/session-records/behavior?' + behaviorQuery());
    if (!response.ok) throw new Error('修改记录加载失败');
    const data = await response.json();
    if (request !== behaviorRequest) return;
    behavior.value.items = data.items || []; behavior.value.total = data.total || 0;
  } catch (error) {
    if (request !== behaviorRequest) return;
    behavior.value.items = []; behavior.value.total = 0;
    ElMessage.error(error instanceof Error ? error.message : '修改记录加载失败');
  } finally { if (request === behaviorRequest) behaviorLoading.value = false; }
}
async function exportBehavior() {
  if (behaviorExporting.value) return;
  behaviorExporting.value = true;
  try {
    const response = await fetch('/api/session-records/behavior/export?' + behaviorQuery(false));
    if (!response.ok) {
      let message = '导出失败，请重试';
      try { const detail = await response.json(); message = detail.detail || detail.message || message; } catch {}
      throw new Error(message);
    }
    const url = URL.createObjectURL(await response.blob());
    const anchor = document.createElement('a');
    anchor.href = url; anchor.download = `长任务及Python脚本修改统计_${dayjs().format('YYYYMMDDHHmmss')}.csv`;
    document.body.appendChild(anchor); anchor.click(); anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch (error) { ElMessage.error(error instanceof Error ? error.message : '导出失败'); }
  finally { behaviorExporting.value = false; }
}
const accessRows = ref<any[]>([]);
const accessPage = ref(1);
const accessPageSize = ref(20);
const accessTotal = ref(0);
const accessLoading = ref(false);
const accessTask = ref('');
const accessExecutionId = ref('');
const accessUser = ref('');
const accessEnvironment = ref('');
const executionDateRange = ref<string[]>([]);
const accessDateRange = ref<string[]>([]);

function changeAccessPageSize(size: number) {
  accessPageSize.value = size;
  accessPage.value = 1;
  loadAccess();
}
function changeBehaviorPageSize(size: number) {
  behavior.value.pageSize = size;
  behavior.value.page = 1;
  loadBehavior();
}
async function loadAccess() {
  accessLoading.value = true;
  try {
    const params = new URLSearchParams({ page: String(accessPage.value), pageSize: String(accessPageSize.value) });
    const userId = accessUser.value.trim();
    if (userId) params.set('userId', userId);
    if (accessTask.value.trim()) params.set('taskName', accessTask.value.trim());
    if (accessExecutionId.value.trim()) params.set('executionId', accessExecutionId.value.trim());
    params.set('environment', accessEnvironment.value.trim()); if (executionDateRange.value.length === 2) { params.set('executionFrom', executionDateRange.value[0]); params.set('executionTo', executionDateRange.value[1]); } if (accessDateRange.value.length === 2) { params.set('accessFrom', accessDateRange.value[0]); params.set('accessTo', accessDateRange.value[1]); }
    const response = await fetch('/api/notification-access/link-clicks?' + params, { headers: { 'X-User-Id': getLoggedInUserId() || '' } });
    if (!response.ok) throw new Error('查询失败(' + response.status + ')');
    const data = await response.json();
    accessRows.value = data.items || [];
    accessTotal.value = data.total || 0;
  } catch (e) { ElMessage.error(e instanceof Error ? e.message : '访问埋点查询失败'); }
  finally { accessLoading.value = false; }
}

async function exportAccess() {
  const params = new URLSearchParams();
  const userId = accessUser.value.trim();
  if (userId) params.set('userId', userId);
  if (accessTask.value.trim()) params.set('taskName', accessTask.value.trim());
  if (accessExecutionId.value.trim()) params.set('executionId', accessExecutionId.value.trim());
  params.set('environment', accessEnvironment.value.trim()); if (executionDateRange.value.length === 2) { params.set('executionFrom', executionDateRange.value[0]); params.set('executionTo', executionDateRange.value[1]); } if (accessDateRange.value.length === 2) { params.set('accessFrom', accessDateRange.value[0]); params.set('accessTo', accessDateRange.value[1]); }
  const response = await fetch('/api/notification-access/link-clicks/export?' + params, { headers: { 'X-User-Id': getLoggedInUserId() || '' } });
  if (!response.ok) { ElMessage.error('导出失败'); return; }
  const blob = await response.blob();
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a'); anchor.href = url; anchor.download = `长任务访问埋点${dayjs().format('YYYYMMDDHHmmss')}.csv`; anchor.click(); URL.revokeObjectURL(url);
}

const loading = ref(false);
const error = ref<string | null>(null);
const lastUpdated = ref('');

// ==================== 会话历史状态 ====================
const sessionEnvironment = ref('');
const conversations = ref<Conversation[]>([]);
const total = ref(0);
const currentPage = ref(1);
const pageSize = 20;
const searchKeyword = ref('');
const selectedUserId = ref<string>('');
const scope = ref<'mine' | 'all'>((route.query.scope as 'mine' | 'all') || 'mine');
const caseLoadingId = ref<string | null>(null);
const caseConversationIds = ref<Set<string>>(new Set());
let caseQueryVersion = 0;

// ==================== 案例信息状态 ====================
interface ExecuteRecord {
  compareResultID: string;
  executeTime: string;
  result?: string;
}

interface CaseItem {
  id: string | number;
  caseName: string;
  createdAt: string;
  conversationId: string;
  executeRecords?: ExecuteRecord[];
}

const cases = ref<CaseItem[]>([]);
const caseLoading = ref(false);
const caseError = ref<string | null>(null);

// ==================== 核心逻辑 ====================

async function loadCases() {
  caseLoading.value = true;
  caseError.value = null;
  try {
    const owner = getLoggedInUserId() || '';

    // 🌟 核心修改：复用封装好的 API，不再手写 fetch，避免绕过动态配置和跨域处理
    const list = await listConversationCases(owner);

    // 解构嵌套的 qaStandard 和 executeRecords
    cases.value = list.map((item: any) => {
      const qa = item.qaStandard || {};
      return {
        id: qa.id || qa.stdCode,
        caseName: qa.stdCode || qa.caseName || '未命名',
        createdAt: qa.createdAt,
        conversationId: qa.conversationId || '', // 🌟 提取并保存 conversationId
        executeRecords: item.executeRecords || []
      };
    });
  } catch (e: any) {
    caseError.value = e?.message || '案例信息加载失败';
  } finally {
    caseLoading.value = false;
  }
}

async function removeCase(row: CaseItem) {
  try {
    await ElMessageBox.confirm(`确定删除案例「${row.caseName}」吗？`, '删除确认', { type: 'warning' });

    const targetId = String(row.conversationId ?? '');
    if (!targetId) throw new Error('缺少会话 ID，无法删除');

    await deleteConversationCase(targetId);

    ElMessage.success('已删除');
    await loadCases(); // 刷新列表

    // 如果当前会话列表有数据，也同步刷新一下状态
    if (conversations.value.length > 0) {
      refreshCaseState().catch(() => undefined);
    }
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') {
      ElMessage.error(e?.message || '删除失败');
    }
  }
}

function handleViewExecution(row: CaseItem, record: ExecuteRecord) {
  router.push({
    path: `/compare-result/${record.compareResultID}`,
    query: { ...route.query, tab: 'cases' }
  });
}

function getResultTagType(result?: string) {
  if (result === '成功') return 'success';
  if (result === '失败') return 'danger';
  return 'info';
}

function getResultLabel(result?: string) {
  return result || '-';
}

// ==================== 会话历史原有逻辑 ====================
function caseOwner(row: Conversation): string {
  return row.userId || getLoggedInUserId() || '';
}

async function refreshCaseState() {
  const version = ++caseQueryVersion;
  try {
    const owners = [...new Set(conversations.value.map(caseOwner))];
    if (owners.some(owner => !owner)) throw new Error('缺少案例所属用户，无法查询案例');

    // 复用封装好的 API
    const lists = await Promise.all(owners.map(listConversationCases));
    if (version !== caseQueryVersion) return;

    // 🌟 关键修复：正确解析 API 返回的结构（兼容后端嵌套 qaStandard 的情况）
    caseConversationIds.value = new Set(
        lists.flat().map((item: any) => item.qaStandard?.conversationId || item.conversationId).filter(Boolean)
    );
  } catch (e) {
    if (version === caseQueryVersion) ElMessage.error(e instanceof Error ? e.message : '查询案例失败');
    throw e;
  }
}

async function cancelCase(row: Conversation) {
  if (caseLoadingId.value !== null) return;
  caseLoadingId.value = row.conversationId;
  try {
    const message = await deleteConversationCase(row.conversationId);
    ++caseQueryVersion;
    caseConversationIds.value = new Set([...caseConversationIds.value].filter(id => id !== row.conversationId));
    ElMessage.success(message);
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '取消案例失败');
  } finally {
    caseLoadingId.value = null;
  }
}

async function setAsCase(row: Conversation) {
  if (row.status !== 'SUCCESS' || caseLoadingId.value !== null) return;
  caseLoadingId.value = row.conversationId;
  const defaultCode = row.agentName || 'conversation-case';
  try {
    const result = await ElMessageBox.prompt('请输入案例标准编码（stdCode）', '设为案例', {
      inputValue: defaultCode,
      inputPlaceholder: '例如 newTESTCODE1',
      confirmButtonText: '提交',
      cancelButtonText: '取消',
      inputValidator: (value: string) => value.trim() ? true : '标准编码不能为空',
    });

    const message = await setConversationAsCase(row.conversationId, result.value.trim(), caseOwner(row));
    ++caseQueryVersion;
    caseConversationIds.value = new Set([...caseConversationIds.value, row.conversationId]);
    ElMessage.success(message);

    // 顺便刷新一下后端的案例状态，保证多端数据一致性
    await refreshCaseState().catch(() => undefined);
  } catch (e: any) {
    if (e === 'cancel' || e === 'close') return;
    ElMessage.error(e?.message || '设为案例失败');
  } finally {
    caseLoadingId.value = null;
  }
}

const sessionDates = ref<string[] | null>(null);
const exportingSessions = ref(false);

function sessionFilters() {
  return {
    scope: scope.value,
    environment: sessionEnvironment.value,
    userId: scope.value === 'mine' ? getLoggedInUserId() || undefined : selectedUserId.value.trim() || undefined,
    keyword: searchKeyword.value.trim() || undefined,
    startDate: sessionDates.value?.[0],
    endDate: sessionDates.value?.[1],
  };
}

async function downloadSessions() {
  if (exportingSessions.value) return;
  exportingSessions.value = true;
  try {
    const filters = sessionFilters();
    const blob = await exportConversations(filters);
    if (!blob) return ElMessage.info('当前筛选条件下没有可导出的问答');
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    const dates = filters.startDate && filters.endDate
      ? [filters.startDate, filters.endDate].join('_').replaceAll('-', '') : '全部日期';
    link.href = url;
    link.download = `会话历史_${dates}.xlsx`;
    document.body.appendChild(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    ElMessage.success('会话历史已生成');
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '导出失败，请重试');
  } finally {
    exportingSessions.value = false;
  }
}

function resetSessions() {
  selectedUserId.value = '';
  searchKeyword.value = '';
  sessionDates.value = null;
  sessionEnvironment.value = accessEnvironment.value || 'dev';
  scope.value = 'mine';
  handleUserFilter();
}

function syncQuery() {
  const f = sessionFilters();
  const query = { ...route.query, scope: f.scope, environment: f.environment,
    user: f.scope === 'all' ? f.userId : undefined, q: f.keyword,
    startDate: f.startDate, endDate: f.endDate, page: currentPage.value > 1 ? String(currentPage.value) : undefined };
  // 路由变化时由 watch 发起唯一一次查询，原条件刷新则直接请求。
  if (router.resolve({ query }).fullPath === route.fullPath) void refreshConversations();
  else void router.replace({ query });
}

function applyRouteState() {
  const { startDate, endDate } = route.query;
  sessionDates.value = typeof startDate === 'string' && typeof endDate === 'string' ? [startDate, endDate] : null;
  sessionEnvironment.value = (route.query.environment as string) || accessEnvironment.value || 'dev';
  scope.value = route.query.scope === 'all' ? 'all' : 'mine';
  selectedUserId.value = (route.query.user as string) || '';
  searchKeyword.value = (route.query.q as string) || '';
  currentPage.value = Math.max(1, Number(route.query.page) || 1);
}

function statusTagType(status: TraceStatus) {
  return STATUS_TAG_TYPE[status] ?? 'info';
}

function statusLabel(status: TraceStatus): string {
  const map: Record<string, string> = {
    SUCCESS: '成功', ERROR: '异常', TIMEOUT: '超时', RUNNING: '运行中',
  };
  return map[status] ?? status;
}

function formatTime(ts: string): string {
  if (!ts) return '-';
  return dayjs(ts).format('YYYY-MM-DD HH:mm:ss');
}

function formatAccessDateTime(ts?: string): string {
  return ts ? dayjs(ts).format('YYYY-MM-DD HH:mm:ss') : '-';
}

function formatCaseTime(ts: string): string {
  if (!ts) return '-';
  return dayjs(ts).format('YYYY/MM/DD HH:mm');
}

function formatDuration(ms: number): string {
  if (ms == null || ms === 0) return '-';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  return `${(ms / 1000).toFixed(2)}s`;
}

let sessionRequest = 0;
async function refreshConversations() {
  const request = ++sessionRequest;
  loading.value = true;
  error.value = null;
  try {
    const f = sessionFilters();
    const data = await listConversations(undefined, f.userId, f.keyword, currentPage.value - 1,
      pageSize, f.environment, f.startDate, f.endDate);
    if (request !== sessionRequest) return;
    conversations.value = data.conversations ?? [];
    total.value = data.total ?? 0;
    // 案例状态属于列表的附加信息，后台刷新，避免案例服务变慢时阻塞会话列表首屏。
    void refreshCaseState().catch(() => undefined);
    lastUpdated.value = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  } catch (e: any) {
    if (request === sessionRequest) error.value = '会话列表加载失败';
  } finally {
    if (request === sessionRequest) loading.value = false;
  }
}

function handleUserFilter() {
  currentPage.value = 1;
  syncQuery();
}

function handlePageChange(page: number) {
  currentPage.value = page;
  syncQuery();
}

function handleRowClick(row: Conversation) {
  goDetail(row.conversationId);
}

async function goDetail(conversationId: string) {
  if (!conversationId) return ElMessage.error('缺少会话 ID，无法打开详情');
  try {
    const failed = await router.push({ path: `/sessions/${encodeURIComponent(conversationId)}`, query: { ...route.query } });
    if (failed && route.name !== 'SessionDetail') ElMessage.error('未能进入详情页，请重试');
  } catch {
    ElMessage.error('详情页加载失败，请刷新页面后重试');
  }
}

onMounted(async () => {
  try { const response = await fetch('/api/notification-access/environment', { headers: { 'X-User-Id': getLoggedInUserId() || '' } }); if (response.ok) accessEnvironment.value = (await response.json()).environment || 'dev'; } catch { accessEnvironment.value = 'dev'; }
  behavior.value.environment = accessEnvironment.value || 'dev';
  applyRouteState();
  refreshConversations();
  if (activeTab.value === 'behavior') loadCurrentOperationRecords();
});

watch(() => route.query, () => {
  if (route.name === 'SessionHistory') { applyRouteState(); refreshConversations(); }
});

watch(activeTab, (tab) => {
  if (tab === 'cases' && cases.value.length === 0) loadCases();
});

// ---- Styles ----
const rootStyle: any = { display: 'flex', flexDirection: 'column', height: '100%', background: '#f1f5f9', overflow: 'hidden' };
const tableContainerStyle: any = { flex: 1, overflow: 'auto', padding: '0 20px' };
const paginationStyle: any = { display: 'flex', justifyContent: 'flex-end', alignItems: 'center', padding: '12px 20px', background: '#ffffff', borderTop: '1px solid #e2e8f0', flexShrink: 0 };
const idStyle: any = { fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', fontSize: '0.82rem', color: '#475569' };
const timeStyle: any = { fontSize: '0.82rem', color: '#475569' };

function durationStyle(ms: number): any {
  let color = '#67c23a';
  if (ms >= 10000) color = '#f56c6c';
  else if (ms >= 3000) color = '#e6a23c';
  return { fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', fontSize: '0.82rem', fontWeight: 600, color };
}
</script>

<style scoped>
.history-shell { display: flex; height: 100%; min-width: 0; }
.history-nav { width: 200px; box-sizing: border-box; background: #0f172a; color: #cbd5e1; padding: 12px; display: flex; flex-direction: column; gap: 4px; flex-shrink: 0; }
.history-nav-title { font-weight: bold; color: #fff; margin-bottom: 12px; }
.history-nav-item { width: 100%; border: 0; padding: 8px 10px; border-radius: 6px; background: transparent; color: #cbd5e1; text-align: left; font: inherit; cursor: pointer; }
.history-nav-item:hover:not(.active) { background: #1e293b; color: #fff; }
.history-nav-item.active { background: #3b82f6; color: #fff; }
.history-nav-item:focus-visible { outline: 2px solid #93c5fd; outline-offset: 2px; }
.history-content { min-width: 0; flex: 1; }
.action-buttons { display: flex; align-items: center; justify-content: center; gap: 8px; white-space: nowrap; }
.action-buttons :deep(.el-button) { margin-left: 0; }

/* 案例信息面板 */
.case-panel { flex: 1; overflow: hidden; display: flex; flex-direction: column; padding: 16px 20px; box-sizing: border-box; }
.case-header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; flex-shrink: 0; }
.access-header { gap: 16px; flex-wrap: wrap; }
.session-header { flex: none; padding: 16px 20px; background: #fff; border-bottom: 1px solid #e2e8f0; }
.session-heading, .session-filters, .session-actions, .session-date-actions { display: flex; align-items: center; gap: 10px; }
.session-heading, .session-filters { flex-wrap: wrap; }
.session-heading { margin-bottom: 14px; gap: 14px; }
.session-heading h2 { margin: 0; color: #0f172a; font-size: 18px; line-height: 1.5; }
.session-heading .session-actions { margin-left: auto; }
.session-updated, .session-error { font-size: 13px; color: #64748b; }
.session-error { color: #b91c1c; }
.session-actions :deep(.el-button + .el-button) { margin-left: 0; }
.session-filters .session-environment { flex: 0 0 130px; }
.session-filters .session-user { flex: 0 1 144px; }
.session-filters .session-keyword { flex: 1 1 235px; max-width: 360px; }
.session-date-actions { flex-wrap: wrap; flex: 0 1 428px; }
.session-filters :deep(.el-date-editor.el-range-editor) { flex: 1 1 268px; min-width: 0; width: 100%; }

.record-type-switch { display: flex; align-items: center; gap: 10px; margin-left: auto; max-width: 100%; }
.record-type-select { width: 150px; flex-shrink: 0; }
.record-type-select :deep(.el-select__wrapper) { font-weight: 600; }
.record-type-hint { color: #64748b; font-size: 12px; white-space: nowrap; flex-shrink: 0; }
.filter-field :deep(.access-date.el-date-editor) { width: 100%; min-width: 0; box-sizing: border-box; }
.access-date :deep(.el-range-input) { min-width: 0; }
.access-date :deep(.el-range-separator) { padding: 0 2px; }
.access-table { width: 100%; min-height: 240px; flex: 1; min-width: 0; border-radius: 8px; overflow: hidden; }
.access-table :deep(.el-table__header th) { background: linear-gradient(180deg, #f8fafc 0%, #eef4fb 100%); color: #334155; font-weight: 700; font-size: 13px; letter-spacing: .02em; border-bottom: 2px solid #dbe5f0; }
.access-table :deep(.el-table__cell) { padding: 13px 0; color: #475569; }
.access-table :deep(.el-table__row:hover > td) { background: #f0f7ff !important; }
.access-status { display: inline-flex; align-items: center; padding: 3px 9px; border-radius: 999px; font-size: 12px; font-weight: 600; }
.access-status.is-success { background: #ecfdf5; color: #047857; }
.access-status.is-muted { background: #f1f5f9; color: #64748b; }
.case-title { font-size: 18px; font-weight: 700; color: #0f172a; }
.case-subtitle { font-size: 11px; color: #94a3b8; margin-top: 2px; }
.case-actions { display: flex; align-items: center; gap: 12px; }
.case-error { font-size: 12px; color: #ef4444; font-weight: 500; }
.case-table-wrap { flex: 1; overflow: auto; }

/* 下拉菜单项的样式 */
.dropdown-item-content {
  display: flex;
  align-items: center;
  gap: 8px;
  justify-content: space-between;
  min-width: 140px;
}
.record-result { font-weight: 600; font-size: 12px; }
.text-success { color: #67c23a; }
.text-danger { color: #f56c6c; }

/* 操作记录：标题栏(右侧仅类型切换) + 可换行筛选区 + 表格 + 分页四个区域。 */
.behavior-panel { padding: 22px 24px 18px; background: #f8fafc; gap: 0; }
.record-filters { padding: 18px 20px 14px; margin-bottom: 14px; background: #fff; border: 1px solid #e2e8f0; border-radius: 8px; box-shadow: 0 1px 2px rgb(15 23 42 / 4%); min-width: 0; }
.filter-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 260px), 1fr)); gap: 16px 20px; }
.filter-field { display: flex; flex-direction: column; gap: 7px; min-width: 0; }
.filter-label { color: #475569; font-size: 13px; font-weight: 500; line-height: 20px; }
.filter-field :deep(.el-input), .filter-field :deep(.el-select) { width: 100%; min-width: 0; }
.filter-footer { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 12px 20px; margin-top: 18px; padding-top: 14px; border-top: 1px solid #f1f5f9; }
.filter-buttons { margin-left: auto; display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.filter-buttons :deep(.el-button) { margin-left: 0; min-width: 76px; }
.filter-hint { color: #64748b; font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.operation-panel { min-height: 0; overflow: auto; }
.operation-table-wrap { flex: 1; min-height: 240px; overflow: hidden; }
.operation-panel .record-filters { flex-shrink: 0; }
.behavior-table-wrap { flex: 1; min-height: 240px; overflow: auto; background: #fff; border: 1px solid #e2e8f0; border-radius: 8px; }
.behavior-table { min-width: 1200px; }
.behavior-content-summary { white-space: normal; overflow: hidden; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; max-height: 44px; font-size: 13px; line-height: 22px; overflow-wrap: anywhere; }
.behavior-resource-type { display: inline-block; margin-right: 8px; padding: 1px 6px; border-radius: 4px; background: #eef2ff; color: #4338ca; font-size: 12px; }
.behavior-table :deep(.el-table__header th) { background: #f8fafc; color: #475569; font-weight: 600; }
.behavior-table :deep(.el-table__cell) { padding: 11px 0; }
.behavior-change-list { display: flex; flex-direction: column; gap: 12px; padding: 4px 2px; }
.behavior-change-item { padding: 12px 14px; border: 1px solid #e2e8f0; border-radius: 8px; background: #f8fafc; }
.behavior-detail-head { display: flex; align-items: center; gap: 10px; padding: 10px 12px; margin-bottom: 12px; background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 8px; }
.behavior-detail-resource { font-size: 15px; font-weight: 650; color: #0f172a; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.behavior-detail-time { color: #64748b; font-size: 12px; white-space: nowrap; }
.behavior-detail-summary { margin: 0 2px 12px; padding: 11px 14px; border-left: 3px solid #6366f1; border-radius: 6px; background: #eef2ff; color: #3730a3; font-size: 13px; line-height: 1.6; }
.behavior-change-title { display: flex; align-items: center; gap: 7px; font-weight: 600; color: #334155; margin-bottom: 9px; }
.behavior-change-index { display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 20px; border-radius: 5px; background: #e0e7ff; color: #4338ca; font-size: 11px; font-family: ui-monospace, monospace; }
.behavior-change-type { color: #64748b; font-weight: 400; font-size: 12px; }
.behavior-change-values { display: grid; grid-template-columns: 1fr 24px 1fr; gap: 10px; align-items: center; }
.behavior-change-arrow { color: #94a3b8; text-align: center; font-size: 18px; }
.behavior-change-values > div { min-width: 0; }
.behavior-change-label { display: block; color: #64748b; font-size: 12px; margin-bottom: 4px; }
.behavior-change-value { display: block; min-height: 20px; max-height: 180px; overflow: auto; padding: 8px 10px; background: #fff; border: 1px solid #e2e8f0; border-radius: 6px; color: #0f172a; white-space: pre-wrap; word-break: break-word; font-family: inherit; line-height: 1.55; }
.behavior-before .behavior-change-value { background: #fff7ed; border-color: #fed7aa; color: #9a3412; }
.behavior-after .behavior-change-value { background: #f0fdf4; border-color: #bbf7d0; color: #166534; }
.behavior-pagination { flex-shrink: 0; display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; padding: 14px 2px 0; color: #64748b; font-size: 13px; }
.behavior-pagination :deep(.el-pagination) { padding: 0; flex-wrap: wrap; row-gap: 8px; }
@media (max-width: 900px) {
  .session-header { padding: 12px; }
  .session-heading { gap: 8px; margin-bottom: 10px; }
  .session-filters .session-keyword { max-width: none; }
  .session-date-actions { flex-grow: 1; }
  .access-header { align-items: flex-start; flex-wrap: wrap; }
  .record-type-switch { width: 100%; justify-content: flex-end; }
  .record-type-hint { font-size: 11px; }
  .behavior-panel { padding: 16px; }
  .record-filters { padding: 16px; }
  .filter-buttons { margin-left: 0; width: 100%; }
  .filter-buttons :deep(.el-button) { flex: 1; }
}
</style>
