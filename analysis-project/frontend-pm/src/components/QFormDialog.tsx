/**
 * QFormDialog - Python 脚本问数弹窗表单, pm 子应用 React 版.
 *
 * 与 Vue 端 QFormDialog.vue 同一后端契约 (问数方案 docs/202612/Python脚本问数弹窗表单iform方案.md,
 * 2026/12/21 八项拍板 + 12/22 拍板⑨⑩⑪⑫):
 *  - 一模块多指标脚本多选 (拍板⑧ 默认选第一个), 通用六槽位 + 特色化参数 (§6.2 appliesTo 过滤);
 *  - 能力收敛 (§5.6 拍板②): 按日期须全部已选支持 (byDate), 按半年恒展示 (拍板⑨);
 *  - 下钻维度五项恒可选 (拍板⑩); 统计组下钻的二级选人面板随「任一已选指标支持到人」显隐
 *    (drillToPerson 由配置页按 params_schema 人名参数自动识别, 非手动开关);
 *  - 拍板⑪: 按人下拉与组内人员面板展示 姓名(统一认证号) + 模糊搜索, 选中值/回传脚本仅认证号;
 *  - 拍板⑫: 下钻范围默认勾本人所在 (后端 defaults.drillValuesByDim, 空交集兜底全选);
 *  - 提交 (拍板⑤): scripts 数组回调 onSendToChat, 由 ChatPanel 以 req.scripts 走 chat 直执行轨。
 * pm 无 UI 库, 全部原生控件 + inline style (与 IFormDialog 风格一致)。
 */
import { useEffect, useRef, useState } from 'react';
import type {
  QFormFeatureParam,
  QFormMetricScript,
  QFormModuleConfig,
  QFormOptions,
  QFormPersonOption,
  QFormScriptPayload,
} from '../types/qform';
import { buildScriptParams, featureChoices, rangeOptions, timeChoices, TIME_TYPES, validTimeRange } from '../qform/mapping';
import { getConfig, getOptions } from '../api/qform';

