import { useMemo, useState } from 'react'
import { EMPTY, formatMoneyPrice, formatPrice } from '../lib/format'
import { evidenceSourceLabel, evidenceTrustLabel, formatEvidenceSnippet, providerReasonLabel } from '../lib/evidenceLabels'
import { countEvidenceBySource, resolveAdoptedCounts, resolveAdoptedTotal } from '../lib/evidenceCounts'
import { cleanReportSummary } from '../lib/research'

/**
 * 估值结果与证据链的只读渲染：AI 估值页与成果库共用同一套解析与展示，
 * 避免「同一份 ai_valuations 行在两个页面显示不一致」。
 */

export interface Scenario {
  name: string
  value: number
  low?: number
  mid?: number
  high?: number
  probability: number
  method?: string
  rationale?: string
}

function toFiniteNumber(value: unknown): number | undefined {
  if (value === null || value === undefined || value === '') {
    return undefined
  }
  const num = Number(value)
  return Number.isFinite(num) ? num : undefined
}

function toScenario(value: unknown): Scenario | null {
  if (typeof value !== 'object' || value === null) {
    return null
  }
  const record = value as Record<string, unknown>
  const name = typeof record.name === 'string' ? record.name : ''
  const mid = toFiniteNumber(record.mid)
  const low = toFiniteNumber(record.low)
  const high = toFiniteNumber(record.high)
  const fallbackValue = toFiniteNumber(record.value)
  const amount = mid ?? fallbackValue
  const probability = Number(record.probability)
  if (name === '' || amount === undefined) {
    return null
  }
  return {
    name,
    value: amount,
    low,
    mid,
    high,
    probability: Number.isFinite(probability) ? probability : 0,
    method: typeof record.method === 'string' && record.method.trim() !== '' ? record.method.trim() : undefined,
    rationale: typeof record.rationale === 'string' ? record.rationale : undefined,
  }
}

/** Java 侧存储的是 scenarios 数组本身，兼容历史 `{scenarios:[...]}` 形态。 */
export function parseScenarios(json: string | null | undefined): Scenario[] {
  if (json === null || json === undefined || json.trim() === '') {
    return []
  }
  try {
    const parsed = JSON.parse(json) as unknown
    const list = Array.isArray(parsed)
      ? parsed
      : typeof parsed === 'object' && parsed !== null && Array.isArray((parsed as { scenarios?: unknown }).scenarios)
        ? (parsed as { scenarios: unknown[] }).scenarios
        : []
    return list.map(toScenario).filter((item): item is Scenario => item !== null)
  } catch {
    return []
  }
}

