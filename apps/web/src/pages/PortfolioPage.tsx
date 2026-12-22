import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type {
  Currency,
  Holding,
  HoldingTransaction,
  HoldingUpsert,
  JobDetail,
  Market,
  Stock,
  TransactionType,
} from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import ErrorState from '../components/ErrorState'
import MarkdownView from '../components/MarkdownView'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import HoldingDrawer from '../components/portfolio/HoldingDrawer'
import PortfolioInsights from '../components/portfolio/PortfolioInsights'
import TradeDrawer from '../components/portfolio/TradeDrawer'
import { useToast } from '../components/Toast'
import { errorText } from '../lib/errors'
import {
  EMPTY,
  formatDateTime,
  formatMoney,
  formatNumber,
  formatPct,
  formatPrice,
  formatSignedPct,
  normalizeHealthReportMarkdown,
  trendClass,
} from '../lib/format'
import { displayStockCode, normalizeStockSearchQuery, toInternalSecid } from '../lib/stockCode'

type PortfolioTab = 'overview' | 'ledger' | 'insights' | 'calendar' | 'health'

const TABS: { key: PortfolioTab; label: string }[] = [
  { key: 'overview', label: '持仓总览' },
  { key: 'ledger', label: '交易账本' },
  { key: 'insights', label: '组合洞察' },
  { key: 'calendar', label: '投资日历' },
  { key: 'health', label: 'AI 体检' },
]

const TX_LABELS: Record<TransactionType, string> = {
  OPENING: '期初建仓',
  BUY: '买入',
  SELL: '卖出',
  DIVIDEND: '分红',
  FEE: '费用',
  ADJUSTMENT: '调整',
}

interface HoldingForm {
  stockName: string
  market: Market
  secid: string
  quantity: string
  averageCost: string
  targetWeightPct: string
}

function emptyHolding(): HoldingForm {
  return {
    stockName: '',
    market: 'A_SHARE',
    secid: '',
    quantity: '0',
    averageCost: '0',
    targetWeightPct: '',
  }
}

function toHoldingForm(holding: Holding): HoldingForm {
  return {
    stockName: holding.stockName,
    market: holding.market,
    secid: displayStockCode(holding.secid),
    quantity: String(holding.quantity),
    averageCost: String(holding.averageCost),
    targetWeightPct: holding.targetWeightPct === null ? '' : String(holding.targetWeightPct),
  }
}

function normalizeTab(raw: string | null): PortfolioTab {
  if (raw === 'ledger' || raw === 'insights' || raw === 'calendar' || raw === 'health') {
    return raw
  }
  return 'overview'
}

function parseQuoteLast(stock: Stock | undefined): number | null {
  const raw = stock?.quote?.last
  if (raw === null || raw === undefined) {
    return null
  }
  const num = Number(raw)
  return Number.isFinite(num) && num > 0 ? num : null
}

/** 优先使用 summary 返回的同一时刻行情快照，保证顶部账户卡片与持仓表市值完全一致。 */
function resolveHoldingPrice(
  holding: Holding,
  summaryQuotes: Record<string, number> | null | undefined,
  stockByKey: Map<string, Stock>,
): number | null {
  const key = `${holding.market}:${holding.secid}`
  if (summaryQuotes !== null && summaryQuotes !== undefined) {
    const fromSummary = summaryQuotes[key]
    return typeof fromSummary === 'number' && Number.isFinite(fromSummary) && fromSummary > 0
      ? fromSummary
      : null
  }
  return parseQuoteLast(stockByKey.get(key))
}

