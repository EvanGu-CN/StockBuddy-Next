import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type { Batch, Market, Stock, StockCandidate, Valuation, ValuationMode } from '../api/types'
import EmptyState from '../components/EmptyState'
import { useCompanyDrawer } from '../components/CompanyDrawer'
import ErrorState from '../components/ErrorState'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import StatusPill from '../components/StatusPill'
import { useToast } from '../components/Toast'
import {
  EvidencePanel,
  EvidenceReportPanel,
  ScenarioCards,
  parseEvidence,
  parseEvidenceReport,
  parseScenarios,
  type Scenario,
} from '../components/ValuationResult'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime, formatNumber, formatSignedPct, trendClass } from '../lib/format'
import { displayStockCode, normalizeStockSearchQuery, toInternalSecid } from '../lib/stockCode'
import { taskErrorLabel } from '../lib/tasks'
import { useDocumentVisible } from '../lib/visibility'

function errorLabel(code: string | null): string {
  if (code === null) {
    return '任务失败（未返回错误码）'
  }
  return taskErrorLabel(code)
}

function HistoryPill({ valuation }: { valuation: Valuation }) {
  return (
    <span className="pill bg-slate-500/15 text-slate-300">
      {valuation.valuationMode === 'QUICK' ? '快速' : '全面'}
    </span>
  )
}

