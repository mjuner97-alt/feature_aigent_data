
/** 例会材料接口层，统一处理材料导入、配置、反馈、附件及结果导出请求。 */
import type { PptBatch, PptBatchSummary, PptFinding, PptSectionWork, PptSlide, PptVersion, PptVersionWork } from '../types/pptAnomaly';
const base='/api/ppt-anomaly';
export const pptNotificationTypeLabels = {
  INITIAL_ANALYSIS: '首次分析通知',
  REANALYSIS: '重新分析通知',
  NO_FEEDBACK_REQUIRED: '无需反馈通知',
  ASSIGNMENT_CHANGE: '经办人调整',
  OVERDUE_REMINDER: '逾期催复',
  COMPLETION_REPORT: '自动完成报告',
  SUPERVISOR_REPORT: '组织督办通知',
  MANUAL_REPORT: '手动发送报告',
  UNKNOWN: '类型未识别',
} as const;
export type PptNotificationType = keyof typeof pptNotificationTypeLabels;

export interface PptSentMail {
  id: number; batchName: string; versionNo: number; fileName: string; department: string;
  subject: string; to: string[]; cc: string[]; sentAt: string; notificationType: PptNotificationType;
}
export interface PptSentMailPage {
  rows: PptSentMail[];
  total: number;
  names: Record<string, string>;
  filters: { batchId: number; batchName: string; versionId: number; versionNo: number }[];
}

/** 读取已送达通知列表及可选的筛选项，支持取消请求。 */
export async function getPptSentMailPage(page: number, batchId?: number, versionId?: number,
  includeFilters = true, signal?: AbortSignal, notificationType?: PptNotificationType) {
  const query = new URLSearchParams({ page: String(page), includeFilters: String(includeFilters) });
  if (batchId !== undefined) query.set('batchId', String(batchId));
  if (versionId !== undefined) query.set('versionId', String(versionId));
  if (notificationType !== undefined) query.set('notificationType', notificationType);
  return parse<PptSentMailPage>(await fetch(`${base}/notifications?${query}`, {
    headers: headers(), cache: 'no-store', signal,
  }));
}
/** 为接口请求补充本地保存的用户标识，缺少标识时使用历史演示默认值。 */
const headers=()=>({'X-User-Id':localStorage.getItem('skill-user-id')||'demo-user'});
/** 在认证请求头中声明 JSON 请求正文类型。 */
const jsonHeaders=()=>({...headers(),'Content-Type':'application/json'});
interface PptAnomalyPermissions {
  canManageMaterials: boolean;
  canManageAllConfigurations: boolean;
  canManageBoardsAndTitles: boolean;
  departments: string[];
  editableDepartments: string[];
}

const pendingPermissions = new Map<string, Promise<PptAnomalyPermissions>>();

/** 侧栏和页面共享进行中的权限请求，待请求完成后，下一次调用重新读取服务端权限。 */
export function pptAnomalyPermissions() {
  const requestHeaders = headers();
  const userId = requestHeaders['X-User-Id'];
  const pending = pendingPermissions.get(userId);
  if (pending) return pending;

  const request = fetch(`${base}/permissions`, { headers: requestHeaders, cache: 'no-store' })
    .then(response => parse<PptAnomalyPermissions>(response))
    .finally(() => pendingPermissions.delete(userId));
  pendingPermissions.set(userId, request);
  return request;
}

/** 组织督办人的身份、台账归属和配置的督办部门。 */
export interface PptFeedbackSupervisor {
  userId: string;
  name: string;
  departments: string[];
  supervisorDepartments: string[];
}

/** 读取各部门的督办关系，供配置页查看。 */
export async function getPptFeedbackSupervisors() {
  return parse<PptFeedbackSupervisor[]>(await fetch(`${base}/feedback-supervisors`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 为选中人员追加指定部门的督办关系。 */
export async function addPptFeedbackSupervisors(userIds: string[], supervisorDepartments: string[]) {
  return parse<PptFeedbackSupervisor[]>(await fetch(`${base}/feedback-supervisors`, {
    method: 'POST', headers: jsonHeaders(), body: JSON.stringify({ userIds, supervisorDepartments }),
  }));
}

/** 原子替换单个督办人的督办部门关系。 */
export async function updatePptFeedbackSupervisor(userIds: string[], supervisorDepartments: string[]) {
  return parse<PptFeedbackSupervisor[]>(await fetch(`${base}/feedback-supervisors`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ userIds, supervisorDepartments }),
  }));
}

/** 删除督办人的全部关系，保留可选部门参数兼容旧调用。 */
export async function deletePptFeedbackSupervisor(userId: string, department?: string) {
  const query = new URLSearchParams({ userId });
  if (department !== undefined) query.set('department', department);
  return parse<PptFeedbackSupervisor[]>(await fetch(`${base}/feedback-supervisors?${query}`, {
    method: 'DELETE', headers: headers(),
  }));
}

/** 读取反馈页面初始化所需的版本及当前用户部门。 */
export async function overviewContext() {
  return parse<{ departments: string[]; versions: PptVersionWork[] }>(await fetch(`${base}/overview-context`, { headers: headers() }));
}
/** 接口返回的事项、接收人、通知和反馈时间记录。 */
export interface PptFeedbackRecord {
  pendingForMe: boolean;
  recipientName: string | null;
  departments: string[];
  configurableTitle: string | null;
  analysisNotificationTimes?: Record<string, string>;
  noFeedbackNotifiedAt?: string | null;
  page: {
    batchId: number; batchName: string; versionId: number; versionNo: number; fileName: string;
    recipient: string | null; findingId: number | null; pageNo: number | null; title: string | null; section: string | null;
    status: string | null; noticeKind: string | null; notifiedAt: string | null; feedbackAt: string | null;
    recipientCompleted: boolean;
  };
}
/** 按上传时间和个人待反馈范围读取记录，全部范围仍受当前账号权限限制。 */
export async function listFeedbackRecords(recentWeek: boolean, mineOnly: boolean) {
  const query = new URLSearchParams({ recentWeek: String(recentWeek), mineOnly: String(mineOnly) });
  return parse<PptFeedbackRecord[]>(await fetch(`${base}/feedback-records?${query}`, { headers: headers() }));
}
/** 仅在指定部门时追加用于接口查询的部门参数。 */
function departmentQuery(department?: string) {
  return department ? '?' + new URLSearchParams({ department }) : '';
}

/** 读取指定版本原始 PPT 的页面标题。 */
export async function feedbackOriginalTitles(versionId: number, department?: string) {
  return parse<Record<number, string>>(await fetch(`${base}/versions/${versionId}/feedback-original-titles${departmentQuery(department)}`, { headers: headers() }));
}
/** 读取指定材料版本的板块负责人及任务统计。 */
export async function versionSections(id: number) {
  return parse<PptSectionWork[]>(await fetch(`${base}/versions/${id}/sections`, { headers: headers() }));
}
/** 可选经办人的认证号、姓名及部门。 */
export interface PptPerson { userId: string; name: string; department: string }
export interface PptTitleHandlerPerson { userId: string; name: string; depts: string[] }