export function ScenarioCards({
  scenariosJson,
  currency,
  currentPrice = null,
}: {
  scenariosJson: string | null | undefined
  currency: string | null | undefined
  currentPrice?: number | null
}) {
  const scenarios = parseScenarios(scenariosJson)
  const values = scenarios.flatMap((item) => {
    const pts = [item.value]
    if (item.low !== undefined) pts.push(item.low)
    if (item.high !== undefined) pts.push(item.high)
    return pts
  })
  const hasRange = values.length >= 2
  const validCurrent =
    typeof currentPrice === 'number' && Number.isFinite(currentPrice) && currentPrice > 0
      ? currentPrice
      : null
  const rangeAnchors = validCurrent !== null ? [...values, validCurrent] : values
  const rawMin = rangeAnchors.length > 0 ? Math.min(...rangeAnchors) : 0
  const rawMax = rangeAnchors.length > 0 ? Math.max(...rangeAnchors) : 1
  const span = Math.max(rawMax - rawMin, rawMax * 0.05, 0.01)
  const min = rawMin - span * 0.06
  const max = rawMax + span * 0.06
  const pct = (value: number) => Math.max(2, Math.min(98, ((value - min) / (max - min)) * 100))

  const bear = scenarios.find((item) => item.name.toLowerCase() === 'bear')
  const base = scenarios.find((item) => item.name.toLowerCase() === 'base')
  const bull = scenarios.find((item) => item.name.toLowerCase() === 'bull')
  const spanStart = bear !== undefined ? (bear.low ?? bear.value) : null
  const spanEnd = bull !== undefined ? (bull.high ?? bull.value) : null
  const [expanded, setExpanded] = useState<Record<string, boolean>>({})

  const scenarioLabel = (name: string) => {
    const key = name.toLowerCase()
    if (key === 'bear') return '悲观'
    if (key === 'base') return '中性'
    if (key === 'bull') return '乐观'
    return name
  }

  return (
    <div className="space-y-3">
      {hasRange && (
        <div className="rounded-xl border border-line bg-surface px-3.5 py-2.5 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2 text-fg-muted">
            <div className="flex flex-wrap items-center gap-2">
              <span>三情景估值区间（{currency ?? ''}）</span>
              {spanStart !== null && spanEnd !== null && (
                <span className="num text-[11px] text-fg-muted">
                  区间 {formatPrice(spanStart, currency)} ~ {formatPrice(spanEnd, currency)}
                </span>
              )}
            </div>
            {validCurrent !== null && (
              <span className="num font-semibold text-fg">
                现价 {formatMoneyPrice(validCurrent, currency)}
              </span>
            )}
          </div>
          <div className="relative mt-5 mb-5 h-2 rounded-full bg-line">
            {spanStart !== null && spanEnd !== null && (
              <div
                className="absolute inset-y-0 rounded-full bg-ai/35"
                style={{
                  left: `${Math.min(pct(spanStart), pct(spanEnd))}%`,
                  width: `${Math.max(4, Math.abs(pct(spanEnd) - pct(spanStart)))}%`,
                }}
              />
            )}
            {scenarios.map((scenario) => (
              <span
                key={`pin-${scenario.name}`}
                className="absolute top-1/2 h-2.5 w-2.5 -translate-x-1/2 -translate-y-1/2 rounded-full border border-panel bg-ai"
                style={{ left: `${pct(scenario.value)}%` }}
                title={`${scenarioLabel(scenario.name)}: ${scenario.value}`}
              />
            ))}
            {validCurrent !== null && (
              <div
                className="absolute -bottom-1.5 -top-1.5 w-0.5 rounded-full bg-primary"
                style={{ left: `${pct(validCurrent)}%` }}
                title={`当前现价 ${validCurrent}`}
              >
                <span className="num absolute -top-4 left-1/2 -translate-x-1/2 whitespace-nowrap rounded bg-primary px-1.5 py-0.5 text-[9px] font-semibold leading-none text-primary-fg">
                  现价
                </span>
              </div>
            )}
            {bear !== undefined && (
              <span
                className="num absolute top-3.5 -translate-x-1/2 whitespace-nowrap text-[10px] text-fg-muted"
                style={{ left: `${Math.max(8, Math.min(92, pct(bear.value)))}%` }}
              >
                悲观 {formatPrice(bear.value, currency)}
              </span>
            )}
            {base !== undefined && (
              <span
                className="num absolute top-3.5 -translate-x-1/2 whitespace-nowrap text-[10px] font-semibold text-ai"
                style={{ left: `${Math.max(18, Math.min(82, pct(base.value)))}%` }}
              >
                中性 {formatPrice(base.value, currency)}
              </span>
            )}
            {bull !== undefined && (
              <span
                className="num absolute top-3.5 -translate-x-1/2 whitespace-nowrap text-[10px] text-fg-muted"
                style={{ left: `${Math.max(8, Math.min(92, pct(bull.value)))}%` }}
              >
                乐观 {formatPrice(bull.value, currency)}
              </span>
            )}
          </div>
          <div className="num flex items-center justify-between border-t border-line/60 pt-1.5 text-[10px] text-fg-muted">
            <span>最低 {formatPrice(rawMin, currency)}</span>
            <span>最高 {formatPrice(rawMax, currency)}</span>
          </div>
        </div>
      )}

      <div className="grid gap-2 sm:grid-cols-3">
        {scenarios.map((scenario) => {
          const isBase = scenario.name.toLowerCase() === 'base'
          const isOpen = expanded[scenario.name] === true
          const rationale = cleanReportSummary(scenario.rationale)
          const canExpand = (scenario.method?.length ?? 0) > 10 || rationale.length > 24
          return (
            <div
              key={scenario.name}
              className={`rounded-xl border p-3 ${
                isBase
                  ? 'border-ai-border bg-ai-bg'
                  : 'border-line bg-surface'
              }`}
            >
              <div className={`text-xs font-medium ${isBase ? 'text-ai' : 'text-fg-muted'}`}>
                {scenarioLabel(scenario.name)} · {scenario.probability}%
              </div>
              <div className="num mt-1 text-lg font-bold text-fg">
                {formatMoneyPrice(scenario.value, currency)}
              </div>
              {scenario.low !== undefined && scenario.high !== undefined && scenario.low !== scenario.high && (
                <div className="num mt-0.5 text-[11px] text-fg-muted">
                  区间 {formatPrice(scenario.low, currency)} ~ {formatPrice(scenario.high, currency)}
                </div>
              )}
              {scenario.method !== undefined && (
                <div className={`mt-1 text-[10px] text-fg-muted/90 ${isOpen ? '' : 'truncate'}`}>
                  方法：{scenario.method}
                </div>
              )}
              <div className={`mt-1 text-xs leading-relaxed text-fg-muted ${isOpen ? '' : 'line-clamp-2'}`}>
                {rationale}
              </div>
              {canExpand && (
                <button
                  type="button"
                  className="mt-1 text-[10px] font-medium text-ai hover:underline"
                  onClick={() => setExpanded((prev) => ({ ...prev, [scenario.name]: !isOpen }))}
                >
                  {isOpen ? '收起' : '展开全文'}
                </button>
              )}
            </div>
          )
        })}
        {scenarios.length === 0 && (
          <div className="rounded-xl border border-dashed border-line p-3 text-xs text-fg-muted sm:col-span-3">
            该估值未返回结构化三情景（可能为降级文本）。
          </div>
        )}
      </div>
    </div>
  )
}

