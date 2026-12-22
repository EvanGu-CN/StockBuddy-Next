import { useEffect, useMemo, useState } from 'react'
import { Link } from 'react-router-dom'
import type { Holding, HoldingTransaction, Stock } from '../../api/types'
import { EMPTY, formatMoney, formatMoneyPrice, formatNumber, formatPrice, formatSignedPct, trendClass } from '../../lib/format'
import { displayStockCode } from '../../lib/stockCode'
import { useCompanyDrawer } from '../CompanyDrawer'
import PriceLadderRuler from '../PriceLadderRuler'

const TX_LABELS: Record<string, string> = {
  OPENING: '期初建仓',
  BUY: '买入',
  SELL: '卖出',
  DIVIDEND: '分红',
  FEE: '费用',
  ADJUSTMENT: '调整',
}

export interface HoldingDrawerProps {
  holding: Holding | null
  matchedStock: Stock | null
  quotePrice?: number | null
  currencyMarketValue: number
  transactions: HoldingTransaction[]
  onClose: () => void
  onOpenTrade: (holdingId: number) => void
  onEditHolding: (holding: Holding) => void
  onDeleteHolding: (holding: Holding) => void
  onSaveTargetWeight: (holding: Holding, targetWeightPct: number | null) => Promise<void>
}

