import { useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../../api/client'
import type { Market, Stock, StockCandidate } from '../../api/types'
import {
  currencyOfMarket,
  displayCodeFromSecid,
  isValidSecidForMarket,
  marketLabel,
  marketShortTag,
  subjectKey,
  type ResearchSubject,
} from '../../lib/ragIngest'

interface ResearchSubjectBarProps {
  subject: ResearchSubject
  onSelectSubject: (next: ResearchSubject) => void
  watchlist: Stock[]
  watchlistLoading?: boolean
  docCountByKey: Map<string, number>
}

interface MergedCandidate extends ResearchSubject {
  board: string | null
  inWatchlist: boolean
}

export default function ResearchSubjectBar({
  subject,
  onSelectSubject,
  watchlist,
  watchlistLoading = false,
  docCountByKey,
}: ResearchSubjectBarProps) {
  const containerRef = useRef<HTMLDivElement>(null)
  const searchSeqRef = useRef(0)

  const [query, setQuery] = useState('')
  const [dropdownOpen, setDropdownOpen] = useState(false)
  const [remoteItems, setRemoteItems] = useState<StockCandidate[]>([])
  const [remoteLoading, setRemoteLoading] = useState(false)
  const [remoteDegraded, setRemoteDegraded] = useState(false)

  // 离线兜底：默认折叠手动 secid 表单，仅在无法联想时展开
  const [manualOpen, setManualOpen] = useState(false)
  const [manualMarket, setManualMarket] = useState<Market>(subject.market)
  const [manualSecid, setManualSecid] = useState('')
  const [manualName, setManualName] = useState('')
  const [manualError, setManualError] = useState<string | null>(null)

  const activeKey = subjectKey(subject.market, subject.secid)
  const activeDocCount = docCountByKey.get(activeKey) ?? 0
  const activeCurrency = subject.currency ?? currencyOfMarket(subject.market)

  // 本地自选匹配（即时响应，不等待网络）
  const localMatches = useMemo<MergedCandidate[]>(() => {
    const trimmed = query.trim().toLowerCase()
    if (!trimmed) {
      return []
    }
    return watchlist
      .filter((item) => {
        const code = displayCodeFromSecid(item.secid).toLowerCase()
        return (
          item.name.toLowerCase().includes(trimmed) ||
          item.secid.toLowerCase().includes(trimmed) ||
          code.includes(trimmed)
        )
      })
      .map((item) => ({
        market: item.market,
        secid: item.secid,
        stockName: item.name,
        currency: item.currency || currencyOfMarket(item.market),
        board: null,
        inWatchlist: true,
      }))
  }, [query, watchlist])

  // 250ms 防抖远端 resolve（保留 A/H 独立实体）
  useEffect(() => {
    const trimmed = query.trim()
    if (!trimmed) {
      setRemoteItems([])
      setRemoteLoading(false)
      setRemoteDegraded(false)
      return
    }

    let cancelled = false
    const seq = searchSeqRef.current + 1
    searchSeqRef.current = seq
    setRemoteLoading(true)

    const timer = window.setTimeout(() => {
      void api.stocks
        .resolve(trimmed)
        .then((res) => {
          if (cancelled || searchSeqRef.current !== seq) {
            return
          }
          setRemoteItems(res.items)
          setRemoteDegraded(res.sourceHealth === 'DOWN')
          setRemoteLoading(false)
        })
        .catch(() => {
          if (cancelled || searchSeqRef.current !== seq) {
            return
          }
          setRemoteItems([])
          setRemoteDegraded(true)
          setRemoteLoading(false)
        })
    }, 250)

    return () => {
      cancelled = true
      window.clearTimeout(timer)
    }
  }, [query])

  // 合并远端 + 本地自选候选，严格按 market:secid 去重（远端优先保留 board/inWatchlist）
  const candidates = useMemo<MergedCandidate[]>(() => {
    const byKey = new Map<string, MergedCandidate>()
    for (const item of remoteItems) {
      const key = subjectKey(item.market, item.secid)
      byKey.set(key, {
        market: item.market,
        secid: item.secid,
        stockName: item.name,
        currency: item.currency || currencyOfMarket(item.market),
        board: item.board,
        inWatchlist: item.inWatchlist,
      })
    }
    for (const local of localMatches) {
      const key = subjectKey(local.market, local.secid)
      if (!byKey.has(key)) {
        byKey.set(key, local)
      }
    }
    return Array.from(byKey.values())
  }, [localMatches, remoteItems])

  // 点击外部或按 Escape 关闭下拉
  useEffect(() => {
    function handleOutside(event: MouseEvent) {
      if (containerRef.current && !containerRef.current.contains(event.target as Node)) {
        setDropdownOpen(false)
      }
    }
    function handleKeyDown(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        setDropdownOpen(false)
      }
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleKeyDown)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleKeyDown)
    }
  }, [])

  function pickSubject(next: ResearchSubject) {
    onSelectSubject({
      market: next.market,
      secid: next.secid,
      stockName: next.stockName,
      currency: next.currency ?? currencyOfMarket(next.market),
    })
    setQuery('')
    setDropdownOpen(false)
    setManualOpen(false)
    setManualError(null)
  }

  function submitManual() {
    const trimmedSecid = manualSecid.trim()
    const trimmedName = manualName.trim()
    if (!isValidSecidForMarket(manualMarket, trimmedSecid)) {
      setManualError(
        manualMarket === 'HK_STOCK'
          ? '港股 secid 格式应为 116.xxxxx（如 116.00700）'
          : 'A 股 secid 格式应为 0/1/2.xxxxxx（如 1.600519）',
      )
      return
    }
    if (!trimmedName) {
      setManualError('请输入股票名称')
      return
    }
    pickSubject({
      market: manualMarket,
      secid: trimmedSecid,
      stockName: trimmedName,
      currency: currencyOfMarket(manualMarket),
    })
    setManualSecid('')
    setManualName('')
  }

  return (
    <section className="card space-y-3" aria-label="当前研究标的上下文">
      <div className="flex flex-col gap-3 lg:flex-row lg:items-center lg:justify-between">
        {/* 当前锁定标的 */}
        <div className="flex flex-wrap items-center gap-2.5 min-w-0">
          <span className="text-xs font-medium text-slate-400 shrink-0">当前研究标的</span>
          <div className="flex flex-wrap items-center gap-2 rounded-xl border border-brand/40 bg-ink/60 px-3 py-1.5">
            <span
              className={`pill ${
                subject.market === 'HK_STOCK'
                  ? 'bg-violet-500/20 text-violet-300'
                  : 'bg-brand/20 text-brand'
              }`}
            >
              {marketLabel(subject.market)}
            </span>
            <span className="text-sm font-bold text-white">{subject.stockName}</span>
            <span className="num text-xs text-slate-300">{displayCodeFromSecid(subject.secid)}</span>
            <span className="num text-xs text-slate-500">· {activeCurrency}</span>
            <span className="num rounded-full border border-line bg-panel px-2 py-0.5 text-xs text-slate-200">
              已入库 {activeDocCount} 份
            </span>
          </div>
          <span className="num text-xs text-slate-500">secid: {subject.secid}</span>
        </div>

        {/* 模糊搜索框 */}
        <div ref={containerRef} className="relative w-full lg:w-80 shrink-0">
          <div className="flex items-center rounded-control border border-line bg-ink/70 px-3 py-1.5 focus-within:border-brand/70 focus-within:ring-2 focus-within:ring-brand/20 transition">
            <input
              type="text"
              value={query}
              onFocus={() => setDropdownOpen(true)}
              onChange={(event) => {
                setQuery(event.target.value)
                setDropdownOpen(true)
              }}
              placeholder="搜股票名 / 代码切换（A/H 独立）"
              aria-label="搜索股票名或代码切换研究标的"
              className="w-full bg-transparent text-xs text-slate-100 placeholder:text-slate-500 outline-none"
            />
            {query !== '' && (
              <button
                type="button"
                onClick={() => {
                  setQuery('')
                  setRemoteItems([])
                }}
                aria-label="清空搜索"
                className="ml-1 text-xs text-slate-400 hover:text-white"
              >
                ✕
              </button>
            )}
          </div>

          {dropdownOpen && (
            <div className="absolute left-0 right-0 z-30 mt-1.5 overflow-hidden rounded-xl border border-line bg-panel shadow-pop">
              <div className="flex items-center justify-between border-b border-line/80 bg-ink/60 px-3 py-1.5 text-xs text-slate-400">
                <span>{remoteLoading ? '检索标的中…' : '标的联想（A/H 独立实体）'}</span>
                {remoteDegraded && <span className="text-amber-300">行情源离线</span>}
              </div>

              {remoteDegraded && (
                <div className="border-b border-line/60 bg-amber-500/10 px-3 py-1.5 text-xs text-amber-300">
                  行情联想源暂不可用，已展示自选内匹配
                </div>
              )}

              {query.trim() === '' ? (
                <div className="px-3 py-3 text-xs text-slate-400">
                  输入股票简称或代码（如「平安」「00700」「600519」），两地上市将独立展示。
                </div>
              ) : candidates.length === 0 && !remoteLoading ? (
                <div className="px-3 py-4 text-center text-xs text-slate-400">
                  未找到匹配的 A 股或港股标的
                </div>
              ) : (
                <div className="max-h-60 divide-y divide-line/60 overflow-y-auto">
                  {candidates.map((item) => {
                    const key = subjectKey(item.market, item.secid)
                    const isCurrent = key === activeKey
                    return (
                      <button
                        key={key}
                        type="button"
                        onClick={() => pickSubject(item)}
                        className="flex w-full items-center justify-between gap-2 px-3 py-2 text-left transition hover:bg-white/[0.04]"
                      >
                        <div className="flex min-w-0 items-center gap-2">
                          <span
                            className={`pill shrink-0 ${
                              item.market === 'HK_STOCK'
                                ? 'bg-violet-500/20 text-violet-300'
                                : 'bg-brand/20 text-brand'
                            }`}
                          >
                            {marketLabel(item.market)}
                          </span>
                          <span className="truncate text-xs font-semibold text-slate-100">
                            {item.stockName}
                          </span>
                          <span className="num text-xs text-slate-400">
                            {displayCodeFromSecid(item.secid)}
                          </span>
                        </div>
                        <div className="flex shrink-0 items-center gap-1.5 text-xs">
                          <span className="num text-slate-500">{item.currency}</span>
                          {item.inWatchlist && (
                            <span className="pill bg-ink/70 text-slate-300 border border-line">
                              已在自选
                            </span>
                          )}
                          {isCurrent && <span className="text-brand font-semibold">当前</span>}
                        </div>
                      </button>
                    )
                  })}
                </div>
              )}

              {/* 默认折叠的离线手动 secid 兜底 */}
              <div className="border-t border-line/80 bg-ink/50 px-3 py-2">
                {!manualOpen ? (
                  <button
                    type="button"
                    onClick={() => {
                      setManualMarket(subject.market)
                      setManualError(null)
                      setManualOpen(true)
                    }}
                    className="text-xs text-slate-400 hover:text-brand"
                  >
                    找不到标的？手动输入 secid
                  </button>
                ) : (
                  <div className="space-y-2">
                    <div className="flex items-center justify-between text-xs text-slate-400">
                      <span>手动指定标的</span>
                      <button
                        type="button"
                        onClick={() => {
                          setManualOpen(false)
                          setManualError(null)
                        }}
                        className="text-slate-500 hover:text-slate-200"
                      >
                        收起
                      </button>
                    </div>
                    <div className="grid grid-cols-2 gap-2">
                      <select
                        className="input py-1 text-xs"
                        value={manualMarket}
                        onChange={(event) => setManualMarket(event.target.value as Market)}
                      >
                        <option value="A_SHARE">A 股</option>
                        <option value="HK_STOCK">港股</option>
                      </select>
                      <input
                        className="input num py-1 text-xs"
                        placeholder={manualMarket === 'HK_STOCK' ? '116.00700' : '1.600519'}
                        value={manualSecid}
                        onChange={(event) => setManualSecid(event.target.value)}
                      />
                    </div>
                    <div className="flex gap-2">
                      <input
                        className="input py-1 text-xs"
                        placeholder="股票名称（如 贵州茅台）"
                        value={manualName}
                        onChange={(event) => setManualName(event.target.value)}
                      />
                      <button
                        type="button"
                        onClick={submitManual}
                        className="btn-primary shrink-0 px-3 py-1 text-xs"
                      >
                        确定
                      </button>
                    </div>
                    {manualError !== null && (
                      <div className="text-xs text-red-300">{manualError}</div>
                    )}
                  </div>
                )}
              </div>
            </div>
          )}
        </div>
      </div>

      {/* 自选股快捷切换胶囊 */}
      <div className="flex flex-wrap items-center gap-2 pt-0.5">
        <span className="text-xs text-slate-400 shrink-0">自选快捷切换：</span>
        {watchlistLoading && (
          <span className="text-xs text-slate-500">读取自选股…</span>
        )}
        {!watchlistLoading && watchlist.length === 0 && (
          <span className="text-xs text-slate-500">暂无自选股，可通过右侧搜索框切换任意标的</span>
        )}
        {watchlist.map((item) => {
          const key = subjectKey(item.market, item.secid)
          const isCurrent = key === activeKey
          const count = docCountByKey.get(key) ?? 0
          return (
            <button
              key={key}
              type="button"
              onClick={() =>
                pickSubject({
                  market: item.market,
                  secid: item.secid,
                  stockName: item.name,
                  currency: item.currency || currencyOfMarket(item.market),
                })
              }
              className={`inline-flex items-center gap-1.5 rounded-full border px-3 py-1 text-xs font-medium transition ${
                isCurrent
                  ? 'border-brand bg-brand text-ink font-semibold'
                  : 'border-line bg-ink/50 text-slate-200 hover:border-brand/50'
              }`}
            >
              <span>{item.name}</span>
              <span className="num opacity-80">
                {marketShortTag(item.market)}·{displayCodeFromSecid(item.secid)}
              </span>
              {count > 0 && <span className="num opacity-85">({count})</span>}
            </button>
          )
        })}
      </div>
    </section>
  )
}
