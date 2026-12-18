import type { ReactNode } from 'react'

export default function PageHeader({
  title,
  subtitle,
  meta,
  actions,
}: {
  title: ReactNode
  subtitle?: ReactNode
  meta?: ReactNode
  actions?: ReactNode
}) {
  return (
    <header className="flex flex-wrap items-end justify-between gap-4">
      <div className="min-w-0">
        <h1 className="text-2xl font-bold tracking-tight text-fg">{title}</h1>
        {subtitle !== undefined && <p className="mt-1 text-sm text-fg-muted">{subtitle}</p>}
      </div>
      {(meta !== undefined || actions !== undefined) && (
        <div className="flex flex-wrap items-center gap-3">
          {meta !== undefined && <div className="text-xs text-fg-muted">{meta}</div>}
          {actions}
        </div>
      )}
    </header>
  )
}
