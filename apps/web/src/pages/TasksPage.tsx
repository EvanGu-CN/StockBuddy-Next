import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { JobStep, TaskCenterItem, TaskDetail, TaskItem } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import DataTable, { type DataTableColumn } from '../components/DataTable'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { EvidenceReportPanel, parseEvidenceReport } from '../components/ValuationResult'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime } from '../lib/format'
import { displayStockCode } from '../lib/stockCode'
import { useTheme } from '../lib/theme'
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
      toast.success('追踪编号已复制，可在系统日志中检索')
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
      追踪编号 {traceId.slice(0, 10)}… 复制
    </button>
  )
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

/** 步骤 outputJson 只抽取前几个原始值做摘要，结构化内容仍以报告为准。 */
function summarizeOutput(json: string | null): string {
  if (json === null || json.trim() === '') {
    return ''
  }
  try {
    const parsed = JSON.parse(json) as unknown
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return ''
    }
    const parts: string[] = []
    for (const [key, value] of Object.entries(parsed as Record<string, unknown>)) {
      if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') {
        parts.push(`${key}: ${String(value)}`)
      }
      if (parts.length >= 5) {
        break
      }
    }
    return parts.join(' · ')
  } catch {
    return ''
  }
}

function StepTimeline({ steps }: { steps: JobStep[] }) {
  if (steps.length === 0) {
    return <div className="text-[11px] text-slate-500">任务尚未回传步骤。</div>
  }
  return (
    <div className="space-y-2">
      {steps.map((step) => {
        const duration = formatDurationMs(durationBetween(step.startedAt, step.finishedAt))
        const summary = summarizeOutput(step.outputJson)
        return (
          <div key={step.stepNo} className="rounded-xl border border-line bg-ink/40 px-3 py-2">
            <div className="flex items-center justify-between gap-2 text-xs">
              <span className="text-slate-200">
                {step.stepNo}. {step.stepKey}
              </span>
              <span className="flex items-center gap-2">
                <span className="num text-[11px] text-slate-500">{duration ?? EMPTY}</span>
                <span className={`pill ${statusTone(step.status)}`}>{taskStatusLabel(step.status)}</span>
              </span>
            </div>
            <div className="mt-1 text-[10px] text-slate-500">
              {step.finishedAt === null ? '进行中' : `完成于 ${formatDateTime(step.finishedAt)}`}
            </div>
            {summary !== '' && <div className="mt-1 break-all text-[10px] text-slate-400">{summary}</div>}
          </div>
        )
      })}
    </div>
  )
}

function kindLabel(kind: string): string {
  if (kind === 'BATCH') return '批量任务'
  if (kind === 'JOB') return '单次任务'
  return kind
}

function roleLabel(role: string | null | undefined): string {
  if (role === 'LEADER') return '主查询'
  if (role === 'FOLLOWER') return '复用结果'
  return role ?? EMPTY
}

