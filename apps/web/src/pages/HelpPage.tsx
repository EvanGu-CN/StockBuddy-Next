import { useQuery } from '@tanstack/react-query'
import { useMemo, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import EmptyState from '../components/EmptyState'
import PageHeader from '../components/PageHeader'
import QueryGate from '../components/QueryGate'
import { HELP_ENTRIES } from '../lib/helpContent'

/**
 * 帮助中心：可检索 + 按页面分组 + 参数实时取自服务端配置。
 * 当前页会用 `?page=` 高亮，顶部「?」入口就带这个参数进来。
 */
export default function HelpPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const currentPage = searchParams.get('page') ?? ''
  const [keyword, setKeyword] = useState('')

  const limitsQuery = useQuery({
    queryKey: ['system-limits'],
    queryFn: api.system.limits,
    staleTime: 5 * 60_000,
  })

  const filtered = useMemo(() => {
    const needle = keyword.trim().toLowerCase()
    if (needle === '') {
      return HELP_ENTRIES
    }
    return HELP_ENTRIES.filter((entry) => {
      const body = limitsQuery.data === undefined ? '' : entry.lines(limitsQuery.data).join(' ')
      return (
        entry.title.toLowerCase().includes(needle) ||
        entry.pageLabel.toLowerCase().includes(needle) ||
        entry.keywords.some((word) => word.toLowerCase().includes(needle)) ||
        body.toLowerCase().includes(needle)
      )
    })
  }, [keyword, limitsQuery.data])

  const activeEntry = currentPage === '' ? undefined : HELP_ENTRIES.find((entry) => entry.page === currentPage)

  return (
    <div className="space-y-6">
      <PageHeader
        title="帮助中心"
        subtitle="按页面说明当前系统的真实参数：积分单价、并发上限与限流窗口都直接读服务端配置，不写死在文案里"
        meta={activeEntry === undefined ? undefined : `正在查看：${activeEntry.pageLabel}`}
        actions={
          activeEntry !== undefined ? (
            <button className="btn-ghost" onClick={() => setSearchParams({}, { replace: true })}>
              清除页面定位
            </button>
          ) : undefined
        }
      />

      <div className="flex flex-wrap gap-2">
        <input
          className="input max-w-sm"
          value={keyword}
          onChange={(event) => setKeyword(event.target.value)}
          placeholder="搜索：积分 / 档位 / 退款 / 分位 / 自有密钥"
          aria-label="搜索帮助"
        />
        <span className="pill bg-slate-500/10 text-slate-400">共 {filtered.length} / {HELP_ENTRIES.length} 条</span>
      </div>

      <QueryGate query={limitsQuery} onRetry={() => void limitsQuery.refetch()}>
        {(limits) => (
          <div className="space-y-3">
            {filtered.length === 0 && (
              <EmptyState
                compact
                title="没有匹配的帮助条目"
                description="换个更短的关键词试试，例如「积分」「档位」「退款」。"
              />
            )}
            {filtered.map((entry) => {
              const active = entry.page === currentPage
              return (
                <section
                  key={entry.id}
                  className={`card ${active ? 'border-ai-border bg-ai-bg/30' : ''}`}
                  aria-current={active ? 'true' : undefined}
                >
                  <div className="flex flex-wrap items-baseline justify-between gap-2">
                    <h2 className="text-base font-bold text-fg">{entry.title}</h2>
                    <span className="pill bg-surface font-mono text-[11px] text-fg-muted">
                      {entry.pageLabel} · {entry.page}
                    </span>
                  </div>
                  <ul className="mt-2 space-y-1.5 text-xs leading-relaxed text-fg-muted">
                    {entry.lines(limits).map((line) => (
                      <li key={line}>· {line}</li>
                    ))}
                  </ul>
                </section>
              )
            })}

            <p className="text-[11px] text-fg-muted">
              引擎版本 {limits.engineVersion}。帮助内容与「账号与设置」及「系统治理与评测」页展示的参数同源；若数字不一致，以服务端返回为准。
            </p>
          </div>
        )}
      </QueryGate>
    </div>
  )
}
