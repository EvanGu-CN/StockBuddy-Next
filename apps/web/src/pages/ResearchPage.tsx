import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type { Batch, RagHit, RagRetrieval } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import ErrorState from '../components/ErrorState'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import StatusPill from '../components/StatusPill'
import { useToast } from '../components/Toast'
import AgentTracePanel from '../components/research/AgentTracePanel'
import DiscoveryPanel from '../components/research/DiscoveryPanel'
import RagIngestCard from '../components/research/RagIngestCard'
import ReportReadingView from '../components/research/ReportReadingView'
import ResearchSubjectBar from '../components/research/ResearchSubjectBar'
import WatchlistNewsPanel from '../components/research/WatchlistNewsPanel'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime } from '../lib/format'
import { displayStockCode } from '../lib/stockCode'
import { FRESHNESS_CLASS, FRESHNESS_LABEL, rerankReasonsText } from '../lib/rag'
import { evidenceSourceLabel, formatPageSection } from '../lib/evidenceLabels'
import {
  currencyOfMarket,
  displayCodeFromSecid,
  marketLabel,
  subjectKey,
  type ResearchSubject,
} from '../lib/ragIngest'

const DEFAULT_SUBJECT: ResearchSubject = {
  market: 'A_SHARE',
  secid: '1.600519',
  stockName: '贵州茅台',
  currency: 'CNY',
}

const QUICK_SEARCH_QUERIES = ['营业收入与毛利率', '分红与资本开支', '核心风险提示'] as const

