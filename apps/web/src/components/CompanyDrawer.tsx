import { useQuery } from '@tanstack/react-query'
import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import type { FundamentalSummaryLine, Market, ResearchLibraryItem } from '../api/types'
import {
  EMPTY,
  formatCompactMoney,
  formatDateTime,
  formatMoney,
  formatMoneyPrice,
  formatNumber,
  formatPct,
  formatSignedPct,
} from '../lib/format'
import { ExampleBadge } from './StatusPill'
import { isExampleRecord, stripExamplePrefix } from '../lib/demo'
import { evidenceSourceLabel, formatPageSection } from '../lib/evidenceLabels'
import { displayStockCode, publicSourceLabel, reportPeriodLabel, uncertaintyLabel } from '../lib/stockCode'
import { FRESHNESS_CLASS, FRESHNESS_LABEL } from '../lib/rag'
import { formatLibrarySummary, formatResearchTitle, RESEARCH_SOURCE_LABELS } from '../lib/research'
import EmptyState from './EmptyState'
import ErrorState from './ErrorState'
import { SkeletonText } from './Skeleton'

export interface CompanyTarget {
  market: Market
  secid: string
  name: string
  /** 已知自选行 id 时直接传，省一次自选查找；从估值/成果库打开通常未知。 */
  stockId?: number | null
}

interface CompanyDrawerApi {
  openCompany: (target: CompanyTarget) => void
  closeCompany: () => void
}

const CompanyDrawerContext = createContext<CompanyDrawerApi | null>(null)

export function useCompanyDrawer(): CompanyDrawerApi {
  const context = useContext(CompanyDrawerContext)
  if (context === null) {
    throw new Error('useCompanyDrawer must be used inside CompanyDrawerProvider')
  }
  return context
}

/**
 * 公司上下文抽屉（N-01）：任意列表点股票名即可打开，背景页面不卸载。
 * 打开时锁定 body 滚动，关闭后恢复原滚动位置；Esc 与遮罩都可关闭。
 */
export function CompanyDrawerProvider({ children }: { children: ReactNode }) {
  const [target, setTarget] = useState<CompanyTarget | null>(null)
  const scrollRef = useRef(0)
  const wasOpen = useRef(false)

  const openCompany = useCallback((next: CompanyTarget) => {
    if (target === null) {
      scrollRef.current = window.scrollY
    }
    setTarget(next)
  }, [target])

  const closeCompany = useCallback(() => setTarget(null), [])
  const switchTarget = useCallback((next: CompanyTarget) => setTarget(next), [])

  useEffect(() => {
    if (target === null) {
      return
    }
    wasOpen.current = true
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        closeCompany()
      }
    }
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = previousOverflow
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [target, closeCompany])

  useEffect(() => {
    if (target !== null || !wasOpen.current) {
      return
    }
    wasOpen.current = false
    window.scrollTo({ top: scrollRef.current })
  }, [target])

  const apiValue = useMemo<CompanyDrawerApi>(
    () => ({ openCompany, closeCompany }),
    [openCompany, closeCompany],
  )

  return (
    <CompanyDrawerContext.Provider value={apiValue}>
      {children}
      {target !== null && (
        <CompanyDrawerPanel
          key={`${target.market}:${target.secid}`}
          target={target}
          onClose={closeCompany}
          onSwitch={switchTarget}
        />
      )}
    </CompanyDrawerContext.Provider>
  )
}

const FUNDAMENTAL_STATUS_LABELS: Record<string, string> = {
  OK: '快照就绪',
  MISSING: '暂无报告期',
  DOWN: '上游不可用',
}

function Section({ title, meta, children }: { title: string; meta?: ReactNode; children: ReactNode }) {
  return (
    <section className="rounded-xl border border-line bg-panel/40 p-3">
      <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
        <h3 className="text-[11px] font-bold uppercase tracking-wider text-slate-400">{title}</h3>
        {meta}
      </div>
      {children}
    </section>
  )
}

function summaryValue(line: FundamentalSummaryLine): string {
  if (line.value === null) {
    return EMPTY
  }
  if (line.unit === '%') {
    return `${formatNumber(line.value)}%`
  }
  const numeric = Number(line.value)
  if ((line.unit === 'CNY' || line.unit === 'HKD' || line.unit === 'USD') && Number.isFinite(numeric)) {
    return formatCompactMoney(numeric, line.unit, 2)
  }
  return `${formatNumber(line.value)}${line.unit ?? ''}`
}

