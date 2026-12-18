const styles: Record<string, string> = {
  PENDING: 'bg-slate-500/15 text-slate-300',
  DISPATCHED: 'bg-sky-500/15 text-sky-300',
  RUNNING: 'bg-sky-500/15 text-sky-300',
  CANCELLING: 'bg-amber-500/15 text-amber-300',
  CANCELLED: 'bg-slate-500/15 text-slate-400',
  SUCCEEDED: 'bg-emerald-500/15 text-emerald-300',
  PARTIAL_DEGRADED: 'bg-amber-500/15 text-amber-300',
  DEGRADED_TEXT_ONLY: 'bg-amber-500/15 text-amber-300',
  STRUCTURED: 'bg-emerald-500/15 text-emerald-300',
  FAILED: 'bg-red-500/15 text-red-300',
  DONE: 'bg-emerald-500/15 text-emerald-300',
  ERROR: 'bg-red-500/15 text-red-300',
  PARSED: 'bg-emerald-500/15 text-emerald-300',
}

const labels: Record<string, string> = {
  PENDING: '等待中',
  DISPATCHED: '已派发',
  RUNNING: '进行中',
  CANCELLING: '取消中',
  CANCELLED: '已取消',
  SUCCEEDED: '已完成',
  PARTIAL_DEGRADED: '部分降级',
  DEGRADED_TEXT_ONLY: '仅保留分析原文',
  STRUCTURED: '结构化完整',
  FAILED: '失败',
  DONE: '已完成',
  ERROR: '异常',
  PARSED: '已解析',
}

export default function StatusPill({ status }: { status: string }) {
  return (
    <span className={`pill ${styles[status] ?? 'bg-slate-500/15 text-slate-300'}`}>
      {labels[status] ?? status}
    </span>
  )
}
