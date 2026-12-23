import type { AgentRoleTrace, AgentTrace } from '../../api/types'
import { formatEvidenceSnippet } from '../../lib/evidenceLabels'
import { cleanReportSummary } from '../../lib/research'

/**
 * 协作记录正文来自 Worker 的原始输出，可能带 `[fund:…]`、`[quote:…]` 等内部引用标记；
 * 展示前复用摘要清洗逻辑，主视图不出现裸哈希或英文枚举（P1-06）。
 */
function friendlyTraceText(raw: string): string {
  return formatEvidenceSnippet(cleanReportSummary(raw))
}

function parseTrace(raw: string | null | undefined): AgentTrace | null {
  if (raw == null || typeof raw !== 'string' || raw.trim() === '') {
    return null
  }
  try {
    const parsed = JSON.parse(raw) as AgentTrace
    if (
      parsed === null ||
      typeof parsed !== 'object' ||
      parsed.mode !== 'MULTI_AGENT' ||
      !Array.isArray(parsed.roles) ||
      parsed.ledger == null ||
      parsed.arbitration == null
    ) {
      return null
    }
    return parsed
  } catch {
    return null
  }
}

const ROLE_STATUS_LABELS: Record<string, string> = {
  OK: '完成',
  DEGRADED: '降级',
  CANCELLED: '已取消',
  ERROR: '失败',
  FAILED: '失败',
}

const TOOL_LABELS: Record<string, string> = {
  financial_snapshot: '财报快照',
  financial_details: '三表明细',
  segment_breakdown: '主营构成',
  quote_snapshot: '实时行情',
  valuation_history: '历史估值',
  announcements: '公司公告',
  dividend_history: '分红记录',
  fx_rate: '参考汇率',
  rag_search: '内部资料检索',
  web_search: '联网搜索',
  fetch_url: '网页抓取',
}

function statusClass(status: string): string {
  if (status === 'OK') return 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
  if (status === 'DEGRADED') return 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
  if (status === 'CANCELLED') return 'bg-slate-500/15 text-slate-600 dark:text-slate-400'
  return 'bg-red-500/15 text-red-700 dark:text-red-300'
}