const reportNotification = `${base}/report-notification`;
export interface PptReportRecipients {
  to: string[];
  cc: string[];
  names: Record<string, string>;
}

export interface PptReportConfiguration {
  department: string; materialType: string; materialTypes?: string[]; editable: boolean; recipients: PptReportRecipients;
}

/** 列出当前可见的报告通知配置。 */
export async function listPptReportConfigurations() {
  return parse<PptReportConfiguration[]>(await fetch(`${reportNotification}/configurations`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 读取报告通知设置可选的部门。 */
export async function listPptReportDepartments() {
  return parse<{ name: string; editable: boolean }[]>(await fetch(`${reportNotification}/departments`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 读取指定材料类型与部门的报告收件人。 */
export async function getPptReportRecipients(department: string, versionId: number) {
  return parse<PptReportRecipients>(await fetch(`${reportNotification}?${new URLSearchParams({ department, versionId: String(versionId) })}`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 保存指定材料类型与部门的主送和抄送名单。 */
export async function savePptReportRecipients(department: string, materialType: string, { to, cc }: PptReportRecipients,
  materialTypes?: string[]) {
  const response = await fetch(`${reportNotification}?${new URLSearchParams({ department, materialType })}`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ to, cc, materialTypes }),
  });
  if (!response.ok) await parse(response);
}

/** 删除指定材料类型与部门的报告通知配置。 */
export async function deletePptReportRecipients(department: string, materialType: string) {
  const response = await fetch(`${reportNotification}?${new URLSearchParams({ department, materialType })}`, {
    method: 'DELETE', headers: headers(),
  });
  if (!response.ok) await parse(response);
}

/** 搜索可加入报告通知名单的人员。 */
export async function searchPptReportPeople(department: string, keyword: string) {
  const query = new URLSearchParams({ department, keyword });
  return parse<PptPerson[]>(await fetch(`${reportNotification}/people?${query}`, { headers: headers() }));
}
/** 标题明细的一条展示链接。 */
export interface PptTitleDetail { name: string; url: string }
/** 标题明细分组中的原始链接记录。 */
interface PptTitleDetailLink { detailNo: number; detailName: string; linkName: string; url: string }

/** 将数据库明细链接行转换为页面使用的名称及地址列表。 */
export function toPptTitleDetails(rows: PptTitleDetailLink[]): PptTitleDetail[] {
  return rows.map(row => ({ name: row.linkName, url: row.url }));
}

/** 读取指定标题的明细分组及链接。 */
export async function listPptTitleDetails(title: string, materialType = '') {
  return toPptTitleDetails(await parse<PptTitleDetailLink[]>(await fetch(
    `${base}/keyword-config/title-details?${new URLSearchParams({ title, materialType })}`, { headers: headers() },
  )));
}

/** 整体保存标题的明细分组和链接。 */
export async function savePptTitleDetails(title: string, details: PptTitleDetail[], materialType = '') {
  const payload = details.map(({ name, url }) => ({ name, links: [{ name, url }] }));
  const response = await fetch(`${base}/keyword-config/title-details?${new URLSearchParams({ title, materialType })}`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(payload),
  });
  if (!response.ok) await parse(response);
}
/** 读取标题对应的部门经办人配置。 */
export async function listPptTitleHandlers(title: string, materialType = '') {
  const query = new URLSearchParams({ title, materialType });
  return parse<PptPerson[]>(await fetch(`${base}/keyword-config/title-handlers?${query}`, { headers: headers(), cache: 'no-store' }));
}
/** 通过新增或删除接口维护标题经办人。 */
export async function updatePptTitleHandler(title: string, userId: string, method: 'POST' | 'DELETE', materialType = '') {
  const query = new URLSearchParams({ title, userId, materialType });
  return parse<PptPerson[]>(await fetch(`${base}/keyword-config/title-handlers?${query}`, {
    method, headers: headers(),
  }));
}
/** 搜索可复用经办人的标题配置。 */
export async function listPptTitleHandlerSources(materialType = '') {
  return parse<string[]>(await fetch(`${base}/keyword-config/title-handler-sources?${new URLSearchParams({ materialType })}`, { headers: headers(), cache: 'no-store' }));
}
/** 将来源标题的经办人复用到目标标题。 */
export async function reusePptTitleHandlers(title: string, sourceTitle: string, materialType = '') {
  return parse<PptPerson[]>(await fetch(`${base}/keyword-config/title-handlers/reuse?${new URLSearchParams({ title, materialType })}`, {
    method: 'POST', headers: jsonHeaders(), body: JSON.stringify({ sourceTitle }),
  }));
}
/** 读取当前人员台账中的默认候选项。 */
export async function listPptPeople() {
  return parse<PptPerson[]>(await fetch(`${base}/keyword-config/people`, { headers: headers() }));
}
/** 按姓名或认证号查询可选人员，可限定部门。 */
export async function searchPptPeople(keyword: string, department = '') {
  return searchPptDirectoryPeople(keyword, department);
}

export interface PptDepartmentRoutingSettings {
  sectionMode: 'TITLE' | 'CHAPTER' | 'NONE';
  handlerSource: 'TITLE' | 'BOARD' | 'PRESET';
  presetHandlers: string[];
  boardHandlers: Record<string, string[]>;
}

export interface PptBoardHandlerList {
  handlerSource: PptDepartmentRoutingSettings['handlerSource'];
  switchesSource: boolean;
  handlers: (PptPerson & { personDepartments: string[]; active: boolean })[];
}

export interface PptBoardHandlerGroup {
  department: string;
  list: PptBoardHandlerList;
}

export type PptBoardHandlerPeople = Record<string, PptPerson[]>;

export async function findingBoardHandlerSources(versionId: number, findingId: number, department: string) {
  const query = new URLSearchParams({ department });
  return parse<Record<string, PptPerson[]>>(await fetch(
    `${base}/versions/${versionId}/findings/${findingId}/board-handler-sources?${query}`,
    { headers: headers(), cache: 'no-store' }), '板块经办人加载失败');
}

const boardHandlersPath = (materialType: string, board: string, department?: string) =>
  `${base}/keyword-config/boards/handlers?${new URLSearchParams(department === undefined
    ? { materialType, board } : { materialType, board, department })}`;

export async function listPptBoardHandlerGroups(materialType: string, board: string) {
  return parse<PptBoardHandlerGroup[]>(await fetch(boardHandlersPath(materialType, board), {
    headers: headers(), cache: 'no-store',
  }), '板块经办人加载失败');
}

export async function updatePptBoardHandler(materialType: string, board: string, department: string, update: {
  handlerSource: PptBoardHandlerList['handlerSource']; switchSource: boolean;
} & ({ userId: string; add: boolean } | { userIds: string[]; add: true })) {
  return parse<PptBoardHandlerList>(await fetch(boardHandlersPath(materialType, board, department), {
    method: 'PATCH', headers: jsonHeaders(), body: JSON.stringify(update),
  }), '板块经办人保存失败');
}

const departmentRoutingPath = (materialType: string, department: string) =>
  `${base}/keyword-config/boards/department-routing?${new URLSearchParams({ materialType, department })}`;

/** 读取指定材料类型与部门的归属分派规则。 */
export async function getPptDepartmentRouting(materialType: string, department: string) {
  const response = await fetch(departmentRoutingPath(materialType, department), { headers: headers(), cache: 'no-store' });
  return response.status === 204 ? null : parse<PptDepartmentRoutingSettings>(response);
}

/** 保存指定材料类型与部门的归属分派规则。 */
export async function savePptDepartmentRouting(materialType: string, department: string, settings?: PptDepartmentRoutingSettings) {
  const response = await fetch(departmentRoutingPath(materialType, department), {
    method: settings ? 'PUT' : 'DELETE', headers: jsonHeaders(),
    body: settings ? JSON.stringify(settings) : undefined,
  });
  if (!response.ok) await parse(response, '部门经办人规则保存失败');
}

/** 读取相应材料类型可参与分派的板块。 */
export async function listPptRoutingBoards(materialType: string) {
  return parse<{ name: string; sortNo?: number }[]>(await fetch(
    `${base}/keyword-config/section-options?${new URLSearchParams({ materialType })}`, { headers: headers() },
  ));
}

/** 查询当前人员台账，与督办人保存校验使用同一数据源。 */
export async function searchPptDirectoryPeople(keyword: string, department = '') {
  const query = new URLSearchParams({ keyword: keyword.trim(), department: department.trim() });
  return parse<PptPerson[]>(await fetch(`${base}/keyword-config/people/search?${query}`, { headers: headers() }));
}
/** 为指定版本的板块保存负责人。 */
export async function assignVersionSection(id: number, section: string, userId: string) {
  return parse<PptSectionWork[]>(await fetch(`${base}/versions/${id}/sections`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ section, userId }),
  }));
}
/** 读取版本事项，并支持按反馈记录接收人查询。 */
export async function versionFindings(versionId: number, recordOwner?: string) {
  const query = recordOwner ? `?${new URLSearchParams({ recordOwner })}` : '';
  return parse<PptFinding[]>(await fetch(`${base}/versions/${versionId}/findings${query}`, { headers: headers() }));
}
/** 按版本、页码、部门与组内位置保存一条明细，返回实际保存的正文，原文变更时返回冲突。 */
export async function editPptDetail(versionId: number, line: {
  page: number; department: string; index: number; original: string; text: string;
}) {
  return parse<{ text: string }>(await fetch(`${base}/versions/${versionId}/details/line`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(line),
  }));
}

/** 读取本人事项、部门事项和联系人组成的反馈目录。 */
export async function feedbackDirectory(versionId: number, recordOwner?: string, department?: string, includeOriginalTitles = true) {
  const query = new URLSearchParams();
  if (recordOwner) query.set('recordOwner', recordOwner);
  if (department) query.set('department', department);
  if (!includeOriginalTitles) query.set('includeOriginalTitles', 'false');
  return parse<{
    fileName: string; materialMailLabel: string; archived: boolean; departments: string[]; assigned: PptFinding[]; departmentFindings: PptFinding[]; myPending: PptFinding[]; myAssigned: PptFinding[]; originalTitles?: Record<number, string>;
    canEditDetails: boolean;
    details: Partial<Record<number, { department: string; lines: string[] }[]>>;
    contacts: Partial<Record<number, { name: string | null; userId: string }>>;
    handlers: Partial<Record<number, { name: string | null; userId: string }[]>>;
    feedbackEditors?: Partial<Record<number, { handler: string; historical: boolean; shared: boolean }[]>>;
    titleHandlerMaterialType?: string | null;
    viewerId: string;
    completedHandlers: Partial<Record<number, string[]>>;
    canDownloadOriginal: boolean;
    departmentViewOnly: boolean;
    notificationSentAt?: string | null;
  }>(
    await fetch(`${base}/versions/${versionId}/feedback-directory?${query}`, { headers: headers(), cache: 'no-store' }),
  );
}

/** 提交手动通知并返回 PPT 原稿是否随信附送。 */
export async function sendPptFeedbackNotification(versionId: number, recordOwner: string | undefined,
  recipients: { to: string[]; cc: string[] }, department: string) {
  const query = new URLSearchParams({ department });
  if (recordOwner) query.set('recordOwner', recordOwner);
  const response = await fetch(`${base}/versions/${versionId}/feedback-directory/notify?${query}`, {
    method: 'POST', headers: jsonHeaders(), body: JSON.stringify(recipients),
  });
  if (!response.ok) await parse(response);
  return { originalAttached: response.headers.get('X-Ppt-Original-Attached') !== 'false' };
}

/** 根据当前部门和反馈范围下载分析 Word。 */
export async function downloadFeedbackDirectory(versionId: number, scope: 'pending' | 'myAssigned' | 'all', recordOwner?: string, department?: string) {
  const query = new URLSearchParams({ scope });
  if (department) query.set('department', department);
  if (recordOwner) query.set('recordOwner', recordOwner);
  await downloadResultWord(`${base}/versions/${versionId}/feedback-directory/word?${query}`, '材料分析稿.docx');
}
/** 将旧通知中的事项定位到最新可访问材料版本。 */
export async function resolveFeedbackLink(versionId: number, findingId: number, department?: string) {
  const query = new URLSearchParams();
  if (findingId > 0) query.set('finding', String(findingId));
  if (department) query.set('department', department);
  return parse<{ versionId: number; versionNo: number; findingId: number | null; titlePresent: boolean }>(
    await fetch(`${base}/versions/${versionId}/feedback-link?${query}`, { headers: headers() }),
  );
}
/** 一次反馈的判断、说明及提交人。 */
export interface FeedbackNote { judgement: string; explanation: string | null; userId: string }
export interface FeedbackEdit {
  id: number;
  changedBy: string | null;
  changedAt: string | null;
  before: FeedbackNote | null;
  after?: FeedbackNote | null;
}
type CurrentSlot = Omit<Awaited<ReturnType<typeof feedbackHistory>>, 'previous'> & {
  handler: string; shared: boolean;
};

// 前后端分批发布时，短暂记住缺失的路由，避免每次翻页都等待失败请求。
let retrySlotsAfter = 0;

// 同一张卡片的并发读取共享请求，刷新目录后新事项对象不会复用旧结果。
const slotRequests = new WeakMap<object, {
  department?: string; controller: AbortController; readers: number; result: Promise<CurrentSlot[] | null>;
}>();

/** 按当前卡片和共享部门读取一个经办栏，最后一位读者离开时取消请求。 */
export async function currentFeedbackSlot(finding: { id: number }, signal: AbortSignal,
  handler: string, shared = false, department?: string) {
  signal.throwIfAborted();
  const loadSingle = () => feedbackHistory(finding.id, signal, handler, shared, department);
  if (Date.now() < retrySlotsAfter) return loadSingle();
  let request = slotRequests.get(finding);
  if (!request || request.department !== department) {
    const controller = new AbortController();
    const suffix = department ? '?' + new URLSearchParams({ department }) : '';
    const result = fetch(`${base}/findings/${finding.id}/feedback-slots${suffix}`, {
      headers: headers(), signal: controller.signal,
    }).then(response => parse<CurrentSlot[]>(response)).catch((error: unknown) => {
      // Spring 的缺失路由可能被统一异常处理包装为 500，不能把事项不存在或鉴权失败误判为旧版。
      if (error instanceof PptApiError && (error.status === 404 || error.status === 500)
          && /^No static resource .*\/findings\/\d+\/feedback-slots\.?$/i.test(error.message)) {
        retrySlotsAfter = Date.now() + 60_000;
        return null;
      }
      throw error;
    });
    request = { department, controller, readers: 0, result };
    slotRequests.set(finding, request);
  }
  const current = request;
  current.readers++;
  const release = () => {
    if (--current.readers > 0) return;
    if (slotRequests.get(finding) === current) slotRequests.delete(finding);
    current.controller.abort();
  };
  signal.addEventListener('abort', release, { once: true });
  try {
    const slots = await current.result;
    signal.throwIfAborted();
    // 旧接口按人读取，沿用各栏自己的取消信号、部门权限和保存修订号。
    if (slots === null) return loadSingle();
    const slot = slots.find(item => item.handler === handler && item.shared === shared);
    if (!slot) throw new Error('经办人已调整，请刷新页面');
    return slot;
  } finally {
    signal.removeEventListener('abort', release);
    if (!signal.aborted) release();
  }
}

/** 读取事项反馈和标题明细；可按经办人取单栏，也可单独读取旧共享说明。 */
export async function feedbackHistory(findingId: number, signal?: AbortSignal, handler?: string, shared = false, department?: string) {
  const query = new URLSearchParams();
  if (department) query.set('department', department);
  if (shared) query.set('shared', 'true');
  else if (handler !== undefined) query.set('handler', handler);
  const queryString = query.toString();
  const suffix = queryString ? `?${queryString}` : '';
  return parse<{ needsReview?: boolean; entries?: { id: string; explanation: string; judgement: string }[]; current: FeedbackNote | null; previous: FeedbackNote | null; detailLinks?: PptTitleDetailLink[]; baseRevision: string }>(
    await fetch(`${base}/findings/${findingId}/feedback-history${suffix}`, { headers: headers(), signal }),
  );
}

/** 按事项 ID 和可选共享部门读取可见修订，关闭弹窗时可用 signal 取消请求，访问失败仍抛出接口错误。 */
export async function feedbackEdits(findingId: number, department?: string, signal?: AbortSignal) {
  return parse<FeedbackEdit[]>(await fetch(`${base}/findings/${findingId}/feedback-edits${departmentQuery(department)}`, {
    headers: headers(), cache: 'no-store', signal,
  }));
}

export interface PptFeedbackReuseOption {
  position: number;
  explanation: string;
  authorName: string;
  mine: boolean;
  source: {
    findingId: number; versionNo: number | null; pageNo: number; originalTitle: string | null;
    chapter: string | null; department: string | null;
  };
}

export interface PptFeedbackReuseVersion { id: number; versionNo: number; versionName: string | null }

/** 首次打开时同时获取版本列表和上一已识别稿的反馈。 */
export async function feedbackReuseHistory(findingId: number, keyword: string, signal: AbortSignal) {
  const query = new URLSearchParams({ keyword });
  return parse<{ versions: PptFeedbackReuseVersion[]; options: PptFeedbackReuseOption[] }>(
    await fetch(`${base}/findings/${findingId}/feedback-reuse/history?${query}`, { headers: headers(), signal }),
  );
}

/** 查询选中历史稿的反馈，标题搜索始终限定在该稿内。 */
export async function feedbackReuseOptions(findingId: number, keyword: string, signal: AbortSignal, versionId: number) {
  const query = new URLSearchParams();
  query.set('keyword', keyword);
  query.set('versionId', String(versionId));
  return parse<PptFeedbackReuseOption[]>(
    await fetch(`${base}/findings/${findingId}/feedback-reuse?${query.toString()}`, { headers: headers(), signal }),
  );
}
/** 构建指定历史反馈来源的预览地址。 */
export function feedbackReusePreviewUrl(findingId: number, sourceId: number) {
  return `${base}/findings/${findingId}/feedback-reuse/${sourceId}/preview`;
}

/** 构建指定历史反馈附件的读取地址。 */
export function feedbackReuseAttachmentUrl(findingId: number, sourceId: number, name: string) {
  return `${base}/findings/${findingId}/feedback-reuse/${sourceId}/attachments/${encodeURIComponent(name)}`;
}

/** 读取人工分派所需的页面、部门和人员选项。 */
export async function assignmentOptions(versionId: number, includeOriginalTitles = false, newFindingDepartment?: string) {
  const params = new URLSearchParams();
  if (includeOriginalTitles) params.set('includeOriginalTitles', 'true');
  if (newFindingDepartment) params.set('newFindingDepartment', newFindingDepartment);
  // 兼容未实现 URLSearchParams.size 的浏览器，避免丢失原页标题和部门参数。
  const query = params.toString();
  return parse<{ pages: { page: number; title: string | null; section: string | null; skipped: boolean }[];
    departments: string[]; originalTitles?: Record<number, string>; occupiedPages?: Record<string, number[]> }>(
    await fetch(`${base}/versions/${versionId}/assignment-options${query ? `?${query}` : ''}`, { headers: headers() }),
  );
}

/** 提交人工调整后的事项分派。 */
export async function saveFindingAssignment(versionId: number, payload:
  { findingId?: number; page: number; department: string; handlers: string[]; expectedHandlers?: string[] }) {
  return parse<{ status: string }>(await fetch(`${base}/versions/${versionId}/finding-assignment`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(payload),
  }));
}

