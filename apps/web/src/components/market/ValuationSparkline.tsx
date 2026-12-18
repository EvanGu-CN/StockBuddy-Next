import { useEffect, useRef } from 'react'
import type { IndexValuationPoint } from '../../api/types'
import echarts from '../../lib/echarts'
import { useTheme } from '../../lib/theme'

/**
 * 指数估值序列迷你走势：只画源里非空的 peg 点，缺失点不补零、不连线。
 * 后端按交易日倒序返回，这里反转成时间正序，并随浅色/深色主题自适应配色。
 */
export default function ValuationSparkline({
  points,
  height = 160,
}: {
  points: IndexValuationPoint[]
  height?: number
}) {
  const containerRef = useRef<HTMLDivElement | null>(null)
  const { theme } = useTheme()

  useEffect(() => {
    const element = containerRef.current
    if (element === null) {
      return
    }
    const usable = points.filter((point) => point.peg !== null).slice().reverse()
    if (usable.length === 0) {
      return
    }
    const isDark = theme === 'dark'
    const labelColor = isDark ? '#9aa1b0' : '#646a73'
    const splitLineColor = isDark ? 'rgba(154, 161, 176, 0.14)' : 'rgba(100, 106, 115, 0.14)'
    const axisLineColor = isDark ? '#2c2e38' : '#e6e8ec'
    const lineColor = isDark ? '#60a5fa' : '#2563eb'
    const areaColor = isDark ? 'rgba(96, 165, 250, 0.14)' : 'rgba(37, 99, 235, 0.10)'

    const chart = echarts.init(element, undefined, { renderer: 'canvas' })
    chart.setOption({
      animation: false,
      backgroundColor: 'transparent',
      grid: { left: 44, right: 12, top: 12, bottom: 24 },
      tooltip: {
        trigger: 'axis',
        confine: true,
        backgroundColor: isDark ? '#1b1c22' : '#ffffff',
        borderColor: axisLineColor,
        textStyle: { color: isDark ? '#f0f1f4' : '#1f2329', fontSize: 12 },
      },
      xAxis: {
        type: 'category',
        data: usable.map((point) => point.tradeDate),
        boundaryGap: false,
        axisLabel: { color: labelColor, fontSize: 10 },
        axisLine: { lineStyle: { color: axisLineColor } },
      },
      yAxis: {
        type: 'value',
        scale: true,
        axisLabel: { color: labelColor, fontSize: 10 },
        splitLine: { lineStyle: { color: splitLineColor } },
      },
      series: [
        {
          type: 'line',
          showSymbol: false,
          lineStyle: { width: 1.8, color: lineColor },
          areaStyle: { color: areaColor },
          data: usable.map((point) => point.peg),
        },
      ],
    })
    const onResize = () => chart.resize()
    window.addEventListener('resize', onResize)
    return () => {
      window.removeEventListener('resize', onResize)
      chart.dispose()
    }
  }, [points, theme])

  if (points.every((point) => point.peg === null)) {
    return null
  }
  return <div ref={containerRef} style={{ height }} className="w-full" />
}
