export type Market = 'A_SHARE' | 'HK_STOCK'

export interface ApiResponse<T> {
  success: boolean
  code: string
  message: string
  data: T
}

export interface AuthUser {
  id: number
  username: string
  role: string
  vipLevel: number
}

export interface AuthResult {
  token: string
  user: AuthUser
}

export interface Group {
  id: number
  name: string
  sortOrder: number
  memberCount: number
  createdAt: string | null
}

export interface Tag {
  id: number
  name: string
  color: string | null
  sortOrder: number
  usageCount: number
  createdAt: string | null
}

export interface StockQuote {
  last: string | null
  changePct: string | null
  asOf: string | null
  stale: boolean
  source: string | null
}

/** `POST /api/v2/quotes/refresh`：上游故障也返回 200，用 sourceHealth 表达。 */
export interface QuoteRefreshResult {
  items: { market: string; secid: string; last: string | null; stale: boolean; asOf: string | null }[]
  sourceHealth: 'OK' | 'DEGRADED' | 'DOWN' | string
  asOf: string | null
}

export type DecisionZone =
  | 'INVALID'
  | 'UNCONFIGURED'
  | 'BUY_TRIGGERED'
  | 'SELL_TRIGGERED'
  | 'WAITING'

export interface StockDecision {
  zone: DecisionZone
  tier: number | null
  label: string
  reason: string | null
  nextType: 'buy' | 'sell' | null
  nextTier: number | null
  nextPrice: number | null
  distancePct: number | null
  buyDistancePct: number | null
  sellDistancePct: number | null
}

export interface TradingSpaceView {
  value: number | null
  tone: 'low' | 'normal' | 'ample' | 'check' | null
  label: string | null
  hint: string | null
}

export interface FinanceReviewView {
  needed: boolean
  reportDate: string | null
  ladderDate: string | null
  valOlder: boolean
  reason: string | null
}

export interface LatestValuationView {
  id: number
  weightedValue: number | null
  currency: string
  dataAsOf: string | null
  uncertainty: string | null
  structureStatus: string
  createdAt: string | null
}

export interface Stock {
  id: number
  name: string
  market: Market
  secid: string
  currency: string
  groupName: string | null
  buyLevelsCount: number
  sellLevelsCount: number
  buyPrice1: number | null
  buyPrice2: number | null
  buyPrice3: number | null
  buyPrice4: number | null
  buyPrice5: number | null
  sellPrice1: number | null
  sellPrice2: number | null
  sellPrice3: number | null
  sellPrice4: number | null
  sellPrice5: number | null
  createdAt: string | null
  updatedAt: string | null
  groups: Group[]
  tags: Tag[]
  quote: StockQuote | null
  decision: StockDecision | null
  tradingSpace: TradingSpaceView | null
  financeReview: FinanceReviewView | null
  aiGapPct: number | null
  latestValuation: LatestValuationView | null
}

export interface TrashStock {
  id: number
  name: string
  market: Market
  secid: string
  currency: string
  buyLevelsCount: number
  sellLevelsCount: number
  deletedAt: string | null
  createdAt: string | null
  updatedAt: string | null
}

export type ValuationMode = 'QUICK' | 'COMPREHENSIVE'
export type WatchlistSort = 'decision' | 'name' | 'updated'

export type Currency = 'CNY' | 'HKD'
export type TransactionType = 'OPENING' | 'BUY' | 'SELL' | 'DIVIDEND' | 'FEE' | 'ADJUSTMENT'

export interface CashAccount {
  currency: Currency
  availableCash: number
  updatedAt: string | null
  initialized: boolean
}

export interface Holding {
  id: number
  stockId: number | null
  stockName: string
  market: Market
  secid: string
  currency: Currency
  quantity: number
  averageCost: number
  costValue: number
  targetWeightPct: number | null
  createdAt: string | null
  updatedAt: string | null
}

export interface HoldingUpsert {
  stockId?: number | null
  stockName: string
  market: Market
  secid: string
  currency?: Currency | null
  quantity: number
  averageCost: number
  targetWeightPct?: number | null
}

