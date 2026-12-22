import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { JobStep, TaskCenterItem, TaskDetail, TaskItem } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import DataTable, { type DataTableColumn } from '../components/DataTable'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import MarkdownView from '../components/MarkdownView'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { EvidenceReportPanel, parseEvidenceReport } from '../components/ValuationResult'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime, normalizeHealthReportMarkdown } from '../lib/format'
import { displayStockCode } from '../lib/stockCode'
import { useDocumentVisible } from '../lib/visibility'
import {
  ACTIVE_TASK_STATUSES as ACTIVE,
  TASK_STATUS_OPTIONS,
  TASK_TYPE_OPTIONS,
  durationBetween,
  formatDurationMs,
  taskErrorLabel,
  taskStatusLabel,
  taskStatusTone as statusTone,
  taskTypeLabel as typeLabel,
} from '../lib/tasks'

const PAGE_SIZE = 20
/** 后端合并分页的扫描窗口是每源 200 条，所以翻页上限为 200 / PAGE_SIZE。 */
const MAX_PAGES = 10

type StreamState = 'idle' | 'connected' | 'reconnecting'

/**
 * O-04：trace id 是跨 Java / Python / Kafka / DB 检索同一次任务的唯一键。
 * 点击即复制，便于在日志或消息里直接搜索。
 */
function TraceChip({ traceId }: { traceId: string }) {
  const toast = useToast()
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(traceId)
      toast.success('编号已复制')
    } catch {
      toast.error('复制失败，请手动选择编号')
    }
  }
  return (
    <button
      type="button"
      className="pill bg-brand/15 text-sky-300 transition hover:bg-brand/25"
      title={`追踪编号 ${traceId}（点击复制）`}
      onClick={() => void copy()}
    >
      追踪编号 {traceId.slice(0, 8)}… 复制
    </button>
  )
}

function progressBarClass(status: string): string {
  if (status === 'ERROR' || status === 'FAILED') return 'bg-danger'
  if (status === 'CANCELLED') return 'bg-fg-muted/50'
  if (status === 'PARTIAL') return 'bg-warning'
  if (status === 'DONE' || status === 'SUCCEEDED') return 'bg-success'
  return 'bg-info'
}

function taskResultHref(task: TaskCenterItem): { label: string; to: string } | null {
  if (task.conversationId != null && task.conversationId > 0) {
    return { label: '打开对话', to: `/research/ask?conversationId=${task.conversationId}` }
  }
  if (task.resultId != null && String(task.resultId) !== '') {
    if (task.resultType === 'VALUATION') {
      return { label: '查看估值', to: `/research/library?valuationId=${task.resultId}` }
    }
    if (task.resultType === 'RESEARCH_REPORT') {
      return { label: '查看研报', to: `/research/library?reportId=${task.resultId}` }
    }
  }
  return null
}

function progressOf(task: TaskCenterItem): number {
  if (task.progressTotal <= 0) {
    return task.status === 'DONE' ? 100 : 0
  }
  return Math.min(100, Math.round((task.progressCurrent / task.progressTotal) * 100))
}

function tokenText(item: TaskItem): string {
  if (item.promptTokens == null && item.completionTokens == null) {
    return EMPTY
  }
  return `${item.promptTokens ?? EMPTY} / ${item.completionTokens ?? EMPTY}`
}

const STEP_LABELS: Record<string, string> = {
  normalize: '校验持仓快照',
  concentration: '集中度分析',
  currency: '币种暴露核算',
  ladder: '档位偏离检查',
  discipline: '纪律风险提醒',
  compose: '生成体检报告',
}

function stepLabel(stepKey: string): string {
  return STEP_LABELS[stepKey] ?? stepKey
}

function StepTimeline({ steps }: { steps: JobStep[] }) {
  if (steps.length === 0) {
    return <div className="text-[11px] text-slate-500">任务尚未回传步骤。</div>
  }
  return (
    <details className="rounded-xl border border-line/70 bg-surface/50 px-3 py-2">
      <summary className="cursor-pointer select-none text-xs font-medium text-fg-muted hover:text-fg">
        执行步骤明细（{steps.length} 步）
      </summary>
      <div className="mt-2.5 space-y-2">
        {steps.map((step) => {
          const duration = formatDurationMs(durationBetween(step.startedAt, step.finishedAt))
          return (
            <div key={step.stepNo} className="rounded-lg border border-line bg-panel px-3 py-2">
              <div className="flex items-center justify-between gap-2 text-xs">
                <span className="font-medium text-fg">
                  {step.stepNo}. {stepLabel(step.stepKey)}
                </span>
                <span className="flex shrink-0 items-center gap-2 whitespace-nowrap">
                  <span className="num text-[11px] text-fg-muted">{duration ?? EMPTY}</span>
                  <span className={`pill whitespace-nowrap ${statusTone(step.status)}`}>{taskStatusLabel(step.status)}</span>
                </span>
              </div>
              <div className="mt-0.5 text-[10px] text-fg-muted">
                {step.finishedAt === null ? '进行中' : `完成于 ${formatDateTime(step.finishedAt)}`}
              </div>
            </div>
          )
        })}
      </div>
    </details>
  )
}

