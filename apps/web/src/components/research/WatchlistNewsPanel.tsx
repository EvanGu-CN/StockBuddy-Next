import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { api } from '../../api/client'
import type { WatchlistNewsItem } from '../../api/types'
import ErrorState from '../ErrorState'
import { SkeletonText } from '../Skeleton'
import { useToast } from '../Toast'
import { errorText } from '../../lib/errors'
import { EMPTY, formatDateTime } from '../../lib/format'

/**
 * 自选动态：把自选股的公告/新闻汇聚成一条流。
 * 四行摘要的每一行都能追溯到原文，页面不提供「AI 总结」这类改写入口。
 */
export default function WatchlistNewsPanel() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [savingTitle, setSavingTitle] = useState<string | null>(null)

  const feedQuery = useQuery({
    queryKey: ['watchlist-news'],
    queryFn: () => api.research.watchlistNews(6),
    staleTime: 60_000,
  })

  const saveMutation = useMutation({
    mutationFn: (item: WatchlistNewsItem) =>
      api.research.saveNewsDigest({
        market: item.market,
        secid: item.secid,
        stockName: item.stockName,
        title: item.title,
        eventType: item.eventType ?? null,
        publishedAt: item.publishedAt ?? null,
        keyAmount: item.keyAmount ?? null,
        url: item.url ?? null,
      }),
    onSuccess: (detail) => {
      toast.success(`已存为成果「${detail.title}」（公告札记）`)
      setSavingTitle(null)
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
    },
    onError: (error) => {
      setSavingTitle(null)
      toast.error(errorText(error, '保存失败'))
    },
  })

  if (feedQuery.isPending) {
    return (
      <div className="space-y-3 rounded-xl border border-line bg-surface p-4">
        <div className="flex items-center gap-2 text-xs text-fg-muted">
          <span
            aria-hidden="true"
            className="h-3 w-3 animate-spin rounded-full border-2 border-line border-t-ai"
          />
          <span>正在并发抓取自选股最新公告与动态…</span>
        </div>
        <SkeletonText lines={6} />
      </div>
    )
  }
  if (feedQuery.isError) {
    return (
      <ErrorState
        error={feedQuery.error}
        title="自选动态读取失败"
        onRetry={() => void feedQuery.refetch()}
      />
    )
  }

  const feed = feedQuery.data
  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-slate-500">
        <span>
          来源 {feed.source ?? EMPTY} · 生成 {formatDateTime(feed.generatedAt)} · 每只最多{' '}
          {feed.perItem} 条
          {feed.skipped > 0 ? ` · ${feed.skipped} 只未纳入（上限 8 只）` : ''}
        </span>
        <button
          type="button"
          className="btn-ghost text-xs"
          disabled={feedQuery.isFetching}
          onClick={() => void feedQuery.refetch()}
        >
          {feedQuery.isFetching ? '抓取中…' : '重新抓取'}
        </button>
      </div>

      {feed.note !== null && (
        <p className="rounded-xl border border-line bg-ink/40 px-3 py-2 text-[11px] text-slate-400">
          {feed.note}
        </p>
      )}

      {feed.items.map((item) => (
        <article
          key={`${item.market}:${item.secid}:${item.title}`}
          className="rounded-xl border border-line bg-ink/40 p-3"
        >
          <div className="flex flex-wrap items-start justify-between gap-2">
            <div className="min-w-0">
              <div className="text-sm font-medium text-white">{item.title}</div>
              <div className="mt-1 text-[11px] text-slate-500">
                {item.stockName} · {item.market} {item.secid}
              </div>
            </div>
            <div className="flex shrink-0 items-center gap-2">
              <span className="pill bg-sky-500/15 text-sky-300">{item.eventLabel}</span>
              <button
                className="btn-ghost text-xs"
                disabled={saveMutation.isPending && savingTitle === item.title}
                onClick={() => {
                  setSavingTitle(item.title)
                  saveMutation.mutate(item)
                }}
              >
                {saveMutation.isPending && savingTitle === item.title ? '保存中…' : '存为成果'}
              </button>
            </div>
          </div>
          <ul className="mt-2 space-y-1 border-l border-line pl-3 text-[11px] text-slate-400">
            {item.digest.map((line) => (
              <li key={line}>{line}</li>
            ))}
          </ul>
          {item.url !== null && item.url !== '' && (
            <a
              className="mt-2 inline-block text-[11px] text-brand hover:underline"
              href={item.url}
              target="_blank"
              rel="noreferrer"
            >
              打开原文 PDF
            </a>
          )}
        </article>
      ))}

      {feed.items.length === 0 && (
        <div className="rounded-xl border border-line bg-ink/40 px-3 py-8 text-center text-xs text-slate-500">
          {feed.failures.length > 0
            ? '本次没有取到可展示的公告；失败原因见下方，未用占位内容填充。'
            : feed.note ?? '暂无可展示的自选动态，请先添加自选股或稍后再试。'}
        </div>
      )}

      {feed.failures.length > 0 && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-[11px] text-amber-200">
          <div className="mb-1 font-medium">以下标的未取到公告（未补占位内容）</div>
          <ul className="space-y-1">
            {feed.failures.map((failure) => (
              <li key={`${failure.secid}-${failure.reason}`}>
                · {failure.stockName}（{failure.secid}）：{failure.reason}
              </li>
            ))}
          </ul>
        </div>
      )}
    </div>
  )
}
