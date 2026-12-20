import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useState, type ReactNode } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type { AlertItem, ResearchLibraryItem, TaskCenterItem } from '../api/types'
import { useAuth } from '../auth/AuthContext'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import OnboardingTip from '../components/OnboardingTip'
import PageHeader from '../components/PageHeader'
import Skeleton from '../components/Skeleton'
import { useToast } from '../components/Toast'
import { errorText } from '../lib/errors'
import { formatDateTime, formatMoney, formatNumber, formatPct } from '../lib/format'
import { RESEARCH_SOURCE_LABELS } from '../lib/research'
import { displayStockCode } from '../lib/stockCode'
import { countWatchlistSignals, type WatchlistSignal } from '../lib/signals'
import { ACTIVE_TASK_STATUSES, taskStatusLabel, taskStatusTone, taskTypeLabel } from '../lib/tasks'
import { useDocumentVisible } from '../lib/visibility'

interface HeroEntry {
  to: string
  label: string
  hint: string
  badge: string
}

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
  const defaultAiSource = useDefaultAiSource()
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
  const checklistOpen = checklistOverride ?? completed < steps.length

  const heroEntries: HeroEntry[] = [
    {
      to: '/valuation',
      label: '发起 AI 估值',
      hint: '选股 → 并行/工具取证 → 三情景与只读参考档位',
      badge: defaultAiSource === 'BYOK' ? '免扣积分' : '实时算分',
    },
    {
      to: '/research',
      label: '多角色深度研报',
      hint: '财务 · 风险 · 估值并行取证 + 仲裁校验引用',
      badge: '证据溯源',
    },
    {
      to: '/research/ask',
      label: '问段永平',
      hint: '绑定自选公司即时提问，回答附可点击原文切片',
      badge: '流式对话',
    },
    {
      to: '/research?tab=discovery',
      label: '主题发现机会',
      hint: '输入主题或产业链方向，筛选可追踪的 A/H 候选',
      badge: '候选筛选',
    },
  ]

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
    <div className="min-w-0 space-y-6 overflow-x-hidden">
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
      />

      {/* 暖色 AI 投研主视觉区 */}
      <section className="sb-hero grid items-center gap-6 p-5 lg:grid-cols-2 lg:p-6">
        <div className="space-y-3">
          <span className="inline-flex items-center rounded-full border border-ai-border bg-panel px-2.5 py-0.5 text-xs font-semibold text-ai">
            AI 投研工作台 · 证据可追溯
          </span>
          <h2 className="text-xl font-bold leading-snug text-fg lg:text-2xl">
            两阶段确定性估值 × 多 Agent 研报
          </h2>
          <p className="max-w-md text-xs leading-relaxed text-fg-muted">
            所有 AI 结论严格基于财报、公告与联网检索证据，并由服务端精确复算验证；参考档位始终只读，不会自动改写您的自选执行计划。
          </p>
          <div className="flex flex-wrap gap-2 pt-1">
            <Link to="/valuation" className="btn-primary">
              发起 AI 估值
            </Link>
            <Link to="/research/library" className="btn-ghost">
              查看成果库 ({library.length})
            </Link>
          </div>
        </div>

        <div className="divide-y divide-line rounded-card border border-line bg-panel p-2 shadow-card">
          {heroEntries.map((entry) => (
            <Link
              key={entry.to}
              to={entry.to}
              className="flex items-center justify-between gap-3 rounded-lg p-3 transition hover:bg-surface"
            >
              <div className="min-w-0">
                <div className="text-sm font-semibold text-fg">{entry.label}</div>
                <div className="mt-0.5 truncate text-xs text-fg-muted">{entry.hint}</div>
              </div>
              <span className="shrink-0 rounded bg-ai-bg px-2 py-0.5 text-xs font-medium text-ai">
                {entry.badge}
              </span>
            </Link>
          ))}
        </div>
      </section>

      {/* 4 格可点击自选决策信号 */}
      <section className="space-y-2.5">
        <div className="flex items-center justify-between">
          <h2 className="text-sm font-bold text-fg">自选执行信号</h2>
          <Link to="/watchlist" className="text-xs font-medium text-ai hover:underline">
            进入自选与计划 →
          </Link>
        </div>
        <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
          {signalCards.map((card) => (
            <button
              key={card.code}
              type="button"
              onClick={() => navigate(`/watchlist?signal=${card.code}`)}
              className="card p-4 text-left transition hover:border-ai/40 hover:bg-surface/60"
            >
              <div className="flex items-center justify-between text-xs text-fg-muted">
                <span>{card.label}</span>
                <span aria-hidden="true">→</span>
              </div>
              <div className="mt-1.5 flex items-baseline gap-1.5">
                <span className={`num text-2xl font-bold ${card.toneClass}`}>
                  {stocksQuery.isLoading ? '—' : card.count}
                </span>
                <span className="text-xs text-fg-muted">只</span>
              </div>
              <div className="mt-1 text-xs text-fg-muted">{card.hint}</div>
            </button>
          ))}
        </div>
      </section>

      <OnboardingTip />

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
                description="完成一次估值或研报后会自动归档到这里，估值以只读视图展示。"
                action={
                  <Link className="btn-ghost" to="/valuation">
                    去估值
                  </Link>
                }
                compact
              />
            )}
            <div className="divide-y divide-line">
              {recentResults.map((item) => (
                <button
                  key={item.id}
                  type="button"
                  className="flex w-full items-center justify-between gap-3 py-2.5 text-left transition hover:bg-surface/60"
                  onClick={() => openResult(item)}
                >
                  <div className="min-w-0">
                    <div className="truncate text-sm font-semibold text-fg">{item.title}</div>
                    <div className="mt-0.5 flex flex-wrap items-center gap-2 text-xs text-fg-muted">
                      <span className="num">
                        {item.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(item.secid)}
                      </span>
                      <span>{formatDateTime(item.createdAt)}</span>
                      {item.readOnly && <span>只读估值视图</span>}
                    </div>
                  </div>
                  <span className="pill shrink-0 border border-line bg-surface text-fg-muted">
                    {RESEARCH_SOURCE_LABELS[item.sourceType] ?? item.sourceType}
                  </span>
                </button>
              ))}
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
              {unreadAlerts.map((alert) => (
                <button
                  key={alert.id}
                  type="button"
                  className="w-full rounded-lg border border-line bg-surface px-3 py-2.5 text-left transition hover:border-ai/40"
                  onClick={() => void openAlert(alert)}
                >
                  <div className="truncate text-xs font-semibold text-fg">{alert.title}</div>
                  <div className="mt-0.5 truncate text-xs text-fg-muted">
                    {alert.stockName} · {alert.summary ?? '查看详情'}
                  </div>
                  <div className="mt-0.5 text-xs text-fg-muted">{formatDateTime(alert.createdAt)}</div>
                </button>
              ))}
            </div>
          </section>

          <section className="card">
            <SectionHeader title="双币种持仓摘要" to="/portfolio" linkLabel="持仓账本" />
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
                      <span>浮盈 {formatMoney(account.unrealizedPnl, account.currency)}</span>
                      <span>XIRR {formatPct(account.xirr)}</span>
                    </div>
                  </div>
                )
              })}
            </div>
          </section>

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
        </div>
      </div>
    </div>
  )
}
