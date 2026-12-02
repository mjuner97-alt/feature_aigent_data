const BASE = '/v2/dimension/residual-strip-words';
const headers = () => ({ 'X-User-Id': localStorage.getItem('skill-user-id') || 'demo-user' });
const jsonHeaders = () => ({ ...headers(), 'Content-Type': 'application/json' });

export interface StripWordsResponse {
  words: string[];
}

async function parse<T>(response: Response, action: string): Promise<T> {
  if (!response.ok) throw new Error((await response.text()) || `${action}失败 (HTTP ${response.status})`);
  return response.json() as Promise<T>;
}

/** 当前残留门通用排除词, 保存后立即生效并跨重启持久化 */
export const getResidualStripWords = () =>
  fetch(`${BASE}`, { headers: headers() }).then(r => parse<StripWordsResponse>(r, '加载残留门通用排除词'));

export const saveResidualStripWords = (words: string[]) =>
  fetch(`${BASE}`, { method: 'POST', headers: jsonHeaders(), body: JSON.stringify({ words }) })
    .then(r => parse<StripWordsResponse>(r, '保存残留门通用排除词'));

export const reloadResidualStripWords = () =>
  fetch(`${BASE}/reload`, { method: 'POST', headers: headers() })
    .then(r => { if (!r.ok) throw new Error(`刷新失败 (HTTP ${r.status})`); });
