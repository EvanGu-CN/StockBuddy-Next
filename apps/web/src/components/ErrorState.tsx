import { clearToken } from '../api/client'
import { describeError } from '../lib/errors'

interface ErrorStateProps {
  error: unknown
  onRetry?: () => void
  retryLabel?: string
  compact?: boolean
  /** 覆盖标题（例如「行情刷新失败」），描述与状态码仍来自统一映射。 */
  title?: string
  className?: string
}

const AMBER_KINDS = new Set(['forbidden', 'notFound', 'rateLimited'])

function reLogin(): void {
  clearToken()
  window.location.assign('/login')
}

/**
 * 统一错误态：断网 / 超时 / 401 / 403 / 404 / 429 / 502 / 500 共用一套结构，
 * 提供可重试按钮与折叠的技术详情；401 额外提供「重新登录」。
 */
export default function ErrorState({ error, onRetry, retryLabel = '重试', compact = false, title, className = '' }: ErrorStateProps) {
  const info = describeError(error)
  const amber = AMBER_KINDS.has(info.kind)
  const showRetry = onRetry !== undefined && info.retriable
  const tone = amber
    ? 'border-amber-500/30 bg-amber-500/[0.07]'
    : 'border-red-500/30 bg-red-500/[0.07]'
  const titleTone = amber ? 'text-amber-200' : 'text-red-200'
  const bodyTone = amber ? 'text-amber-200/70' : 'text-red-200/70'
  const detailText = info.detail !== null && info.detail !== info.description ? info.detail : null

  return (
    <div
      role="alert"
      className={`rounded-control border px-4 ${compact ? 'py-3' : 'py-4'} ${tone} ${className}`}
    >
      <div className="flex items-start gap-3">
        <span
          aria-hidden="true"
          className={`flex h-6 w-6 shrink-0 items-center justify-center rounded-full border text-xs font-black ${
            amber ? 'border-amber-400/40 text-amber-300' : 'border-red-400/40 text-red-300'
          }`}
        >
          !
        </span>
        <div className="min-w-0 flex-1">
          {title !== undefined && (
            <div className="mb-0.5 text-[10px] uppercase tracking-wider text-slate-500">{title}</div>
          )}
          <div className="flex flex-wrap items-center gap-2">
            <span className={`text-sm font-semibold ${titleTone}`}>{info.title}</span>
            {info.status !== null && (
              <span className="rounded border border-line px-1.5 py-0.5 font-mono text-[10px] text-slate-400">
                HTTP {info.status}
              </span>
            )}
            {info.code !== null && info.code !== 'ERROR' && (
              <span className="rounded border border-line px-1.5 py-0.5 font-mono text-[10px] text-slate-400">
                {info.code}
              </span>
            )}
          </div>
          <p className={`mt-1 text-xs leading-relaxed ${bodyTone}`}>{info.description}</p>
          {detailText !== null && (
            <details className="mt-2">
              <summary className="cursor-pointer text-[11px] text-slate-500 hover:text-slate-300">技术详情</summary>
              <pre className="mt-1 max-h-24 overflow-auto whitespace-pre-wrap break-all rounded border border-line bg-ink/60 p-2 font-mono text-[10px] text-slate-400">
                {detailText}
              </pre>
            </details>
          )}
          {(showRetry || info.action === 'login') && (
            <div className="mt-2 flex flex-wrap items-center gap-2">
              {showRetry && (
                <button className="btn-ghost !px-3 !py-1 !text-xs" onClick={onRetry}>
                  {retryLabel}
                </button>
              )}
              {info.action === 'login' && (
                <button className="btn-primary !px-3 !py-1 !text-xs" onClick={reLogin}>
                  重新登录
                </button>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  )
}