/** 单独保存事项更新后的经办人名单。 */
export async function saveFindingHandlers(versionId: number, findingId: number, payload:
  { expectedDepartment: string; expectedHandlers: string[]; handlers: string[] }) {
  return parse<{ status: string }>(await fetch(`${base}/versions/${versionId}/findings/${findingId}/handlers`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(payload),
  }));
}

export class PptApiError extends Error {
  constructor(readonly status: number, message: string) { super(message); }
}

/** 将预览或原稿读取错误转换成页面提示。 */
export function pptSourceErrorMessage(error: unknown, fallback: string): string {
  return error instanceof PptApiError && error.message !== '请求失败' ? error.message : fallback;
}

/** 参数配置只展示可供用户处理的接口提示，其他失败使用操作对应的文案。 */
export function pptConfigErrorMessage(error: unknown, fallback: string): string {
  if (!(error instanceof PptApiError) || error.status < 400 || error.status >= 500 || typeof error.message !== 'string') return fallback;
  const message = error.message.trim();
  return /^(?:Excel\s+)?\p{Script=Han}/u.test(message) && message !== '请求失败' ? message : fallback;
}
/** 统一解析接口响应，处理登录状态和业务错误。 */
async function parse<T>(response: Response, fallback?: string): Promise<T> {
  if (response.status === 401) {
    const returnTo = location.pathname + location.search + location.hash;
    location.assign('/login?' + new URLSearchParams({ returnTo }));
    throw new Error('请重新登录');
  }
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    const message = typeof error?.message === 'string' ? error.message.trim() : '';
    throw new PptApiError(response.status, (fallback && error?.errorId ? '' : message) || fallback || '请求失败');
  }
  return response.json();
}
/** 创建一次例会的材料批次。 */
export async function createBatch(name:string){return parse<{id:number;name:string}>(await fetch(`${base}/batches`,{method:'POST',headers:jsonHeaders(),body:JSON.stringify({name})}))}
/** 按批次 ID 设置归档状态，返回已保存的状态，失败时抛出接口错误。 */
export async function setBatchArchived(batchId: number, archived: boolean) {
  return parse<{ archived: boolean }>(await fetch(`${base}/batches/${batchId}/archive?archived=${archived}`, {
    method: 'PUT', headers: headers(),
  }));
}