export default function TasksPage() {
  const queryClient = useQueryClient()
  // 隐藏标签页不保留任务详情 SSE，恢复可见时按退避策略重新连接
  const visible = useDocumentVisible()
  const { theme } = useTheme()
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
      align: 'center',
      render: (task) => (
        <div className="inline-flex items-center justify-center gap-2 whitespace-nowrap">
          <span className="pill bg-surface text-fg-muted">{kindLabel(task.kind)}</span>
          <span className="font-mono text-xs text-fg">{task.id}</span>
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
          <div className="h-1.5 w-28 overflow-hidden rounded-full bg-surface">
            <div className="h-full rounded-full bg-info" style={{ width: `${progressOf(task)}%` }} />
          </div>
          <span className="num text-[11px] text-fg-muted">
            {task.progressCurrent}/{task.progressTotal || '—'}
          </span>
        </div>
      ),
    },
    {
      key: 'points',
      header: '积分',
      align: 'center',
      render: (task) => <span className="num text-fg">{task.pointsCharged}</span>,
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
      render: (task) =>
        ACTIVE.has(task.status) ? (
          <button
            type="button"
            className="rounded-lg border border-danger/35 px-2.5 py-1 text-xs text-danger hover:bg-danger/10"
            onClick={(event) => {
              event.stopPropagation()
              void requestCancel(task.id)
            }}
          >
            取消
          </button>
        ) : (
          <span className="text-xs text-fg-muted">{EMPTY}</span>
        ),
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
        subtitle="统一查看批量任务与单次后台任务：筛选、分页、步骤时间线、令牌与耗时、积分退款状态。"
        meta={tasksQuery.isFetching ? '刷新中…' : `共 ${total} 条任务`}
      />

      <section className="card overflow-hidden p-0">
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

      <section className="card overflow-hidden p-0">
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
        title={detail === null ? '任务详情' : `${typeLabel(detail.task.type)} · ${detail.task.id}`}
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
              <span>当前扣费 {detail.task.pointsCharged}</span>
              {detail.job !== null && (
                <span className={detail.job.refunded ? 'text-emerald-300' : 'text-slate-500'}>
                  {detail.job.refunded ? '已退款' : '未退款'}
                </span>
              )}
              {detail.batch !== null && (
                <span className={refundedPoints > 0 ? 'text-emerald-300' : 'text-slate-500'}>
                  {refundedPoints > 0 ? `已退款 ${refundedPoints} 分（${refundedItems.length} 个子任务）` : '未退款'}
                </span>
              )}
              {active && (
                <span className="pill bg-slate-500/15 text-slate-300">
                  {streamState === 'reconnecting' ? '实时连接中断，重连中…' : '实时连接中'}
                </span>
              )}
              {detail.job !== null && <span>耗时 {jobDuration ?? EMPTY}</span>}
            </div>

            <div className="flex flex-wrap items-center gap-2 rounded-lg border border-line/60 bg-ink/40 px-3 py-2 text-[11px] text-slate-500">
              {traceId !== null && traceId !== '' ? (
                <TraceChip traceId={traceId} />
              ) : (
                <span className="pill bg-surface text-fg-muted">历史任务无追踪编号</span>
              )}
              <span>
                成本：扣费 {detail.task.pointsCharged} 积分
                {detail.batch !== null && ` · 已退款 ${refundedPoints} 分（${refundedItems.length} 个子任务）`}
                {detail.batch !== null &&
                  ` · 令牌合计 ${batchPromptTokens + batchCompletionTokens}（入 ${batchPromptTokens} / 出 ${batchCompletionTokens}）`}
                {detail.job !== null && ` · 耗时 ${jobDuration ?? EMPTY}`}
              </span>
            </div>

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
                <div className="h-full rounded-full bg-info" style={{ width: `${progressOf(detail.task)}%` }} />
              </div>
            </div>

            {detail.job !== null && (
              <div className="space-y-3">
                <h3 className="text-sm font-bold text-white">步骤时间线</h3>
                <StepTimeline steps={detail.job.steps} />
                <div className="text-[11px] text-fg-muted">
                  令牌：后台任务链路未单独统计令牌消耗（仅批量估值任务记录输入与输出令牌），此处不展示。
                </div>
              </div>
            )}

            {detail.batch !== null && (
              <div className="space-y-2">
                <h3 className="text-sm font-bold text-white">批次子任务</h3>
                <div className="overflow-x-auto rounded-xl border border-line">
                  <table className="w-full min-w-[820px] text-center text-xs">
                    <thead className="border-b border-line bg-surface text-[11px] uppercase tracking-wider text-fg-muted">
                      <tr>
                        <th className="px-3 py-2.5 text-center">标的</th>
                        <th className="px-3 py-2.5 text-center">状态</th>
                        <th className="px-3 py-2.5 text-center">角色</th>
                        <th className="px-3 py-2.5 text-center">模型</th>
                        <th className="px-3 py-2.5 text-center">令牌(入/出)</th>
                        <th className="px-3 py-2.5 text-center">耗时</th>
                        <th className="px-3 py-2.5 text-center">积分</th>
                        <th className="px-3 py-2.5 text-center">错误原因</th>
                      </tr>
                    </thead>
                    <tbody>
                      {detail.batch.items.map((item) => (
                        <tr key={item.subTaskId} className="border-b border-line/60 text-center align-middle">
                          <td className="px-3 py-2.5 text-center align-middle text-fg">
                            {item.stockName}
                            <span className="ml-1 font-mono text-[10px] text-fg-muted">{displayStockCode(item.secid)}</span>
                            {item.cacheHit && <span className="ml-1 pill bg-surface text-fg-muted">缓存命中</span>}
                            {item.degraded === true && (
                              <span className="ml-1 pill bg-warning/15 text-warning">降级</span>
                            )}
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle">
                            <span className={`pill ${statusTone(item.status)}`}>{taskStatusLabel(item.status)}</span>
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle text-fg-muted">{roleLabel(item.singleflightRole)}</td>
                          <td className="px-3 py-2.5 text-center align-middle text-fg-muted">{item.modelUsed ?? EMPTY}</td>
                          <td className="num px-3 py-2.5 text-center align-middle text-fg">{tokenText(item)}</td>
                          <td className="num px-3 py-2.5 text-center align-middle text-fg">{formatDurationMs(item.latencyMs) ?? EMPTY}</td>
                          <td className="num px-3 py-2.5 text-center align-middle text-fg">
                            {item.refunded === true ? (
                              <span className="text-success">已退 {item.unitPoints ?? 0}</span>
                            ) : (
                              (item.unitPoints ?? 0)
                            )}
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle text-danger">
                            {item.errorCode == null ? (
                              EMPTY
                            ) : (
                              <>
                                <div>
                                  {item.errorCode}：{taskErrorLabel(item.errorCode)}
                                </div>
                                {item.errorMessage != null && (
                                  <div className="text-[10px] text-red-200/80">{item.errorMessage}</div>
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
              </div>
            )}

            {report !== null && (
              <div className="space-y-2">
                <h3 className="text-sm font-bold text-fg">体检报告</h3>
                <div
                  className={`${theme === 'dark' ? 'prose prose-invert' : 'prose prose-slate'} max-w-none rounded-xl border border-line bg-surface p-4 text-sm leading-relaxed text-fg`}
                  dangerouslySetInnerHTML={{ __html: report.sanitizedHtml }}
                />
              </div>
            )}

            <div className="flex justify-end gap-2">
              {active && (
                <button
                  className="btn-danger"
                  disabled={cancelMutation.isPending}
                  onClick={() => void requestCancel(detail.task.id)}
                >
                  {cancelMutation.isPending ? '取消中…' : '取消任务'}
                </button>
              )}
              <button className="btn-ghost" onClick={() => setOpenId(null)}>
                关闭
              </button>
            </div>
          </div>
        )}
      </Modal>
    </div>
  )
}