export interface EvidenceCitation {
  chunk_uid: string
  note: string
  source_type: string | null
  trust_level: string | null
  title: string
  url: string | null
  as_of: string | null
  snippet?: string | null
  cited: boolean
}

export interface EvidenceProviderDetail {
  items?: number
  hits?: number
  periods?: number
  queriesPlanned?: number
  elapsedMs?: number
  error?: string
  skipped?: string
  degraded?: boolean
}

export interface ToolTraceStep {
  round?: number
  tool?: string
  query?: string
  status?: string
  items?: number
  elapsedMs?: number
  error?: string
}

/** O-01：有界 tool loop 的审计轨迹（轮数/调用数/token 预算/停止原因/每一步）。 */
export interface ToolTrace {
  mode?: string
  rounds?: number
  roundsLimit?: number
  toolCalls?: number
  toolCallsLimit?: number
  tokensUsed?: number
  tokenBudget?: number
  stoppedBy?: string
  steps?: ToolTraceStep[]
}

export interface EvidenceReport {
  total?: number
  candidates?: number
  counts?: Record<string, number>
  returnedCounts?: Record<string, number>
  errors?: string[]
  skipped?: string[]
  degraded?: boolean
  elapsedMs?: number
  /** O-02：逐 provider 归因（谁命中、谁失败、谁跳过、各花多久）。 */
  providers?: Record<string, EvidenceProviderDetail>
  /** O-01：Agent 取证的调用轨迹，随报告一起落库可回放。 */
  toolTrace?: ToolTrace
}

export interface EvidencePayload {
  items: EvidenceCitation[]
  report: EvidenceReport | null
}

export const EVIDENCE_SOURCE_LABELS: Record<string, string> = {
  RAG: '内部资料',
  FUNDAMENTALS: '财报',
  FINANCIAL_DETAILS: '三表明细',
  SEGMENT_BREAKDOWN: '主营构成',
  QUOTE: '实时行情',
  VALUATION_HISTORY: '历史估值分位',
  DIVIDEND: '分红历史',
  FX: '汇率快照',
  ANNOUNCEMENT: '公告',
  EXTERNAL_WEB: '联网资料',
  TASK: '预置证据',
}

const PROVIDER_LABELS: Record<string, string> = {
  rag: '内部资料',
  fundamentals: '财报快照',
  quote: '实时行情',
  valuation_history: '历史估值分位',
  dividend: '分红历史',
  fx: '汇率快照',
  announcement: '公司公告',
  tavily: '联网搜索',
  financial_snapshot: '财报快照',
  financial_details: '三表明细',
  segment_breakdown: '主营构成',
  quote_snapshot: '实时行情',
  announcements: '公司公告',
  dividend_history: '分红历史',
  fx_rate: '汇率快照',
  rag_search: '内部资料检索',
  web_search: '联网搜索',
  fetch_url: '网页抓取',
}

const TOOL_STOP_LABELS: Record<string, string> = {
  no_tool_call: '模型判定证据足够',
  max_rounds: '达到轮数上限',
  tool_call_limit: '达到调用次数上限',
  token_budget: '达到 token 预算',
  deadline: '达到任务 deadline',
  llm_error: '工具循环 LLM 失败',
}

