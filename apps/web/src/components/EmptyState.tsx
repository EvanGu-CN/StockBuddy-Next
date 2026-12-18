import type { ReactNode } from 'react'

export default function EmptyState({
  title,
  description,
  action,
  compact = false,
}: {
  title: ReactNode
  description?: ReactNode
  action?: ReactNode
  compact?: boolean
}) {
  return (
    <div
      className={`flex flex-col items-center justify-center gap-2 text-center ${
        compact ? 'py-6' : 'py-12'
      }`}
    >
      <div className="text-sm font-semibold text-slate-300">{title}</div>
      {description !== undefined && (
        <div className="max-w-md text-xs leading-relaxed text-slate-500">{description}</div>
      )}
      {action !== undefined && <div className="mt-1">{action}</div>}
    </div>
  )
}
