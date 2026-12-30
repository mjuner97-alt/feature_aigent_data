/**
 * Trace API client.
 *
 * GET /api/trace/conversations/export → 问答 Excel
 *   GET /api/trace/conversations       → ConversationListResponse
 *   GET /api/trace/{conversationId}    → TraceDetailResponse
 */

import type {
  ConversationListResponse,
  TraceDetailResponse,
} from '../types/trace';
import { apiError } from '../utils/apiError';

const BASE = '/api/trace';

async function http<T>(url: string): Promise<T> {
  const res = await fetch(url);
  if (!res.ok) throw await apiError(res, `Trace API ${url} failed: ${res.status}`);
  return res.json() as Promise<T>;
}

function toQuery(params: Record<string, unknown>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== '') sp.append(k, String(v));
  }
  const s = sp.toString();
  return s ? `?${s}` : '';
}

/** 会话列表。 */
export function listConversations(
  source?: string,
  userId?: string,
  keyword?: string,
  page = 0,
  size = 20,
  environment?: string,
  startDate?: string,
  endDate?: string,
): Promise<ConversationListResponse> {
  return http<ConversationListResponse>(
    `${BASE}/conversations${toQuery({ source, userId, keyword, page, size, environment, startDate, endDate })}`,
  );
}

/** 下载符合条件的全部轮次，空结果返回 null，请求或生成失败时抛出错误。 */
export async function exportConversations(filters: {
  scope: 'mine' | 'all'; environment: string; userId?: string; keyword?: string;
  startDate?: string; endDate?: string;
}): Promise<Blob | null> {
  const response = await fetch(`${BASE}/conversations/export${toQuery(filters)}`);
  if (response.status === 204) return null;
  if (!response.ok) throw await apiError(response, '会话导出失败');
  if (!response.headers.get('content-type')?.includes('spreadsheetml.sheet')) {
    throw new Error('未收到 Excel 文件，请刷新后重试');
  }
  return response.blob();
}

/** 单会话详情（含事件 JSON 字符串列表）。 */
export function getTraceDetail(conversationId: string): Promise<TraceDetailResponse> {
  return http<TraceDetailResponse>(`${BASE}/${encodeURIComponent(conversationId)}`);
}

/**
 * 按关键字搜索会话（conversationId / userId 模糊匹配）。
 * 后端无独立搜索端点时复用 listConversations，前端按关键字过滤。
 */
export async function search(
  keyword: string,
  page = 0,
  size = 20,
): Promise<ConversationListResponse> {
  const data = await listConversations(undefined, undefined, undefined, page, size);
  if (!keyword.trim()) return data;
  const kw = keyword.toLowerCase();
  const filtered = data.conversations.filter(
    (c) =>
      c.conversationId.toLowerCase().includes(kw) ||
      c.userId.toLowerCase().includes(kw) ||
      (c.agentName ?? '').toLowerCase().includes(kw),
  );
  return {
    conversations: filtered,
    total: filtered.length,
    page,
    size,
  };
}
