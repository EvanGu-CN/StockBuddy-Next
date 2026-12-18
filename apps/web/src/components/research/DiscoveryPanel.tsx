import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../../api/client'
import type { DiscoveryCandidate } from '../../api/types'
import EmptyState from '../EmptyState'
import ErrorState from '../ErrorState'
import { SkeletonText } from '../Skeleton'
import { useToast } from '../Toast'
import { errorText } from '../../lib/errors'

/**
 * 发现机会：主题 → 候选。
 *
 * 候选池严格限定为「我的自选 + 我的研报库标的 + 公共 A/H 双重上市清单」，并在页面上写明
 * 这不是全市场扫描；没有命中的时候给出下一步建议，而不是塞入推测出来的标的。
 */
export default function DiscoveryPanel() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [input, setInput] = useState('')
  const [theme, setTheme] = useState('')
  const [savingKey, setSavingKey] = useState<string | null>(null)

  const discoveryQuery = useQuery({
    queryKey: ['research-discovery', theme],
    queryFn: () => api.research.discovery(theme),
    staleTime: 30_000,
  })

  const saveMutation = useMutation({
    mutationFn: (candidate: DiscoveryCandidate) =>
      api.research.saveDiscovery({
        theme: theme === '' ? '全部候选' : theme,
        market: candidate.market,
        secid: candidate.secid,
        name: candidate.name,
        reasons: candidate.reasons,
        universeNote: discoveryQuery.data?.universeNote,
      }),
    onSuccess: (detail) => {
      toast.success(`已存为成果「${detail.title}」`)
      setSavingKey(null)
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
    },
    onError: (error) => {
      setSavingKey(null)
      toast.error(errorText(error, '保存失败'))
    },
  })

  return (
    <div className="space-y-4">
      <form
        className="flex flex-wrap gap-2"
        onSubmit={(event) => {
          event.preventDefault()
          setTheme(input.trim())
        }}
      >
        <input
          className="input max-w-xs"
          value={input}
          onChange={(event) => setInput(event.target.value)}
          placeholder="输入主题，如 平安 / 银行 / 半导体"
        />
        <button className="btn-primary shrink-0" type="submit">
          筛选候选
        </button>
        {theme !== '' && (
          <button
            className="btn-ghost shrink-0"
            type="button"
            onClick={() => {
              setInput('')
              setTheme('')
            }}
          >
            清空主题
          </button>
        )}
      </form>

      {discoveryQuery.isPending && <SkeletonText lines={5} />}
      {discoveryQuery.isError && (
        <ErrorState
          error={discoveryQuery.error}
          title="候选读取失败"
          onRetry={() => void discoveryQuery.refetch()}
        />
      )}

      {discoveryQuery.data !== undefined && (
        <div className="space-y-3">
          <p className="rounded-xl border border-line bg-ink/40 px-3 py-2 text-[11px] text-slate-400">
            {discoveryQuery.data.universeNote}　共 {discoveryQuery.data.poolSize} 个实体会进入筛选。
          </p>

          {discoveryQuery.data.candidates.length === 0 ? (
            <EmptyState
              compact
              title={theme === '' ? '候选池为空' : `主题「${theme}」没有命中候选`}
              description="系统不会为了凑满列表而引入不在候选池里的标的。"
              action={
                <ul className="mx-auto max-w-md space-y-1 text-left text-[11px] text-slate-500">
                  {discoveryQuery.data.suggestions.map((suggestion) => (
                    <li key={suggestion}>· {suggestion}</li>
                  ))}
                </ul>
              }
            />
          ) : (
            <div className="space-y-2">
              {discoveryQuery.data.candidates.map((candidate) => {
                const key = `${candidate.market}:${candidate.secid}`
                return (
                  <div
                    key={key}
                    className="flex flex-wrap items-start justify-between gap-3 rounded-xl border border-line bg-ink/40 p-3"
                  >
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="text-sm font-medium text-white">{candidate.name}</span>
                        <span className="font-mono text-[11px] text-slate-500">
                          {candidate.market} {candidate.secid}
                        </span>
                        {candidate.inWatchlist ? (
                          <span className="pill bg-emerald-500/15 text-emerald-300">已在自选</span>
                        ) : (
                          <span className="pill bg-slate-500/15 text-slate-300">未在自选</span>
                        )}
                      </div>
                      <ul className="mt-1 space-y-1 text-[11px] text-slate-400">
                        {candidate.reasons.map((reason) => (
                          <li key={reason}>· {reason}</li>
                        ))}
                      </ul>
                      <div className="mt-1 text-[11px] text-slate-600">来源：{candidate.source ?? '—'}</div>
                    </div>
                    <div className="flex shrink-0 items-center gap-2">
                      {!candidate.inWatchlist && (
                        <Link
                          className="btn-ghost text-xs"
                          to={`/watchlist?secid=${encodeURIComponent(candidate.secid)}`}
                        >
                          去自选添加
                        </Link>
                      )}
                      <button
                        className="btn-ghost text-xs"
                        disabled={saveMutation.isPending && savingKey === key}
                        onClick={() => {
                          setSavingKey(key)
                          saveMutation.mutate(candidate)
                        }}
                      >
                        {saveMutation.isPending && savingKey === key ? '保存中…' : '存为成果'}
                      </button>
                    </div>
                  </div>
                )
              })}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