export interface HoldingTransaction {
  id: number
  holdingId: number
  stockName: string
  market: Market
  secid: string
  currency: Currency
  txType: TransactionType
  tradeDate: string
  quantity: number
  price: number
  fee: number
  cashAmount: number | null
  realizedPnl: number | null
  note: string | null
  createdAt: string | null
}

export interface TransactionInput {
  holdingId?: number | null
  stockName: string
  market: Market
  secid: string
  txType: TransactionType
  tradeDate: string
  quantity?: number | null
  price?: number | null
  fee?: number | null
  cashAmount?: number | null
  note?: string | null
}

export interface CurrencySummary {
  currency: Currency
  cash: number
  marketValue: number | null
  costValue: number
  unrealizedPnl: number | null
  realizedPnl: number
  totalAssets: number | null
  xirr: string | null
  quoteMissing: boolean
}

export interface PortfolioSummary {
  fxNote: string
  asOf: string
  quotesAsOf?: string | null
  currencies: CurrencySummary[]
  referenceFxRate?: number | null
  referenceFxPair?: string | null
  referenceFxAsOf?: string | null
  referenceFxStale?: boolean | null
  quotes?: Record<string, number> | null
}

export type TaskKind = 'JOB' | 'BATCH'

export interface TaskCenterItem {
  id: string
  kind: TaskKind
  type: string
  status: string
  progressCurrent: number
  progressTotal: number
  progressText: string | null
  pointsCharged: number
  createdAt: string | null
  finishedAt: string | null
  title?: string | null
  targetSummary?: string | null
  successCount?: number
  failedCount?: number
  refundedPoints?: number
  netPointsCharged?: number
  aiSource?: string | null
  resultType?: string | null
  resultId?: string | number | null
  conversationId?: number | null
}

export interface JobStep {
  stepNo: number
  stepKey: string
  status: string
  outputJson: string | null
  startedAt: string | null
  finishedAt: string | null
}

export interface JobDetail {
  jobId: string
  jobType: string
  status: string
  aiSource: string
  /** O-04：任务 trace id（ai_jobs.trace_id），与批次链路相同。 */
  traceId: string | null
  pointsCharged: number
  progressCurrent: number
  progressTotal: number
  progressText: string | null
  resultType: string | null
  resultId: string | null
  errorCode: string | null
  errorMessage: string | null
  createdAt: string | null
  startedAt: string | null
  finishedAt: string | null
  /** M-06：从积分流水判定（ai_jobs 无 refunded 列）。 */
  refunded: boolean
  steps: JobStep[]
}

export interface TaskDetail {
  task: TaskCenterItem
  job: JobDetail | null
  batch: Batch | null
}

/** M-06：任务中心分页列表（total 为两次 count 之和，offset 为实际生效的偏移）。 */
export interface TaskPage {
  items: TaskCenterItem[]
  total: number
  offset: number
  limit: number
}

export interface HoldingHealthReport {
  id: number
  jobId: string | null
  promptVersion: string
  modelName: string | null
  reportMarkdown: string
  sanitizedHtml: string
  createdAt: string | null
}

export interface StockUpsert {
  name: string
  market: Market
  secid: string
  groupName?: string | null
  buyLevelsCount: number
  sellLevelsCount: number
  buyPrice1?: number | null
  buyPrice2?: number | null
  buyPrice3?: number | null
  buyPrice4?: number | null
  buyPrice5?: number | null
  sellPrice1?: number | null
  sellPrice2?: number | null
  sellPrice3?: number | null
  sellPrice4?: number | null
  sellPrice5?: number | null
}

export interface PriceHistory {
  id: number
  changeSource: string
  createdAt: string
  snapshot: Record<string, unknown>
}

export interface TaskItem {
  id: number
  subTaskId: string
  watchlistStockId: number | null
  stockName: string
  market: Market
  secid: string
  status: string
  singleflightRole: string
  cacheHit: boolean
  errorCode: string | null
  errorMessage?: string | null
  /** 以下为 M-06 任务中心只读可观测字段：模型、修复次数、令牌、耗时、扣费与幂等退款标记。 */
  valuationMode?: string | null
  degraded?: boolean
  modelUsed?: string | null
  repairAttempts?: number | null
  promptTokens?: number | null
  completionTokens?: number | null
  latencyMs?: number | null
  unitPoints?: number
  refunded?: boolean
  resultId?: number | null
  finishedAt?: string | null
  /** O-02：证据编排归因（provider 命中/失败/跳过/耗时），拒答时也能解释「检索了什么、缺什么」。 */
  evidenceReportJson?: string | null
}