function ComparisonTable({ left, right }: { left: Valuation; right: Valuation }) {
  const leftScenarios = parseScenarios(left.scenariosJson)
  const rightScenarios = parseScenarios(right.scenariosJson)
  const scenarioValue = (list: Scenario[], name: string) => {
    const hit = list.find((item) => item.name.toLowerCase() === name)
    return hit === undefined ? EMPTY : `${formatNumber(hit.value)}（${hit.probability}%）`
  }
  const weightedDelta =
    left.weightedValue !== null && right.weightedValue !== null && left.currency === right.currency
      ? right.weightedValue - left.weightedValue
      : null
  const weightedDeltaPct =
    weightedDelta !== null && left.weightedValue !== null && left.weightedValue !== 0
      ? (weightedDelta / left.weightedValue) * 100
      : null
  const deltaSummary =
    weightedDelta === null
      ? EMPTY
      : `${weightedDelta > 0 ? '+' : ''}${formatNumber(weightedDelta)} ${right.currency}${
          weightedDeltaPct !== null ? ` (${weightedDeltaPct > 0 ? '+' : ''}${weightedDeltaPct.toFixed(2)}%)` : ''
        }`

  const rows: { label: string; left: string; right: string }[] = [
    { label: '加权现值', left: `${left.currency} ${formatNumber(left.weightedValue)}`, right: `${right.currency} ${formatNumber(right.weightedValue)}` },
    { label: 'Bear', left: scenarioValue(leftScenarios, 'bear'), right: scenarioValue(rightScenarios, 'bear') },
    { label: 'Base', left: scenarioValue(leftScenarios, 'base'), right: scenarioValue(rightScenarios, 'base') },
    { label: 'Bull', left: scenarioValue(leftScenarios, 'bull'), right: scenarioValue(rightScenarios, 'bull') },
    { label: '不确定性', left: left.uncertainty ?? EMPTY, right: right.uncertainty ?? EMPTY },
    { label: '结构状态', left: left.structureStatus, right: right.structureStatus },
    { label: '数据时点', left: left.dataAsOf ?? EMPTY, right: right.dataAsOf ?? EMPTY },
    { label: '生成时间', left: formatDateTime(left.createdAt), right: formatDateTime(right.createdAt) },
    { label: '引擎版本', left: left.engineVersion ?? EMPTY, right: right.engineVersion ?? EMPTY },
    {
      label: '证据条数',
      left: String(parseEvidence(left.citationsJson).items.length),
      right: String(parseEvidence(right.citationsJson).items.length),
    },
    {
      label: '参考买档',
      left: left.referenceBuy.length === 0 ? EMPTY : left.referenceBuy.join(' / '),
      right: right.referenceBuy.length === 0 ? EMPTY : right.referenceBuy.join(' / '),
    },
    {
      label: '参考卖档',
      left: left.referenceSell.length === 0 ? EMPTY : left.referenceSell.join(' / '),
      right: right.referenceSell.length === 0 ? EMPTY : right.referenceSell.join(' / '),
    },
  ]

  const scenarioDiffs = (['bear', 'base', 'bull'] as const).map((name) => {
    const l = leftScenarios.find((item) => item.name.toLowerCase() === name)
    const r = rightScenarios.find((item) => item.name.toLowerCase() === name)
    const valDiff = l !== undefined && r !== undefined ? r.value - l.value : null
    const probDiff = l !== undefined && r !== undefined ? r.probability - l.probability : null
    const lText = l?.rationale?.trim() ?? ''
    const rText = r?.rationale?.trim() ?? ''
    return {
      name: name[0].toUpperCase() + name.slice(1),
      l,
      r,
      valDiff,
      probDiff,
      lText,
      rText,
      rationaleChanged: lText !== rText,
    }
  })

  return (
    <div className="space-y-4">
      <div className="overflow-x-auto">
        <table className="w-full text-left text-xs">
          <thead>
            <tr className="text-[11px] uppercase tracking-wider text-fg-muted">
              <th className="pb-2 pr-3">指标</th>
              <th className="pb-2 pr-3">
                较早 #{left.id}
                <div className="font-normal normal-case text-fg-muted">{formatDateTime(left.createdAt)}</div>
              </th>
              <th className="pb-2 pr-3">
                较新 #{right.id}
                <div className="font-normal normal-case text-fg-muted">{formatDateTime(right.createdAt)}</div>
              </th>
            </tr>
          </thead>
          <tbody className="text-fg">
            <tr className="border-t border-line/60 bg-surface/60">
              <td className="py-2 pr-3 text-[11px] font-semibold text-fg-muted">加权现值变化</td>
              <td colSpan={2} className={`num py-2 pr-3 font-semibold ${weightedDelta === null ? 'text-fg-muted' : trendClass(weightedDelta)}`}>
                {deltaSummary}
              </td>
            </tr>
            {rows.map((row) => (
              <tr key={row.label} className="border-t border-line/60 align-top">
                <td className="py-2 pr-3 text-[11px] text-fg-muted">{row.label}</td>
                <td className="num py-2 pr-3">{row.left}</td>
                <td className="num py-2 pr-3">{row.right}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="space-y-2 border-t border-line/60 pt-3">
        <div className="text-xs font-semibold text-fg">三情景假设与变化归因</div>
        <div className="grid gap-2.5 md:grid-cols-3">
          {scenarioDiffs.map((item) => (
            <div
              key={item.name}
              className={`rounded-xl border p-3 text-xs ${
                item.rationaleChanged ? 'border-ai-border bg-ai-bg/50' : 'border-line bg-surface/60'
              }`}
            >
              <div className="flex flex-wrap items-center justify-between gap-1">
                <span className="font-semibold text-fg">{item.name}</span>
                {item.rationaleChanged && (
                  <span className="pill bg-warning/15 text-warning">假设变化</span>
                )}
              </div>
              <div className="num mt-1 text-[11px] text-fg-muted">
                数值：{item.valDiff === null ? EMPTY : `${item.valDiff > 0 ? '+' : ''}${formatNumber(item.valDiff)} ${right.currency}`}
                {' · '}
                权重：{item.probDiff === null ? EMPTY : `${item.probDiff > 0 ? '+' : ''}${item.probDiff}%`}
              </div>
              <div className="mt-2 space-y-1.5 text-[11px] leading-relaxed">
                <div className="rounded-lg border border-line/70 bg-panel px-2 py-1.5 text-fg-muted">
                  <div className="font-semibold text-fg">较早 #{left.id}</div>
                  <div className="mt-0.5 break-words">{item.lText !== '' ? item.lText : '未附假设说明'}</div>
                </div>
                <div className="rounded-lg border border-line/70 bg-panel px-2 py-1.5 text-fg">
                  <div className="font-semibold text-ai">较新 #{right.id}</div>
                  <div className="mt-0.5 break-words">{item.rText !== '' ? item.rText : '未附假设说明'}</div>
                </div>
              </div>
            </div>
          ))}
        </div>
      </div>
    </div>
  )
}

export default function ValuationPage() {
  const queryClient = useQueryClient()
  // 批次进度 SSE 在标签页隐藏时断开，回到前台自动重连
  const visible = useDocumentVisible()
  const toast = useToast()
  const { openCompany } = useCompanyDrawer()
  const [searchParams] = useSearchParams()
  const [selectedIds, setSelectedIds] = useState<number[]>([])
  const [manual, setManual] = useState<{ market: Market; secid: string; stockName: string }[]>([])
  const [manualDraft, setManualDraft] = useState<{ market: Market; secid: string; stockName: string }>({
    market: 'HK_STOCK',
    secid: '00700',
    stockName: '腾讯控股',
  })
  const aiSource = useDefaultAiSource()
  const [valuationMode, setValuationMode] = useState<ValuationMode>('COMPREHENSIVE')
  // O-01：默认沿用静态预取；选择 AGENT 时由模型在预算内自主调用证据工具
  const [evidenceMode, setEvidenceMode] = useState<'PIPELINE' | 'AGENT'>('PIPELINE')
  const limitsQuery = useQuery({
    queryKey: ['system-limits'],
    queryFn: api.system.limits,
    staleTime: 5 * 60_000,
    retry: false,
  })
  const unitPoints = limitsQuery.data?.valuationUnitPoints ?? null
  const [activeBatchId, setActiveBatchId] = useState<string | null>(null)
  const [progress, setProgress] = useState<Record<string, string>>({})
  const [streamStatus, setStreamStatus] = useState<string>('')
  const [error, setError] = useState<string | null>(null)
  const [resolveQuery, setResolveQuery] = useState('')
  const [resolveResults, setResolveResults] = useState<StockCandidate[]>([])
  const [resolveError, setResolveError] = useState<string | null>(null)
  const [resolving, setResolving] = useState(false)
  const [historyTarget, setHistoryTarget] = useState<{ market: Market; secid: string; stockName: string } | null>(null)
  const [historySelection, setHistorySelection] = useState<number[]>([])
  const [applyPreview, setApplyPreview] = useState<{ valuation: Valuation; stock: Stock } | null>(null)

  const stocksQuery = useQuery({
    queryKey: ['stocks', 'quote,decision,ai'],
    queryFn: () => api.stocks.list({ include: 'quote,decision,ai' }),
  })
  const stocks = useMemo(() => {
    const list = [...(stocksQuery.data ?? [])]
    return list.sort((a, b) => {
      const left = a.latestValuation?.createdAt ?? null
      const right = b.latestValuation?.createdAt ?? null
      if (left === null && right === null) return a.name.localeCompare(b.name, 'zh-CN')
      if (left === null) return -1
      if (right === null) return 1
      return left.localeCompare(right)
    })
  }, [stocksQuery.data])

  const coveredCount = stocks.filter((stock) => stock.latestValuation !== null).length
  const coveragePct = stocks.length === 0 ? 0 : Math.round((coveredCount / stocks.length) * 100)
  const oldestStock = stocks.find((stock) => stock.latestValuation === null) ?? stocks[0] ?? null

  const [preselectNotice, setPreselectNotice] = useState<string | null>(null)
  const preselectApplied = useRef(false)
  const batchIdParam = searchParams.get('batchId')

  // 支持 /valuation?batchId= 深链：刷新或从任务中心回到本页时可回看同一批次（含拒答归因）。
  useEffect(() => {
    if (batchIdParam !== null && batchIdParam.trim() !== '') {
      setActiveBatchId(batchIdParam.trim())
    }
  }, [batchIdParam])

  useEffect(() => {
    if (preselectApplied.current || stocks.length === 0) {
      return
    }
    preselectApplied.current = true
    const raw = searchParams.get('stocks')
    if (raw === null) {
      return
    }
    const ids = raw
      .split(',')
      .map((value) => Number(value))
      .filter((value) => Number.isInteger(value) && value > 0)
    const valid = ids.filter((id) => stocks.some((stock) => stock.id === id))
    if (valid.length === 0) {
      return
    }
    setSelectedIds(valid)
    setPreselectNotice(`已从自选带入 ${valid.length} 只标的，确认后可直接发起估值。`)
  }, [stocks, searchParams])

  const batchQuery = useQuery({
    queryKey: ['batch', activeBatchId],
    queryFn: () => api.batches.detail(activeBatchId!),
    enabled: activeBatchId !== null,
    refetchInterval: (query) => {
      const data = query.state.data as Batch | undefined
      if (data === undefined) {
        return 3000
      }
      return ['DONE', 'CANCELLED', 'ERROR'].includes(data.status) ? false : 3000
    },
  })
  const batch = batchQuery.data ?? null
  const batchFinished = batch !== null && ['DONE', 'CANCELLED', 'ERROR'].includes(batch.status)

  useEffect(() => {
    if (activeBatchId === null || !visible) {
      return
    }
    setProgress({})
    const source = new EventSource(`/api/v2/batches/${activeBatchId}/stream`, { withCredentials: true })
    const onTask = (event: MessageEvent<string>) => {
      try {
        const data = JSON.parse(event.data) as { subTaskId: string; status: string }
        setProgress((current) => ({ ...current, [data.subTaskId]: data.status }))
      } catch {
        // ignore malformed event
      }
    }
    const onBatch = (event: MessageEvent<string>) => {
      try {
        const data = JSON.parse(event.data) as { status: string }
        setStreamStatus(data.status)
        if (['DONE', 'CANCELLED', 'ERROR'].includes(data.status)) {
          source.close()
          void queryClient.invalidateQueries({ queryKey: ['batch', activeBatchId] })
          void queryClient.invalidateQueries({ queryKey: ['valuation-results'] })
          void queryClient.invalidateQueries({ queryKey: ['valuation-history'] })
          void queryClient.invalidateQueries({ queryKey: ['points'] })
          void queryClient.invalidateQueries({ queryKey: ['stocks'] })
        }
      } catch {
        // ignore malformed event
      }
    }
    source.addEventListener('task-progress', onTask as EventListener)
    source.addEventListener('batch-status', onBatch as EventListener)
    source.onerror = () => source.close()
    return () => source.close()
  }, [activeBatchId, queryClient, visible])

  const resultsQuery = useQuery({
    queryKey: ['valuation-results', activeBatchId],
    queryFn: async () => {
      const map: Record<string, Valuation[]> = {}
      for (const item of batch?.items ?? []) {
        map[item.subTaskId] = await api.valuations.list(item.market, item.secid)
      }
      return map
    },
    enabled: batch !== null && batchFinished,
  })

  const historyQuery = useQuery({
    queryKey: ['valuation-history', historyTarget?.market, historyTarget?.secid],
    queryFn: () => api.valuations.list(historyTarget!.market, historyTarget!.secid),
    enabled: historyTarget !== null,
  })
  const history = historyQuery.data ?? []
  const historyPair = historySelection
    .map((id) => history.find((valuation) => valuation.id === id) ?? null)
    .filter((valuation): valuation is Valuation => valuation !== null)
    .sort((a, b) => a.createdAt.localeCompare(b.createdAt))

  const createMutation = useMutation({
    mutationFn: () => {
      const fromWatchlist = stocks
        .filter((stock) => selectedIds.includes(stock.id))
        .map((stock) => ({
          market: stock.market,
          secid: stock.secid,
          stockName: stock.name,
          watchlistStockId: stock.id,
        }))
      const targets = [
        ...fromWatchlist,
        ...manual.map((item) => ({ ...item, watchlistStockId: null })),
      ]
      return api.valuations.create(targets, aiSource, valuationMode, evidenceMode)
    },
    onSuccess: (created) => {
      setActiveBatchId(created.batchId)
      setStreamStatus('RUNNING')
      setError(null)
      setPreselectNotice(null)
      void queryClient.invalidateQueries({ queryKey: ['points'] })
    },
    onError: (err) => setError(errorText(err, '发起估值失败')),
  })

  const applyMutation = useMutation({
    mutationFn: ({ valuationId, stockId }: { valuationId: number; stockId: number }) =>
      api.valuations.apply(valuationId, stockId),
    onSuccess: () => {
      toast.success('已应用到自选档位，并写入配置历史')
      setApplyPreview(null)
      void queryClient.invalidateQueries({ queryKey: ['stocks'] })
      void queryClient.invalidateQueries({ queryKey: ['stock-history'] })
      void queryClient.invalidateQueries({ queryKey: ['valuation-history'] })
    },
    onError: (err) => {
      setApplyPreview(null)
      setError(errorText(err, '应用分档失败'))
    },
  })

  /** 应用分档会覆盖自选里的启用档位：打开逐行对照预览框，确认后再写入。 */
  const requestApply = (valuation: Valuation, stock: Stock) => {
    setApplyPreview({ valuation, stock })
  }

  const runResolve = async () => {
    const value = normalizeStockSearchQuery(resolveQuery)
    if (value === '') {
      return
    }
    setResolving(true)
    setResolveError(null)
    try {
      const result = await api.stocks.resolve(value)
      setResolveResults(result.items)
      if (result.sourceHealth === 'DOWN') {
        setResolveError('标的检索服务暂不可用，可直接手填市场与股票代码')
      } else if (result.items.length === 0) {
        setResolveError('未找到 A 股 / 港股股票（基金、可转债与美股已排除）')
      }
    } catch (err) {
      setResolveError(errorText(err, '检索失败'))
    } finally {
      setResolving(false)
    }
  }

  const addManual = (item: { market: Market; secid: string; stockName: string }) => {
    const duplicate =
      manual.some((entry) => entry.market === item.market && entry.secid === item.secid) ||
      stocks.some(
        (stock) => stock.market === item.market && stock.secid === item.secid && selectedIds.includes(stock.id),
      )
    if (duplicate) {
      toast.info('该标的已在本次估值列表中')
      return
    }
    setManual((current) => [...current, item])
  }

  const totalTargets = selectedIds.length + manual.length
  const estimatedPoints =
    aiSource === 'BYOK' ? 0 : unitPoints === null ? null : totalTargets * unitPoints
  const ctaLabel = createMutation.isPending
    ? '创建批次…'
    : totalTargets === 0
      ? '请先选择标的'
      : aiSource === 'BYOK'
        ? `发起估值（${totalTargets} 只 · 自有模型免扣费）`
        : estimatedPoints !== null
          ? `发起估值（${totalTargets} 只 · 消耗 ${estimatedPoints} 积分）`
          : `发起估值（${totalTargets} 只）`
  const selectedStocks = useMemo(
    () => stocks.filter((stock) => selectedIds.includes(stock.id)),
    [stocks, selectedIds],
  )

  const findStockFor = (item: Batch['items'][number]): Stock | undefined => {
    if (item.watchlistStockId !== null) {
      return stocks.find((stock) => stock.id === item.watchlistStockId)
    }
    return stocks.find((stock) => stock.market === item.market && stock.secid === item.secid)
  }

  const toggleHistorySelection = (id: number) => {
    setHistorySelection((current) => {
      if (current.includes(id)) {
        return current.filter((value) => value !== id)
      }
      if (current.length >= 2) {
        toast.error('最多选择 2 个版本进行对比')
        return current
      }
      return [...current, id]
    })
  }

  return (
    <div className="min-w-0 space-y-6 overflow-x-hidden">
      <PageHeader
        title="AI 估值工作台"
        subtitle="联网与资料库取证 → 结构化数据校验 → 服务端精确复算；参考档位始终只读，确认后才写入自选。"
        meta={
          stocks.length > 0 ? (
            <span>
              自选 {stocks.length} 只 · 已估 {coveredCount} 只（{coveragePct}%）
            </span>
          ) : null
        }
      />

      {error !== null && (
        <div className="rounded-xl border border-danger/30 bg-danger/10 px-4 py-2 text-sm text-danger">{error}</div>
      )}
      {preselectNotice !== null && (
        <div className="flex items-center justify-between rounded-xl border border-ai-border bg-ai-bg px-4 py-2 text-sm text-ai">
          <span>{preselectNotice}</span>
          <button type="button" className="text-xs underline" onClick={() => setPreselectNotice(null)}>
            关闭
          </button>
        </div>
      )}

      <div className="grid gap-6 xl:grid-cols-[0.88fr_1.12fr]">
        <section className="card space-y-4">
          <div className="flex items-center justify-between gap-2">
            <h2 className="text-base font-bold text-fg">选择估值标的</h2>
            <span className="text-xs text-fg-muted">
              {selectedIds.length > 0 ? `已选 ${selectedIds.length} 只` : '尚未选择'}
              {selectedIds.length > 0 && (
                <button
                  type="button"
                  className="ml-2 underline hover:text-fg"
                  onClick={() => {
                    setSelectedIds([])
                    setPreselectNotice(null)
                  }}
                >
                  清空
                </button>
              )}
            </span>
          </div>

          <div className="rounded-xl border border-line bg-surface p-3 text-xs text-fg-muted space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span>
                自选覆盖度：<strong className="num text-fg">{coveredCount} / {stocks.length}</strong> · {coveragePct}%
              </span>
              {oldestStock !== null && (
                <span>
                  最久未估：<strong className="text-fg">{oldestStock.name}</strong>{' '}
                  <span className="num">
                    {oldestStock.latestValuation === null
                      ? '从未'
                      : formatDateTime(oldestStock.latestValuation.createdAt)}
                  </span>
                </span>
              )}
            </div>
            <div className="h-1.5 overflow-hidden rounded-full bg-line">
              <div className="h-full rounded-full bg-ai" style={{ width: `${coveragePct}%` }} />
            </div>
          </div>

          {/* 全市场 A/H 搜股入口 */}
          <div className="rounded-xl border border-line bg-surface p-3">
            <div className="mb-2 text-xs font-semibold text-fg">全市场 A/H 搜股（支持非自选）</div>
            <div className="flex gap-2">
              <input
                className="input"
                value={resolveQuery}
                placeholder="输入名称或代码，如 中国平安 / 601318 / 00700"
                onChange={(event) => setResolveQuery(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') {
                    event.preventDefault()
                    void runResolve()
                  }
                }}
              />
              <button
                type="button"
                className="btn-ghost shrink-0"
                disabled={resolving}
                onClick={() => void runResolve()}
              >
                {resolving ? '检索中…' : '检索'}
              </button>
            </div>
            {resolveError !== null && <div className="mt-2 text-xs text-warning">{resolveError}</div>}
            {resolveResults.length > 0 && (
              <ul className="mt-2 divide-y divide-line">
                {resolveResults.map((candidate) => {
                  const inBatch =
                    manual.some((entry) => entry.market === candidate.market && entry.secid === candidate.secid) ||
                    stocks.some(
                      (stock) =>
                        stock.market === candidate.market &&
                        stock.secid === candidate.secid &&
                        selectedIds.includes(stock.id),
                    )
                  return (
                    <li key={`${candidate.market}:${candidate.secid}`}>
                      <div className="flex items-center justify-between gap-3 py-2 text-xs">
                        <span className="flex flex-wrap items-center gap-2">
                          <span className="font-semibold text-fg">{candidate.name}</span>
                          <span className="num text-fg-muted">{displayStockCode(candidate.secid)}</span>
                          {candidate.inWatchlist && (
                            <span className="rounded bg-panel px-1.5 py-0.5 text-xs text-fg-muted">已在自选</span>
                          )}
                        </span>
                        <div className="flex shrink-0 items-center gap-2">
                          <span className="w-20 text-right text-fg-muted">
                            {candidate.market === 'A_SHARE' ? 'A股' : '港股'} · {candidate.currency}
                          </span>
                          <button
                            type="button"
                            className="btn-ghost !min-h-[28px] w-14 shrink-0 !px-0 !py-0.5 text-xs"
                            disabled={inBatch}
                            onClick={() =>
                              addManual({
                                market: candidate.market,
                                secid: candidate.secid,
                                stockName: candidate.name,
                              })
                            }
                          >
                            {inBatch ? '已加入' : '加入'}
                          </button>
                        </div>
                      </div>
                    </li>
                  )
                })}
              </ul>
            )}
            {manual.length > 0 && (
              <div className="mt-2 flex flex-wrap gap-1.5">
                {manual.map((item, index) => (
                  <span key={`${item.market}-${item.secid}-${index}`} className="pill border border-ai-border bg-ai-bg text-ai">
                    {item.stockName} {displayStockCode(item.secid)}
                    <button
                      type="button"
                      className="ml-1.5 font-bold hover:text-danger"
                      onClick={() => setManual((current) => current.filter((_, position) => position !== index))}
                    >
                      ×
                    </button>
                  </span>
                ))}
              </div>
            )}
          </div>

          <div className="max-h-96 space-y-2 overflow-y-auto pr-1">
            {stocks.map((stock) => (
              <label
                key={stock.id}
                className={`flex cursor-pointer items-center justify-between gap-2 rounded-xl border px-3 py-2.5 transition ${
                  selectedIds.includes(stock.id)
                    ? 'border-ai bg-ai-bg'
                    : 'border-line bg-surface hover:border-ai/40'
                }`}
              >
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="text-sm font-semibold text-fg">{stock.name}</span>
                    {stock.latestValuation === null ? (
                      <span className="pill bg-warning/15 text-warning">从未估值</span>
                    ) : (
                      <span className="pill bg-down/15 text-down">已估值</span>
                    )}
                  </div>
                  <div className="num text-xs text-fg-muted">
                    {stock.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(stock.secid)}
                  </div>
                  <div className="text-xs text-fg-muted">
                    {stock.latestValuation === null
                      ? '上次估值：从未'
                      : `上次 ${formatDateTime(stock.latestValuation.createdAt)} · ${
                          stock.latestValuation.currency
                        } ${formatNumber(stock.latestValuation.weightedValue)}`}
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-2.5">
                  <span
                    className={`num w-16 text-right text-xs ${
                      stock.aiGapPct === null ? 'text-fg-muted' : trendClass(stock.aiGapPct)
                    }`}
                    title="相对 AI 加权现值的折溢价"
                  >
                    {stock.aiGapPct === null ? EMPTY : formatSignedPct(stock.aiGapPct)}
                  </span>
                  <button
                    type="button"
                    className="btn-ghost !min-h-[28px] w-12 shrink-0 !px-0 !py-0.5 text-xs"
                    title="打开公司上下文"
                    onClick={(event) => {
                      event.preventDefault()
                      event.stopPropagation()
                      openCompany({
                        market: stock.market,
                        secid: stock.secid,
                        name: stock.name,
                        stockId: stock.id,
                      })
                    }}
                  >
                    公司
                  </button>
                  <input
                    type="checkbox"
                    className="h-4 w-4 shrink-0"
                    checked={selectedIds.includes(stock.id)}
                    onChange={(event) => {
                      setSelectedIds((current) =>
                        event.target.checked ? [...current, stock.id] : current.filter((id) => id !== stock.id),
                      )
                    }}
                  />
                </div>
              </label>
            ))}
            {stocksQuery.isLoading && <div className="py-6 text-center text-xs text-fg-muted">加载自选…</div>}
            {stocksQuery.isError && (
              <ErrorState
                error={stocksQuery.error}
                title="自选标的读取失败"
                onRetry={() => void stocksQuery.refetch()}
                compact
              />
            )}
            {!stocksQuery.isLoading && !stocksQuery.isError && stocks.length === 0 && (
              <EmptyState
                title="暂无自选标的"
                description="可先用上方全市场搜股添加，或到自选页新增 A 股 / 港股。"
                compact
              />
            )}
          </div>

          <details className="rounded-xl border border-line bg-surface p-3 text-xs">
            <summary className="cursor-pointer font-semibold text-fg-muted hover:text-fg">
              高级：手动填写全市场标的（市场 + 股票代码）
            </summary>
            <div className="mt-3 grid grid-cols-[1fr_1.2fr_1.2fr_auto] gap-2">
              <select
                className="input"
                value={manualDraft.market}
                onChange={(event) => setManualDraft({ ...manualDraft, market: event.target.value as Market })}
              >
                <option value="A_SHARE">A 股</option>
                <option value="HK_STOCK">港股</option>
              </select>
              <input
                className="input num"
                value={manualDraft.secid}
                onChange={(event) => setManualDraft({ ...manualDraft, secid: event.target.value })}
                placeholder="代码（如 00700 / 600519）"
              />
              <input
                className="input"
                value={manualDraft.stockName}
                onChange={(event) => setManualDraft({ ...manualDraft, stockName: event.target.value })}
                placeholder="名称"
              />
              <button
                type="button"
                className="btn-ghost"
                onClick={() => {
                  if (manualDraft.secid.trim() !== '' && manualDraft.stockName.trim() !== '') {
                    addManual({
                      market: manualDraft.market,
                      secid: toInternalSecid(manualDraft.market, manualDraft.secid),
                      stockName: manualDraft.stockName.trim(),
                    })
                    setManualDraft({ market: manualDraft.market, secid: '', stockName: '' })
                  }
                }}
              >
                添加
              </button>
            </div>
          </details>
        </section>

        <div className="space-y-4">
          {/* 模式选择与实时扣费卡 */}
          <section className="card space-y-4">
            <div className="grid gap-3 md:grid-cols-2">
              {([
                {
                  id: 'QUICK' as ValuationMode,
                  name: '快速估值',
                  time: '~30 秒',
                  desc: '轻量取证与三情景推演，适合批量初筛',
                },
                {
                  id: 'COMPREHENSIVE' as ValuationMode,
                  name: '全面估值',
                  time: '~90 秒',
                  desc: '完整公告 + 财报 + 联网核验 + 深度纪要',
                },
              ]).map((modeItem) => {
                const active = valuationMode === modeItem.id
                return (
                  <button
                    key={modeItem.id}
                    type="button"
                    onClick={() => setValuationMode(modeItem.id)}
                    className={`rounded-xl border p-3.5 text-left transition ${
                      active
                        ? 'border-primary bg-surface'
                        : 'border-line bg-panel hover:border-ai/40'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-sm font-bold text-fg">{modeItem.name}</span>
                      <span className="num text-xs font-semibold text-ai">
                        {aiSource === 'BYOK'
                          ? '免扣积分（自有模型）'
                          : unitPoints === null
                            ? modeItem.time
                            : `${unitPoints} 积分/只 · ${modeItem.time}`}
                      </span>
                    </div>
                    <div className="mt-1 text-xs text-fg-muted">{modeItem.desc}</div>
                  </button>
                )
              })}
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 border-t border-line pt-3">
              <div className="flex flex-wrap items-center gap-3 text-xs">
                <div className="inline-flex h-9 items-stretch divide-x divide-line overflow-hidden rounded-control border border-line bg-panel text-xs">
                  {([
                    ['PIPELINE', '标准并行取证'],
                    ['AGENT', '智能自主取证（最多 3 轮）'],
                  ] as const).map(([em, label]) => (
                    <button
                      key={em}
                      type="button"
                      onClick={() => setEvidenceMode(em)}
                      className={`flex items-center justify-center whitespace-nowrap px-3 font-medium transition ${
                        evidenceMode === em ? 'bg-selected text-fg' : 'text-fg-muted hover:bg-surface hover:text-fg'
                      }`}
                    >
                      {label}
                    </button>
                  ))}
                </div>
                <span className="text-fg-muted">
                  计费方式：<strong className="font-medium text-fg">{aiSource === 'BYOK' ? '自有模型 · 免积分' : '站内积分'}</strong>
                  {' · '}
                  <Link to="/settings" className="text-ai hover:underline">
                    去设置更改
                  </Link>
                </span>
              </div>
              <button
                type="button"
                className="btn-primary h-9 whitespace-nowrap"
                disabled={totalTargets === 0 || createMutation.isPending}
                onClick={() => createMutation.mutate()}
              >
                {ctaLabel}
              </button>
            </div>

            {evidenceMode === 'AGENT' && (
              <div className="rounded-xl border border-ai-border bg-ai-bg px-3 py-2 text-xs leading-relaxed text-ai">
                智能自主取证：模型将按需自主检索财报、资料库、公开公告与白名单网页（最多 3 轮 · 8 次 · 6000 字符预算），越权域名会被服务端拦截并记入日志。
              </div>
            )}
          </section>

        <section className="card">
          <div className="mb-3 flex items-center justify-between">
            <h2 className="text-base font-bold text-fg">批次进度</h2>
            {batch !== null && (
              <div className="flex items-center gap-2 text-xs text-fg-muted">
                <StatusPill status={streamStatus || batch.status} />
                <span className="num">{batch.batchId.slice(0, 8)}</span>
              </div>
            )}
          </div>
          {batch === null && batchQuery.isError && (
            <ErrorState
              error={batchQuery.error}
              title="批次进度读取失败"
              onRetry={() => void batchQuery.refetch()}
            />
          )}
          {batch === null && !batchQuery.isError && (
            <div className="py-10 text-center text-xs text-fg-muted">发起估值后在此查看实时进度</div>
          )}
          {batch !== null && (
            <div className="space-y-3">
              <div className="h-2 overflow-hidden rounded-full bg-surface">
                <div
                  className="h-full bg-info transition-all"
                  style={{
                    width: `${batch.totalCount === 0 ? 0 : Math.round(
                      ((batch.items.filter((item) => ['SUCCEEDED', 'PARTIAL_DEGRADED', 'FAILED', 'CANCELLED'].includes(progress[item.subTaskId] ?? item.status)).length) /
                        batch.totalCount) * 100,
                    )}%`,
                  }}
                />
              </div>
              <div className="text-[11px] text-slate-500">
                扣费 {batch.pointsCharged} 积分 · 成功 {batch.successCount} · 失败 {batch.failedCount}
              </div>
              {resultsQuery.isError && (
                <ErrorState
                  error={resultsQuery.error}
                  title="估值结果读取失败"
                  onRetry={() => void resultsQuery.refetch()}
                  compact
                />
              )}
              <div className="max-h-[34rem] space-y-2 overflow-y-auto pr-1">
                {batch.items.map((item) => {
                  const status = progress[item.subTaskId] ?? item.status
                  const lists = resultsQuery.data?.[item.subTaskId] ?? []
                  const valuation = lists[0] ?? null
                  const stock = findStockFor(item)
                  const degraded =
                    status === 'PARTIAL_DEGRADED' || valuation?.structureStatus === 'DEGRADED_TEXT_ONLY'
                  const failed = status === 'FAILED'
                  const cancelled = status === 'CANCELLED'
                  return (
                    <div key={item.subTaskId} className="rounded-xl border border-line bg-ink/40 p-3">
                      <div className="flex items-center justify-between gap-2">
                        <div className="min-w-0">
                          <button
                            type="button"
                            className="text-sm font-semibold text-white transition hover:text-brand"
                            title="打开公司上下文"
                            onClick={() =>
                              openCompany({
                                market: item.market,
                                secid: item.secid,
                                name: item.stockName,
                                stockId: findStockFor(item)?.id ?? item.watchlistStockId ?? null,
                              })
                            }
                          >
                            {item.stockName}
                          </button>
                          <div className="font-mono text-[11px] text-fg-muted">
                            {item.market === 'A_SHARE' ? 'A股' : '港股'} · {displayStockCode(item.secid)} ·{' '}
                            {item.singleflightRole === 'LEADER' ? '主查询' : item.singleflightRole === 'FOLLOWER' ? '复用结果' : item.singleflightRole}
                            {item.cacheHit ? ' · 缓存命中' : ''}
                          </div>
                        </div>
                        <StatusPill status={status} />
                      </div>

                      {failed && (
                        <div className="mt-2 rounded-lg border border-red-500/30 bg-red-500/10 px-2 py-1.5 text-[11px] text-red-200">
                          <div>{errorLabel(item.errorCode)}</div>
                          {item.errorMessage !== null && item.errorMessage !== undefined && (
                            <div className="mt-1 break-all text-red-300/80">{item.errorMessage}</div>
                          )}
                          {item.errorCode === 'EVIDENCE_INSUFFICIENT' && (
                            <div className="mt-1 text-red-200/90">
                              模型检索后判定证据不足，按契约拒绝生成估值：任务失败并已按幂等键退款，不写入任何买卖档位。
                            </div>
                          )}
                          <div className="mt-2">
                            <EvidenceReportPanel
                              report={parseEvidenceReport(item.evidenceReportJson)}
                              refusal={item.errorCode === 'EVIDENCE_INSUFFICIENT'}
                            />
                          </div>
                        </div>
                      )}
                      {cancelled && (
                        <div className="mt-2 rounded-lg border border-slate-500/30 bg-slate-500/10 px-2 py-1.5 text-[11px] text-slate-300">
                          任务已取消，积分按幂等键退回。
                        </div>
                      )}
                      {degraded && (
                        <div className="mt-2 rounded-lg border border-amber-500/30 bg-amber-500/10 px-2 py-1.5 text-[11px] text-amber-200">
                          <div>{errorLabel(item.errorCode ?? 'STAGE2_PARSE_FAILED')}</div>
                          {item.errorMessage !== null && item.errorMessage !== undefined && (
                            <div className="mt-1 break-all text-amber-300/80">{item.errorMessage}</div>
                          )}
                        </div>
                      )}

                      {valuation !== null && (
                        <div className="mt-3 space-y-3">
                          <div className="flex flex-wrap items-baseline justify-between gap-2">
                            <div className="text-xs text-slate-400">加权估值</div>
                            <div className="text-lg font-black text-white">
                              {valuation.currency} {valuation.weightedValue === null ? EMPTY : formatNumber(valuation.weightedValue)}
                            </div>
                          </div>
                          <div className="text-[11px] text-slate-500">
                            数据时点 {valuation.dataAsOf ?? EMPTY} · 生成 {formatDateTime(valuation.createdAt)} · 引擎{' '}
                            {valuation.engineVersion ?? EMPTY}
                          </div>
                          <ScenarioCards
                            scenariosJson={valuation.scenariosJson}
                            currency={valuation.currency}
                            currentPrice={
                              stock?.quote?.last != null && Number.isFinite(Number(stock.quote.last))
                                ? Number(stock.quote.last)
                                : null
                            }
                          />
                          <div className="flex flex-wrap gap-1">
                            {valuation.referenceBuy.map((price, index) => (
                              <span key={`b-${index}`} className="rounded bg-emerald-500/10 px-1.5 py-0.5 font-mono text-[11px] text-emerald-300">
                                B{index + 1} {price}
                              </span>
                            ))}
                            {valuation.referenceSell.map((price, index) => (
                              <span key={`s-${index}`} className="rounded bg-red-500/10 px-1.5 py-0.5 font-mono text-[11px] text-red-300">
                                S{index + 1} {price}
                              </span>
                            ))}
                          </div>
                          <EvidencePanel citationsJson={valuation.citationsJson} />
                          <div className="flex flex-wrap items-center justify-end gap-2">
                            <button
                              className="btn-ghost text-xs"
                              disabled={lists.length === 0}
                              onClick={() => {
                                setHistoryTarget({ market: item.market, secid: item.secid, stockName: item.stockName })
                                setHistorySelection([])
                              }}
                            >
                              历史（{lists.length}）
                            </button>
                            <button
                              className="btn-ghost text-xs"
                              disabled={stock === undefined || applyMutation.isPending}
                              onClick={() => {
                                if (stock !== undefined) {
                                  requestApply(valuation, stock)
                                }
                              }}
                            >
                              {stock === undefined ? '未在自选中，无法应用' : '应用到自选档位'}
                            </button>
                          </div>
                        </div>
                      )}
                      {valuation === null && status === 'SUCCEEDED' && (
                        <div className="mt-2 text-[11px] text-slate-500">正在读取估值结果…</div>
                      )}
                    </div>
                  )
                })}
              </div>
            </div>
          )}
          {selectedStocks.length > 0 && (
            <div className="mt-4 text-xs text-fg-muted">
              本次选择：{selectedStocks.map((stock) => stock.name).join('、')}
              {manual.length > 0 && `；非自选/手工 ${manual.length} 只`}
            </div>
          )}
        </section>
        </div>
      </div>

      <Modal
        open={historyTarget !== null}
        title={`${historyTarget?.stockName ?? ''} · 历史估值（${history.length}）`}
        onClose={() => {
          setHistoryTarget(null)
          setHistorySelection([])
        }}
        width="max-w-5xl"
      >
        {historyQuery.isLoading && <div className="py-8 text-center text-sm text-slate-500">加载历史估值…</div>}
        {historyQuery.isError && (
          <ErrorState
            error={historyQuery.error}
            title="历史估值读取失败"
            onRetry={() => void historyQuery.refetch()}
            compact
          />
        )}
        {!historyQuery.isLoading && !historyQuery.isError && history.length === 0 && (
          <EmptyState title="暂无历史估值" description="该标的还未产生可读取的估值记录。" compact />
        )}
        {history.length > 0 && (
          <div className="space-y-4">
            <p className="text-[11px] text-slate-500">
              同一 (market, secid) 下最多展示 20 个版本；勾选 2 个版本查看加权现值、三情景与证据条数差异。A/H 实体互不混用。
            </p>
            <div className="max-h-64 space-y-2 overflow-y-auto pr-1">
              {history.map((valuation) => {
                const active = historySelection.includes(valuation.id)
                return (
                  <button
                    key={valuation.id}
                    type="button"
                    className={`flex w-full items-center justify-between gap-3 rounded-xl border px-3 py-2 text-left text-xs ${
                      active ? 'border-brand/60 bg-brand/10 text-white' : 'border-line bg-ink/40 text-slate-300 hover:border-brand/30'
                    }`}
                    onClick={() => toggleHistorySelection(valuation.id)}
                  >
                    <div className="min-w-0">
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-mono text-[11px] text-slate-500">#{valuation.id}</span>
                        <HistoryPill valuation={valuation} />
                        <span className="font-mono text-slate-200">
                          {valuation.currency} {valuation.weightedValue === null ? EMPTY : formatNumber(valuation.weightedValue)}
                        </span>
                        {valuation.structureStatus === 'DEGRADED_TEXT_ONLY' && (
                          <span className="pill bg-amber-500/15 text-amber-300">降级</span>
                        )}
                      </div>
                      <div className="mt-1 text-[11px] text-slate-500">
                        数据时点 {valuation.dataAsOf ?? EMPTY} · 生成 {formatDateTime(valuation.createdAt)} · 证据{' '}
                        {parseEvidence(valuation.citationsJson).items.length} 条
                      </div>
                    </div>
                    <span className="shrink-0 text-[11px] text-slate-500">{active ? '已选' : '选择'}</span>
                  </button>
                )
              })}
            </div>
            {historyPair.length === 2 ? (
              <div className="rounded-xl border border-line bg-ink/40 p-3">
                <ComparisonTable left={historyPair[0]} right={historyPair[1]} />
              </div>
            ) : (
              <div className="rounded-xl border border-dashed border-line px-3 py-4 text-center text-[11px] text-slate-500">
                再选择 {2 - historySelection.length} 个版本即可对比。
              </div>
            )}
          </div>
        )}
      </Modal>

      <Modal
        open={applyPreview !== null}
        title={applyPreview ? `应用参考分档预览 · ${applyPreview.stock.name}` : '应用参考分档预览'}
        onClose={() => {
          if (!applyMutation.isPending) {
            setApplyPreview(null)
          }
        }}
        width="max-w-2xl"
      >
        {applyPreview !== null && (() => {
          const { valuation, stock } = applyPreview
          const buyKeys = ['buyPrice1', 'buyPrice2', 'buyPrice3', 'buyPrice4', 'buyPrice5'] as const
          const sellKeys = ['sellPrice1', 'sellPrice2', 'sellPrice3', 'sellPrice4', 'sellPrice5'] as const
          const previewRows = [
            ...buyKeys.map((key, idx) => {
              const enabled = idx < stock.buyLevelsCount
              const currentVal = stock[key]
              const nextVal = valuation.referenceBuy[idx] ?? null
              const changed = enabled && nextVal !== null && currentVal !== nextVal
              return { label: `买 ${idx + 1} (B${idx + 1})`, side: 'buy' as const, enabled, currentVal, nextVal, changed }
            }),
            ...sellKeys.map((key, idx) => {
              const enabled = idx < stock.sellLevelsCount
              const currentVal = stock[key]
              const nextVal = valuation.referenceSell[idx] ?? null
              const changed = enabled && nextVal !== null && currentVal !== nextVal
              return { label: `卖 ${idx + 1} (S${idx + 1})`, side: 'sell' as const, enabled, currentVal, nextVal, changed }
            }),
          ]
          return (
            <div className="space-y-4 text-xs">
              <div className="rounded-xl border border-line bg-surface p-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-semibold text-fg">
                    {stock.name} · {stock.market === 'A_SHARE' ? 'A 股' : '港股'} {displayStockCode(stock.secid)}
                  </span>
                  <span className="num text-fg-muted">
                    估值 #{valuation.id} · 加权现值 {valuation.currency}{' '}
                    {valuation.weightedValue === null ? EMPTY : formatNumber(valuation.weightedValue)}
                  </span>
                </div>
                <div className="mt-1 text-[11px] text-fg-muted">
                  当前启用：买 {stock.buyLevelsCount} 档 / 卖 {stock.sellLevelsCount} 档（未启用末端档位保持休眠，历史价不擦除）
                </div>
              </div>

              <div className="overflow-x-auto rounded-xl border border-line">
                <table className="w-full text-center text-xs">
                  <thead className="border-b border-line bg-surface text-[11px] text-fg-muted">
                    <tr>
                      <th className="px-3 py-2 text-left">档位</th>
                      <th className="px-3 py-2">状态</th>
                      <th className="px-3 py-2">当前自选档位 ({stock.currency})</th>
                      <th className="px-3 py-2">→</th>
                      <th className="px-3 py-2">本次参考档位 ({valuation.currency})</th>
                    </tr>
                  </thead>
                  <tbody className="text-fg">
                    {previewRows.map((row) => (
                      <tr
                        key={row.label}
                        className={`border-t border-line/60 ${
                          row.changed ? 'bg-ai-bg/45' : !row.enabled ? 'bg-surface/40 text-fg-muted' : ''
                        }`}
                      >
                        <td className={`px-3 py-2 text-left font-medium ${row.side === 'buy' ? 'text-down' : 'text-up'}`}>
                          {row.label}
                        </td>
                        <td className="px-3 py-2">
                          <span className={`pill ${row.enabled ? 'bg-info/15 text-info' : 'bg-surface text-fg-muted'}`}>
                            {row.enabled ? '启用' : '休眠'}
                          </span>
                        </td>
                        <td className="num px-3 py-2">{row.currentVal === null ? EMPTY : formatNumber(row.currentVal)}</td>
                        <td className="px-2 py-2 text-fg-muted">→</td>
                        <td className={`num px-3 py-2 ${row.changed ? 'font-bold text-ai' : ''}`}>
                          {row.nextVal === null ? EMPTY : formatNumber(row.nextVal)}
                          {row.changed && <span className="ml-1.5 text-[10px] font-semibold text-warning">将更新</span>}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>

              <ul className="space-y-1 rounded-xl border border-warning/30 bg-warning/10 px-3.5 py-2.5 text-[11px] leading-relaxed text-fg">
                <li>· 仅覆盖当前启用的买 / 卖档位价格；未启用的休眠档位保留原历史价不擦除。</li>
                <li>· 将写入一条配置历史（stock_price_history），可随时在自选「历史」中还原到应用前版本。</li>
                <li>· 只影响该标的，不重新发起估值、不消耗积分。</li>
              </ul>

              <div className="flex justify-end gap-2 pt-1">
                <button
                  type="button"
                  className="btn-ghost text-xs"
                  disabled={applyMutation.isPending}
                  onClick={() => setApplyPreview(null)}
                >
                  取消
                </button>
                <button
                  type="button"
                  className="btn-danger text-xs"
                  disabled={applyMutation.isPending}
                  onClick={() => applyMutation.mutate({ valuationId: valuation.id, stockId: stock.id })}
                >
                  {applyMutation.isPending ? '应用中…' : '确认应用到自选'}
                </button>
              </div>
            </div>
          )
        })()}
      </Modal>
    </div>
  )
}
