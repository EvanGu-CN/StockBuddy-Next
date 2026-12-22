import { useQuery } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import type { ResearchLibraryItem, Stock } from '../api/types'
import { formatNumber, formatSignedPct, trendClass } from '../lib/format'
import { RESEARCH_SOURCE_LABELS } from '../lib/research'
import { displayStockCode, normalizeStockSearchQuery } from '../lib/stockCode'
import { useAuth } from '../auth/AuthContext'
import { useCompanyDrawer } from './CompanyDrawer'

interface PageShortcut {
  to: string
  label: string
  hint: string
  keywords: string
}

const PAGE_SHORTCUTS: PageShortcut[] = [
  { to: '/', label: '工作台', hint: '总览 / 信号 / 实时任务', keywords: 'workbench home 首页 工作台' },
  { to: '/watchlist', label: '自选与计划', hint: 'A/H 独立标的 / 1~5 档买卖计划', keywords: 'watchlist 自选 档位 k线' },
  { to: '/portfolio', label: '我的持仓', hint: '人民币 / 港币账本 / 流水 / 年化收益', keywords: 'portfolio 持仓 交易 流水 xirr' },
  { to: '/market', label: '市场观察', hint: '指数 / 估值分位 / 广度', keywords: 'market 大盘 指数 市场' },
  { to: '/valuation', label: 'AI 估值', hint: '两阶段取证 / 三情景 / 参考分档', keywords: 'valuation 估值 ai 情景' },
  { to: '/research', label: '深度研报', hint: '多角色协作 / 发现机会 / 资料库检索', keywords: 'research 研报 rag pdf 发现 agent' },
  { to: '/research/ask', label: '问段永平', hint: '绑定公司实时对话与原文引用', keywords: 'ask dyp 段永平 提问' },
  { to: '/research/library', label: '成果库', hint: '研报与估值只读报告阅读', keywords: 'library 成果 报告 阅读' },
  { to: '/tasks', label: '任务中心', hint: '实时进度 / 历史批次 / 退款明细', keywords: 'tasks 任务 sse 退款 trace' },
  { to: '/security', label: '系统治理与评测', hint: '安全防护演练 / 30 股离线质量评测 / 日志追踪', keywords: 'security eval 安全 演练 治理 评测 trace' },
  { to: '/settings', label: '账号与设置', hint: '计费方式 / 积分额度 / 自有密钥 / 启动页', keywords: 'settings 设置 byok 积分 提醒 启动页 密钥' },
  { to: '/help', label: '帮助中心', hint: '实时治理参数 / 功能指引', keywords: 'help 帮助 说明' },
]

type PaletteItem =
  | { kind: 'stock'; key: string; stock: Stock }
  | { kind: 'library'; key: string; item: ResearchLibraryItem }
  | { kind: 'page'; key: string; page: PageShortcut }