export default function ResearchPage() {
  const queryClient = useQueryClient()
  const confirm = useConfirm()
  const toast = useToast()
  const defaultAiSource = useDefaultAiSource()
  const userPickedSubjectRef = useRef(false)

  const [subject, setSubject] = useState<ResearchSubject>(DEFAULT_SUBJECT)
  const [query, setQuery] = useState('营业收入与毛利率')
  const [hits, setHits] = useState<RagHit[]>([])
  const [retrieval, setRetrieval] = useState<RagRetrieval | null>(null)
  const [activeHit, setActiveHit] = useState<RagHit | null>(null)

  const [methodType, setMethodType] = useState<
    'COMPANY_DEEP' | 'TEAM_FOUR_VIEW' | 'TEAM_MULTI_AGENT' | 'ASK_DYP'
  >('TEAM_MULTI_AGENT')
  const [searchParams, setSearchParams] = useSearchParams()
  const urlTab = searchParams.get('tab')
  const [tab, setTabState] = useState<'research' | 'discovery' | 'news' | 'rag'>(() =>
    urlTab === 'discovery' || urlTab === 'news' || urlTab === 'rag' ? urlTab : 'research',
  )
  useEffect(() => {
    if (urlTab === 'discovery' || urlTab === 'news' || urlTab === 'rag' || urlTab === 'research') {
      setTabState(urlTab)
    }
  }, [urlTab])
  const setTab = (next: 'research' | 'discovery' | 'news' | 'rag') => {
    setTabState(next)
    const params = new URLSearchParams(searchParams)
    if (next === 'research') {
      params.delete('tab')
    } else {
      params.set('tab', next)
    }
    setSearchParams(params, { replace: true })
  }
  const [question, setQuestion] = useState('段永平会如何看待这家公司的护城河？')
  const [openRunId, setOpenRunId] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const limitsQuery = useQuery({
    queryKey: ['system-limits'],
    queryFn: api.system.limits,
    staleTime: 5 * 60_000,
    retry: false,
  })
  const researchUnitPoints = limitsQuery.data?.researchUnitPoints ?? null

  const watchlistQuery = useQuery({
    queryKey: ['stocks', 'rag-picker'],
    queryFn: () => api.stocks.list(),
    staleTime: 60_000,
  })
  const documentsQuery = useQuery({ queryKey: ['rag-documents'], queryFn: api.rag.list })
  const runsQuery = useQuery({
    queryKey: ['research-runs'],
    queryFn: api.research.list,
    refetchInterval: (query) => {
      const items = query.state.data ?? []
      return items.some((r) => ['QUEUED', 'PENDING', 'DISPATCHED', 'RUNNING', 'CANCELLING'].includes(r.status))
        ? 3000
        : false
    },
  })

  const hadActiveRunRef = useRef(false)
  useEffect(() => {
    const items = runsQuery.data ?? []
    const hasActive = items.some((r) =>
      ['QUEUED', 'PENDING', 'DISPATCHED', 'RUNNING', 'CANCELLING'].includes(r.status),
    )
    if (hadActiveRunRef.current && !hasActive) {
      void queryClient.invalidateQueries({ queryKey: ['research-run'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
    }
    hadActiveRunRef.current = hasActive
  }, [queryClient, runsQuery.data])

  const watchlist = watchlistQuery.data ?? []
  const documents = documentsQuery.data ?? []

  // 自选加载后若用户尚未手动选择标的，默认锁定自选首只，避免固定写死演示标的
  useEffect(() => {
    if (userPickedSubjectRef.current || watchlist.length === 0) {
      return
    }
    const first = watchlist[0]
    setSubject({
      market: first.market,
      secid: first.secid,
      stockName: first.name,
      currency: first.currency || currencyOfMarket(first.market),
    })
  }, [watchlist])

  const docCountByKey = useMemo(() => {
    const counts = new Map<string, number>()
    for (const doc of documents) {
      const key = subjectKey(doc.market, doc.secid)
      counts.set(key, (counts.get(key) ?? 0) + 1)
    }
    return counts
  }, [documents])

  const knownSubjects = useMemo<ResearchSubject[]>(() => {
    const byKey = new Map<string, ResearchSubject>()
    for (const stock of watchlist) {
      const key = subjectKey(stock.market, stock.secid)
      byKey.set(key, {
        market: stock.market,
        secid: stock.secid,
        stockName: stock.name,
        currency: stock.currency || currencyOfMarket(stock.market),
      })
    }
    for (const doc of documents) {
      const key = subjectKey(doc.market, doc.secid)
      if (!byKey.has(key)) {
        byKey.set(key, {
          market: doc.market,
          secid: doc.secid,
          stockName: doc.stockName,
          currency: currencyOfMarket(doc.market),
        })
      }
    }
    return Array.from(byKey.values())
  }, [watchlist, documents])

  const activeSubjectKey = subjectKey(subject.market, subject.secid)
  const currentSubjectDocCount = docCountByKey.get(activeSubjectKey) ?? 0

  function selectSubject(next: ResearchSubject) {
    userPickedSubjectRef.current = true
    setSubject(next)
    setHits([])
    setRetrieval(null)
    setError(null)
  }

  const runDetailQuery = useQuery({
    queryKey: ['research-run', openRunId],
    queryFn: () => api.research.detail(openRunId!),
    enabled: openRunId !== null,
    staleTime: 0,
    refetchOnMount: 'always',
    refetchInterval: (queryState) => {
      const data = queryState.state.data as { batch: Batch } | undefined
      if (data === undefined) {
        return 2500
      }
      return ['DONE', 'CANCELLED', 'ERROR'].includes(data.batch.status) ? false : 2500
    },
  })

  const notifiedTerminalRunRef = useRef<string | null>(null)
  useEffect(() => {
    const detail = runDetailQuery.data
    if (!detail) {
      return
    }
    const isTerminal = ['DONE', 'CANCELLED', 'ERROR'].includes(detail.batch.status)
    if (isTerminal && notifiedTerminalRunRef.current !== detail.batch.batchId) {
      notifiedTerminalRunRef.current = detail.batch.batchId
      void queryClient.invalidateQueries({ queryKey: ['research-runs'] })
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
      void queryClient.invalidateQueries({ queryKey: ['tasks'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
    }
  }, [queryClient, runDetailQuery.data])

  const [nowMs, setNowMs] = useState(() => Date.now())
  const openBatch = runDetailQuery.data?.batch
  const openBatchRunning =
    openRunId !== null &&
    openBatch !== undefined &&
    !['DONE', 'CANCELLED', 'ERROR'].includes(openBatch.status)
  useEffect(() => {
    if (!openBatchRunning) {
      return
    }
    setNowMs(Date.now())
    const timer = window.setInterval(() => setNowMs(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [openBatchRunning, openRunId])

  const openBatchElapsedSec = useMemo(() => {
    if (!openBatch?.createdAt) {
      return null
    }
    const raw = openBatch.createdAt.includes('T')
      ? openBatch.createdAt
      : openBatch.createdAt.replace(' ', 'T')
    const createdMs = Date.parse(raw)
    if (Number.isNaN(createdMs)) {
      return null
    }
    return Math.max(0, Math.floor((nowMs - createdMs) / 1000))
  }, [nowMs, openBatch?.createdAt])

  const searchMutation = useMutation({
    mutationFn: ({ target, keyword }: { target: ResearchSubject; keyword: string }) =>
      api.rag.search(keyword.trim(), target.market, target.secid, 8),
    onSuccess: (result) => {
      setHits(result.items)
      setRetrieval(result.retrieval)
      setError(null)
    },
    onError: (err) => setError(errorText(err, '检索失败')),
  })

  function triggerSearch(target: ResearchSubject = subject, keyword: string = query) {
    const trimmed = keyword.trim()
    if (trimmed === '') {
      setError('请输入检索关键词')
      return
    }
    searchMutation.mutate({ target, keyword: trimmed })
  }

  const runMutation = useMutation({
    mutationFn: () =>
      api.research.create({
        methodType,
        market: subject.market,
        secid: subject.secid,
        stockName: subject.stockName,
        question: methodType === 'ASK_DYP' ? question : undefined,
        aiSource: defaultAiSource,
      }),
    onSuccess: (batch) => {
      setOpenRunId(batch.batchId)
      void queryClient.invalidateQueries({ queryKey: ['research-runs'] })
      setError(null)
    },
    onError: (err) => setError(errorText(err, '发起研究失败')),
  })

  const cancelMutation = useMutation({
    mutationFn: (batchId: string) => api.research.cancel(batchId),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: ['research-runs'] })
      void queryClient.invalidateQueries({ queryKey: ['research-run', openRunId] })
    },
  })

  return (
    <div className="min-w-0 space-y-5 overflow-x-hidden">
      <PageHeader
        title="深度研报与投研中心"
        subtitle="多角色协同取证、主题机会发现、自选公告动态与金融资料库分栏管理，每条核心论据附带来源引用。"
      />

      <nav className="flex gap-6 overflow-x-auto border-b border-line whitespace-nowrap" role="tablist" aria-label="研究栏目">
        {[
          { key: 'research' as const, label: '发起研报' },
          { key: 'discovery' as const, label: '发现机会' },
          { key: 'news' as const, label: '自选动态' },
          { key: 'rag' as const, label: '资料库与证据检索' },
        ].map((entry) => {
          const active = tab === entry.key
          return (
            <button
              key={entry.key}
              type="button"
              role="tab"
              aria-selected={active}
              onClick={() => setTab(entry.key)}
              className={`border-b-2 px-0.5 py-2.5 text-sm transition ${
                active
                  ? 'border-fg font-semibold text-fg'
                  : 'border-transparent font-medium text-fg-muted hover:text-fg'
              }`}
            >
              {entry.label}
            </button>
          )
        })}
      </nav>

      {error !== null && (
        <div className="rounded-xl border border-danger/30 bg-danger/10 px-4 py-2 text-sm text-danger">{error}</div>
      )}

      {tab === 'discovery' && <DiscoveryPanel />}
      {tab === 'news' && <WatchlistNewsPanel />}

      {tab === 'rag' && (
        <div className="space-y-6">
          <ResearchSubjectBar
            subject={subject}
            onSelectSubject={selectSubject}
            watchlist={watchlist}
            watchlistLoading={watchlistQuery.isPending}
            docCountByKey={docCountByKey}
          />

          <div className="grid gap-6 xl:grid-cols-2 items-start">
            <RagIngestCard
              subject={subject}
              onSelectSubject={selectSubject}
              knownSubjects={knownSubjects}
              documents={documents}
              documentsError={documentsQuery.isError ? documentsQuery.error : null}
              onRetryDocuments={() => void documentsQuery.refetch()}
              onUploaded={(doc, wasDedup) => {
                toast.success(
                  wasDedup
                    ? `秒传复用已有索引：${doc.title}`
                    : `入库完成：${doc.stockName} · ${doc.title}`,
                )
              }}
              onQuickSearchStock={(target) => {
                selectSubject(target)
                triggerSearch(target, query)
              }}
            />

            <section className="card space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <h2 className="text-base font-bold text-white">混合检索</h2>
                <span className="text-xs text-slate-400">Qdrant + BM25 + 重排</span>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-line/80 bg-ink/40 px-3 py-2 text-xs">
                <span className="text-slate-300">
                  检索范围：
                  <strong className="text-white">
                    {subject.stockName} · {marketLabel(subject.market)}{' '}
                    {displayCodeFromSecid(subject.secid)}
                  </strong>
                </span>
                <span className="num text-slate-400">已入库 {currentSubjectDocCount} 份</span>
              </div>

              <div className="flex gap-2">
                <input
                  className="input"
                  value={query}
                  placeholder="输入指标、业务或风险关键词…"
                  onChange={(event) => setQuery(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter') {
                      triggerSearch()
                    }
                  }}
                />
                <button
                  type="button"
                  className="btn-primary shrink-0"
                  disabled={searchMutation.isPending || query.trim() === ''}
                  onClick={() => triggerSearch()}
                >
                  {searchMutation.isPending ? '检索中…' : '检索'}
                </button>
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                <span className="text-xs text-slate-500">常用检索：</span>
                {QUICK_SEARCH_QUERIES.map((keyword) => (
                  <button
                    key={keyword}
                    type="button"
                    onClick={() => {
                      setQuery(keyword)
                      triggerSearch(subject, keyword)
                    }}
                    className="rounded-full border border-line bg-ink/50 px-2.5 py-0.5 text-xs text-slate-300 hover:border-brand/50 hover:text-white transition"
                  >
                    {keyword}
                  </button>
                ))}
              </div>

              {retrieval !== null && (retrieval.channels.reranked ?? 0) > 0 && (
                <div className="rounded-xl border border-line/60 bg-ink/30 px-3 py-2 text-[10px] text-slate-400">
                  <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                    <span className="text-slate-500">召回 → 融合 → 重排</span>
                    <span>向量 {retrieval.channels.dense ?? 0}</span>
                    <span>BM25 {retrieval.channels.sparse ?? 0}</span>
                    <span>融合池 {retrieval.channels.fused ?? 0}</span>
                    <span className="text-brand">重排 {retrieval.channels.reranked ?? 0}</span>
                    {retrieval.topRerankScore !== null && (
                      <span>最高分 {retrieval.topRerankScore.toFixed(2)}</span>
                    )}
                    {retrieval.avgRerankScore !== null && (
                      <span>均值 {retrieval.avgRerankScore.toFixed(2)}</span>
                    )}
                  </div>
                  <div className="mt-1 flex flex-wrap items-center gap-1.5">
                    <span className="text-slate-500">时效性</span>
                    {(['FRESH', 'RECENT', 'STALE', 'UNKNOWN'] as const).map((state) => (
                      <span key={state} className={`pill ${FRESHNESS_CLASS[state]}`}>
                        {FRESHNESS_LABEL[state]} {retrieval.freshness[state] ?? 0}
                      </span>
                    ))}
                  </div>
                  {retrieval.conflicts.length > 0 && (
                    <div className="mt-1 space-y-0.5 text-amber-300">
                      {retrieval.conflicts.map((conflict) => (
                        <div key={conflict.metric ?? 'unknown'}>
                          冲突 · {conflict.metric ?? '未知指标'}：
                          {conflict.values
                            .map((value) => `${value.value ?? EMPTY}@${value.asOf ?? '未标注'}`)
                            .join(' / ')}
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              )}

              <div className="space-y-2">
                {hits.map((hit) => {
                  const docTitle = hit.documentTitle || hit.fileName || evidenceSourceLabel(hit.sourceType)
                  const pageLabel = formatPageSection(hit.pageNo, hit.sectionPath)
                  return (
                    <button
                      key={hit.chunkUid}
                      type="button"
                      className="w-full rounded-xl border border-line bg-ink/40 px-3 py-2 text-left transition hover:border-brand/40"
                      onClick={() => setActiveHit(hit)}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="truncate text-xs font-medium text-fg">{docTitle}</span>
                        <span className="shrink-0 text-[11px] text-slate-500">
                          {pageLabel}{hit.isTable ? ' · 表格' : ''}
                        </span>
                      </div>
                      <div className="mt-1 line-clamp-2 text-xs text-slate-300">{hit.content}</div>
                      <div className="mt-1 flex flex-wrap items-center gap-1.5 text-[10px] text-slate-500">
                        <span className={`pill ${FRESHNESS_CLASS[hit.freshness]}`}>
                          {FRESHNESS_LABEL[hit.freshness]}
                        </span>
                        {hit.sourceType !== null && (
                          <span className="pill bg-slate-500/15 text-slate-300">{evidenceSourceLabel(hit.sourceType)}</span>
                        )}
                        {hit.asOf !== null && <span>{hit.asOf}</span>}
                        {hit.conflictMetrics.length > 0 && (
                          <span className="pill bg-amber-500/15 text-amber-300">
                            冲突 {hit.conflictMetrics.join(' / ')}
                          </span>
                        )}
                      </div>
                    </button>
                  )
                })}
                {hits.length === 0 && (
                  <div className="rounded-xl border border-dashed border-line bg-ink/30 px-3 py-8 text-center text-xs text-slate-500">
                    {currentSubjectDocCount === 0
                      ? `当前标的「${subject.stockName}」尚无已入库资料，请先在左侧拖入公告 PDF。`
                      : '输入关键词检索证据块'}
                  </div>
                )}
              </div>
            </section>
          </div>

          <Modal
            open={activeHit !== null}
            title={activeHit ? (activeHit.documentTitle || activeHit.fileName || evidenceSourceLabel(activeHit.sourceType)) : '证据详情'}
            onClose={() => setActiveHit(null)}
          >
            <div className="space-y-3 text-sm text-fg">
              <div className="flex flex-wrap gap-2 text-xs text-fg-muted">
                <span>{formatPageSection(activeHit?.pageNo, activeHit?.sectionPath)}</span>
                {activeHit?.isTable ? <span className="text-ai">表格内容</span> : null}
                {activeHit?.asOf ? <span>报告期 {activeHit.asOf}</span> : null}
              </div>
              {activeHit !== null && (
                <div className="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
                  <span className={`pill ${FRESHNESS_CLASS[activeHit.freshness]}`}>
                    {FRESHNESS_LABEL[activeHit.freshness]}
                  </span>
                  {activeHit.sourceType !== null && (
                    <span className="pill bg-surface text-fg">{evidenceSourceLabel(activeHit.sourceType)}</span>
                  )}
                  {activeHit.conflictMetrics.length > 0 && (
                    <span className="text-warning">跨报告期冲突：{activeHit.conflictMetrics.join(' / ')}</span>
                  )}
                </div>
              )}
              <pre className="whitespace-pre-wrap rounded-xl border border-line bg-surface p-3 font-mono text-xs text-fg">
                {activeHit?.content}
              </pre>
              {activeHit !== null && (
                <details className="text-xs text-fg-muted">
                  <summary className="cursor-pointer select-none hover:text-fg">技术详情</summary>
                  <div className="mt-1.5 space-y-1 rounded-lg bg-surface p-2.5 font-mono text-[11px]">
                    <div className="break-all">编号：{activeHit.chunkUid}</div>
                    <div>融合分：{activeHit.score === null ? EMPTY : activeHit.score.toFixed(2)}</div>
                    <div>相关性分：{activeHit.rerankScore === null ? EMPTY : activeHit.rerankScore.toFixed(2)}</div>
                    <div>排序依据：{rerankReasonsText(activeHit.rerankReasons)}</div>
                  </div>
                </details>
              )}
            </div>
          </Modal>
        </div>
      )}

      {tab === 'research' && (
        <div className="space-y-6">
          <ResearchSubjectBar
            subject={subject}
            onSelectSubject={selectSubject}
            watchlist={watchlist}
            watchlistLoading={watchlistQuery.isPending}
            docCountByKey={docCountByKey}
          />

          <section className="card space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div>
                <h2 className="text-base font-bold text-fg">选择研报协作模式</h2>
                <p className="mt-0.5 text-xs text-fg-muted">
                  当前研究标的：<strong className="text-fg">{subject.stockName}</strong>（
                  {marketLabel(subject.market)} {displayCodeFromSecid(subject.secid)} · 已入库{' '}
                  <strong className="num text-fg">{currentSubjectDocCount}</strong> 份资料库文档）
                </p>
              </div>
              <button
                type="button"
                onClick={() => setTab('rag')}
                className="btn-ghost min-h-[30px] px-3 py-1 text-xs"
              >
                去资料库补充 / 检索 PDF →
              </button>
            </div>

            <div className="grid gap-3 md:grid-cols-2 xl:grid-cols-4">
              {([
                {
                  id: 'TEAM_MULTI_AGENT' as const,
                  name: '3+1 多角色协作团队',
                  badge: '推荐 · 并行仲裁',
                  desc: '财务、风险、估值 3 位独立分析师并行取证，仲裁角色校验引用一致后出稿。',
                },
                {
                  id: 'COMPANY_DEEP' as const,
                  name: '单篇深度研报',
                  badge: '标准结构',
                  desc: '按「观察 → 指标 → 趋势 → 来源」生成结构化公司深度报告。',
                },
                {
                  id: 'TEAM_FOUR_VIEW' as const,
                  name: '四视角团队分析',
                  badge: '多角度对照',
                  desc: '多头、空头、护城河与财务四视角同时拆解关键分歧。',
                },
                {
                  id: 'ASK_DYP' as const,
                  name: '投研专题问答',
                  badge: '单轮专题',
                  desc: '针对指定问题形成专题研判；如需连续对话可直接使用「问段永平」。',
                },
              ]).map((mode) => {
                const active = methodType === mode.id
                return (
                  <button
                    key={mode.id}
                    type="button"
                    onClick={() => setMethodType(mode.id)}
                    className={`rounded-xl border p-3.5 text-left transition ${
                      active
                        ? 'border-ai bg-ai-bg'
                        : 'border-line bg-surface hover:border-ai/40'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-sm font-bold text-fg">{mode.name}</span>
                      <span className="rounded bg-panel px-1.5 py-0.5 text-xs font-medium text-ai">
                        {mode.badge}
                      </span>
                    </div>
                    <p className="mt-1.5 text-xs leading-relaxed text-fg-muted">{mode.desc}</p>
                  </button>
                )
              })}
            </div>

            {methodType === 'ASK_DYP' && (
              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-xs">
                  <label className="font-medium text-fg-muted">研究专题问题</label>
                  <Link to="/research/ask" className="text-ai hover:underline">
                    改用「问段永平」连续流式对话 →
                  </Link>
                </div>
                <input
                  className="input"
                  value={question}
                  onChange={(event) => setQuestion(event.target.value)}
                  placeholder="输入希望深入解答的投研问题"
                />
              </div>
            )}

            <div className="flex flex-wrap items-center justify-between gap-3 border-t border-line pt-3">
              <span className="text-xs text-fg-muted">
                报告自动按不可变版本归档至「成果库」；失败时积分自动幂等退回。
              </span>
              <button
                type="button"
                className="btn-primary"
                disabled={runMutation.isPending}
                onClick={() => runMutation.mutate()}
              >
                {runMutation.isPending
                  ? '发起中…'
                  : defaultAiSource === 'BYOK'
                    ? '开始生成（自有模型免扣费）'
                    : researchUnitPoints !== null
                      ? `开始生成（消耗 ${researchUnitPoints} 积分）`
                      : '开始生成研报'}
              </button>
            </div>
          </section>

          <section className="card space-y-3">
            <div className="flex items-center justify-between">
              <h2 className="text-base font-bold text-fg">近期研究任务与协作轨迹</h2>
              <span className="text-xs text-fg-muted">点击「查看」可展开多角色协作取证轨迹</span>
            </div>

            <div className="space-y-2">
              {runsQuery.isError && (
                <ErrorState
                  error={runsQuery.error}
                  title="研究批次读取失败"
                  onRetry={() => void runsQuery.refetch()}
                  compact
                />
              )}
              {(runsQuery.data ?? []).map((run) => (
                <div
                  key={run.batchId}
                  className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-line bg-surface px-3.5 py-2.5"
                >
                  <div>
                    <div className="text-sm font-semibold text-fg">
                      {run.items[0]?.stockName ?? '研究批次'} · <span className="num text-xs text-fg-muted">{run.batchId.slice(0, 8)}</span>
                    </div>
                    <div className="num text-xs text-fg-muted">
                      {formatDateTime(run.createdAt)} · 扣费 {run.pointsCharged} 积分
                    </div>
                  </div>
                  <div className="flex items-center gap-2">
                    <StatusPill status={run.status} />
                    <button
                      type="button"
                      className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs"
                      onClick={() => setOpenRunId(run.batchId)}
                    >
                      查看报告与轨迹
                    </button>
                    {!['DONE', 'CANCELLED', 'ERROR'].includes(run.status) && (
                      <button
                        type="button"
                        className="btn-danger min-h-[30px] px-2.5 py-1 text-xs"
                        onClick={async () => {
                          const ok = await confirm({
                            title: '取消当前研究批次？',
                            description: '系统将停止后续执行并按幂等流水退回预扣积分。',
                            confirmText: '确认取消',
                            danger: true,
                          })
                          if (ok) {
                            cancelMutation.mutate(run.batchId)
                          }
                        }}
                      >
                        取消
                      </button>
                    )}
                  </div>
                </div>
              ))}
              {(runsQuery.data ?? []).length === 0 && !runsQuery.isError && (
                <div className="py-6 text-center text-xs text-fg-muted">暂无研究批次</div>
              )}
            </div>
          </section>

          <Modal
            open={openRunId !== null}
            title="投研报告与多 Agent 证据溯源"
            width="max-w-4xl"
            onClose={() => setOpenRunId(null)}
          >
            {runDetailQuery.isError && (
              <ErrorState
                error={runDetailQuery.error}
                title="研究详情读取失败"
                onRetry={() => void runDetailQuery.refetch()}
              />
            )}
            {!runDetailQuery.isError && runDetailQuery.data === undefined && (
              <div className="py-8 text-center text-xs text-fg-muted">加载中…</div>
            )}
            {runDetailQuery.data !== undefined && (() => {
              const detail = runDetailQuery.data
              const firstItem = detail.batch.items[0]
              const batchStatus = detail.batch.status
              const isCancelling = batchStatus === 'CANCELLING'
              const isFailed = batchStatus === 'ERROR' || firstItem?.status === 'FAILED'
              const isCancelled = batchStatus === 'CANCELLED'
              const isRunning = !isFailed && !isCancelled && !['DONE'].includes(batchStatus)
              return (
                <div className="space-y-4">
                  <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
                    <div className="flex flex-wrap items-center gap-3">
                      <StatusPill status={batchStatus} />
                      {firstItem?.stockName && (
                        <span className="font-medium text-fg">{firstItem.stockName}</span>
                      )}
                      <span className="num">
                        扣费 {detail.batch.pointsCharged} 积分
                        {detail.batch.aiSource === 'BYOK' ? '（自有模型免扣费）' : ''}
                      </span>
                      <span className="num">报告 {detail.reports.length} 份</span>
                    </div>
                    <button
                      type="button"
                      className="btn-ghost min-h-[28px] px-2.5 py-1 text-xs"
                      disabled={runDetailQuery.isFetching}
                      onClick={() => void runDetailQuery.refetch()}
                    >
                      {runDetailQuery.isFetching ? '刷新中…' : '刷新'}
                    </button>
                  </div>
                  {detail.reports.map((report) => (
                    <div key={report.id} className="rounded-xl border border-line bg-surface p-4">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-2 text-sm font-semibold text-fg">
                          <span>
                            {report.market === 'A_SHARE' ? 'A股' : '港股'} {displayStockCode(report.secid)}
                          </span>
                          <Link
                            to={`/research/library?reportId=${report.id}`}
                            className="text-xs font-medium text-ai hover:underline"
                          >
                            在成果库全屏阅读 →
                          </Link>
                        </div>
                        <div className="num flex gap-3 text-xs text-fg-muted">
                          <span>工具步数 {report.toolStepsUsed}</span>
                          <span>引用覆盖 {report.groundingScore ?? 0}%</span>
                          <span className={report.numericMismatch > 0 ? 'text-warning' : ''}>
                            数值偏差 {report.numericMismatch}
                          </span>
                        </div>
                      </div>
                      {report.questionText !== null && (
                        <div className="mt-1 text-xs text-fg-muted">问题：{report.questionText}</div>
                      )}
                      <AgentTracePanel traceJson={report.agentTraceJson} />
                      <div className="mt-3">
                        {report.reportMarkdown && report.reportMarkdown.trim() !== '' ? (
                          <ReportReadingView
                            markdown={report.reportMarkdown}
                            citationsJson={report.citationsJson}
                          />
                        ) : (
                          <div
                            className="max-w-none space-y-2 text-sm leading-relaxed text-fg"
                            dangerouslySetInnerHTML={{ __html: report.sanitizedHtml }}
                          />
                        )}
                      </div>
                    </div>
                  ))}
                  {detail.reports.length === 0 && isRunning && (
                    <div className="rounded-xl border border-ai-border bg-ai-bg/50 px-5 py-8 text-center">
                      <div className="mx-auto mb-3 h-6 w-6 animate-spin rounded-full border-2 border-ai border-t-transparent" />
                      <div className="text-sm font-semibold text-fg">
                        {isCancelling ? '正在取消研究任务…' : '多 Agent 深度投研生成中…'}
                      </div>
                      {openBatchElapsedSec !== null && (
                        <div className="num mt-1 text-xs font-medium text-ai">
                          已运行 {openBatchElapsedSec} 秒
                        </div>
                      )}
                      <p className="mx-auto mt-2 max-w-lg text-xs leading-relaxed text-fg-muted">
                        {firstItem?.status === 'PENDING'
                          ? '任务已提交，正在等待队列派发…'
                          : '3 个专业 Worker 正在并行取证，完成后由仲裁主笔合成深度长报告（通常需要 45~90 秒）。每 2.5 秒自动刷新，完成后将直接展示；你也可以先关闭弹窗，稍后在「成果库」查看。'}
                      </p>
                    </div>
                  )}
                  {detail.reports.length === 0 && isFailed && (
                    <div className="rounded-xl border border-danger/30 bg-danger/10 px-5 py-6 text-center">
                      <div className="text-sm font-semibold text-danger">研究任务执行失败</div>
                      {(firstItem?.errorCode || firstItem?.errorMessage) && (
                        <p className="mt-2 text-xs text-fg">
                          {firstItem.errorCode ? `[${firstItem.errorCode}] ` : ''}
                          {firstItem.errorMessage || '未能生成有效报告'}
                        </p>
                      )}
                      <p className="mt-2 text-xs text-fg-muted">
                        {detail.batch.pointsCharged > 0
                          ? '预扣积分将按幂等流水自动退回，可点击右上角「刷新」或前往任务中心核对。'
                          : '本次为自有模型调用（免扣费），请检查模型配置或稍后重试。'}
                      </p>
                    </div>
                  )}
                  {detail.reports.length === 0 && isCancelled && (
                    <div className="rounded-xl border border-line bg-surface px-5 py-6 text-center text-xs text-fg-muted">
                      该研究批次已取消，未生成研报。
                    </div>
                  )}
                  {detail.reports.length === 0 && !isRunning && !isFailed && !isCancelled && (
                    <div className="rounded-xl border border-line bg-surface px-5 py-6 text-center text-xs text-fg-muted">
                      当前批次暂无已归档研报，可点击右上角「刷新」重试。
                    </div>
                  )}
                </div>
              )
            })()}
          </Modal>
        </div>
      )}
    </div>
  )
}
