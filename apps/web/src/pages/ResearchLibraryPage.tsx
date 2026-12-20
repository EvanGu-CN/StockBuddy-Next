import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type { Market, ResearchLibraryItem, ResearchSourceType, ValuationLibraryDetail } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import { useCompanyDrawer } from '../components/CompanyDrawer'
import AgentTracePanel from '../components/research/AgentTracePanel'
import ReportReadingView from '../components/research/ReportReadingView'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import MarkdownView from '../components/MarkdownView'
import PageHeader from '../components/PageHeader'
import { SkeletonText } from '../components/Skeleton'
import { useToast } from '../components/Toast'
import { EvidencePanel, ScenarioCards } from '../components/ValuationResult'
import { clearDraft, draftSlot, loadDraft, saveDraft, useUnsavedGuard } from '../lib/draft'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime, formatNumber } from '../lib/format'
import { RESEARCH_SOURCE_LABELS as SOURCE_LABELS } from '../lib/research'
import { displayStockCode, normalizeStockSearchQuery, toInternalSecid } from '../lib/stockCode'

const IMPORT_DRAFT_KEY = draftSlot('research-import')

interface ImportDraft {
  title: string
  market: Market
  secid: string
  summary: string
  contentMd: string
}

function isImportDraft(value: unknown): value is ImportDraft {
  if (typeof value !== 'object' || value === null) {
    return false
  }
  const draft = value as Partial<ImportDraft>
  return (
    typeof draft.title === 'string' &&
    (draft.market === 'A_SHARE' || draft.market === 'HK_STOCK') &&
    typeof draft.secid === 'string' &&
    typeof draft.summary === 'string' &&
    typeof draft.contentMd === 'string'
  )
}

function modeLabel(mode: string | null | undefined): string {
  if (mode === 'QUICK') {
    return '快速'
  }
  return mode === 'COMPREHENSIVE' ? '全面' : EMPTY
}

function marketDisplay(market: Market): string {
  return market === 'A_SHARE' ? 'A 股' : '港股'
}

/** 估值成果是只读视图：直接读 ai_valuations，没有版本历史，也不接受写入。 */
function ValuationDetailPanel({ detail }: { detail: ValuationLibraryDetail }) {
  const { openCompany } = useCompanyDrawer()
  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-start justify-between gap-3 border-b border-line pb-4">
        <div>
          <h2 className="text-xl font-bold text-fg">{detail.stockName} · AI 估值报告</h2>
          <div className="mt-1.5 flex flex-wrap items-center gap-2 text-xs text-fg-muted">
            <span className="pill bg-surface text-fg-muted">只读视图</span>
            <span className="pill bg-ai-bg text-ai">{modeLabel(detail.valuationMode)}</span>
            {detail.structureStatus === 'DEGRADED_TEXT_ONLY' && (
              <span className="pill bg-warning/15 text-warning">降级文本</span>
            )}
            <span className="num">
              {marketDisplay(detail.market)} · {displayStockCode(detail.secid)} · 数据时点 {detail.dataAsOf ?? EMPTY} · 生成{' '}
              {formatDateTime(detail.createdAt)} · 引擎 {detail.engineVersion ?? EMPTY}
            </span>
          </div>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            className="btn-ghost min-h-[32px] px-3 py-1 text-xs"
            onClick={() =>
              openCompany({ market: detail.market, secid: detail.secid, name: detail.stockName })
            }
          >
            公司上下文
          </button>
          <a
            className="btn-ghost min-h-[32px] px-3 py-1 text-xs"
            href={api.researchLibrary.valuationDownloadUrl(detail.id)}
            target="_blank"
            rel="noreferrer"
          >
            下载 .md
          </a>
          <Link
            className="btn-ghost min-h-[32px] px-3 py-1 text-xs"
            to="/research/ask"
          >
            问段永平
          </Link>
          <Link
            className="btn-primary min-h-[32px] px-3 py-1 text-xs"
            to={
              typeof detail.watchlistStockId === 'number'
                ? `/valuation?stocks=${detail.watchlistStockId}`
                : '/valuation'
            }
          >
            去 AI 估值
          </Link>
        </div>
      </div>

      <div className="rounded-xl border border-ai-border bg-ai-bg p-4">
        <div className="flex flex-wrap items-baseline justify-between gap-2">
          <div className="text-xs font-semibold text-ai">加权内在现值（服务端按概率复算）</div>
          <div className="num text-2xl font-bold text-fg">
            {detail.currency} {detail.weightedValue === null ? EMPTY : formatNumber(detail.weightedValue)}
          </div>
        </div>
        <div className="mt-1 text-xs text-fg-muted">不确定性：{detail.uncertainty ?? EMPTY}</div>
      </div>

      <div>
        <div className="label">三情景区间</div>
        <ScenarioCards scenariosJson={detail.scenariosJson} currency={detail.currency} />
      </div>

      <div>
        <div className="label">可追溯证据链</div>
        <EvidencePanel citationsJson={detail.citationsJson} />
      </div>

      <div className="space-y-2">
        <div className="label">深度取证分析纪要</div>
        {!detail.fullReportMd || detail.fullReportMd.trim() === '' ? (
          <div className="text-xs text-fg-muted">该估值未保留深度取证纪要。</div>
        ) : (
          <>
            <div className="rounded-xl border border-line bg-surface p-4">
              <MarkdownView content={detail.fullReportMd} />
            </div>
            <details className="rounded-xl border border-line bg-panel px-3 py-2">
              <summary className="cursor-pointer text-xs text-fg-muted hover:text-fg">
                查看原始 Markdown 文本
              </summary>
              <pre className="mt-2 max-h-80 overflow-auto whitespace-pre-wrap font-mono text-xs text-fg-muted">
                {detail.fullReportMd}
              </pre>
            </details>
          </>
        )}
      </div>

      <p className="text-xs text-fg-muted">
        只读视图直接读取估值表，不复制到研报表：因此没有版本历史，也不能追加版本或删除；下载的 .md 与本页同源。
      </p>
    </div>
  )
}

