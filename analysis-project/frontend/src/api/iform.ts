import type {
  IformFormConfig,
  IformFormConfigInput,
  IformOptions,
} from '../types/iform';
import { apiErrorDetail } from '../utils/apiError';

const BASE = '/api/iform';

function authHeaders(): Record<string, string> {
  return { 'X-User-Id': localStorage.getItem('skill-user-id') || 'demo-user' };
}

function jsonHeaders(): Record<string, string> {
  return { ...authHeaders(), 'Content-Type': 'application/json' };
}

/** 全量配置列表 (配置广场, 含禁用) */
export async function listConfigs(): Promise<IformFormConfig[]> {
  const res = await fetch(`${BASE}/configs`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取 iform 配置失败 (${res.status})`);
  return res.json();
}

/** 启用配置清单 (聊天页「分析表单」入口) */
export async function listEnabled(): Promise<IformFormConfig[]> {
  const res = await fetch(`${BASE}/enabled`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取分析表单清单失败 (${res.status})`);
  return res.json();
}

export async function getConfig(scriptId: string): Promise<IformFormConfig> {
  const res = await fetch(`${BASE}/config?scriptId=${encodeURIComponent(scriptId)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取 iform 配置失败 (${res.status})`);
  return res.json();
}

export async function createConfig(input: IformFormConfigInput): Promise<IformFormConfig> {
  const res = await fetch(`${BASE}/config`, { method: 'POST', headers: jsonHeaders(), body: JSON.stringify(input) });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `新增失败 (HTTP ${res.status})`);
  return res.json();
}

export async function updateConfig(id: number, input: IformFormConfigInput): Promise<IformFormConfig> {
  const res = await fetch(`${BASE}/config?id=${id}`, { method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(input) });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `修改失败 (HTTP ${res.status})`);
  return res.json();
}

export async function deleteConfig(id: number): Promise<void> {
  const res = await fetch(`${BASE}/config?id=${id}`, { method: 'DELETE', headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `删除失败 (HTTP ${res.status})`);
}

/** 表单选项与默认值 (后端按 X-User-Id 一次性算好) */
export async function getOptions(): Promise<IformOptions> {
  const res = await fetch(`${BASE}/options`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取表单选项失败 (${res.status})`);
  return res.json();
}

/** 统计层级切换时的统计对象默认值 */
export async function getTargetDefault(level: string): Promise<string[]> {
  const res = await fetch(`${BASE}/target-default?level=${encodeURIComponent(level)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取统计对象默认值失败 (${res.status})`);
  return res.json();
}

/** 对比方式默认值 (环比=上一档 / 同比=去年同期) */
export async function getCompareDefault(compareType: string, statRange: string, analyzeRange: string): Promise<string[]> {
  const qs = new URLSearchParams({ compareType, statRange, analyzeRange });
  const res = await fetch(`${BASE}/compare-default?${qs.toString()}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取对比默认值失败 (${res.status})`);
  return res.json();
}

/** 提交执行已迁 chat 直执行轨 (2026/12/15 方案A): ChatPanel 以 {scriptId, iformParams} 走 /ai/chat。 */
