/** Python 脚本问数弹窗表单 (qform) API 封装 (问数方案 §7)。X-User-Id 走登录用户。 */
import type { QFormModuleConfig, QFormModuleConfigInput, QFormOptions } from '../types/qform';
import { apiErrorDetail } from '../utils/apiError';

const BASE = '/api/qform';

function authHeaders(): Record<string, string> {
  return { 'X-User-Id': localStorage.getItem('skill-user-id') || 'demo-user' };
}

function jsonHeaders(): Record<string, string> {
  return { ...authHeaders(), 'Content-Type': 'application/json' };
}

/** 全量模块列表 (含禁用, 配置页用) */
export async function listModules(): Promise<QFormModuleConfig[]> {
  const res = await fetch(`${BASE}/modules`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取问数模块失败 (${res.status})`);
  return res.json();
}

/** 启用模块清单 (聊天页「问数表单」入口下拉用) */
export async function listEnabledModules(): Promise<QFormModuleConfig[]> {
  const res = await fetch(`${BASE}/modules-enabled`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取问数模块失败 (${res.status})`);
  return res.json();
}

export async function getModule(moduleKey: string): Promise<QFormModuleConfig> {
  const res = await fetch(`${BASE}/config?moduleKey=${encodeURIComponent(moduleKey)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取问数模块失败 (${res.status})`);
  return res.json();
}

export async function createModule(input: QFormModuleConfigInput): Promise<QFormModuleConfig> {
  const res = await fetch(`${BASE}/config`, { method: 'POST', headers: jsonHeaders(), body: JSON.stringify(input) });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `新增失败 (HTTP ${res.status})`);
  return res.json();
}

export async function updateModule(id: number, input: QFormModuleConfigInput): Promise<QFormModuleConfig> {
  const res = await fetch(`${BASE}/config?id=${id}`, { method: 'PUT', headers: jsonHeaders(), body: JSON.stringify(input) });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `修改失败 (HTTP ${res.status})`);
  return res.json();
}

export async function deleteModule(id: number): Promise<void> {
  const res = await fetch(`${BASE}/config?id=${id}`, { method: 'DELETE', headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `删除失败 (HTTP ${res.status})`);
}

/**
 * 表单选项与默认值 (后端按 X-User-Id 一次性算好)。
 * @param statDim 已选统计维度 (部门清单) — 下钻选项随该域惰性刷新; 空用本人部门默认域
 */
export async function getQFormOptions(moduleKey?: string, statDim?: string[]): Promise<QFormOptions> {
  const qs = new URLSearchParams();
  if (moduleKey) qs.set('moduleKey', moduleKey);
  if (statDim && statDim.length > 0) qs.set('statDim', statDim.join(','));
  const res = await fetch(`${BASE}/options?${qs.toString()}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await apiErrorDetail(res)) || `获取问数表单选项失败 (${res.status})`);
  return res.json();
}
