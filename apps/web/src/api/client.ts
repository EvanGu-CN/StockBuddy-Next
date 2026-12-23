import type {
  AhPremiumView,
  AiProfile,
  AskCitation,
  AskDonePayload,
  AskErrorPayload,
  ConversationDetail,
  ConversationView,
  CreateReportInput,
  DiscoveryView,
  AlertItem,
  AlertSettings,
  AuthResult,
  AuthUser,
  Batch,
  CashAccount,
  Currency,
  ConnectivityTestResult,
  FeedbackEvalExport,
  FeedbackItem,
  FeedbackRating,
  FeedbackReasonTag,
  FeedbackSummary,
  FeedbackTargetType,
  EvalCase,
  EvalRun,
  FundamentalsView,
  Group,
  Holding,
  HoldingHealthReport,
  HoldingTransaction,
  HoldingUpsert,
  IndexValuationView,
  JobDetail,
  KlineRange,
  KlineSeries,
  Market,
  MarketOverviewView,
  PointLedger,
  PointSummary,
  PortfolioSummary,
  PriceHistory,
  QuoteRefreshResult,
  RagDocument,
  RagSearchResult,
  RagSyncResult,
  ResearchReportDetail,
  ResearchLibraryItem,
  ResearchRunDetail,
  RevisionView,
  ResolveResult,
  SaveNewsDigestPayload,
  SearchProfile,
  SearchProviderType,
  SecurityDrillResult,
  Stock,
  StockUpsert,
  SystemLimits,
  Tag,
  TaskCenterItem,
  TaskDetail,
  WatchlistNewsFeed,
  TaskPage,
  TransactionInput,
  TrashStock,
  Valuation,
  ValuationLibraryDetail,
  ValuationMode,
  WatchlistSort,
} from './types'

const TOKEN_KEY = 'sb2_token'
/** 单次请求上限：超时后由错误映射统一提示「请求超时」，长任务走异步任务中心。 */
const REQUEST_TIMEOUT_MS = 15_000
/** 大型公告 PDF 解析切片耗时较长，独立放宽上传超时上限。 */
const UPLOAD_TIMEOUT_MS = 180_000

export class ApiError extends Error {
  readonly code: string
  readonly status: number

  constructor(message: string, code: string, status: number) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.status = status
  }
}

export function getToken(): string | null {
  return localStorage.getItem(TOKEN_KEY)
}

export function setToken(token: string): void {
  localStorage.setItem(TOKEN_KEY, token)
}

export function clearToken(): void {
  localStorage.removeItem(TOKEN_KEY)
}

interface ApiEnvelope<T> {
  success: boolean
  code: string
  message: string
  data: T
}

async function request<T>(
  path: string,
  init: RequestInit = {},
  timeoutMs: number = REQUEST_TIMEOUT_MS,
): Promise<T> {
  const headers = new Headers(init.headers)
  const token = getToken()
  if (token) {
    headers.set('Authorization', `Bearer ${token}`)
  }
  if (init.body && !(init.body instanceof FormData) && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }

  // 客户端超时与网络异常归一：页面据此渲染「请求超时 / 网络不可用」错误态，
  // 而不是把浏览器的 `Failed to fetch` 原样抛给用户。超时覆盖响应体读取全过程。
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  let response: Response
  let text: string
  try {
    response = await fetch(path, {
      credentials: 'include',
      ...init,
      headers,
      signal: init.signal ?? controller.signal,
    })
    text = await response.text()
  } catch (error) {
    if (init.signal == null && (error as { name?: string }).name === 'AbortError') {
      throw new ApiError(`请求超时（${Math.round(timeoutMs / 1000)}s）`, 'TIMEOUT', 0)
    }
    throw new ApiError(
      error instanceof Error ? error.message : '网络请求失败',
      'NETWORK_ERROR',
      0,
    )
  } finally {
    clearTimeout(timer)
  }

  let envelope: ApiEnvelope<T> | null = null
  if (text) {
    try {
      envelope = JSON.parse(text) as ApiEnvelope<T>
    } catch {
      envelope = null
    }
  }
  if (!response.ok || (envelope !== null && !envelope.success)) {
    if (response.status === 401) {
      clearToken()
      const hadToken = token !== null && token.trim() !== ''
      const isAuthCredentialPath = path === '/api/v2/auth/login' || path === '/api/v2/auth/register'
      // 仅在非登录/注册接口且（此前持有 token，或不是首次无 token 探测 /auth/me）时广播失效事件，
      // 避免首次未登录访问误弹「登录已失效」。
      if (!isAuthCredentialPath && (hadToken || path !== '/api/v2/auth/me') && typeof window !== 'undefined') {
        window.dispatchEvent(new CustomEvent('sb:auth-expired', { detail: { hadToken } }))
      }
    }
    throw new ApiError(
      envelope?.message ?? response.statusText ?? '请求失败',
      envelope?.code ?? 'ERROR',
      response.status,
    )
  }
  return (envelope ? envelope.data : null) as T
}