export default function PortfolioPage() {
  const queryClient = useQueryClient()
  const confirm = useConfirm()
  const toast = useToast()
  const [searchParams, setSearchParams] = useSearchParams()
  const tab = normalizeTab(searchParams.get('tab'))

  const setTab = (next: PortfolioTab) => {
    const params = new URLSearchParams(searchParams)
    if (next === 'overview') {
      params.delete('tab')
    } else {
      params.set('tab', next)
    }
    setSearchParams(params, { replace: true })
  }

  // Overview state
  const [marketScope, setMarketScope] = useState<'ALL' | Market>('ALL')
  const [showClosed, setShowClosed] = useState(false)

  // Ledger state
  const [ledgerMarket, setLedgerMarket] = useState<'ALL' | Market>('ALL')
  const [ledgerType, setLedgerType] = useState<'ALL' | TransactionType>('ALL')
  const [ledgerKeyword, setLedgerKeyword] = useState('')

  // Calendar state
  const [calendarFilter, setCalendarFilter] = useState<'ALL' | 'TX' | 'FINANCE' | 'UPCOMING'>('ALL')

  // Drawers & Modals
  const [tradeOpen, setTradeOpen] = useState(false)
  const [tradeInitialHoldingId, setTradeInitialHoldingId] = useState<number | null>(null)
  const [editingTx, setEditingTx] = useState<HoldingTransaction | null>(null)
  const [activeHoldingId, setActiveHoldingId] = useState<number | null>(null)
  const [cashModalOpen, setCashModalOpen] = useState(false)
  const [cashDraft, setCashDraft] = useState<Record<Currency, string>>({ CNY: '', HKD: '' })

  const [holdingOpen, setHoldingOpen] = useState(false)
  const [editing, setEditing] = useState<Holding | null>(null)
  const [holdingForm, setHoldingForm] = useState<HoldingForm>(emptyHolding())

  // AI Health Check state (统一使用「账号与设置」配置的全局计费方式)
  const healthSource = useDefaultAiSource()
  const [healthNote, setHealthNote] = useState('')
  const [healthJob, setHealthJob] = useState<JobDetail | null>(null)

  const holdingsQuery = useQuery({
    queryKey: ['holdings', true],
    queryFn: () => api.portfolio.holdings(true),
  })
  const cashQuery = useQuery({ queryKey: ['portfolio-cash'], queryFn: api.portfolio.cash })
  const summaryQuery = useQuery({ queryKey: ['portfolio-summary'], queryFn: api.portfolio.summary })
  const transactionsQuery = useQuery({
    queryKey: ['portfolio-transactions'],
    queryFn: () => api.portfolio.transactions(),
  })
  const reportsQuery = useQuery({
    queryKey: ['health-reports'],
    queryFn: () => api.portfolio.healthReports(10),
    refetchInterval: 15000,
  })
  const stocksQuery = useQuery({
    queryKey: ['stocks', 'quote,decision,ai'],
    queryFn: () => api.stocks.list({ include: 'quote,decision,ai' }),
  })

  const holdings = holdingsQuery.data ?? []
  const transactions = transactionsQuery.data ?? []
  const summaries = summaryQuery.data?.currencies ?? []
  const summaryQuotes = summaryQuery.data?.quotes ?? null

  const stockByKey = useMemo(() => {
    const map = new Map<string, Stock>()
    for (const stock of stocksQuery.data ?? []) {
      map.set(`${stock.market}:${stock.secid}`, stock)
    }
    return map
  }, [stocksQuery.data])

  const cashByCurrency = useMemo<Record<Currency, number | null>>(() => {
    const out: Record<Currency, number | null> = { CNY: null, HKD: null }
    for (const account of cashQuery.data ?? []) {
      out[account.currency] = account.availableCash
    }
    return out
  }, [cashQuery.data])

  useEffect(() => {
    if (cashQuery.data !== undefined) {
      const next: Record<Currency, string> = { CNY: '', HKD: '' }
      for (const account of cashQuery.data) {
        next[account.currency] = String(account.availableCash)
      }
      setCashDraft(next)
    }
  }, [cashQuery.data])

  const invalidateAll = () => {
    void queryClient.invalidateQueries({ queryKey: ['holdings'] })
    void queryClient.invalidateQueries({ queryKey: ['portfolio-cash'] })
    void queryClient.invalidateQueries({ queryKey: ['portfolio-summary'] })
    void queryClient.invalidateQueries({ queryKey: ['portfolio-transactions'] })
    void queryClient.invalidateQueries({ queryKey: ['health-reports'] })
  }

  const saveCashMutation = useMutation({
    mutationFn: async () => {
      const cny = Number(cashDraft.CNY || 0)
      const hkd = Number(cashDraft.HKD || 0)
      if (!Number.isFinite(cny) || !Number.isFinite(hkd) || cny < 0 || hkd < 0) {
        throw new Error('现金余额必须是非负数字')
      }
      await api.portfolio.saveCash('CNY', cny)
      await api.portfolio.saveCash('HKD', hkd)
    },
    onSuccess: () => {
      invalidateAll()
      setCashModalOpen(false)
      toast.success('双币种可用现金已校准')
    },
    onError: (err) => toast.error(errorText(err, '保存现金失败')),
  })

  const saveHoldingMutation = useMutation({
    mutationFn: (payload: HoldingUpsert) =>
      editing === null
        ? api.portfolio.createHolding(payload)
        : api.portfolio.updateHolding(editing.id, payload),
    onSuccess: () => {
      invalidateAll()
      setHoldingOpen(false)
      setEditing(null)
      toast.success('持仓记录已保存')
    },
    onError: (err) => toast.error(errorText(err, '保存持仓失败')),
  })

  const deleteHoldingMutation = useMutation({
    mutationFn: (id: number) => api.portfolio.deleteHolding(id),
    onSuccess: () => {
      invalidateAll()
      setActiveHoldingId(null)
      toast.success('已删除持仓并重算现金与盈亏')
    },
    onError: (err) => toast.error(errorText(err, '删除持仓失败')),
  })

  const deleteTxMutation = useMutation({
    mutationFn: (id: number) => api.portfolio.deleteTransaction(id),
    onSuccess: () => {
      invalidateAll()
      toast.success('已删除流水并重算持仓')
    },
    onError: (err) => toast.error(errorText(err, '删除流水失败')),
  })

  const rebuildMutation = useMutation({
    mutationFn: api.portfolio.rebuild,
    onSuccess: () => {
      invalidateAll()
      toast.success('账本已按流水幂等重建（现金不变）')
    },
    onError: (err) => toast.error(errorText(err, '重建失败')),
  })

  const healthMutation = useMutation({
    mutationFn: () => api.portfolio.healthRun(healthSource, healthNote.trim() || null),
    onSuccess: (job) => {
      setHealthJob(job)
      toast.success(`持仓体检任务 ${job.jobId} 已提交`)
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
    },
    onError: (err) => toast.error(errorText(err, '发起体检失败')),
  })

  const healthJobQuery = useQuery({
    queryKey: ['health-job', healthJob?.jobId],
    queryFn: () => api.tasks.job(healthJob!.jobId),
    enabled: healthJob !== null && (healthJob.status === 'QUEUED' || healthJob.status === 'RUNNING'),
    refetchInterval: 2500,
  })

  useEffect(() => {
    const latest = healthJobQuery.data
    if (latest === undefined) {
      return
    }
    setHealthJob(latest)
    if (latest.status !== 'QUEUED' && latest.status !== 'RUNNING') {
      void queryClient.invalidateQueries({ queryKey: ['health-reports'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
    }
  }, [healthJobQuery.data, queryClient])

  // 计算同币种股票总市值与含现金总资产（与 summary 共享同一行情快照）
  const marketTotalByCurrency = useMemo(() => {
    const totals: Record<Currency, number> = { CNY: 0, HKD: 0 }
    for (const h of holdings) {
      if (h.quantity <= 0) {
        continue
      }
      const livePrice = resolveHoldingPrice(h, summaryQuotes, stockByKey)
      totals[h.currency] += livePrice !== null ? livePrice * h.quantity : h.costValue
    }
    return totals
  }, [holdings, summaryQuotes, stockByKey])

  const totalAssetsByCurrency = useMemo<Record<Currency, number>>(() => {
    return {
      CNY: (cashByCurrency.CNY ?? 0) + marketTotalByCurrency.CNY,
      HKD: (cashByCurrency.HKD ?? 0) + marketTotalByCurrency.HKD,
    }
  }, [cashByCurrency, marketTotalByCurrency])

  const filteredHoldings = useMemo(
    () =>
      holdings.filter((h) => {
        if (!showClosed && h.quantity <= 0) {
          return false
        }
        if (marketScope !== 'ALL' && h.market !== marketScope) {
          return false
        }
        return true
      }),
    [holdings, showClosed, marketScope],
  )

  const visibleSummaries = useMemo(
    () =>
      summaries.filter((s) =>
        marketScope === 'ALL'
          ? true
          : marketScope === 'A_SHARE'
            ? s.currency === 'CNY'
            : s.currency === 'HKD',
      ),
    [summaries, marketScope],
  )

  // 今日决策信号带：跟随市场筛选，按含现金总资产口径计算实际仓位偏离
  const actionSignals = useMemo(() => {
    const list: { holdingId: number; text: string }[] = []
    for (const h of filteredHoldings) {
      if (h.quantity <= 0) {
        continue
      }
      const matched = stockByKey.get(`${h.market}:${h.secid}`)
      if (
        matched?.decision?.zone === 'BUY_TRIGGERED' ||
        matched?.decision?.zone === 'SELL_TRIGGERED'
      ) {
        list.push({
          holdingId: h.id,
          text: `${h.stockName} ${matched.decision.label}`,
        })
      } else if (h.targetWeightPct !== null && totalAssetsByCurrency[h.currency] > 0) {
        const livePrice = resolveHoldingPrice(h, summaryQuotes, stockByKey)
        const mv = livePrice !== null ? livePrice * h.quantity : h.costValue
        const actualPct = (mv / totalAssetsByCurrency[h.currency]) * 100
        const diff = actualPct - h.targetWeightPct
        if (Math.abs(diff) >= 3) {
          list.push({
            holdingId: h.id,
            text: `${h.stockName} 仓位${diff > 0 ? '超配' : '低配'} ${Math.abs(diff).toFixed(1)}%`,
          })
        }
      }
    }
    return list.slice(0, 4)
  }, [filteredHoldings, summaryQuotes, stockByKey, totalAssetsByCurrency])

  // 交易账本筛选与分币种小计
  const filteredTransactions = useMemo(() => {
    const kw = normalizeStockSearchQuery(ledgerKeyword).toLowerCase()
    return transactions.filter((tx) => {
      if (ledgerMarket !== 'ALL' && tx.market !== ledgerMarket) {
        return false
      }
      if (ledgerType !== 'ALL' && tx.txType !== ledgerType) {
        return false
      }
      if (
        kw !== '' &&
        !tx.stockName.toLowerCase().includes(kw) &&
        !displayStockCode(tx.secid).toLowerCase().includes(kw) &&
        !tx.secid.includes(kw) &&
        !(tx.note ?? '').toLowerCase().includes(kw)
      ) {
        return false
      }
      return true
    })
  }, [transactions, ledgerMarket, ledgerType, ledgerKeyword])

  const ledgerSubtotals = useMemo(() => {
    const base = {
      CNY: { count: 0, fees: 0, realized: 0, dividend: 0 },
      HKD: { count: 0, fees: 0, realized: 0, dividend: 0 },
    }
    for (const tx of filteredTransactions) {
      const bucket = base[tx.currency]
      bucket.count += 1
      bucket.fees += tx.fee ?? 0
      if (tx.realizedPnl !== null) {
        bucket.realized += tx.realizedPnl
      }
      if (tx.txType === 'DIVIDEND') {
        bucket.dividend += tx.cashAmount ?? tx.quantity * tx.price
      }
    }
    return base
  }, [filteredTransactions])

  // 投资日历事件流（真实流水 + 在持标的财报期 + 交易所法定披露截止日参考）
  const calendarEvents = useMemo(() => {
    const todayShanghai = new Intl.DateTimeFormat('en-CA', {
      timeZone: 'Asia/Shanghai',
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
    }).format(new Date())
    const currentYear = Number(todayShanghai.slice(0, 4))

    const nextStatutoryDeadline = (market: Market): { date: string; label: string } => {
      const windows =
        market === 'A_SHARE'
          ? [
              { md: '04-30', label: 'A 股年报 / 一季报法定披露截止' },
              { md: '08-31', label: 'A 股中报法定披露截止' },
              { md: '10-31', label: 'A 股三季报法定披露截止' },
            ]
          : [
              { md: '03-31', label: '港股全年业绩法定披露截止' },
              { md: '08-31', label: '港股中期业绩法定披露截止' },
            ]
      for (const year of [currentYear, currentYear + 1]) {
        for (const w of windows) {
          const candidate = `${year}-${w.md}`
          if (candidate >= todayShanghai) {
            return { date: candidate, label: w.label }
          }
        }
      }
      return { date: `${currentYear + 1}-${windows[0].md}`, label: windows[0].label }
    }

    const items: {
      key: string
      date: string
      kind: 'TX' | 'FINANCE' | 'UPCOMING'
      title: string
      detail: string
      badge: string
    }[] = []
    for (const tx of transactions) {
      items.push({
        key: `tx-${tx.id}`,
        date: tx.tradeDate,
        kind: 'TX',
        title: `${tx.stockName} · ${TX_LABELS[tx.txType]}`,
        detail:
          tx.txType === 'DIVIDEND' || tx.txType === 'FEE'
            ? formatMoney(tx.cashAmount ?? tx.quantity * tx.price, tx.currency)
            : tx.quantity > 0
              ? `${formatNumber(tx.quantity, 0)} 股 @ ${formatPrice(tx.price, tx.currency)} ${tx.currency}`
              : tx.cashAmount !== null
                ? formatMoney(tx.cashAmount, tx.currency)
                : tx.note ?? '—',
        badge: tx.currency,
      })
    }
    for (const h of holdings) {
      if (h.quantity <= 0) {
        continue
      }
      const matched = stockByKey.get(`${h.market}:${h.secid}`)
      if (matched?.financeReview?.reportDate) {
        items.push({
          key: `fin-${h.id}`,
          date: matched.financeReview.reportDate,
          kind: 'FINANCE',
          title: `${h.stockName} · 财报报告期`,
          detail: matched.financeReview.needed
            ? matched.financeReview.reason ?? '建议复核档位'
            : '已与自选档位同步',
          badge: matched.financeReview.needed ? '待复核' : '财报期',
        })
      }
      const statutory = nextStatutoryDeadline(h.market)
      items.push({
        key: `due-${h.id}`,
        date: statutory.date,
        kind: 'UPCOMING',
        title: `${h.stockName} · ${statutory.label}`,
        detail: '交易所法定披露截止日参考，非个股预约披露日',
        badge: '法定窗口',
      })
    }
    return items
      .filter((item) => calendarFilter === 'ALL' || item.kind === calendarFilter)
      .sort((a, b) => {
        if (calendarFilter === 'UPCOMING') return a.date.localeCompare(b.date)
        return b.date.localeCompare(a.date)
      })
  }, [transactions, holdings, stockByKey, calendarFilter])

  const activeHolding = useMemo(
    () => holdings.find((item) => item.id === activeHoldingId) ?? null,
    [holdings, activeHoldingId],
  )

  const openCreateHolding = () => {
    setEditing(null)
    setHoldingForm(emptyHolding())
    setHoldingOpen(true)
  }

  const openEditHolding = (holding: Holding) => {
    setEditing(holding)
    setHoldingForm(toHoldingForm(holding))
    setHoldingOpen(true)
  }

  const requestDeleteHolding = async (holding: Holding) => {
    const ok = await confirm({
      title: `删除「${holding.stockName}」持仓？`,
      description: `删除该持仓及其全部流水后，${holding.currency} 账户可用现金与已实现盈亏将按剩余记录重算。`,
      consequences: [
        '持仓与关联交易流水会被移除',
        '该操作不影响自选股列表中的买卖档位',
      ],
      confirmText: '确认删除',
      danger: true,
    })
    if (ok) {
      deleteHoldingMutation.mutate(holding.id)
    }
  }

  const requestDeleteTx = async (txId: number, stockName: string) => {
    const ok = await confirm({
      title: `删除「${stockName}」此条流水？`,
      description: '删除后系统将自动按剩余流水重算该持仓的持股数、移动平均成本与可用现金。',
      confirmText: '删除流水',
      danger: true,
    })
    if (ok) {
      deleteTxMutation.mutate(txId)
    }
  }

  const handleSaveTargetWeight = async (holding: Holding, targetWeightPct: number | null) => {
    try {
      await api.portfolio.updateHolding(holding.id, {
        stockId: holding.stockId,
        stockName: holding.stockName,
        market: holding.market,
        secid: holding.secid,
        currency: holding.currency,
        quantity: holding.quantity,
        averageCost: holding.averageCost,
        targetWeightPct,
      })
      invalidateAll()
      toast.success('目标仓位已更新')
    } catch (err) {
      toast.error(errorText(err, '更新目标仓位失败'))
    }
  }

  return (
    <div className="space-y-5">
      <PageHeader
        title="我的持仓"
        subtitle={
          <span>
            按人民币与港币分别核算持仓、现金与真实年化收益，A/H 账户独立展示。
            {summaryQuery.data?.referenceFxRate != null && (
              <span className="num ml-2 inline-flex items-center rounded bg-surface px-1.5 py-0.5 text-[11px] text-fg-muted">
                参考汇率 {summaryQuery.data.referenceFxPair ?? 'HKD/CNY'}{' '}
                {Number(summaryQuery.data.referenceFxRate).toFixed(4)}（仅参考，不参与合并）
              </span>
            )}
          </span>
        }
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <button type="button" className="btn-ghost whitespace-nowrap" onClick={openCreateHolding}>
              新增持仓
            </button>
            <button
              type="button"
              className="btn-primary whitespace-nowrap"
              onClick={() => {
                setEditingTx(null)
                setTradeInitialHoldingId(null)
                setTradeOpen(true)
              }}
            >
              + 记一笔
            </button>
            <details className="relative">
              <summary
                className="btn-ghost list-none cursor-pointer px-2.5"
                aria-label="更多账本操作"
              >
                …
              </summary>
              <div className="absolute right-0 z-30 mt-1 w-40 rounded-lg border border-line bg-panel p-1 shadow-pop text-left">
                <button
                  type="button"
                  className="block w-full rounded px-2.5 py-1.5 text-left text-xs text-fg hover:bg-surface disabled:opacity-50"
                  disabled={rebuildMutation.isPending}
                  onClick={async () => {
                    const ok = await confirm({
                      title: '按交易流水重新核对持仓均价？',
                      description: '不会清空任何流水或现金记录，仅根据现有交易流水重新计算持仓股数与均价。',
                      confirmText: '开始核对',
                    })
                    if (ok) rebuildMutation.mutate()
                  }}
                >
                  {rebuildMutation.isPending ? '重算中…' : '按流水重算均价'}
                </button>
              </div>
            </details>
          </div>
        }
      />

      {/* 5 页签下划线导航 */}
      <nav className="flex gap-6 overflow-x-auto border-b border-line whitespace-nowrap" role="tablist" aria-label="持仓工作区">
        {TABS.map((item) => {
          const active = tab === item.key
          return (
            <button
              key={item.key}
              type="button"
              role="tab"
              aria-selected={active}
              onClick={() => setTab(item.key)}
              className={`border-b-2 px-0.5 py-2.5 text-sm transition ${
                active
                  ? 'border-fg font-semibold text-fg'
                  : 'border-transparent font-medium text-fg-muted hover:text-fg'
              }`}
            >
              {item.label}
            </button>
          )
        })}
      </nav>

      {/* ==================== Tab 1: 持仓总览 ==================== */}
      {tab === 'overview' && (
        <div className="space-y-5">
          {summaryQuery.data !== undefined && (
            <div className="text-[11px] text-fg-muted">
              行情快照时点 {formatDateTime(summaryQuery.data.quotesAsOf ?? summaryQuery.data.asOf)}
              （持仓总览卡片、持仓表与组合洞察共用同一行情快照；行情缺失时显示「—」或「行情缺失」，不补零）
            </div>
          )}
          {summaryQuery.isError && (
            <ErrorState
              error={summaryQuery.error}
              title="持仓概览读取失败"
              onRetry={() => void summaryQuery.refetch()}
              compact
            />
          )}

          {/* 市场过滤条 */}
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="inline-flex overflow-hidden rounded-lg border border-line">
              {([
                ['ALL', '全部市场'],
                ['A_SHARE', '仅 A 股 (CNY)'],
                ['HK_STOCK', '仅港股 (HKD)'],
              ] as const).map(([code, label]) => (
                <button
                  key={code}
                  type="button"
                  onClick={() => setMarketScope(code)}
                  className={`px-3 py-1.5 text-xs font-medium transition ${
                    marketScope === code ? 'bg-selected text-fg' : 'bg-panel text-fg-muted hover:text-fg'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
            <label className="inline-flex cursor-pointer items-center gap-2 text-xs text-fg-muted">
              <input
                type="checkbox"
                checked={showClosed}
                onChange={(event) => setShowClosed(event.target.checked)}
              />
              <span>显示已清仓持仓</span>
            </label>
          </div>

          {/* A/H 分币种账户看板 */}
          <section className="grid gap-4 lg:grid-cols-2">
            {visibleSummaries.map((summary) => {
              const mkt = summary.marketValue ?? 0
              const total = summary.totalAssets ?? summary.cash + mkt
              const equityPct =
                !summary.quoteMissing && total > 0
                  ? Math.min(100, Math.max(0, Math.round((mkt / total) * 100)))
                  : 0
              return (
                <div key={summary.currency} className="card space-y-3 p-4">
                  <div className="flex items-center justify-between">
                    <div className="flex items-center gap-2">
                      <h2 className="text-base font-bold text-fg">
                        {summary.currency === 'CNY' ? '人民币账户' : '港币账户'}
                      </h2>
                      <span className="pill bg-surface text-fg-muted">{summary.currency}</span>
                    </div>
                    <button
                      type="button"
                      onClick={() => setCashModalOpen(true)}
                      className="text-xs font-medium text-ai hover:underline"
                    >
                      校准现金
                    </button>
                  </div>

                  <div className="grid grid-cols-3 gap-3 text-xs">
                    <div>
                      <div className="text-fg-muted">总资产</div>
                      <div className="num mt-0.5 text-base font-bold text-fg">
                        {summary.quoteMissing ? '行情缺失' : formatNumber(summary.totalAssets)}
                      </div>
                    </div>
                    <div>
                      <div className="text-fg-muted">可用现金</div>
                      <div className="num mt-0.5 text-base font-bold text-fg">
                        {formatNumber(summary.cash)}
                      </div>
                    </div>
                    <div>
                      <div className="text-fg-muted" title="内部年化收益率 (XIRR)">年化收益率</div>
                      <div className={`num mt-0.5 text-base font-bold ${trendClass(summary.xirr)}`}>
                        {formatPct(summary.xirr)}
                      </div>
                    </div>
                  </div>

                  {!summary.quoteMissing && total > 0 && (
                    <div className="space-y-1 text-xs">
                      <div className="flex justify-between text-fg-muted">
                        <span>股票仓位 {equityPct}%</span>
                        <span>可用现金 {100 - equityPct}%</span>
                      </div>
                      <div className="h-2 overflow-hidden rounded-full bg-line">
                        <div className="h-full rounded-full bg-primary" style={{ width: `${equityPct}%` }} />
                      </div>
                    </div>
                  )}

                  <div className="flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2.5 text-xs text-fg-muted">
                    <span>
                      市值{' '}
                      <strong className="num text-fg">
                        {summary.quoteMissing ? '行情缺失' : formatNumber(summary.marketValue)}
                      </strong>
                    </span>
                    <span>
                      浮动盈亏{' '}
                      <strong className={`num ${trendClass(summary.unrealizedPnl)}`}>
                        {summary.quoteMissing ? EMPTY : formatNumber(summary.unrealizedPnl)}
                      </strong>
                    </span>
                    <span>
                      已实现{' '}
                      <strong className={`num ${trendClass(summary.realizedPnl)}`}>
                        {formatNumber(summary.realizedPnl)}
                      </strong>
                    </span>
                  </div>
                </div>
              )
            })}
          </section>

          {/* 持仓决策信号带 */}
          {actionSignals.length > 0 && (
            <div className="flex flex-wrap items-center gap-2 rounded-card border border-ai-border bg-ai-bg px-4 py-2.5 text-xs">
              <span className="font-bold text-ai">持仓提示：</span>
              {actionSignals.map((sig) => (
                <button
                  key={sig.holdingId}
                  type="button"
                  onClick={() => setActiveHoldingId(sig.holdingId)}
                  className="rounded-full border border-ai-border bg-panel px-2.5 py-0.5 font-medium text-fg transition hover:border-ai"
                >
                  {sig.text}
                </button>
              ))}
            </div>
          )}

          {/* 桌面紧凑持仓表 */}
          <section className="card hidden overflow-x-auto p-0 lg:block">
            <table className="w-full min-w-[820px] text-center text-sm">
              <thead className="border-b border-line bg-surface text-xs text-fg-muted">
                <tr>
                  <th className="px-3 py-3 text-center">标的与计划</th>
                  <th className="px-3 py-3 text-center">现价 / 均价</th>
                  <th className="px-3 py-3 text-center">持股 / 市值</th>
                  <th className="px-3 py-3 text-center">实际 vs 目标仓位</th>
                  <th className="px-3 py-3 text-center">浮动盈亏</th>
                  <th className="px-3 py-3 text-center">操作</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-line">
                {filteredHoldings.map((holding) => {
                  const matched = stockByKey.get(`${holding.market}:${holding.secid}`)
                  const livePrice = resolveHoldingPrice(holding, summaryQuotes, stockByKey)
                  const marketVal = livePrice !== null ? livePrice * holding.quantity : holding.costValue
                  const pnl = livePrice !== null ? (livePrice - holding.averageCost) * holding.quantity : null
                  const pnlPct =
                    pnl !== null && holding.costValue > 0 ? (pnl / holding.costValue) * 100 : null
                  const curTotal = totalAssetsByCurrency[holding.currency]
                  const actualPct = curTotal > 0 && holding.quantity > 0 ? (marketVal / curTotal) * 100 : 0
                  const targetPct = holding.targetWeightPct
                  const diffPct = targetPct !== null ? actualPct - targetPct : null
                  const diffAmt =
                    diffPct !== null && curTotal > 0 ? (diffPct / 100) * curTotal : null

                  return (
                    <tr
                      key={holding.id}
                      className="table-row cursor-pointer"
                      onClick={() => setActiveHoldingId(holding.id)}
                    >
                      <td className="px-3 py-3 text-center align-middle">
                        <div className="flex flex-wrap items-center justify-center gap-1.5">
                          <span className="font-semibold text-fg">{holding.stockName}</span>
                          <span className="pill bg-surface text-fg-muted">
                            {holding.market === 'A_SHARE' ? 'A股' : '港股'}
                          </span>
                          {holding.quantity === 0 && (
                            <span className="pill bg-surface text-fg-muted">已清仓</span>
                          )}
                          {matched?.decision && (
                            <span className="pill bg-ai-bg text-ai">{matched.decision.label}</span>
                          )}
                        </div>
                        <div className="num mt-0.5 text-xs text-fg-muted">
                          {displayStockCode(holding.secid)} · {holding.currency}
                        </div>
                      </td>

                      <td className="num px-3 py-3 text-center align-middle whitespace-nowrap">
                        <div className="font-semibold text-fg">
                          {livePrice === null ? EMPTY : formatPrice(livePrice, holding.currency)}
                        </div>
                        <div className="text-xs text-fg-muted">
                          成本 {formatPrice(holding.averageCost, holding.currency)}
                        </div>
                      </td>

                      <td className="num px-3 py-3 text-center align-middle whitespace-nowrap">
                        <div className="font-semibold text-fg">
                          {formatMoney(marketVal, holding.currency, 2)}
                        </div>
                        <div className="text-xs text-fg-muted">
                          {formatNumber(holding.quantity, 0)} 股
                        </div>
                      </td>

                      <td className="px-3 py-3 text-center align-middle">
                        <div className="mx-auto w-48">
                          <div className="num flex justify-between text-xs">
                            <span className="text-fg">实际 {actualPct.toFixed(1)}%</span>
                            <span className="text-fg-muted">
                              {targetPct === null ? '未设目标' : `目标 ${targetPct}%`}
                            </span>
                          </div>
                          <div className="relative mt-1 h-2 w-full rounded-full bg-line">
                            <div
                              className="h-full rounded-full bg-primary"
                              style={{ width: `${Math.min(100, Math.max(0, actualPct))}%` }}
                            />
                            {targetPct !== null && (
                              <span
                                className="absolute -bottom-0.5 -top-0.5 w-0.5 bg-ai"
                                style={{ left: `${Math.min(98, Math.max(2, targetPct))}%` }}
                              />
                            )}
                          </div>
                          {diffAmt !== null && diffPct !== null && (
                            <div className="mt-1 text-xs text-fg-muted">
                              {Math.abs(diffPct) < 2
                                ? '接近目标'
                                : diffPct > 0
                                  ? `超配 ${formatMoney(diffAmt, holding.currency)}`
                                  : `低配需补 ${formatMoney(Math.abs(diffAmt), holding.currency)}`}
                            </div>
                          )}
                        </div>
                      </td>

                      <td className="num px-3 py-3 text-center align-middle whitespace-nowrap">
                        <div className={`font-semibold ${trendClass(pnl)}`}>
                          {pnl === null ? EMPTY : formatMoney(pnl, holding.currency, 2)}
                        </div>
                        <div className={`text-xs ${trendClass(pnlPct)}`}>
                          {pnlPct === null ? '缺现价' : formatSignedPct(pnlPct)}
                        </div>
                      </td>

                      <td className="px-3 py-3 text-center align-middle whitespace-nowrap" onClick={(event) => event.stopPropagation()}>
                        <div className="inline-flex items-center justify-center gap-1.5">
                          <button
                            type="button"
                            className="btn-primary min-h-[30px] px-2.5 py-1 text-xs"
                            onClick={() => {
                              setTradeInitialHoldingId(holding.id)
                              setTradeOpen(true)
                            }}
                          >
                            记一笔
                          </button>
                          <button
                            type="button"
                            className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs"
                            onClick={() => setActiveHoldingId(holding.id)}
                          >
                            标尺
                          </button>
                        </div>
                      </td>
                    </tr>
                  )
                })}
                {holdingsQuery.isError && (
                  <tr>
                    <td colSpan={6} className="p-4">
                      <ErrorState
                        error={holdingsQuery.error}
                        title="持仓明细读取失败"
                        onRetry={() => void holdingsQuery.refetch()}
                        compact
                      />
                    </td>
                  </tr>
                )}
                {filteredHoldings.length === 0 && !holdingsQuery.isError && (
                  <tr>
                    <td colSpan={6} className="py-10 text-center text-sm text-fg-muted">
                      {holdingsQuery.isLoading ? '加载持仓中…' : '暂无符合条件的持仓，点击右上角「+ 记一笔」即可买股建仓。'}
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </section>

          {/* 手机端持仓卡片 */}
          <section className="space-y-3 lg:hidden">
            {filteredHoldings.map((holding) => {
              const livePrice = resolveHoldingPrice(holding, summaryQuotes, stockByKey)
              const marketVal = livePrice !== null ? livePrice * holding.quantity : holding.costValue
              const pnl = livePrice !== null ? (livePrice - holding.averageCost) * holding.quantity : null
              return (
                <div
                  key={`mob-h-${holding.id}`}
                  className="card space-y-2.5 p-4"
                  onClick={() => setActiveHoldingId(holding.id)}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div>
                      <div className="font-bold text-fg">{holding.stockName}</div>
                      <div className="num text-xs text-fg-muted">
                        {displayStockCode(holding.secid)} · {formatNumber(holding.quantity, 0)} 股
                      </div>
                    </div>
                    <div className="num text-right">
                      <div className="font-bold text-fg">
                        {formatMoney(marketVal, holding.currency, 2)}
                      </div>
                      <div className={`text-xs ${trendClass(pnl)}`}>
                        {pnl === null ? '缺现价' : formatMoney(pnl, holding.currency, 2)}
                      </div>
                    </div>
                  </div>
                  <div
                    className="flex items-center justify-between gap-2 border-t border-line pt-2.5"
                    onClick={(event) => event.stopPropagation()}
                  >
                    <button
                      type="button"
                      className="btn-ghost min-h-[30px] flex-1 py-1 text-xs"
                      onClick={() => setActiveHoldingId(holding.id)}
                    >
                      成本标尺
                    </button>
                    <button
                      type="button"
                      className="btn-primary min-h-[30px] flex-1 py-1 text-xs"
                      onClick={() => {
                        setTradeInitialHoldingId(holding.id)
                        setTradeOpen(true)
                      }}
                    >
                      记一笔
                    </button>
                  </div>
                </div>
              )
            })}
          </section>
        </div>
      )}

      {/* ==================== Tab 2: 交易账本 ==================== */}
      {tab === 'ledger' && (
        <div className="space-y-4">
          <div className="card flex flex-wrap items-center gap-3 p-3.5">
            <input
              aria-label="搜索交易流水"
              className="input !w-auto min-w-[200px] max-w-[260px] flex-1"
              placeholder="搜索标的 / 代码 / 备注…"
              value={ledgerKeyword}
              onChange={(event) => setLedgerKeyword(event.target.value)}
            />
            <select
              aria-label="按市场筛选流水"
              className="input !w-36 shrink-0"
              value={ledgerMarket}
              onChange={(event) => setLedgerMarket(event.target.value as 'ALL' | Market)}
            >
              <option value="ALL">全部市场</option>
              <option value="A_SHARE">A 股 (CNY)</option>
              <option value="HK_STOCK">港股 (HKD)</option>
            </select>
            <select
              aria-label="按交易类型筛选流水"
              className="input !w-36 shrink-0"
              value={ledgerType}
              onChange={(event) => setLedgerType(event.target.value as 'ALL' | TransactionType)}
            >
              <option value="ALL">全部类型</option>
              {(Object.keys(TX_LABELS) as TransactionType[]).map((key) => (
                <option key={key} value={key}>
                  {TX_LABELS[key]}
                </option>
              ))}
            </select>
          </div>

          <div className="grid gap-3 md:grid-cols-2 text-xs">
            {(['CNY', 'HKD'] as const).map((cur) => {
              const bucket = ledgerSubtotals[cur]
              return (
                <div key={cur} className="card-subtle flex flex-wrap items-center justify-between gap-2 px-4 py-3">
                  <span className="font-bold text-fg">
                    {cur === 'CNY' ? 'A 股小计 (CNY)' : '港股小计 (HKD)'} · {bucket.count} 笔
                  </span>
                  <div className="num flex flex-wrap gap-3 text-fg-muted">
                    <span>分红 {formatMoney(bucket.dividend, cur)}</span>
                    <span>费用 {formatMoney(bucket.fees, cur)}</span>
                    <span>
                      已实现{' '}
                      <strong className={trendClass(bucket.realized)}>
                        {formatMoney(bucket.realized, cur)}
                      </strong>
                    </span>
                  </div>
                </div>
              )
            })}
          </div>

          <div className="card overflow-x-auto p-0">
            <table className="w-full min-w-[700px] text-center text-sm">
              <thead className="border-b border-line bg-surface text-xs text-fg-muted">
                <tr>
                  <th className="px-3 py-3 text-center">日期</th>
                  <th className="px-3 py-3 text-center">标的</th>
                  <th className="px-3 py-3 text-center">类型</th>
                  <th className="px-3 py-3 text-center">数量 / 单价</th>
                  <th className="px-3 py-3 text-center">已实现盈亏</th>
                  <th className="px-3 py-3 text-center">备注</th>
                  <th className="px-3 py-3 text-center">操作</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-line">
                {filteredTransactions.map((tx) => (
                  <tr key={tx.id} className="table-row">
                    <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg-muted">{tx.tradeDate}</td>
                    <td className="px-3 py-2.5 text-center align-middle">
                      <div className="font-semibold text-fg">{tx.stockName}</div>
                      <div className="num text-xs text-fg-muted">
                        {displayStockCode(tx.secid)} · {tx.currency}
                      </div>
                    </td>
                    <td className="px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg">
                      {TX_LABELS[tx.txType] ?? tx.txType}
                    </td>
                    <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg">
                      {tx.txType === 'DIVIDEND' || tx.txType === 'FEE'
                        ? formatMoney(tx.cashAmount ?? tx.quantity * tx.price, tx.currency)
                        : tx.quantity > 0
                          ? `${formatNumber(tx.quantity, 0)} 股 @ ${formatPrice(tx.price, tx.currency)}`
                          : tx.cashAmount !== null
                            ? formatMoney(tx.cashAmount, tx.currency)
                            : EMPTY}
                    </td>
                    <td className={`num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs ${trendClass(tx.realizedPnl)}`}>
                      {tx.realizedPnl === null ? EMPTY : formatMoney(tx.realizedPnl, tx.currency)}
                    </td>
                    <td className="px-3 py-2.5 text-center align-middle text-xs text-fg-muted">{tx.note ?? EMPTY}</td>
                    <td className="px-3 py-2.5 text-center align-middle whitespace-nowrap">
                      <div className="inline-flex items-center gap-1.5">
                        <button
                          type="button"
                          className="rounded-lg border border-line bg-panel px-2.5 py-1 text-xs text-fg hover:bg-surface"
                          onClick={() => {
                            setEditingTx(tx)
                            setTradeInitialHoldingId(tx.holdingId)
                            setTradeOpen(true)
                          }}
                        >
                          编辑
                        </button>
                        <button
                          type="button"
                          className="rounded-lg border border-danger/30 px-2.5 py-1 text-xs text-danger hover:bg-danger/10"
                          onClick={() => void requestDeleteTx(tx.id, tx.stockName)}
                        >
                          删除
                        </button>
                      </div>
                    </td>
                  </tr>
                ))}
                {transactionsQuery.isError && (
                  <tr>
                    <td colSpan={7} className="p-4">
                      <ErrorState
                        error={transactionsQuery.error}
                        title="交易流水读取失败"
                        onRetry={() => void transactionsQuery.refetch()}
                        compact
                      />
                    </td>
                  </tr>
                )}
                {filteredTransactions.length === 0 && !transactionsQuery.isError && (
                  <tr>
                    <td colSpan={7} className="py-10 text-center text-sm text-fg-muted">
                      暂无匹配交易流水
                    </td>
                  </tr>
                )}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* ==================== Tab 3: 组合洞察 ==================== */}
      {tab === 'insights' && (
        <PortfolioInsights
          holdings={holdings}
          stockByKey={stockByKey}
          summaryQuotes={summaryQuotes}
          quotesAsOf={summaryQuery.data?.quotesAsOf ?? summaryQuery.data?.asOf ?? null}
          transactions={transactions}
          summaries={summaries}
        />
      )}

      {/* ==================== Tab 4: 投资日历 ==================== */}
      {tab === 'calendar' && (
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="inline-flex overflow-hidden rounded-lg border border-line">
              {([
                ['ALL', '全部记录'],
                ['UPCOMING', '法定披露窗口'],
                ['TX', '交易记录'],
                ['FINANCE', '财报报告期'],
              ] as const).map(([key, label]) => (
                <button
                  key={key}
                  type="button"
                  onClick={() => setCalendarFilter(key)}
                  className={`px-3 py-1.5 text-xs font-medium ${
                    calendarFilter === key ? 'bg-selected text-fg' : 'bg-panel text-fg-muted hover:text-fg'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
            <span className="text-xs text-fg-muted">
              展示真实交易记录、已披露财报期及交易所法定披露截止日参考，不伪造个股预约日程
            </span>
          </div>

          <div className="card divide-y divide-line p-0">
            {calendarEvents.map((ev) => (
              <div key={ev.key} className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 text-xs">
                <div className="flex flex-wrap items-center gap-3">
                  <span className="num font-bold text-fg">{ev.date}</span>
                  <span className="font-semibold text-fg">{ev.title}</span>
                  <span className="text-fg-muted">{ev.detail}</span>
                </div>
                <span className="pill bg-ai-bg text-ai">{ev.badge}</span>
              </div>
            ))}
            {calendarEvents.length === 0 && (
              <div className="py-10 text-center text-sm text-fg-muted">暂无投资日历事件</div>
            )}
          </div>
        </div>
      )}

      {/* ==================== Tab 5: AI 体检 ==================== */}
      {tab === 'health' && (
        <div className="space-y-5">
          <section className="card space-y-4">
            <div className="flex flex-wrap items-start justify-between gap-2">
              <div>
                <h2 className="text-base font-bold text-fg">发起 AI 持仓体检</h2>
                <p className="mt-1 text-xs text-fg-muted">
                  服务端基于当前持仓、可用现金、目标权重与自选档位距离生成脱敏快照交由 AI 诊断；严禁输出任何买卖目标价。
                </p>
              </div>
              <span className="rounded-lg border border-line bg-surface px-2.5 py-1 text-xs text-fg-muted">
                当前计费：<strong className="font-medium text-fg">{healthSource === 'BYOK' ? '自有模型 · 免积分' : '站内积分'}</strong>
                {' · '}
                <Link to="/settings" className="text-ai hover:underline">
                  修改
                </Link>
              </span>
            </div>
            <div className="grid gap-3 md:grid-cols-[1fr_auto]">
              <div>
                <label className="label">关注重点（可选）</label>
                <input
                  className="input"
                  value={healthNote}
                  placeholder="例如：重点评估港股集中度与现金缓冲"
                  onChange={(event) => setHealthNote(event.target.value)}
                />
              </div>
              <div className="flex items-end">
                <button
                  type="button"
                  className="btn-primary w-full whitespace-nowrap"
                  disabled={healthMutation.isPending}
                  onClick={() => healthMutation.mutate()}
                >
                  {healthMutation.isPending ? '提交中…' : '发起持仓体检'}
                </button>
              </div>
            </div>
            {healthJob !== null && (
              <div
                className={`rounded-lg border px-3.5 py-2.5 text-xs ${
                  healthJob.status === 'ERROR'
                    ? 'border-danger/30 bg-danger/10 text-danger'
                    : 'border-down/30 bg-down/10 text-down'
                }`}
              >
                体检任务 <span className="num font-semibold">{healthJob.jobId}</span>：
                {healthJob.status === 'DONE'
                  ? '已完成，下方已更新最新报告'
                  : healthJob.status === 'ERROR'
                    ? '执行失败，积分已按规则处理'
                    : `${healthJob.progressText ?? '执行中'}（${healthJob.status}）`}
                {' · '}
                <Link className="underline" to={`/tasks?taskId=${encodeURIComponent(healthJob.jobId)}`}>
                  去任务中心查看 →
                </Link>
              </div>
            )}
          </section>

          <section className="card space-y-3">
            <div className="flex items-center justify-between">
              <h2 className="text-base font-bold text-fg">历史体检报告</h2>
              <Link className="text-xs font-medium text-ai hover:underline" to="/tasks">
                查看任务中心 →
              </Link>
            </div>
            {(reportsQuery.data ?? []).map((report, index) => (
              <details
                key={report.id}
                open={index === 0}
                className="rounded-xl border border-line bg-surface px-4 py-3"
              >
                <summary className="cursor-pointer text-xs font-semibold text-fg">
                  体检报告 #{report.id} ·{' '}
                  <span className="font-normal text-fg-muted">{formatDateTime(report.createdAt)}</span>
                </summary>
                <div className="mt-3">
                  <MarkdownView content={normalizeHealthReportMarkdown(report.reportMarkdown || report.sanitizedHtml)} />
                  <details className="mt-2 text-[10px] text-fg-muted">
                    <summary className="cursor-pointer select-none hover:text-fg">技术详情</summary>
                    <div className="mt-1">
                      模板 {report.promptVersion ?? EMPTY} · 模型 {report.modelName ?? EMPTY}
                    </div>
                  </details>
                </div>
              </details>
            ))}
            {(reportsQuery.data ?? []).length === 0 && (
              <div className="py-8 text-center text-sm text-fg-muted">
                暂无体检报告，请在上方点击「发起持仓体检」。
              </div>
            )}
          </section>
        </div>
      )}

      {/* ==================== 全局抽屉与弹窗 ==================== */}
      <TradeDrawer
        open={tradeOpen}
        onClose={() => {
          setTradeOpen(false)
          setEditingTx(null)
        }}
        holdings={holdings}
        watchlistStocks={stocksQuery.data ?? []}
        cashByCurrency={cashByCurrency}
        initialHoldingId={tradeInitialHoldingId}
        editingTransaction={editingTx}
        onSuccess={(message) => {
          invalidateAll()
          toast.success(message)
        }}
      />

      <HoldingDrawer
        holding={activeHolding}
        matchedStock={
          activeHolding
            ? stockByKey.get(`${activeHolding.market}:${activeHolding.secid}`) ?? null
            : null
        }
        quotePrice={
          activeHolding
            ? resolveHoldingPrice(activeHolding, summaryQuotes, stockByKey)
            : null
        }
        currencyMarketValue={
          activeHolding ? totalAssetsByCurrency[activeHolding.currency] : 0
        }
        transactions={transactions}
        onClose={() => setActiveHoldingId(null)}
        onOpenTrade={(holdingId) => {
          setEditingTx(null)
          setTradeInitialHoldingId(holdingId)
          setTradeOpen(true)
        }}
        onEditHolding={openEditHolding}
        onDeleteHolding={(holding) => void requestDeleteHolding(holding)}
        onSaveTargetWeight={handleSaveTargetWeight}
      />

      <Modal
        open={cashModalOpen}
        title="校准双币种可用现金"
        onClose={() => setCashModalOpen(false)}
      >
        <div className="space-y-4">
          <p className="text-xs text-fg-muted">
            人民币（CNY）与港币（HKD）现金账户严格隔离，用于交易扣款验证与仓位结构计算。
          </p>
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label" htmlFor="cash-cny">人民币可用现金 (CNY)</label>
              <input
                id="cash-cny"
                type="number"
                step="0.01"
                className="input num"
                value={cashDraft.CNY}
                onChange={(event) => setCashDraft({ ...cashDraft, CNY: event.target.value })}
              />
            </div>
            <div>
              <label className="label" htmlFor="cash-hkd">港币可用现金 (HKD)</label>
              <input
                id="cash-hkd"
                type="number"
                step="0.01"
                className="input num"
                value={cashDraft.HKD}
                onChange={(event) => setCashDraft({ ...cashDraft, HKD: event.target.value })}
              />
            </div>
          </div>
          <div className="flex justify-end gap-2">
            <button type="button" className="btn-ghost" onClick={() => setCashModalOpen(false)}>
              取消
            </button>
            <button
              type="button"
              className="btn-primary"
              disabled={saveCashMutation.isPending}
              onClick={() => saveCashMutation.mutate()}
            >
              {saveCashMutation.isPending ? '保存中…' : '保存校准'}
            </button>
          </div>
        </div>
      </Modal>

      <Modal
        open={holdingOpen}
        title={editing === null ? '新增持仓' : `编辑 ${editing.stockName}`}
        onClose={() => setHoldingOpen(false)}
      >
        <form
          className="space-y-4"
          onSubmit={(event) => {
            event.preventDefault()
            const payload: HoldingUpsert = {
              stockName: holdingForm.stockName.trim(),
              market: holdingForm.market,
              secid: toInternalSecid(holdingForm.market, holdingForm.secid),
              quantity: Number(holdingForm.quantity || 0),
              averageCost: Number(holdingForm.averageCost || 0),
              targetWeightPct:
                holdingForm.targetWeightPct.trim() === ''
                  ? null
                  : Number(holdingForm.targetWeightPct),
            }
            saveHoldingMutation.mutate(payload)
          }}
        >
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label" htmlFor="holding-name">名称</label>
              <input
                id="holding-name"
                className="input"
                value={holdingForm.stockName}
                onChange={(event) => setHoldingForm({ ...holdingForm, stockName: event.target.value })}
                required
              />
            </div>
            <div>
              <label className="label" htmlFor="holding-market">市场</label>
              <select
                id="holding-market"
                className="input"
                value={holdingForm.market}
                onChange={(event) =>
                  setHoldingForm({ ...holdingForm, market: event.target.value as Market })
                }
              >
                <option value="A_SHARE">A 股（CNY）</option>
                <option value="HK_STOCK">港股（HKD）</option>
              </select>
            </div>
            <div>
              <label className="label" htmlFor="holding-code">股票代码</label>
              <input
                id="holding-code"
                className="input num"
                placeholder="如 601318 / 00700"
                value={holdingForm.secid}
                onChange={(event) => setHoldingForm({ ...holdingForm, secid: event.target.value })}
                required
              />
            </div>
            <div>
              <label className="label" htmlFor="holding-weight">目标权重 %</label>
              <input
                id="holding-weight"
                className="input num"
                value={holdingForm.targetWeightPct}
                onChange={(event) =>
                  setHoldingForm({ ...holdingForm, targetWeightPct: event.target.value })
                }
                placeholder="可空"
              />
            </div>
            <div>
              <label className="label" htmlFor="holding-qty">持股数量（股）</label>
              <input
                id="holding-qty"
                className="input num"
                value={holdingForm.quantity}
                onChange={(event) => setHoldingForm({ ...holdingForm, quantity: event.target.value })}
              />
            </div>
            <div>
              <label className="label" htmlFor="holding-cost">
                移动平均成本 ({holdingForm.market === 'HK_STOCK' ? 'HKD' : 'CNY'})
              </label>
              <input
                id="holding-cost"
                className="input num"
                value={holdingForm.averageCost}
                onChange={(event) =>
                  setHoldingForm({ ...holdingForm, averageCost: event.target.value })
                }
              />
            </div>
          </div>
          <div className="rounded-lg bg-surface p-3 text-xs text-fg-muted">
            初始快照录入后，若继续使用「记一笔」录入流水，账本会以流水作为唯一事实源重算。A/H 同一公司保持独立持仓。
          </div>
          <div className="flex justify-end gap-2">
            <button type="button" className="btn-ghost" onClick={() => setHoldingOpen(false)}>
              取消
            </button>
            <button className="btn-primary" disabled={saveHoldingMutation.isPending}>
              {saveHoldingMutation.isPending ? '保存中…' : '保存'}
            </button>
          </div>
        </form>
      </Modal>
    </div>
  )
}