/** 提交材料批次删除请求。 */
export async function deleteBatch(batchId: number) {
  return parse<{ deleted: boolean }>(await fetch(`${base}/batches/${batchId}`, {
    method: 'DELETE',
    headers: headers(),
  }));
}

/** 读取可选择的材料批次。 */
export async function listBatches() {
  return parse<PptBatch[]>(await fetch(`${base}/batches`, { headers: headers() }));
}
/** 获取指定版本的实时催办文案，切换批次时可通过 signal 取消请求。 */
export async function getFeedbackReminderText(versionId: number, signal: AbortSignal) {
  return parse<{ text: string }>(await fetch(`${base}/versions/${versionId}/feedback-reminder-text`, {
    headers: headers(), cache: 'no-store', signal,
  }));
}
/** 读取批次最新版本及文件摘要。 */
export async function listBatchSummaries() {
  return parse<PptBatchSummary[]>(await fetch(`${base}/batch-summaries`, { headers: headers() }));
}
export interface PptMaterialIgnoreRule { id?: number; materialType?: string; ruleType: 'KEYWORD' | 'CHAPTER'; ruleValue: string; ruleScope: 'PAGE' | 'SECTION'; enabled: boolean }
/** 材料类型的板块归属模式：标题预设或章节归属。 */
export type PptSectionMode = 'TITLE' | 'CHAPTER' | 'NONE';
/** 读取全部材料类型的板块归属模式，未配置的类型按标题预设返回。 */
export async function listPptMaterialTypeSectionModes() {
  return parse<Record<string, PptSectionMode>>(
    await fetch(`${base}/keyword-config/material-types/section-modes`, { headers: headers() }));
}
export interface PptNotificationFields {
  supervisorReport?: boolean;
  feedbackAddress: boolean;
  newsAddress: boolean;
  detailAddress: boolean;
  materialContact: boolean;
}