export default function CommandPalette({
  open,
  onClose,
}: {
  open: boolean
  onClose: () => void
}) {
  const navigate = useNavigate()
  const { user } = useAuth()
  const { openCompany } = useCompanyDrawer()
  const inputRef = useRef<HTMLInputElement | null>(null)
  const [query, setQuery] = useState('')
  const [activeIndex, setActiveIndex] = useState(0)

  const stocksQuery = useQuery({
    queryKey: ['stocks', 'quote,decision,ai'],
    queryFn: () => api.stocks.list({ include: 'quote,decision,ai' }),
    enabled: open,
    staleTime: 30_000,
  })

  const libraryQuery = useQuery({
    queryKey: ['research-library', '', '', '', ''],
    queryFn: () => api.researchLibrary.list({}),
    enabled: open,
    staleTime: 30_000,
  })

  useEffect(() => {
    if (!open) {
      return
    }
    setQuery('')
    setActiveIndex(0)
    const timer = window.setTimeout(() => inputRef.current?.focus(), 20)
    return () => window.clearTimeout(timer)
  }, [open])

  const { stockHits, libraryHits, pageHits, flatItems } = useMemo(() => {
    const kw = normalizeStockSearchQuery(query).toLowerCase()
    const allStocks = stocksQuery.data ?? []
    const allLibrary = libraryQuery.data ?? []

    const matchedStocks = allStocks
      .filter(
        (stock) =>
          kw === '' ||
          stock.name.toLowerCase().includes(kw) ||
          displayStockCode(stock.secid).toLowerCase().includes(kw) ||
          stock.secid.toLowerCase().includes(kw),
      )
      .slice(0, 6)

    const matchedLibrary = allLibrary
      .filter(
        (item) =>
          kw === '' ||
          item.title.toLowerCase().includes(kw) ||
          displayStockCode(item.secid).toLowerCase().includes(kw) ||
          item.secid.toLowerCase().includes(kw),
      )
      .slice(0, kw === '' ? 3 : 5)

    const matchedPages = PAGE_SHORTCUTS.filter(
      (page) =>
        (page.to !== '/security' || user?.role === 'ADMIN') &&
        (kw === '' ||
          page.label.toLowerCase().includes(kw) ||
          page.hint.toLowerCase().includes(kw) ||
          page.keywords.toLowerCase().includes(kw)),
    ).slice(0, kw === '' ? 6 : 8)

    const flat: PaletteItem[] = [
      ...matchedStocks.map((stock) => ({ kind: 'stock' as const, key: `s-${stock.id}`, stock })),
      ...matchedLibrary.map((item) => ({ kind: 'library' as const, key: `l-${item.id}`, item })),
      ...matchedPages.map((page) => ({ kind: 'page' as const, key: `p-${page.to}`, page })),
    ]

    return {
      stockHits: matchedStocks,
      libraryHits: matchedLibrary,
      pageHits: matchedPages,
      flatItems: flat,
    }
  }, [query, stocksQuery.data, libraryQuery.data])

  useEffect(() => {
    setActiveIndex(0)
  }, [query])

  const executeItem = (target: PaletteItem) => {
    onClose()
    if (target.kind === 'stock') {
      openCompany({
        market: target.stock.market,
        secid: target.stock.secid,
        name: target.stock.name,
        stockId: target.stock.id,
      })
      return
    }
    if (target.kind === 'library') {
      if (target.item.valuationId !== null) {
        navigate(`/research/library?valuationId=${target.item.valuationId}`)
      } else if (target.item.reportId !== null) {
        navigate(`/research/library?reportId=${target.item.reportId}`)
      } else {
        navigate(`/research/library?sourceType=${target.item.sourceType}`)
      }
      return
    }
    navigate(target.page.to)
  }

  useEffect(() => {
    if (!open) {
      return
    }
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault()
        onClose()
        return
      }
      if (event.key === 'ArrowDown') {
        event.preventDefault()
        setActiveIndex((current) => (flatItems.length === 0 ? 0 : (current + 1) % flatItems.length))
        return
      }
      if (event.key === 'ArrowUp') {
        event.preventDefault()
        setActiveIndex((current) =>
          flatItems.length === 0 ? 0 : (current - 1 + flatItems.length) % flatItems.length,
        )
        return
      }
      if (event.key === 'Enter' && flatItems[activeIndex] !== undefined) {
        event.preventDefault()
        executeItem(flatItems[activeIndex])
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [open, flatItems, activeIndex])

  if (!open) {
    return null
  }

  let cursor = -1

  return (
    <div
      className="fixed inset-0 z-[65] flex items-start justify-center bg-black/50 px-4 pt-[12vh] backdrop-blur-sm"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          onClose()
        }
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="全局搜索与快捷跳转"
        className="w-full max-w-2xl animate-dialog-in overflow-hidden rounded-card border border-line bg-panel shadow-pop"
      >
        <div className="flex items-center gap-3 border-b border-line px-4 py-3">
          <svg
            aria-hidden="true"
            width="16"
            height="16"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            strokeWidth="2"
            className="shrink-0 text-fg-muted"
          >
            <circle cx="11" cy="11" r="8" />
            <path d="m21 21-4.3-4.3" />
          </svg>
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder="搜索自选股名称/代码、投研成果或快捷跳转页面…"
            className="w-full bg-transparent text-sm text-fg placeholder:text-fg-muted focus:outline-none"
          />
          <button
            type="button"
            onClick={onClose}
            className="shrink-0 rounded border border-line bg-surface px-2 py-0.5 text-xs text-fg-muted hover:text-fg"
          >
            Esc
          </button>
        </div>

        <div className="max-h-[60vh] overflow-y-auto p-3 space-y-3">
          {stockHits.length > 0 && (
            <div>
              <div className="px-2 pb-1.5 text-xs font-semibold text-fg-muted">
                自选股（回车或点击查看公司上下文）
              </div>
              <div className="space-y-1">
                {stockHits.map((stock) => {
                  cursor += 1
                  const active = cursor === activeIndex
                  const changePct = stock.quote?.changePct !== null && stock.quote?.changePct !== undefined
                    ? Number(stock.quote.changePct)
                    : null
                  return (
                    <button
                      key={`s-${stock.id}`}
                      type="button"
                      onClick={() => executeItem({ kind: 'stock', key: `s-${stock.id}`, stock })}
                      className={`flex w-full items-center justify-between gap-3 rounded-lg px-3 py-2 text-left transition ${
                        active ? 'bg-selected' : 'hover:bg-surface'
                      }`}
                    >
                      <div className="min-w-0">
                        <span className="font-semibold text-fg">{stock.name}</span>
                        <span className="num ml-2 text-xs text-fg-muted">
                          {stock.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(stock.secid)}
                        </span>
                      </div>
                      <div className="num shrink-0 text-xs">
                        {stock.quote?.last == null ? (
                          <span className="text-fg-muted">—</span>
                        ) : (
                          <span className="flex items-center gap-2">
                            <span className="font-semibold text-fg">
                              {stock.currency} {formatNumber(stock.quote.last)}
                            </span>
                            {changePct !== null && Number.isFinite(changePct) && (
                              <span className={trendClass(changePct)}>{formatSignedPct(changePct)}</span>
                            )}
                          </span>
                        )}
                      </div>
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {libraryHits.length > 0 && (
            <div>
              <div className="px-2 pb-1.5 text-xs font-semibold text-fg-muted">投研成果库</div>
              <div className="space-y-1">
                {libraryHits.map((item) => {
                  cursor += 1
                  const active = cursor === activeIndex
                  return (
                    <button
                      key={`l-${item.id}`}
                      type="button"
                      onClick={() => executeItem({ kind: 'library', key: `l-${item.id}`, item })}
                      className={`flex w-full items-center justify-between gap-3 rounded-lg px-3 py-2 text-left transition ${
                        active ? 'bg-selected' : 'hover:bg-surface'
                      }`}
                    >
                      <span className="truncate text-sm text-fg">{item.title}</span>
                      <span className="shrink-0 rounded bg-ai-bg px-2 py-0.5 text-xs font-medium text-ai">
                        {RESEARCH_SOURCE_LABELS[item.sourceType] ?? item.sourceType}
                      </span>
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {pageHits.length > 0 && (
            <div>
              <div className="px-2 pb-1.5 text-xs font-semibold text-fg-muted">页面直达</div>
              <div className="grid gap-1 sm:grid-cols-2">
                {pageHits.map((page) => {
                  cursor += 1
                  const active = cursor === activeIndex
                  return (
                    <button
                      key={`p-${page.to}`}
                      type="button"
                      onClick={() => executeItem({ kind: 'page', key: `p-${page.to}`, page })}
                      className={`flex items-center justify-between gap-2 rounded-lg px-3 py-2 text-left transition ${
                        active ? 'bg-selected' : 'hover:bg-surface'
                      }`}
                    >
                      <span className="text-sm font-medium text-fg">{page.label}</span>
                      <span className="truncate text-xs text-fg-muted">{page.hint}</span>
                    </button>
                  )
                })}
              </div>
            </div>
          )}

          {flatItems.length === 0 && (
            <div className="py-8 text-center text-sm text-fg-muted">未找到匹配的股票、成果或页面</div>
          )}
        </div>

        <div className="flex items-center justify-between border-t border-line bg-surface px-4 py-2 text-xs text-fg-muted">
          <span>↑↓ 选择 · Enter 打开 · Esc 关闭</span>
          <span>Ctrl / ⌘ + K 随时呼出</span>
        </div>
      </div>
    </div>
  )
}
