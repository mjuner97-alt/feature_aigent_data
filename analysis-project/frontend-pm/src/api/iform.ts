/**
 * iform 表单 API — pm 子应用 React 版 (与 Vue 端 src/api/iform.ts 同一批端点).
 *
 * X-User-Id 与 ChatPage 同源: URL ?userId= 由调用方处理, 这里读 localStorage
 * 'analysis_project_userid' (SessionsSidebar.getOrCreateUserId 的持久化键), 缺省 demo-user.
 */
import type {
  IformFormConfig,
  IformOptions,
} from '../types/iform';

const BASE = '/api/iform';

function authHeaders(): Record<string, string> {
  const uid = localStorage.getItem('analysis_project_userid') || 'demo-user';
  return { 'X-User-Id': uid };
}

async function errorDetail(res: Response): Promise<string> {
  try {
    const body = await res.json();
    return body?.message || body?.error || '';
  } catch {
    return '';
  }
}

/** 聊天页「分析表单」入口下拉: enabled 配置清单 (iform.enabled=false 时 404 → 调用方静默降级) */
export async function listEnabled(): Promise<IformFormConfig[]> {
  const res = await fetch(`${BASE}/enabled`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取分析表单清单失败 (${res.status})`);
  return res.json();
}

export async function getConfig(scriptId: string): Promise<IformFormConfig> {
  const res = await fetch(`${BASE}/config?scriptId=${encodeURIComponent(scriptId)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取 iform 配置失败 (${res.status})`);
  return res.json();
}

/** 表单选项与默认值 (后端按 X-User-Id 一次性算好) */
export async function getOptions(): Promise<IformOptions> {
  const res = await fetch(`${BASE}/options`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取表单选项失败 (${res.status})`);
  return res.json();
}

/** 统计层级切换时的统计对象默认值 */
export async function getTargetDefault(level: string): Promise<string[]> {
  const res = await fetch(`${BASE}/target-default?level=${encodeURIComponent(level)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取统计对象默认值失败 (${res.status})`);
  return res.json();
}

/** 对比方式默认值 (环比=上一档 / 同比=去年同期) */
export async function getCompareDefault(compareType: string, statRange: string, analyzeRange: string): Promise<string[]> {
  const qs = new URLSearchParams({ compareType, statRange, analyzeRange });
  const res = await fetch(`${BASE}/compare-default?${qs.toString()}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取对比默认值失败 (${res.status})`);
  return res.json();
}

/** 提交执行已迁 chat 直执行轨 (2026/12/15 方案A): ChatPanel 以 {scriptId, iformParams} 走 /v2/ai/chat。 */