export interface PptMaterialTypeOption {
  id: number;
  name: string;
  target: string;
  sectionMode?: PptSectionMode;
  notificationFields?: PptNotificationFields;
}

/** 分页汇总材料类型与对应的通知选项。 */
export async function listPptMaterialTypes() {
  const items: PptMaterialTypeOption[] = [];
  for (let page = 1; ; page++) {
    const result = await parse<{ items: typeof items; total: number; sectionModes?: Record<number, PptSectionMode>;
      notificationFields?: Record<number, PptNotificationFields> }>(
      await fetch(`${base}/keyword-config/material-type?size=100&page=${page}`, { headers: headers() }));
    items.push(...result.items.map(item => ({
      ...item, sectionMode: result.sectionModes?.[item.id], notificationFields: result.notificationFields?.[item.id],
    })));
    if (!result.items.length || items.length >= result.total) return items;
  }
}
export interface PptReminderWindow {
  daily: boolean;
  startMinute: number;
  endMinute: number;
}

export interface PptFeedbackReminderSettings {
  enabled: boolean;
  cutoff: string;
  intervalMinutes: number;
  weeklyStartMinute: number | null;
  weeklyEndMinute: number | null;
  notificationEnabled?: boolean;
  windows?: PptReminderWindow[];
}

/** 读取材料类型的反馈提醒配置。 */
export async function getPptFeedbackReminderSettings(id: number) {
  return parse<PptFeedbackReminderSettings>(
    await fetch(`${base}/keyword-config/material-types/${id}/feedback-reminder-settings`, { headers: headers() }),
  );
}

/** 提交材料类型的通知和逾期提醒开关。 */
export async function updatePptNotificationSwitches(
  id: number,
  switches: Partial<Pick<PptFeedbackReminderSettings, 'enabled' | 'notificationEnabled'>>,
) {
  const response = await fetch(`${base}/keyword-config/material-types/${id}/feedback-reminder-settings`, {
    method: 'PATCH', headers: jsonHeaders(), body: JSON.stringify(switches),
  });
  if (!response.ok) await parse(response);
}

/** 读取指定材料类型的忽略规则。 */
export async function listPptMaterialIgnoreRules(materialType: string) {
  return parse<PptMaterialIgnoreRule[]>(await fetch(`${base}/keyword-config/material-types/${encodeURIComponent(materialType)}/ignore-rules`, { headers: headers() }));
}
/** 替换指定材料类型的忽略规则。 */
export async function savePptMaterialIgnoreRules(materialType: string, rules: PptMaterialIgnoreRule[]) {
  const response = await fetch(`${base}/keyword-config/material-types/${encodeURIComponent(materialType)}/ignore-rules`, { method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(rules) });
  if (!response.ok) await parse(response);
}

export interface PptDepartmentIgnoreSettings { custom: boolean; rules: PptMaterialIgnoreRule[] }

export interface PptScopedDepartmentSettings {
  department: string;
  materialType: string;
  supervisors: { userId: string; name: string; depts: string[] }[];
  ignoreSettings: PptDepartmentIgnoreSettings;
  keywordHandlers: boolean;
  supervisorNotification: boolean;
  feedbackUrl?: string | null;
}

/** 查询指定材料类型的部门配置。 */
export async function listPptScopedDepartmentSettings() {
  return parse<PptScopedDepartmentSettings[]>(await fetch(`${base}/keyword-config/departments/material-settings`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 保存或切换指定材料类型与部门的配置。 */
export async function updatePptScopedDepartmentSettings(department: string, materialType: string,
  settings?: { supervisorIds: string[]; ignoreSettings: PptDepartmentIgnoreSettings; feedbackUrl?: string } | { enabled: boolean }) {
  const method = settings ? 'enabled' in settings ? 'PATCH' : 'PUT' : 'DELETE';
  const response = await fetch(`${base}/keyword-config/departments/material-settings?${new URLSearchParams({ department, materialType })}`, {
    method, headers: jsonHeaders(), body: settings ? JSON.stringify(settings) : undefined,
  });
  if (!response.ok) await parse(response);
}

/** 按部门名称和材料类型保存逾期催复通知开关，成功无返回值，失败抛出接口错误。 */
export async function switchPptSupervisorNotification(department: string, materialType: string, enabled: boolean) {
  const query = new URLSearchParams({ department, materialType });
  const response = await fetch(`${base}/keyword-config/departments/material-settings/supervisor-notification?${query}`, {
    method: 'PATCH', headers: jsonHeaders(), body: JSON.stringify({ enabled }),
  });
  if (!response.ok) await parse(response);
}

/** 读取指定部门的关键字经办人偏好。 */
export async function getPptDepartmentPreferences() {
  return parse<{ customRules: string[]; keywordHandlers: string[] }>(
    await fetch(`${base}/keyword-config/departments/preferences`, { headers: headers() }));
}

/** 读取部门是否覆盖默认忽略规则及当前规则。 */
export async function getPptDepartmentIgnoreSettings(department: string) {
  const query = new URLSearchParams({ department });
  return parse<PptDepartmentIgnoreSettings>(
    await fetch(`${base}/keyword-config/departments/ignore-rules?${query}`, { headers: headers() }));
}

/** 保存部门配置编辑器提交的内容。 */
export async function savePptDepartmentSettings(department: string, supervisorIds: string[], ignoreSettings: PptDepartmentIgnoreSettings) {
  const query = new URLSearchParams({ department });
  const response = await fetch(`${base}/keyword-config/departments/settings?${query}`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ supervisorIds, ignoreSettings }),
  });
  if (!response.ok) await parse(response);
}

