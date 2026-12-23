import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../../api/client'
import type { EvalCase, EvalRun, FeedbackItem } from '../../api/types'
import { errorText } from '../../lib/errors'
import echarts from '../../lib/echarts'
import { EMPTY, formatDateTime, formatNumber } from '../../lib/format'
import { displayStockCode } from '../../lib/stockCode'
import { useTheme } from '../../lib/theme'
import ErrorState from '../ErrorState'
import Modal from '../Modal'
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

/** 最近两次基线对比 + 最近 10 次明细（支持下钻查看单次样本明细）。 */
function EvalHistory({
  runs,
  onSelectRun,
}: {
  runs: EvalRun[]
  onSelectRun: (run: EvalRun) => void
}) {
  if (runs.length === 0) {
    return null
  }
  const latest = runs[0]
  const previous = runs[1] ?? null
  const rows = runs.slice(0, 10)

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
              <th className="px-3 py-2.5 text-center">模式</th>
              <th className="px-3 py-2.5 text-center">运行时间</th>
              <th className="px-3 py-2.5 text-center">成功率</th>
              <th className="px-3 py-2.5 text-center">拒答正确率</th>
              <th className="px-3 py-2.5 text-center">契约通过率</th>
              <th className="px-3 py-2.5 text-center">引用覆盖</th>
              <th className="px-3 py-2.5 text-center">平均 tokens</th>
              <th className="px-3 py-2.5 text-center">平均耗时</th>
              <th className="px-3 py-2.5 text-center">引擎</th>
              <th className="px-3 py-2.5 text-center">样本</th>
            </tr>
          </thead>
          <tbody className="text-fg">
            {rows.map((run) => (
              <tr key={run.id} className="table-row">
                <td className="num px-3 py-2.5 text-center align-middle text-fg-muted">#{run.id}</td>
                <td className="px-3 py-2.5 text-center align-middle">
                  <span
                    className={`pill ${
                      run.mode === 'LIVE' ? 'bg-ai-bg text-ai' : 'bg-surface text-fg-muted'
                    }`}
                  >
                    {run.mode === 'LIVE' ? 'LIVE 抽检' : 'DRY_RUN'}
                  </span>
                </td>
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
                <td className="px-3 py-2.5 text-center align-middle">
                  <button
                    type="button"
                    className="btn-ghost !min-h-[26px] whitespace-nowrap !px-2 !py-0.5 !text-xs"
                    onClick={() => onSelectRun(run)}
                  >
                    样本明细 ({run.caseCount})
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  )
}

function caseStatusTone(status: string): string {
  if (status === 'OK') return 'bg-success/15 text-success'
  if (status === 'DEGRADED_TEXT_ONLY') return 'bg-warning/15 text-warning'
  return 'bg-danger/15 text-danger'
}

/**
 * 30 股固定离线 Eval 基准与在线抽检面板：模式切换 + 趋势图 + KPI 对比 + 样本下钻明细。
 */
export default function EvalPanel() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [evalMode, setEvalMode] = useState<'DRY_RUN' | 'LIVE'>('DRY_RUN')
  const [selectedRun, setSelectedRun] = useState<EvalRun | null>(null)
  const [statusFilter, setStatusFilter] = useState<'ALL' | 'OK' | 'DEGRADED_TEXT_ONLY' | 'FAILED'>('ALL')
  const [feedbackFilter, setFeedbackFilter] = useState<'DOWN' | 'ALL'>('DOWN')

  const feedbackQuery = useQuery({
    queryKey: ['feedback', feedbackFilter],
    queryFn: () => api.feedback.list(feedbackFilter === 'DOWN' ? { rating: 'DOWN' } : undefined),
  })

  const promoteMutation = useMutation({
    mutationFn: (id: number) => api.feedback.promoteEval(id),
    onSuccess: () => {
      toast.success('已转为 Eval Badcase 用例（badcase-pool）')
      void queryClient.invalidateQueries({ queryKey: ['feedback'] })
      void queryClient.invalidateQueries({ queryKey: ['eval-runs'] })
    },
    onError: (err) => toast.error(errorText(err, '转为 Eval 用例失败')),
  })

  const handleExportBadcases = async () => {
    try {
      const payload = await api.feedback.exportEval()
      const blob = new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' })
      const url = URL.createObjectURL(blob)
      const anchor = document.createElement('a')
      anchor.href = url
      anchor.download = `badcase-eval-cases-${payload.count}.json`
      anchor.click()
      URL.revokeObjectURL(url)
      toast.success(`已导出 ${payload.count} 条 Badcase Eval 用例`)
    } catch (err) {
      toast.error(errorText(err, '导出失败'))
    }
  }

  const reasonLabel = (tag: FeedbackItem['reasonTag']) => {
    if (tag === 'NUMBER_ERROR') return '数字错误'
    if (tag === 'MISSING_CITATION') return '引用缺失'
    if (tag === 'OVER_CONSERVATIVE') return '过度保守'
    if (tag === 'OTHER') return '其他'
    return EMPTY
  }

  const targetTypeLabel = (t: FeedbackItem['targetType']) => {
    if (t === 'VALUATION') return 'AI 估值'
    if (t === 'RESEARCH') return '深度研报'
    return '问段永平'
  }

  const evalQuery = useQuery({
    queryKey: ['eval-runs'],
    queryFn: api.eval.runs,
    retry: false,
  })

  const casesQuery = useQuery({
    queryKey: ['eval-cases', selectedRun?.id ?? 0],
    queryFn: () => api.eval.cases(selectedRun!.id),
    enabled: selectedRun !== null,
  })

  const runEval = useMutation({
    mutationFn: () =>
      evalMode === 'LIVE'
        ? api.eval.run({ mode: 'LIVE', limit: 5 })
        : api.eval.run({ mode: 'DRY_RUN' }),
    onSuccess: (run) => {
      toast.success(
        `${run.mode === 'LIVE' ? '在线抽检' : '离线评测'}完成 #${run.id}：成功率 ${formatEvalPercent(run.successRate)} · 拒答 ${formatEvalPercent(run.refusalAccuracy)} · 契约 ${formatEvalPercent(run.contractPassRate)}`,
      )
      void queryClient.invalidateQueries({ queryKey: ['eval-runs'] })
    },
    onError: (err) => toast.error(errorText(err, '运行评测失败')),
  })

  const filteredCases: EvalCase[] = useMemo(() => {
    const list = casesQuery.data ?? []
    if (statusFilter === 'ALL') return list
    return list.filter((row) => row.structureStatus === statusFilter)
  }, [casesQuery.data, statusFilter])

  return (
    <section className="card space-y-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0 flex-1">
          <h2 className="text-base font-bold text-fg">质量评测基准（30 股离线基线 / 5 股在线抽检）</h2>
          <p className="mt-1 text-xs leading-relaxed text-fg-muted">
            {evalMode === 'DRY_RUN'
              ? '离线基线使用脚本化模拟与本地检索，不调用外部模型、不消耗积分、不读写自选档位。'
              : '在线抽检会使用平台默认模型真实跑 5 只均衡 A/H 样本（含拒答用例），耗时较长；仅写评测表，不改动自选档位。'}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <div className="inline-flex overflow-hidden rounded-control border border-line bg-panel text-xs">
            <button
              type="button"
              className={`px-2.5 py-1.5 font-medium transition ${
                evalMode === 'DRY_RUN' ? 'bg-selected text-fg' : 'text-fg-muted hover:text-fg'
              }`}
              onClick={() => setEvalMode('DRY_RUN')}
            >
              离线 30 股基线
            </button>
            <button
              type="button"
              className={`border-l border-line px-2.5 py-1.5 font-medium transition ${
                evalMode === 'LIVE' ? 'bg-ai-bg text-ai' : 'text-fg-muted hover:text-fg'
              }`}
              onClick={() => setEvalMode('LIVE')}
            >
              在线抽检 · 5 股
            </button>
          </div>
          <button
            type="button"
            className="btn-primary shrink-0 !text-xs"
            disabled={runEval.isPending}
            onClick={() => runEval.mutate()}
          >
            {runEval.isPending
              ? evalMode === 'LIVE' ? '在线抽检运行中…' : '评测运行中…'
              : evalMode === 'LIVE' ? '运行 5 股在线抽检' : '运行 30 股基线评测'}
          </button>
        </div>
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
            <EvalHistory
              runs={runs}
              onSelectRun={(run) => {
                setSelectedRun(run)
                setStatusFilter('ALL')
              }}
            />
          </div>
        )}
      </QueryGate>

      <Modal
        open={selectedRun !== null}
        title={
          selectedRun !== null
            ? `评测样本明细 #${selectedRun.id}（${selectedRun.mode === 'LIVE' ? 'LIVE 抽检' : 'DRY_RUN 基线'} · ${selectedRun.caseCount} 例）`
            : '评测样本明细'
        }
        width="max-w-5xl"
        onClose={() => setSelectedRun(null)}
      >
        <div className="space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            <div className="inline-flex overflow-hidden rounded-lg border border-line">
              {([
                ['ALL', '全部'],
                ['OK', '正常'],
                ['DEGRADED_TEXT_ONLY', '降级'],
                ['FAILED', '失败'],
              ] as const).map(([value, label]) => (
                <button
                  key={value}
                  type="button"
                  onClick={() => setStatusFilter(value)}
                  className={`px-2.5 py-1 font-medium transition ${
                    statusFilter === value ? 'bg-selected text-fg' : 'bg-panel text-fg-muted hover:text-fg'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
            <span className="num text-fg-muted">展示 {filteredCases.length} / {casesQuery.data?.length ?? 0} 条样本</span>
          </div>

          {casesQuery.isLoading && <div className="py-8 text-center text-xs text-fg-muted">加载样本明细…</div>}
          {casesQuery.isError && (
            <ErrorState
              error={casesQuery.error}
              title="样本明细读取失败"
              onRetry={() => void casesQuery.refetch()}
              compact
            />
          )}
          {!casesQuery.isLoading && !casesQuery.isError && (
            <div className="overflow-x-auto rounded-xl border border-line">
              <table className="w-full min-w-[780px] text-center text-xs">
                <thead className="border-b border-line bg-surface text-[11px] text-fg-muted">
                  <tr>
                    <th className="px-2.5 py-2 text-left">标的</th>
                    <th className="px-2 py-2">市场</th>
                    <th className="px-2 py-2">行业</th>
                    <th className="px-2 py-2">结构状态</th>
                    <th className="px-2 py-2">加权估值</th>
                    <th className="px-2 py-2">引用数</th>
                    <th className="px-2 py-2">引用覆盖</th>
                    <th className="px-2 py-2">修复</th>
                    <th className="px-2 py-2">令牌</th>
                    <th className="px-2 py-2">耗时</th>
                  </tr>
                </thead>
                <tbody className="text-fg">
                  {filteredCases.map((item) => {
                    const tokens = (item.promptTokens ?? 0) + (item.completionTokens ?? 0)
                    return (
                      <tr key={item.id} className="table-row">
                        <td className="px-2.5 py-2 text-left font-medium">
                          {item.stockName}{' '}
                          <span className="num text-[11px] text-fg-muted">{displayStockCode(item.secid)}</span>
                        </td>
                        <td className="px-2 py-2 text-fg-muted">{item.market === 'A_SHARE' ? 'A 股' : '港股'}</td>
                        <td className="px-2 py-2 text-fg-muted">{item.category}</td>
                        <td className="px-2 py-2">
                          <span className={`pill ${caseStatusTone(item.structureStatus)}`}>
                            {item.structureStatus}
                          </span>
                        </td>
                        <td className="num px-2 py-2">
                          {item.weightedValue === null ? EMPTY : formatNumber(item.weightedValue)}
                        </td>
                        <td className="num px-2 py-2">{item.citationCount}</td>
                        <td className="num px-2 py-2">
                          {item.citationCoverage === null ? EMPTY : `${item.citationCoverage.toFixed(1)}%`}
                        </td>
                        <td className="num px-2 py-2">{item.repairAttempts}</td>
                        <td className="num px-2 py-2 text-fg-muted">{tokens > 0 ? tokens : EMPTY}</td>
                        <td className="num px-2 py-2 text-fg-muted">
                          {item.latencyMs === null ? EMPTY : `${item.latencyMs} ms`}
                        </td>
                      </tr>
                    )
                  })}
                  {filteredCases.length === 0 && (
                    <tr>
                      <td colSpan={10} className="py-6 text-center text-xs text-fg-muted">
                        当前筛选下暂无样本记录（历史旧批次可能未写入明细表）。
                      </td>
                    </tr>
                  )}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </Modal>

      <div className="space-y-3 rounded-xl border border-line bg-surface/40 p-4">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h3 className="text-sm font-bold text-fg">线上反馈与 Badcase 回流</h3>
            <p className="mt-0.5 text-[11px] text-fg-muted">
              用户在估值、研报与问段永平中的点踩记录，可一键转为 <code className="font-mono">badcase-pool</code> Eval 用例或导出 JSON 回归集。
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex overflow-hidden rounded-lg border border-line text-xs">
              <button
                type="button"
                onClick={() => setFeedbackFilter('DOWN')}
                className={`px-2.5 py-1 font-medium transition ${
                  feedbackFilter === 'DOWN' ? 'bg-selected text-fg' : 'bg-panel text-fg-muted hover:text-fg'
                }`}
              >
                仅 Badcase
              </button>
              <button
                type="button"
                onClick={() => setFeedbackFilter('ALL')}
                className={`px-2.5 py-1 font-medium transition ${
                  feedbackFilter === 'ALL' ? 'bg-selected text-fg' : 'bg-panel text-fg-muted hover:text-fg'
                }`}
              >
                全部反馈
              </button>
            </div>
            <button
              type="button"
              className="btn-ghost !min-h-[30px] !px-2.5 !py-1 !text-xs"
              onClick={() => void handleExportBadcases()}
            >
              导出 Eval JSON
            </button>
          </div>
        </div>

        {feedbackQuery.data !== undefined && (
          <div className="flex flex-wrap gap-2 text-xs">
            <span className="num pill bg-panel text-fg">总反馈 {feedbackQuery.data.totalCount}</span>
            <span className="num pill bg-success/15 text-success">好评 {feedbackQuery.data.upCount}</span>
            <span className="num pill bg-danger/15 text-danger">Badcase {feedbackQuery.data.downCount}</span>
            <span className="num pill bg-info/15 text-info">已回流 Eval {feedbackQuery.data.promotedCount}</span>
          </div>
        )}

        <div className="overflow-x-auto rounded-xl border border-line bg-panel">
          <table className="w-full min-w-[700px] text-center text-xs">
            <thead className="border-b border-line bg-surface text-[11px] text-fg-muted">
              <tr>
                <th className="px-2.5 py-2 text-left">类型</th>
                <th className="px-2.5 py-2 text-left">标的</th>
                <th className="px-2 py-2">评价 / 原因</th>
                <th className="px-2.5 py-2 text-left">备注</th>
                <th className="px-2 py-2">状态</th>
                <th className="px-2.5 py-2">操作</th>
              </tr>
            </thead>
            <tbody className="text-fg">
              {(feedbackQuery.data?.items ?? []).map((item) => {
                const canPromote =
                  item.rating === 'DOWN' &&
                  item.market !== null &&
                  item.secid !== null &&
                  item.status !== 'PROMOTED_EVAL'
                return (
                  <tr key={item.id} className="table-row">
                    <td className="px-2.5 py-2 text-left font-medium">{targetTypeLabel(item.targetType)}</td>
                    <td className="px-2.5 py-2 text-left">
                      {item.secid !== null ? (
                        <span>
                          {item.stockName ?? item.secid}{' '}
                          <span className="num text-[11px] text-fg-muted">{displayStockCode(item.secid)}</span>
                        </span>
                      ) : (
                        <span className="text-fg-muted">自由问答</span>
                      )}
                    </td>
                    <td className="px-2 py-2">
                      {item.rating === 'UP' ? (
                        <span className="pill bg-success/15 text-success">👍 好评</span>
                      ) : (
                        <span className="pill bg-danger/15 text-danger">👎 {reasonLabel(item.reasonTag)}</span>
                      )}
                    </td>
                    <td className="max-w-[220px] truncate px-2.5 py-2 text-left text-fg-muted" title={item.comment ?? undefined}>
                      {item.comment ?? EMPTY}
                    </td>
                    <td className="px-2 py-2">
                      {item.status === 'PROMOTED_EVAL' ? (
                        <span className="num pill bg-info/15 text-info">已转 #{item.evalCaseId ?? EMPTY}</span>
                      ) : (
                        <span className="pill bg-surface text-fg-muted">待处理</span>
                      )}
                    </td>
                    <td className="px-2.5 py-2">
                      {canPromote ? (
                        <button
                          type="button"
                          disabled={promoteMutation.isPending}
                          className="btn-ghost !min-h-[26px] !px-2 !py-0.5 !text-[11px] text-ai"
                          onClick={() => promoteMutation.mutate(item.id)}
                        >
                          转为 Eval 用例
                        </button>
                      ) : (
                        <span className="text-[11px] text-fg-subtle">{EMPTY}</span>
                      )}
                    </td>
                  </tr>
                )
              })}
              {!feedbackQuery.isLoading && (feedbackQuery.data?.items.length ?? 0) === 0 && (
                <tr>
                  <td colSpan={6} className="py-6 text-center text-xs text-fg-muted">
                    暂无反馈记录。在估值、深度研报或问段永平结果处点击 👎 即可沉淀 Badcase。
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </div>
    </section>
  )
}