export default function ResearchLibraryPage() {
  const queryClient = useQueryClient()
  const confirm = useConfirm()
  const toast = useToast()
  const { openCompany } = useCompanyDrawer()
  const [searchParams, setSearchParams] = useSearchParams()
  const sourceType = searchParams.get('sourceType') ?? ''
  const market = searchParams.get('market') ?? ''
  const secid = searchParams.get('secid') ?? ''
  const keyword = searchParams.get('q') ?? ''
  const selectedReportId = Number(searchParams.get('reportId') ?? '0')
  const selectedValuationId = Number(searchParams.get('valuationId') ?? '0')

  const initialImport = useMemo(() => {
    const stored = loadDraft<ImportDraft>(IMPORT_DRAFT_KEY)
    return stored !== null && isImportDraft(stored.data) ? stored : null
  }, [])
  const [activeRevisionNo, setActiveRevisionNo] = useState<number | null>(null)
  const [importOpen, setImportOpen] = useState(
    initialImport !== null && (initialImport.data.title !== '' || initialImport.data.contentMd !== ''),
  )
  const [title, setTitle] = useState(initialImport?.data.title ?? '')
  const [importMarket, setImportMarket] = useState<Market>(initialImport?.data.market ?? 'A_SHARE')
  const [importSecid, setImportSecid] = useState(
    initialImport?.data.secid ? displayStockCode(initialImport.data.secid) : '601318',
  )
  const [summary, setSummary] = useState(initialImport?.data.summary ?? '')
  const [contentMd, setContentMd] = useState(initialImport?.data.contentMd ?? '')
  const [revisionMd, setRevisionMd] = useState('')
  const [draftSavedAt, setDraftSavedAt] = useState<string | null>(initialImport?.savedAt ?? null)

  useUnsavedGuard(title !== '' || summary !== '' || contentMd !== '')

  useEffect(() => {
    if (title === '' && summary === '' && contentMd === '') {
      clearDraft(IMPORT_DRAFT_KEY)
      setDraftSavedAt(null)
      return
    }
    saveDraft<ImportDraft>(IMPORT_DRAFT_KEY, { title, market: importMarket, secid: importSecid, summary, contentMd })
  }, [title, importMarket, importSecid, summary, contentMd])

  const clearImportDraft = async () => {
    const ok = await confirm({
      title: '清空导入草稿？',
      description: '标题、摘要、正文与标的信息会从当前会话草稿中删除且不可恢复。',
      confirmText: '清空草稿',
      danger: true,
    })
    if (!ok) {
      return
    }
    clearDraft(IMPORT_DRAFT_KEY)
    setTitle('')
    setSummary('')
    setContentMd('')
    setImportMarket('A_SHARE')
    setImportSecid('1.601318')
    setDraftSavedAt(null)
  }

  const updateParam = (key: string, value: string) => {
    const next = new URLSearchParams(searchParams)
    if (value === '') {
      next.delete(key)
    } else {
      next.set(key, value)
    }
    setSearchParams(next, { replace: true })
  }

  /** 研报与估值共用一个选中态：写进 URL 的分别是 reportId / valuationId，互斥。 */
  const select = (item: ResearchLibraryItem) => {
    setActiveRevisionNo(null)
    // 后端对不适用的 id 字段可能省略（undefined）而不是返回 null，两者都要当成「没有」
    if (typeof item.valuationId === 'number') {
      show('valuationId', item.valuationId)
      return
    }
    if (typeof item.reportId === 'number') {
      show('reportId', item.reportId)
    }
  }

  const show = (key: 'reportId' | 'valuationId', id: number) => {
    const next = new URLSearchParams(searchParams)
    next.set(key, String(id))
    next.delete(key === 'reportId' ? 'valuationId' : 'reportId')
    setSearchParams(next, { replace: true })
  }

  const resolvedFilterSecid = useMemo(() => {
    const cleaned = normalizeStockSearchQuery(secid)
    if (!cleaned) return null
    if (cleaned.includes('.')) return cleaned
    if (market === 'A_SHARE' || market === 'HK_STOCK') {
      return toInternalSecid(market, cleaned)
    }
    if (/^\d{6}$/.test(cleaned)) {
      return toInternalSecid('A_SHARE', cleaned)
    }
    if (/^\d{4,5}$/.test(cleaned)) {
      return toInternalSecid('HK_STOCK', cleaned)
    }
    return cleaned
  }, [secid, market])

  const listQuery = useQuery({
    queryKey: ['research-library', sourceType, market, resolvedFilterSecid ?? '', keyword],
    queryFn: () =>
      api.researchLibrary.list({
        sourceType: sourceType || null,
        market: market || null,
        secid: resolvedFilterSecid,
        q: keyword || null,
      }),
  })

  const detailQuery = useQuery({
    queryKey: ['research-detail', selectedReportId],
    queryFn: () => api.researchLibrary.detail(selectedReportId),
    enabled: selectedReportId > 0,
  })

  const valuationQuery = useQuery({
    queryKey: ['research-valuation', selectedValuationId],
    queryFn: () => api.researchLibrary.valuationDetail(selectedValuationId),
    enabled: selectedValuationId > 0,
  })

  const importReport = useMutation({
    mutationFn: () =>
      api.researchLibrary.create({
        title,
        summary: summary === '' ? undefined : summary,
        market: importMarket,
        secid: toInternalSecid(importMarket, importSecid),
        sourceType: 'IMPORT' as ResearchSourceType,
        contentMd,
      }),
    onSuccess: (detail) => {
      toast.success(`已保存「${detail.title}」，生成版本 v1（不可变）`)
      setTitle('')
      setSummary('')
      setContentMd('')
      setImportOpen(false)
      show('reportId', detail.id)
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
      void queryClient.invalidateQueries({ queryKey: ['research-detail'] })
    },
    onError: (err) => toast.error(errorText(err, '保存失败')),
  })

  const addRevision = useMutation({
    mutationFn: () => api.researchLibrary.addRevision(selectedReportId, { contentMd: revisionMd }),
    onSuccess: (detail) => {
      toast.success(`已追加版本 v${detail.currentRevisionNo ?? '?'}，旧版本保持不变`)
      setRevisionMd('')
      setActiveRevisionNo(null)
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
      void queryClient.invalidateQueries({ queryKey: ['research-detail'] })
    },
    onError: (err) => toast.error(errorText(err, '追加版本失败')),
  })

  const removeReport = useMutation({
    mutationFn: () => api.researchLibrary.remove(selectedReportId),
    onSuccess: () => {
      toast.success('已逻辑删除该成果，历史版本仍保留在库中')
      updateParam('reportId', '')
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
    },
    onError: (err) => toast.error(errorText(err, '删除失败')),
  })

  const requestRemove = async () => {
    const ok = await confirm({
      title: '逻辑删除研报',
      description: '删除后该成果不再出现在成果库，历史版本与关联关系仍保留用于审计，且无法从页面恢复。',
      confirmText: '确认删除',
      danger: true,
    })
    if (ok) {
      removeReport.mutate()
    }
  }

  const detail = detailQuery.data
  const shownRevision =
    detail?.revisions.find((revision) => revision.revisionNo === activeRevisionNo) ??
    detail?.revisions.find((revision) => revision.revisionNo === detail.currentRevisionNo) ??
    null
  const items = listQuery.data ?? []

  return (
    <div className="space-y-6">
      <PageHeader
        title="成果库"
        subtitle="成果总览：深度研报（不可变历史版本）+ 估值分析视图（三情景 / 证据链 / 深度取证纪要）"
        meta={`共 ${items.length} 条成果`}
        actions={
          <button className="btn-primary" onClick={() => setImportOpen((value) => !value)}>
            {importOpen ? '收起导入' : '导入 / 保存成果'}
          </button>
        }
      />

      {importOpen && (
        <section className="card space-y-3">
          <h2 className="text-base font-bold text-white">手工导入 / 保存成果</h2>
          {draftSavedAt !== null && (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-brand/30 bg-brand/10 px-3 py-2 text-[11px] text-brand">
              <span>
                已恢复本次会话草稿（保存于 {formatDateTime(draftSavedAt)}），保存成功或清空后自动丢弃。
              </span>
              <button
                type="button"
                className="rounded border border-brand/40 px-2 py-0.5 text-brand hover:bg-brand/10"
                onClick={() => void clearImportDraft()}
              >
                清空草稿
              </button>
            </div>
          )}
          <div className="grid gap-3 md:grid-cols-4">
            <div className="md:col-span-2">
              <label className="label">标题</label>
              <input className="input" value={title} onChange={(event) => setTitle(event.target.value)} />
            </div>
            <div>
              <label className="label">市场</label>
              <select
                className="input"
                value={importMarket}
                onChange={(event) => setImportMarket(event.target.value as Market)}
              >
                <option value="A_SHARE">A 股</option>
                <option value="HK_STOCK">港股</option>
              </select>
            </div>
            <div>
              <label className="label">股票代码</label>
              <input className="input font-mono" value={importSecid} onChange={(event) => setImportSecid(event.target.value)} placeholder="如 601318 / 00700" />
            </div>
            <div className="md:col-span-4">
              <label className="label">摘要（可选）</label>
              <input className="input" value={summary} onChange={(event) => setSummary(event.target.value)} />
            </div>
            <div className="md:col-span-4">
              <label className="label">正文（Markdown，入库前自动安全过滤）</label>
              <textarea
                className="input h-40 font-mono text-xs"
                value={contentMd}
                onChange={(event) => setContentMd(event.target.value)}
              />
            </div>
          </div>
          <button
            className="btn-primary"
            disabled={importReport.isPending || title.trim() === '' || contentMd.trim() === ''}
            onClick={() => importReport.mutate()}
          >
            {importReport.isPending ? '保存中…' : '保存为版本 v1'}
          </button>
        </section>
      )}

      <section className="card space-y-3 p-4">
        <div className="flex flex-wrap gap-1.5">
          <button
            type="button"
            onClick={() => updateParam('sourceType', '')}
            className={`rounded-lg border px-3 py-1.5 text-xs font-medium transition ${
              sourceType === ''
                ? 'border-primary bg-selected text-fg'
                : 'border-line bg-panel text-fg-muted hover:text-fg'
            }`}
          >
            全部类型
          </button>
          {Object.entries(SOURCE_LABELS).map(([value, label]) => (
            <button
              key={value}
              type="button"
              onClick={() => updateParam('sourceType', value)}
              className={`rounded-lg border px-3 py-1.5 text-xs font-medium transition ${
                sourceType === value
                  ? 'border-ai bg-ai-bg font-semibold text-ai'
                  : 'border-line bg-panel text-fg-muted hover:text-fg'
              }`}
            >
              {label}
            </button>
          ))}
        </div>

        <div className="grid gap-3 md:grid-cols-3">
          <div>
            <label className="label">市场</label>
            <select className="input" value={market} onChange={(event) => updateParam('market', event.target.value)}>
              <option value="">全部市场</option>
              <option value="A_SHARE">A 股</option>
              <option value="HK_STOCK">港股</option>
            </select>
          </div>
          <div>
            <label className="label">股票代码</label>
            <input className="input num" value={secid} placeholder="如 601318 / 00700" onChange={(event) => updateParam('secid', event.target.value)} />
          </div>
          <div>
            <label className="label">关键词</label>
            <input className="input" value={keyword} placeholder="搜索标题或摘要…" onChange={(event) => updateParam('q', event.target.value)} />
          </div>
        </div>
      </section>

      <div className="grid gap-6 xl:grid-cols-5">
        <section className="card xl:col-span-2">
          <h2 className="mb-3 text-base font-bold text-white">成果列表</h2>
          <div className="space-y-2">
            {listQuery.isLoading && <SkeletonText lines={4} />}
            {listQuery.isError && (
              <ErrorState error={listQuery.error} compact onRetry={() => void listQuery.refetch()} title="成果列表读取失败" />
            )}
            {!listQuery.isError && items.map((item) => {
              const active =
                item.valuationId !== null
                  ? item.valuationId === selectedValuationId
                  : item.reportId !== null && item.reportId === selectedReportId
              return (
                <div
                  key={item.id}
                  role="button"
                  tabIndex={0}
                  className={`w-full cursor-pointer rounded-xl border px-3 py-2 text-left transition ${
                    active ? 'border-brand/40 bg-brand/10' : 'border-line bg-panel/50 hover:bg-white/5'
                  }`}
                  onClick={() => select(item)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' || event.key === ' ') {
                      event.preventDefault()
                      select(item)
                    }
                  }}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="truncate text-sm font-semibold text-fg">{item.title}</span>
                    <span className="pill shrink-0 border border-line bg-surface text-fg-muted">
                      {SOURCE_LABELS[item.sourceType] ?? item.sourceType}
                    </span>
                  </div>
                  <div className="mt-1 flex items-center justify-between gap-2 text-xs text-fg-muted">
                    <span className="num truncate">
                      {marketDisplay(item.market)} · {displayStockCode(item.secid)} · {formatDateTime(item.createdAt)}
                    </span>
                    <button
                      type="button"
                      className="btn-ghost min-h-[24px] shrink-0 px-2 py-0.5 text-xs"
                      title="打开公司上下文"
                      onClick={(event) => {
                        event.stopPropagation()
                        openCompany({ market: item.market, secid: item.secid, name: item.title })
                      }}
                    >
                      公司
                    </button>
                  </div>
                  {item.summary !== null && (
                    <div className="mt-1 truncate text-xs text-fg-muted">{item.summary}</div>
                  )}
                  {item.readOnly && (
                    <div className="mt-1 text-xs text-fg-muted">只读视图（估值表，不复制数据）</div>
                  )}
                </div>
              )
            })}
            {!listQuery.isLoading && !listQuery.isError && items.length === 0 && (
              <EmptyState
                title="暂无成果"
                description="AI 估值产出会自动进入成果库；也可以用右上角「导入 / 保存成果」手工入库一份研报。"
                compact
              />
            )}
          </div>
        </section>

        <section className="card xl:col-span-3 xl:sticky xl:top-20 xl:self-start xl:max-h-[calc(100vh-6rem)] xl:overflow-y-auto">
          {selectedReportId === 0 && selectedValuationId === 0 && (
            <EmptyState title="未选择成果" description="选择左侧成果查看研报正文与版本历史，或查看估值的三情景与证据链。" />
          )}

          {selectedValuationId > 0 && valuationQuery.isLoading && (
            <div className="space-y-3">
              <SkeletonText lines={3} />
              <SkeletonText lines={5} />
            </div>
          )}
          {selectedValuationId > 0 && valuationQuery.isError && (
            <ErrorState
              error={valuationQuery.error}
              title="估值成果读取失败"
              onRetry={() => void valuationQuery.refetch()}
            />
          )}
          {selectedValuationId > 0 && valuationQuery.data !== undefined && (
            <ValuationDetailPanel detail={valuationQuery.data} />
          )}

          {selectedReportId > 0 && detailQuery.isLoading && (
            <div className="space-y-3">
              <SkeletonText lines={3} />
              <SkeletonText lines={5} />
            </div>
          )}
          {selectedReportId > 0 && detailQuery.isError && (
            <ErrorState
              error={detailQuery.error}
              title="研报读取失败"
              onRetry={() => void detailQuery.refetch()}
            />
          )}
          {selectedReportId > 0 && detail !== undefined && (
            <div className="space-y-4">
              <div className="flex flex-wrap items-start justify-between gap-3">
                <div>
                  <h2 className="text-xl font-bold text-fg">{detail.title}</h2>
                  <div className="num mt-1 flex flex-wrap items-center gap-1.5 text-xs text-fg-muted">
                    <span>
                      {SOURCE_LABELS[detail.sourceType] ?? detail.sourceType} · {marketDisplay(detail.market)} · {displayStockCode(detail.secid)} ·
                      查看版本 v{(shownRevision?.revisionNo ?? detail.currentRevisionNo) ?? EMPTY} · {formatDateTime(detail.createdAt)}
                    </span>
                    {(shownRevision?.revisionNo ?? detail.currentRevisionNo) !== null &&
                      detail.currentRevisionNo !== null &&
                      (shownRevision?.revisionNo ?? detail.currentRevisionNo) !== detail.currentRevisionNo && (
                        <span className="pill bg-warning/15 text-warning">
                          历史版本（最新 v{detail.currentRevisionNo}）
                        </span>
                      )}
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    className="btn-ghost"
                    onClick={() =>
                      openCompany({ market: detail.market, secid: detail.secid, name: detail.title })
                    }
                  >
                    公司上下文
                  </button>
                  <a
                    className="btn-ghost"
                    href={api.researchLibrary.downloadUrl(detail.id)}
                    target="_blank"
                    rel="noreferrer"
                  >
                    下载 .md
                  </a>
                  <button className="btn-danger" disabled={removeReport.isPending} onClick={() => void requestRemove()}>
                    逻辑删除
                  </button>
                </div>
              </div>

              <div>
                <div className="label">版本历史（不可变）</div>
                <div className="flex flex-wrap gap-2">
                  {detail.revisions.map((revision) => (
                    <button
                      key={revision.id}
                      className={`rounded-lg border px-2.5 py-1 text-xs transition ${
                        (shownRevision?.revisionNo ?? detail.currentRevisionNo) === revision.revisionNo
                          ? 'border-brand/50 bg-brand/15 text-white'
                          : 'border-line text-slate-400 hover:text-white'
                      }`}
                      onClick={() => setActiveRevisionNo(revision.revisionNo)}
                    >
                      v{revision.revisionNo} · {revision.contentHash.slice(0, 8)}
                    </button>
                  ))}
                </div>
              </div>

              <AgentTracePanel traceJson={detail.agentTraceJson} />

              <ReportReadingView
                markdown={shownRevision?.contentMd ?? detail.contentMd}
                citationsJson={detail.citationsJson}
              />

              <details className="rounded-xl border border-line bg-ink/40 p-3">
                <summary className="cursor-pointer text-xs text-slate-400">查看原始 Markdown</summary>
                <pre className="mt-2 max-h-80 overflow-auto whitespace-pre-wrap font-mono text-xs text-slate-300">
                  {shownRevision?.contentMd ?? detail.contentMd}
                </pre>
              </details>

              <div className="space-y-2">
                <div className="label">追加新版本（不会覆盖旧版本）</div>
                <textarea
                  className="input h-28 font-mono text-xs"
                  value={revisionMd}
                  onChange={(event) => setRevisionMd(event.target.value)}
                  placeholder="# 新版本正文"
                />
                <button
                  className="btn-primary"
                  disabled={addRevision.isPending || revisionMd.trim() === ''}
                  onClick={() => addRevision.mutate()}
                >
                  {addRevision.isPending ? '追加中…' : '追加版本'}
                </button>
              </div>
            </div>
          )}
        </section>
      </div>
    </div>
  )
}
