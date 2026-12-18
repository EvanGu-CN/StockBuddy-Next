import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef } from 'react'
import { api } from '../../api/client'
import type { EvalRun } from '../../api/types'
import { errorText } from '../../lib/errors'
import echarts from '../../lib/echarts'
import { EMPTY, formatDateTime } from '../../lib/format'
import { useTheme } from '../../lib/theme'
import QueryGate from '../QueryGate'
import { useToast } from '../Toast'

export function formatEvalPercent(value: number | null | undefined): string {
  return value === null || value === undefined ? EMPTY : `${value.toFixed(1)}%`
}

function deltaText(current: number | null | undefined, previous: number | null | undefined): string {
  if (current === null || current === undefined || previous === null || previous === undefined) {
    return EMPTY
  }
  const diff = current - previous
  return `${diff > 0 ? '+' : ''}${diff.toFixed(1)}`
}

function deltaTone(current: number | null | undefined, previous: number | null | undefined): string {
  if (current === null || current === undefined || previous === null || previous === undefined) {
    return 'text-fg-muted'
  }
  const diff = current - previous
  if (Math.abs(diff) < 0.05) {
    return 'text-fg-muted'
  }
  return diff > 0 ? 'text-success' : 'text-danger'
}

/** 最近 10 次基线；四条指标对应 O-03 核心离线 Eval 指标，缺失值保持 null（绝不补零）。 */
function EvalChart({ runs }: { runs: EvalRun[] }) {
  const ref = useRef<HTMLDivElement | null>(null)
  const { theme } = useTheme()
  const ordered = useMemo(() => runs.slice(0, 10).reverse(), [runs])

  useEffect(() => {
    const element = ref.current
    if (element === null || ordered.length === 0) {
      return
    }
    const isDark = theme === 'dark'
    const textColor = isDark ? '#9aa1b0' : '#646a73'
    const axisLineColor = isDark ? '#2c2e38' : '#e6e8ec'
    const splitLineColor = isDark ? 'rgba(154, 161, 176, 0.14)' : 'rgba(100, 106, 115, 0.14)'
    const tooltipBg = isDark ? '#1b1c22' : '#ffffff'
    const tooltipText = isDark ? '#f0f1f4' : '#1f2329'

    const chart = echarts.init(element)
    chart.setOption({
      backgroundColor: 'transparent',
      grid: { left: 48, right: 20, top: 44, bottom: 32 },
      tooltip: {
        trigger: 'axis',
        confine: true,
        backgroundColor: tooltipBg,
        borderColor: axisLineColor,
        textStyle: { color: tooltipText, fontSize: 12 },
      },
      legend: {
        textStyle: { color: textColor, fontSize: 11 },
        top: 0,
        itemWidth: 14,
        itemHeight: 8,
      },
      xAxis: {
        type: 'category',
        data: ordered.map((run) => `#${run.id}`),
        axisLabel: { color: textColor, fontSize: 11 },
        axisLine: { lineStyle: { color: axisLineColor } },
      },
      yAxis: {
        type: 'value',
        max: 100,
        axisLabel: { color: textColor, fontSize: 11, formatter: '{value}%' },
        splitLine: { lineStyle: { color: splitLineColor } },
      },
      series: [
        {
          name: '成功率',
          type: 'bar',
          data: ordered.map((run) => run.successRate ?? null),
          itemStyle: { color: isDark ? '#60a5fa' : '#2563eb', borderRadius: [4, 4, 0, 0] },
        },
        {
          name: '拒答正确率',
          type: 'bar',
          data: ordered.map((run) => run.refusalAccuracy ?? null),
          itemStyle: { color: isDark ? '#34d399' : '#16a34a', borderRadius: [4, 4, 0, 0] },
        },
        {
          name: '契约通过率',
          type: 'bar',
          data: ordered.map((run) => run.contractPassRate ?? null),
          itemStyle: { color: isDark ? '#e89aa8' : '#a15664', borderRadius: [4, 4, 0, 0] },
        },
        {
          name: '引用覆盖率',
          type: 'line',
          smooth: true,
          connectNulls: false,
          data: ordered.map((run) => run.avgGroundingScore ?? null),
          itemStyle: { color: isDark ? '#fbbf24' : '#d97706' },
          lineStyle: { width: 2 },
          symbolSize: 6,
        },
      ],
    })
    const onResize = () => chart.resize()
    window.addEventListener('resize', onResize)
    return () => {
      window.removeEventListener('resize', onResize)
      chart.dispose()
    }
  }, [ordered, theme])

  if (ordered.length === 0) {
    return (
      <div className="flex h-64 items-center justify-center rounded-xl border border-dashed border-line text-xs text-fg-muted">
        暂无离线质量评测结果
      </div>
    )
  }
  return <div ref={ref} className="h-64 w-full" />
}