function kindLabel(kind: string): string {
  if (kind === 'BATCH') return '批量任务'
  if (kind === 'JOB') return '单次任务'
  return kind
}

function roleLabel(role: string | null | undefined): string {
  if (role === 'LEADER') return '主任务'
  if (role === 'FOLLOWER') return '复用结果'
  if (role === 'NONE' || !role) return '独立执行'
  return role
}

export default function TasksPage() {
  const queryClient = useQueryClient()
  // 隐藏标签页不保留任务详情 SSE，恢复可见时按退避策略重新连接
  const visible = useDocumentVisible()
  const confirm = useConfirm()
  const toast = useToast()
  const [searchParams, setSearchParams] = useSearchParams()
  const openId = searchParams.get('taskId')
  const typeFilter = searchParams.get('type') ?? ''
  const statusFilter = searchParams.get('status') ?? ''
  const page = Math.max(1, Number(searchParams.get('page') ?? '1') || 1)
  const offset = (page - 1) * PAGE_SIZE

  const patchParams = (patch: Record<string, string | null>) => {
    const next = new URLSearchParams(searchParams)
    for (const [key, value] of Object.entries(patch)) {
      if (value === null || value === '') {
        next.delete(key)
      } else {
        next.set(key, value)
      }
    }
    setSearchParams(next, { replace: true })
  }
  const setOpenId = (id: string | null) => patchParams({ taskId: id })
  const [streamState, setStreamState] = useState<StreamState>('idle')
  const reconnects = useRef(0)

  const tasksQuery = useQuery({
    queryKey: ['tasks-page', typeFilter, statusFilter, page],
    queryFn: () =>
      api.tasks.page({
        type: typeFilter || null,
        status: statusFilter || null,
        offset,
        limit: PAGE_SIZE,
      }),
    refetchInterval: 5000,
  })
  const tasks = tasksQuery.data?.items ?? []
  const total = tasksQuery.data?.total ?? 0
  const pageCount = Math.min(MAX_PAGES, Math.max(1, Math.ceil(total / PAGE_SIZE)))

  const detailQuery = useQuery({
    queryKey: ['task', openId],
    queryFn: () => api.tasks.detail(openId!),
    enabled: openId !== null,
    refetchInterval: (query) =>
      openId !== null && ACTIVE.has(query.state.data?.task.status ?? '') ? 3000 : false,
  })
  const detail: TaskDetail | null = detailQuery.data ?? null
  const active = detail !== null && ACTIVE.has(detail.task.status)

  const reportsQuery = useQuery({
    queryKey: ['health-reports'],
    queryFn: () => api.portfolio.healthReports(20),
    enabled: detail?.job?.resultType === 'HOLDING_HEALTH_REPORT',
  })
  const report = useMemo(() => {
    if (detail?.job?.resultId == null) return null
    return (reportsQuery.data ?? []).find((item) => String(item.id) === detail.job!.resultId) ?? null
  }, [detail?.job?.resultId, reportsQuery.data])

  const cancelMutation = useMutation({
    mutationFn: (id: string) => api.tasks.cancel(id),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ['tasks-page'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
      void queryClient.invalidateQueries({ queryKey: ['task', openId] })
      toast.success('已提交取消，未消耗积分将按规则退回')
    },
    onError: (err) => {
      toast.error(errorText(err, '取消失败'))
    },
  })

  const requestCancel = async (id: string) => {
    const ok = await confirm({
      title: '取消任务',
      description: '取消后停止后续子任务，并按未消耗进度退回积分；已产出的成果仍会保留。',
      confirmText: '确认取消',
      danger: true,
    })
    if (ok) {
      cancelMutation.mutate(id)
    }
  }

  const columns: DataTableColumn<TaskCenterItem>[] = [
    {
      key: 'task',
      header: '任务',
      align: 'left',
      render: (task) => (
        <div className="flex min-w-0 items-center gap-2">
          <span className="pill shrink-0 bg-surface text-fg-muted">{kindLabel(task.kind)}</span>
          <span className="truncate text-xs font-medium text-fg" title={`任务编号：${task.id}`}>
            {task.title || typeLabel(task.type)}
          </span>
        </div>
      ),
    },
    {
      key: 'type',
      header: '类型',
      align: 'center',
      render: (task) => <span className="whitespace-nowrap text-fg">{typeLabel(task.type)}</span>,
    },
    {
      key: 'status',
      header: '状态',
      align: 'center',
      render: (task) => (
        <span className={`pill whitespace-nowrap ring-1 ${statusTone(task.status)}`}>{taskStatusLabel(task.status)}</span>
      ),
    },
    {
      key: 'progress',
      header: '进度',
      align: 'center',
      render: (task) => (
        <div className="inline-flex items-center justify-center gap-2 whitespace-nowrap">
          <div className="h-1.5 w-24 overflow-hidden rounded-full bg-surface">
            <div className={`h-full rounded-full ${progressBarClass(task.status)}`} style={{ width: `${progressOf(task)}%` }} />
          </div>
          <span className="num text-[11px] text-fg-muted">
            {task.status === 'ERROR' && (task.failedCount ?? 0) > 0
              ? `失败 ${task.failedCount}`
              : task.status === 'CANCELLED'
                ? '已取消'
                : `${task.progressCurrent}/${task.progressTotal || '—'}`}
          </span>
        </div>
      ),
    },
    {
      key: 'points',
      header: '实扣积分',
      align: 'center',
      render: (task) => {
        if (task.aiSource === 'BYOK') {
          return <span className="whitespace-nowrap text-xs text-fg-muted">自有密钥 (0)</span>
        }
        const refunded = task.refundedPoints ?? 0
        const net = task.netPointsCharged ?? task.pointsCharged
        if (refunded > 0) {
          return (
            <span className="num whitespace-nowrap text-xs text-fg">
              {net} <span className="text-[10px] text-success">（已退 {refunded}）</span>
            </span>
          )
        }
        return <span className="num text-fg">{net}</span>
      },
    },
    {
      key: 'createdAt',
      header: '创建时间',
      align: 'center',
      render: (task) => <span className="num whitespace-nowrap text-[11px] text-fg-muted">{formatDateTime(task.createdAt)}</span>,
    },
    {
      key: 'actions',
      header: '操作',
      align: 'center',
      render: (task) => {
        if (ACTIVE.has(task.status)) {
          return (
            <button
              type="button"
              className="whitespace-nowrap rounded-lg border border-danger/35 px-2.5 py-1 text-xs text-danger hover:bg-danger/10"
              onClick={(event) => {
                event.stopPropagation()
                void requestCancel(task.id)
              }}
            >
              取消
            </button>
          )
        }
        const resultLink = taskResultHref(task)
        if (resultLink !== null) {
          return (
            <Link
              to={resultLink.to}
              className="whitespace-nowrap text-xs font-medium text-ai hover:underline"
              onClick={(event) => event.stopPropagation()}
            >
              {resultLink.label}
            </Link>
          )
        }
        return <span className="whitespace-nowrap text-xs text-fg-muted">详情</span>
      },
    },
  ]

  // SSE：断线后指数退避重连，重连成功给出「已重连」提示；轮询始终作为兜底。
  useEffect(() => {
    if (openId === null || !active || !visible) {
      setStreamState('idle')
      return
    }
    let source: EventSource | null = null
    let timer: number | null = null
    let disposed = false
    reconnects.current = 0
    const refresh = () => {
      void queryClient.invalidateQueries({ queryKey: ['tasks-page'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
      void queryClient.invalidateQueries({ queryKey: ['task', openId] })
    }
    const connect = () => {
      if (disposed) {
        return
      }
      source = new EventSource(api.tasks.streamUrl(openId), { withCredentials: true })
      source.onopen = () => {
        if (reconnects.current > 0) {
          toast.info('实时连接已恢复，进度已重新同步')
        }
        reconnects.current = 0
        setStreamState('connected')
        refresh()
      }
      source.onerror = () => {
        source?.close()
        source = null
        if (disposed) {
          return
        }
        reconnects.current += 1
        setStreamState('reconnecting')
        const delay = Math.min(15000, 1000 * 2 ** Math.min(reconnects.current - 1, 4))
        timer = window.setTimeout(connect, delay)
      }
      for (const event of ['job-progress', 'job-status', 'task-progress', 'batch-status', 'done', 'error']) {
        source.addEventListener(event, refresh)
      }
      source.onmessage = refresh
    }
    connect()
    return () => {
      disposed = true
      if (timer !== null) {
        window.clearTimeout(timer)
      }
      source?.close()
      setStreamState('idle')
    }
  }, [openId, active, queryClient, toast, visible])

  const prevStatusRef = useRef<string | null>(null)
  useEffect(() => {
    const status = detail?.task.status ?? null
    const prev = prevStatusRef.current
    prevStatusRef.current = status
    if (prev !== null && ACTIVE.has(prev) && status !== null && !ACTIVE.has(status)) {
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks-page'] })
    }
  }, [detail?.task.status, queryClient])

  const batchItems = detail?.batch?.items ?? []
  const refundedItems = batchItems.filter((item) => item.refunded === true)
  const refundedPoints = refundedItems.reduce((sum, item) => sum + (item.unitPoints ?? 0), 0)
  const batchPromptTokens = batchItems.reduce((sum, item) => sum + (item.promptTokens ?? 0), 0)
  const batchCompletionTokens = batchItems.reduce((sum, item) => sum + (item.completionTokens ?? 0), 0)
  const traceId = detail?.batch?.traceId ?? detail?.job?.traceId ?? null
  const jobDuration = detail?.job
    ? formatDurationMs(durationBetween(detail.job.startedAt, detail.job.finishedAt))
    : null

  return (
    <div className="space-y-6">
      <PageHeader
        title="任务中心"
        subtitle="统一查看估值、研报与后台任务进度、结果直达链接与实扣/退款明细。"
        meta={tasksQuery.isFetching ? '刷新中…' : `共 ${total} 条任务`}
        actions={
          <Link to="/settings#points-ledger" className="btn-ghost whitespace-nowrap text-xs">
            积分流水对账（含问段永平）→
          </Link>
        }
      />

      <section className="card p-4">
        <div className="grid gap-3 md:grid-cols-3">
          <div>
            <label className="label">类型</label>
            <select
              className="input"
              value={typeFilter}
              onChange={(event) => patchParams({ type: event.target.value, page: '1' })}
            >
              {TASK_TYPE_OPTIONS.map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </select>
          </div>
          <div>
            <label className="label">状态</label>
            <select
              className="input"
              value={statusFilter}
              onChange={(event) => patchParams({ status: event.target.value, page: '1' })}
            >
              {TASK_STATUS_OPTIONS.map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </select>
          </div>
          <div className="flex flex-wrap items-end justify-between gap-2">
            <div className="text-[11px] text-fg-muted">
              第 {page} / {pageCount} 页 · 每页 {PAGE_SIZE} 条
              {total > MAX_PAGES * PAGE_SIZE && <div>仅展示最近 {MAX_PAGES * PAGE_SIZE} 条</div>}
            </div>
            <div className="flex items-center gap-2">
              <button
                className="btn-ghost"
                disabled={page <= 1}
                onClick={() => patchParams({ page: String(page - 1) })}
              >
                上一页
              </button>
              <button
                className="btn-ghost"
                disabled={page >= pageCount}
                onClick={() => patchParams({ page: String(page + 1) })}
              >
                下一页
              </button>
            </div>
          </div>
        </div>
      </section>

      <section className="card p-4">
        <DataTable
          columns={columns}
          rows={tasks}
          rowKey={(task) => task.id}
          loading={tasksQuery.isLoading}
          error={tasksQuery.error}
          onRetry={() => void tasksQuery.refetch()}
          onRowClick={(task) => setOpenId(task.id)}
          minWidth="900px"
          empty={
            <EmptyState
              title="暂无任务"
              description={
                typeFilter === '' && statusFilter === ''
                  ? '去持仓页发起一次体检，或到 AI 估值页开跑一个批次；完成后会在这里汇总进度与退款。'
                  : '当前筛选条件下没有任务，可放宽类型或状态筛选。'
              }
              compact
            />
          }
        />
      </section>

      <Modal
        open={openId !== null}
        title={detail === null ? '任务详情' : (detail.task.title || typeLabel(detail.task.type))}
        onClose={() => setOpenId(null)}
        width="max-w-4xl"
      >
        {detail === null ? (
          detailQuery.isError ? (
            <ErrorState
              error={detailQuery.error}
              onRetry={() => void detailQuery.refetch()}
              title="任务详情读取失败"
            />
          ) : (
            <div className="py-8 text-center text-sm text-slate-500">加载中…</div>
          )
        ) : (
          <div className="space-y-4">
            <div className="flex flex-wrap items-center gap-2 text-xs text-slate-400">
              <span className={`pill ring-1 ${statusTone(detail.task.status)}`}>
                {taskStatusLabel(detail.task.status)}
              </span>
              <span>{kindLabel(detail.task.kind)}</span>
              {detail.task.aiSource === 'BYOK' ? (
                <span>自有密钥（0 积分）</span>
              ) : (
                <span>
                  实扣 {detail.task.netPointsCharged ?? detail.task.pointsCharged} 积分
                  {(detail.job?.refunded || refundedPoints > 0) && (
                    <span className="ml-1 text-emerald-300">
                      （已退 {detail.job?.refunded ? Math.max(1, detail.task.refundedPoints ?? 1) : refundedPoints} 积分）
                    </span>
                  )}
                </span>
              )}
              {active && (
                <span className="pill bg-slate-500/15 text-slate-300">
                  {streamState === 'reconnecting' ? '实时连接中断，重连中…' : '实时连接中'}
                </span>
              )}
              {detail.job !== null && <span>耗时 {jobDuration ?? EMPTY}</span>}
            </div>

            <details className="rounded-lg border border-line/60 bg-ink/40 px-3 py-2 text-[11px] text-slate-500">
              <summary className="cursor-pointer select-none hover:text-slate-300">技术详情与编号</summary>
              <div className="mt-2 flex flex-wrap items-center gap-2">
                <span className="font-mono text-fg-muted">任务编号：{detail.task.id}</span>
                {traceId !== null && traceId !== '' && <TraceChip traceId={traceId} />}
                <span>
                  扣费 {detail.task.pointsCharged} 积分
                  {detail.batch !== null && refundedPoints > 0 && ` · 已退 ${refundedPoints} 分`}
                  {detail.batch !== null &&
                    ` · 令牌 ${batchPromptTokens + batchCompletionTokens}（入 ${batchPromptTokens} / 出 ${batchCompletionTokens}）`}
                  {detail.job !== null && ` · 耗时 ${jobDuration ?? EMPTY}`}
                </span>
              </div>
            </details>

            {(detail.job?.errorCode != null || detail.job?.errorMessage != null) && (
              <div className="rounded-xl border border-red-500/30 bg-red-500/10 px-3 py-2 text-xs text-red-200">
                <div className="font-semibold">
                  错误码 {detail.job?.errorCode ?? EMPTY}：{taskErrorLabel(detail.job?.errorCode)}
                </div>
                {detail.job?.errorMessage != null && (
                  <div className="mt-1 text-red-300">{detail.job.errorMessage}</div>
                )}
              </div>
            )}

            <div>
              <div className="mb-1 flex justify-between text-[11px] text-slate-500">
                <span>{detail.task.progressText ?? '进度'}</span>
                <span>
                  {detail.task.progressCurrent}/{detail.task.progressTotal || '—'}
                </span>
              </div>
              <div className="h-2 overflow-hidden rounded-full bg-surface">
                <div className={`h-full rounded-full ${progressBarClass(detail.task.status)}`} style={{ width: `${progressOf(detail.task)}%` }} />
              </div>
            </div>

            {detail.job !== null && (
              <StepTimeline steps={detail.job.steps} />
            )}

            {detail.batch !== null && (
              <div className="space-y-2">
                <h3 className="text-sm font-bold text-white">批次子任务</h3>
                <div className="overflow-x-auto rounded-xl border border-line">
                  <table className="w-full min-w-[760px] text-center text-xs">
                    <thead className="border-b border-line bg-surface text-[11px] uppercase tracking-wider text-fg-muted">
                      <tr>
                        <th className="whitespace-nowrap px-3 py-2.5 text-center">标的</th>
                        <th className="whitespace-nowrap px-3 py-2.5 text-center">状态</th>
                        <th className="whitespace-nowrap px-3 py-2.5 text-center">角色</th>
                        <th className="whitespace-nowrap px-3 py-2.5 text-center">耗时</th>
                        <th className="whitespace-nowrap px-3 py-2.5 text-center">积分</th>
                        <th className="min-w-[200px] whitespace-nowrap px-3 py-2.5 text-left">错误原因</th>
                      </tr>
                    </thead>
                    <tbody>
                      {detail.batch.items.map((item) => (
                        <tr key={item.subTaskId} className="border-b border-line/60 text-center align-middle">
                          <td className="whitespace-nowrap px-3 py-2.5 text-center align-middle text-fg">
                            {item.stockName}
                            <span className="ml-1 font-mono text-[10px] text-fg-muted">{displayStockCode(item.secid)}</span>
                            {item.cacheHit && <span className="ml-1 pill whitespace-nowrap bg-surface text-fg-muted">缓存命中</span>}
                            {item.degraded === true && (
                              <span className="ml-1 pill whitespace-nowrap bg-warning/15 text-warning">降级</span>
                            )}
                          </td>
                          <td className="whitespace-nowrap px-3 py-2.5 text-center align-middle">
                            <span className={`pill whitespace-nowrap ${statusTone(item.status)}`}>{taskStatusLabel(item.status)}</span>
                          </td>
                          <td className="whitespace-nowrap px-3 py-2.5 text-center align-middle text-fg-muted">{roleLabel(item.singleflightRole)}</td>
                          <td className="num whitespace-nowrap px-3 py-2.5 text-center align-middle text-fg">{formatDurationMs(item.latencyMs) ?? EMPTY}</td>
                          <td className="num whitespace-nowrap px-3 py-2.5 text-center align-middle text-fg">
                            {item.refunded === true ? (
                              <span className="whitespace-nowrap text-success">已退 {item.unitPoints ?? 0}</span>
                            ) : (
                              (item.unitPoints ?? 0)
                            )}
                          </td>
                          <td className="min-w-[200px] max-w-[300px] px-3 py-2.5 text-left align-middle text-danger">
                            {item.errorCode == null ? (
                              EMPTY
                            ) : (
                              <>
                                <div>
                                  {taskErrorLabel(item.errorCode)}
                                </div>
                                {item.errorMessage != null && (
                                  <div className="mt-0.5 text-[10px] text-danger/80">{item.errorMessage}</div>
                                )}
                                {item.evidenceReportJson != null && item.evidenceReportJson !== '' && (
                                  <details className="mt-1 rounded border border-line/60 bg-ink/40 px-2 py-1">
                                    <summary className="cursor-pointer text-[10px] text-slate-400">
                                      证据归因（检索了什么、缺什么）
                                    </summary>
                                    <div className="mt-1">
                                      <EvidenceReportPanel
                                        report={parseEvidenceReport(item.evidenceReportJson)}
                                        refusal={item.errorCode === 'EVIDENCE_INSUFFICIENT'}
                                      />
                                    </div>
                                  </details>
                                )}
                              </>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                <details className="rounded-xl border border-line bg-surface/50 px-3 py-2 text-[11px] text-fg-muted">
                  <summary className="cursor-pointer select-none hover:text-fg">技术详情（模型与令牌消耗）</summary>
                  <div className="mt-2 space-y-1">
                    {detail.batch.items.map((item) => (
                      <div key={`tech-${item.subTaskId}`} className="flex flex-wrap gap-x-2">
                        <span className="text-fg">{item.stockName}</span>
                        <span>模型 {item.modelUsed ?? EMPTY}</span>
                        <span className="num">令牌(入/出) {tokenText(item)}</span>
                      </div>
                    ))}
                  </div>
                </details>
              </div>
            )}

            {report !== null && (
              <div className="space-y-2">
                <h3 className="text-sm font-bold text-fg">体检报告</h3>
                <div className="rounded-xl border border-line bg-surface p-4 text-sm leading-relaxed text-fg">
                  <MarkdownView content={normalizeHealthReportMarkdown(report.reportMarkdown || report.sanitizedHtml)} />
                </div>
              </div>
            )}

            <div className="flex flex-wrap justify-end gap-2">
              <Link className="btn-ghost whitespace-nowrap" to="/settings#points-ledger" onClick={() => setOpenId(null)}>
                去积分流水对账
              </Link>
              {(() => {
                const link = taskResultHref(detail.task)
                return link ? (
                  <Link className="btn-primary whitespace-nowrap" to={link.to} onClick={() => setOpenId(null)}>
                    {link.label}
                  </Link>
                ) : null
              })()}
              {active && (
                <button
                  className="btn-danger whitespace-nowrap"
                  disabled={cancelMutation.isPending}
                  onClick={() => void requestCancel(detail.task.id)}
                >
                  {cancelMutation.isPending ? '取消中…' : '取消任务'}
                </button>
              )}
            </div>
          </div>
        )}
      </Modal>
    </div>
  )
}