export interface Batch {
  batchId: string
  batchType: string
  status: string
  aiSource: string
  /** O-04：创建批次时的 trace id，可在 Java/Python 日志与 Kafka 事件中检索。 */
  traceId: string | null
  totalCount: number
  successCount: number
  failedCount: number
  pointsCharged: number
  createdAt: string | null
  finishedAt: string | null
  items: TaskItem[]
}

export interface Valuation {
  id: number
  market: Market
  secid: string
  stockName: string
  currency: string
  weightedValue: number | null
  uncertainty: string | null
  structureStatus: string
  scenariosJson: string | null
  citationsJson: string | null
  referenceBuy: number[]
  referenceSell: number[]
  tickRule: string | null
  sanitizedHtml: string
  createdAt: string
  valuationMode?: ValuationMode | null
  dataAsOf?: string | null
  engineVersion?: string | null
}

export interface PointSummary {
  balance: number
  periodStart: string
  periodEnd: string
  weeklyLimit: number
}

export interface PointLedger {
  id: number
  changePoints: number
  balanceAfter: number
  action: string
  refId: string | null
  detail: string
  createdAt: string
  feature: string | null
  stockName: string | null
  market: Market | null
  secid: string | null
  conversationId: number | null
  taskId: string | null
  contextTitle: string | null
}

export interface RagDocument {
  id: number
  docUid: string
  market: Market
  secid: string
  stockName: string
  fiscalPeriod: string | null
  sourceType: string
  title: string
  fileName: string | null
  pageCount: number | null
  status: string
  createdAt: string
  shared?: boolean
}

export interface RagSyncItem {
  docUid: string | null
  title: string | null
  sourceType: string | null
  fiscalPeriod: string | null
  pageCount: number | null
  chunkCount: number | null
  reason: string | null
}

export interface RagSyncFailedItem {
  title: string | null
  sourceType: string | null
  fiscalPeriod: string | null
  error: string | null
}

export interface RagSyncResult {
  market: Market
  secid: string
  stockName: string
  totalAvailable: number
  ingestedCount: number
  skippedCount: number
  failedCount: number
  elapsedMs: number
  synced: RagSyncItem[]
  skipped: RagSyncItem[]
  failed: RagSyncFailedItem[]
}

/** 公司上下文：财报快照（N-01）。数值均为十进制字符串，缺失为 null，不补零。 */
export interface FundamentalPeriodView {
  id: number | null
  reportDate: string | null
  reportType: string | null
  currency: string | null
  revenue: string | null
  netProfit: string | null
  roe: string | null
  eps: string | null
  bvps: string | null
  revenueYoy: string | null
  profitYoy: string | null
  source: string | null
  fetchedAt: string | null
}

export interface FundamentalSummaryLine {
  key: string
  label: string
  value: string | null
  unit: string | null
  yoy: string | null
}

export interface FundamentalsView {
  stockId: number
  market: Market
  secid: string
  name: string
  currency: string
  source: string | null
  fetchedAt: string | null
  status: 'OK' | 'MISSING' | 'DOWN' | string
  stale: boolean
  latest: FundamentalPeriodView | null
  summary: FundamentalSummaryLine[]
  periods: FundamentalPeriodView[]
  financeReview: FinanceReviewView | null
}

/** A/H 溢价（只比较、不合并实体）；status: ok / missing / down。 */
export interface AhPremiumView {
  market: Market
  secid: string
  companyName: string | null
  aMarket: Market | null
  aSecid: string | null
  hMarket: Market | null
  hSecid: string | null
  aPrice: string | null
  hPrice: string | null
  fxRate: string | null
  fxAsOf: string | null
  fxStale: boolean
  premiumPct: string | null
  discountPct: string | null
  quoteAsOf: string | null
  dividendYield: string | null
  dividendYieldAfterTax: string | null
  dividendYieldNote: string | null
  status: 'ok' | 'missing' | 'down' | string
  reason: string | null
}

export type RagFreshness = 'FRESH' | 'RECENT' | 'STALE' | 'UNKNOWN'