/** 移除指定部门的自定义设置。 */
export async function deletePptDepartmentSettings(department: string) {
  const query = new URLSearchParams({ department });
  const response = await fetch(`${base}/keyword-config/departments/settings?${query}`, { method: 'DELETE', headers: headers() });
  if (!response.ok) await parse(response);
}

/** 切换部门使用关键字经办人的状态。 */
export async function switchPptDepartmentKeywordHandlers(department: string, enabled: boolean) {
  const query = new URLSearchParams({ department });
  const response = await fetch(`${base}/keyword-config/departments/keyword-handlers?${query}`, {
    method: 'PATCH', headers: jsonHeaders(), body: JSON.stringify({ enabled }),
  });
  if (!response.ok) await parse(response);
}
/** 反馈汇总中展示的经办人信息。 */
export interface PptResultHandler { userId: string; name: string; departments?: string[] }
/** 反馈汇总的一条事项及最新反馈。 */
export interface PptResultItem {
  findingId: number; departments: string[]; handlers: PptResultHandler[];
  sourceText: string | null; judgement: string | null; explanation: string | null; status: string;
}
/** 批次指定版本按页组织的反馈汇总。 */
export interface PptResultReport {
  batchId: number; batchName: string; versionId: number; versionNo: number; fileName: string;
  pages: Array<{ pageNo: number; title: string | null; handlers: PptResultHandler[]; items: PptResultItem[] }>;
}
/** 获取批次最新已识别版本的反馈汇总，支持取消请求。 */
export async function generateBatchResult(batchId: number, signal?: AbortSignal) {
  return parse<PptResultReport>(await fetch(`${base}/batches/${batchId}/result`, { headers: headers(), signal }));
}
/** 读取 PPT 预览图片，并解析非图片错误响应。 */
export async function fetchPptPreviewImage(url: string, signal: AbortSignal) {
  const response = await fetch(url, { headers: headers(), cache: 'no-store', signal });
  if (!response.ok) {
    const fallback = response.status === 404 ? '该页预览不存在或已不可用'
      : response.status === 403 ? '无权查看该页预览' : '预览服务暂时不可用，请稍后重试';
    await parse<never>(response, fallback);
  }
  return response.blob();
}

/** 读取分析结果中指定原稿页面的预览。 */
export function resultSlidePreview(versionId: number, pageNo: number, signal: AbortSignal) {
  return fetchPptPreviewImage(slidePreviewUrl(versionId, pageNo), signal);
}
/** 下载指定版本的 Word 反馈汇总并采用服务端文件名。 */
export async function downloadBatchResult(report: PptResultReport) {
  const query = new URLSearchParams({ versionId: String(report.versionId) });
  await downloadResultWord(`${base}/batches/${report.batchId}/result/word?${query}`, '材料分析稿.docx');
}