function EvalKpiStrip({ latest, previous }: { latest: EvalRun; previous: EvalRun | null }) {
  const cards = [
    {
      label: '成功率（应成功用例）',
      current: latest.successRate,
      prev: previous?.successRate,
    },
    {
      label: '拒答正确率（无有效证据）',
      current: latest.refusalAccuracy,
      prev: previous?.refusalAccuracy,
      extra: `${latest.refusedCases ?? EMPTY}/${latest.expectedRefusalCases ?? EMPTY} 例`,
    },
    {
      label: '契约校验通过率',
      current: latest.contractPassRate,
      prev: previous?.contractPassRate,
    },
    {
      label: '证据引用覆盖率',
      current: latest.avgGroundingScore,
      prev: previous?.avgGroundingScore,
    },
  ]

  return (
    <div className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">
      {cards.map((card) => (
        <div key={card.label} className="rounded-xl border border-line bg-surface/70 px-3.5 py-3">
          <div className="text-[11px] font-medium text-fg-muted">{card.label}</div>
          <div className="mt-1.5 flex items-baseline justify-between gap-2">
            <span className="num text-2xl font-bold text-fg">{formatEvalPercent(card.current)}</span>
            {previous !== null ? (
              <span className={`num text-xs font-semibold ${deltaTone(card.current, card.prev)}`}>
                {deltaText(card.current, card.prev)}pp vs #{previous.id}
              </span>
            ) : card.extra !== undefined ? (
              <span className="num text-[11px] text-fg-muted">{card.extra}</span>
            ) : null}
          </div>
          {previous !== null && card.extra !== undefined && (
            <div className="mt-0.5 text-[10px] text-fg-muted">拒答样本：{card.extra}</div>
          )}
        </div>
      ))}
    </div>
  )
}

