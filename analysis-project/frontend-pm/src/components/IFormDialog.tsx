/**
 * IFormDialog - Python 脚本分析弹窗表单, pm 子应用 React 版.
 *
 * 与 Vue 端 IFormDialog.vue 同一后端契约 (iform 弹窗表单方案 §5-§7, 2026/12/15 拍板):
 * 槽位联动全在前端 (层级切换换对象默认值/范围切换换时间下拉/对比方式切换显隐),
 * 对比默认值调 /api/iform/compare-default 保持业务逻辑在后端。提交 (2026/12/15 方案A
 * 拍板): 不再走 /api/iform/execute 弹窗内回显, 改回调 onSendToChat 由 ChatPanel
 * 以 {scriptId, iformParams} 走 /v2/ai/chat 直执行轨, 结果流式渲染进主聊天页。
 * pm 无 UI 库, 全部原生控件 + inline style (与 ChatPanel 风格一致)。
 * 2026/12/16 修订: 「对比指定版本」→「对比范围」; 对比范围=一级轴+二级多选级联
 * (二级选项复用统计范围三年窗口); 跨轴对比提交 compareTimeType 槽位参数。
 */
import { useEffect, useRef, useState } from 'react';
import type {
  IformFormConfig,
  IformFormSchema,
  IformOptions,
} from '../types/iform';
import {
  IFORM_COMPARE_TYPES,
  IFORM_STAT_LEVELS,
  IFORM_STAT_RANGES,
} from '../types/iform';
import {
  getCompareDefault,
  getConfig,
  getOptions,
  getTargetDefault,
} from '../api/iform';

const S: Record<string, React.CSSProperties> = {
  overlay: {
    position: 'fixed', inset: 0, background: 'rgba(15,23,42,0.45)', zIndex: 1000,
    display: 'flex', alignItems: 'center', justifyContent: 'center',
  },
  card: {
    background: '#ffffff', borderRadius: 12, width: 720, maxHeight: '86vh',
    display: 'flex', flexDirection: 'column', boxShadow: '0 20px 50px rgba(15,23,42,0.25)',
  },
  header: {
    padding: '14px 20px', borderBottom: '1px solid #e2e8f0',
    display: 'flex', justifyContent: 'space-between', alignItems: 'center',
  },
  title: { fontSize: '1.05rem', fontWeight: 600, color: '#0f172a', margin: 0 },
  body: { padding: '16px 20px', overflowY: 'auto', flex: 1, minHeight: 0 },
  metricLine: { color: '#64748b', fontSize: '0.85rem', marginBottom: 12 },
  row: { display: 'flex', alignItems: 'center', marginBottom: 12, gap: 8 },
  label: { width: 90, flexShrink: 0, color: '#334155', fontSize: '0.9rem' },
  control: {
    flex: 1, padding: '7px 10px', border: '1px solid #cbd5e1', borderRadius: 8,
    fontSize: '0.9rem', color: '#0f172a', background: '#ffffff',
  },
  radioGroup: { display: 'flex', gap: 6, flexWrap: 'wrap' },
  radio: {
    padding: '5px 14px', borderRadius: 16, border: '1px solid #cbd5e1',
    background: '#ffffff', color: '#334155', fontSize: '0.85rem', cursor: 'pointer',
  },
  radioActive: { background: '#4f46e5', borderColor: '#4f46e5', color: '#ffffff' },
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
  btnDisabled: { background: '#e2e8f0', color: '#94a3b8', cursor: 'not-allowed', border: 'none' },
  error: { color: '#dc2626', fontSize: '0.85rem', marginBottom: 10 },
  msBox: {
    flex: 1, minHeight: 36, padding: '4px 8px', border: '1px solid #cbd5e1',
    borderRadius: 8, fontSize: '0.9rem', background: '#ffffff',
    display: 'flex', flexWrap: 'wrap', gap: 4, alignItems: 'center',
    cursor: 'pointer', position: 'relative',
  },
  msBoxDisabled: { background: '#f1f5f9', cursor: 'default' },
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
  msItem: {
    display: 'flex', alignItems: 'center', gap: 8,
    padding: '5px 12px', fontSize: '0.88rem', color: '#0f172a',
    cursor: 'pointer', whiteSpace: 'nowrap',
  },
};

