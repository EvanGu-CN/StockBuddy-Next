import echarts, { type EChartsType } from '../lib/echarts'
import { useEffect, useMemo, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react'
import type { KlineSeries } from '../api/types'
import { displayStockCode, klineRangeLabel } from '../lib/stockCode'
import { useTheme } from '../lib/theme'

/** Chinese market convention: up = red, down = green. */
const UP_COLOR = '#ef4444'
const DOWN_COLOR = '#22c55e'
const AI_COLOR = '#38bdf8'

const MIN_SPAN = 10

interface ZoomWindow {
  start: number
  end: number
}

function toNumber(value: string | number | null | undefined): number | null {
  if (value === null || value === undefined || value === '') {
    return null
  }
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

function formatPrice(value: string | null | undefined): string {
  const parsed = toNumber(value)
  return parsed === null ? '—' : String(Number(parsed.toFixed(3)))
}

function LegendItem({ color, label, dashed = false }: { color: string; label: string; dashed?: boolean }) {
  return (
    <span className="inline-flex items-center gap-1">
      <span
        aria-hidden="true"
        className="inline-block h-0 w-3 border-t-2"
        style={{ borderColor: color, borderTopStyle: dashed ? 'dashed' : 'solid' }}
      />
      <span>{label}</span>
    </span>
  )
}

interface ChartProps {
  weightedValue: number | null
  buy: number[]
  sell: number[]
  /** Real daily bars plus the caller's own overlay; when absent the ladder view is used. */
  kline?: KlineSeries | null
  stockName?: string | null
  height?: number
  onRetry?: () => void
  retrying?: boolean
}

export default function ValuationChart({
  weightedValue,
  buy,
  sell,
  kline = null,
  stockName = null,
  height = 300,
  onRetry,
  retrying = false,
}: ChartProps) {
  const { theme } = useTheme()
  const isDark = theme === 'dark'
  const aiLineColor = isDark ? AI_COLOR : '#2563eb'
  const aiTextColor = isDark ? '#7dd3fc' : '#1d4ed8'
  const ref = useRef<HTMLDivElement | null>(null)
  const chartRef = useRef<EChartsType | null>(null)
  const zoomRef = useRef<ZoomWindow>({ start: 0, end: 100 })
  const dataKeyRef = useRef<string>('')
  const [zoomWindow, setZoomWindow] = useState<ZoomWindow>({ start: 0, end: 100 })

  const hasKline = kline !== null && kline.points.length > 0
  const chartDates =
    kline === null
      ? []
      : kline.points
          .filter((point) => toNumber(point.open) !== null && toNumber(point.close) !== null)
          .map((point) => point.date)
  const band = kline?.overlay?.valuation ?? null
  const [showBuy, setShowBuy] = useState(true)
  const [showSell, setShowSell] = useState(true)
  const [showAi, setShowAi] = useState(true)
  const [fitAllLevels, setFitAllLevels] = useState(false)

  const offCanvasLevels = useMemo(() => {
    if (kline === null || kline.points.length === 0) return { above: [] as string[], below: [] as string[] }
    const lows = kline.points.map((p) => toNumber(p.low)).filter((v): v is number => v !== null)
    const highs = kline.points.map((p) => toNumber(p.high)).filter((v): v is number => v !== null)
    if (lows.length === 0 || highs.length === 0) return { above: [], below: [] }
    const cMin = Math.min(...lows)
    const cMax = Math.max(...highs)
    const pad = Math.max((cMax - cMin) * 0.12, 0.01)
    const yLo = cMin - pad
    const yHi = cMax + pad
    if (fitAllLevels) return { above: [], below: [] }
    const above: string[] = []
    const below: string[] = []
    if (showSell) {
      for (const l of kline.overlay?.sellLevels ?? []) {
        const v = toNumber(l.price)
        if (v !== null && v > yHi) above.push(`卖${l.tier} ${formatPrice(l.price)} ↑`)
        if (v !== null && v < yLo) below.push(`卖${l.tier} ${formatPrice(l.price)} ↓`)
      }
    }
    if (showBuy) {
      for (const l of kline.overlay?.buyLevels ?? []) {
        const v = toNumber(l.price)
        if (v !== null && v < yLo) below.push(`买${l.tier} ${formatPrice(l.price)} ↓`)
        if (v !== null && v > yHi) above.push(`买${l.tier} ${formatPrice(l.price)} ↑`)
      }
    }
    return { above, below }
  }, [kline, showBuy, showSell, fitAllLevels])

  useEffect(() => {
    const element = ref.current
    if (element === null) {
      return
    }
    const chart = echarts.init(element, undefined, { renderer: 'canvas' })
    chartRef.current = chart

    // 切换标的或区间时回到全区间窗口；同一份数据重渲染不打断用户缩放。
    const dataKey = kline === null
      ? 'ladder'
      : `${kline.market}:${kline.secid}:${kline.range}:${kline.points.length}`
    if (dataKeyRef.current !== dataKey) {
      dataKeyRef.current = dataKey
      zoomRef.current = { start: 0, end: 100 }
      setZoomWindow({ start: 0, end: 100 })
    }

    const axisLineColor = isDark ? '#2c2e38' : '#e6e8ec'
    const axisLabelColor = isDark ? '#9aa1b0' : '#646a73'
    const splitLineColor = isDark ? 'rgba(154,161,176,0.14)' : 'rgba(100,106,115,0.14)'
    const tooltipBg = isDark ? 'rgba(27,28,34,0.96)' : 'rgba(255,255,255,0.98)'
    const tooltipBorder = isDark ? 'rgba(148,163,184,0.25)' : '#e6e8ec'
    const tooltipText = isDark ? '#f0f1f4' : '#1f2329'
    const pointerLabelBg = isDark ? 'rgba(30,41,59,0.96)' : 'rgba(31,35,41,0.9)'
    const aiBandBg = isDark ? 'rgba(56,189,248,0.10)' : 'rgba(37,99,235,0.08)'

    if (kline !== null && kline.points.length > 0) {
      const points = kline.points.filter(
        (point) => toNumber(point.open) !== null && toNumber(point.close) !== null,
      )
      const dates = points.map((point) => point.date)
      // ECharts candlestick order: [open, close, low, high]
      const candles = points.map((point) => [
        toNumber(point.open) ?? 0,
        toNumber(point.close) ?? 0,
        toNumber(point.low) ?? 0,
        toNumber(point.high) ?? 0,
      ])

      const overlay = kline.overlay
      const bandLow = showAi ? toNumber(band?.low) : null
      const bandHigh = showAi ? toNumber(band?.high) : null
      const weighted = showAi ? toNumber(band?.weightedValue) : null

      const rawLow = Math.min(...candles.map((c) => c[2]))
      const rawHigh = Math.max(...candles.map((c) => c[3]))
      const candlePad = Math.max((rawHigh - rawLow) * 0.12, 0.01)
      let yMinVal = rawLow - candlePad
      let yMaxVal = rawHigh + candlePad
      if (fitAllLevels) {
        const extraPrices: number[] = []
        if (showBuy) {
          for (const l of overlay?.buyLevels ?? []) {
            const v = toNumber(l.price)
            if (v !== null) extraPrices.push(v)
          }
        }
        if (showSell) {
          for (const l of overlay?.sellLevels ?? []) {
            const v = toNumber(l.price)
            if (v !== null) extraPrices.push(v)
          }
        }
        if (weighted !== null) extraPrices.push(weighted)
        if (bandLow !== null) extraPrices.push(bandLow)
        if (bandHigh !== null) extraPrices.push(bandHigh)
        if (extraPrices.length > 0) {
          yMinVal = Math.min(yMinVal, ...extraPrices)
          yMaxVal = Math.max(yMaxVal, ...extraPrices)
          const extraPad = Math.max((yMaxVal - yMinVal) * 0.05, 0.01)
          yMinVal -= extraPad
          yMaxVal += extraPad
        }
      }

      const rawLevels: { y: number; text: string; color: string; type: 'dashed' | 'solid'; width: number }[] = []
      if (showBuy) {
        for (const level of overlay?.buyLevels ?? []) {
          const y = toNumber(level.price)
          if (y !== null && (fitAllLevels || (y >= yMinVal && y <= yMaxVal))) {
            rawLevels.push({ y, text: `买${level.tier} ${formatPrice(level.price)}`, color: DOWN_COLOR, type: 'dashed', width: 1 })
          }
        }
      }
      if (showSell) {
        for (const level of overlay?.sellLevels ?? []) {
          const y = toNumber(level.price)
          if (y !== null && (fitAllLevels || (y >= yMinVal && y <= yMaxVal))) {
            rawLevels.push({ y, text: `卖${level.tier} ${formatPrice(level.price)}`, color: UP_COLOR, type: 'dashed', width: 1 })
          }
        }
      }
      if (weighted !== null && (fitAllLevels || (weighted >= yMinVal && weighted <= yMaxVal))) {
        rawLevels.push({ y: weighted, text: `AI ${formatPrice(band?.weightedValue ?? null)}`, color: aiLineColor, type: 'solid', width: 1.5 })
      }
      // Vertical anti-collision offset for right-axis labels
      const plotPx = Math.max(120, height - 86)
      const pxPerUnit = plotPx / Math.max(yMaxVal - yMinVal, 0.01)
      rawLevels.sort((a, b) => b.y - a.y)
      const offsets: number[] = rawLevels.map(() => 0)
      for (let i = 1; i < rawLevels.length; i += 1) {
        const prevPx = (rawLevels[i - 1].y - yMinVal) * pxPerUnit + offsets[i - 1]
        const currPx = (rawLevels[i].y - yMinVal) * pxPerUnit
        const gap = prevPx - currPx
        if (gap < 15) {
          offsets[i] = -(15 - gap)
        }
      }

      const markLines = rawLevels.map((lvl, idx) => ({
        yAxis: lvl.y,
        lineStyle: { color: lvl.color, type: lvl.type, width: lvl.width, opacity: 0.9 },
        label: {
          formatter: lvl.text,
          color: lvl.color === aiLineColor ? aiTextColor : lvl.color,
          fontSize: 10,
          position: 'end' as const,
          distance: 6,
          offset: [0, -offsets[idx]],
        },
      }))

      chart.setOption({
        backgroundColor: 'transparent',
        animation: false,
        grid: { left: 52, right: 92, top: 28, bottom: 58 },
        tooltip: {
          trigger: 'axis',
          axisPointer: {
            type: 'cross',
            lineStyle: { color: 'rgba(148,163,184,0.45)', width: 1, type: 'dashed' },
            crossStyle: { color: isDark ? 'rgba(56,189,248,0.6)' : 'rgba(37,99,235,0.55)', width: 1, type: 'dashed' },
            label: {
              backgroundColor: pointerLabelBg,
              borderColor: isDark ? 'rgba(56,189,248,0.55)' : 'rgba(37,99,235,0.45)',
              borderWidth: 1,
              color: '#f8fafc',
              fontSize: 10,
            },
          },
          confine: true,
          backgroundColor: tooltipBg,
          borderColor: tooltipBorder,
          textStyle: { color: tooltipText, fontSize: 11 },
        },
        xAxis: {
          type: 'category',
          data: dates,
          axisLine: { lineStyle: { color: axisLineColor } },
          axisLabel: { color: axisLabelColor, fontSize: 10 },
          axisPointer: { label: { show: true } },
        },
        yAxis: {
          type: 'value',
          min: Number(yMinVal.toFixed(3)),
          max: Number(yMaxVal.toFixed(3)),
          axisLabel: { color: axisLabelColor, fontSize: 10 },
          splitLine: { lineStyle: { color: splitLineColor } },
          axisPointer: { label: { show: true } },
        },
        dataZoom: [
          {
            type: 'inside',
            start: zoomRef.current.start,
            end: zoomRef.current.end,
            zoomOnMouseWheel: true,
            moveOnMouseMove: true,
            moveOnMouseWheel: false,
          },
          {
            type: 'slider',
            start: zoomRef.current.start,
            end: zoomRef.current.end,
            height: 14,
            bottom: 8,
            borderColor: 'transparent',
            fillerColor: isDark ? 'rgba(56,189,248,0.15)' : 'rgba(37,99,235,0.12)',
            textStyle: { color: axisLabelColor, fontSize: 9 },
          },
        ],
        series: [
          {
            type: 'candlestick',
            name: `${kline.market} ${kline.secid}`,
            data: candles,
            barMaxWidth: 8,
            itemStyle: {
              color: UP_COLOR,
              color0: DOWN_COLOR,
              borderColor: UP_COLOR,
              borderColor0: DOWN_COLOR,
            },
            markLine:
              markLines.length > 0
                ? {
                    symbol: 'none',
                    silent: true,
                    data: markLines,
                  }
                : undefined,
            markArea:
              bandLow !== null && bandHigh !== null
                ? {
                    silent: true,
                    itemStyle: { color: aiBandBg },
                    label: {
                      show: false,
                    },
                    data: [[{ yAxis: bandLow }, { yAxis: bandHigh }]],
                  }
                : undefined,
          },
        ],
      })

      // 拖动 / 滚轮 / 双指缩放后同步窗口，键盘从当前位置继续平移或缩放。
      chart.on('dataZoom', () => {
        const option = chart.getOption() as { dataZoom?: { start?: number; end?: number }[] }
        const zoom = option.dataZoom?.[0]
        if (typeof zoom?.start === 'number' && typeof zoom?.end === 'number') {
          zoomRef.current = { start: zoom.start, end: zoom.end }
          setZoomWindow(zoomRef.current)
        }
      })
    } else {
      const levels = ['买5', '买4', '买3', '买2', '买1', '估值', '卖1', '卖2', '卖3', '卖4', '卖5']
      const points: (number | null)[] = [...[...buy].reverse(), weightedValue, ...sell]
      chart.setOption({
        backgroundColor: 'transparent',
        grid: { left: 46, right: 20, top: 24, bottom: 34 },
        tooltip: {
          trigger: 'axis',
          confine: true,
          backgroundColor: tooltipBg,
          borderColor: tooltipBorder,
          textStyle: { color: tooltipText, fontSize: 11 },
          axisPointer: { type: 'cross', label: { backgroundColor: pointerLabelBg, color: '#f8fafc' } },
        },
        xAxis: {
          type: 'category',
          data: levels,
          axisLine: { lineStyle: { color: axisLineColor } },
          axisLabel: { color: axisLabelColor, fontSize: 11 },
        },
        yAxis: {
          type: 'value',
          scale: true,
          axisLabel: { color: axisLabelColor },
          splitLine: { lineStyle: { color: splitLineColor } },
        },
        series: [
          {
            type: 'line',
            smooth: true,
            symbolSize: 7,
            data: points.map((value, index) => ({
              value,
              itemStyle: {
                color: index < 5 ? DOWN_COLOR : index === 5 ? aiLineColor : UP_COLOR,
              },
            })),
            lineStyle: { width: 2, color: aiLineColor },
            areaStyle: {
              color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
                { offset: 0, color: isDark ? 'rgba(56,189,248,0.25)' : 'rgba(37,99,235,0.18)' },
                { offset: 1, color: isDark ? 'rgba(56,189,248,0)' : 'rgba(37,99,235,0)' },
              ]),
            },
            markLine: {
              silent: true,
              symbol: 'none',
              lineStyle: { color: aiLineColor, type: 'dashed' },
              label: { color: aiTextColor, formatter: `估值 ${weightedValue ?? '-'}` },
              data: weightedValue === null ? [] : [{ yAxis: weightedValue }],
            },
          },
        ],
      })
    }

    const onResize = () => chart.resize()
    window.addEventListener('resize', onResize)
    return () => {
      window.removeEventListener('resize', onResize)
      chartRef.current = null
      chart.dispose()
    }
  }, [weightedValue, buy, sell, kline, band, theme, showBuy, showSell, showAi, fitAllLevels, height])

  const applyZoom = (rawStart: number, rawEnd: number) => {
    const chart = chartRef.current
    if (chart === null || !hasKline) return
    let s = Math.max(0, Math.min(100, rawStart))
    let e = Math.max(0, Math.min(100, rawEnd))
    if (e - s < MIN_SPAN) {
      const center = (s + e) / 2
      s = Math.max(0, center - MIN_SPAN / 2)
      e = Math.min(100, s + MIN_SPAN)
    }
    const rounded = { start: Number(s.toFixed(2)), end: Number(e.toFixed(2)) }
    zoomRef.current = rounded
    setZoomWindow(rounded)
    chart.dispatchAction({ type: 'dataZoom', start: rounded.start, end: rounded.end })
  }

  /** 键盘与鼠标/触屏共用同一个缩放窗口：← → 平移，↑ ↓ 缩放，Home 复位。 */
  const onKeyDown = (event: ReactKeyboardEvent<HTMLDivElement>) => {
    const chart = chartRef.current
    if (chart === null || !hasKline) {
      return
    }
    const { start, end } = zoomRef.current
    const span = end - start
    let next: ZoomWindow
    switch (event.key) {
      case 'ArrowLeft': {
        const shift = Math.min(span * 0.2, start)
        next = { start: start - shift, end: end - shift }
        break
      }
      case 'ArrowRight': {
        const shift = Math.min(span * 0.2, 100 - end)
        next = { start: start + shift, end: end + shift }
        break
      }
      case 'ArrowUp':
      case 'ArrowDown': {
        const nextSpan = event.key === 'ArrowUp'
          ? Math.max(MIN_SPAN, span * 0.8)
          : Math.min(100, span * 1.25)
        const center = (start + end) / 2
        const nextStart = Math.max(0, center - nextSpan / 2)
        next = { start: nextStart, end: Math.min(100, nextStart + nextSpan) }
        break
      }
      case 'Home':
        next = { start: 0, end: 100 }
        break
      default:
        return
    }
    event.preventDefault()
    const rounded = { start: Number(next.start.toFixed(2)), end: Number(next.end.toFixed(2)) }
    zoomRef.current = rounded
    setZoomWindow(rounded)
    chart.dispatchAction({ type: 'dataZoom', start: rounded.start, end: rounded.end })
  }

  if (kline !== null && kline.status !== 'OK' && kline.points.length === 0) {
    return (
      <div
        className="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed border-line bg-surface/40 px-4 text-center text-xs text-fg-muted"
        style={{ height }}
      >
        <span>
          {kline.status === 'DOWN'
            ? '行情源暂不可用，K 线稍后自动恢复（不会用估算值填充）'
            : '该标的暂无可用日 K 线'}
        </span>
        {onRetry !== undefined && (
          <button
            type="button"
            className="btn-ghost !min-h-[30px] !px-3 !py-1 !text-xs"
            disabled={retrying}
            onClick={onRetry}
          >
            {retrying ? '重试中…' : '重试加载 K 线'}
          </button>
        )}
      </div>
    )
  }

  if (
    (kline === null || kline.points.length === 0) &&
    weightedValue === null &&
    buy.length === 0 &&
    sell.length === 0
  ) {
    return (
      <div
        className="flex items-center justify-center rounded-xl border border-dashed border-line bg-surface/40 text-xs text-fg-muted"
        style={{ height }}
      >
        暂无估值区间；完成一次 AI 估值后展示参考买卖分档
      </div>
    )
  }

  const legend: { label: string; color: string; dashed?: boolean }[] = []
  if (hasKline) {
    if (band !== null && (band.low !== null || band.high !== null)) {
      legend.push({ label: 'AI 估值带', color: aiLineColor })
    }
    if (weightedValue !== null || (band?.weightedValue ?? null) !== null) {
      legend.push({ label: 'AI 加权现值', color: aiLineColor })
    }
    if ((kline?.overlay?.buyLevels.length ?? 0) > 0) {
      legend.push({ label: '买入档（绿虚线）', color: DOWN_COLOR, dashed: true })
    }
    if ((kline?.overlay?.sellLevels.length ?? 0) > 0) {
      legend.push({ label: '卖出档（红虚线）', color: UP_COLOR, dashed: true })
    }
  } else {
    if (buy.length > 0) {
      legend.push({ label: '买入档', color: DOWN_COLOR })
    }
    if (weightedValue !== null) {
      legend.push({ label: 'AI 加权现值', color: aiLineColor })
    }
    if (sell.length > 0) {
      legend.push({ label: '卖出档', color: UP_COLOR })
    }
  }

  const ariaLabel = hasKline && kline !== null
    ? [
        `${stockName?.trim() ? `${stockName.trim()} ` : ''}${displayStockCode(kline.secid)} 日 K 线，${klineRangeLabel(kline.range)}，共 ${chartDates.length} 根，红涨绿跌`,
        band?.low != null && band.high != null
          ? `AI 估值区间 ${formatPrice(band.low)} 至 ${formatPrice(band.high)}`
          : '无 AI 估值区间',
        `买入档 ${kline.overlay?.buyLevels.length ?? 0} 条，卖出档 ${kline.overlay?.sellLevels.length ?? 0} 条`,
        '方向键左右平移、上下缩放，Home 复位',
      ].join('；')
    : '买卖档位与 AI 加权现值示意图'

  return (
    <div>
      {hasKline ? (
        <div className="mb-2 flex flex-wrap items-center justify-between gap-2 text-[11px]">
          <div className="flex flex-wrap items-center gap-1.5" aria-label="图表图层开关">
            {(kline?.overlay?.buyLevels.length ?? 0) > 0 && (
              <button
                type="button"
                onClick={() => setShowBuy((v) => !v)}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2 py-0.5 transition ${
                  showBuy ? 'border-down/40 bg-down/10 text-down' : 'border-line bg-panel text-fg-muted opacity-60'
                }`}
              >
                <span className="inline-block h-0.5 w-3 border-t border-dashed border-current" />
                买档 ({kline?.overlay?.buyLevels.length ?? 0})
              </button>
            )}
            {(kline?.overlay?.sellLevels.length ?? 0) > 0 && (
              <button
                type="button"
                onClick={() => setShowSell((v) => !v)}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2 py-0.5 transition ${
                  showSell ? 'border-up/40 bg-up/10 text-up' : 'border-line bg-panel text-fg-muted opacity-60'
                }`}
              >
                <span className="inline-block h-0.5 w-3 border-t border-dashed border-current" />
                卖档 ({kline?.overlay?.sellLevels.length ?? 0})
              </button>
            )}
            {(weightedValue !== null || (band?.weightedValue ?? null) !== null) && (
              <button
                type="button"
                onClick={() => setShowAi((v) => !v)}
                className={`inline-flex items-center gap-1.5 rounded-full border px-2 py-0.5 transition ${
                  showAi ? 'border-ai-border bg-ai-bg text-ai' : 'border-line bg-panel text-fg-muted opacity-60'
                }`}
              >
                <span className="inline-block h-0.5 w-3 bg-current" />
                {band?.low != null && band.high != null
                  ? `AI 估值带 ${formatPrice(band.low)}~${formatPrice(band.high)}`
                  : 'AI 估值'}
              </button>
            )}
            {(offCanvasLevels.above.length > 0 || offCanvasLevels.below.length > 0 || fitAllLevels) && (
              <button
                type="button"
                onClick={() => setFitAllLevels((v) => !v)}
                className={`rounded-full border px-2 py-0.5 transition ${
                  fitAllLevels ? 'border-primary bg-surface font-medium text-fg' : 'border-line bg-panel text-fg-muted hover:text-fg'
                }`}
              >
                {fitAllLevels ? '仅看 K 线' : '显示全部档位'}
              </button>
            )}
          </div>
          <div className="flex items-center gap-1">
            <button
              type="button"
              className="rounded border border-line bg-panel px-2 py-0.5 text-fg-muted hover:text-fg"
              onClick={() => applyZoom(zoomRef.current.start + 10, zoomRef.current.end - 10)}
              aria-label="放大"
            >
              +
            </button>
            <button
              type="button"
              className="rounded border border-line bg-panel px-2 py-0.5 text-fg-muted hover:text-fg"
              onClick={() => applyZoom(zoomRef.current.start - 10, zoomRef.current.end + 10)}
              aria-label="缩小"
            >
              −
            </button>
            <button
              type="button"
              className="rounded border border-line bg-panel px-2 py-0.5 text-fg-muted hover:text-fg"
              onClick={() => applyZoom(0, 100)}
            >
              复位
            </button>
          </div>
        </div>
      ) : (
        legend.length > 0 && (
          <div
            className="mb-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-fg-muted"
            aria-label="图表图例"
          >
            {legend.map((item) => (
              <LegendItem key={item.label} color={item.color} label={item.label} dashed={item.dashed === true} />
            ))}
          </div>
        )
      )}
      {hasKline && offCanvasLevels.above.length > 0 && (
        <div className="mb-1 flex flex-wrap gap-1.5 text-[10px] text-up">
          <span className="text-fg-muted">图表上方还有：</span>
          {offCanvasLevels.above.map((label) => (
            <span key={label} className="num rounded bg-up/10 px-1.5 py-0.5">{label}</span>
          ))}
        </div>
      )}
      <div
        ref={ref}
        role="img"
        tabIndex={hasKline ? 0 : -1}
        aria-label={ariaLabel}
        aria-keyshortcuts={hasKline ? 'ArrowLeft ArrowRight ArrowUp ArrowDown Home' : undefined}
        onKeyDown={onKeyDown}
        className="rounded-lg outline-none"
        style={{ height }}
      />
      {hasKline && offCanvasLevels.below.length > 0 && (
        <div className="mt-1 flex flex-wrap gap-1.5 text-[10px] text-down">
          <span className="text-fg-muted">图表下方还有：</span>
          {offCanvasLevels.below.map((label) => (
            <span key={label} className="num rounded bg-down/10 px-1.5 py-0.5">{label}</span>
          ))}
        </div>
      )}
      {hasKline && (
        <div className="mt-1 flex flex-wrap items-center justify-between gap-2 text-[10px] text-fg-muted">
          <span>支持鼠标滚轮缩放、拖动平移，或键盘 ← → ↑ ↓ / Home 复位</span>
          <span className="num" aria-live="polite">
            显示范围：
            {Math.round(zoomWindow.start) <= 0 && Math.round(zoomWindow.end) >= 100
              ? '全部'
              : `${Math.round(zoomWindow.start)}%–${Math.round(zoomWindow.end)}%`}
          </span>
        </div>
      )}
    </div>
  )
}