const TOOL_STEP_STATUS: Record<string, { label: string; tone: string }> = {
  OK: { label: '成功', tone: 'text-emerald-300' },
  ERROR: { label: '失败', tone: 'text-red-300' },
  TIMEOUT: { label: '超时', tone: 'text-red-300' },
  BLOCKED: { label: '被拒绝', tone: 'text-amber-300' },
  SKIPPED: { label: '跳过', tone: 'text-amber-300' },
  DEGRADED: { label: '降级', tone: 'text-amber-300' },
}

const TRUST_LABELS: Record<string, string> = {
  FILED: '已披露',
  USER_DOC: '内部文档',
  EXTERNAL: '待核实',
}

function trustTone(trust: string | null): string {
  switch (trust) {
    case 'FILED':
      return 'bg-emerald-500/15 text-emerald-300'
    case 'USER_DOC':
      return 'bg-sky-500/15 text-sky-300'
    case 'EXTERNAL':
      return 'bg-amber-500/15 text-amber-300'
    default:
      return 'bg-slate-500/15 text-slate-400'
  }
}

function normalizeCitation(entry: Record<string, unknown>): EvidenceCitation {
  return {
    chunk_uid: String(entry.chunk_uid ?? entry.chunkUid ?? ''),
    note: String(entry.note ?? ''),
    source_type: entry.source_type === undefined || entry.source_type === null ? null : String(entry.source_type),
    trust_level: entry.trust_level === undefined || entry.trust_level === null ? null : String(entry.trust_level),
    title: String(entry.title ?? ''),
    url: entry.url === undefined || entry.url === null || entry.url === '' ? null : String(entry.url),
    as_of: entry.as_of === undefined || entry.as_of === null || entry.as_of === '' ? null : String(entry.as_of),
    snippet: entry.snippet === undefined || entry.snippet === null || entry.snippet === '' ? null : String(entry.snippet),
    cited: entry.cited === true,
  }
}

/** 兼容三种历史形态：对象 {items, report}、裸数组、null。 */
export function parseEvidence(json: string | null | undefined): EvidencePayload {
  if (json === null || json === undefined || json.trim() === '') {
    return { items: [], report: null }
  }
  try {
    const parsed = JSON.parse(json) as unknown
    if (Array.isArray(parsed)) {
      const items = parsed
        .filter((entry): entry is Record<string, unknown> => typeof entry === 'object' && entry !== null)
        .map(normalizeCitation)
      return { items, report: null }
    }
    if (typeof parsed === 'object' && parsed !== null) {
      const record = parsed as { items?: unknown; report?: EvidenceReport }
      const items = Array.isArray(record.items)
        ? record.items
            .filter((entry): entry is Record<string, unknown> => typeof entry === 'object' && entry !== null)
            .map(normalizeCitation)
        : []
      return { items, report: record.report ?? null }
    }
  } catch {
    // 证据 JSON 损坏时按「无证据」处理，不影响数值展示
  }
  return { items: [], report: null }
}

/** 解析任务级证据归因（拒答时没有估值行，report 存在 ai_task_items.evidence_report_json）。 */
export function parseEvidenceReport(json: string | null | undefined): EvidenceReport | null {
  if (json === null || json === undefined || json.trim() === '') {
    return null
  }
  try {
    const parsed = JSON.parse(json) as unknown
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return null
    }
    return parsed as EvidenceReport
  } catch {
    return null
  }
}

function providerState(detail: EvidenceProviderDetail): { label: string; tone: string } {
  if (detail.error !== undefined && detail.error !== '') {
    return { label: `未取到：${providerReasonLabel(detail.error)}`, tone: 'text-red-300' }
  }
  if (detail.skipped !== undefined && detail.skipped !== '') {
    return { label: `已跳过：${providerReasonLabel(detail.skipped)}`, tone: 'text-amber-300' }
  }
  if (detail.degraded === true) {
    return { label: '降级', tone: 'text-amber-300' }
  }
  return { label: '正常', tone: 'text-emerald-300' }
}

/**
 * 证据归因面板：候选/引用条数与逐来源状态，技术指标收起展示。
 */
const PROVIDER_SOURCE_TYPES: Record<string, string> = {
  rag: 'RAG',
  rag_search: 'RAG',
  fundamentals: 'FUNDAMENTALS',
  financial_snapshot: 'FUNDAMENTALS',
  financial_details: 'FINANCIAL_DETAILS',
  segment_breakdown: 'SEGMENT_BREAKDOWN',
  announcement: 'ANNOUNCEMENT',
  web_search: 'EXTERNAL_WEB',
  tavily: 'EXTERNAL_WEB',
  quote: 'QUOTE',
  dividend: 'DIVIDEND',
  valuation_history: 'VALUATION_HISTORY',
  fx: 'FX',
}