export default function HoldingDrawer({
  holding,
  matchedStock,
  quotePrice,
  currencyMarketValue,
  transactions,
  onClose,
  onOpenTrade,
  onEditHolding,
  onDeleteHolding,
  onSaveTargetWeight,
}: HoldingDrawerProps) {
  const { openCompany } = useCompanyDrawer()
  const [weightDraft, setWeightDraft] = useState('')
  const [savingWeight, setSavingWeight] = useState(false)

  useEffect(() => {
    if (holding === null) {
      return
    }
    setWeightDraft(holding.targetWeightPct === null ? '' : String(holding.targetWeightPct))
  }, [holding])

  useEffect(() => {
    if (holding === null) {
      return
    }
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = previousOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [holding, onClose])

  const holdingTx = useMemo(() => {
    if (holding === null) {
      return []
    }
    return transactions.filter((tx) => tx.holdingId === holding.id).slice(0, 5)
  }, [holding, transactions])

  if (holding === null) {
    return null
  }

  const rawLast = matchedStock?.quote?.last
  const livePrice =
    typeof quotePrice === 'number' && Number.isFinite(quotePrice) && quotePrice > 0
      ? quotePrice
      : rawLast !== null && rawLast !== undefined && Number.isFinite(Number(rawLast))
        ? Number(rawLast)
        : null
  const marketValue = livePrice !== null ? livePrice * holding.quantity : holding.costValue
  const unrealizedPnl = livePrice !== null ? (livePrice - holding.averageCost) * holding.quantity : null
  const unrealizedPct =
    unrealizedPnl !== null && holding.costValue > 0
      ? (unrealizedPnl / holding.costValue) * 100
      : null
  const actualWeightPct =
    currencyMarketValue > 0 ? (marketValue / currencyMarketValue) * 100 : 0
  const parsedTarget = weightDraft.trim() === '' ? null : Number(weightDraft)
  const targetDiffAmt =
    parsedTarget !== null && Number.isFinite(parsedTarget) && currencyMarketValue > 0
      ? ((parsedTarget - actualWeightPct) / 100) * currencyMarketValue
      : null

  const saveWeight = async () => {
    if (weightDraft.trim() !== '' && (!Number.isFinite(parsedTarget) || (parsedTarget ?? 0) < 0 || (parsedTarget ?? 0) > 100)) {
      return
    }
    setSavingWeight(true)
    try {
      await onSaveTargetWeight(holding, parsedTarget)
    } finally {
      setSavingWeight(false)
    }
  }

  return (
    <div
      className="fixed inset-0 z-[60] flex justify-end bg-black/55 backdrop-blur-sm"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          onClose()
        }
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label={`${holding.stockName} 持仓详情`}
        style={{ backgroundColor: 'rgb(var(--sb-panel))' }}
        className="relative isolate flex h-full w-full max-w-[520px] flex-col border-l border-line bg-panel shadow-pop"
      >
        <div className="flex items-start justify-between gap-3 border-b border-line px-5 py-4">
          <div>
            <div className="flex items-center gap-2">
              <h2 className="text-lg font-bold text-fg">{holding.stockName}</h2>
              <span className="pill bg-surface text-fg-muted">
                {holding.market === 'A_SHARE' ? 'A股' : '港股'} · {holding.currency}
              </span>
            </div>
            <div className="num mt-1 text-xs text-fg-muted">
              {displayStockCode(holding.secid)} · 持股 {formatNumber(holding.quantity, 0)} 股 · 均价{' '}
              {formatPrice(holding.averageCost, holding.currency)}
            </div>
          </div>
          <button type="button" className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs" onClick={onClose}>
            关闭
          </button>
        </div>

        <div className="flex-1 space-y-4 overflow-y-auto px-5 py-4 text-xs">
          {/* 市值与盈亏摘要 */}
          <div className="grid grid-cols-2 gap-3">
            <div className="rounded-xl border border-line bg-surface p-3">
              <div className="text-fg-muted">现价 / 市值</div>
              <div className="num mt-1 text-base font-bold text-fg">
                {livePrice === null ? '行情缺失' : formatMoneyPrice(livePrice, holding.currency)}
              </div>
              <div className="num mt-0.5 text-fg-muted">
                {livePrice === null
                  ? `按成本 ${formatMoney(holding.costValue, holding.currency)}`
                  : `市值 ${formatMoney(marketValue, holding.currency)}`}
              </div>
            </div>
            <div className="rounded-xl border border-line bg-surface p-3">
              <div className="text-fg-muted">浮动盈亏</div>
              <div className={`num mt-1 text-base font-bold ${trendClass(unrealizedPnl)}`}>
                {unrealizedPnl === null ? EMPTY : formatMoney(unrealizedPnl, holding.currency)}
              </div>
              <div className={`num mt-0.5 ${trendClass(unrealizedPct)}`}>
                {unrealizedPct === null ? '需自选行情计算' : formatSignedPct(unrealizedPct)}
              </div>
            </div>
          </div>

          {/* 成本线 vs 自选买卖档位标尺 */}
          <section className="rounded-xl border border-line bg-panel p-4 space-y-3">
            <div className="flex items-center justify-between gap-2">
              <h3 className="font-bold text-fg">持仓成本 vs 自选执行档位（只读对照）</h3>
              {matchedStock?.decision && (
                <span className="pill bg-ai-bg text-ai">{matchedStock.decision.label}</span>
              )}
            </div>
            {matchedStock ? (
              <>
                <PriceLadderRuler
                  price={livePrice}
                  costPrice={holding.averageCost}
                  buyPrices={[
                    matchedStock.buyPrice1,
                    matchedStock.buyPrice2,
                    matchedStock.buyPrice3,
                    matchedStock.buyPrice4,
                    matchedStock.buyPrice5,
                  ]}
                  sellPrices={[
                    matchedStock.sellPrice1,
                    matchedStock.sellPrice2,
                    matchedStock.sellPrice3,
                    matchedStock.sellPrice4,
                    matchedStock.sellPrice5,
                  ]}
                  buyLevelsCount={matchedStock.buyLevelsCount}
                  sellLevelsCount={matchedStock.sellLevelsCount}
                  currency={holding.currency}
                />
                <p className="text-fg-muted">
                  注：黑点为最新现价，玫瑰色竖线为您的移动平均成本；持仓操作不会改写自选买卖档位。
                </p>
              </>
            ) : (
              <div className="rounded-lg bg-surface p-3 text-fg-muted">
                该标的尚未加入「自选与计划」，无法关联买卖档位标尺与实时行情。
              </div>
            )}
          </section>

          {/* 目标仓位规划 */}
          <section className="rounded-xl border border-line bg-panel p-4 space-y-2.5">
            <div className="flex items-center justify-between">
              <h3 className="font-bold text-fg">目标仓位与调仓参考（{holding.currency} 含现金总资产口径）</h3>
              <span className="num text-fg-muted">占同币种总资产 {actualWeightPct.toFixed(1)}%</span>
            </div>
            <div className="flex items-center gap-2">
              <input
                type="number"
                step="0.5"
                min="0"
                max="100"
                className="input num"
                placeholder="目标权重 %，如 25"
                value={weightDraft}
                onChange={(event) => setWeightDraft(event.target.value)}
              />
              <button
                type="button"
                className="btn-ghost shrink-0"
                disabled={savingWeight}
                onClick={() => void saveWeight()}
              >
                {savingWeight ? '保存…' : '保存目标'}
              </button>
            </div>
            {targetDiffAmt !== null && (
              <div className="rounded-lg bg-surface px-3 py-2 text-fg-muted">
                {Math.abs(targetDiffAmt) < 100
                  ? '当前仓位接近目标比例'
                  : targetDiffAmt > 0
                    ? `低于目标，参考可补仓约 ${formatMoney(targetDiffAmt, holding.currency)}`
                    : `高于目标，参考可减仓约 ${formatMoney(Math.abs(targetDiffAmt), holding.currency)}`}
              </div>
            )}
          </section>

          {/* 最近 5 笔流水 */}
          <section className="rounded-xl border border-line bg-panel p-4 space-y-2">
            <h3 className="font-bold text-fg">最近交易流水</h3>
            {holdingTx.length === 0 ? (
              <div className="py-3 text-center text-fg-muted">暂无该持仓流水记录</div>
            ) : (
              <div className="divide-y divide-line">
                {holdingTx.map((tx) => (
                  <div key={tx.id} className="flex items-center justify-between py-2">
                    <div>
                      <span className="font-semibold text-fg">
                        {TX_LABELS[tx.txType] ?? tx.txType}
                      </span>
                      <span className="num ml-2 text-fg-muted">{tx.tradeDate}</span>
                      {tx.note && <div className="text-fg-muted">{tx.note}</div>}
                    </div>
                    <div className="num text-right">
                      <div className="text-fg">
                        {tx.txType === 'DIVIDEND' || tx.txType === 'FEE'
                          ? formatMoney(tx.cashAmount ?? tx.quantity * tx.price, tx.currency)
                          : tx.quantity > 0
                            ? `${formatNumber(tx.quantity, 0)} 股 @ ${formatPrice(tx.price, tx.currency)}`
                            : tx.cashAmount !== null
                              ? formatMoney(tx.cashAmount, tx.currency)
                              : EMPTY}
                      </div>
                      {tx.realizedPnl !== null && (
                        <div className={trendClass(tx.realizedPnl)}>
                          已实现 {formatMoney(tx.realizedPnl, tx.currency)}
                        </div>
                      )}
                    </div>
                  </div>
                ))}
              </div>
            )}
          </section>
        </div>

        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-line px-5 py-3.5">
          <div className="flex flex-wrap gap-1.5">
            <button
              type="button"
              className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
              onClick={() => {
                onClose()
                onEditHolding(holding)
              }}
            >
              编辑
            </button>
            <Link
              to={
                matchedStock
                  ? `/watchlist?stockId=${matchedStock.id}`
                  : `/watchlist?market=${encodeURIComponent(holding.market)}&secid=${encodeURIComponent(holding.secid)}`
              }
              onClick={onClose}
              className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
            >
              改档位
            </Link>
            <Link
              to={matchedStock ? `/valuation?stocks=${matchedStock.id}` : '/valuation'}
              onClick={onClose}
              className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
            >
              AI 估值
            </Link>
            <Link
              to={`/research?market=${encodeURIComponent(holding.market)}&secid=${encodeURIComponent(holding.secid)}`}
              onClick={onClose}
              className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
            >
              深度研报
            </Link>
            <button
              type="button"
              className="btn-danger min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
              onClick={() => onDeleteHolding(holding)}
            >
              删除
            </button>
          </div>
          <div className="flex gap-1.5">
            <button
              type="button"
              className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
              onClick={() => {
                onClose()
                openCompany({
                  market: holding.market,
                  secid: holding.secid,
                  name: holding.stockName,
                  stockId: holding.stockId ?? matchedStock?.id ?? null,
                })
              }}
            >
              公司上下文
            </button>
            <button
              type="button"
              className="btn-primary min-h-[30px] whitespace-nowrap px-3 py-1 text-xs"
              onClick={() => {
                onClose()
                onOpenTrade(holding.id)
              }}
            >
              记一笔
            </button>
          </div>
        </div>
      </div>
    </div>
  )
}
