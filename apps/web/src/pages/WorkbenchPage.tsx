import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useState, type ReactNode } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import type { AlertItem, ResearchLibraryItem, TaskCenterItem } from '../api/types'
import { useAuth } from '../auth/AuthContext'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import OnboardingTip from '../components/OnboardingTip'
import PageHeader from '../components/PageHeader'
import Skeleton from '../components/Skeleton'
import { useToast } from '../components/Toast'
import { errorText } from '../lib/errors'
import { formatDateTime, formatMoney, formatNumber, formatPct, trendClass } from '../lib/format'
import { formatResearchTitle, RESEARCH_SOURCE_LABELS } from '../lib/research'
import { ExampleBadge } from '../components/StatusPill'
import { stripExamplePrefix } from '../lib/demo'
import { displayStockCode } from '../lib/stockCode'
import { countWatchlistSignals, type WatchlistSignal } from '../lib/signals'
import { ACTIVE_TASK_STATUSES, taskStatusLabel, taskStatusTone, taskTypeLabel } from '../lib/tasks'
import { useDocumentVisible } from '../lib/visibility'

const CURRENCY_LABELS: Record<string, string> = {
  CNY: 'A 股人民币账户',
  HKD: '港股港币账户',
}

function greeting(): string {
  const hour = Number(
    new Intl.DateTimeFormat('en-GB', {
      timeZone: 'Asia/Shanghai',
      hour: '2-digit',
      hour12: false,
    }).format(new Date()),
  )
  if (hour >= 5 && hour < 12) return '早上好'
  if (hour >= 12 && hour < 18) return '下午好'
  return '晚上好'
}

function progressOf(task: TaskCenterItem): number {
  if (task.progressTotal <= 0) {
    return task.status === 'DONE' ? 100 : 0
  }
  return Math.min(100, Math.round((task.progressCurrent / task.progressTotal) * 100))
}

function SectionHeader({
  title,
  meta,
  to,
  linkLabel,
}: {
  title: string
  meta?: ReactNode
  to?: string
  linkLabel?: string
}) {
  return (
    <div className="mb-3 flex items-center justify-between gap-3">
      <div className="flex min-w-0 items-center gap-2">
        <h2 className="text-base font-bold text-fg">{title}</h2>
        {meta}
      </div>
      {to !== undefined && (
        <Link className="shrink-0 text-xs font-medium text-ai hover:underline" to={to}>
          {linkLabel ?? '查看全部'}
        </Link>
      )}
    </div>
  )
}

function ListSkeleton({ rows = 3 }: { rows?: number }) {
  return (
    <div className="space-y-2">
      {Array.from({ length: rows }).map((_, index) => (
        <div key={index} className="rounded-lg border border-line bg-surface px-3 py-3">
          <Skeleton className="h-3 w-2/3" />
          <Skeleton className="mt-2 h-2.5 w-1/3" />
        </div>
      ))}
    </div>
  )
}

