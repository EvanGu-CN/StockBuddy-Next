import type { AgentRoleTrace, AgentTrace } from '../../api/types'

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

function statusClass(status: string): string {
  if (status === 'OK') return 'bg-emerald-500/15 text-emerald-300'
  if (status === 'DEGRADED') return 'bg-amber-500/15 text-amber-300'
  if (status === 'CANCELLED') return 'bg-slate-500/15 text-slate-400'
  return 'bg-red-500/15 text-red-300'
}

function RoleCard({ role }: { role: AgentRoleTrace }) {
  const steps = Array.isArray(role.steps) ? role.steps : []
  const gaps = Array.isArray(role.gaps) ? role.gaps : []
  const citations = Array.isArray(role.citations) ? role.citations : []
  const summary = typeof role.summary === 'string' ? role.summary : ''
  return (
    <div className="rounded-lg border border-line bg-ink/40 px-2.5 py-2">
      <div className="flex items-center justify-between gap-2">
        <div className="text-xs font-semibold text-white">{role.title}</div>
        <span className={`pill ${statusClass(role.status)}`}>{role.status}</span>
      </div>
      <div className="mt-1 flex flex-wrap gap-x-3 gap-y-0.5 text-[10px] text-slate-500">
        <span>{role.rounds ?? 0} 轮</span>
        <span>{role.toolCalls ?? 0} 次工具</span>
        <span>{(role.promptTokens ?? 0) + (role.completionTokens ?? 0)} tokens</span>
        <span>{role.elapsedMs ?? 0} ms</span>
        <span>{citations.length} 条引用</span>
        {role.fallback === true ? <span className="text-amber-300">规则回退</span> : null}
      </div>
      {summary !== '' && (
        <p className="mt-1 line-clamp-3 text-[11px] leading-relaxed text-slate-400">{summary}</p>
      )}
      {steps.length > 0 && (
        <div className="mt-1 flex flex-wrap gap-1">
          {steps.map((step, index) => (
            <span
              key={`${step.tool}-${index}`}
              className={`rounded px-1.5 py-0.5 text-[10px] ${
                step.status === 'OK'
                  ? 'bg-slate-500/15 text-slate-400'
                  : step.status === 'SKIPPED'
                    ? 'bg-amber-500/15 text-amber-300'
                    : 'bg-red-500/15 text-red-300'
              }`}
              title={step.error ?? step.query ?? ''}
            >
              {step.tool} · {step.status} · {step.items} 条
            </span>
          ))}
        </div>
      )}
      {gaps.length > 0 && (
        <div className="mt-1 text-[10px] text-amber-300">缺口：{gaps.join('；')}</div>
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

  return (
    <details className="mt-3 rounded-xl border border-brand/30 bg-brand/5 px-3 py-2" open>
      <summary className="cursor-pointer text-xs font-semibold text-brand">
        Agent 协作记录（{workers.length} Worker + 1 仲裁）
      </summary>
      <div className="mt-2 grid gap-2 md:grid-cols-2">
        {workers.map((role) => (
          <RoleCard key={role.role} role={role} />
        ))}
        {moderator !== undefined && <RoleCard role={moderator} />}
      </div>
      <div className="mt-2 flex flex-wrap gap-x-3 gap-y-1 text-[10px] text-slate-500">
        <span>证据账本 {trace.ledger.total} 条 / 采用 {trace.ledger.used} 条</span>
        <span>支持角色 {supportedRoles.join('、') || '—'}</span>
        <span>未支持 {droppedRoles.join('、') || '无'}</span>
        <span>非法引用 {trace.arbitration.invalidCitations}</span>
        <span>总耗时 {trace.elapsedMs} ms</span>
      </div>
      {conflicts.length > 0 && (
        <div className="mt-1 space-y-0.5 text-[10px] text-amber-300">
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
