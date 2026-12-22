import { EMPTY, formatNumber } from '../lib/format'

export interface PriceLadderRulerProps {
  price: number | null
  buyPrices: (number | null)[]
  sellPrices: (number | null)[]
  buyLevelsCount: number
  sellLevelsCount: number
  costPrice?: number | null
  currency?: string
  compact?: boolean
}

function validPrice(value: number | null | undefined): value is number {
  return typeof value === 'number' && Number.isFinite(value) && value > 0
}

function formatTick(value: number): string {
  return formatNumber(value, value >= 200 ? 0 : 2)
}

/**
 * 水平价格水位标尺：把现价（以及可选的持仓成本）映射到有效买 1..5 与卖 1..5 档位区间。
 * 仅展示启用档位（1..buyLevelsCount / 1..sellLevelsCount），休眠档不参与刻度范围计算。
 */
export default function PriceLadderRuler({
  price,
  buyPrices,
  sellPrices,
  buyLevelsCount,
  sellLevelsCount,
  costPrice = null,
  currency = '',
  compact = false,
}: PriceLadderRulerProps) {
  const activeBuys = buyPrices.slice(0, Math.max(1, buyLevelsCount)).filter(validPrice)
  const activeSells = sellPrices.slice(0, Math.max(1, sellLevelsCount)).filter(validPrice)

  if (activeBuys.length === 0 && activeSells.length === 0) {
    return <span className="text-xs text-fg-muted">{EMPTY} 未设档位</span>
  }

  const anchors: number[] = [...activeBuys, ...activeSells]
  if (validPrice(price)) {
    anchors.push(price)
  }
  if (validPrice(costPrice)) {
    anchors.push(costPrice)
  }

  const rawMin = Math.min(...anchors)
  const rawMax = Math.max(...anchors)
  const span = Math.max(rawMax - rawMin, rawMax * 0.05, 0.01)
  const min = rawMin - span * 0.06
  const max = rawMax + span * 0.06
  const pct = (value: number) => Math.max(2, Math.min(98, ((value - min) / (max - min)) * 100))

  const b1 = activeBuys[0]
  const s1 = activeSells[0]
  const b1Pct = b1 !== undefined ? pct(b1) : 0
  const s1Pct = s1 !== undefined ? pct(s1) : 100
  const curPct = validPrice(price) ? pct(price) : null
  const costPct = validPrice(costPrice) ? pct(costPrice) : null
  const prefix = currency ? `${currency} ` : ''

  return (
    <div className={compact ? 'mx-auto w-36 min-w-[136px]' : 'w-full'}>
      <div className={`relative rounded-full bg-line ${compact ? 'h-2' : 'h-2.5'}`}>
        {b1 !== undefined && (
          <div
            className="absolute inset-y-0 left-0 rounded-l-full bg-down/30"
            style={{ width: `${b1Pct}%` }}
            title={`买区 ≤ ${prefix}${formatTick(b1)}`}
          />
        )}
        {s1 !== undefined && (
          <div
            className="absolute inset-y-0 right-0 rounded-r-full bg-up/30"
            style={{ width: `${Math.max(0, 100 - s1Pct)}%` }}
            title={`卖区 ≥ ${prefix}${formatTick(s1)}`}
          />
        )}

        {activeBuys.map((value, index) => (
          <span
            key={`b-${index}`}
            className="absolute top-0 bottom-0 w-px bg-down/70"
            style={{ left: `${pct(value)}%` }}
            title={`买${index + 1} ${prefix}${formatNumber(value)}`}
          />
        ))}
        {activeSells.map((value, index) => (
          <span
            key={`s-${index}`}
            className="absolute top-0 bottom-0 w-px bg-up/70"
            style={{ left: `${pct(value)}%` }}
            title={`卖${index + 1} ${prefix}${formatNumber(value)}`}
          />
        ))}

        {costPct !== null && validPrice(costPrice) && (
          <span
            className="absolute -bottom-1 -top-1 w-0.5 rounded-full bg-ai"
            style={{ left: `${costPct}%` }}
            title={`持仓成本 ${prefix}${formatNumber(costPrice)}`}
          />
        )}

        {curPct !== null && validPrice(price) && (
          <span
            className={`absolute top-1/2 -translate-x-1/2 -translate-y-1/2 rounded-full border-2 border-panel bg-primary shadow-sm ${
              compact ? 'h-3 w-3' : 'h-3.5 w-3.5'
            }`}
            style={{ left: `${curPct}%` }}
            title={`现价 ${prefix}${formatNumber(price)}`}
          />
        )}
      </div>

      <div className="num mt-1.5 flex items-center justify-between gap-2 text-xs text-fg-muted">
        <span>{b1 !== undefined ? `买1 ${formatTick(b1)}` : '买 —'}</span>
        {!compact && validPrice(costPrice) && (
          <span className="font-medium text-ai">成本 {formatTick(costPrice)}</span>
        )}
        <span>{s1 !== undefined ? `卖1 ${formatTick(s1)}` : '卖 —'}</span>
      </div>
    </div>
  )
}