export default function WorkbenchPage() {
  const { user } = useAuth()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const visible = useDocumentVisible()
  const toast = useToast()
  const [error, setError] = useState<string | null>(null)
  const [checklistOverride, setChecklistOverride] = useState<boolean | null>(null)

  const stocksQuery = useQuery({
    queryKey: ['stocks', 'quote,decision,ai'],
    queryFn: () => api.stocks.list({ include: 'quote,decision,ai' }),
  })
  const batchesQuery = useQuery({ queryKey: ['batches'], queryFn: api.batches.list })
  const researchRunsQuery = useQuery({ queryKey: ['research-runs'], queryFn: api.research.list })
  const conversationsQuery = useQuery({ queryKey: ['ask-conversations'], queryFn: api.ask.list })
  const libraryQuery = useQuery({
    queryKey: ['research-library', '', '', '', ''],
    queryFn: () => api.researchLibrary.list({}),
  })
  const tasksQuery = useQuery({
    queryKey: ['tasks'],
    queryFn: () => api.tasks.list(50),
    refetchInterval: 10000,
  })
  const unreadQuery = useQuery({
    queryKey: ['alerts-unread'],
    queryFn: api.alerts.unreadCount,
    refetchInterval: 60000,
  })
  const inboxQuery = useQuery({
    queryKey: ['alerts-inbox-unread'],
    queryFn: () => api.alerts.list(true, 5),
  })
  const summaryQuery = useQuery({ queryKey: ['portfolio-summary'], queryFn: api.portfolio.summary })

  const activeTasks = useMemo(
    () => (tasksQuery.data ?? []).filter((task) => ACTIVE_TASK_STATUSES.has(task.status)),
    [tasksQuery.data],
  )
  const activeIds = activeTasks.map((task) => task.id).join(',')

  useEffect(() => {
    if (activeIds === '' || !visible) {
      return
    }
    const refresh = () => {
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
    }
    const refreshFinished = () => {
      refresh()
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
      void queryClient.invalidateQueries({ queryKey: ['batches'] })
      void queryClient.invalidateQueries({ queryKey: ['research-runs'] })
    }
    const sources = activeIds
      .split(',')
      .slice(0, 5)
      .map((id) => {
        const source = new EventSource(api.tasks.streamUrl(id), { withCredentials: true })
        for (const event of ['job-progress', 'job-status', 'task-progress', 'batch-status']) {
          source.addEventListener(event, refresh)
        }
        for (const event of ['done', 'error']) {
          source.addEventListener(event, refreshFinished)
        }
        source.onmessage = refresh
        return source
      })
    return () => {
      for (const source of sources) {
        source.close()
      }
    }
  }, [activeIds, queryClient, visible])

  const stocks = stocksQuery.data ?? []
  const stockNameByKey = useMemo(() => {
    const map = new Map<string, string>()
    for (const s of stocks) {
      map.set(`${s.market}:${s.secid}`, s.name)
    }
    return map
  }, [stocks])
  const signals = useMemo(() => countWatchlistSignals(stocks), [stocks])
  const triggeredTotal = signals.buyHit + signals.sellHit

  const library = libraryQuery.data ?? []
  const recentResults = useMemo(
    () =>
      [...library]
        .sort((left, right) => Date.parse(right.createdAt) - Date.parse(left.createdAt))
        .slice(0, 5),
    [library],
  )
  const unreadCount = unreadQuery.data?.unreadCount ?? 0
  const unreadAlerts = inboxQuery.data ?? []
  const summaries = summaryQuery.data?.currencies ?? []
  const visibleAccounts = summaries.filter(
    (item) => item.cash > 0 || item.costValue > 0 || (item.marketValue ?? 0) > 0,
  )

  const hasWatchlist = stocks.length > 0
  const hasValuation =
    (batchesQuery.data ?? []).some((batch) => batch.batchType === 'VALUATION') ||
    library.some((item) => item.sourceType === 'VALUATION')
  const hasResearch =
    (researchRunsQuery.data ?? []).length > 0 ||
    library.some((item) => item.sourceType === 'DEEP_RESEARCH')
  const hasAsk = (conversationsQuery.data ?? []).length > 0

  const steps = [
    {
      key: 'watchlist',
      title: '添加第一只自选股',
      description: 'A 股与港股按独立实体管理，档位可后续补。',
      to: '/watchlist',
      done: hasWatchlist,
    },
    {
      key: 'valuation',
      title: '跑完一次 AI 估值',
      description: '两阶段取证 → 三情景 → 参考档位，结果可确认应用。',
      to: '/valuation',
      done: hasValuation,
    },
    {
      key: 'research',
      title: '生成一份深度研报',
      description: '检索证据、生成正文，并按不可变版本归档。',
      to: '/research',
      done: hasResearch,
    },
    {
      key: 'ask',
      title: '向段永平提一个问题',
      description: '绑定自选公司上下文，流式回答附带原文引用。',
      to: '/research/ask',
      done: hasAsk,
    },
  ]
  const completed = steps.filter((step) => step.done).length
  const completedAll = completed >= steps.length
  const checklistOpen = checklistOverride ?? !completedAll

  const triggeredStocks = useMemo(() => {
    const priority = (zone: string | undefined, distancePct: number | null | undefined) => {
      if (zone === 'BUY_TRIGGERED') return 0
      if (zone === 'SELL_TRIGGERED') return 1
      if (zone === 'WAITING' && distancePct != null && Math.abs(distancePct) <= 5) return 2
      return 3
    }
    return [...stocks]
      .filter((s) => priority(s.decision?.zone, s.decision?.distancePct) <= 2)
      .sort((a, b) => {
        const pa = priority(a.decision?.zone, a.decision?.distancePct)
        const pb = priority(b.decision?.zone, b.decision?.distancePct)
        if (pa !== pb) return pa - pb
        return Math.abs(a.decision?.distancePct ?? 999) - Math.abs(b.decision?.distancePct ?? 999)
      })
  }, [stocks])

  const sortedAlerts = useMemo(() => {
    return [...unreadAlerts].sort((a, b) => {
      const ae = stripExamplePrefix(a.title).isExample ? 1 : 0
      const be = stripExamplePrefix(b.title).isExample ? 1 : 0
      return ae - be
    })
  }, [unreadAlerts])

  const signalCards: {
    code: WatchlistSignal
    label: string
    count: number
    hint: string
    toneClass: string
  }[] = [
    {
      code: 'BUY_HIT',
      label: '触及买档',
      count: signals.buyHit,
      hint: '现价 ≤ 买1 档位',
      toneClass: 'text-down',
    },
    {
      code: 'SELL_HIT',
      label: '触及卖档',
      count: signals.sellHit,
      hint: '现价 ≥ 卖1 档位',
      toneClass: 'text-up',
    },
    {
      code: 'NEAR',
      label: '接近触发',
      count: signals.near,
      hint: '距离下档 ≤ 5%',
      toneClass: 'text-warning',
    },
    {
      code: 'REVIEW_DUE',
      label: '财报待复核',
      count: signals.reviewDue,
      hint: '新财报期已更新',
      toneClass: 'text-info',
    },
  ]

  const openAlert = async (alert: AlertItem) => {
    try {
      if (alert.readAt === null) {
        await api.alerts.read(alert.id)
        void queryClient.invalidateQueries({ queryKey: ['alerts'] })
      }
      if (alert.stockId !== null) {
        navigate(`/watchlist?stockId=${alert.stockId}`)
      }
    } catch (err) {
      setError(errorText(err, '提醒处理失败'))
    }
  }

  const markAllRead = async () => {
    try {
      await api.alerts.readAll()
      toast.success('提醒已全部标为已读')
      void queryClient.invalidateQueries({ queryKey: ['alerts'] })
    } catch (err) {
      toast.error(errorText(err, '操作失败'))
    }
  }

  const openResult = (item: ResearchLibraryItem) => {
    if (item.valuationId != null) {
      navigate(`/research/library?valuationId=${item.valuationId}`)
      return
    }
    if (item.reportId != null) {
      navigate(`/research/library?reportId=${item.reportId}`)
      return
    }
    navigate(`/research/library?sourceType=${item.sourceType}`)
  }

  return (
    <div className="min-w-0 space-y-5 overflow-x-hidden">
      <PageHeader
        title={`${greeting()}，${user?.username ?? ''}`}
        subtitle={
          <span>
            当前自选{' '}
            <span className="num font-semibold text-fg">{formatNumber(stocks.length, 0)}</span> 只
            {triggeredTotal > 0 ? (
              <>
                ，其中 <span className="num font-semibold text-fg">{triggeredTotal}</span> 只触及执行档位
              </>
            ) : null}
            ；进行中任务{' '}
            <span className="num font-semibold text-fg">{activeTasks.length}</span> · 未读提醒{' '}
            <span className="num font-semibold text-fg">{unreadCount}</span>。
          </span>
        }
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Link to="/valuation" className="btn-primary whitespace-nowrap text-xs">
              发起 AI 估值
            </Link>
            <Link to="/research" className="btn-ghost whitespace-nowrap text-xs">
              深度研报
            </Link>
            <Link to="/research/ask" className="btn-ghost whitespace-nowrap text-xs">
              问段永平
            </Link>
            <Link to="/portfolio" className="btn-ghost whitespace-nowrap text-xs">
              记一笔交易
            </Link>
          </div>
        }
      />

      {/* 首屏核心区：触发标的清单 + 信号快筛 + 双币种持仓 */}
      <div className="grid min-w-0 gap-5 xl:grid-cols-3">
        <section className="card min-w-0 space-y-3 xl:col-span-2">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h2 className="text-base font-bold text-fg">今日触发与关注标的</h2>
              <p className="text-xs text-fg-muted">
                按触及买档、触及卖档与接近触发（≤5%）自动排序，点击直达对应计划或估值。
              </p>
            </div>
            <Link to="/watchlist" className="text-xs font-medium text-ai hover:underline">
              全部自选 →
            </Link>
          </div>

          <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
            {signalCards.map((card) => (
              <button
                key={card.code}
                type="button"
                onClick={() => navigate(`/watchlist?signal=${card.code}`)}
                className="flex items-center justify-between rounded-lg border border-line bg-surface px-3 py-2 text-left transition hover:border-ai/40"
              >
                <span className="text-xs text-fg-muted">{card.label}</span>
                <span className={`num text-sm font-bold ${card.toneClass}`}>
                  {stocksQuery.isLoading ? '—' : card.count}
                </span>
              </button>
            ))}
          </div>

          {stocksQuery.isLoading && <ListSkeleton rows={3} />}
          {stocksQuery.isError && (
            <ErrorState error={stocksQuery.error} compact onRetry={() => void stocksQuery.refetch()} title="自选信号读取失败" />
          )}
          {!stocksQuery.isLoading && !stocksQuery.isError && triggeredStocks.length === 0 && (
            <div className="rounded-xl border border-dashed border-line bg-surface/50 px-4 py-6 text-center text-xs text-fg-muted">
              今日暂无触及或接近买卖档的标的，继续保持纪律观察。
            </div>
          )}
          {!stocksQuery.isLoading && !stocksQuery.isError && triggeredStocks.length > 0 && (
            <div className="overflow-x-auto rounded-xl border border-line">
              <table className="w-full text-left text-xs">
                <thead className="border-b border-line bg-surface text-[11px] text-fg-muted">
                  <tr>
                    <th className="px-3 py-2">标的</th>
                    <th className="px-3 py-2 text-right">现价</th>
                    <th className="px-3 py-2">信号与目标档位</th>
                    <th className="px-3 py-2 text-right">距目标</th>
                    <th className="px-3 py-2 text-right">快捷操作</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-line/60">
                  {triggeredStocks.slice(0, 6).map((stock) => {
                    const isBuy = stock.decision?.zone === 'BUY_TRIGGERED'
                    const isSell = stock.decision?.zone === 'SELL_TRIGGERED'
                    const tone = isBuy ? 'bg-down/15 text-down' : isSell ? 'bg-up/15 text-up' : 'bg-warning/15 text-warning'
                    return (
                      <tr key={stock.id} className="hover:bg-surface/50">
                        <td className="px-3 py-2.5">
                          <Link to={`/watchlist?stockId=${stock.id}`} className="font-semibold text-fg hover:text-ai">
                            {stock.name}
                          </Link>
                          <div className="num text-[11px] text-fg-muted">
                            {stock.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(stock.secid)}
                          </div>
                        </td>
                        <td className="num px-3 py-2.5 text-right font-semibold text-fg whitespace-nowrap">
                          {stock.quote?.last != null ? formatMoney(stock.quote.last, stock.currency) : '—'}
                        </td>
                        <td className="px-3 py-2.5">
                          <span className={`pill ${tone}`}>{stock.decision?.label ?? '观察中'}</span>
                          {stock.decision?.nextPrice != null && (
                            <span className="num ml-1.5 text-[11px] text-fg-muted">
                              {stock.decision.nextType === 'buy' ? `买${stock.decision.nextTier ?? ''}` : `卖${stock.decision.nextTier ?? ''}`}{' '}
                              {formatNumber(stock.decision.nextPrice, 2)}
                            </span>
                          )}
                        </td>
                        <td className="num px-3 py-2.5 text-right text-fg-muted whitespace-nowrap">
                          {stock.decision?.distancePct != null ? `${stock.decision.distancePct > 0 ? '+' : ''}${stock.decision.distancePct.toFixed(2)}%` : '—'}
                        </td>
                        <td className="px-3 py-2.5 text-right whitespace-nowrap">
                          <div className="inline-flex items-center gap-2">
                            <Link to={`/watchlist?stockId=${stock.id}`} className="font-medium text-ai hover:underline">
                              看计划
                            </Link>
                            <Link to={`/valuation?stocks=${stock.id}`} className="text-fg-muted hover:text-fg hover:underline">
                              估值
                            </Link>
                          </div>
                        </td>
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
          )}
        </section>

        <section className="card min-w-0">
          <SectionHeader title="双币种持仓概览" to="/portfolio" linkLabel="持仓账本" />
          {summaryQuery.isLoading && <ListSkeleton rows={2} />}
          {summaryQuery.isError && (
            <ErrorState error={summaryQuery.error} compact onRetry={() => void summaryQuery.refetch()} />
          )}
          {!summaryQuery.isLoading && !summaryQuery.isError && visibleAccounts.length === 0 && (
            <EmptyState
              title="尚未记录持仓或现金"
              description="录入期初建仓与现金后，这里会按币种展示市值与仓位结构。"
              action={
                <Link className="btn-ghost" to="/portfolio">
                  去记录
                </Link>
              }
              compact
            />
          )}
          <div className="space-y-3">
            {visibleAccounts.map((account) => {
              const total = account.totalAssets ?? account.cash + (account.marketValue ?? 0)
              const mkt = account.marketValue ?? 0
              const equityPct = total > 0 ? Math.min(100, Math.max(0, Math.round((mkt / total) * 100))) : 0
              return (
                <div key={account.currency} className="rounded-lg border border-line bg-surface p-3">
                  <div className="flex items-center justify-between">
                    <span className="text-xs font-semibold text-fg">
                      {CURRENCY_LABELS[account.currency] ?? account.currency}
                    </span>
                    <span className="num text-xs font-bold text-fg">
                      {account.quoteMissing ? '行情缺失' : formatMoney(account.totalAssets, account.currency)}
                    </span>
                  </div>
                  {!account.quoteMissing && total > 0 && (
                    <div className="mt-2 space-y-1">
                      <div className="flex justify-between text-xs text-fg-muted">
                        <span>股票仓位 {equityPct}%</span>
                        <span>现金 {100 - equityPct}%</span>
                      </div>
                      <div className="h-1.5 overflow-hidden rounded-full bg-line">
                        <div className="h-full rounded-full bg-primary" style={{ width: `${equityPct}%` }} />
                      </div>
                    </div>
                  )}
                  <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-fg-muted">
                    <span>现金 {formatMoney(account.cash, account.currency)}</span>
                    <span>
                      浮盈{' '}
                      <strong className={`num font-medium ${trendClass(account.unrealizedPnl)}`}>
                        {formatMoney(account.unrealizedPnl, account.currency)}
                      </strong>
                    </span>
                    <span>
                      年化收益率{' '}
                      <strong className={`num font-medium ${trendClass(account.xirr)}`}>
                        {formatPct(account.xirr)}
                      </strong>
                    </span>
                  </div>
                </div>
              )
            })}
          </div>
        </section>
      </div>

      <OnboardingTip completedAll={completedAll} />

      {error !== null && (
        <div className="flex items-center justify-between rounded-control border border-danger/30 bg-danger/10 px-4 py-2 text-sm text-danger">
          <span>{error}</span>
          <button type="button" className="text-xs underline" onClick={() => setError(null)}>
            关闭
          </button>
        </div>
      )}

      <div className="grid min-w-0 gap-6 xl:grid-cols-3">
        <div className="min-w-0 space-y-6 xl:col-span-2">
          <section className="card">
            <SectionHeader
              title="进行中任务"
              meta={<span className="pill bg-info/15 text-info">{activeTasks.length}</span>}
              to="/tasks"
              linkLabel="任务中心"
            />
            {tasksQuery.isLoading && <ListSkeleton rows={2} />}
            {tasksQuery.isError && (
              <ErrorState error={tasksQuery.error} compact onRetry={() => void tasksQuery.refetch()} />
            )}
            {!tasksQuery.isLoading && !tasksQuery.isError && activeTasks.length === 0 && (
              <EmptyState
                title="暂无进行中的任务"
                description="去 AI 估值或深度研报发起任务，进度与退款状态会在这里实时同步。"
                action={
                  <Link className="btn-primary" to="/valuation">
                    开始估值
                  </Link>
                }
                compact
              />
            )}
            <div className="space-y-2">
              {activeTasks.slice(0, 4).map((task) => (
                <Link
                  key={task.id}
                  to={`/tasks?taskId=${encodeURIComponent(task.id)}`}
                  className="block rounded-lg border border-line bg-surface px-3.5 py-3 transition hover:border-ai/40"
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex min-w-0 items-center gap-2">
                      <span className="pill bg-panel text-fg-muted">{task.kind}</span>
                      <span className="truncate text-sm font-semibold text-fg">{taskTypeLabel(task.type)}</span>
                      <span className={`pill ring-1 ${taskStatusTone(task.status)}`}>
                        {taskStatusLabel(task.status)}
                      </span>
                    </div>
                    <span className="num text-xs text-fg-muted">
                      {task.progressCurrent}/{task.progressTotal || '—'}
                    </span>
                  </div>
                  <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-line">
                    <div className="h-full rounded-full bg-info" style={{ width: `${progressOf(task)}%` }} />
                  </div>
                  <div className="mt-1.5 flex items-center justify-between gap-2 text-xs text-fg-muted">
                    <span className="truncate">{task.progressText ?? '等待上游进度'}</span>
                    <span className="shrink-0">{formatDateTime(task.createdAt)}</span>
                  </div>
                </Link>
              ))}
            </div>
          </section>

          <section className="card">
            <SectionHeader title="最近成果" to="/research/library" linkLabel="成果库" />
            {libraryQuery.isLoading && <ListSkeleton rows={3} />}
            {libraryQuery.isError && (
              <ErrorState error={libraryQuery.error} compact onRetry={() => void libraryQuery.refetch()} />
            )}
            {!libraryQuery.isLoading && !libraryQuery.isError && recentResults.length === 0 && (
              <EmptyState
                title="还没有成果"
                description="完成一次估值或研报后会自动归档到这里。"
                action={
                  <Link className="btn-ghost" to="/valuation">
                    去估值
                  </Link>
                }
                compact
              />
            )}
            <div className="divide-y divide-line">
              {recentResults.map((item) => {
                const formatted = formatResearchTitle(
                  item.title,
                  item.market,
                  item.secid,
                  stockNameByKey.get(`${item.market}:${item.secid}`),
                  item.createdAt,
                )
                return (
                <button
                  key={item.id}
                  type="button"
                  className="flex w-full items-center justify-between gap-3 py-2.5 text-left transition hover:bg-surface/60"
                  onClick={() => openResult(item)}
                >
                  <div className="min-w-0">
                    <div className="flex min-w-0 items-center gap-1.5">
                      {formatted.isExample && <ExampleBadge />}
                      <span className="truncate text-sm font-semibold text-fg">{formatted.text}</span>
                    </div>
                    <div className="mt-0.5 flex flex-wrap items-center gap-2 text-xs text-fg-muted">
                      <span className="num">
                        {item.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(item.secid)}
                      </span>
                      <span>{formatDateTime(item.createdAt)}</span>
                    </div>
                  </div>
                  <span className="pill shrink-0 border border-line bg-surface text-fg-muted">
                    {RESEARCH_SOURCE_LABELS[item.sourceType] ?? item.sourceType}
                  </span>
                </button>
                )
              })}
            </div>
          </section>
        </div>

        <div className="min-w-0 space-y-6">
          <section className="card">
            <SectionHeader
              title="今日提醒"
              meta={
                unreadCount > 0 ? (
                  <span className="pill bg-up/15 text-up">{unreadCount} 未读</span>
                ) : undefined
              }
              to="/watchlist"
              linkLabel="自选"
            />
            {unreadAlerts.length > 0 && (
              <button
                type="button"
                className="mb-2 text-xs font-medium text-ai hover:underline"
                onClick={() => void markAllRead()}
              >
                全部标为已读
              </button>
            )}
            {inboxQuery.isLoading && <ListSkeleton rows={2} />}
            {inboxQuery.isError && (
              <ErrorState error={inboxQuery.error} compact onRetry={() => void inboxQuery.refetch()} />
            )}
            {!inboxQuery.isLoading && !inboxQuery.isError && unreadAlerts.length === 0 && (
              <EmptyState title="暂无未读提醒" description="档位触发与财报复核提醒会出现在这里。" compact />
            )}
            <div className="space-y-2">
              {sortedAlerts.map((alert) => {
                const titleParts = stripExamplePrefix(alert.title)
                return (
                  <button
                    key={alert.id}
                    type="button"
                    className="w-full rounded-lg border border-line bg-surface px-3 py-2.5 text-left transition hover:border-ai/40"
                    onClick={() => void openAlert(alert)}
                  >
                    <div className="flex items-center gap-1.5">
                      {titleParts.isExample && <ExampleBadge />}
                      <span className="truncate text-xs font-semibold text-fg">{titleParts.text}</span>
                    </div>
                    <div className="mt-0.5 truncate text-xs text-fg-muted">
                      {alert.stockName} · {alert.summary ?? '查看详情'}
                    </div>
                    <div className="mt-0.5 text-xs text-fg-muted">{formatDateTime(alert.createdAt)}</div>
                  </button>
                )
              })}
            </div>
          </section>

          {!completedAll && (
            <section className="card">
            <div className="flex items-center justify-between gap-2">
              <div className="flex items-center gap-2">
                <h2 className="text-base font-bold text-fg">上手清单</h2>
                <span className="pill bg-down/15 text-down">
                  {completed}/{steps.length}
                </span>
              </div>
              <button
                type="button"
                onClick={() => setChecklistOverride(!checklistOpen)}
                className="text-xs font-medium text-fg-muted hover:text-fg"
              >
                {checklistOpen ? '收起' : '展开'}
              </button>
            </div>
            <div className="mt-2.5 h-1.5 overflow-hidden rounded-full bg-line">
              <div
                className="h-full rounded-full bg-down transition-all"
                style={{ width: `${(completed / steps.length) * 100}%` }}
              />
            </div>
            {checklistOpen && (
              <div className="mt-3 space-y-2">
                {steps.map((step) => (
                  <Link
                    key={step.key}
                    to={step.to}
                    className={`flex items-start gap-2.5 rounded-lg border px-3 py-2.5 transition ${
                      step.done
                        ? 'border-down/25 bg-down/5'
                        : 'border-line bg-surface hover:border-ai/40'
                    }`}
                  >
                    <span
                      className={`mt-0.5 flex h-4 w-4 shrink-0 items-center justify-center rounded-full border text-xs font-bold ${
                        step.done
                          ? 'border-down bg-down/15 text-down'
                          : 'border-fg-muted/40 text-transparent'
                      }`}
                    >
                      {step.done ? '✓' : ''}
                    </span>
                    <span className="min-w-0">
                      <span className={`block text-xs font-semibold ${step.done ? 'text-fg-muted line-through' : 'text-fg'}`}>
                        {step.title}
                      </span>
                      <span className="mt-0.5 block text-xs leading-relaxed text-fg-muted">{step.description}</span>
                    </span>
                  </Link>
                ))}
              </div>
            )}
          </section>
          )}
        </div>
      </div>
    </div>
  )
}