export interface RagHit {
  chunkUid: string
  content: string
  score: number | null
  rerankScore: number | null
  rerankReasons: string[]
  channels: string[]
  sourceType: string | null
  fiscalPeriod: string | null
  asOf: string | null
  freshness: RagFreshness
  ageDays: number | null
  conflictMetrics: string[]
  pageNo: number | null
  sectionPath: string | null
  isTable: boolean | null
  market: Market
  secid: string
  docUid?: string | null
  documentTitle?: string | null
  fileName?: string | null
  sourceUrl?: string | null
}

export interface RagConflictValue {
  value: string | null
  asOf: string | null
  chunkUid: string | null
}

export interface RagMetricConflict {
  metric: string | null
  note: string | null
  values: RagConflictValue[]
}

/** O-05 检索摘要：召回通道 → 融合池 → 重排 → 时效性/冲突，每一步都可解释。 */
export interface RagRetrieval {
  channels: Record<string, number>
  freshness: Record<string, number>
  conflicts: RagMetricConflict[]
  poolSize: number
  topRerankScore: number | null
  avgRerankScore: number | null
}

export interface RagSearchResult {
  items: RagHit[]
  count: number
  retrieval: RagRetrieval | null
}

/** O-06 安全演练：固定样本、只读结果，不包含密钥明文。 */
export interface SecurityDrillCheck {
  name: string
  passed: boolean
  detail: string
}

export interface SecurityDrillResult {
  drill: string
  title: string
  passed: boolean
  summary: string
  checks: SecurityDrillCheck[]
  evidence: Record<string, unknown>
  durationMs: number
  checkedAt: string
}

export interface AgentStepTrace {
  round: number
  tool: string
  status: string
  items: number
  elapsedMs: number
  query?: string
  error?: string
}

export interface AgentRoleTrace {
  role: string
  title: string
  status: string
  summary: string
  citations: string[]
  gaps: string[]
  rounds: number
  toolCalls: number
  promptTokens: number
  completionTokens: number
  elapsedMs: number
  steps: AgentStepTrace[]
  model?: string
  fallback?: boolean
  stopReason?: string
}

export interface AgentConflictValue {
  value: string | null
  asOf: string | null
  chunkUid: string | null
}

export interface AgentMetricConflict {
  metric: string
  values: AgentConflictValue[]
}

export interface AgentTrace {
  mode: string
  prefetch?: {
    tools: string[]
    items: number
    ragSynced?: number
    elapsedMs: number
  }
  roles: AgentRoleTrace[]
  ledger: {
    total: number
    used: number
    sources: Record<string, number>
    conflicts: AgentMetricConflict[]
  }
  arbitration: {
    supportedRoles: string[]
    droppedRoles: string[]
    invalidCitations: number
    uncitedFindings: number
    remainingGaps?: string[]
    remainingGapsSource?: string
  }
  budget: {
    maxWorkers: number
    maxRounds: number
    maxToolCallsPerWorker: number
    tokenBudgetPerWorker: number
    overallTimeoutSeconds: number
  }
  elapsedMs: number
}

export interface ResearchReport {
  id: number
  methodType: string
  market: Market
  secid: string
  questionText: string | null
  toolStepsUsed: number
  groundingScore: number | null
  numericMismatch: number
  citationsJson: string | null
  agentTraceJson: string | null
  reportMarkdown: string
  sanitizedHtml: string
  createdAt: string
}

export interface ResearchRunDetail {
  batch: Batch
  reports: ResearchReport[]
}

export interface AiProfile {
  id: number
  providerName: string
  apiBase: string
  modelName: string
  keyHint: string | null
  thinkingEnabled: boolean
  webSearchEnabled: boolean
  active: boolean
  updatedAt: string | null
}

export type SearchProviderType =
  | 'DEEPSEEK'
  | 'BAIDU'
  | 'ZHIPU'
  | 'ALIYUN_IQS'
  | 'BOCHA'
  | 'METASO'
  | 'TAVILY'
  | 'SERPER'
  | 'BRAVE'

export interface SearchProfile {
  id: number
  providerName: string
  providerType: SearchProviderType
  apiBase: string
  searchTopic: string | null
  keyHint: string | null
  active: boolean
  updatedAt: string | null
}