/** 悬停提示保留原始精度金额，缩写只影响展示。 */
function summaryTitle(line: FundamentalSummaryLine): string | undefined {
  if (line.value === null) {
    return undefined
  }
  if (line.unit === '%') {
    return `${line.value}%`
  }
  return `${line.unit ?? ''} ${line.value}`.trim()
}

function CompanyDrawerPanel({
  target,
  onClose,
  onSwitch,
}: {
  target: CompanyTarget
  onClose: () => void
  onSwitch: (next: CompanyTarget) => void
}) {
  const navigate = useNavigate()
  const location = useLocation()
  const closeRef = useRef<HTMLButtonElement | null>(null)
  useEffect(() => {
    closeRef.current?.focus()
  }, [])

  const lookupQuery = useQuery({
    queryKey: ['company-stocks'],
    queryFn: () => api.stocks.list({}),
    enabled: target.stockId == null,
    retry: false,
    staleTime: 60_000,
  })
  const matched = target.stockId == null
    ? lookupQuery.data?.find((stock) => stock.market === target.market && stock.secid === target.secid) ?? null
    : null
  const stockId = target.stockId ?? matched?.id ?? null
  const displayName = matched?.name ?? target.name
  const marketLabel = target.market === 'A_SHARE' ? 'A 股' : '港股'

  // 在自选页内通过抽屉切换 A/H 股时，同步 URL 的 stockId，让背景高亮与 K 线实体保持一致。
  useEffect(() => {
    if (location.pathname !== '/watchlist' || stockId === null) {
      return
    }
    const params = new URLSearchParams(location.search)
    const currentId = Number(params.get('stockId') ?? '0')
    if (currentId !== stockId) {
      params.set('stockId', String(stockId))
      navigate(`/watchlist?${params.toString()}`, { replace: true })
    }
  }, [location.pathname, location.search, stockId, navigate])

  const fundamentalsQuery = useQuery({
    queryKey: ['company-fundamentals', stockId],
    queryFn: () => api.company.fundamentals(stockId!),
    enabled: stockId !== null,
  })
  const premiumQuery = useQuery({
    queryKey: ['company-ah-premium', target.market, target.secid],
    queryFn: () => api.quotes.ahPremium(target.market, target.secid),
  })
  const valuationsQuery = useQuery({
    queryKey: ['valuations', target.market, target.secid],
    queryFn: () => api.valuations.list(target.market, target.secid),
  })
  const researchQuery = useQuery({
    queryKey: ['company-research', target.market, target.secid],
    queryFn: () => api.researchLibrary.list({ market: target.market, secid: target.secid }),
  })

  const [evidenceDraft, setEvidenceDraft] = useState('经营 财务 风险')
  const [evidenceQueryText, setEvidenceQueryText] = useState('经营 财务 风险')
  const evidenceQuery = useQuery({
    queryKey: ['company-evidence', target.market, target.secid, evidenceQueryText],
    queryFn: () => api.rag.search(evidenceQueryText, target.market, target.secid, 5),
    retry: false,
  })

  const fundamentals = fundamentalsQuery.data
  const tradingCurrency = fundamentals?.currency ?? (target.market === 'A_SHARE' ? 'CNY' : 'HKD')
  const reportCurrency = fundamentals?.latest?.currency ?? tradingCurrency
  const currencyDiffers =
    fundamentals?.latest?.currency != null && reportCurrency !== tradingCurrency
  const premium = premiumQuery.data
  const valuations = valuationsQuery.data ?? []
  const reports = (researchQuery.data ?? [])
    .filter((item) => item.sourceType !== 'VALUATION')
    .slice(0, 5)
  const reportTitleCounts = useMemo(() => {
    const counts = new Map<string, number>()
    for (const item of reports) {
      const normalized = formatResearchTitle(item.title, item.market, item.secid, displayName, item.createdAt).text
      counts.set(normalized, (counts.get(normalized) ?? 0) + 1)
    }
    return counts
  }, [reports, displayName])
  const evidenceItems = evidenceQuery.data?.items ?? []

  const goWatchlist = () => {
    onClose()
    navigate('/watchlist')
  }
  const goValuation = () => {
    onClose()
    navigate('/valuation')
  }
  const openValuation = (id: number) => {
    onClose()
    navigate(`/research/library?valuationId=${id}`)
  }
  const openReport = (item: ResearchLibraryItem) => {
    onClose()
    if (item.reportId !== null) {
      navigate(`/research/library?reportId=${item.reportId}`)
      return
    }
    navigate(`/research/library?sourceType=${item.sourceType}`)
  }
  const switchTo = (market: Market | null, secid: string | null, name: string | null) => {
    if (market === null || secid === null) {
      return
    }
    onSwitch({ market, secid, name: name ?? displayName })
  }
  const canJump = stockId !== null

  return (
    <div
      className="fixed inset-0 z-50"
      role="dialog"
      aria-modal="true"
      aria-label={`${displayName} 公司上下文`}
    >
      <div className="absolute inset-0 bg-black/60 backdrop-blur-sm" onClick={onClose} />
      <aside className="absolute right-0 top-0 flex h-full w-full animate-drawer-in flex-col border-l border-line bg-panel shadow-pop sm:max-w-[560px]">
        <div className="shrink-0 border-b border-line bg-panel/95 px-4 py-3 backdrop-blur">
          <div className="flex items-start justify-between gap-3">
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-2">
                <h2 className="truncate text-base font-bold text-fg">{displayName}</h2>
                <span className={`pill ${target.market === 'A_SHARE' ? 'bg-info/15 text-info' : 'bg-ai-bg text-ai'}`}>
                  {marketLabel}
                </span>
                <span className="pill bg-surface text-fg-muted">
                  交易币种 {tradingCurrency}
                </span>
                {target.stockId == null && lookupQuery.isSuccess && stockId === null && (
                  <span className="pill bg-warning/15 text-warning">对照视图 · 未加自选</span>
                )}
              </div>
              <div className="mt-1 font-mono text-[11px] text-fg-muted">
                {marketLabel} · {displayStockCode(target.secid)} · 只读上下文
              </div>
            </div>
            <button
              ref={closeRef}
              className="shrink-0 rounded-lg border border-line px-2 py-1 text-sm text-fg-muted transition hover:border-ai-border hover:text-fg"
              onClick={onClose}
              aria-label="关闭公司上下文"
            >
              ×
            </button>
          </div>
          <div className="mt-3 flex flex-wrap items-center gap-2">
            <button
              className="btn-ghost !px-2.5 !py-1 !text-xs"
              disabled={!canJump}
              title={canJump ? '跳到自选页的价格档位' : '未加入自选，暂不能跳转档位'}
              onClick={() => {
                if (stockId === null) return
                onClose()
                navigate(`/watchlist?stockId=${stockId}&panel=levels`)
              }}
            >
              价格档位
            </button>
            <button
              className="btn-ghost !px-2.5 !py-1 !text-xs"
              disabled={!canJump}
              title={canJump ? '跳到自选页的 K 线图' : '未加入自选，暂不能跳转 K 线'}
              onClick={() => {
                if (stockId === null) return
                onClose()
                navigate(`/watchlist?stockId=${stockId}&panel=kline`)
              }}
            >
              K 线
            </button>
            {!canJump && lookupQuery.isError && (
              <button className="text-[10px] text-brand hover:text-white" onClick={() => void lookupQuery.refetch()}>
                自选查找失败，重试
              </button>
            )}
            {!canJump && lookupQuery.isSuccess && (
              <span className="text-[10px] text-slate-500">未加入自选：财报快照与档位跳转需先添加</span>
            )}
          </div>
        </div>

        <div className="flex-1 space-y-3 overflow-y-auto overscroll-contain px-4 py-3">
          <Section
            title="公司概况"
            meta={
              fundamentals !== undefined ? (
                <span className="text-[10px] text-slate-500">
                  {FUNDAMENTAL_STATUS_LABELS[fundamentals.status] ?? fundamentals.status}
                  {fundamentals.stale ? ' · 缓存略旧' : ''}
                </span>
              ) : undefined
            }
          >
            {target.stockId == null && lookupQuery.isPending && <SkeletonText lines={4} />}
            {target.stockId == null && lookupQuery.isError && (
              <ErrorState error={lookupQuery.error} compact onRetry={() => void lookupQuery.refetch()} title="自选查找失败" />
            )}
            {!lookupQuery.isPending && !lookupQuery.isError && stockId === null && (
              <EmptyState
                compact
                title="未加入自选"
                description="财报快照与价格档位按自选行的 user_id 校验；加入自选后即可在此查看经营数据。"
                action={
                  <button className="btn-ghost !px-3 !py-1 !text-xs" onClick={goWatchlist}>
                    去自选添加
                  </button>
                }
              />
            )}
            {stockId !== null && fundamentalsQuery.isPending && <SkeletonText lines={4} />}
            {stockId !== null && fundamentalsQuery.isError && (
              <ErrorState
                error={fundamentalsQuery.error}
                compact
                title="财报快照读取失败"
                onRetry={() => void fundamentalsQuery.refetch()}
              />
            )}
            {fundamentals !== undefined && (
              <div className="space-y-2">
                <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-slate-500">
                  <span>最新报告期 {fundamentals.latest?.reportDate ?? EMPTY}</span>
                  <span>{reportPeriodLabel(fundamentals.latest?.reportType)}</span>
                  <span>财报币种 {reportCurrency}</span>
                  {currencyDiffers && (
                    <span className="pill bg-info/15 text-info">
                      财报 {reportCurrency} · 交易 {tradingCurrency}
                    </span>
                  )}
                  {fundamentals.stale && <span className="text-amber-300">刷新失败，展示缓存</span>}
                </div>
                {fundamentals.summary.length > 0 ? (
                  <div className="grid grid-cols-2 gap-2">
                    {fundamentals.summary.map((line) => (
                      <div key={line.key} className="rounded-lg border border-line bg-ink/40 px-2 py-1.5">
                        <div className="flex items-center justify-between gap-1 text-[10px] text-slate-500">
                          <span>{line.label}</span>
                          {currencyDiffers && (line.unit === 'CNY' || line.unit === 'HKD' || line.unit === 'USD') && (
                            <span className="font-mono text-[10px] text-fg-muted">{line.unit}</span>
                          )}
                        </div>
                        <div className="num mt-0.5 truncate text-sm text-white" title={summaryTitle(line)}>
                          {summaryValue(line)}
                        </div>
                        <div className="text-[10px] text-slate-500">
                          {line.yoy === null ? '同比 —' : `同比 ${formatSignedPct(line.yoy)}`}
                        </div>
                      </div>
                    ))}
                  </div>
                ) : (
                  <div className="rounded-lg border border-amber-500/25 bg-amber-500/[0.06] px-2 py-2 text-[11px] leading-relaxed text-amber-200/80">
                    上游未返回可用报告期（{FUNDAMENTAL_STATUS_LABELS[fundamentals.status] ?? fundamentals.status}）。缺失值不补零，可稍后重试。
                    <button className="ml-2 text-brand hover:text-white" onClick={() => void fundamentalsQuery.refetch()}>
                      重试
                    </button>
                  </div>
                )}
                {fundamentals.financeReview !== null && (
                  <div className="rounded-lg border border-line bg-ink/40 px-2 py-1.5 text-[11px] text-slate-400">
                    财报复核：
                    <span className={fundamentals.financeReview.needed ? 'text-amber-300' : 'text-emerald-300'}>
                      {fundamentals.financeReview.needed ? '待复核' : '无需复核'}
                    </span>
                    {fundamentals.financeReview.reportDate !== null && (
                      <span className="text-slate-500"> · 报告期 {fundamentals.financeReview.reportDate}</span>
                    )}
                    {fundamentals.financeReview.reason !== null && (
                      <div className="mt-0.5 text-[10px] leading-relaxed text-slate-500">{fundamentals.financeReview.reason}</div>
                    )}
                  </div>
                )}
                <div className="text-[10px] text-slate-500">
                  {currencyDiffers
                    ? `财报口径 ${reportCurrency}（证券交易币种 ${tradingCurrency}，未做汇率折算） · `
                    : `财报币种 ${reportCurrency} · `}
                  来源 {publicSourceLabel(fundamentals.source)} · 抓取 {formatDateTime(fundamentals.fetchedAt)} ·
                  金额按亿/万缩写，悬停看原值，缺失显示「—」
                </div>
              </div>
            )}
          </Section>

          <Section
            title="经营与证据"
            meta={<span className="text-[10px] text-slate-500">仅检索本标的已入库资料</span>}
          >
            <div className="flex gap-2">
              <input
                className="input !py-1 !text-xs"
                value={evidenceDraft}
                placeholder="在本公司已入库资料中检索"
                onChange={(event) => setEvidenceDraft(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') {
                    event.preventDefault()
                    setEvidenceQueryText(evidenceDraft.trim() === '' ? '经营 财务' : evidenceDraft.trim())
                  }
                }}
              />
              <button
                className="btn-ghost shrink-0 !px-2.5 !py-1 !text-xs"
                disabled={evidenceQuery.isFetching}
                onClick={() => setEvidenceQueryText(evidenceDraft.trim() === '' ? '经营 财务' : evidenceDraft.trim())}
              >
                {evidenceQuery.isFetching ? '检索中…' : '检索'}
              </button>
            </div>
            <div className="mt-2 space-y-2">
              {evidenceQuery.isPending && <SkeletonText lines={3} />}
              {evidenceQuery.isError && (
                <ErrorState error={evidenceQuery.error} compact title="证据检索失败" onRetry={() => void evidenceQuery.refetch()} />
              )}
              {evidenceQuery.isSuccess && evidenceItems.length === 0 && (
                <EmptyState
                  compact
                  title="没有命中证据"
                  description="该公司尚未入库相关公告/研报，或检索词与资料不匹配。"
                  action={
                    <button
                      className="btn-ghost !px-3 !py-1 !text-xs"
                      onClick={() => {
                        onClose()
                        navigate('/research')
                      }}
                    >
                      去上传资料
                    </button>
                  }
                />
              )}
              {evidenceItems.map((hit) => {
                const isExample = isExampleRecord({
                  title: hit.documentTitle,
                  content: hit.content,
                  fileName: hit.fileName,
                })
                const cleanContent = stripExamplePrefix(hit.content).text
                const docLabel = hit.documentTitle || hit.fileName || evidenceSourceLabel(hit.sourceType)
                const pageSection = formatPageSection(hit.pageNo, hit.sectionPath)
                return (
                  <div key={hit.chunkUid} className="rounded-lg border border-line bg-ink/40 px-2.5 py-2">
                    <div className="flex items-center justify-between gap-2 text-[11px]">
                      <div className="flex min-w-0 items-center gap-1.5">
                        {isExample && <ExampleBadge />}
                        <span className="truncate font-medium text-fg">{docLabel}</span>
                      </div>
                      {hit.asOf !== null && <span className="shrink-0 text-[10px] text-fg-muted">{hit.asOf}</span>}
                    </div>
                    <p className="mt-1 line-clamp-3 text-[11px] leading-relaxed text-slate-300">{cleanContent}</p>
                    <div className="mt-1.5 flex flex-wrap items-center gap-1.5 text-[10px] text-slate-500">
                      <span className={`pill ${FRESHNESS_CLASS[hit.freshness]}`}>
                        {FRESHNESS_LABEL[hit.freshness]}
                      </span>
                      {hit.sourceType !== null && <span>{evidenceSourceLabel(hit.sourceType)}</span>}
                      <span>· {pageSection}</span>
                      {hit.isTable === true ? <span>· 表格</span> : ''}
                      {!isExample && hit.conflictMetrics.length > 0 && (
                        <span className="pill bg-amber-500/15 text-amber-300">
                          冲突 {hit.conflictMetrics.join('/')}
                        </span>
                      )}
                    </div>
                    <details className="mt-1.5 text-[10px] text-slate-500">
                      <summary className="cursor-pointer select-none hover:text-slate-300">技术详情</summary>
                      <div className="mt-1 space-y-0.5 rounded bg-ink/50 px-2 py-1 font-mono text-[10px]">
                        <div className="break-all">编号：{hit.chunkUid}</div>
                        <div>相关性分：{hit.rerankScore === null ? EMPTY : hit.rerankScore.toFixed(2)}</div>
                      </div>
                    </details>
                  </div>
                )
              })}
            </div>
          </Section>

          <Section
            title="研报"
            meta={<span className="text-[10px] text-slate-500">{reports.length} 份</span>}
          >
            {researchQuery.isPending && <SkeletonText lines={3} />}
            {researchQuery.isError && (
              <ErrorState error={researchQuery.error} compact title="研报读取失败" onRetry={() => void researchQuery.refetch()} />
            )}
            {researchQuery.isSuccess && reports.length === 0 && (
              <EmptyState
                compact
                title="暂无研报成果"
                description="深度研报、问段永平与手工导入的成果都会按 (market, secid) 归档到这里。"
                action={
                  <button
                    className="btn-ghost !px-3 !py-1 !text-xs"
                    onClick={() => {
                      onClose()
                      navigate('/research')
                    }}
                  >
                    去研究
                  </button>
                }
              />
            )}
            <div className="space-y-2">
              {reports.map((item) => {
                const formatted = formatResearchTitle(item.title, item.market, item.secid, displayName, item.createdAt)
                const isDup = (reportTitleCounts.get(formatted.text) ?? 0) > 1
                const summaryText = formatLibrarySummary(item)
                return (
                  <button
                    key={item.id}
                    className="w-full rounded-lg border border-line bg-ink/40 px-2.5 py-2 text-left transition hover:border-brand/40 hover:bg-white/[0.03]"
                    onClick={() => openReport(item)}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="flex min-w-0 items-center gap-1.5">
                        {formatted.isExample && <ExampleBadge />}
                        <span className="truncate text-xs font-semibold text-white">
                          {formatted.text}
                          {isDup && item.reportId !== null && (
                            <span className="ml-1 font-mono font-normal text-fg-muted">
                              #{item.reportId} · {formatDateTime(item.createdAt)}
                            </span>
                          )}
                        </span>
                      </span>
                      <span className="pill shrink-0 border border-line text-slate-400">
                        {RESEARCH_SOURCE_LABELS[item.sourceType] ?? item.sourceType}
                      </span>
                    </div>
                    {summaryText !== null && (
                      <div className="mt-0.5 line-clamp-1 text-[10px] text-slate-400">{summaryText}</div>
                    )}
                    <div className="mt-0.5 text-[10px] text-slate-500">{formatDateTime(item.createdAt)}</div>
                  </button>
                )
              })}
            </div>
          </Section>

          <Section
            title="估值记录"
            meta={<span className="text-[10px] text-slate-500">最近 {Math.min(valuations.length, 5)} 次</span>}
          >
            {valuationsQuery.isPending && <SkeletonText lines={3} />}
            {valuationsQuery.isError && (
              <ErrorState error={valuationsQuery.error} compact title="估值记录读取失败" onRetry={() => void valuationsQuery.refetch()} />
            )}
            {valuationsQuery.isSuccess && valuations.length === 0 && (
              <EmptyState
                compact
                title="暂无估值记录"
                description="该标的还没有 AI 估值结果；估值完成后会在这里按时间倒序列出。"
                action={
                  <button className="btn-ghost !px-3 !py-1 !text-xs" onClick={goValuation}>
                    去估值
                  </button>
                }
              />
            )}
            <div className="space-y-2">
              {valuations.slice(0, 5).map((valuation) => (
                <button
                  key={valuation.id}
                  className="w-full rounded-lg border border-line bg-ink/40 px-2 py-2 text-left transition hover:border-brand/40 hover:bg-white/[0.03]"
                  onClick={() => openValuation(valuation.id)}
                >
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <span className="num text-xs text-white">
                      {formatMoneyPrice(valuation.weightedValue, valuation.currency)}
                    </span>
                    <span className={`pill ${valuation.structureStatus === 'DEGRADED_TEXT_ONLY' ? 'bg-amber-500/15 text-amber-300' : 'bg-slate-500/15 text-slate-300'}`}>
                      {valuation.valuationMode === 'QUICK' ? '快速' : '全面'}
                    </span>
                  </div>
                  <div className="mt-0.5 text-[10px] text-slate-500">
                    加权现值 · {uncertaintyLabel(valuation.uncertainty)} · 数据时点 {valuation.dataAsOf ?? EMPTY} ·{' '}
                    {formatDateTime(valuation.createdAt)}
                  </div>
                </button>
              ))}
            </div>
          </Section>

          <Section title="A/H 溢价" meta={<span className="text-[10px] text-slate-500">只比较，不合并实体</span>}>
            {premiumQuery.isPending && <SkeletonText lines={3} />}
            {premiumQuery.isError && (
              <ErrorState error={premiumQuery.error} compact title="A/H 溢价读取失败" onRetry={() => void premiumQuery.refetch()} />
            )}
            {premium !== undefined && premium.status !== 'ok' && (
              <div className="space-y-2">
                <div className="rounded-lg border border-amber-500/25 bg-amber-500/[0.06] px-2 py-2 text-[11px] leading-relaxed text-amber-200/80">
                  {premium.reason ?? '暂无 A/H 对照数据'}
                </div>
                {premium.status === 'down' && (
                  <button className="btn-ghost !px-3 !py-1 !text-xs" onClick={() => void premiumQuery.refetch()}>
                    重试
                  </button>
                )}
                {premium.companyName !== null && (
                  <div className="text-[10px] text-slate-500">对照公司：{premium.companyName}</div>
                )}
              </div>
            )}
            {premium !== undefined && premium.status === 'ok' && (
              <div className="space-y-2">
                <div className="grid grid-cols-2 gap-2">
                  <div className="rounded-lg border border-line bg-surface px-2 py-1.5">
                    <div className="text-[10px] text-fg-muted">A 股 {displayStockCode(premium.aSecid)}</div>
                    <div className="num text-sm font-semibold text-fg">{formatMoney(premium.aPrice, 'CNY')}</div>
                  </div>
                  <div className="rounded-lg border border-line bg-surface px-2 py-1.5">
                    <div className="text-[10px] text-fg-muted">H 股 {displayStockCode(premium.hSecid)}</div>
                    <div className="num text-sm font-semibold text-fg">{formatMoney(premium.hPrice, 'HKD')}</div>
                  </div>
                </div>
                <div className="flex flex-wrap items-center gap-2 text-[11px]">
                  {premium.premiumPct !== null && Number.isFinite(Number(premium.premiumPct)) && (() => {
                    const p = Number(premium.premiumPct)
                    return (
                      <span className={`pill ${p >= 0 ? 'bg-red-500/15 text-red-300' : 'bg-emerald-500/15 text-emerald-300'}`}>
                        {p >= 0
                          ? `A 股溢价 ${formatPct(p)}`
                          : `A 股折价 ${formatPct(Math.abs(p))}`}
                      </span>
                    )
                  })()}
                  {premium.discountPct !== null && Number.isFinite(Number(premium.discountPct)) && (() => {
                    const d = Number(premium.discountPct)
                    return (
                      <span className={`pill ${d >= 0 ? 'bg-emerald-500/15 text-emerald-300' : 'bg-red-500/15 text-red-300'}`}>
                        {d >= 0
                          ? `H 股折价 ${formatPct(d)}`
                          : `H 股溢价 ${formatPct(Math.abs(d))}`}
                      </span>
                    )
                  })()}
                </div>
                <div className="text-[10px] text-slate-500">
                  汇率 HKD/CNY {premium.fxRate ?? EMPTY}
                  {premium.fxStale ? '（缓存）' : ''} · 行情时点 {formatDateTime(premium.quoteAsOf)}
                </div>
                {premium.dividendYield !== null && (
                  <div className="text-[10px] text-slate-500">
                    H 股股息率 {formatNumber(premium.dividendYield)}%（税后近似 {formatNumber(premium.dividendYieldAfterTax)}%）
                  </div>
                )}
                {premium.dividendYieldNote !== null && (
                  <p className="text-[10px] leading-relaxed text-slate-500">{premium.dividendYieldNote}</p>
                )}
                <div className="flex flex-wrap gap-2">
                  <button
                    className="btn-ghost !px-2.5 !py-1 !text-xs"
                    disabled={premium.aMarket === target.market && premium.aSecid === target.secid}
                    onClick={() => switchTo(premium.aMarket, premium.aSecid, premium.companyName)}
                  >
                    切到 A 股
                  </button>
                  <button
                    className="btn-ghost !px-2.5 !py-1 !text-xs"
                    disabled={premium.hMarket === target.market && premium.hSecid === target.secid}
                    onClick={() => switchTo(premium.hMarket, premium.hSecid, premium.companyName)}
                  >
                    切到 H 股
                  </button>
                </div>
              </div>
            )}
          </Section>

          <p className="px-1 text-[10px] leading-relaxed text-slate-500">
            A/H 是两个独立实体，抽屉只做并列展示；财报缺失显示「—」，不补零、不估算。关闭后回到原页面与原滚动位置。
          </p>
        </div>
      </aside>
    </div>
  )
}