function RoleCard({ role }: { role: AgentRoleTrace }) {
  const steps = Array.isArray(role.steps) ? role.steps : []
  const gaps = Array.isArray(role.gaps) ? role.gaps : []
  const citations = Array.isArray(role.citations) ? role.citations : []
  const summary = typeof role.summary === 'string' ? role.summary : ''
  return (
    <div className="rounded-lg border border-line bg-panel px-3 py-2.5">
      <div className="flex items-center justify-between gap-2">
        <div className="text-xs font-semibold text-fg">{role.title}</div>
        <span className={`pill ${statusClass(role.status)}`}>{ROLE_STATUS_LABELS[role.status] ?? role.status}</span>
      </div>
      <div className="num mt-1 flex flex-wrap gap-x-3 gap-y-0.5 text-[11px] text-fg-muted">
        <span>{role.rounds ?? 0} 轮</span>
        <span>{role.toolCalls ?? 0} 次检索</span>
        <span>{citations.length} 条引用</span>
        {role.fallback === true ? (
          <span className="font-medium text-amber-700 dark:text-amber-300">规则回退</span>
        ) : null}
      </div>
      {summary !== '' && (
        <p className="mt-1.5 line-clamp-3 text-xs leading-relaxed text-fg-muted">
          {friendlyTraceText(summary)}
        </p>
      )}
      {steps.length > 0 && (
        <div className="mt-1.5 flex flex-wrap gap-1">
          {steps.map((step, index) => (
            <span
              key={`${step.tool}-${index}`}
              className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${
                step.status === 'OK'
                  ? 'bg-surface text-fg-muted border border-line/70'
                  : step.status === 'SKIPPED'
                    ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                    : 'bg-red-500/15 text-red-700 dark:text-red-300'
              }`}
              title={step.error ?? step.query ?? ''}
            >
              {TOOL_LABELS[step.tool] ?? step.tool} · {ROLE_STATUS_LABELS[step.status] ?? step.status} · {step.items} 条
            </span>
          ))}
        </div>
      )}
      {gaps.length > 0 && (
        <div
          className={`mt-1.5 text-[11px] ${
            role.role === 'moderator'
              ? 'text-amber-700 dark:text-amber-300'
              : 'text-fg-muted'
          }`}
          title={
            role.role === 'moderator'
              ? undefined
              : '仅反映该角色独立取证时的视角边界，部分指标可能已由其他角色补齐'
          }
        >
          {role.role === 'moderator' ? '缺口：' : '单角色视角缺口：'}
          {gaps.map((gap) => friendlyTraceText(gap)).join('；')}
        </div>
      )}
    </div>
  )
}

/**
 * 多 Agent 协作记录：每个 Worker 的轮数 / 工具 / token / 引用，以及仲裁结果。
 * 非多 Agent 报告（agentTraceJson 为空或 mode 不符）不渲染任何内容。
 */
export default function AgentTracePanel({ traceJson }: { traceJson?: string | null }) {
  const trace = parseTrace(traceJson)
  if (trace === null) {
    return null
  }
  const workers = trace.roles.filter((role) => role.role !== 'moderator')
  const moderator = trace.roles.find((role) => role.role === 'moderator')
  const supportedRoles = Array.isArray(trace.arbitration.supportedRoles)
    ? trace.arbitration.supportedRoles
    : []
  const droppedRoles = Array.isArray(trace.arbitration.droppedRoles)
    ? trace.arbitration.droppedRoles
    : []
  const conflicts = Array.isArray(trace.ledger.conflicts) ? trace.ledger.conflicts : []
  const hasRemainingGaps = Array.isArray(trace.arbitration.remainingGaps)
  const remainingGaps = hasRemainingGaps ? trace.arbitration.remainingGaps! : []

  return (
    <details className="mt-3 rounded-xl border border-ai-border bg-ai-bg px-3.5 py-2.5" open>
      <summary className="cursor-pointer text-xs font-semibold text-ai">
        Agent 协作记录（{workers.length} Worker + 1 仲裁）
      </summary>
      <div className="mt-2.5 grid gap-2.5 md:grid-cols-2">
        {workers.map((role) => (
          <RoleCard key={role.role} role={role} />
        ))}
        {moderator !== undefined && <RoleCard role={moderator} />}
      </div>
      <div className="num mt-2.5 flex flex-wrap gap-x-3 gap-y-1 text-[11px] text-fg-muted">
        {trace.prefetch !== undefined && trace.prefetch.items > 0 && (
          <span>预取基线 {trace.prefetch.items} 条</span>
        )}
        {trace.prefetch !== undefined && (trace.prefetch.ragSynced ?? 0) > 0 && (
          <span>自动同步财报 {trace.prefetch.ragSynced} 份</span>
        )}
        <span>证据账本 {trace.ledger.total} 条 / 采用 {trace.ledger.used} 条</span>
        <span>支持角色 {supportedRoles.join('、') || '—'}</span>
        <span>未支持 {droppedRoles.join('、') || '无'}</span>
        <span>非法引用 {trace.arbitration.invalidCitations}</span>
        <span>总耗时 {(trace.elapsedMs / 1000).toFixed(1)}s</span>
      </div>
      {hasRemainingGaps && (
        remainingGaps.length > 0 ? (
          <div className="mt-1.5 rounded-lg border border-amber-500/25 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-800 dark:text-amber-200">
            <span className="font-semibold">团队全局剩余缺口：</span>
            {remainingGaps.map((gap) => friendlyTraceText(gap)).join('；')}
          </div>
        ) : (
          <div className="mt-1.5 text-[11px] text-emerald-700 dark:text-emerald-300">
            团队全局缺口：无（各角色证据已互补闭环）
          </div>
        )
      )}
      {conflicts.length > 0 && (
        <div className="mt-1.5 space-y-0.5 text-[11px] text-amber-700 dark:text-amber-300">
          {conflicts.map((conflict) => (
            <div key={conflict.metric}>
              跨期冲突 · {conflict.metric}：
              {(Array.isArray(conflict.values) ? conflict.values : [])
                .map((value) => `${value.value ?? '—'}@${value.asOf ?? '未标注'}`)
                .join(' / ')}
            </div>
          ))}
        </div>
      )}
    </details>
  )
}