/** 优先使用服务端提供的文件名触发浏览器下载。 */
async function downloadResultWord(path: string, fallbackName: string) {
  const response = await fetch(path, { headers: headers() });
  if (!response.ok) await parse(response);
  const encodedName = response.headers.get('Content-Disposition')?.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = encodedName ? decodeURIComponent(encodedName) : fallbackName;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
/** 下载 PPT 原件并在浏览器触发文件保存。 */
export async function downloadVersion(version: Pick<PptVersion, 'id'> & Partial<Pick<PptVersion, 'fileName'>>) {
  const response = await fetch(`${base}/versions/${version.id}/file`, { headers: headers() });
  if (!response.ok) {
    const fallback = response.status === 403 ? '没有下载此 PPT 原件的权限'
      : response.status === 404 ? '请求的原件不可用' : '下载服务暂时不可用，请稍后重试';
    await parse<never>(response, fallback);
  }
  const encodedName = response.headers.get('Content-Disposition')?.match(/filename\*=UTF-8''([^;]+)/i)?.[1];
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = encodedName ? decodeURIComponent(encodedName) : version.fileName || 'PPT原件.pptx';
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
/** 将 PPT 原件上传为批次的新版本。 */
/** 版本明细预检及提交共用同一文件和修订号，确认码仅对预检内容有效。 */
export async function importPptDetails(version: PptVersion, file: File, confirmation?: string) {
  const body = new FormData();
  body.append('file', file);
  body.append('revision', String(version.detailRevision ?? 0));
  if (confirmation) body.append('confirmation', confirmation);
  return parse<{
    sheets: number; skippedSheets: string[]; total: number; matched: number; unmatched: number; saved: boolean; message: string;
    issues: { sheet: string; row: number; title: string; reason: string }[];
    removed: Record<string, number>; confirmation?: string;
  }>(await fetch(`${base}/versions/${version.id}/details`, { method: 'POST', headers: headers(), body }));
}

/** 下载该版本最近一次成功导入的原表，文件名取自服务端。 */
export async function downloadPptDetails(version: PptVersion) {
  await downloadResultWord(`${base}/versions/${version.id}/details/file`, version.detailFileName || '明细.xlsx');
}

export async function uploadVersion(batchId: number, file: File, versionName?: string) {
  const body = new FormData();
  body.append('file', file);
  if (versionName) body.append('versionName', versionName);
  const response = await fetch(`${base}/batches/${batchId}/versions`, { method: 'POST', headers: headers(), body });
  return parse<PptVersion>(response);
}
/** 读取批次历史版本列表。 */
export async function listVersions(batchId:number){return parse<PptVersion[]>(await fetch(`${base}/batches/${batchId}/versions`,{headers:headers()}))}
/** PPT 解析预览中的页面归属信息。 */
export interface PptImportPage {
  page: number;
  /** PPT 原件识别出的一级章节号，板块调整不会改变该值。 */
  chapterNumber?: number | null;
  title: string;
  section: string | null;
  skipped: boolean;
  mode: PptRecognitionMode | 'OUT_OF_SCOPE' | 'SKIP' | 'REVIEW' | 'RULE_CONFLICT';
  excluded: boolean;
  departmentRouted?: boolean;
}
export const pptRecognitionModes = {
  FULL: '整页识别',
  TEXT_ONLY: '仅正文文字',
  TEXT_AND_FIRST_TABLE: '正文文字+第一个表格',
  UPPER_TABLE_ONLY: '仅上方表格',
  NO_SCAN: '整页不识别',
} as const;

export type PptRecognitionMode = keyof typeof pptRecognitionModes;

// 历史配置仍可使用仅上方表格，识别范围下拉框只提供通用范围。
export const pptManualRecognitionOptions = Object.entries(pptRecognitionModes)
  .filter(([mode]) => mode !== 'UPPER_TABLE_ONLY');

/** 判断接口返回的值是否为支持的页面识别方式。 */
export function isPptRecognitionMode(mode: string): mode is PptRecognitionMode {
  return Object.prototype.hasOwnProperty.call(pptRecognitionModes, mode);
}

type PptImportScope = PptRecognitionMode | 'RULE_CONFLICT' | 'OUT_OF_SCOPE';

export interface PptImportRecognition {
  defaultMode: PptRecognitionMode | 'OUT_OF_SCOPE';
  ruleMode: PptImportScope;
  ruleName?: string | null;
}

export interface PptImportRecognitionPreview {
  defaultMode: PptImportScope;
  recognition: PptImportRecognition | null;
}

export interface PptRecognitionScope {
  scope: PptRecognitionMode;
  upperLimitRatio?: number;
  firstRow?: number;
  lastRow?: number;
}

export interface PptTitleScanRule {
  name: string;
  keywords: string;
  mode: PptRecognitionMode;
  upperLimitRatio?: number;
  firstRow?: number;
  lastRow?: number;
}

export interface PptTitleRecognitionSettings extends PptRecognitionScope {
  scanRules: PptTitleScanRule[];
}

const recognitionSettingsUrl = (title: string, materialType: string) =>
  `${base}/keyword-config/recognition-settings?${new URLSearchParams({ title, materialType })}`;

/** 读取指定材料类型与标题的扫描规则。 */
export async function listPptTitleScanRules(title: string, materialType = '') {
  return parse<PptTitleScanRule[]>(await fetch(`${base}/keyword-config/scan-rules?${new URLSearchParams({ title, materialType })}`, {
    headers: headers(), cache: 'no-store',
  }));
}

/** 加载标题的识别范围、方式与扫描规则。 */
export async function getPptTitleRecognitionSettings(title: string, materialType = '') {
  return parse<PptTitleRecognitionSettings>(await fetch(recognitionSettingsUrl(title, materialType), {
    headers: headers(), cache: 'no-store',
  }));
}

/** 保存标题编辑器确认的识别配置。 */
export async function savePptTitleRecognitionSettings(title: string, settings: PptTitleRecognitionSettings, materialType = '') {
  const response = await fetch(recognitionSettingsUrl(title, materialType), {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(settings),
  });
  if (!response.ok) await parse<never>(response);
}

export interface PptImportTitleMatch {
  originalTitle: string;
  candidates: { title: string; section: string | null; mode: PptImportScope; recognition?: PptImportRecognition | null }[];
}
/** 提交给后端的页面板块和联系人分派结果。 */
export interface PptImportAssignment {
  pageTitle?: string;
  page: number;
  section: string;
  owner: string | null;
  skip: boolean;
  remember: boolean;
  createBoard?: boolean;
  boardSortNo?: number;
  rememberOwner?: boolean;
  deferOwner?: boolean;
  title?: string;
  recognitionMode?: PptRecognitionMode;
  useDefaultRecognition?: boolean;
  refreshRecognition?: boolean;
  handlers?: string[];
  boardHandlers?: PptImportBoardHandlerSelection[];
}

export interface PptImportBoardHandlerSelection {
  department: string;
  userIds: string[];
  remember: boolean;
}

/** 材料导入预览的页面、板块及联系人数据。 */
type PptImportReview = {
  pages: PptImportPage[];
  boards: string[];
  contacts: Record<string, string>;
  contactNames?: Record<string, string>;
  titleHandlers: Record<string, PptTitleHandlerPerson[]>;
  chapterMode: boolean;
  noBoardMode: boolean;
  chapterSections?: Record<number, string>;
  thumbnails: Record<number, string>;
  titleMatches?: Record<number, PptImportTitleMatch>;
  recognitionByPage?: Record<number, PptImportRecognition>;
};

/** 上传 PPT 进行页面解析预览，供用户确认板块归属。 */
export async function previewPptImport(file: File, batchId?: number, previewPdf?: File, materialType?: string) {
  const body = new FormData();
  body.append('file', file);
  if (previewPdf) body.append('previewPdf', previewPdf);
  if (batchId !== undefined) body.append('batchId', String(batchId));
  if (materialType) body.append('materialType', materialType);
  return parse<PptImportReview>(await fetch(`${base}/imports/preview`, {
    method: 'POST', headers: headers(), body,
  }));
}

/** 按需渲染高清原页；待上传文件与已保存版本二选一。 */
export async function previewPptImportImage(source: { file?: File; previewPdf?: File; versionId?: number; pageNo: number }, signal?: AbortSignal) {
  const body = new FormData();
  if (source.file) body.append('file', source.file);
  if (source.previewPdf) body.append('previewPdf', source.previewPdf);
  if (source.versionId !== undefined) body.append('versionId', String(source.versionId));
  body.append('pageNo', String(source.pageNo));
  const response = await fetch(`${base}/imports/preview-image`, { method: 'POST', headers: headers(), body, signal });
  if (!response.ok) await parse<never>(response, '原页预览服务暂时不可用，请稍后重试');
  return response.blob();
}

/** 用核对页当前填写的标题重新匹配指定页。 */
export async function previewPptImportRecognition(source: { file?: File; versionId?: number; pageNo: number; title: string; materialType?: string }) {
  const body = new FormData();
  if (source.file) body.append('file', source.file);
  if (source.versionId !== undefined) body.append('versionId', String(source.versionId));
  body.append('pageNo', String(source.pageNo));
  body.append('title', source.title);
  if (source.materialType) body.append('materialType', source.materialType);
  return parse<PptImportRecognitionPreview>(
    await fetch(`${base}/imports/preview-recognition`, { method: 'POST', headers: headers(), body }),
  );
}

/** 提交原件、批次选择及页面分派结果并执行识别。 */
export interface PptImportNotificationExtras {
  cloudDocFeedback?: boolean;
  newsUrl?: string;
  detailUrl?: string;
  contactImage?: File;
}

/** 一次提交材料原件、可选附件、通知选项和页面核对结果。 */
export async function savePptImport(file: File, batch: { batchId: number } | { batchName: string }, assignments: PptImportAssignment[], previewPdf?: File, versionName?: string, materialType?: string, extras?: PptImportNotificationExtras) {
  const body = new FormData();
  body.append('file', file);
  if (previewPdf) body.append('previewPdf', previewPdf);
  if ('batchId' in batch) body.append('batchId', String(batch.batchId));
  else body.append('batchName', batch.batchName);
  if (materialType) body.append('materialType', materialType);
  if (versionName) body.append('versionName', versionName);
  if (extras?.cloudDocFeedback) body.append('cloudDocFeedback', 'true');
  if (extras?.newsUrl) body.append('newsUrl', extras.newsUrl);
  if (extras?.detailUrl) body.append('detailUrl', extras.detailUrl);
  if (extras?.contactImage) body.append('contactImage', extras.contactImage);
  // 页面归属作为 JSON 表单分段，与 PPT 文件在同一导入请求中提交。
  body.append('assignments', new Blob([JSON.stringify(assignments)], { type: 'application/json' }));
  return parse<PptVersion>(await fetch(`${base}/imports`, { method: 'POST', headers: headers(), body }));
}

/** 上传人补传或替换版本的配套 PDF，仅用于页面预览。 */
export async function uploadPptPreviewPdf(versionId: number, previewPdf: File) {
  const body = new FormData();
  body.append('previewPdf', previewPdf);
  return parse<{ status: string; pageCount: number }>(await fetch(`${base}/versions/${versionId}/preview-pdf`, {
    method: 'POST', headers: headers(), body,
  }));
}

/** 读取已上传版本的导入归属确认信息。 */
export async function reviewPptImport(id: number) {
  return parse<PptImportReview>(await fetch(`${base}/versions/${id}/import-review`, {
    method: 'POST', headers: headers(),
  }));
}
/** 确认已有版本的页面分派并触发识别。 */
export async function confirmPptImport(id: number, assignments: PptImportAssignment[]) {
  return parse<{ status: string }>(await fetch(`${base}/versions/${id}/import-review`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(assignments),
  }));
}
/** 请求对指定材料版本执行规则识别。 */
export async function analyzeVersion(versionId: number) {
  return parse<{ status: string; findingCount: number }>(await fetch(`${base}/versions/${versionId}/analyze`, { method: 'POST', headers: headers() }));
}
/** 按部门读取指定版本的识别事项。 */
export async function overview(versionId:number,department:string){return parse<PptFinding[]>(await fetch(`${base}/versions/${versionId}/departments/${encodeURIComponent(department)}/overview`,{headers:headers()}))}
/** 读取材料指定页的预览和识别元数据。 */
export async function slide(versionId:number,pageNo:number){return parse<PptSlide>(await fetch(`${base}/versions/${versionId}/slides/${pageNo}`,{headers:headers()}))}
/** 生成指定版本页面的预览图片地址。 */
export function slidePreviewUrl(versionId: number, pageNo: number, department?: string) {
  return `${base}/versions/${versionId}/slides/${pageNo}/preview${departmentQuery(department)}`;
}
/** 生成反馈附件图片的受控访问地址。 */
export function feedbackAttachmentUrl(id: number, name: string, department?: string) {
  return `${base}/findings/${id}/feedback-attachments/${encodeURIComponent(name)}${departmentQuery(department)}`;
}
/** 根据是否包含截图选择 JSON 或表单方式提交反馈。 */
export async function saveFeedback(id: number, payload: { judgement: string; explanation: string; baseRevision: string; handler?: string }, files: File[] = []) {
  const url = `${base}/findings/${id}/feedback`;
  if (!files.length) {
    return parse<{ status: string; findingStatus?: PptFinding['status'] }>(await fetch(url, {
      method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(payload),
    }));
  }
  const body = new FormData();
  body.append('judgement', payload.judgement);
  body.append('explanation', payload.explanation);
  body.append('baseRevision', payload.baseRevision);
  if (payload.handler !== undefined) body.append('handler', payload.handler);
  // 截图以重复的 attachments 表单字段上传，说明中的图片占位对应该文件顺序。
  files.forEach(file => body.append('attachments', file));
  return parse<{ status: string; findingStatus?: PptFinding['status'] }>(await fetch(url, { method: 'PUT', headers: headers(), body }));
}

/** 提交指定事项或经办位置的反馈完成请求。 */
export async function completePptFeedback(id: number, baseRevision: string) {
  return parse<{ findingStatus: PptFinding['status'] }>(await fetch(`${base}/findings/${id}/feedback-completion`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ baseRevision }),
  }));
}

