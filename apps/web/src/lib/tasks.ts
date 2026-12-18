export const ACTIVE_TASK_STATUSES = new Set([
  'QUEUED',
  'RUNNING',
  'CANCELLING',
  'PENDING',
  'DISPATCHED',
])

export function taskStatusTone(status: string): string {
  switch (status) {
    case 'DONE':
    case 'SUCCEEDED':
      return 'bg-emerald-500/15 text-emerald-300 ring-emerald-500/30'
    case 'RUNNING':
    case 'DISPATCHED':
      return 'bg-sky-500/15 text-sky-300 ring-sky-500/30'
    case 'PARTIAL':
    case 'PARTIAL_DEGRADED':
      return 'bg-amber-500/15 text-amber-300 ring-amber-500/30'
    case 'ERROR':
    case 'FAILED':
      return 'bg-red-500/15 text-red-300 ring-red-500/30'
    case 'CANCELLING':
      return 'bg-amber-500/15 text-amber-300 ring-amber-500/30'
    case 'CANCELLED':
      return 'bg-slate-500/15 text-slate-300 ring-slate-500/30'
    default:
      return 'bg-slate-600/20 text-slate-400 ring-slate-600/40'
  }
}

export function taskTypeLabel(type: string): string {
  switch (type) {
    case 'VALUATION':
      return '估值批次'
    case 'RESEARCH':
      return '深度研报'
    case 'HOLDING_HEALTH':
      return '持仓体检'
    case 'OVERVIEW_DIGEST':
      return '资讯解读'
    case 'DISCOVERY_SCOPE':
      return '主题范围'
    case 'DISCOVERY_RUN':
      return '主题选股'
    case 'RESEARCH_RUN':
      return '深度研报 Job'
    default:
      return type
  }
}

/** M-06 类型筛选：与后端两张表的 ENUM 域一一对应。 */
export const TASK_TYPE_OPTIONS = [
  { value: '', label: '全部类型' },
  { value: 'VALUATION', label: '估值批次' },
  { value: 'RESEARCH', label: '深度研报' },
  { value: 'HOLDING_HEALTH', label: '持仓体检' },
  { value: 'OVERVIEW_DIGEST', label: '资讯解读' },
  { value: 'DISCOVERY_SCOPE', label: '主题范围' },
  { value: 'DISCOVERY_RUN', label: '主题选股' },
  { value: 'RESEARCH_RUN', label: '深度研报 Job' },
]

/** M-06 状态筛选：ACTIVE 为跨模型分组（QUEUED/RUNNING/CANCELLING）。 */
export const TASK_STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'ACTIVE', label: '进行中' },
  { value: 'DONE', label: '已完成' },
  { value: 'PARTIAL', label: '部分完成' },
  { value: 'ERROR', label: '失败' },
  { value: 'CANCELLED', label: '已取消' },
]

const TASK_ERROR_LABELS: Record<string, string> = {
  EVIDENCE_INSUFFICIENT: '证据不足：未检索到可用证据，模型显式拒答',
  STAGE1_EMPTY: 'Stage 1 未产出可用纪要（可能被长度上限截断）',
  STAGE2_PARSE_FAILED: 'Stage 2 结构化转写失败（重试后降级保留原文）',
  CONTRACT_VALIDATION_FAILED: '结果未通过估值契约校验（数值/区间/概率和不合法）',
  CONTRACT_REPAIR_EXHAUSTED: '结构化修复次数用尽，已降级保留原文',
  MODEL_TIMEOUT: '模型调用超时',
  MODEL_ERROR: '模型调用失败',
  LLM_ERROR: '模型调用失败',
  MODEL_EMPTY_OUTPUT: '模型返回空内容（思考模式占满 max_tokens）',
  UPSTREAM_TIMEOUT: '上游服务超时',
  UPSTREAM_ERROR: '上游服务异常',
  UPSTREAM_UNAVAILABLE: '上游服务不可用',
  RATE_LIMITED: '触发限流',
  QUOTA_EXCEEDED: '积分或配额不足',
  POINTS_INSUFFICIENT: '积分余额不足',
  CONCURRENCY_LIMIT: '并发槽位已满',
  CANCELLED: '用户已取消',
  TASK_CANCELLED: '任务已取消（积分已退款）',
  INTERNAL_ERROR: '服务内部错误',
}

/** 错误码 → 中文原因；未知错误码原样返回，绝不编造解释。 */
export function taskErrorLabel(code: string | null | undefined): string {
  if (!code) {
    return ''
  }
  return TASK_ERROR_LABELS[code] ?? code
}

export function taskStatusLabel(status: string): string {
  switch (status) {
    case 'QUEUED':
      return '排队中'
    case 'PENDING':
      return '待派发'
    case 'DISPATCHED':
      return '已派发'
    case 'RUNNING':
      return '执行中'
    case 'CANCELLING':
      return '取消中'
    case 'CANCELLED':
      return '已取消'
    case 'DONE':
      return '已完成'
    case 'SUCCEEDED':
      return '成功'
    case 'PARTIAL':
    case 'PARTIAL_DEGRADED':
      return '部分降级'
    case 'ERROR':
    case 'FAILED':
      return '失败'
    default:
      return status
  }
}

/** 毫秒耗时：缺失返回 null（不补零），前端据此显示「—」。 */
export function formatDurationMs(ms: number | null | undefined): string | null {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) {
    return null
  }
  if (ms < 1000) {
    return `${Math.round(ms)} ms`
  }
  return `${(ms / 1000).toFixed(1)} s`
}

/** 由起止时间戳推算耗时；任一缺失返回 null。 */
export function durationBetween(start: string | null | undefined, end: string | null | undefined): number | null {
  if (!start || !end) {
    return null
  }
  const from = new Date(start).getTime()
  const to = new Date(end).getTime()
  if (!Number.isFinite(from) || !Number.isFinite(to) || to < from) {
    return null
  }
  return to - from
}
