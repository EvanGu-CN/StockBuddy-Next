import { useMemo } from 'react'
import type {
  Currency,
  CurrencySummary,
  Holding,
  HoldingTransaction,
  Stock,
} from '../../api/types'
import { EMPTY, formatDateTime, formatMoney, formatNumber, trendClass } from '../../lib/format'

export interface PortfolioInsightsProps {
  holdings: Holding[]
  stockByKey: Map<string, Stock>
  summaryQuotes?: Record<string, number> | null
  quotesAsOf?: string | null
  transactions: HoldingTransaction[]
  summaries: CurrencySummary[]
}

const CURRENCY_TITLES: Record<Currency, string> = {
  CNY: 'A 股账户（CNY）',
  HKD: '港股账户（HKD）',
}

export default function PortfolioInsights({
  holdings,
  stockByKey,
  summaryQuotes,
  quotesAsOf,
  transactions,
  summaries,
}: PortfolioInsightsProps) {
  const activeHoldings = useMemo(
    () => holdings.filter((item) => item.quantity > 0),
    [holdings],
  )

  const byCurrency = useMemo(() => {
    const currencies: Currency[] = ['CNY', 'HKD']
    return currencies
      .map((currency) => {
        const list = activeHoldings.filter((item) => item.currency === currency)
        const summary = summaries.find((item) => item.currency === currency)
        const txList = transactions.filter((tx) => tx.currency === currency)

        const rows = list.map((holding) => {
          const key = `${holding.market}:${holding.secid}`
          const fromSummary = summaryQuotes?.[key]
          const matched = stockByKey.get(key)
          const rawLast = matched?.quote?.last
          const livePrice =
            summaryQuotes !== null && summaryQuotes !== undefined
              ? typeof fromSummary === 'number' && Number.isFinite(fromSummary) && fromSummary > 0
                ? fromSummary
                : null
              : rawLast !== null && rawLast !== undefined && Number.isFinite(Number(rawLast))
                ? Number(rawLast)
                : null
          const marketValue = livePrice !== null ? livePrice * holding.quantity : holding.costValue
          const pnl = livePrice !== null ? (livePrice - holding.averageCost) * holding.quantity : null
          return {
            holding,
            livePrice,
            marketValue,
            pnl,
          }
        })

        const totalValue = rows.reduce((sum, r) => sum + r.marketValue, 0)
        const maxAbsPnl = Math.max(
          1,
          ...rows.map((r) => (r.pnl === null ? 0 : Math.abs(r.pnl))),
        )
        const sortedByWeight = [...rows].sort((a, b) => b.marketValue - a.marketValue)
        const hhi =
          totalValue > 0
            ? sortedByWeight.reduce((acc, r) => acc + Math.pow(r.marketValue / totalValue, 2), 0)
            : 0

        let dividends = 0
        let fees = 0
        let realized = 0
        for (const tx of txList) {
          if (tx.txType === 'DIVIDEND') {
            dividends += tx.cashAmount ?? tx.quantity * tx.price
          }
          fees += tx.fee ?? 0
          if (tx.realizedPnl !== null) {
            realized += tx.realizedPnl
          }
        }

        return {
          currency,
          summary,
          rows,
          sortedByWeight,
          totalValue,
          maxAbsPnl,
          hhi,
          dividends,
          fees,
          realized,
        }
      })
      .filter((bucket) => bucket.rows.length > 0 || (bucket.summary?.cash ?? 0) > 0)
  }, [activeHoldings, stockByKey, summaryQuotes, transactions, summaries])

  if (byCurrency.length === 0) {
    return (
      <div className="card py-12 text-center text-sm text-fg-muted">
        暂无持仓数据，录入持仓与流水后将按币种生成盈亏归因与集中度图表。
      </div>
    )
  }

  return (
    <div className="space-y-6">
      <div className="rounded-xl border border-line bg-surface px-4 py-2.5 text-xs text-fg-muted">
        严格遵守 A/H 分币种独立统计（CNY / HKD 不混算）；未加入自选或缺少现价的持仓，市值暂按成本口径并标注「行情缺失」。
        {quotesAsOf != null && quotesAsOf !== '' && (
          <span className="ml-1">
            · 行情快照时点 {formatDateTime(quotesAsOf)}（与持仓总览、持仓表共用同一快照）
          </span>
        )}
      </div>

      {byCurrency.map((bucket) => (
        <section key={bucket.currency} className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 className="text-base font-bold text-fg">{CURRENCY_TITLES[bucket.currency]}</h2>
            <div className="num flex flex-wrap gap-3 text-xs text-fg-muted">
              <span>累计分红 {formatMoney(bucket.dividends, bucket.currency)}</span>
              <span>累计费用 {formatMoney(bucket.fees, bucket.currency)}</span>
              <span>
                已实现{' '}
                <strong className={trendClass(bucket.realized)}>
                  {formatMoney(bucket.realized, bucket.currency)}
                </strong>
              </span>
            </div>
          </div>

          <div className="grid gap-4 lg:grid-cols-2">
            {/* 个股浮动盈亏贡献 */}
            <div className="card space-y-3">
              <h3 className="text-sm font-bold text-fg">个股浮动盈亏贡献</h3>
              {bucket.rows.length === 0 ? (
                <div className="py-6 text-center text-xs text-fg-muted">暂无在持标的</div>
              ) : (
                <div className="space-y-2.5 text-xs">
                  {bucket.rows.map(({ holding, pnl }) => {
                    const widthPct =
                      pnl === null
                        ? 0
                        : Math.max(6, Math.round((Math.abs(pnl) / bucket.maxAbsPnl) * 100))
                    return (
                      <div key={holding.id} className="space-y-1">
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-semibold text-fg">{holding.stockName}</span>
                          <span className={`num font-semibold ${trendClass(pnl)}`}>
                            {pnl === null ? `${EMPTY} 行情缺失` : formatMoney(pnl, bucket.currency)}
                          </span>
                        </div>
                        <div className="h-2.5 w-full overflow-hidden rounded bg-surface">
                          {pnl !== null && (
                            <div
                              className={`h-full rounded ${pnl > 0 ? 'bg-up' : pnl < 0 ? 'bg-down' : 'bg-line'}`}
                              style={{ width: `${widthPct}%` }}
                            />
                          )}
                        </div>
                      </div>
                    )
                  })}
                </div>
              )}
            </div>

            {/* 持仓集中度 */}
            <div className="card space-y-3">
              <div className="flex items-center justify-between gap-2">
                <h3 className="text-sm font-bold text-fg">持仓集中度与权重分布</h3>
                <span
                  className="num text-xs text-fg-muted"
                  title="赫芬达尔指数（0–10,000），单一持仓为 10,000，数值越低越分散"
                >
                  HHI {formatNumber(Math.round(bucket.hhi * 10000), 0)} ·{' '}
                  {bucket.hhi >= 0.45 ? '高度集中' : bucket.hhi >= 0.25 ? '适中' : '较分散'}
                </span>
              </div>
              {bucket.sortedByWeight.length === 0 ? (
                <div className="py-6 text-center text-xs text-fg-muted">暂无在持标的</div>
              ) : (
                <div className="space-y-2.5 text-xs">
                  {bucket.sortedByWeight.map(({ holding, marketValue }) => {
                    const totalAssets = (bucket.summary?.cash ?? 0) + bucket.totalValue
                    const stockWeight =
                      bucket.totalValue > 0 ? (marketValue / bucket.totalValue) * 100 : 0
                    const assetWeight =
                      totalAssets > 0 ? (marketValue / totalAssets) * 100 : 0
                    return (
                      <div key={`w-${holding.id}`} className="space-y-1">
                        <div className="flex items-center justify-between gap-2">
                          <span className="font-semibold text-fg">{holding.stockName}</span>
                          <span className="num text-fg-muted">
                            总资产 {assetWeight.toFixed(1)}% · 股票内 {stockWeight.toFixed(1)}% ·{' '}
                            {formatMoney(marketValue, bucket.currency)}
                          </span>
                        </div>
                        <div className="h-2 w-full overflow-hidden rounded-full bg-line">
                          <div
                            className="h-full rounded-full bg-ai"
                            style={{ width: `${Math.min(100, Math.round(assetWeight))}%` }}
                          />
                        </div>
                      </div>
                    )
                  })}
                  {(bucket.summary?.cash ?? 0) > 0 && bucket.totalValue > 0 && (
                    <div className="flex items-center justify-between border-t border-line pt-2 text-fg-muted">
                      <span>可用现金缓冲</span>
                      <span className="num">
                        {(((bucket.summary?.cash ?? 0) / ((bucket.summary?.cash ?? 0) + bucket.totalValue)) * 100).toFixed(1)}%
                        {' · '}
                        {formatMoney(bucket.summary?.cash ?? 0, bucket.currency)}
                      </span>
                    </div>
                  )}
                </div>
              )}
            </div>
          </div>
        </section>
      ))}
    </div>
  )
}