export interface ConnectivityTestResult {
  ok: boolean
  latencyMs: number
  message: string
  hits: number | null
  model: string | null
}

export interface EvalCase {
  id: number
  market: Market
  secid: string
  stockName: string
  category: string
  structureStatus: string
  latencyMs: number | null
  promptTokens: number | null
  completionTokens: number | null
  repairAttempts: number
  degraded: boolean
  weightedValue: number | null
  citationCount: number
  citationCoverage: number | null
  createdAt: string | null
}

export interface EvalRun {
  id: number
  engineVersion: string
  mode: string
  caseCount: number
  successRate: number | null
  avgGroundingScore: number | null
  /** O-03：拒答正确率（期望拒答的用例里真正拒答的比例）。 */
  refusalAccuracy: number | null
  /** O-03：契约校验通过率（结构化输出中通过 Stage 2 自检的比例）。 */
  contractPassRate: number | null
  /** O-03：估值证据被模型引用的比例。 */
  valuationCitationCoverage: number | null
  falseRefusalRate: number | null
  refusedCases: number | null
  expectedRefusalCases: number | null
  avgTotalTokens: number | null
  avgLatencyMs: number | null
  createdAt: string
}

/** A resolved stock candidate. A/H listings of the same company stay separate. */
export interface StockCandidate {
  market: Market
  secid: string
  name: string
  currency: string
  board: string | null
  inWatchlist: boolean
}

export interface ResolveResult {
  query: string
  sourceHealth: 'OK' | 'DOWN'
  items: StockCandidate[]
}

export type KlineRange = '1y' | '3y' | '5y'

/** One daily bar; every number is a decimal string and may be null. */
export interface KlinePoint {
  date: string
  open: string | null
  high: string | null
  low: string | null
  close: string | null
  volume: string | null
  amount: string | null
  changePct: string | null
}

export interface LadderLevel {
  tier: number
  price: string
}

export interface ValuationOverlay {
  valuationId: number
  weightedValue: string | null
  low: string | null
  mid: string | null
  high: string | null
  dataAsOf: string | null
  currency: string | null
}

export interface KlineOverlay {
  stockId: number | null
  stockName: string | null
  buyLevelsCount: number
  sellLevelsCount: number
  buyLevels: LadderLevel[]
  sellLevels: LadderLevel[]
  valuation: ValuationOverlay | null
  /** 本地已存的财报报告期截止日（新→旧），供 K 线画竖线；无快照时为空数组。 */
  reportDates: string[]
}

export interface KlineSeries {
  market: Market
  secid: string
  range: KlineRange
  currency: string | null
  source: string | null
  asOf: string | null
  status: 'OK' | 'MISSING' | 'DOWN'
  points: KlinePoint[]
  overlay: KlineOverlay | null
}

export type AlertCategory = 'PRICE' | 'NEAR_PRICE' | 'FINANCE' | 'EVENT' | 'CALENDAR' | 'INDEX'

export interface AlertItem {
  id: number
  stockId: number | null
  stockName: string
  market: Market
  secid: string
  category: AlertCategory
  severity: 'INFO' | 'WARNING' | 'CRITICAL'
  title: string
  summary: string | null
  targetUrl: string | null
  triggerValue: string | null
  currentValue: string | null
  readAt: string | null
  createdAt: string
}

export interface AlertSettings {
  priceEnabled: boolean
  nearTriggerEnabled: boolean
  nearTriggerPct: string
  mutedStockIds: number[]
}

export type ResearchSourceType =
  | 'VALUATION'
  | 'DEEP_RESEARCH'
  | 'DISCOVERY'
  | 'NEWS_DIGEST'
  | 'ASK_DYP'
  | 'IMPORT'

export interface ResearchLibraryItem {
  /** Prefixed id: "R:{reportId}" or "V:{valuationId}" (read-only valuation view). */
  id: string
  reportId: number | null
  /** Non-null only for VALUATION rows; lets the library deep-link without parsing the prefix. */
  valuationId: number | null
  sourceType: ResearchSourceType
  title: string
  summary: string | null
  market: Market
  secid: string
  status: string
  currentRevisionNo: number | null
  revisionCount: number | null
  readOnly: boolean
  createdAt: string
}