const S: Record<string, React.CSSProperties> = {
  overlay: {
    position: 'fixed', inset: 0, background: 'rgba(15,23,42,0.45)', zIndex: 1000,
    display: 'flex', alignItems: 'center', justifyContent: 'center',
  },
  card: {
    background: '#ffffff', borderRadius: 12, width: 680, maxHeight: '88vh',
    display: 'flex', flexDirection: 'column', boxShadow: '0 20px 50px rgba(15,23,42,0.25)',
  },
  header: {
    padding: '14px 20px', borderBottom: '1px solid #e2e8f0',
    display: 'flex', justifyContent: 'space-between', alignItems: 'center',
  },
  title: { fontSize: '1.05rem', fontWeight: 600, color: '#0f172a', margin: 0 },
  body: { padding: '16px 20px', overflowY: 'auto', flex: 1, minHeight: 0 },
  row: { display: 'flex', alignItems: 'flex-start', marginBottom: 12, gap: 8 },
  label: { width: 90, flexShrink: 0, color: '#334155', fontSize: '0.9rem', paddingTop: 8 },
  control: {
    flex: 1, padding: '7px 10px', border: '1px solid #cbd5e1', borderRadius: 8,
    fontSize: '0.9rem', color: '#0f172a', background: '#ffffff',
  },
  radioGroup: { display: 'flex', gap: 6, flexWrap: 'wrap', flex: 1, paddingTop: 4 },
  radio: {
    padding: '5px 14px', borderRadius: 16, border: '1px solid #cbd5e1',
    background: '#ffffff', color: '#334155', fontSize: '0.85rem', cursor: 'pointer',
  },
  radioActive: { background: '#4f46e5', borderColor: '#4f46e5', color: '#ffffff' },
  btnAll: {
    padding: '7px 12px', borderRadius: 8, border: '1px solid #cbd5e1',
    background: '#f1f5f9', color: '#334155', fontSize: '0.82rem', cursor: 'pointer', flexShrink: 0,
  },
  divider: { borderTop: '1px solid #e2e8f0', margin: '14px 0 10px', color: '#64748b', fontSize: '0.82rem' },
  footer: {
    padding: '12px 20px', borderTop: '1px solid #e2e8f0',
    display: 'flex', justifyContent: 'flex-end', gap: 8,
  },
  btn: {
    padding: '7px 18px', borderRadius: 8, border: '1px solid #cbd5e1',
    background: '#ffffff', color: '#334155', fontSize: '0.9rem', cursor: 'pointer',
  },
  btnPrimary: {
    background: 'linear-gradient(135deg,#6366f1 0%,#8b5cf6 100%)', color: '#ffffff',
    border: 'none', fontWeight: 600,
  },
  error: { color: '#dc2626', fontSize: '0.85rem', marginBottom: 10 },
  msBox: {
    flex: 1, minHeight: 36, padding: '4px 8px', border: '1px solid #cbd5e1',
    borderRadius: 8, fontSize: '0.9rem', background: '#ffffff',
    display: 'flex', flexWrap: 'wrap', gap: 4, alignItems: 'center',
    cursor: 'pointer', position: 'relative',
  },
  msPlaceholder: { color: '#94a3b8' },
  msTag: {
    display: 'inline-flex', alignItems: 'center', gap: 4,
    background: '#eef2ff', color: '#3730a3', borderRadius: 6,
    padding: '2px 6px', fontSize: '0.82rem',
  },
  msTagX: { cursor: 'pointer', color: '#6366f1', fontWeight: 600 },
  msMenu: {
    position: 'absolute', top: '100%', left: 0, right: 0, zIndex: 950,
    background: '#ffffff', border: '1px solid #e2e8f0', borderRadius: 8,
    boxShadow: '0 8px 24px rgba(15,23,42,0.12)', maxHeight: 220,
    overflowY: 'auto', padding: '4px 0',
  },
  msSearch: {
    margin: '4px 8px', padding: '5px 8px', border: '1px solid #cbd5e1',
    borderRadius: 6, fontSize: '0.85rem', width: 'calc(100% - 32px)',
  },
  msItem: {
    display: 'flex', alignItems: 'center', gap: 8,
    padding: '5px 12px', fontSize: '0.88rem', color: '#0f172a',
    cursor: 'pointer', whiteSpace: 'nowrap',
  },
};

