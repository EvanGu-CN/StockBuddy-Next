import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api, streamAsk } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type { AskCitation, AskErrorPayload, MessageView } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import ErrorState from '../components/ErrorState'
import FeedbackBar from '../components/FeedbackBar'
import MarkdownView, { type CitationMetaHint } from '../components/MarkdownView'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { errorText } from '../lib/errors'
import { formatCitationDisplayTitle, formatEvidenceSnippet } from '../lib/evidenceLabels'
import { displayStockCode } from '../lib/stockCode'

const BOUND_STARTER_QUESTIONS = [
  '这家公司的护城河未来 5 年会变宽还是变窄？',
  '当前估值与分红回购政策是否具备足够的安全边际？',
  '这家公司最大的长期风险和核心跟踪指标是什么？',
] as const

const FREE_STARTER_QUESTIONS = [
  '高股息策略在利率下行周期最大的价值陷阱是什么？',
  '如何区分一家公司是“短期需求波动”还是“商业模式被颠覆”？',
  '面对重仓股大幅回撤时，价值投资者应该核对哪些基本面问题？',
] as const

function normalizeCitations(json: string | null | undefined): AskCitation[] {
  if (json === null || json === undefined || json.trim() === '') {
    return []
  }
  try {
    const parsed = JSON.parse(json) as unknown
    const list = Array.isArray(parsed)
      ? parsed
      : typeof parsed === 'object' && parsed !== null && Array.isArray((parsed as { items?: unknown }).items)
        ? (parsed as { items: unknown[] }).items
        : []
    return list
      .filter((entry): entry is Record<string, unknown> => typeof entry === 'object' && entry !== null)
      .map((entry) => ({
        chunkUid:
          entry.chunkUid != null
            ? String(entry.chunkUid)
            : entry.chunk_uid != null
              ? String(entry.chunk_uid)
              : null,
        title: entry.title != null ? String(entry.title) : null,
        sourceUrl:
          entry.sourceUrl != null
            ? String(entry.sourceUrl)
            : entry.source_url != null
              ? String(entry.source_url)
              : entry.url != null
                ? String(entry.url)
                : null,
        score: typeof entry.score === 'number' ? entry.score : null,
        snippet:
          entry.snippet != null
            ? String(entry.snippet)
            : entry.note != null
              ? String(entry.note)
              : null,
      }))
  } catch {
    return []
  }
}

function formatAskError(payload: AskErrorPayload): string {
  switch (payload.code) {
    case 'PRICE_TIER_BLOCKED':
      return payload.refunded
        ? '本轮回复因涉及具体价格建议表述未保存，已自动退回 1 积分。'
        : '本轮回复因涉及具体价格建议表述未保存。'
    case 'LLM_UNAVAILABLE':
      return '当前未配置可用的推理模型，请先前往「账号与设置」检查模型配置。'
    case 'EMPTY_ANSWER':
      return payload.refunded
        ? '模型未返回有效内容，已自动退回本轮积分，请重试。'
        : '模型未返回有效内容，请重试。'
    case 'QUESTION_EMPTY':
      return '请输入提问内容。'
    default: {
      const cleaned = (payload.message ?? '').replace(/^[A-Z0-9_]+\s*[:：]\s*/, '').trim()
      const base = cleaned || '本轮回答未能完成，请稍后重试。'
      return payload.refunded ? `${base}（已自动退回本轮积分）` : base
    }
  }
}