/** 自绘多选: 标签反显(可单个×删除) + 点文字勾选下拉, 代替原生 select multiple
 *  (原生点选会清掉其他选中项且无标签, 2026/12/15 pm 端实测反馈)。
 *  2026/12/16 修: 去 checkbox 整行点文字即勾选(选中蓝色+✓, 对齐 el-select)
 *  + 点外部区域自动收起。 */
function MultiSelect({ options, values, onChange, disabled, placeholder, maxHeight }: {
  options: string[];
  values: string[];
  onChange: (next: string[]) => void;
  disabled?: boolean;
  placeholder?: string;
  maxHeight?: number;
}) {
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!open) return;
    const onDocMouseDown = (e: MouseEvent) => {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onDocMouseDown);
    return () => document.removeEventListener('mousedown', onDocMouseDown);
  }, [open]);
  return (
    <div ref={rootRef} style={{ flex: 1, position: 'relative' }}>
      <div
        style={{ ...S.msBox, ...(disabled ? S.msBoxDisabled : {}) }}
        onClick={() => { if (!disabled) setOpen(v => !v); }}
      >
        {values.length === 0
          ? <span style={S.msPlaceholder}>{placeholder || '请选择'}</span>
          : values.map(v => (
            <span key={v} style={S.msTag}>
              {v}
              {!disabled && (
                <span
                  style={S.msTagX}
                  onClick={e => {
                    e.stopPropagation();
                    onChange(values.filter(x => x !== v));
                  }}
                >×</span>
              )}
            </span>
          ))}
      </div>
      {open && (
        <div style={{ ...S.msMenu, ...(maxHeight ? { maxHeight } : {}) }}>
          {options.length === 0 && (
            <div style={{ ...S.msItem, color: '#94a3b8' }}>(无选项)</div>
          )}
          {options.map(opt => {
            const selected = values.includes(opt);
            return (
              <div
                key={opt}
                style={{ ...S.msItem, color: selected ? '#2563eb' : '#0f172a' }}
                onClick={() => onChange(
                  selected ? values.filter(x => x !== opt) : [...values, opt],
                )}
              >
                <span>{opt}</span>
                {selected && <span style={{ marginLeft: 'auto' }}>✓</span>}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

interface Props {
  scriptId: string;
  open: boolean;
  onClose: () => void;
  /** 方案A 拍板: 提交不走弹窗内执行, 由 ChatPanel 以 {scriptId, iformParams} 走 chat 直执行轨 */
  onSendToChat: (scriptId: string, params: Record<string, unknown>, summary: string) => void;
}

export default function IFormDialog({ scriptId, open, onClose, onSendToChat }: Props) {
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [config, setConfig] = useState<IformFormConfig | null>(null);
  const [schema, setSchema] = useState<IformFormSchema>({});
  const [options, setOptions] = useState<IformOptions | null>(null);

  const [statLevel, setStatLevel] = useState('部门');
  const [statTarget, setStatTarget] = useState<string[]>([]);
  const [statRange, setStatRange] = useState('按版本');
  const [analyzeRange, setAnalyzeRange] = useState('');
  const [compareType, setCompareType] = useState('环比');
  const [compareVersion, setCompareVersion] = useState<string[]>([]);
  const [compareTimeType, setCompareTimeType] = useState('按版本');
  const [compareLocked, setCompareLocked] = useState(true);
  const [projectInput, setProjectInput] = useState('');

  const [submitting, setSubmitting] = useState(false);

  const slotEnabled = (key: keyof IformFormSchema) => schema[key]?.enabled === true;
  const paramOf = (key: keyof IformFormSchema) => schema[key]?.param;
  const metricFixed = (() => {
    const spec = schema.metricScope;
    return spec?.enabled && spec.fixed ? spec.fixed : null;
  })();

  const statTargetOptions = options?.statTargetByLevel?.[statLevel] ?? [];
  const analyzeRangeOptions = options?.analyzeRangeOptionsByRange?.[statRange] ?? [];
  // 对比候选: 环比/同比(锁定)按统计范围给同档位清单, 使默认值(上一档/去年同期)
  // 必然在候选内被选中反显; 对比范围二级按所选一级轴换源 (2026/12/16 拍板)。
  const compareCandidates = compareType === '对比范围'
    ? options?.analyzeRangeOptionsByRange?.[compareTimeType] ?? []
    : analyzeRangeOptions;

  // 统计层级切换 → 统计对象默认值 (研发部=标准部门全选, 其余=本人归属)
  async function onStatLevelChange(level: string) {
    setStatLevel(level);
    try {
      setStatTarget(await getTargetDefault(level));
    } catch {
      setStatTarget([]);
    }
  }

  // 统计范围切换 → 分析范围下拉换源 + 默认值; 对比默认值跟随
  function onStatRangeChange(range: string) {
    setStatRange(range);
    const def = options?.defaults.analyzeRangeByRange?.[range] || '';
    setAnalyzeRange(def);
    void refreshCompareDefault(compareType, range, def);
  }

  // 分析范围变化 → 环比/同比默认对比版本跟随选中值
  function onAnalyzeRangeChange(value: string) {
    setAnalyzeRange(value);
    void refreshCompareDefault(compareType, statRange, value);
  }

  async function onCompareTypeChange(type: string) {
    setCompareType(type);
    if (type === '环比' || type === '同比') {
      setCompareLocked(true);
      await refreshCompareDefault(type, statRange, analyzeRange);
    } else if (type === '对比范围') {
      setCompareTimeType(statRange); // 一级轴默认跟随统计范围
      setCompareLocked(false);
      setCompareVersion([]);
    } else {
      setCompareLocked(true);
      setCompareVersion([]);
    }
  }

  // 对比范围一级轴切换 → 二级候选换源, 已选值清空
  function onCompareTimeTypeChange(axis: string) {
    setCompareTimeType(axis);
    if (compareType === '对比范围') {
      setCompareVersion([]);
    }
  }

  async function refreshCompareDefault(type: string, range: string, value: string) {
    if (type !== '环比' && type !== '同比') return;
    if (!value) return;
    try {
      setCompareVersion(await getCompareDefault(type, range, value));
    } catch {
      setCompareVersion([]);
    }
  }

  useEffect(() => {
    if (!open) return;
    let stale = false;
    setLoading(true);
    setError('');
    (async () => {
      try {
        const [cfg, opts] = await Promise.all([getConfig(scriptId), getOptions()]);
        if (stale) return;
        setConfig(cfg);
        let parsed: IformFormSchema = {};
        try {
          parsed = JSON.parse(cfg.formSchema || '{}') as IformFormSchema;
        } catch { /* 旧脏数据按空配置打开 */ }
        setSchema(parsed);
        setOptions(opts);
        const d = opts.defaults;
        setStatLevel(d.statLevel || '部门');
        setStatTarget([...(d.statTarget || [])]);
        setStatRange(d.statRange || '按版本');
        setAnalyzeRange(d.analyzeRangeByRange?.[d.statRange || '按版本'] || '');
        const ct = d.compareType || '环比';
        setCompareType(ct);
        if (ct === '环比' || ct === '同比') {
          setCompareVersion([...(d.compareVersionByRule?.[ct]?.[d.statRange || '按版本'] || [])]);
          setCompareLocked(true);
        } else if (ct === '对比范围') {
          setCompareTimeType(d.statRange || '按版本');
          setCompareVersion([]);
          setCompareLocked(false);
        } else {
          setCompareVersion([]);
          setCompareLocked(true);
        }
        setProjectInput('');
      } catch (e) {
        if (!stale) {
          setError(e instanceof Error ? e.message : '表单加载失败');
        }
      } finally {
        if (!stale) setLoading(false);
      }
    })();
    return () => { stale = true; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, scriptId]);

  function parseProjectInput(): string[] {
    return projectInput.split(/[,,、\s]+/).map(s => s.trim()).filter(Boolean);
  }

  function submit() {
    if (!config) return;
    const targets = statLevel === '项目' ? parseProjectInput() : statTarget;
    if (slotEnabled('statTarget') && statLevel !== '研发部' && targets.length === 0) {
      setError('请选择统计对象');
      return;
    }
    if (slotEnabled('analyzeRange') && !analyzeRange) {
      setError('请选择分析范围');
      return;
    }
    if (compareType === '对比范围' && compareVersion.length === 0) {
      setError('对比范围至少选择一个值');
      return;
    }
    setError('');
    const params: Record<string, unknown> = {};
    const put = (key: keyof IformFormSchema, value: unknown) => {
      const param = paramOf(key);
      if (param && slotEnabled(key)) params[param] = value;
    };
    put('statLevel', statLevel);
    put('statTarget', [...targets]); // 研发部拍板②: 传完整部门清单
    put('statRange', statRange);
    put('analyzeRange', analyzeRange);
    put('compareType', compareType);
    if (compareType !== '不对比') {
      put('compareVersion', [...compareVersion]);
    }
    if (compareType === '对比范围') {
      put('compareTimeType', compareTimeType); // 跨轴对比时脚本按此轴过滤
    }
    setSubmitting(true);
    try {
      onSendToChat(scriptId, params, buildSummary(config.title));
    } finally {
      setSubmitting(false);
    }
  }

  /** 用户气泡摘要 (2026/12/15 拍板): 按启用槽位拼可读文案, 随 chat 请求进聊天记录。 */
  function buildSummary(title: string): string {
    const lines: string[] = [`【分析表单】${title}`];
    if (slotEnabled('statLevel')) lines.push(`统计层级: ${statLevel}`);
    if (slotEnabled('statTarget')) {
      const targets = statLevel === '项目' ? parseProjectInput() : statTarget;
      if (targets.length > 0) lines.push(`统计对象: ${targets.join('、')}`);
    }
    if (slotEnabled('statRange')) lines.push(`统计范围: ${statRange}`);
    if (slotEnabled('analyzeRange') && analyzeRange) lines.push(`分析范围: ${analyzeRange}`);
    if (slotEnabled('compareType')) {
      let cmp = compareType;
      if (compareType !== '不对比' && compareVersion.length > 0) {
        const axis = compareType === '对比范围' && compareTimeType !== statRange
          ? `(${compareTimeType})` : '';
        cmp = `${compareType}${axis} ${compareVersion.join('、')}`;
      }
      lines.push(`对比方式: ${cmp}`);
    }
    return lines.join('\n');
  }

  if (!open) return null;

  const title = config?.title || '分析表单';

  return (
    <div style={S.overlay} onClick={onClose}>
      <div style={S.card} onClick={e => e.stopPropagation()}>
        <div style={S.header}>
          <h3 style={S.title}>{title}</h3>
          <button style={S.btn} onClick={onClose}>×</button>
        </div>
        <div style={S.body}>
          {loading && <div style={{ color: '#64748b' }}>加载中…</div>}
          {error && <div style={S.error}>{error}</div>}
          {!loading && metricFixed && <div style={S.metricLine}>指标范围:{metricFixed}</div>}
          {!loading && (
            <>
              {slotEnabled('statLevel') && (
                <>
                  <div style={S.row}>
                    <span style={S.label}>统计层级</span>
                    <select
                      style={{ ...S.control, flex: '0 0 220px' }}
                      value={statLevel}
                      onChange={e => void onStatLevelChange(e.target.value)}
                    >
                      {IFORM_STAT_LEVELS.map(lv => <option key={lv} value={lv}>{lv}</option>)}
                    </select>
                  </div>
                  <div style={S.row}>
                    <span style={S.label}>统计对象</span>
                    {statLevel !== '项目' ? (
                      <MultiSelect
                        options={statTargetOptions}
                        values={statTarget}
                        onChange={setStatTarget}
                        placeholder={statLevel === '研发部' ? '杭研所有部门（默认全选）' : '可多选'}
                      />
                    ) : (
                      <input
                        style={S.control}
                        value={projectInput}
                        onChange={e => setProjectInput(e.target.value)}
                        placeholder="手工输入项目编号, 逗号/空格分隔可多个"
                      />
                    )}
                  </div>
                </>
              )}

              {slotEnabled('statRange') && (
                <>
                  <div style={S.row}>
                    <span style={S.label}>统计范围</span>
                    <div style={S.radioGroup}>
                      {IFORM_STAT_RANGES.map(r => (
                        <button
                          key={r}
                          style={{ ...S.radio, ...(statRange === r ? S.radioActive : {}) }}
                          onClick={() => onStatRangeChange(r)}
                        >
                          {r}
                        </button>
                      ))}
                    </div>
                  </div>
                  <div style={S.row}>
                    <span style={S.label}>分析范围</span>
                    <select
                      style={{ ...S.control, flex: '0 0 300px' }}
                      value={analyzeRange}
                      onChange={e => onAnalyzeRangeChange(e.target.value)}
                    >
                      <option value="">请选择</option>
                      {analyzeRangeOptions.map(opt => (
                        <option key={opt} value={opt}>{opt}</option>
                      ))}
                    </select>
                  </div>
                </>
              )}

              {slotEnabled('compareType') && (
                <>
                  <div style={S.row}>
                    <span style={S.label}>对比方式</span>
                    <div style={S.radioGroup}>
                      {IFORM_COMPARE_TYPES.map(t => (
                        <button
                          key={t}
                          style={{ ...S.radio, ...(compareType === t ? S.radioActive : {}) }}
                          onClick={() => void onCompareTypeChange(t)}
                        >
                          {t}
                        </button>
                      ))}
                    </div>
                  </div>
                  {compareType !== '不对比' && (
                    <div style={S.row}>
                      <span style={S.label}>对比范围</span>
                      {compareType === '对比范围' ? (
                        <div style={{ display: 'flex', gap: 8, flex: 1 }}>
                          <select
                            style={{ ...S.control, flex: '0 0 130px' }}
                            value={compareTimeType}
                            onChange={e => onCompareTimeTypeChange(e.target.value)}
                          >
                            {IFORM_STAT_RANGES.map(r => <option key={r} value={r}>{r}</option>)}
                          </select>
                          <MultiSelect
                            options={compareCandidates}
                            values={compareVersion}
                            onChange={setCompareVersion}
                            placeholder="可多选，最新在建版本往前滚动三年"
                          />
                        </div>
                      ) : (
                        <MultiSelect
                          options={compareCandidates}
                          values={compareVersion}
                          onChange={setCompareVersion}
                          disabled={compareLocked}
                          placeholder={compareLocked ? '默认值自动计算' : '可多选'}
                        />
                      )}
                    </div>
                  )}
                </>
              )}
            </>
          )}
        </div>
        <div style={S.footer}>
          <button style={S.btn} onClick={onClose}>关闭</button>
          <button
            style={{ ...S.btn, ...S.btnPrimary, ...(submitting ? S.btnDisabled : {}) }}
            disabled={submitting || loading}
            onClick={submit}
          >
            {submitting ? '发送中…' : '发送到对话执行'}
          </button>
        </div>
      </div>
    </div>
  );
}