/** 按事项提交已编辑的分栏，截图以各栏的顺序附在同一请求中。 */
export async function saveFindingFeedback(id: number, drafts: {
  handler: string; explanation: string | null; baseRevision: string; entryId?: string; decision?: string; files: File[];
}[], complete: boolean) {
  const url = `${base}/findings/${id}/feedback-save`;
  const submission = JSON.stringify({
    complete,
    drafts: drafts.map(({ handler, explanation, baseRevision, entryId, decision, files }) => ({
      handler, explanation, baseRevision, entryId, decision, attachmentCount: files.length,
    })),
  });
  if (drafts.every(draft => draft.files.length === 0)) {
    return parse<{ findingStatus: PptFinding['status']; completedHandlers: string[] }>(await fetch(url, {
      method: 'PUT', headers: jsonHeaders(), body: submission,
    }));
  }
  const body = new FormData();
  body.append('submission', new Blob([submission], { type: 'application/json' }));
  for (const draft of drafts) for (const file of draft.files) body.append('attachments', file);
  return parse<{ findingStatus: PptFinding['status']; completedHandlers: string[] }>(await fetch(url, {
    method: 'PUT', headers: headers(), body,
  }));
}

/** 删除单条事项，历史记录保留。 */
export async function deletePptFinding(versionId: number, findingId: number) {
  return parse(await fetch(`${base}/versions/${versionId}/findings/${findingId}`, { method: 'DELETE', headers: headers() }));
}

/** 一条待核对的重识别差异，含原命中、本次命中及经办人变化。 */
export interface PptReRecognitionChange {
  key: string;
  action: 'ADD' | 'UPDATE' | 'REMOVE' | 'RESTORE' | 'RESTORE_MANUAL' | 'ASSIGN' | 'SECTION' | 'REVIEW';
  pageNo: number;
  title: string | null;
  department: string;
  previousKeywords?: string | null;
  keywords?: string | null;
  previousSourceText?: string | null;
  sourceText?: string | null;
  addedHandlers?: string[] | null;
  canReopen?: boolean;
  reason?: string | null;
}

/** 预览时取得修订标识，确认时随选择一起提交。 */
export interface PptReRecognitionPreview {
  revision: string;
  changes: PptReRecognitionChange[];
  unchanged: number;
}

/** 用当前关键词预览已识别材料的差异。 */
export async function previewPptReRecognition(versionId: number, signal?: AbortSignal) {
  return parse<PptReRecognitionPreview>(await fetch(`${base}/versions/${versionId}/re-recognition/preview`, {
    method: 'POST', headers: headers(), cache: 'no-store', signal,
  }));
}

/** 提交此前预览的差异版本，数据变化后由用户重新核对。 */
export async function confirmPptReRecognition(versionId: number, revision: string, reopenKeys: string[] = []) {
  return parse<PptReRecognitionPreview>(await fetch(`${base}/versions/${versionId}/re-recognition`, {
    method: 'PUT', headers: jsonHeaders(), body: JSON.stringify({ revision, reopenKeys }),
  }));
}
