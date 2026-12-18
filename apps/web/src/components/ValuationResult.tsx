import { useMemo } from 'react'
import { EMPTY } from '../lib/format'

/**
 * 估值结果与证据链的只读渲染：AI 估值页与成果库共用同一套解析与展示，
 * 避免「同一份 ai_valuations 行在两个页面显示不一致」。
 */

export interface Scenario {
  name: string
  value: number
  probability: number
  rationale?: string
}

function toScenario(value: unknown): Scenario | null {
  if (typeof value !== 'object' || value === null) {
    return null
  }
  const record = value as Record<string, unknown>
  const name = typeof record.name === 'string' ? record.name : ''
  const amount = Number(record.value)
  const probability = Number(record.probability)
  if (name === '' || !Number.isFinite(amount)) {
    return null
  }
  return {
    name,
    value: amount,
    probability: Number.isFinite(probability) ? probability : 0,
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
  const values = scenarios.map((item) => item.value)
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
  const bull = scenarios.find((item) => item.name.toLowerCase() === 'bull')

  return (
    <div className="space-y-3">
      {hasRange && (
        <div className="rounded-xl border border-line bg-surface px-3.5 py-2.5 text-xs">
          <div className="flex items-center justify-between text-fg-muted">
            <span>三情景估值区间</span>
            {validCurrent !== null && (
              <span className="num font-semibold text-fg">
                现价 {currency ?? ''} {validCurrent}
              </span>
            )}
          </div>
          <div className="relative mt-2 h-2 rounded-full bg-line">
            {bear !== undefined && bull !== undefined && (
              <div
                className="absolute inset-y-0 rounded-full bg-ai/35"
                style={{
                  left: `${Math.min(pct(bear.value), pct(bull.value))}%`,
                  width: `${Math.max(4, Math.abs(pct(bull.value) - pct(bear.value)))}%`,
                }}
              />
            )}
            {scenarios.map((scenario) => (
              <span
                key={`pin-${scenario.name}`}
                className="absolute top-1/2 h-2.5 w-2.5 -translate-x-1/2 -translate-y-1/2 rounded-full border border-panel bg-ai"
                style={{ left: `${pct(scenario.value)}%` }}
                title={`${scenario.name}: ${scenario.value}`}
              />
            ))}
            {validCurrent !== null && (
              <span
                className="absolute -bottom-1 -top-1 w-0.5 rounded-full bg-primary"
                style={{ left: `${pct(validCurrent)}%` }}
                title={`当前现价 ${validCurrent}`}
              />
            )}
          </div>
        </div>
      )}

      <div className="grid gap-2 sm:grid-cols-3">
        {scenarios.map((scenario) => {
          const isBase = scenario.name.toLowerCase() === 'base'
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
                {scenario.name} · {scenario.probability}%
              </div>
              <div className="num mt-1 text-lg font-bold text-fg">
                {currency ?? EMPTY} {scenario.value}
              </div>
              <div className="mt-1 line-clamp-2 text-xs text-fg-muted">{scenario.rationale ?? ''}</div>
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
  RAG: 'RAG 文档',
  FUNDAMENTALS: '财报',
  ANNOUNCEMENT: '公告',
  EXTERNAL_WEB: '网页',
  TASK: '预置证据',
}

const PROVIDER_LABELS: Record<string, string> = {
  rag: 'RAG 文档',
  fundamentals: '财报快照',
  announcement: '公司公告',
  tavily: '联网搜索',
  // O-01 tool loop 的统计键与工具名
  financial_snapshot: '财报快照',
  rag_search: 'RAG 检索',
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

function countBySource(items: EvidenceCitation[]): Record<string, number> {
  const counts: Record<string, number> = {}
  for (const item of items) {
    const key = item.source_type ?? 'UNKNOWN'
    counts[key] = (counts[key] ?? 0) + 1
  }
  return counts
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
    return { label: `失败 ${detail.error}`, tone: 'text-red-300' }
  }
  if (detail.skipped !== undefined && detail.skipped !== '') {
    return { label: `跳过 ${detail.skipped}`, tone: 'text-amber-300' }
  }
  if (detail.degraded === true) {
    return { label: '降级', tone: 'text-amber-300' }
  }
  return { label: '正常', tone: 'text-emerald-300' }
}

/**
 * 证据归因面板：候选/入 prompt 条数、总耗时、逐 provider 命中与失败/跳过原因。
 * 成功估值与拒答（EVIDENCE_INSUFFICIENT）共用，保证「为什么有/没有证据」口径一致。
 */
export function EvidenceReportPanel({
  report,
  refusal = false,
}: {
  report: EvidenceReport | null
  refusal?: boolean
}) {
  if (report === null) {
    return null
  }
  const providers = Object.entries(report.providers ?? {})
  const errors = report.errors ?? []
  const skipped = report.skipped ?? []
  const total = report.total ?? 0
  const candidates = report.candidates ?? total
  const countSummary = Object.entries(report.counts ?? {})
    .filter(([, value]) => value > 0)
    .map(([key, value]) => `${EVIDENCE_SOURCE_LABELS[key] ?? key} ${value}`)
    .join(' / ')
  const trace = report.toolTrace

  return (
    <div className={`rounded-xl border p-3 ${refusal ? 'border-red-500/30 bg-red-500/5' : 'border-line bg-ink/40'}`}>
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <span className={`text-[11px] font-semibold ${refusal ? 'text-red-200' : 'text-slate-200'}`}>
          {refusal ? '证据不足 · 检索归因' : '证据归因'}
        </span>
        <span className="text-[10px] text-slate-500">
          候选 {candidates} 条{countSummary !== '' ? `（${countSummary}）` : ''} · 入 prompt {total} 条
          {typeof report.elapsedMs === 'number' ? ` · 总耗时 ${report.elapsedMs} ms` : ''}
          {report.degraded === true ? ' · 部分来源降级' : ''}
        </span>
      </div>
      {providers.length > 0 && (
        <div className="mt-2 space-y-1">
          {providers.map(([name, detail]) => {
            const state = providerState(detail)
            const hits = detail.items ?? detail.hits ?? 0
            return (
              <div
                key={name}
                className="flex items-center justify-between gap-2 rounded-lg border border-line/60 bg-ink/30 px-2 py-1"
              >
                <span className="shrink-0 text-[11px] text-slate-300">{PROVIDER_LABELS[name] ?? name}</span>
                <span className="flex flex-wrap items-center justify-end gap-x-2 gap-y-0.5 text-[10px]">
                  <span className={`num ${hits > 0 ? 'text-slate-200' : 'text-slate-500'}`}>{hits} 条</span>
                  {typeof detail.elapsedMs === 'number' && (
                    <span className="num text-slate-500">{detail.elapsedMs} ms</span>
                  )}
                  <span className={`${state.tone} break-all`}>{state.label}</span>
                </span>
              </div>
            )
          })}
        </div>
      )}
      {trace !== undefined && (
        <div className="mt-2 rounded-lg border border-brand/25 bg-brand/5 p-2">
          <div className="flex flex-wrap items-baseline justify-between gap-2 text-[10px]">
            <span className="font-semibold text-sky-200">
              Agent 工具调用（{trace.rounds ?? 0}/{trace.roundsLimit ?? 0} 轮 ·{' '}
              {trace.toolCalls ?? 0}/{trace.toolCallsLimit ?? 0} 次）
            </span>
            <span className="text-slate-400">
              tokens {trace.tokensUsed ?? 0}/{trace.tokenBudget ?? 0} · 停止：
              {TOOL_STOP_LABELS[trace.stoppedBy ?? ''] ?? trace.stoppedBy ?? '—'}
            </span>
          </div>
          {(trace.steps ?? []).length === 0 ? (
            <div className="mt-1 text-[10px] text-slate-500">本次没有成功发起工具调用。</div>
          ) : (
            <ol className="mt-1 space-y-0.5">
              {(trace.steps ?? []).map((step, index) => {
                const state = TOOL_STEP_STATUS[step.status ?? ''] ?? {
                  label: step.status ?? '—',
                  tone: 'text-slate-400',
                }
                return (
                  <li
                    key={`${step.round ?? 0}-${step.tool ?? ''}-${index}`}
                    className="flex flex-wrap items-center gap-x-2 text-[10px]"
                  >
                    <span className="num text-slate-500">R{step.round ?? '?'}</span>
                    <span className="text-slate-300">{PROVIDER_LABELS[step.tool ?? ''] ?? step.tool ?? '—'}</span>
                    {step.query !== undefined && step.query !== '' && (
                      <span className="max-w-[46%] truncate text-slate-500">“{step.query}”</span>
                    )}
                    <span className="num text-slate-400">
                      {step.items ?? 0} 条 · {step.elapsedMs ?? 0} ms
                    </span>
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
      {(errors.length > 0 || skipped.length > 0) && (
        <div className="mt-2 space-y-0.5 text-[10px]">
          {errors.map((entry) => (
            <div key={`err-${entry}`} className="break-all text-red-300/90">
              失败：{entry}
            </div>
          ))}
          {skipped.map((entry) => (
            <div key={`skip-${entry}`} className="break-all text-amber-300/90">
              跳过：{entry}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}

export function EvidencePanel({ citationsJson }: { citationsJson: string | null | undefined }) {
  const evidence = useMemo(() => parseEvidence(citationsJson), [citationsJson])
  const counts = evidence.report?.returnedCounts ?? countBySource(evidence.items)
  const summary = Object.entries(counts)
    .map(([key, value]) => `${EVIDENCE_SOURCE_LABELS[key] ?? key} ${value}`)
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
          可信度排序：已披露（财报/公告）＞ 内部文档 ＞ 待核实（网页）。来源、日期、链接与 chunk_uid
          均取自检索元数据，模型只选择引用哪一条。
        </div>
        {evidence.items.map((item, index) => (
          <div key={`${item.chunk_uid}-${index}`} className="rounded-lg border border-line/60 bg-ink/30 px-2 py-1.5">
            <div className="flex flex-wrap items-center gap-2 text-[11px]">
              <span className="pill bg-slate-500/15 text-slate-300">
                {EVIDENCE_SOURCE_LABELS[item.source_type ?? ''] ?? item.source_type ?? '证据'}
              </span>
              {item.trust_level !== null && (
                <span className={`pill ${trustTone(item.trust_level)}`}>
                  {TRUST_LABELS[item.trust_level] ?? item.trust_level}
                </span>
              )}
              {item.cited && <span className="pill bg-brand/15 text-sky-300">模型已引用</span>}
              <span className="text-slate-500">{item.as_of ?? EMPTY}</span>
              <span className="ml-auto max-w-[50%] truncate font-mono text-[10px] text-slate-500">{item.chunk_uid}</span>
            </div>
            {item.title !== '' && <div className="mt-1 text-[11px] text-slate-200">{item.title}</div>}
            {item.note !== '' && <div className="mt-1 text-[11px] text-slate-400">引用说明：{item.note}</div>}
            {item.url !== null && (
              <a
                className="mt-1 block break-all text-[11px] text-brand hover:underline"
                href={item.url}
                target="_blank"
                rel="noreferrer"
              >
                {item.url}
              </a>
            )}
          </div>
        ))}
        {evidence.report !== null && <EvidenceReportPanel report={evidence.report} />}
      </div>
    </details>
  )
}