export default function AskDypPage() {
  const queryClient = useQueryClient()
  const confirm = useConfirm()
  const toast = useToast()
  const [searchParams, setSearchParams] = useSearchParams()
  const conversationId = Number(searchParams.get('conversationId') ?? '0')
  const paramStockId = Number(searchParams.get('stockId') ?? '0')
  const paramMarket = searchParams.get('market') ?? ''
  const paramSecid = searchParams.get('secid') ?? ''
  const paramValuationId = searchParams.get('valuationId') ?? ''
  const paramReportId = searchParams.get('reportId') ?? ''
  const defaultAiSource = useDefaultAiSource()

  const [question, setQuestion] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [draft, setDraft] = useState('')
  const [pendingQuestion, setPendingQuestion] = useState<string | null>(null)
  const [liveCitations, setLiveCitations] = useState<AskCitation[]>([])
  const [activeCitation, setActiveCitation] = useState<AskCitation | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [bindStockId, setBindStockId] = useState<number>(0)
  const abortRef = useRef<AbortController | null>(null)
  const messagesRef = useRef<HTMLDivElement | null>(null)
  const bottomRef = useRef<HTMLDivElement | null>(null)

  const conversationsQuery = useQuery({ queryKey: ['ask-conversations'], queryFn: api.ask.list })
  const limitsQuery = useQuery({ queryKey: ['system-limits'], queryFn: api.system.limits, staleTime: 5 * 60_000 })
  const askUnitPoints = limitsQuery.data?.askDypPoints ?? 1
  const detailQuery = useQuery({
    queryKey: ['ask-detail', conversationId],
    queryFn: () => api.ask.detail(conversationId),
    enabled: conversationId > 0,
  })
  const watchlistQuery = useQuery({
    queryKey: ['stocks-bare'],
    queryFn: () => api.stocks.list({}),
  })

  const watchlist = watchlistQuery.data ?? []
  const messages: MessageView[] = detailQuery.data?.messages ?? []
  const context = detailQuery.data?.conversation

  useEffect(() => {
    if (conversationId > 0 || bindStockId > 0 || watchlist.length === 0) return
    if (paramStockId > 0) {
      const hit = watchlist.find((s) => s.id === paramStockId)
      if (hit) {
        setBindStockId(hit.id)
        return
      }
    }
    if (paramMarket && paramSecid) {
      const hit = watchlist.find((s) => s.market === paramMarket && s.secid === paramSecid)
      if (hit) {
        setBindStockId(hit.id)
      }
    }
  }, [conversationId, bindStockId, paramStockId, paramMarket, paramSecid, watchlist])

  const linkedContextLabel = paramValuationId
    ? `已关联估值 #${paramValuationId}`
    : paramReportId
      ? `已关联研报 #${paramReportId}`
      : null

  const buildCitationMaps = (cites: AskCitation[]) => {
    const indexMap = new Map<string, number>()
    const metaMap = new Map<string, CitationMetaHint>()
    cites.forEach((cite) => {
      if (!cite.chunkUid) return
      if (!indexMap.has(cite.chunkUid)) {
        indexMap.set(cite.chunkUid, indexMap.size + 1)
      }
      metaMap.set(cite.chunkUid, {
        title: formatCitationDisplayTitle(cite),
        sourceType: cite.chunkUid.startsWith('fund:')
          ? 'FUNDAMENTALS'
          : cite.chunkUid.startsWith('quote:')
            ? 'QUOTE'
            : undefined,
      })
    })
    return { indexMap, metaMap }
  }

  const liveCitationMaps = useMemo(() => buildCitationMaps(liveCitations), [liveCitations])

  const stopStreaming = () => {
    abortRef.current?.abort()
    abortRef.current = null
    setStreaming(false)
    toast.info('已停止接收后续内容')
  }

  const allCitations = useMemo(() => {
    const map = new Map<string, AskCitation>()
    for (const msg of messages) {
      for (const cite of normalizeCitations(msg.citationsJson)) {
        if (cite.chunkUid) {
          map.set(cite.chunkUid, cite)
        }
      }
    }
    for (const cite of liveCitations) {
      if (cite.chunkUid) {
        map.set(cite.chunkUid, cite)
      }
    }
    return map
  }, [messages, liveCitations])

  const matchedContextStock = useMemo(() => {
    if (context?.contextMarket && context.contextSecid) {
      return (
        watchlist.find(
          (stock) =>
            stock.market === context.contextMarket && stock.secid === context.contextSecid,
        ) ?? null
      )
    }
    if (conversationId === 0 && bindStockId > 0) {
      return watchlist.find((stock) => stock.id === bindStockId) ?? null
    }
    return null
  }, [context, conversationId, bindStockId, watchlist])

  useEffect(() => {
    if (messagesRef.current !== null) {
      messagesRef.current.scrollTop = messagesRef.current.scrollHeight
    }
  }, [messages.length, draft, pendingQuestion])

  const selectConversation = (id: number) => {
    const next = new URLSearchParams(searchParams)
    if (id <= 0) {
      next.delete('conversationId')
    } else {
      next.set('conversationId', String(id))
    }
    setSearchParams(next, { replace: true })
    setDraft('')
    setLiveCitations([])
    setActiveCitation(null)
    setError(null)
  }

  const send = async (overrideQuestion?: string) => {
    const asked = (overrideQuestion ?? question).trim()
    if (asked === '' || streaming) {
      return
    }
    if (overrideQuestion === undefined) {
      setQuestion('')
    }
    setPendingQuestion(asked)
    setDraft('')
    setLiveCitations([])
    setActiveCitation(null)
    setError(null)
    setStreaming(true)

    let targetConversationId = conversationId
    try {
      if (targetConversationId <= 0) {
        const stock = watchlist.find((item) => item.id === bindStockId) ?? null
        const titleSnippet = asked.length > 24 ? `${asked.slice(0, 24)}…` : asked
        const created = await api.ask.create({
          title: stock ? `${stock.name} · ${titleSnippet}` : titleSnippet,
          market: stock ? stock.market : null,
          secid: stock ? stock.secid : null,
        })
        targetConversationId = created.id
        const next = new URLSearchParams(searchParams)
        next.set('conversationId', String(created.id))
        setSearchParams(next, { replace: true })
      }

      const controller = new AbortController()
      abortRef.current = controller
      await streamAsk(
        targetConversationId,
        asked,
        {
          onDelta: (text) => setDraft((current) => current + text),
          onCitation: (citation) => setLiveCitations((current) => [...current, citation]),
          onDone: (payload) => {
            setDraft(payload.content)
            setStreaming(false)
          },
          onError: (payload) => {
            setDraft('')
            setLiveCitations([])
            setActiveCitation(null)
            const formatted = formatAskError(payload)
            if (payload.code === 'PRICE_TIER_BLOCKED') {
              toast.info(formatted)
              setError(null)
            } else {
              setError(formatted)
            }
            setStreaming(false)
          },
        },
        defaultAiSource,
        controller.signal,
      )
    } catch (err) {
      if (err instanceof DOMException && err.name === 'AbortError') {
        // user clicked stop
      } else {
        setError(errorText(err, '发送失败'))
      }
    } finally {
      abortRef.current = null
      setStreaming(false)
      setPendingQuestion(null)
      if (targetConversationId > 0) {
        await queryClient.refetchQueries({ queryKey: ['ask-detail', targetConversationId] })
        setDraft('')
        setLiveCitations([])
      }
      void queryClient.invalidateQueries({ queryKey: ['ask-conversations'] })
      void queryClient.invalidateQueries({ queryKey: ['points'] })
    }
  }

  const archive = async (messageId: number) => {
    if (conversationId <= 0) {
      return
    }
    try {
      await api.ask.archive(conversationId, messageId)
      toast.success('已归档至成果库（版本 v1）')
      void queryClient.invalidateQueries({ queryKey: ['research-library'] })
    } catch (err) {
      toast.error(errorText(err, '转存失败'))
    }
  }

  const removeConversation = async () => {
    if (conversationId <= 0) {
      return
    }
    const ok = await confirm({
      title: `删除对话「${context?.title ?? '当前会话'}」？`,
      description: '会话记录将被删除；已转存至成果库的回答不会受影响。',
      confirmText: '确认删除',
      danger: true,
    })
    if (!ok) {
      return
    }
    try {
      await api.ask.remove(conversationId)
      toast.success('已删除对话')
      selectConversation(0)
      void queryClient.invalidateQueries({ queryKey: ['ask-conversations'] })
    } catch (err) {
      toast.error(errorText(err, '删除失败'))
    }
  }

  const handleCitationClick = (uid: string) => {
    const hit = allCitations.get(uid)
    if (hit !== undefined) {
      setActiveCitation((current) => (current?.chunkUid === uid ? null : hit))
    } else {
      setActiveCitation({
        chunkUid: uid,
        title: '引用片段',
        sourceUrl: null,
        score: null,
        snippet: '当前消息元数据未附带该片段摘要，可在「深度研报 → 资料库与 RAG」检索查看。',
      })
    }
  }

  return (
    <div className="min-w-0 space-y-5 overflow-x-hidden">
      <PageHeader
        title="问段永平"
        subtitle="打开即可提问；绑定自选公司后仅检索该公司的财报、公告与资料库证据，失败按轮自动退回积分。"
        actions={
          <button
            type="button"
            className="btn-primary"
            onClick={() => selectConversation(0)}
          >
            + 新对话
          </button>
        }
      />

      <div className="grid min-w-0 gap-4 xl:h-[calc(100vh-11rem)] xl:min-h-[540px] xl:grid-cols-[268px_1fr]">
        {/* 左栏：历史对话列表 */}
        <section className="card flex min-h-0 min-w-0 flex-col space-y-3 p-3.5">
          <div className="flex shrink-0 items-center justify-between px-1">
            <h2 className="text-sm font-bold text-fg">对话历史</h2>
            <span className="num text-xs text-fg-muted">
              {(conversationsQuery.data ?? []).length} 条
            </span>
          </div>

          <div className="min-h-0 flex-1 space-y-1.5 overflow-y-auto pr-1">
            {conversationsQuery.isError && (
              <ErrorState
                error={conversationsQuery.error}
                title="会话列表读取失败"
                onRetry={() => void conversationsQuery.refetch()}
                compact
              />
            )}
            {(conversationsQuery.data ?? []).map((conversation) => {
              const active = conversation.id === conversationId
              return (
                <button
                  key={conversation.id}
                  type="button"
                  className={`w-full rounded-xl border px-3 py-2.5 text-left transition ${
                    active
                      ? 'border-ai bg-ai-bg'
                      : 'border-line bg-surface hover:border-ai/40'
                  }`}
                  onClick={() => selectConversation(conversation.id)}
                >
                  <div className="truncate text-sm font-semibold text-fg">{conversation.title}</div>
                  <div className="mt-0.5 text-xs text-fg-muted">
                    {!conversation.contextMarket || !conversation.contextSecid
                      ? '自由理念'
                      : `${conversation.contextMarket === 'A_SHARE' ? 'A股' : '港股'} ${displayStockCode(conversation.contextSecid)}`}{' '}
                    · {conversation.messageCount} 条
                  </div>
                </button>
              )
            })}
            {(conversationsQuery.data ?? []).length === 0 && !conversationsQuery.isError && (
              <div className="py-8 text-center text-xs text-fg-muted">
                暂无历史对话，在右侧直接提问即可自动创建。
              </div>
            )}
          </div>
        </section>

        {/* 右栏：开箱即聊对话区 */}
        <section className="card flex min-h-[520px] xl:min-h-0 min-w-0 flex-col overflow-hidden p-0">
          {/* 顶部上下文栏 */}
          <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-line bg-surface px-4 py-2.5 sm:flex-nowrap">
            {conversationId > 0 ? (
              <>
                <div className="min-w-0 flex-1">
                  <div className="truncate text-sm font-bold text-fg">{context?.title ?? '对话中'}</div>
                  <div className="flex flex-wrap items-center gap-1.5 text-xs text-fg-muted">
                    <span>
                      {context?.contextMarket
                        ? `@${matchedContextStock?.name ?? displayStockCode(context.contextSecid)} (${context.contextMarket === 'A_SHARE' ? 'A股' : '港股'})`
                        : '自由理念问答'}
                    </span>
                    {linkedContextLabel && (
                      <span className="pill bg-ai-bg text-[10px] text-ai">{linkedContextLabel}</span>
                    )}
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-2">
                  {matchedContextStock !== null && (
                    <Link
                      to={`/valuation?stocks=${matchedContextStock.id}`}
                      className="btn-ghost min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
                    >
                      去 AI 估值
                    </Link>
                  )}
                  <button
                    type="button"
                    className="btn-danger min-h-[30px] whitespace-nowrap px-2.5 py-1 text-xs"
                    onClick={() => void removeConversation()}
                  >
                    删除会话
                  </button>
                </div>
              </>
            ) : (
              <div className="flex w-full flex-wrap items-center justify-between gap-2">
                <div className="min-w-0 flex flex-wrap items-center gap-1.5 text-xs">
                  <span className="font-semibold text-fg-muted">绑定上下文：</span>
                  <button
                    type="button"
                    onClick={() => setBindStockId(0)}
                    className={`rounded-full border px-2.5 py-1 transition ${
                      bindStockId === 0
                        ? 'border-ai bg-ai-bg font-semibold text-ai'
                        : 'border-line bg-panel text-fg-muted hover:text-fg'
                    }`}
                  >
                    自由理念
                  </button>
                  {(() => {
                    const top = watchlist.slice(0, 6)
                    const active = bindStockId > 0 ? watchlist.find((s) => s.id === bindStockId) : undefined
                    const visible = active && !top.some((s) => s.id === active.id) ? [active, ...top.slice(0, 5)] : top
                    return visible.map((stock) => (
                      <button
                        key={stock.id}
                        type="button"
                        onClick={() => setBindStockId(stock.id)}
                        className={`rounded-full border px-2.5 py-1 transition ${
                          bindStockId === stock.id
                            ? 'border-ai bg-ai-bg font-semibold text-ai'
                            : 'border-line bg-panel text-fg-muted hover:text-fg'
                        }`}
                      >
                        @{stock.name}
                        {stock.market === 'HK_STOCK' ? '(H)' : ''}
                      </button>
                    ))
                  })()}
                  {watchlist.length > 6 && (
                    <select
                      className="input !w-auto !py-1 !text-xs"
                      aria-label="选择更多自选标的"
                      value={bindStockId || ''}
                      onChange={(e) => setBindStockId(Number(e.target.value) || 0)}
                    >
                      <option value="">更多自选…</option>
                      {watchlist.map((s) => (
                        <option key={s.id} value={s.id}>
                          {s.name} ({s.market === 'HK_STOCK' ? '港股' : 'A股'})
                        </option>
                      ))}
                    </select>
                  )}
                  {linkedContextLabel && (
                    <span className="pill bg-ai-bg text-[10px] text-ai">{linkedContextLabel}</span>
                  )}
                </div>
                <span className="shrink-0 whitespace-nowrap text-xs text-fg-muted">
                  {defaultAiSource === 'BYOK' ? '自有模型 · 0 积分/轮' : `${askUnitPoints} 积分/轮 · 失败自动退回`}
                </span>
              </div>
            )}
          </div>

          {error !== null && (
            <div className="flex items-start justify-between gap-2 border-b border-danger/25 bg-danger/10 px-4 py-2 text-xs text-danger">
              <span>{error}</span>
              <button
                type="button"
                className="shrink-0 opacity-70 hover:opacity-100"
                onClick={() => setError(null)}
                aria-label="关闭错误提示"
              >
                ×
              </button>
            </div>
          )}

          {/* 消息流 */}
          <div ref={messagesRef} className="min-h-0 flex-1 space-y-4 overflow-y-auto p-4">
            {conversationId > 0 && detailQuery.isError && (
              <ErrorState
                error={detailQuery.error}
                title="会话内容读取失败"
                onRetry={() => void detailQuery.refetch()}
                compact
              />
            )}

            {conversationId === 0 && pendingQuestion === null && draft === '' && (
              <div className="space-y-4 py-6">
                <div className="rounded-xl border border-ai-border bg-ai-bg p-4 text-xs leading-relaxed text-fg">
                  <div className="font-bold text-ai">直接开始提问</div>
                  <p className="mt-1 text-fg-muted">
                    在上方选择要绑定的 <code className="font-mono">@自选公司</code>（或自由理念），在下方输入问题或点击推荐示例，系统将自动创建会话并流式返回带引用的分析。
                  </p>
                </div>
                <div className="grid gap-2 sm:grid-cols-3">
                  {(bindStockId > 0 ? BOUND_STARTER_QUESTIONS : FREE_STARTER_QUESTIONS).map((sample) => (
                    <button
                      key={sample}
                      type="button"
                      onClick={() => void send(sample)}
                      className="rounded-xl border border-line bg-surface p-3 text-left text-xs text-fg transition hover:border-ai/40 hover:bg-selected/50"
                    >
                      {sample}
                    </button>
                  ))}
                </div>
              </div>
            )}

            {messages.map((item, idx) => {
              if (item.role === 'SYSTEM') {
                const prevUser =
                  idx > 0 && messages[idx - 1]?.role === 'USER' ? messages[idx - 1] : null
                return (
                  <div
                    key={item.id}
                    className="mr-auto max-w-full sm:max-w-[92%] rounded-2xl border border-warning/35 bg-warning/10 px-4 py-3 text-xs text-fg"
                  >
                    <div className="leading-relaxed">{item.contentMd}</div>
                    {prevUser !== null && (
                      <div className="mt-2">
                        <button
                          type="button"
                          className="font-medium text-ai hover:underline"
                          onClick={() => setQuestion(prevUser.contentMd)}
                        >
                          重新编辑提问
                        </button>
                      </div>
                    )}
                  </div>
                )
              }
              const msgCites = normalizeCitations(item.citationsJson)
              const { indexMap: msgIndexMap, metaMap: msgMetaMap } = buildCitationMaps(msgCites)
              return (
                <div
                  key={item.id}
                  className={`min-w-0 break-words rounded-2xl px-4 py-3 text-sm ${
                    item.role === 'USER'
                      ? 'ml-auto max-w-[88%] sm:max-w-[82%] bg-primary text-primary-fg'
                      : 'mr-auto max-w-full sm:max-w-[92%] border border-line bg-surface text-fg'
                  }`}
                >
                  {item.role === 'USER' ? (
                    <div className="whitespace-pre-wrap">{item.contentMd}</div>
                  ) : (
                    <MarkdownView
                      content={item.contentMd}
                      citationIndexMap={msgIndexMap}
                      citationMetaMap={msgMetaMap}
                      onCitationClick={handleCitationClick}
                    />
                  )}
                  {item.role === 'ASSISTANT' && (
                    <div className="mt-3 flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2 text-xs text-fg-muted">
                      <details className="text-[10px] text-fg-muted">
                        <summary className="cursor-pointer select-none hover:text-fg">技术详情</summary>
                        <span className="num mt-0.5 block">
                          模型 Token 消耗：输入 {item.promptTokens ?? '—'} / 输出 {item.completionTokens ?? '—'}
                        </span>
                      </details>
                      <div className="flex flex-wrap items-center gap-1.5">
                        {msgCites.map((cite, cIdx) =>
                          cite.chunkUid ? (
                            <button
                              key={`${item.id}-${cite.chunkUid}-${cIdx}`}
                              type="button"
                              onClick={() => handleCitationClick(cite.chunkUid!)}
                              className="max-w-[200px] truncate rounded border border-ai-border bg-ai-bg px-1.5 py-0.5 text-[11px] text-ai hover:brightness-95"
                              title={formatCitationDisplayTitle(cite, cIdx)}
                            >
                              [{cIdx + 1}] {formatCitationDisplayTitle(cite, cIdx)}
                            </button>
                          ) : null,
                        )}
                        <button
                          type="button"
                          className="font-medium text-ai hover:underline whitespace-nowrap"
                          onClick={() => void archive(item.id)}
                        >
                          转存成果库
                        </button>
                        <FeedbackBar
                          targetType="ASK_DYP"
                          targetId={item.id}
                          market={context?.contextMarket ?? null}
                          secid={context?.contextSecid ?? null}
                          stockName={matchedContextStock?.name ?? null}
                          promptSnippet={
                            idx > 0 && messages[idx - 1]?.role === 'USER'
                              ? messages[idx - 1].contentMd
                              : null
                          }
                        />
                        {matchedContextStock !== null && (
                          <Link
                            to={`/valuation?stocks=${matchedContextStock.id}`}
                            className="whitespace-nowrap hover:text-fg hover:underline"
                          >
                            去 AI 估值
                          </Link>
                        )}
                      </div>
                    </div>
                  )}
                </div>
              )
            })}

            {pendingQuestion !== null && (
              <div className="ml-auto max-w-[82%] rounded-2xl bg-primary px-4 py-3 text-sm text-primary-fg">
                {pendingQuestion}
              </div>
            )}

            {draft !== '' && (
              <div className="mr-auto max-w-[92%] rounded-2xl border border-line bg-surface px-4 py-3 text-sm text-fg">
                <MarkdownView
                  content={draft}
                  citationIndexMap={liveCitationMaps.indexMap}
                  citationMetaMap={liveCitationMaps.metaMap}
                  streaming={streaming}
                  onCitationClick={handleCitationClick}
                />
                {streaming && <div className="mt-2 text-xs text-ai">正在流式生成回答…</div>}
              </div>
            )}

            {activeCitation !== null && (
              <div className="rounded-xl border border-ai-border bg-ai-bg p-3.5 text-xs space-y-1.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-bold text-ai">
                    {formatCitationDisplayTitle(activeCitation)}
                  </span>
                  <button
                    type="button"
                    className="shrink-0 whitespace-nowrap text-ai underline"
                    onClick={() => setActiveCitation(null)}
                  >
                    收起
                  </button>
                </div>
                {activeCitation.snippet !== null && (
                  <p className="leading-relaxed text-fg">{formatEvidenceSnippet(activeCitation.snippet)}</p>
                )}
                {activeCitation.sourceUrl !== null && (
                  <a
                    href={activeCitation.sourceUrl}
                    target="_blank"
                    rel="noreferrer"
                    className="inline-block text-ai underline"
                  >
                    打开原始链接 →
                  </a>
                )}
                {activeCitation.chunkUid && (
                  <details className="text-[10px] text-fg-muted">
                    <summary className="cursor-pointer select-none hover:text-fg">技术编号</summary>
                    <div className="mt-0.5 break-all font-mono">{activeCitation.chunkUid}</div>
                  </details>
                )}
              </div>
            )}

            {liveCitations.length > 0 && (
              <div className="rounded-xl border border-line bg-surface p-3 text-xs space-y-1.5">
                <div className="font-semibold text-fg">本轮命中证据（点击可切换核验）</div>
                <div className="flex flex-wrap gap-1.5">
                  {liveCitations.map((cite, index) => (
                    <button
                      key={`${cite.chunkUid ?? index}`}
                      type="button"
                      onClick={() => setActiveCitation(cite)}
                      className="max-w-full truncate rounded border border-ai-border bg-ai-bg px-2 py-0.5 text-ai hover:brightness-95"
                    >
                      [{index + 1}] {formatCitationDisplayTitle(cite, index)}
                    </button>
                  ))}
                </div>
              </div>
            )}

            <div ref={bottomRef} />
          </div>

          {/* 底部输入栏 */}
          <div className="shrink-0 border-t border-line bg-panel p-3 space-y-1.5">
            <div className="flex items-end gap-2">
              <textarea
                className="input min-h-[52px] max-h-28 resize-y py-2"
                value={question}
                placeholder={
                  matchedContextStock
                    ? `围绕 @${matchedContextStock.name} 提问（Enter 发送，Shift+Enter 换行）…`
                    : '输入你的投资问题（Enter 发送，Shift+Enter 换行）…'
                }
                onChange={(event) => setQuestion(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && !event.shiftKey) {
                    event.preventDefault()
                    void send()
                  }
                }}
              />
              {streaming ? (
                <button
                  type="button"
                  className="btn-danger shrink-0 whitespace-nowrap"
                  onClick={stopStreaming}
                >
                  停止生成
                </button>
              ) : (
                <button
                  type="button"
                  className="btn-primary shrink-0 whitespace-nowrap"
                  disabled={question.trim() === ''}
                  onClick={() => void send()}
                >
                  {defaultAiSource === 'BYOK' ? '发送（0 积分）' : `发送（${askUnitPoints} 积分）`}
                </button>
              )}
            </div>
            <div className="text-[11px] text-fg-muted">
              {defaultAiSource === 'BYOK'
                ? '使用自有模型密钥，本轮免扣积分。'
                : `每轮消耗 ${askUnitPoints} 积分，失败或未保存自动退回。`}
            </div>
          </div>
        </section>
      </div>
    </div>
  )
}
