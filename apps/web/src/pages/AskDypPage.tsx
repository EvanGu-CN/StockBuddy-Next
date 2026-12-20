import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { api, streamAsk } from '../api/client'
import { useDefaultAiSource } from '../api/hooks'
import type { AskCitation, MessageView } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import ErrorState from '../components/ErrorState'
import MarkdownView from '../components/MarkdownView'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { errorText } from '../lib/errors'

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

export default function AskDypPage() {
  const queryClient = useQueryClient()
  const confirm = useConfirm()
  const toast = useToast()
  const [searchParams, setSearchParams] = useSearchParams()
  const conversationId = Number(searchParams.get('conversationId') ?? '0')
  const defaultAiSource = useDefaultAiSource()

  const [question, setQuestion] = useState('')
  const [streaming, setStreaming] = useState(false)
  const [draft, setDraft] = useState('')
  const [pendingQuestion, setPendingQuestion] = useState<string | null>(null)
  const [liveCitations, setLiveCitations] = useState<AskCitation[]>([])
  const [activeCitation, setActiveCitation] = useState<AskCitation | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [tokenNote, setTokenNote] = useState<string | null>(null)
  const [bindStockId, setBindStockId] = useState<number>(0)
  const bottomRef = useRef<HTMLDivElement | null>(null)

  const conversationsQuery = useQuery({ queryKey: ['ask-conversations'], queryFn: api.ask.list })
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
    bottomRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' })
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
    setTokenNote(null)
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
    setTokenNote(null)
    setStreaming(true)

    let targetConversationId = conversationId
    let completedOk = false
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

      await streamAsk(
        targetConversationId,
        asked,
        {
          onDelta: (text) => setDraft((current) => current + text),
          onCitation: (citation) => setLiveCitations((current) => [...current, citation]),
          onDone: (payload) => {
            completedOk = true
            setDraft(payload.content)
            setTokenNote(
              `本轮 Token：输入 ${payload.promptTokens ?? '—'} / 输出 ${payload.completionTokens ?? '—'}`,
            )
            setStreaming(false)
          },
          onError: (payload) => {
            setError(
              `${payload.code}：${payload.message}${payload.refunded ? '（本轮积分已幂等退回）' : ''}`,
            )
            setStreaming(false)
          },
        },
        defaultAiSource,
      )
    } catch (err) {
      setError(errorText(err, '发送失败'))
    } finally {
      setStreaming(false)
      setPendingQuestion(null)
      if (targetConversationId > 0 && completedOk) {
        await queryClient.refetchQueries({ queryKey: ['ask-detail', targetConversationId] })
        setDraft('')
      } else if (targetConversationId > 0) {
        void queryClient.invalidateQueries({ queryKey: ['ask-detail', targetConversationId] })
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
        subtitle="打开即可提问；绑定自选公司后检索严格隔离在对应 (market, secid) 证据范围内，失败按轮自动退款。"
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

      {error !== null && (
        <div className="rounded-xl border border-danger/30 bg-danger/10 px-4 py-2 text-xs text-danger">
          {error}
        </div>
      )}

      <div className="grid min-w-0 gap-5 xl:grid-cols-[280px_1fr]">
        {/* 左栏：历史对话列表 */}
        <section className="card min-w-0 space-y-3 p-3.5">
          <div className="flex items-center justify-between px-1">
            <h2 className="text-sm font-bold text-fg">对话历史</h2>
            <span className="num text-xs text-fg-muted">
              {(conversationsQuery.data ?? []).length} 条
            </span>
          </div>

          <div className="max-h-[540px] space-y-1.5 overflow-y-auto pr-1">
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
                      : `${conversation.contextMarket === 'A_SHARE' ? 'A股' : '港股'} ${conversation.contextSecid}`}{' '}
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
        <section className="card flex min-h-[560px] min-w-0 flex-col overflow-hidden p-0">
          {/* 顶部上下文栏 */}
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-line bg-surface px-4 py-3">
            {conversationId > 0 ? (
              <>
                <div className="min-w-0">
                  <div className="truncate text-sm font-bold text-fg">{context?.title ?? '对话中'}</div>
                  <div className="text-xs text-fg-muted">
                    上下文：
                    {context?.contextMarket
                      ? `@${matchedContextStock?.name ?? context.contextSecid} (${context.contextMarket === 'A_SHARE' ? 'A股' : '港股'} ${context.contextSecid})`
                      : '自由理念问答'}
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  {matchedContextStock !== null && (
                    <Link
                      to={`/valuation?stocks=${matchedContextStock.id}`}
                      className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs"
                    >
                      去 AI 估值
                    </Link>
                  )}
                  <button
                    type="button"
                    className="btn-danger min-h-[30px] px-2.5 py-1 text-xs"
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
                  {watchlist.slice(0, 6).map((stock) => (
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
                  ))}
                </div>
                <span className="text-xs text-fg-muted">
                  {defaultAiSource === 'BYOK' ? '自有模型 · 免积分' : '站内积分计费'}
                </span>
              </div>
            )}
          </div>

          {/* 消息流 */}
          <div className="flex-1 space-y-4 overflow-y-auto p-4 max-h-[440px]">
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

            {messages.map((item) => {
              const msgCites = normalizeCitations(item.citationsJson)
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
                      onCitationClick={handleCitationClick}
                    />
                  )}
                  {item.role === 'ASSISTANT' && (
                    <div className="mt-3 flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2 text-xs text-fg-muted">
                      <span className="num">
                        Token {item.promptTokens ?? '—'} / {item.completionTokens ?? '—'} ·{' '}
                        {item.modelName ?? '—'}
                      </span>
                      <div className="flex flex-wrap items-center gap-2">
                        {msgCites.map((cite, idx) =>
                          cite.chunkUid ? (
                            <button
                              key={`${item.id}-${cite.chunkUid}-${idx}`}
                              type="button"
                              onClick={() => handleCitationClick(cite.chunkUid!)}
                              className="max-w-[200px] truncate rounded border border-ai-border bg-ai-bg px-1.5 py-0.5 font-mono text-[11px] text-ai hover:brightness-95"
                              title={cite.title ?? cite.chunkUid}
                            >
                              [{cite.chunkUid}]
                            </button>
                          ) : null,
                        )}
                        <button
                          type="button"
                          className="font-medium text-ai hover:underline"
                          onClick={() => void archive(item.id)}
                        >
                          转存成果库
                        </button>
                        {matchedContextStock !== null && (
                          <Link
                            to={`/valuation?stocks=${matchedContextStock.id}`}
                            className="hover:text-fg hover:underline"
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
                <MarkdownView content={draft} onCitationClick={handleCitationClick} />
                {streaming && <div className="mt-2 text-xs text-ai">正在流式生成回答…</div>}
              </div>
            )}

            {activeCitation !== null && (
              <div className="rounded-xl border border-ai-border bg-ai-bg p-3.5 text-xs space-y-1.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="font-bold text-ai">
                    [{activeCitation.chunkUid ?? 'citation'}] · {activeCitation.title ?? '引用来源'}
                  </span>
                  <button
                    type="button"
                    className="text-ai underline"
                    onClick={() => setActiveCitation(null)}
                  >
                    收起
                  </button>
                </div>
                {activeCitation.snippet !== null && (
                  <p className="leading-relaxed text-fg">{activeCitation.snippet}</p>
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
                      className="max-w-full truncate rounded border border-ai-border bg-ai-bg px-2 py-0.5 font-mono text-ai hover:brightness-95"
                    >
                      [{cite.chunkUid ?? `证据 ${index + 1}`}]
                    </button>
                  ))}
                </div>
              </div>
            )}

            <div ref={bottomRef} />
          </div>

          {/* 底部输入栏 */}
          <div className="border-t border-line bg-panel p-3.5 space-y-2">
            {tokenNote !== null && (
              <div className="num text-xs text-fg-muted">{tokenNote}</div>
            )}
            <div className="flex gap-2">
              <textarea
                className="input min-h-[56px] max-h-32 resize-y py-2"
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
              <button
                type="button"
                className="btn-primary shrink-0 self-end"
                disabled={streaming || question.trim() === ''}
                onClick={() => void send()}
              >
                {streaming ? '生成中…' : '发送提问'}
              </button>
            </div>
          </div>
        </section>
      </div>
    </div>
  )
}