/** M-05：成果库估值只读详情（直接读 ai_valuations，无版本历史、不可写）。 */
export interface ValuationLibraryDetail {
  id: number
  market: Market
  secid: string
  stockName: string
  currency: string
  weightedValue: number | null
  uncertainty: string | null
  structureStatus: string
  scenariosJson: string | null
  citationsJson: string | null
  /** Stage 1 取证纪要原文。 */
  fullReportMd: string | null
  sanitizedHtml: string | null
  valuationMode: ValuationMode | null
  dataAsOf: string | null
  engineVersion: string | null
  watchlistStockId: number | null
  batchId: string | null
  createdAt: string
  referenceBuy?: number[]
  referenceSell?: number[]
  tickRule?: string | null
}

export interface RevisionView {
  id: number
  reportId: number
  revisionNo: number
  contentMd: string
  contentHash: string
  citationsJson: string | null
  engineVersion: string | null
  modelName: string | null
  createdAt: string
}

export interface ResearchReportDetail {
  id: number
  sourceType: ResearchSourceType
  methodType?: string | null
  title: string
  summary: string | null
  market: Market
  secid: string
  status: string
  currentRevisionId: number | null
  currentRevisionNo: number | null
  contentMd: string
  sanitizedHtml: string
  citationsJson: string | null
  agentTraceJson?: string | null
  revisions: RevisionView[]
  createdAt: string
}

export interface CreateReportInput {
  title: string
  summary?: string
  market: Market
  secid: string
  sourceType?: ResearchSourceType
  contentMd: string
  citationsJson?: string
}

export interface ConversationView {
  id: number
  title: string
  contextMarket: Market | null
  contextSecid: string | null
  messageCount: number
  createdAt: string
  updatedAt: string
}

export interface MessageView {
  id: number
  role: 'USER' | 'ASSISTANT' | 'SYSTEM'
  contentMd: string
  sanitizedHtml: string | null
  citationsJson: string | null
  promptTokens: number | null
  completionTokens: number | null
  modelName: string | null
  createdAt: string
}

export interface ConversationDetail {
  conversation: ConversationView
  messages: MessageView[]
}

export interface AskCitation {
  chunkUid: string | null
  title: string | null
  sourceUrl: string | null
  score: number | null
  snippet: string | null
}

export interface AskDonePayload {
  messageId: number
  content: string
  citations: AskCitation[]
  usage?: { promptTokens?: number; completionTokens?: number }
  modelName?: string | null
  promptTokens?: number | null
  completionTokens?: number | null
}

export interface AskErrorPayload {
  code: string
  message: string
  refunded?: boolean
}

/** N-03 自选动态：四行摘要每行都来自公告原文，系统不改写不推测。 */
export interface WatchlistNewsItem {
  market: Market
  secid: string
  stockName: string
  title: string
  eventType: string | null
  eventLabel: string
  publishedAt: string | null
  keyAmount: string | null
  url: string | null
  digest: string[]
}

export interface WatchlistNewsFailure {
  secid: string
  stockName: string
  reason: string
}

export interface WatchlistNewsFeed {
  source: string | null
  generatedAt: string
  items: WatchlistNewsItem[]
  failures: WatchlistNewsFailure[]
  skipped: number
  perItem: number
  note: string | null
}

export type SaveNewsDigestPayload = Pick<
  WatchlistNewsItem,
  'market' | 'secid' | 'stockName' | 'title' | 'eventType' | 'publishedAt' | 'keyAmount' | 'url'
>

/** N-03 发现机会：候选池限定为调用者自己的数据 + 公共 A/H 对偶清单。 */
export interface DiscoveryCandidate {
  market: Market
  secid: string
  name: string
  inWatchlist: boolean
  reasons: string[]
  source: string | null
}

export interface DiscoveryView {
  theme: string
  candidates: DiscoveryCandidate[]
  poolSize: number
  universeNote: string
  suggestions: string[]
}