export function EvidenceReportPanel({
  report,
  refusal = false,
  items,
}: {
  report: EvidenceReport | null
  refusal?: boolean
  items?: EvidenceCitation[]
}) {
  if (report === null) {
    return null
  }
  const providers = Object.entries(report.providers ?? {})
  const errors = report.errors ?? []
  const skipped = report.skipped ?? []
  const adoptedCounts = resolveAdoptedCounts(report, items)
  const total = resolveAdoptedTotal(report, adoptedCounts, items)
  const candidates = report.candidates ?? total
  const countSummary = Object.entries(adoptedCounts)
    .filter(([, value]) => value > 0)
    .map(([key, value]) => `${EVIDENCE_SOURCE_LABELS[key] ?? evidenceSourceLabel(key)} ${value}`)
    .join(' / ')
  const candidateSummary = Object.entries(report.counts ?? {})
    .filter(([, value]) => value > 0)
    .map(([key, value]) => `${EVIDENCE_SOURCE_LABELS[key] ?? evidenceSourceLabel(key)} ${value}`)
    .join(' / ')
  const trace = report.toolTrace

  return (
    <div className={`rounded-xl border p-3 ${refusal ? 'border-red-500/30 bg-red-500/5' : 'border-line bg-ink/40'}`}>
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <span className={`text-[11px] font-semibold ${refusal ? 'text-red-200' : 'text-slate-200'}`}>
          {refusal ? '证据不足 · 来源说明' : '来源汇总'}
        </span>
        <span className="text-[10px] text-slate-500">
          采用 {total} 条{countSummary !== '' ? `（${countSummary}）` : ''}
          {report.degraded === true ? ' · 部分来源降级' : ''}
        </span>
      </div>
      {providers.length > 0 && (
        <div className="mt-2 space-y-1">
          {providers.map(([name, detail]) => {
            const state = providerState(detail)
            const hits = detail.items ?? detail.hits ?? 0
            const sourceType = PROVIDER_SOURCE_TYPES[name]
            const adopted = sourceType !== undefined ? (adoptedCounts[sourceType] ?? 0) : null
            return (
              <div
                key={name}
                className="flex items-center justify-between gap-2 rounded-lg border border-line/60 bg-ink/30 px-2 py-1"
              >
                <span className="shrink-0 text-[11px] text-slate-300">{PROVIDER_LABELS[name] ?? name}</span>
                <span className="flex flex-wrap items-center justify-end gap-x-2 gap-y-0.5 text-[10px]">
                  <span className={`num ${hits > 0 ? 'text-slate-200' : 'text-slate-500'}`}>候选 {hits} 条</span>
                  {adopted !== null && (
                    <span className="num text-slate-300">采用 {adopted} 条</span>
                  )}
                  <span className={`${state.tone} break-all`}>{state.label}</span>
                </span>
              </div>
            )
          })}
        </div>
      )}
      <details className="mt-2 text-[10px] text-slate-500">
        <summary className="cursor-pointer select-none hover:text-slate-300">技术详情与检索诊断</summary>
        <div className="mt-1.5 space-y-1.5 rounded-lg bg-ink/40 p-2">
          <div>
            候选 {candidates} 条{candidateSummary !== '' ? `（${candidateSummary}）` : ''} · 采用 {total} 条
            {typeof report.elapsedMs === 'number' ? ` · 总耗时 ${(report.elapsedMs / 1000).toFixed(1)}s` : ''}
          </div>
          {trace !== undefined && (
            <div className="space-y-1 border-t border-line/50 pt-1.5">
              <div className="text-sky-200">
                工具调用（{trace.rounds ?? 0}/{trace.roundsLimit ?? 0} 轮 · {trace.toolCalls ?? 0}/{trace.toolCallsLimit ?? 0} 次）· 停止原因：
                {TOOL_STOP_LABELS[trace.stoppedBy ?? ''] ?? trace.stoppedBy ?? '—'}
              </div>
              {(trace.steps ?? []).length > 0 && (
                <ol className="space-y-0.5">
                  {(trace.steps ?? []).map((step, index) => {
                    const state = TOOL_STEP_STATUS[step.status ?? ''] ?? {
                      label: step.status ?? '—',
                      tone: 'text-slate-400',
                    }
                    return (
                      <li key={`${step.round ?? 0}-${step.tool ?? ''}-${index}`} className="flex flex-wrap items-center gap-x-2">
                        <span className="num">R{step.round ?? '?'}</span>
                        <span>{PROVIDER_LABELS[step.tool ?? ''] ?? step.tool ?? '—'}</span>
                        {step.query !== undefined && step.query !== '' && (
                          <span className="max-w-[46%] truncate">“{step.query}”</span>
                        )}
                        <span className="num">{step.items ?? 0} 条 · {step.elapsedMs ?? 0} ms</span>
                        <span className={state.tone}>
                          {state.label}
                          {step.error !== undefined && step.error !== '' ? `：${step.error}` : ''}
                        </span>
                      </li>
                    )
                  })}
                </ol>
              )}
            </div>
          )}
          {errors.map((entry) => (
            <div key={`err-${entry}`} className="break-all text-red-300/90">
              失败：{providerReasonLabel(entry)}
            </div>
          ))}
          {skipped.map((entry) => (
            <div key={`skip-${entry}`} className="break-all text-amber-300/90">
              跳过：{providerReasonLabel(entry)}
            </div>
          ))}
        </div>
      </details>
    </div>
  )
}