/** 自绘多选 (拍板⑪): 支持 label≠value 成对选项 + 菜单内模糊搜索 (按 label 过滤)。 */
function PairMultiSelect({ items, values, onChange, placeholder, searchable, clearable }: {
  items: { label: string; value: string }[];
  values: string[];
  onChange: (next: string[]) => void;
  placeholder?: string;
  searchable?: boolean;
  clearable?: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const rootRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const onDocMouseDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener('mousedown', onDocMouseDown);
    return () => document.removeEventListener('mousedown', onDocMouseDown);
  }, [open]);
  const labelOf = (v: string) => items.find(i => i.value === v)?.label ?? v;
  const visible = searchable && query
    ? items.filter(i => i.label.toLowerCase().includes(query.toLowerCase()))
    : items;
  return (
    <div ref={rootRef} style={{ flex: 1, position: 'relative' }}>
      <div style={S.msBox} onClick={() => setOpen(v => !v)}>
        {values.length === 0
          ? <span style={S.msPlaceholder}>{placeholder || '请选择'}</span>
          : values.map(v => (
            <span key={v} style={S.msTag}>
              {labelOf(v)}
              <span
                style={S.msTagX}
                onClick={e => { e.stopPropagation(); onChange(values.filter(x => x !== v)); }}
              >×</span>
            </span>
          ))}
      </div>
      {open && (
        <div style={S.msMenu}>
          {clearable && values.length > 0 && (
            <button type="button" style={S.btnAll} onClick={() => onChange([])}>清空范围</button>
          )}
          {searchable && (
            <input
              style={S.msSearch}
              placeholder="输入关键字模糊搜索"
              value={query}
              onChange={e => setQuery(e.target.value)}
              onClick={e => e.stopPropagation()}
            />
          )}
          {visible.length === 0 && <div style={{ ...S.msItem, color: '#94a3b8' }}>(无选项)</div>}
          {visible.map(it => {
            const selected = values.includes(it.value);
            return (
              <div
                key={it.value}
                style={{ ...S.msItem, color: selected ? '#2563eb' : '#0f172a' }}
                onClick={() => onChange(selected ? values.filter(x => x !== it.value) : [...values, it.value])}
              >
                <span>{it.label}</span>
                {selected && <span style={{ marginLeft: 'auto' }}>✓</span>}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

function parseJson<T>(raw: string | undefined, fallback: T): T {
  try {
    const parsed = raw ? (JSON.parse(raw) as T) : fallback;
    return parsed ?? fallback;
  } catch {
    return fallback;
  }
}

interface Props {
  moduleKey: string;
  open: boolean;
  onClose: () => void;
  /** 拍板⑤: scripts 数组回调, ChatPanel 以 req.scripts 走 chat 直执行轨 */
  onSendToChat: (scripts: QFormScriptPayload[], summary: string) => void;
}

export default function QFormDialog({ moduleKey, open, onClose, onSendToChat }: Props) {
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [config, setConfig] = useState<QFormModuleConfig | null>(null);
  const [options, setOptions] = useState<QFormOptions | null>(null);

  const [selectedMetrics, setSelectedMetrics] = useState<string[]>([]);
  const [statDim, setStatDim] = useState<string[]>([]);
  const [drillDim, setDrillDim] = useState('统计组');
  const [drillValues, setDrillValues] = useState<string[]>([]);
  const [personValues, setPersonValues] = useState<string[]>([]);
  const [timeType, setTimeType] = useState('按版本');
  const [timeValue, setTimeValue] = useState('');
  const [calendar, setCalendar] = useState(false);
  const [featureVals, setFeatureVals] = useState<Record<string, string | string[]>>({});

  const metricScripts: QFormMetricScript[] = parseJson(config?.metricScripts, []);
  const featureParams: QFormFeatureParam[] = parseJson(config?.featureParams, []);
  const personEntries: QFormPersonOption[] = options?.personOptions ?? [];

  const selected = metricScripts.filter(s => selectedMetrics.includes(s.scriptId));
  const dictionary = options?.dictionaryValues ?? {};
  const timeTypeOptions = timeChoices(selected);

  /** 任一已选指标支持到人 → 统计组下钻显示二级选人面板 (拍板⑩终版)。 */
  const showPersonPanel = drillDim === '统计组' && metricScripts.some(
    s => selectedMetrics.includes(s.scriptId) && s.capabilities?.drillToPerson === true);

  /** 拍板⑫: 取后端算好的各维度默认勾选 (本人所在 ∩ 域); 兜底域内全选。 */
  function ownDefaultsFor(dim: string, opts: QFormOptions | null): string[] {
    const own = opts?.defaults?.drillValuesByDim?.[dim];
    if (own && own.length > 0) return [...own];
    if (dim === '按人') return (opts?.personOptions ?? []).map(o => o.perNo);
    return [...(opts?.drillOptionsByDim?.[dim] ?? [])];
  }

  /** React 状态异步: config 刚 set 还未反映到派生 metricScripts, 必须由调用方把 cfg 传进来 (拍板⑧默认首指标)。 */
  function applyDefaults(cfg: QFormModuleConfig, opts: QFormOptions) {
    const scripts = parseJson<QFormMetricScript[]>(cfg.metricScripts, []);
    const first = scripts[0]?.scriptId;
    setSelectedMetrics(first ? [first] : []);
    setStatDim([...(opts.defaults.statDim || [])]);
    setDrillDim(opts.defaults.drillDim || '统计组');
    setDrillValues([...(opts.defaults.drillValues || [])]);
    setPersonValues([]);
    setCalendar(false);
    setTimeType(opts.defaults.timeType || '按版本');
    setTimeValue(opts.defaults.timeValue || '');
    setFeatureVals({});
  }

  // 打开弹窗 → 拉配置+选项, 应用默认值
  useEffect(() => {
    if (!open) return;
    let stale = false;
    setLoading(true);
    setError('');
    (async () => {
      try {
        const [cfg, opts] = await Promise.all([getConfig(moduleKey), getOptions(moduleKey)]);
        if (stale) return;
        setConfig(cfg);
        setOptions(opts);
        applyDefaults(cfg, opts);
      } catch (e) {
        if (!stale) setError(e instanceof Error ? e.message : '问数表单加载失败');
      } finally {
        if (!stale) setLoading(false);
      }
    })();
    return () => { stale = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, moduleKey]);

  // 统计维度变化 → 下钻选项随部门域惰性刷新, 默认按拍板⑫本人所在 ∩ 新域
  async function onStatDimChange(next: string[]) {
    setStatDim(next);
    setPersonValues([]);
    try {
      const opts = await getOptions(moduleKey, next);
      setOptions(opts);
      setDrillValues(ownDefaultsFor(drillDim, opts));
    } catch { /* 保留原选项 */ }
  }

  // 下钻维度变化 → 换选项源并按本人默认; 人员选择清空
  function onDrillDimChange(next: string) {
    setDrillDim(next);
    setPersonValues([]);
    setDrillValues(ownDefaultsFor(next, options));
  }

  function onTimeTypeChange(next: string) {
    setCalendar(next === '按日期' && !dictionary.timeRange?.length);
    setTimeType(next);
    setTimeValue(rangeOptions(next, options?.timeOptionsByType, dictionary)[0] ?? '');
  }

  useEffect(() => {
    if (!timeTypeOptions.includes(timeType)) onTimeTypeChange(timeTypeOptions[0] ?? '');
  }, [selectedMetrics, config]);

  const visibleFeatureParams = featureChoices(featureParams, selected, dictionary);

  function buildParams(script: QFormMetricScript) {
    return buildScriptParams(script, {
      statDim, drillDim, drillValues, personValues, timeType, timeValue, featureVals,
    }, visibleFeatureParams, dictionary);
  }

  /** 用户气泡摘要 (方案 §7.2): 表单值拼可读文案, 选人回显 姓名(认证号)。 */
  function buildSummary(): string {
    const lines: string[] = [`【问数表单】${config?.title || ''}`];
    const labels = metricScripts
      .filter(s => selectedMetrics.includes(s.scriptId))
      .map(s => s.label || s.scriptId);
    lines.push(`指标: ${labels.join('、')}`);
    lines.push(`统计维度: ${statDim.join('、')}`);
    if (drillDim === '不下钻') {
      lines.push('下钻维度: 不下钻');
    } else {
      const noLabel = (v: string) => personEntries.find(o => o.perNo === v)?.label ?? v;
      const rangeText = drillDim === '按人'
        ? drillValues.map(noLabel).join('、')
        : drillValues.join('、');
      const parts = [`下钻维度: ${drillDim}`, `下钻范围: ${rangeText || '不限'}`];
      if (showPersonPanel && personValues.length > 0) {
        parts.push(`人员: ${personValues.map(noLabel).join('、')}`);
      }
      lines.push(parts.join('，'));
    }
    lines.push('时间维度: ' + timeType + '，时间范围: ' + timeValue);
    return lines.join('\n');
  }

  function submit() {
    if (selectedMetrics.length === 0) { setError('请选择指标名称'); return; }
    if (statDim.length === 0) { setError('请选择统计维度（部门）'); return; }
    if (!timeTypeOptions.includes(timeType)) { setError('所选指标没有共同时间维度，请分开查询'); return; }
    if (!validTimeRange(timeType, timeValue, timeValueOptions, calendar)) { setError('请选择有效时间范围'); return; }
    const scripts: QFormScriptPayload[] = [];
    for (const scriptId of selectedMetrics) {
      const script = metricScripts.find(s => s.scriptId === scriptId);
      if (!script) continue;
      const params = buildParams(script);
      if (params) scripts.push({ scriptId, params });
    }
    if (scripts.length === 0) { setError('没有可执行的指标脚本'); return; }
    setSubmitting(true);
    try {
      onSendToChat(scripts, buildSummary());
    } finally {
      setSubmitting(false);
    }
  }

  if (!open) return null;

  const drillValueItems: { label: string; value: string }[] = drillDim === '按人'
    ? personEntries.map(o => ({ label: o.label, value: o.perNo }))
    : (options?.drillOptionsByDim?.[drillDim] ?? []).map(v => ({ label: v, value: v }));
  // 组内人员范围随统计组联动。
  const effectivePersons = drillDim !== '统计组' || drillValues.length === 0
    ? personEntries
    : personEntries.filter(p => (p.groups ?? []).some(g => drillValues.includes(g)));
  const personItems = effectivePersons.map(o => ({ label: o.label, value: o.perNo }));
  const statDimAll: string[] = options?.statDimOptions ?? [];
  const timeValueOptions: string[] = rangeOptions(timeType, options?.timeOptionsByType, dictionary);

  return (
    <div style={S.overlay} onClick={onClose}>
      <div style={S.card} onClick={e => e.stopPropagation()}>
        <div style={S.header}>
          <h3 style={S.title}>{config?.title || '问数表单'}</h3>
          <button style={{ ...S.btn, border: 'none', background: 'transparent', fontSize: '1.1rem' }} onClick={onClose}>×</button>
        </div>
        <div style={S.body}>
          {loading && <div style={{ color: '#64748b', marginBottom: 10 }}>加载中…</div>}
          {error && <div style={S.error}>{error}</div>}

          <div style={S.row}>
            <span style={S.label}>指标名称</span>
            <PairMultiSelect
              items={metricScripts.map(s => ({ label: s.label || s.scriptId, value: s.scriptId }))}
              values={selectedMetrics}
              onChange={setSelectedMetrics}
              placeholder="可多选（默认选第一个，拍板⑧）"
              searchable
            />
          </div>

          <div style={S.row}>
            <span style={S.label}>统计维度</span>
            <PairMultiSelect
              items={statDimAll.map(v => ({ label: v, value: v }))}
              values={statDim}
              onChange={onStatDimChange}
              placeholder="部门多选，默认本人所在部门"
            />
            <button style={S.btnAll} onClick={() => onStatDimChange([...statDimAll])}>全选</button>
          </div>

          <div style={S.row}>
            <span style={S.label}>下钻维度</span>
            <select style={S.control} value={drillDim} onChange={e => onDrillDimChange(e.target.value)}>
              {['统计组', '产品线', '应用', '按人', '不下钻'].map(d => (
                <option key={d} value={d}>{d}</option>
              ))}
            </select>
          </div>

          {drillDim !== '不下钻' && (
            <div style={S.row}>
              <span style={S.label}>下钻范围</span>
              {/* 拍板⑭ (左右多级别展示): 左=维度值(统计组), 右=组内人员按左栏所选组级联过滤 */}
              <div style={{ display: 'flex', gap: 8, flex: 1, alignItems: 'flex-start', minWidth: 0 }}>
                <PairMultiSelect
                  clearable
                  items={drillValueItems}
                  values={drillValues}
                  onChange={next => {
                    setDrillValues(next);
                    if (drillDim === '统计组' && next.length) {
                      const valid = new Set(personEntries.filter(p => p.groups?.some(g => next.includes(g))).map(p => p.perNo));
                      setPersonValues(prev => prev.filter(no => valid.has(no)));
                    }
                  }}
                  placeholder={drillDim === '按人' ? '按姓名或认证号搜索，留空不限' : '可多选，留空不限'}
                  searchable={drillDim === '按人'}
                />
                {showPersonPanel && (
                  <PairMultiSelect
                    items={personItems}
                    values={personValues}
                    onChange={setPersonValues}
                    placeholder="组内人员（按所选统计组级联，姓名/认证号模糊搜索）"
                    searchable
                  />
                )}
              </div>
            </div>
          )}

          <div style={S.row}>
            <span style={S.label}>时间维度</span>
            <div style={S.radioGroup}>
              {TIME_TYPES.map(t => (
                <button
                  key={t}
                  disabled={!timeTypeOptions.includes(t)}
                  style={{ ...S.radio, ...(timeType === t ? S.radioActive : {}),
                    ...(!timeTypeOptions.includes(t) ? { opacity: 0.45, cursor: 'not-allowed' } : {}) }}
                  onClick={() => { if (t !== timeType) onTimeTypeChange(t); }}
                >{t}</button>
              ))}
            </div>
          </div>

          <div style={S.row}>
            <span style={S.label}>时间范围</span>
            <div style={{ display: 'flex', gap: 8, flex: 1, flexWrap: 'wrap', minWidth: 0 }}>
              {timeType === '按日期' && [false, true].map(mode => (
                <button key={String(mode)} type="button" aria-pressed={calendar === mode}
                  disabled={!mode && !timeValueOptions.length}
                  style={{ ...S.radio, ...(calendar === mode ? S.radioActive : {}) }}
                  onClick={() => {
                    if (calendar === mode) return;
                    setCalendar(mode);
                    setTimeValue(mode ? '' : timeValueOptions[0] ?? '');
                    setError('');
                  }}>{mode ? '指定日期' : '快捷选项'}</button>
              ))}
              {calendar ? (
                <input type="date" aria-label="指定日期" style={S.control} value={timeValue}
                  onChange={e => setTimeValue(e.target.value)} />
              ) : (
                <select style={S.control} value={timeValue} onChange={e => setTimeValue(e.target.value)}>
                  {!timeValueOptions.length && <option value="">{timeTypeOptions.length ? '该维度暂无可用时间范围' : '所选指标没有共同时间维度'}</option>}
                  {timeValueOptions.map(opt => <option key={opt} value={opt}>{opt}</option>)}
                </select>
              )}
            </div>
          </div>

          {visibleFeatureParams.length > 0 && (
            <>
              <div style={S.divider}>特色化参数</div>
              {visibleFeatureParams.map(fp => (
                <div style={S.row} key={fp.param}>
                  <span style={S.label}>{fp.label || fp.param}</span>
                  {!fp.options?.length && (fp.control === '单选下拉' || fp.control === '多选下拉') ? (
                    <>
                      <input list={'qform-' + fp.param} style={S.control} placeholder="输入参数值"
                        value={featureVals[fp.param] || ''}
                        onChange={e => {
                          const value = e.target.value;
                          setFeatureVals(v => ({ ...v, [fp.param]: value }));
                        }} />
                      <datalist id={'qform-' + fp.param}>
                        {['topN', 'minCount'].includes(fp.param) && ['1','3','5','10','20','50'].map(v => <option key={v} value={v} />)}
                      </datalist>
                    </>
                  ) : fp.control === '单选下拉' ? (
                    <select
                      style={S.control}
                      value={(featureVals[fp.param] as string) || ''}
                      onChange={e => setFeatureVals(v => ({ ...v, [fp.param]: e.target.value }))}
                    >
                      <option value="">请选择</option>
                      {(fp.options ?? []).map(opt => <option key={opt} value={opt}>{opt}</option>)}
                    </select>
                  ) : fp.control === '多选下拉' ? (
                    <PairMultiSelect
                      items={(fp.options ?? []).map(v => ({ label: v, value: v }))}
                      values={(featureVals[fp.param] as string[]) || []}
                      onChange={nv => setFeatureVals(v => ({ ...v, [fp.param]: nv }))}
                    />
                  ) : fp.control === '日期' ? (
                    <input
                      type="date"
                      style={S.control}
                      value={(featureVals[fp.param] as string) || ''}
                      onChange={e => setFeatureVals(v => ({ ...v, [fp.param]: e.target.value }))}
                    />
                  ) : (
                    <input
                      style={S.control}
                      value={(featureVals[fp.param] as string) || ''}
                      onChange={e => setFeatureVals(v => ({ ...v, [fp.param]: e.target.value }))}
                    />
                  )}
                </div>
              ))}
            </>
          )}
        </div>
        <div style={S.footer}>
          <button style={S.btn} onClick={onClose}>关闭</button>
          <button
            style={{ ...S.btnPrimary, ...(submitting ? S.btn : {}) }}
            disabled={submitting || loading}
            onClick={submit}
          >{submitting ? '发送中…' : '发送到对话执行'}</button>
        </div>
      </div>
    </div>
  );
}