/** 阅读页拆分后的研报章节（保留原始二级标题顺序与名称）。 */
export interface ReportSection {
  key: string
  title: string
  body: string
}
/** N-04 帮助中心：直接来自服务端治理配置，帮助文案不硬编码这些数字。 */
export interface SystemLimits {
  valuationUnitPoints: number
  researchUnitPoints: number
  askDypPoints: number
  holdingHealthPoints?: number
  weeklyPointsLimit: number
  maxConcurrentBatches: number
  rateLimitPerMinute: number
  quoteRefreshLimit: number
  quoteRefreshWindowSeconds: number
  marketRefreshLimit: number
  marketRefreshWindowSeconds: number
  indexMinSamples: number
  engineVersion: string
}

/** N-02 市场观察：每段自带状态，源失败显式表达，不阻塞其余段。 */
export interface MarketSectionView<T> {
  /** OK / MISSING / DOWN / NO_SOURCE / INSUFFICIENT_SAMPLES */
  status: string
  stale: boolean
  asOf: string | null
  tradeDate: string | null
  source: string | null
  error: string | null
  data: T | null
}

export interface IndexQuoteView {
  code: string
  emSecid: string
  region: 'CN' | 'HK' | 'US' | string
  name: string
  currency: string
  last: number | null
  change: number | null
  changePct: number | null
  open: number | null
  high: number | null
  low: number | null
  prevClose: number | null
  turnover: number | null
  asOf: string | null
  error: string | null
}

export interface IndexValuationPoint {
  tradeDate: string
  close: number | null
  /** 源字段名 peg；语义未官方确认，不派生 PB。 */
  peg: number | null
}

export interface IndexValuationView {
  indexCode: string
  name: string
  window: string
  status: string
  current: number | null
  percentile: number | null
  sampleCount: number | null
  latestTradeDate: string | null
  series: IndexValuationPoint[]
  note: string | null
}

export interface MarketBreadthView {
  tradeDate: string | null
  total: number | null
  up: number | null
  down: number | null
  flat: number | null
  unknown: number | null
  limitUp: number | null
  limitDown: number | null
  upDownRatio: number | null
  method: string | null
  note: string | null
}

export interface MarketSectorRow {
  code: string
  name: string
  rank: number | null
  last: number | null
  changePct: number | null
  marketCap: number | null
  mainNetInflow: number | null
}

export interface MarketSectorView {
  tradeDate: string | null
  gainers: MarketSectorRow[]
  losers: MarketSectorRow[]
  inflows: MarketSectorRow[]
}

export interface MarketCoverageSource {
  section: string
  source: string | null
  status: string
  asOf: string | null
  tradeDate: string | null
  stale: boolean
  error: string | null
}

export interface MarketCoverageView {
  sources: MarketCoverageSource[]
  /** 没有免费源的指标：显式列出，绝不补零或估算。 */
  unavailable: string[]
}

export interface MarketOverviewView {
  generatedAt: string
  tradingSession: boolean
  indices: MarketSectionView<IndexQuoteView[]>
  external: MarketSectionView<IndexQuoteView[]>
  valuations: MarketSectionView<IndexValuationView[]>
  breadth: MarketSectionView<MarketBreadthView>
  sectors: MarketSectionView<MarketSectorView>
  coverage: MarketSectionView<MarketCoverageView>
}

export type FeedbackTargetType = 'VALUATION' | 'RESEARCH' | 'ASK_DYP'
export type FeedbackRating = 'UP' | 'DOWN'
export type FeedbackReasonTag = 'NUMBER_ERROR' | 'MISSING_CITATION' | 'OVER_CONSERVATIVE' | 'OTHER'

export interface FeedbackItem {
  id: number
  targetType: FeedbackTargetType
  targetId: string
  market: Market | null
  secid: string | null
  stockName: string | null
  rating: FeedbackRating
  reasonTag: FeedbackReasonTag | null
  comment: string | null
  promptSnippet: string | null
  status: string
  evalCaseId: number | null
  createdAt: string
  updatedAt: string
}

export interface FeedbackSummary {
  totalCount: number
  upCount: number
  downCount: number
  promotedCount: number
  items: FeedbackItem[]
}

export interface FeedbackEvalExport {
  dataset: string
  exportedAt: string
  count: number
  cases: Array<{
    market: Market
    secid: string
    stockName: string
    category: string
    targetType: FeedbackTargetType
    targetId: string
    reasonTag: FeedbackReasonTag | null
    comment: string | null
    promptSnippet: string | null
    status: string
    evalCaseId: number | null
  }>
}