export function EvidencePanel({ citationsJson }: { citationsJson: string | null | undefined }) {
  const evidence = useMemo(() => parseEvidence(citationsJson), [citationsJson])
  const counts = countEvidenceBySource(evidence.items)
  const summary = Object.entries(counts)
    .map(([key, value]) => `${EVIDENCE_SOURCE_LABELS[key] ?? evidenceSourceLabel(key)} ${value}`)
    .join(' / ')

  if (evidence.items.length === 0 && evidence.report === null) {
    return <div className="text-[11px] text-slate-500">该记录未返回证据链。</div>
  }

  return (
    <details className="rounded-xl border border-line bg-ink/40">
      <summary className="cursor-pointer select-none px-3 py-2 text-[11px] text-slate-300">
        证据链（{evidence.items.length} 条）
        {summary !== '' && <span className="ml-2 text-slate-500">{summary}</span>}
      </summary>
      <div className="space-y-2 border-t border-line/60 px-3 py-2">
        <div className="text-[10px] leading-relaxed text-slate-500">
          可信度排序：官方披露（财报/公告）＞ 内部资料 ＞ 待核实（联网信息）。
        </div>
        {evidence.items.map((item, index) => {
          const displayTitle = item.title && item.title !== 'RAG 片段'
            ? item.title
            : evidenceSourceLabel(item.source_type)
          const formattedSnippet = formatEvidenceSnippet(item.snippet)
          const formattedNote = cleanReportSummary(item.note)
          return (
            <div key={`${item.chunk_uid}-${index}`} className="rounded-lg border border-line/60 bg-ink/30 px-2.5 py-2">
              <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                <span className="pill bg-slate-500/15 text-slate-300">
                  {EVIDENCE_SOURCE_LABELS[item.source_type ?? ''] ?? evidenceSourceLabel(item.source_type)}
                </span>
                {item.trust_level !== null && (
                  <span className={`pill ${trustTone(item.trust_level)}`}>
                    {TRUST_LABELS[item.trust_level] ?? evidenceTrustLabel(item.trust_level)}
                  </span>
                )}
                {item.cited && <span className="pill bg-brand/15 text-sky-300">已引用</span>}
                <span className="ml-auto text-[10px] text-slate-500">{item.as_of ?? EMPTY}</span>
              </div>
              <div className="mt-1 text-[11px] font-medium text-slate-200">{displayTitle}</div>
              {formattedSnippet !== '' && (
                <p className="mt-1 line-clamp-3 text-[11px] leading-relaxed text-slate-400">{formattedSnippet}</p>
              )}
              {formattedNote !== '' && <div className="mt-1 text-[11px] text-slate-400">说明：{formattedNote}</div>}
              {item.url !== null && (
                <a
                  className="mt-1 block break-all text-[11px] text-brand hover:underline"
                  href={item.url}
                  target="_blank"
                  rel="noreferrer"
                >
                  打开来源链接 →
                </a>
              )}
              {item.chunk_uid !== '' && (
                <details className="mt-1 text-[10px] text-slate-500">
                  <summary className="cursor-pointer select-none hover:text-slate-300">技术详情</summary>
                  <div className="mt-0.5 break-all font-mono">{item.chunk_uid}</div>
                </details>
              )}
            </div>
          )
        })}
        {evidence.report !== null && <EvidenceReportPanel report={evidence.report} items={evidence.items} />}
      </div>
    </details>
  )
}