/** 最近两次基线对比 + 最近 5 次明细。 */
function EvalHistory({ runs }: { runs: EvalRun[] }) {
  if (runs.length === 0) {
    return null
  }
  const latest = runs[0]
  const previous = runs[1] ?? null
  const rows = runs.slice(0, 5)

  return (
    <div className="space-y-3">
      {previous !== null ? (
        <div className="rounded-xl border border-line bg-surface/60 px-3 py-2 text-[11px] text-fg-muted">
          <span className="font-semibold text-fg">
            #{latest.id} vs #{previous.id}：
          </span>
          <span className="ml-1">
            平均 tokens <span className="num font-medium text-fg">{latest.avgTotalTokens ?? EMPTY}</span>
            <span className="num ml-1">(vs {previous.avgTotalTokens ?? EMPTY})</span>
            {' · '}
            平均耗时{' '}
            <span className="num font-medium text-fg">
              {latest.avgLatencyMs === null || latest.avgLatencyMs === undefined
                ? EMPTY
                : latest.avgLatencyMs === 0
                  ? '<1 ms'
                  : `${latest.avgLatencyMs} ms`}
            </span>
            {' · '}
            用例数 <span className="num font-medium text-fg">{latest.caseCount}</span>
          </span>
        </div>
      ) : (
        <div className="rounded-xl border border-dashed border-line px-3 py-2 text-[11px] text-fg-muted">
          再运行一次即可看到「改动前后」的差值对比（pp 百分点与耗时变化）。
        </div>
      )}

      <div className="overflow-x-auto rounded-xl border border-line">
        <table className="w-full min-w-[740px] text-center text-xs">
          <thead className="border-b border-line bg-surface text-[11px] uppercase tracking-wider text-fg-muted">
            <tr>
              <th className="px-3 py-2.5 text-center">#</th>
              <th className="px-3 py-2.5 text-center">运行时间</th>
              <th className="px-3 py-2.5 text-center">成功率</th>
              <th className="px-3 py-2.5 text-center">拒答正确率</th>
              <th className="px-3 py-2.5 text-center">契约通过率</th>
              <th className="px-3 py-2.5 text-center">引用覆盖</th>
              <th className="px-3 py-2.5 text-center">平均 tokens</th>
              <th className="px-3 py-2.5 text-center">平均耗时</th>
              <th className="px-3 py-2.5 text-center">引擎</th>
            </tr>
          </thead>
          <tbody className="text-fg">
            {rows.map((run) => (
              <tr key={run.id} className="table-row">
                <td className="num px-3 py-2.5 text-center align-middle text-fg-muted">#{run.id}</td>
                <td className="px-3 py-2.5 text-center align-middle text-fg-muted">{formatDateTime(run.createdAt)}</td>
                <td className="num px-3 py-2.5 text-center align-middle">{formatEvalPercent(run.successRate)}</td>
                <td className="num px-3 py-2.5 text-center align-middle">
                  {formatEvalPercent(run.refusalAccuracy)}
                  <span className="ml-1 text-[10px] text-fg-muted">
                    ({run.refusedCases ?? EMPTY}/{run.expectedRefusalCases ?? EMPTY})
                  </span>
                </td>
                <td className="num px-3 py-2.5 text-center align-middle">{formatEvalPercent(run.contractPassRate)}</td>
                <td className="num px-3 py-2.5 text-center align-middle">{formatEvalPercent(run.avgGroundingScore)}</td>
                <td className="num px-3 py-2.5 text-center align-middle text-fg-muted">{run.avgTotalTokens ?? EMPTY}</td>
                <td className="num px-3 py-2.5 text-center align-middle text-fg-muted">
                  {run.avgLatencyMs === null || run.avgLatencyMs === undefined
                    ? EMPTY
                    : run.avgLatencyMs === 0
                      ? '<1 ms'
                      : `${run.avgLatencyMs} ms`}
                </td>
                <td className="px-3 py-2.5 text-center align-middle font-mono text-[10px] text-fg-muted">{run.engineVersion}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  )
}

/**
 * 30 股固定离线 Eval 基准面板：主题自适应 ECharts 趋势图 + KPI 对比卡片 + 最近 5 次明细。
 */
export default function EvalPanel() {
  const queryClient = useQueryClient()
  const toast = useToast()

  const evalQuery = useQuery({
    queryKey: ['eval-runs'],
    queryFn: api.eval.runs,
    retry: false,
  })

  const runEval = useMutation({
    mutationFn: api.eval.run,
    onSuccess: (run) => {
      toast.success(
        `离线评测完成 #${run.id}：成功率 ${formatEvalPercent(run.successRate)} · 拒答 ${formatEvalPercent(run.refusalAccuracy)} · 契约 ${formatEvalPercent(run.contractPassRate)}`,
      )
      void queryClient.invalidateQueries({ queryKey: ['eval-runs'] })
    },
    onError: (err) => toast.error(errorText(err, '运行离线评测失败')),
  })

  return (
    <section className="card space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0 flex-1">
          <h2 className="text-base font-bold text-fg">离线质量评测基准（固定 30 股）</h2>
          <p className="mt-1 text-xs leading-relaxed text-fg-muted">
            指标：成功率（只统计应成功用例）、拒答正确率、结构校验通过率、证据引用覆盖率、平均令牌与耗时。
            使用脚本化模拟与本地资料检索，不调用外部模型、不消耗积分、不读写自选档位；同一时间只允许一次评测。
          </p>
        </div>
        <button
          type="button"
          className="btn-primary shrink-0 !text-xs"
          disabled={runEval.isPending}
          onClick={() => runEval.mutate()}
        >
          {runEval.isPending ? '评测运行中…' : '运行 30 股基线评测'}
        </button>
      </div>

      <QueryGate
        query={evalQuery}
        compact
        isEmpty={(runs) => runs.length === 0}
        empty={
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-dashed border-line bg-surface/40 px-4 py-4 text-xs text-fg-muted">
            <span>还没有基线：点击「运行 30 股基线评测」生成第一条结果，再运行一次即可对比改动前后差异。</span>
            <button
              type="button"
              className="btn-ghost shrink-0 !text-xs"
              disabled={runEval.isPending}
              onClick={() => runEval.mutate()}
            >
              生成第一条基线
            </button>
          </div>
        }
      >
        {(runs) => (
          <div className="space-y-4">
            <EvalKpiStrip latest={runs[0]} previous={runs[1] ?? null} />
            <div className="rounded-xl border border-line bg-surface/35 p-3">
              <EvalChart runs={runs} />
            </div>
            <EvalHistory runs={runs} />
          </div>
        )}
      </QueryGate>
    </section>
  )
}
