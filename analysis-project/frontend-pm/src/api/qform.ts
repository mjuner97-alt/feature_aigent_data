/**
 * qform 问数表单 API — pm 子应用 React 版 (与 Vue 端 src/api/qform.ts 同一批端点).
 *
 * X-User-Id 与 pm 其他 API 同源: localStorage 'analysis_project_userid', 缺省 demo-user。
 * qform.enabled=false 时 /api/qform/** 全部 404 → 调用方静默降级 (入口不显示)。
 */
import type { QFormModuleConfig, QFormOptions } from '../types/qform';

const BASE = '/api/qform';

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

/** 聊天页「问数表单」入口下拉: 启用模块清单 (qform.enabled=false 时 404 → 静默降级) */
export async function listModulesEnabled(): Promise<QFormModuleConfig[]> {
  const res = await fetch(`${BASE}/modules-enabled`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取问数模块失败 (${res.status})`);
  return res.json();
}

/** 模块配置 (metricScripts/featureParams 为 JSON 字符串) */
export async function getConfig(moduleKey: string): Promise<QFormModuleConfig> {
  const res = await fetch(`${BASE}/config?moduleKey=${encodeURIComponent(moduleKey)}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取问数模块配置失败 (${res.status})`);
  return res.json();
}

/** 表单选项与默认值 (拍板⑪ personOptions 成对 / 拍板⑫ drillValuesByDim 本人默认); statDim 变化惰性刷新 */
export async function getOptions(moduleKey: string, statDim?: string[]): Promise<QFormOptions> {
  const qs = new URLSearchParams({ moduleKey });
  if (statDim && statDim.length > 0) qs.set('statDim', statDim.join(','));
  const res = await fetch(`${BASE}/options?${qs.toString()}`, { headers: authHeaders() });
  if (!res.ok) throw new Error((await errorDetail(res)) || `获取问数选项失败 (${res.status})`);
  return res.json();
}