function json(body: unknown): RequestInit {
  return { method: 'POST', body: JSON.stringify(body) }
}

let inflightMe: Promise<AuthUser> | null = null

export const api = {
  auth: {
    register: (username: string, password: string) =>
      request<AuthResult>('/api/v2/auth/register', json({ username, password })),
    login: (username: string, password: string) =>
      request<AuthResult>('/api/v2/auth/login', json({ username, password })),
    logout: () => request<void>('/api/v2/auth/logout', { method: 'POST' }),
    me: () => {
      if (inflightMe === null) {
        inflightMe = request<AuthUser>('/api/v2/auth/me').finally(() => {
          inflightMe = null
        })
      }
      return inflightMe
    },
  },
  stocks: {
    list: (query: {
      include?: string
      groupId?: number | null
      tagId?: number | null
      q?: string | null
      sort?: WatchlistSort | null
    } = {}) => {
      const params = new URLSearchParams()
      if (query.include) params.set('include', query.include)
      if (query.groupId != null) params.set('groupId', String(query.groupId))
      if (query.tagId != null) params.set('tagId', String(query.tagId))
      if (query.q) params.set('q', query.q)
      if (query.sort) params.set('sort', query.sort)
      const suffix = params.toString()
      return request<Stock[]>(`/api/v2/stocks${suffix ? `?${suffix}` : ''}`)
    },
    create: (payload: StockUpsert) => request<Stock>('/api/v2/stocks', json(payload)),
    update: (id: number, payload: StockUpsert) =>
      request<Stock>(`/api/v2/stocks/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    remove: (id: number) => request<void>(`/api/v2/stocks/${id}`, { method: 'DELETE' }),
    history: (id: number) => request<PriceHistory[]>(`/api/v2/stocks/${id}/history`),
    restore: (id: number, historyId: number) =>
      request<Stock>(`/api/v2/stocks/${id}/restore`, json({ historyId })),
    resolve: (q: string) =>
      request<ResolveResult>(`/api/v2/stocks/resolve?q=${encodeURIComponent(q)}`),
    trash: () => request<TrashStock[]>('/api/v2/stocks/trash'),
    restoreTrash: (id: number) =>
      request<Stock>(`/api/v2/stocks/${id}/restore-trash`, { method: 'POST' }),
    purge: (id: number) => request<void>(`/api/v2/stocks/${id}/purge`, { method: 'DELETE' }),
  },
  groups: {
    list: () => request<Group[]>('/api/v2/groups'),
    create: (name: string, sortOrder = 0) =>
      request<Group>('/api/v2/groups', json({ name, sortOrder })),
    update: (id: number, payload: { name?: string; sortOrder?: number }) =>
      request<Group>(`/api/v2/groups/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    remove: (id: number) => request<void>(`/api/v2/groups/${id}`, { method: 'DELETE' }),
    addMembers: (id: number, stockIds: number[]) =>
      request<Group>(`/api/v2/groups/${id}/members`, json({ stockIds })),
  },
  tags: {
    list: () => request<Tag[]>('/api/v2/tags'),
    create: (name: string, color?: string | null, sortOrder = 0) =>
      request<Tag>('/api/v2/tags', json({ name, color, sortOrder })),
    update: (id: number, payload: { name?: string; color?: string | null; sortOrder?: number }) =>
      request<Tag>(`/api/v2/tags/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    remove: (id: number) => request<void>(`/api/v2/tags/${id}`, { method: 'DELETE' }),
    setStockTags: (stockId: number, tagIds: number[]) =>
      request<Tag[]>(`/api/v2/stocks/${stockId}/tags`, json({ tagIds })),
  },
  quotes: {
    kline: (market: Market, secid: string, range: KlineRange = '1y') =>
      request<KlineSeries>(
        `/api/v2/quotes/${market}/${secid}/kline?range=${range}`,
      ),
    refresh: () =>
      request<QuoteRefreshResult>('/api/v2/quotes/refresh', { method: 'POST' }),
    /** A/H 溢价：任一上市地都可查询，返回对偶实体与换算依据。 */
    ahPremium: (market: Market, secid: string) =>
      request<AhPremiumView>(`/api/v2/quotes/${market}/${secid}/ah-premium`),
  },
  company: {
    /** 按自选行读取财报快照；refresh=true 时强制回源（仍不会写业务表以外的数据）。 */
    fundamentals: (stockId: number, refresh = false) =>
      request<FundamentalsView>(
        `/api/v2/stocks/${stockId}/fundamentals${refresh ? '?refresh=true' : ''}`,
      ),
  },
  market: {
    /** 六段一次返回；每段自带 status / asOf / tradeDate / error，单段失败不阻塞其余段。 */
    overview: () => request<MarketOverviewView>('/api/v2/market/overview', {}, 25_000),
    valuationPercentile: (code: string, window = '5y', refresh = false) =>
      request<IndexValuationView>(
        `/api/v2/market/indices/${encodeURIComponent(code)}/valuation-percentile?window=${window}${
          refresh ? '&refresh=true' : ''
        }`,
      ),
    /** 强制回源；服务端按用户限流，超限返回 429。 */
    refresh: () => request<MarketOverviewView>('/api/v2/market/refresh', { method: 'POST' }, 30_000),
  },
  batches: {
    list: () => request<Batch[]>('/api/v2/batches'),
    detail: (batchId: string) => request<Batch>(`/api/v2/batches/${batchId}`),
    cancel: (batchId: string) => request<void>(`/api/v2/batches/${batchId}/cancel`, { method: 'POST' }),
  },
  valuations: {
    create: (
      stocks: { market: Market; secid: string; stockName: string; watchlistStockId?: number | null }[],
      aiSource: string,
      valuationMode: ValuationMode = 'COMPREHENSIVE',
      evidenceMode: 'PIPELINE' | 'AGENT' = 'PIPELINE',
    ) => request<Batch>('/api/v2/valuations/batches', json({ stocks, aiSource, valuationMode, evidenceMode })),
    list: (market: Market, secid: string) =>
      request<Valuation[]>(`/api/v2/valuations/${market}/${secid}`),
    apply: (valuationId: number, stockId: number) =>
      request<Stock>('/api/v2/valuations/apply', json({ valuationId, stockId })),
  },
  points: {
    summary: () => request<PointSummary>('/api/v2/points'),
    ledger: (limit = 50) => request<PointLedger[]>(`/api/v2/points/ledger?limit=${limit}`),
  },
  portfolio: {
    cash: () => request<CashAccount[]>('/api/v2/holdings/cash'),
    saveCash: (currency: Currency, availableCash: number) =>
      request<CashAccount>('/api/v2/holdings/cash', {
        method: 'PUT',
        body: JSON.stringify({ currency, availableCash }),
      }),
    holdings: (includeClosed = false) =>
      request<Holding[]>(`/api/v2/holdings?includeClosed=${includeClosed ? 'true' : 'false'}`),
    createHolding: (payload: HoldingUpsert) =>
      request<Holding>('/api/v2/holdings', json(payload)),
    updateHolding: (id: number, payload: HoldingUpsert) =>
      request<Holding>(`/api/v2/holdings/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    deleteHolding: (id: number) => request<void>(`/api/v2/holdings/${id}`, { method: 'DELETE' }),
    transactions: (holdingId?: number | null) =>
      request<HoldingTransaction[]>(
        `/api/v2/holdings/transactions${holdingId != null ? `?holdingId=${holdingId}` : ''}`,
      ),
    createTransaction: (payload: TransactionInput) =>
      request<HoldingTransaction>('/api/v2/holdings/transactions', json(payload)),
    updateTransaction: (id: number, payload: TransactionInput) =>
      request<HoldingTransaction>(`/api/v2/holdings/transactions/${id}`, {
        method: 'PUT',
        body: JSON.stringify(payload),
      }),
    deleteTransaction: (id: number) =>
      request<void>(`/api/v2/holdings/transactions/${id}`, { method: 'DELETE' }),
    rebuild: () => request<Holding[]>('/api/v2/holdings/rebuild', { method: 'POST' }),
    summary: () => request<PortfolioSummary>('/api/v2/holdings/summary'),
    healthRun: (aiSource: string, note?: string | null) => {
      const key = typeof crypto !== 'undefined' && 'randomUUID' in crypto
        ? crypto.randomUUID()
        : `health-${Date.now()}-${Math.random().toString(16).slice(2)}`
      return request<JobDetail>('/api/v2/portfolio/health/runs', {
        method: 'POST',
        headers: { 'Idempotency-Key': key },
        body: JSON.stringify({ aiSource, note: note ?? null }),
      })
    },
    healthReports: (limit = 20) =>
      request<HoldingHealthReport[]>(`/api/v2/portfolio/health/reports?limit=${limit}`),
  },
  tasks: {
    list: (limit = 50) => request<TaskCenterItem[]>(`/api/v2/tasks?limit=${limit}`),
    page: (params: { type?: string | null; status?: string | null; offset?: number; limit?: number }) => {
      const query = new URLSearchParams()
      if (params.type) {
        query.set('type', params.type)
      }
      if (params.status) {
        query.set('status', params.status)
      }
      query.set('offset', String(params.offset ?? 0))
      query.set('limit', String(params.limit ?? 20))
      return request<TaskPage>(`/api/v2/tasks/page?${query.toString()}`)
    },
    detail: (id: string) => request<TaskDetail>(`/api/v2/tasks/${id}`),
    cancel: (id: string) => request<void>(`/api/v2/tasks/${id}/cancel`, { method: 'POST' }),
    job: (id: string) => request<JobDetail>(`/api/v2/tasks/jobs/${id}`),
    streamUrl: (id: string) => `/api/v2/tasks/${id}/stream`,
  },
  alerts: {
    list: (unreadOnly = false, limit = 50) =>
      request<AlertItem[]>(`/api/v2/alerts?unreadOnly=${unreadOnly}&limit=${limit}`),
    unreadCount: () => request<{ unreadCount: number }>('/api/v2/alerts/unread-count'),
    read: (id: number) => request<void>(`/api/v2/alerts/${id}/read`, { method: 'POST' }),
    readAll: () => request<{ marked: number }>('/api/v2/alerts/read-all', { method: 'POST' }),
    streamUrl: () => '/api/v2/alerts/stream',
    settings: () => request<AlertSettings>('/api/v2/alert-settings'),
    updateSettings: (payload: Partial<AlertSettings>) =>
      request<AlertSettings>('/api/v2/alert-settings', { method: 'PUT', body: JSON.stringify(payload) }),
  },
  researchLibrary: {
    list: (query: { sourceType?: string | null; market?: string | null; secid?: string | null; q?: string | null } = {}) => {
      const params = new URLSearchParams()
      if (query.sourceType) params.set('sourceType', query.sourceType)
      if (query.market) params.set('market', query.market)
      if (query.secid) params.set('secid', query.secid)
      if (query.q) params.set('q', query.q)
      const suffix = params.toString()
      return request<ResearchLibraryItem[]>(`/api/v2/research/reports${suffix ? `?${suffix}` : ''}`)
    },
    create: (payload: CreateReportInput) =>
      request<ResearchReportDetail>('/api/v2/research/reports', json(payload)),
    detail: (id: number) => request<ResearchReportDetail>(`/api/v2/research/reports/${id}`),
    revisions: (id: number) => request<RevisionView[]>(`/api/v2/research/reports/${id}/revisions`),
    addRevision: (id: number, payload: { contentMd: string; citationsJson?: string; modelName?: string }) =>
      request<ResearchReportDetail>(`/api/v2/research/reports/${id}/revisions`, json(payload)),
    downloadUrl: (id: number) => `/api/v2/research/reports/${id}/download`,
    remove: (id: number) => request<void>(`/api/v2/research/reports/${id}`, { method: 'DELETE' }),
    valuationDetail: (id: number) =>
      request<ValuationLibraryDetail>(`/api/v2/research/reports/valuation/${id}`),
    valuationDownloadUrl: (id: number) => `/api/v2/research/reports/valuation/${id}/download`,
  },
  ask: {
    list: () => request<ConversationView[]>('/api/v2/research/conversations'),
    create: (payload: { title?: string; market?: string | null; secid?: string | null }) =>
      request<ConversationView>('/api/v2/research/conversations', json(payload)),
    detail: (id: number) => request<ConversationDetail>(`/api/v2/research/conversations/${id}`),
    remove: (id: number) => request<void>(`/api/v2/research/conversations/${id}`, { method: 'DELETE' }),
    archive: (id: number, messageId: number | null) =>
      request<ResearchReportDetail>(`/api/v2/research/conversations/${id}/archive`, json({ messageId })),
  },
  rag: {
    list: () => request<RagDocument[]>('/api/v2/rag/documents'),
    detail: (docUid: string) => request<RagDocument>(`/api/v2/rag/documents/${docUid}`),
    upload: (form: FormData) =>
      request<RagDocument>('/api/v2/rag/documents', { method: 'POST', body: form }, UPLOAD_TIMEOUT_MS),
    search: (query: string, market: Market, secid: string, topK = 8) =>
      request<RagSearchResult>('/api/v2/rag/search', json({ query, market, secid, topK })),
    syncFilings: (payload: { market: Market; secid: string; stockName: string; maxDocs?: number }) =>
      request<RagSyncResult>('/api/v2/rag/sync-filings', json(payload), UPLOAD_TIMEOUT_MS),
  },
  research: {
    create: (payload: {
      methodType: string
      market: Market
      secid: string
      stockName: string
      question?: string
      aiSource?: string
    }) => request<Batch>('/api/v2/research/runs', json(payload)),
    list: () => request<Batch[]>('/api/v2/research/runs'),
    detail: (batchId: string) => request<ResearchRunDetail>(`/api/v2/research/runs/${batchId}`),
    cancel: (batchId: string) => request<void>(`/api/v2/research/runs/${batchId}/cancel`, { method: 'POST' }),
    /** 自选动态：四行摘要逐字段取自公告原文，失败标的按条上报。 */
    watchlistNews: (perItem = 6) =>
      request<WatchlistNewsFeed>(`/api/v2/research/watchlist-news?perItem=${perItem}`, {}, 25_000),
    saveNewsDigest: (payload: SaveNewsDigestPayload) =>
      request<ResearchReportDetail>('/api/v2/research/watchlist-news/save', json(payload)),
    /** 发现机会：候选池 = 自选 + 研报库 + A/H 双重上市，不冒充全市场扫描。 */
    discovery: (theme: string) =>
      request<DiscoveryView>(`/api/v2/research/discovery?theme=${encodeURIComponent(theme)}`),
    saveDiscovery: (payload: {
      theme: string
      market: Market
      secid: string
      name: string
      reasons: string[]
      universeNote?: string
    }) => request<ResearchReportDetail>('/api/v2/research/discovery/save', json(payload)),
  },
  system: {
    /** 帮助中心展示的积分、并发与限流参数；与后端配置同源，前端不写死。 */
    limits: () => request<SystemLimits>('/api/v2/system/limits'),
  },
  settings: {
    listProfiles: () => request<AiProfile[]>('/api/v2/settings/ai-profiles'),
    saveProfile: (payload: {
      providerName: string
      apiBase?: string
      modelName: string
      apiKey: string
      thinkingEnabled?: boolean
      webSearchEnabled?: boolean
    }) => request<AiProfile>('/api/v2/settings/ai-profiles', json(payload)),
    activateProfile: (providerName: string) =>
      request<AiProfile>('/api/v2/settings/ai-profiles/activate', json({ providerName })),
    updateProfile: (
      id: number,
      payload: {
        providerName: string
        apiBase?: string
        modelName: string
        apiKey?: string
        thinkingEnabled?: boolean
        webSearchEnabled?: boolean
      },
    ) => request<AiProfile>(`/api/v2/settings/ai-profiles/${id}`, { method: 'PUT', body: JSON.stringify(payload) }),
    deleteProfile: (id: number) => request<void>(`/api/v2/settings/ai-profiles/${id}`, { method: 'DELETE' }),
    testProfile: (id: number) =>
      request<ConnectivityTestResult>(`/api/v2/settings/ai-profiles/${id}/test`, { method: 'POST' }),
    testProfileDraft: (payload: {
      providerName: string
      apiBase?: string
      modelName: string
      apiKey: string
      thinkingEnabled?: boolean
      webSearchEnabled?: boolean
    }) => request<ConnectivityTestResult>('/api/v2/settings/ai-profiles/test', json(payload)),
    listSearchProfiles: () => request<SearchProfile[]>('/api/v2/settings/search-profiles'),
    saveSearchProfile: (payload: {
      providerName: string
      providerType: SearchProviderType
      apiBase?: string
      searchTopic?: string
      apiKey: string
    }) => request<SearchProfile>('/api/v2/settings/search-profiles', json(payload)),
    updateSearchProfile: (
      id: number,
      payload: {
        providerName: string
        providerType: SearchProviderType
        apiBase?: string
        searchTopic?: string
        apiKey?: string
      },
    ) =>
      request<SearchProfile>(`/api/v2/settings/search-profiles/${id}`, {
        method: 'PUT',
        body: JSON.stringify(payload),
      }),
    activateSearchProfile: (id: number) =>
      request<SearchProfile>(`/api/v2/settings/search-profiles/${id}/activate`, { method: 'POST' }),
    deactivateSearchProfile: (id: number) =>
      request<SearchProfile>(`/api/v2/settings/search-profiles/${id}/deactivate`, { method: 'POST' }),
    deleteSearchProfile: (id: number) =>
      request<void>(`/api/v2/settings/search-profiles/${id}`, { method: 'DELETE' }),
    testSearchProfile: (id: number) =>
      request<ConnectivityTestResult>(`/api/v2/settings/search-profiles/${id}/test`, { method: 'POST' }),
    testSearchProfileDraft: (payload: {
      providerName: string
      providerType: SearchProviderType
      apiBase?: string
      searchTopic?: string
      apiKey: string
    }) => request<ConnectivityTestResult>('/api/v2/settings/search-profiles/test', json(payload)),
    /** 自由格式工作区偏好（user_settings）：null 值表示删除该键。 */
    userSettings: () => request<Record<string, unknown>>('/api/v2/user/settings'),
    saveUserSettings: (settings: Record<string, unknown>) =>
      request<Record<string, unknown>>('/api/v2/user/settings', {
        method: 'PUT',
        body: JSON.stringify({ settings }),
      }),
  },
  eval: {
    runs: () => request<EvalRun[]>('/api/v2/eval/runs'),
    cases: (runId: number) => request<EvalCase[]>(`/api/v2/eval/runs/${runId}/cases`),
    run: (opts?: { mode?: 'DRY_RUN' | 'LIVE'; limit?: number }) => {
      const params = new URLSearchParams()
      if (opts?.mode) params.set('mode', opts.mode)
      if (opts?.limit !== undefined) params.set('limit', String(opts.limit))
      const suffix = params.toString()
      return request<EvalRun>(`/api/v2/eval/run${suffix ? `?${suffix}` : ''}`, { method: 'POST' })
    },

  },
  security: {
    /** O-06：固定样本安全演练；drill ∈ PROMPT_INJECTION / BYOK_BOUNDARY / HMAC_REPLAY / OUTPUT_SANITIZE。 */
    runDrill: (drill: string) =>
      request<SecurityDrillResult>(`/api/v2/security/drills/${drill}`, { method: 'POST' }),
  },
  feedback: {
    submit: (payload: {
      targetType: FeedbackTargetType
      targetId: string
      market?: string | null
      secid?: string | null
      stockName?: string | null
      rating: FeedbackRating
      reasonTag?: FeedbackReasonTag | null
      comment?: string | null
      promptSnippet?: string | null
    }) => request<FeedbackItem>('/api/v2/feedback', json(payload)),
    list: (opts?: { rating?: FeedbackRating; targetType?: FeedbackTargetType }) => {
      const params = new URLSearchParams()
      if (opts?.rating) params.set('rating', opts.rating)
      if (opts?.targetType) params.set('targetType', opts.targetType)
      const suffix = params.toString()
      return request<FeedbackSummary>(`/api/v2/feedback${suffix ? `?${suffix}` : ''}`)
    },
    mine: (targetType: FeedbackTargetType, targetIds: string[]) =>
      request<Record<string, FeedbackItem>>(
        `/api/v2/feedback/mine?targetType=${encodeURIComponent(targetType)}&targetIds=${encodeURIComponent(targetIds.join(','))}`,
      ),
    promoteEval: (id: number) =>
      request<FeedbackItem>(`/api/v2/feedback/${id}/promote-eval`, { method: 'POST' }),
    exportEval: () => request<FeedbackEvalExport>('/api/v2/feedback/eval-export'),
  },
}

export function sseUrl(path: string): string {
  return path
}

export interface AskStreamHandlers {
  onDelta?: (text: string) => void
  onCitation?: (citation: AskCitation) => void
  onDone?: (payload: AskDonePayload) => void
  onError?: (payload: AskErrorPayload) => void
}

/**
 * Interactive Ask-DYP channel: POST + text/event-stream. EventSource cannot POST, so the
 * frames are read from the response body. Frames are `delta` / `citation` / `done` / `error`
 * and every data line is a single-line JSON payload.
 */
export async function streamAsk(
  conversationId: number,
  question: string,
  handlers: AskStreamHandlers,
  aiSource: string = 'SITE',
  signal?: AbortSignal,
): Promise<void> {
  const token = getToken()
  const response = await fetch(`/api/v2/research/conversations/${conversationId}/messages`, {
    method: 'POST',
    credentials: 'include',
    signal,
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({ question, aiSource }),
  })
  if (!response.ok || response.body === null) {
    const text = await response.text()
    let message = response.statusText
    try {
      message = (JSON.parse(text) as { message?: string }).message ?? message
    } catch {
      // keep the status text
    }
    throw new ApiError(message, 'ERROR', response.status)
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let terminated = false

  const dispatchFrame = (frame: string): boolean => {
    let event = 'message'
    let data = ''
    for (const line of frame.split('\n')) {
      if (line.startsWith('event:')) {
        event = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        data += line.slice(5).trim()
      }
    }
    if (data === '') {
      return false
    }
    let parsed: unknown
    try {
      parsed = JSON.parse(data)
    } catch {
      return false
    }
    if (event === 'delta') {
      handlers.onDelta?.((parsed as { content?: string }).content ?? '')
    } else if (event === 'citation') {
      handlers.onCitation?.(parsed as AskCitation)
    } else if (event === 'done') {
      handlers.onDone?.(parsed as AskDonePayload)
      return true
    } else if (event === 'error') {
      handlers.onError?.(parsed as AskErrorPayload)
      return true
    }
    return false
  }

  let streamClosed = false
  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (value !== undefined) {
        buffer = (buffer + decoder.decode(value, { stream: !done })).replace(/\r\n/g, '\n')
      } else if (done) {
        buffer = (buffer + decoder.decode()).replace(/\r\n/g, '\n')
      }
      const frames = buffer.split('\n\n')
      buffer = done ? '' : (frames.pop() ?? '')
      if (!terminated) {
        for (const frame of frames) {
          if (frame.trim() !== '' && dispatchFrame(frame)) {
            terminated = true
            break
          }
        }
      }
      if (done) {
        streamClosed = true
        break
      }
    }
  } finally {
    if (!streamClosed) {
      void reader.cancel().catch(() => {})
    }
  }
}
