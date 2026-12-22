import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Fragment, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api } from '../api/client'
import type {
  KlineRange,
  Market,
  Stock,
  StockCandidate,
  StockUpsert,
  TrashStock,
  WatchlistSort,
} from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import { useCompanyDrawer } from '../components/CompanyDrawer'
import EmptyState from '../components/EmptyState'
import ErrorState from '../components/ErrorState'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import PriceLadderRuler from '../components/PriceLadderRuler'
import StatusPill from '../components/StatusPill'
import { useToast } from '../components/Toast'
import ValuationChart from '../components/ValuationChart'
import TagManagerModal, { TAG_PALETTE } from '../components/watchlist/TagManagerModal'
import { clearDraft, draftSlot, loadDraft, saveDraft, useUnsavedGuard } from '../lib/draft'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime, formatMoneyPrice, formatNumber, formatPct, formatPrice, formatSignedPct, trendClass } from '../lib/format'
import {
  WATCHLIST_SIGNAL_LABELS,
  countWatchlistSignals,
  normalizeWatchlistSignal,
  stockMatchesSignal,
  type WatchlistSignal,
} from '../lib/signals'
import {
  displayStockCode,
  klineRangeLabel,
  klineSourceLabel,
  normalizeStockSearchQuery,
  tickRuleLabel,
  toInternalSecid,
  uncertaintyLabel,
} from '../lib/stockCode'

const BUY_KEYS = ['buyPrice1', 'buyPrice2', 'buyPrice3', 'buyPrice4', 'buyPrice5'] as const
const SELL_KEYS = ['sellPrice1', 'sellPrice2', 'sellPrice3', 'sellPrice4', 'sellPrice5'] as const
const RANGES: KlineRange[] = ['1y', '3y', '5y']
const INCLUDED = 'quote,decision,ai'
/** 稳定的空数组：避免每次渲染新建引用导致图表重建、缩放被重置。 */
const NO_LEVELS: number[] = []

type ColumnKey = 'groups' | 'quote' | 'decision' | 'ruler' | 'space' | 'valuation'
type ColumnPreset = 'execution' | 'research' | 'custom'

const COLUMN_STORAGE_KEY = 'sb.watchlist.columns.v3'
const COLUMN_KEYS: ColumnKey[] = ['groups', 'quote', 'decision', 'ruler', 'space', 'valuation']
const COLUMN_LABELS: Record<ColumnKey, string> = {
  groups: '分组 / 标签',
  quote: '现价',
  decision: '决策',
  ruler: '水位标尺',
  space: '买卖空间',
  valuation: 'AI 估值',
}
const PRESET_COLUMNS: Record<Exclude<ColumnPreset, 'custom'>, ColumnKey[]> = {
  execution: ['quote', 'decision', 'ruler', 'space'],
  research: ['groups', 'quote', 'ruler', 'valuation'],
}
const PRESET_LABELS: Record<ColumnPreset, string> = {
  execution: '执行',
  research: '研究',
  custom: '自定义',
}
const PRESET_ALIASES: Record<string, ColumnPreset> = {
  execution: 'execution',
  exec: 'execution',
  执行: 'execution',
  research: 'research',
  研究: 'research',
  custom: 'custom',
  自定义: 'custom',
}

function isColumnKey(value: string): value is ColumnKey {
  return (COLUMN_KEYS as string[]).includes(value)
}

function readStoredColumns(): { preset: ColumnPreset; custom: ColumnKey[] } {
  try {
    const raw = localStorage.getItem(COLUMN_STORAGE_KEY)
    if (raw !== null) {
      const parsed = JSON.parse(raw) as { preset?: string; custom?: string[] }
      const preset = PRESET_ALIASES[parsed.preset ?? ''] ?? 'execution'
      const custom = (parsed.custom ?? []).filter(isColumnKey)
      if (custom.length > 0) {
        return { preset, custom }
      }
      return {
        preset,
        custom: preset === 'custom' ? PRESET_COLUMNS.execution : PRESET_COLUMNS[preset],
      }
    }
  } catch {
    // 本地存储损坏时回退到默认预设，不影响页面可用性
  }
  return { preset: 'execution', custom: PRESET_COLUMNS.execution }
}

function resolveInitialColumns(params: URLSearchParams): { preset: ColumnPreset; custom: ColumnKey[] } {
  const stored = readStoredColumns()
  const preset = PRESET_ALIASES[(params.get('cols') ?? '').trim()] ?? stored.preset
  const fromUrl = (params.get('ct') ?? '').split(',').map((item) => item.trim()).filter(isColumnKey)
  return { preset, custom: fromUrl.length > 0 ? fromUrl : stored.custom }
}

function visibleColumnsOf(state: { preset: ColumnPreset; custom: ColumnKey[] }): Set<ColumnKey> {
  return new Set(state.preset === 'custom' ? state.custom : PRESET_COLUMNS[state.preset])
}

const A_SECID_PATTERN = /^[012]\.\d{6}$/
const HK_SECID_PATTERN = /^116\.\d{5}$/
const CSV_HEADER = [
  'market',
  'secid',
  'name',
  'groupName',
  'buyLevelsCount',
  'sellLevelsCount',
  'buy1',
  'buy2',
  'buy3',
  'buy4',
  'buy5',
  'sell1',
  'sell2',
  'sell3',
  'sell4',
  'sell5',
] as const

interface ImportRow {
  line: number
  market: Market
  secid: string
  name: string
  groupName: string | null
  buyLevelsCount: number
  sellLevelsCount: number
  prices: Record<(typeof BUY_KEYS)[number] | (typeof SELL_KEYS)[number], number | null>
  action: 'create' | 'update'
  existingId: number | null
  payload: StockUpsert | null
  errors: string[]
}

function splitCsvLine(line: string): string[] {
  const cells: string[] = []
  let current = ''
  let quoted = false
  for (const char of line) {
    if (char === '"') {
      quoted = !quoted
      continue
    }
    if (char === ',' && !quoted) {
      cells.push(current)
      current = ''
      continue
    }
    current += char
  }
  cells.push(current)
  return cells.map((cell) => cell.trim())
}

function parsePositivePrice(raw: string): number | null {
  if (raw === '') {
    return null
  }
  const parsed = Number(raw)
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null
}

function parseCsv(text: string, stocks: Stock[]): ImportRow[] {
  const rows: ImportRow[] = []
  text.split(/\r?\n/).forEach((raw, index) => {
    if (raw.trim() === '') {
      return
    }
    const cells = splitCsvLine(raw)
    if ((cells[0] ?? '').toLowerCase() === 'market' || (cells[1] ?? '').toLowerCase() === 'secid') {
      return
    }
    const marketRaw = (cells[0] ?? '').trim().toUpperCase()
    const market: Market = marketRaw === 'A_SHARE' || marketRaw === 'A股' ? 'A_SHARE' : marketRaw === 'HK_STOCK' || marketRaw === '港股' ? 'HK_STOCK' : (marketRaw as Market)
    const rawCode = (cells[1] ?? '').trim()
    const secid = market === 'A_SHARE' || market === 'HK_STOCK' ? toInternalSecid(market, rawCode) : rawCode
    const name = (cells[2] ?? '').trim()
    const groupName = (cells[3] ?? '').trim()
    const buyLevelsCount = Number(cells[4] ?? '')
    const sellLevelsCount = Number(cells[5] ?? '')
    const errors: string[] = []

    if (market !== 'A_SHARE' && market !== 'HK_STOCK') {
      errors.push('市场仅支持 A_SHARE / HK_STOCK')
    } else if (market === 'A_SHARE' && !A_SECID_PATTERN.test(secid)) {
      errors.push('A 股代码需为 6 位数字（如 601318 / 300750）')
    } else if (market === 'HK_STOCK' && !HK_SECID_PATTERN.test(secid)) {
      errors.push('港股代码需为 5 位数字（如 00700）')
    }
    if (name === '') {
      errors.push('名称不能为空')
    }
    if (!Number.isInteger(buyLevelsCount) || buyLevelsCount < 1 || buyLevelsCount > 5) {
      errors.push('买入档数需为 1–5')
    }
    if (!Number.isInteger(sellLevelsCount) || sellLevelsCount < 1 || sellLevelsCount > 5) {
      errors.push('卖出档数需为 1–5')
    }

    const prices = {} as ImportRow['prices']
    ;[...BUY_KEYS, ...SELL_KEYS].forEach((key, position) => {
      const rawPrice = (cells[6 + position] ?? '').trim()
      const parsed = parsePositivePrice(rawPrice)
      if (rawPrice !== '' && parsed === null) {
        errors.push(`${key} 需为正数或留空`)
      }
      prices[key] = parsed
    })

    const firstBuy = prices.buyPrice1
    const firstSell = prices.sellPrice1
    if (firstBuy !== null && firstSell !== null && firstBuy >= firstSell) {
      errors.push('首档买价必须低于首档卖价')
    }

    const existing = stocks.find((stock) => stock.market === market && stock.secid === secid)
    const payload: StockUpsert | null = errors.length > 0
      ? null
      : {
          name,
          market,
          secid,
          groupName: groupName === '' ? null : groupName,
          buyLevelsCount,
          sellLevelsCount,
          ...prices,
        }

    rows.push({
      line: index + 1,
      market,
      secid,
      name,
      groupName: groupName === '' ? null : groupName,
      buyLevelsCount,
      sellLevelsCount,
      prices,
      action: existing === undefined ? 'create' : 'update',
      existingId: existing?.id ?? null,
      payload,
      errors,
    })
  })
  return rows
}

function toCsv(stocks: Stock[]): string {
  const lines = [CSV_HEADER.join(',')]
  for (const stock of stocks) {
    const cells = [
      stock.market,
      stock.secid,
      stock.name,
      stock.groupName ?? '',
      String(stock.buyLevelsCount),
      String(stock.sellLevelsCount),
      ...BUY_KEYS.map((key) => stock[key] === null ? '' : String(stock[key])),
      ...SELL_KEYS.map((key) => stock[key] === null ? '' : String(stock[key])),
    ]
    lines.push(cells.map((cell) => (cell.includes(',') ? `"${cell}"` : cell)).join(','))
  }
  return lines.join('\n')
}

function downloadCsv(filename: string, content: string): void {
  const blob = new Blob([`\uFEFF${content}`], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = url
  anchor.download = filename
  anchor.click()
  URL.revokeObjectURL(url)
}

function exportStamp(): string {
  return new Date().toLocaleString('sv-SE', { timeZone: 'Asia/Shanghai' }).replace(/[: ]/g, '-')
}

interface FormState {
  name: string
  market: Market
  secid: string
  groupName: string
  buyLevelsCount: number
  sellLevelsCount: number
  buyPrice1: string
  buyPrice2: string
  buyPrice3: string
  buyPrice4: string
  buyPrice5: string
  sellPrice1: string
  sellPrice2: string
  sellPrice3: string
  sellPrice4: string
  sellPrice5: string
}

function emptyForm(): FormState {
  return {
    name: '',
    market: 'A_SHARE',
    secid: '',
    groupName: '核心持仓',
    buyLevelsCount: 4,
    sellLevelsCount: 3,
    buyPrice1: '',
    buyPrice2: '',
    buyPrice3: '',
    buyPrice4: '',
    buyPrice5: '',
    sellPrice1: '',
    sellPrice2: '',
    sellPrice3: '',
    sellPrice4: '',
    sellPrice5: '',
  }
}

function toForm(stock: Stock): FormState {
  return {
    name: stock.name,
    market: stock.market,
    secid: displayStockCode(stock.secid),
    groupName: stock.groupName ?? '',
    buyLevelsCount: stock.buyLevelsCount,
    sellLevelsCount: stock.sellLevelsCount,
    buyPrice1: stock.buyPrice1 === null ? '' : String(stock.buyPrice1),
    buyPrice2: stock.buyPrice2 === null ? '' : String(stock.buyPrice2),
    buyPrice3: stock.buyPrice3 === null ? '' : String(stock.buyPrice3),
    buyPrice4: stock.buyPrice4 === null ? '' : String(stock.buyPrice4),
    buyPrice5: stock.buyPrice5 === null ? '' : String(stock.buyPrice5),
    sellPrice1: stock.sellPrice1 === null ? '' : String(stock.sellPrice1),
    sellPrice2: stock.sellPrice2 === null ? '' : String(stock.sellPrice2),
    sellPrice3: stock.sellPrice3 === null ? '' : String(stock.sellPrice3),
    sellPrice4: stock.sellPrice4 === null ? '' : String(stock.sellPrice4),
    sellPrice5: stock.sellPrice5 === null ? '' : String(stock.sellPrice5),
  }
}

function parseHistorySnap(raw: unknown): {
  buyCount: number | null
  sellCount: number | null
  buy: (number | null)[]
  sell: (number | null)[]
} | null {
  if (typeof raw !== 'object' || raw === null) {
    return null
  }
  const obj = raw as Record<string, unknown>
  const toNumArray = (list: unknown): (number | null)[] => {
    if (!Array.isArray(list)) {
      return [null, null, null, null, null]
    }
    return [0, 1, 2, 3, 4].map((i) => {
      const val = list[i]
      if (val === null || val === undefined || val === '') {
        return null
      }
      const n = Number(val)
      return Number.isFinite(n) ? n : null
    })
  }
  return {
    buyCount: typeof obj.buyLevelsCount === 'number' ? obj.buyLevelsCount : null,
    sellCount: typeof obj.sellLevelsCount === 'number' ? obj.sellLevelsCount : null,
    buy: toNumArray(obj.buy),
    sell: toNumArray(obj.sell),
  }
}

function summarizeHistorySnapshot(snapshot: Record<string, unknown>): string[] {
  const before = parseHistorySnap(snapshot.before)
  const after = parseHistorySnap(snapshot.after)
  if (after === null) {
    return []
  }
  const fmt = (value: number | null) => (value === null ? EMPTY : formatNumber(value))
  if (before === null || (before.buyCount === 0 && before.sellCount === 0)) {
    const filledBuy = after.buy
      .slice(0, after.buyCount ?? 5)
      .map((val, i) => (val === null ? null : `B${i + 1}:${fmt(val)}`))
      .filter((x): x is string => x !== null)
    const filledSell = after.sell
      .slice(0, after.sellCount ?? 5)
      .map((val, i) => (val === null ? null : `S${i + 1}:${fmt(val)}`))
      .filter((x): x is string => x !== null)
    return [
      `初始创建（买${after.buyCount ?? EMPTY}/卖${after.sellCount ?? EMPTY}）`,
      ...filledBuy,
      ...filledSell,
    ]
  }
  const chips: string[] = []
  if (before.buyCount !== after.buyCount || before.sellCount !== after.sellCount) {
    chips.push(
      `启用档数 买${before.buyCount ?? EMPTY}/卖${before.sellCount ?? EMPTY} → 买${after.buyCount ?? EMPTY}/卖${after.sellCount ?? EMPTY}`,
    )
  }
  for (let i = 0; i < 5; i++) {
    if (before.buy[i] !== after.buy[i]) {
      chips.push(`B${i + 1}: ${fmt(before.buy[i])} → ${fmt(after.buy[i])}`)
    }
  }
  for (let i = 0; i < 5; i++) {
    if (before.sell[i] !== after.sell[i]) {
      chips.push(`S${i + 1}: ${fmt(before.sell[i])} → ${fmt(after.sell[i])}`)
    }
  }
  return chips.length === 0 ? ['无价位差异'] : chips
}

function parsePrice(value: string): number | null {
  if (value.trim() === '') {
    return null
  }
  const parsed = Number(value)
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null
}

interface EditorDraft {
  form: FormState
  tagIds: number[]
}

function editorDraftKey(stock: Stock | null): string {
  return draftSlot('watchlist-stock', stock === null ? 'new' : stock.id)
}

/** 草稿可能来自旧版本结构：字段不全时按「无草稿」处理，绝不让脏数据盖住表单。 */
function isEditorDraft(value: unknown): value is EditorDraft {
  if (typeof value !== 'object' || value === null) {
    return false
  }
  const draft = value as Partial<EditorDraft>
  return (
    typeof draft.form === 'object' &&
    draft.form !== null &&
    typeof draft.form.name === 'string' &&
    typeof draft.form.market === 'string' &&
    Array.isArray(draft.tagIds)
  )
}

function toPayload(form: FormState): StockUpsert {
  return {
    name: form.name.trim(),
    market: form.market,
    secid: toInternalSecid(form.market, form.secid),
    groupName: form.groupName.trim() || null,
    buyLevelsCount: form.buyLevelsCount,
    sellLevelsCount: form.sellLevelsCount,
    buyPrice1: parsePrice(form.buyPrice1),
    buyPrice2: parsePrice(form.buyPrice2),
    buyPrice3: parsePrice(form.buyPrice3),
    buyPrice4: parsePrice(form.buyPrice4),
    buyPrice5: parsePrice(form.buyPrice5),
    sellPrice1: parsePrice(form.sellPrice1),
    sellPrice2: parsePrice(form.sellPrice2),
    sellPrice3: parsePrice(form.sellPrice3),
    sellPrice4: parsePrice(form.sellPrice4),
    sellPrice5: parsePrice(form.sellPrice5),
  }
}

/** Chinese market convention: red = up, green = down. */

function decisionTone(zone: string | undefined): string {
  switch (zone) {
    case 'BUY_TRIGGERED':
      return 'bg-emerald-500/15 text-emerald-300 ring-emerald-500/30'
    case 'SELL_TRIGGERED':
      return 'bg-red-500/15 text-red-300 ring-red-500/30'
    case 'WAITING':
      return 'bg-slate-500/15 text-slate-300 ring-slate-500/30'
    case 'INVALID':
      return 'bg-amber-500/15 text-amber-300 ring-amber-500/30'
    default:
      return 'bg-slate-600/20 text-slate-400 ring-slate-600/40'
  }
}

function spaceTone(tone: string | null | undefined): string {
  switch (tone) {
    case 'low':
      return 'bg-amber-500/15 text-amber-300'
    case 'normal':
      return 'bg-sky-500/15 text-sky-300'
    case 'ample':
      return 'bg-emerald-500/15 text-emerald-300'
    case 'check':
      return 'bg-red-500/15 text-red-300'
    default:
      return 'bg-slate-600/20 text-slate-400'
  }
}

function marketLabel(market: Market): string {
  return market === 'A_SHARE' ? 'A 股' : '港股'
}

interface CompareMetric {
  key: string
  label: string
  render: (stock: Stock) => ReactNode
}

const COMPARE_METRICS: CompareMetric[] = [
  {
    key: 'quote',
    label: '现价',
    render: (stock) =>
      stock.quote?.last == null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <div>
          <div className="font-mono text-slate-100">{formatNumber(stock.quote.last)}</div>
          <div className={trendClass(stock.quote.changePct)}>{formatSignedPct(stock.quote.changePct)}</div>
        </div>
      ),
  },
  {
    key: 'decision',
    label: '决策',
    render: (stock) =>
      stock.decision === null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <span className={`pill ring-1 ${decisionTone(stock.decision.zone)}`}>{stock.decision.label}</span>
      ),
  },
  {
    key: 'next',
    label: '下一档',
    render: (stock) =>
      stock.decision?.nextPrice == null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <span>
          {stock.decision.nextType === 'sell' ? '卖出' : '买入'}
          {stock.decision.nextTier ?? ''} · {formatNumber(stock.decision.nextPrice)}
          <span className="ml-1 text-slate-500">{formatSignedPct(stock.decision.distancePct)}</span>
        </span>
      ),
  },
  {
    key: 'space',
    label: '买卖空间',
    render: (stock) =>
      stock.tradingSpace?.value == null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <span>
          <span className={`pill ${spaceTone(stock.tradingSpace.tone)}`}>{formatPct(stock.tradingSpace.value)}</span>
          <span className="ml-1 text-[11px] text-slate-500">{stock.tradingSpace.label ?? EMPTY}</span>
        </span>
      ),
  },
  {
    key: 'gap',
    label: 'AI 折溢价',
    render: (stock) =>
      stock.aiGapPct == null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <span className={trendClass(stock.aiGapPct)}>
          {formatSignedPct(stock.aiGapPct)}
        </span>
      ),
  },
  {
    key: 'weighted',
    label: 'AI 加权现值',
    render: (stock) =>
      stock.latestValuation == null ? (
        <span className="text-slate-600">{EMPTY}</span>
      ) : (
        <span className="font-mono text-slate-100">
          {stock.latestValuation.currency} {formatNumber(stock.latestValuation.weightedValue)}
        </span>
      ),
  },
  {
    key: 'uncertainty',
    label: '不确定性',
    render: (stock) => <span>{uncertaintyLabel(stock.latestValuation?.uncertainty)}</span>,
  },
  {
    key: 'valuationAt',
    label: '估值时间',
    render: (stock) => <span className="font-mono text-[11px]">{formatDateTime(stock.latestValuation?.createdAt ?? null)}</span>,
  },
]

export default function WatchlistPage() {
  const confirm = useConfirm()
  const toast = useToast()
  const { openCompany } = useCompanyDrawer()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()

  const groupId = searchParams.get('groupId') === null ? null : Number(searchParams.get('groupId'))
  const tagId = searchParams.get('tagId') === null ? null : Number(searchParams.get('tagId'))
  const sortParam = searchParams.get('sort') as WatchlistSort | null
  const keyword = searchParams.get('q') ?? ''
  const signalParam = normalizeWatchlistSignal(searchParams.get('signal'))
  const rawMarket = searchParams.get('market')
  const marketParam: Market | null =
    rawMarket === 'A_SHARE' || rawMarket === 'HK_STOCK' ? rawMarket : null

  const [keywordDraft, setKeywordDraft] = useState(keyword)
  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<Stock | null>(null)
  const [form, setForm] = useState<FormState>(emptyForm())
  const [formTagIds, setFormTagIds] = useState<number[]>([])
  const [error, setError] = useState<string | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [historyFor, setHistoryFor] = useState<Stock | null>(null)
  const [trashOpen, setTrashOpen] = useState(false)
  const [range, setRange] = useState<KlineRange>('1y')
  const [resolveQuery, setResolveQuery] = useState('')
  const [resolveResults, setResolveResults] = useState<StockCandidate[]>([])
  const [resolveError, setResolveError] = useState<string | null>(null)
  const [resolving, setResolving] = useState(false)
  const [selectedIds, setSelectedIds] = useState<Set<number>>(new Set())
  const [columnState, setColumnState] = useState(() => resolveInitialColumns(searchParams))
  const [expandedId, setExpandedId] = useState<number | null>(null)
  const [compareOpen, setCompareOpen] = useState(false)
  const [exportOpen, setExportOpen] = useState(false)
  const [importOpen, setImportOpen] = useState(false)
  const [importText, setImportText] = useState('')
  const [importRows, setImportRows] = useState<ImportRow[]>([])
  const [tagManagerOpen, setTagManagerOpen] = useState(false)
  const [quickTagName, setQuickTagName] = useState('')
  const [draftSavedAt, setDraftSavedAt] = useState<string | null>(null)
  /** 打开编辑器时的原始内容：用来判断「是否有未保存改动」，也是草稿比对基准。 */
  const editorBaseline = useRef('')
  const currentDraftKey = editorDraftKey(editing)
  const editorSnapshot = useMemo(
    () => JSON.stringify({ form, tagIds: formTagIds }),
    [form, formTagIds],
  )
  const editorDirty = editorOpen && editorSnapshot !== editorBaseline.current

  useUnsavedGuard(editorDirty)

  useEffect(() => {
    if (!editorOpen) {
      return
    }
    if (editorSnapshot === editorBaseline.current) {
      clearDraft(currentDraftKey)
      return
    }
    saveDraft<EditorDraft>(currentDraftKey, { form, tagIds: formTagIds })
  }, [editorOpen, currentDraftKey, editorSnapshot, form, formTagIds])

  const visibleColumns = useMemo(() => visibleColumnsOf(columnState), [columnState])

  useEffect(() => {
    setKeywordDraft(normalizeStockSearchQuery(keyword))
  }, [keyword])

  const stockIdParam = searchParams.get('stockId')
  useEffect(() => {
    if (stockIdParam === null) {
      return
    }
    const id = Number(stockIdParam)
    if (Number.isInteger(id) && id > 0) {
      setSelectedId(id)
    }
  }, [stockIdParam])

  const setParam = (key: string, value: string | null) => {
    const next = new URLSearchParams(searchParams)
    if (value === null || value === '') {
      next.delete(key)
    } else {
      next.set(key, value)
    }
    setSearchParams(next, { replace: true })
  }

  const clearFilters = () => {
    const next = new URLSearchParams(searchParams)
    next.delete('groupId')
    next.delete('tagId')
    next.delete('q')
    next.delete('sort')
    next.delete('signal')
    next.delete('market')
    setSearchParams(next, { replace: true })
  }

  const groupsQuery = useQuery({ queryKey: ['groups'], queryFn: api.groups.list })
  const tagsQuery = useQuery({ queryKey: ['tags'], queryFn: api.tags.list })
  const stocksQuery = useQuery({
    queryKey: ['stocks', INCLUDED, groupId, tagId, keyword, sortParam],
    queryFn: () =>
      api.stocks.list({
        include: INCLUDED,
        groupId,
        tagId,
        q: keyword || null,
        sort: sortParam,
      }),
  })
  const allStocks = stocksQuery.data ?? []
  const signalCounts = useMemo(() => countWatchlistSignals(allStocks), [allStocks])
  const stocks = useMemo(
    () =>
      allStocks.filter((stock) => {
        if (signalParam !== 'ALL' && !stockMatchesSignal(stock, signalParam)) {
          return false
        }
        if (marketParam !== null && stock.market !== marketParam) {
          return false
        }
        return true
      }),
    [allStocks, signalParam, marketParam],
  )
  const selected = stocks.find((stock) => stock.id === selectedId) ?? stocks[0] ?? null

  // 公司上下文抽屉的快捷跳转：panel=levels 展开档位行，panel=kline 滚到 K 线卡片。
  const panelParam = searchParams.get('panel')
  useEffect(() => {
    if (panelParam !== 'levels' || stockIdParam === null) {
      return
    }
    const id = Number(stockIdParam)
    if (Number.isInteger(id) && id > 0) {
      setExpandedId(id)
    }
  }, [panelParam, stockIdParam])

  useEffect(() => {
    if (panelParam !== 'kline' || selected?.id === undefined) {
      return
    }
    const element = document.getElementById('watchlist-kline')
    if (element !== null) {
      element.scrollIntoView({ behavior: 'smooth', block: 'start' })
    }
  }, [panelParam, selected?.id])

  const applyColumns = (next: { preset: ColumnPreset; custom: ColumnKey[] }) => {
    setColumnState(next)
    try {
      localStorage.setItem(COLUMN_STORAGE_KEY, JSON.stringify(next))
    } catch {
      // 本地存储不可用时仍保持当前会话内的列预设
    }
    const params = new URLSearchParams(searchParams)
    params.set('cols', next.preset)
    if (next.preset === 'custom') {
      params.set('ct', next.custom.join(','))
    } else {
      params.delete('ct')
    }
    setSearchParams(params, { replace: true })
  }

  const toggleColumn = (key: ColumnKey) => {
    const custom = columnState.preset === 'custom' ? columnState.custom : [...visibleColumns]
    const next = custom.includes(key) ? custom.filter((item) => item !== key) : [...custom, key]
    if (next.length === 0) {
      toast.error('至少保留一列，否则无法查看列表')
      return
    }
    applyColumns({ preset: 'custom', custom: COLUMN_KEYS.filter((item) => next.includes(item)) })
  }

  const trashQuery = useQuery({
    queryKey: ['stocks-trash'],
    queryFn: api.stocks.trash,
    enabled: trashOpen,
  })

  const klineQuery = useQuery({
    queryKey: ['kline', selected?.market, selected?.secid, range],
    queryFn: () => api.quotes.kline(selected!.market, selected!.secid, range),
    enabled: selected !== null,
  })
  const kline = klineQuery.data ?? null

  const valuationsQuery = useQuery({
    queryKey: ['valuations', selected?.market, selected?.secid],
    queryFn: () => api.valuations.list(selected!.market, selected!.secid),
    enabled: selected !== null,
  })
  const latestValuation = valuationsQuery.data?.[0] ?? null

  const historyQuery = useQuery({
    queryKey: ['stock-history', historyFor?.id],
    queryFn: () => api.stocks.history(historyFor!.id),
    enabled: historyFor !== null,
  })

  const invalidate = () => {
    void queryClient.invalidateQueries({ queryKey: ['stocks'] })
    void queryClient.invalidateQueries({ queryKey: ['stocks-trash'] })
    void queryClient.invalidateQueries({ queryKey: ['stock-history'] })
    void queryClient.invalidateQueries({ queryKey: ['groups'] })
    void queryClient.invalidateQueries({ queryKey: ['tags'] })
    void queryClient.invalidateQueries({ queryKey: ['kline'] })
  }

  const validateTierForm = (targetForm: typeof form): string | null => {
    const parseOpt = (raw: string): { valid: boolean; value: number | null } => {
      const trimmed = raw.trim()
      if (!trimmed) return { valid: true, value: null }
      const num = Number(trimmed)
      if (!Number.isFinite(num) || num <= 0) return { valid: false, value: null }
      return { valid: true, value: num }
    }
    const checkSide = (keys: readonly (keyof typeof form)[], count: number, side: 'buy' | 'sell'): { err: string | null; first: number | null } => {
      const label = side === 'buy' ? '买' : '卖'
      let seenEmpty = false
      let prev: number | null = null
      let first: number | null = null
      for (let i = 0; i < count; i += 1) {
        const res = parseOpt(String(targetForm[keys[i]] ?? ''))
        if (!res.valid) return { err: `${label}${i + 1}价必须为大于 0 的数字`, first }
        if (res.value === null) {
          seenEmpty = true
          continue
        }
        if (seenEmpty) return { err: `启用的${label}价请从第 1 档连续填写，${label}${i + 1}档前不能留空`, first }
        if (prev !== null) {
          if (side === 'buy' && !(prev > res.value)) return { err: `买${i}价必须高于买${i + 1}价`, first }
          if (side === 'sell' && !(prev < res.value)) return { err: `卖${i}价必须低于卖${i + 1}价`, first }
        }
        if (i === 0) first = res.value
        prev = res.value
      }
      return { err: null, first }
    }
    const buyRes = checkSide(BUY_KEYS, targetForm.buyLevelsCount, 'buy')
    if (buyRes.err) return buyRes.err
    const sellRes = checkSide(SELL_KEYS, targetForm.sellLevelsCount, 'sell')
    if (sellRes.err) return sellRes.err
    if (buyRes.first !== null && sellRes.first !== null && !(buyRes.first < sellRes.first)) {
      return '买1价必须小于卖1价'
    }
    return null
  }

  // 行情刷新走后端手动刷新接口：上游故障仍返回 200（sourceHealth），
  // 但超过 3 次/10 秒会触发真实 429，用于演示限流错误态。
  const refreshQuotesMutation = useMutation({
    mutationFn: () => api.quotes.refresh(),
    onSuccess: (result) => {
      const priced = result.items.filter((item) => item.last !== null).length
      if (result.sourceHealth === 'OK') {
        toast.success(`行情已刷新：${priced}/${result.items.length} 只（${result.asOf ? formatDateTime(result.asOf) : '时点缺失'}）`)
      } else {
        toast.info(`行情刷新完成，上游状态 ${result.sourceHealth}；缺失价格显示「—」，不补零`)
      }
      invalidate()
    },
    onError: (err) => toast.error(errorText(err, '行情刷新失败')),
  })

  const createQuickTagMutation = useMutation({
    mutationFn: (name: string) =>
      api.tags.create(
        name,
        TAG_PALETTE[(tagsQuery.data?.length ?? 0) % TAG_PALETTE.length],
        tagsQuery.data?.length ?? 0,
      ),
    onSuccess: (created) => {
      setQuickTagName('')
      setFormTagIds((current) => (current.includes(created.id) ? current : [...current, created.id]))
      toast.success(`已创建并选中标签 #${created.name}`)
      void queryClient.invalidateQueries({ queryKey: ['tags'] })
    },
    onError: (err) => toast.error(errorText(err, '创建标签失败')),
  })

  const saveMutation = useMutation({
    mutationFn: async (payload: StockUpsert) => {
      const saved = editing === null
        ? await api.stocks.create(payload)
        : await api.stocks.update(editing.id, payload)
      await api.tags.setStockTags(saved.id, formTagIds)
      return saved
    },
    onSuccess: () => {
      invalidate()
      clearDraft(editorDraftKey(editing))
      setDraftSavedAt(null)
      setEditorOpen(false)
      setEditing(null)
      setError(null)
    },
    onError: (err) => setError(errorText(err, '保存失败')),
    onSettled: invalidate,
  })

  const deleteMutation = useMutation({
    mutationFn: (id: number) => api.stocks.remove(id),
    onSuccess: () => {
      invalidate()
      setNotice('已移入回收站，可在回收站中恢复或彻底删除。')
    },
    onError: (err) => setError(errorText(err, '删除失败')),
  })

  const requestDelete = async (stock: Stock) => {
    const ok = await confirm({
      title: `删除「${stock.name}」自选？`,
      description: '该标的会从自选与决策列表移除，当前启用的买卖档位不再参与「买卖空间」计算。',
      consequences: [
        '标的移入回收站，可在回收站一键恢复，档位与配置历史一并保留',
        '在回收站再次「彻底删除」后不可恢复',
        '历史 AI 估值成果仍保留在成果库，不会被删除',
      ],
      confirmText: '移入回收站',
      danger: true,
    })
    if (!ok) {
      return
    }
    deleteMutation.mutate(stock.id)
  }

  const restoreMutation = useMutation({
    mutationFn: ({ id, historyId }: { id: number; historyId: number }) => api.stocks.restore(id, historyId),
    onSuccess: () => {
      invalidate()
      setHistoryFor(null)
    },
    onError: (err) => setError(errorText(err, '还原失败')),
  })

  const restoreTrashMutation = useMutation({
    mutationFn: (id: number) => api.stocks.restoreTrash(id),
    onSuccess: invalidate,
    onError: (err) => setError(errorText(err, '恢复失败（可能已有活跃自选）')),
  })

  const purgeMutation = useMutation({
    mutationFn: (id: number) => api.stocks.purge(id),
    onSuccess: invalidate,
    onError: (err) => setError(errorText(err, '彻底删除失败')),
  })

  const importMutation = useMutation({
    mutationFn: async (rows: ImportRow[]) => {
      const result = { created: 0, updated: 0, failed: [] as string[] }
      for (const row of rows) {
        if (row.payload === null) {
          result.failed.push(`第 ${row.line} 行：${row.errors.join('；')}`)
          continue
        }
        try {
          if (row.action === 'update' && row.existingId !== null) {
            await api.stocks.update(row.existingId, row.payload)
            result.updated += 1
          } else {
            await api.stocks.create(row.payload)
            result.created += 1
          }
        } catch (err) {
          result.failed.push(`第 ${row.line} 行：${errorText(err, '写入失败')}`)
        }
      }
      return result
    },
    onSuccess: (result) => {
      invalidate()
      if (result.created + result.updated > 0) {
        toast.success(`导入完成：新增 ${result.created} 只、更新 ${result.updated} 只`)
      }
      if (result.failed.length > 0) {
        toast.error(`${result.failed.length} 行未导入：${result.failed[0]}${result.failed.length > 1 ? ' 等' : ''}`)
      }
      if (result.failed.length === 0) {
        setImportOpen(false)
        setImportText('')
        setImportRows([])
      }
    },
    onError: (err) => toast.error(errorText(err, '导入失败')),
  })

  const openValuationFor = (ids: number[]) => {
    if (ids.length === 0) {
      toast.error('请先选择至少一只标的')
      return
    }
    navigate(`/valuation?stocks=${ids.join(',')}`)
  }

  /** 打开编辑器时优先恢复同一标的的会话内草稿；草稿与原始内容相同则直接丢弃。 */
  const restoreEditorDraft = (stock: Stock | null, base: EditorDraft) => {
    const key = editorDraftKey(stock)
    editorBaseline.current = JSON.stringify(base)
    const stored = loadDraft<EditorDraft>(key)
    if (stored === null || !isEditorDraft(stored.data) || JSON.stringify(stored.data) === editorBaseline.current) {
      if (stored !== null) {
        clearDraft(key)
      }
      setForm(base.form)
      setFormTagIds(base.tagIds)
      setDraftSavedAt(null)
      return
    }
    setForm(stored.data.form)
    setFormTagIds(stored.data.tagIds)
    setDraftSavedAt(stored.savedAt)
  }

  const openCreate = () => {
    setEditing(null)
    restoreEditorDraft(null, { form: emptyForm(), tagIds: [] })
    setError(null)
    setResolveQuery('')
    setResolveResults([])
    setResolveError(null)
    setEditorOpen(true)
  }

  const openEdit = (stock: Stock) => {
    setEditing(stock)
    restoreEditorDraft(stock, { form: toForm(stock), tagIds: stock.tags.map((tag) => tag.id) })
    setError(null)
    setResolveResults([])
    setResolveError(null)
    setEditorOpen(true)
  }

  /** 关闭编辑器：有未保存改动先确认，确认后草稿保留在会话里，重开即可继续。 */
  const closeEditor = async () => {
    if (editorSnapshot !== editorBaseline.current) {
      const keep = await confirm({
        title: '关闭编辑器并保留草稿？',
        description:
          '已填写的内容会暂存在当前标签页会话，再次打开同一标的的编辑器会自动恢复；关闭标签页后草稿丢弃。',
        confirmText: '关闭并保留草稿',
        cancelText: '继续编辑',
      })
      if (!keep) {
        return
      }
    }
    setEditorOpen(false)
  }

  const discardEditorDraft = async () => {
    const ok = await confirm({
      title: '清空本次草稿？',
      description: '编辑器将回到打开时的内容，本次会话草稿会删除且不可恢复。',
      confirmText: '清空草稿',
      danger: true,
    })
    if (!ok) {
      return
    }
    clearDraft(currentDraftKey)
    if (editing === null) {
      setForm(emptyForm())
      setFormTagIds([])
    } else {
      setForm(toForm(editing))
      setFormTagIds(editing.tags.map((tag) => tag.id))
    }
    setDraftSavedAt(null)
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

  const applyCandidate = (candidate: StockCandidate) => {
    setForm((current) => ({
      ...current,
      name: candidate.name,
      market: candidate.market,
      secid: displayStockCode(candidate.secid),
    }))
    setResolveResults([])
    setResolveError(null)
  }

  const updatePrice = (key: keyof FormState, value: string) => {
    setError(null)
    setForm((current) => ({ ...current, [key]: value }))
  }

  const toggleSelect = (id: number) => {
    if (selectedIds.has(id)) {
      const next = new Set(selectedIds)
      next.delete(id)
      setSelectedIds(next)
      return
    }
    if (selectedIds.size >= 5) {
      toast.error('最多同时比较 5 只，请先取消其他勾选')
      return
    }
    const next = new Set(selectedIds)
    next.add(id)
    setSelectedIds(next)
  }

  const allSelected = stocks.length > 0 && stocks.every((stock) => selectedIds.has(stock.id))
  const selectedCount = stocks.filter((stock) => selectedIds.has(stock.id)).length
  const compareStocks = useMemo(
    () => stocks.filter((stock) => selectedIds.has(stock.id)),
    [stocks, selectedIds],
  )

  const toggleAll = () => {
    if (allSelected) {
      setSelectedIds(new Set())
      return
    }
    if (stocks.length > 5) {
      toast.info('多选比较上限 5 只，已选择前 5 只')
      setSelectedIds(new Set(stocks.slice(0, 5).map((stock) => stock.id)))
      return
    }
    setSelectedIds(new Set(stocks.map((stock) => stock.id)))
  }

  const enabledBuy = useMemo(
    () => BUY_KEYS.slice(0, form.buyLevelsCount),
    [form.buyLevelsCount],
  )
  const enabledSell = useMemo(
    () => SELL_KEYS.slice(0, form.sellLevelsCount),
    [form.sellLevelsCount],
  )

  return (
    <div className="space-y-6">
      <PageHeader
        title="自选与计划"
        subtitle="A 股与港股实体严格分离；减少启用档数时末端价格自动休眠不擦除，随时查看现价相对买卖档位的水位。"
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              className="btn-ghost"
              disabled={refreshQuotesMutation.isPending || allStocks.length === 0}
              onClick={() => refreshQuotesMutation.mutate()}
              title="手动刷新自选行情：每用户 3 次 / 10 秒，超过会返回 429"
            >
              {refreshQuotesMutation.isPending ? '刷新中…' : '刷新行情'}
            </button>
            <button type="button" className="btn-ghost" onClick={() => setTrashOpen(true)}>
              回收站
            </button>
            <button type="button" className="btn-primary" onClick={openCreate}>
              + 新增自选标的
            </button>
          </div>
        }
      />

      {/* 顶部 4 格可点击决策信号筛选条 */}
      <section className="grid grid-cols-2 gap-2.5 lg:grid-cols-4">
        {(
          [
            { code: 'ALL' as WatchlistSignal, label: '全部标的', count: signalCounts.all, tone: 'text-fg' },
            { code: 'BUY_HIT' as WatchlistSignal, label: '触及买档', count: signalCounts.buyHit, tone: 'text-down' },
            { code: 'SELL_HIT' as WatchlistSignal, label: '触及卖档', count: signalCounts.sellHit, tone: 'text-up' },
            { code: 'NEAR' as WatchlistSignal, label: '接近触发', count: signalCounts.near, tone: 'text-warning' },
          ]
        ).map((item) => {
          const active = signalParam === item.code
          return (
            <button
              key={item.code}
              type="button"
              onClick={() => setParam('signal', item.code === 'ALL' ? null : item.code)}
              className={`card px-3.5 py-2.5 text-left transition hover:border-ai/40 ${
                active ? 'border-primary bg-surface' : ''
              }`}
            >
              <div className="text-xs text-fg-muted">{item.label}</div>
              <div className={`num mt-0.5 text-xl font-bold ${item.tone}`}>
                {stocksQuery.isLoading ? '—' : item.count}
              </div>
            </button>
          )
        })}
      </section>

      {error !== null && (
        <div className="rounded-xl border border-red-500/30 bg-red-500/10 px-4 py-2 text-sm text-red-300">
          {error}
        </div>
      )}
      {notice !== null && (
        <div className="flex items-center justify-between rounded-xl border border-emerald-500/30 bg-emerald-500/10 px-4 py-2 text-sm text-emerald-200">
          <span>{notice}</span>
          <button className="text-xs text-emerald-300/80 hover:text-white" onClick={() => setNotice(null)}>
            关闭
          </button>
        </div>
      )}

      <section className="card">
        <div className="flex flex-wrap items-end gap-3">
          <div className="min-w-[240px] flex-1">
            <label className="label">关键词</label>
            <div className="flex gap-2">
              <input
                className="input min-w-0 flex-1"
                value={keywordDraft}
                placeholder="输入名称或股票代码，如 中国平安 / 601318 / 00700"
                onChange={(event) => setKeywordDraft(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter') {
                    event.preventDefault()
                    const normalized = normalizeStockSearchQuery(keywordDraft)
                    setParam('q', normalized || null)
                  }
                }}
              />
              <button
                type="button"
                className="btn-primary shrink-0 whitespace-nowrap"
                onClick={() => setParam('q', normalizeStockSearchQuery(keywordDraft) || null)}
              >
                搜索
              </button>
            </div>
          </div>
          <div className="w-40">
            <label className="label">分组</label>
            <select
              className="input"
              value={groupId === null ? '' : String(groupId)}
              onChange={(event) => setParam('groupId', event.target.value || null)}
            >
              <option value="">全部分组</option>
              {(groupsQuery.data ?? []).map((group) => (
                <option key={group.id} value={group.id}>
                  {group.name}（{group.memberCount}）
                </option>
              ))}
            </select>
          </div>
          <div className="w-40">
            <label className="label">标签</label>
            <select
              className="input"
              value={tagId === null ? '' : String(tagId)}
              onChange={(event) => setParam('tagId', event.target.value || null)}
            >
              <option value="">全部标签</option>
              {(tagsQuery.data ?? []).map((tag) => (
                <option key={tag.id} value={tag.id}>
                  {tag.name}（{tag.usageCount}）
                </option>
              ))}
            </select>
          </div>
          <div className="w-40">
            <label className="label">排序</label>
            <select
              className="input"
              value={sortParam ?? ''}
              onChange={(event) => setParam('sort', event.target.value || null)}
            >
              <option value="">默认顺序</option>
              <option value="decision">决策优先</option>
              <option value="name">名称</option>
              <option value="updated">最近更新</option>
            </select>
          </div>
          <button type="button" className="btn-ghost shrink-0 whitespace-nowrap" onClick={clearFilters}>
            清除筛选
          </button>
        </div>

        {(tagsQuery.data ?? []).length > 0 && (
          <div className="mt-3 flex flex-wrap items-center gap-1.5 text-xs">
            <span className="text-fg-muted">快捷标签：</span>
            {(tagsQuery.data ?? []).map((tag) => {
              const active = tagId === tag.id
              const color = tag.color ?? '#64748b'
              return (
                <button
                  key={`chip-${tag.id}`}
                  type="button"
                  onClick={() => setParam('tagId', active ? null : String(tag.id))}
                  className={`rounded-full border px-2.5 py-0.5 transition ${
                    active
                      ? 'border-ai-border bg-ai-bg font-semibold text-ai'
                      : 'border-line bg-surface text-fg-muted hover:text-fg'
                  }`}
                >
                  <span
                    aria-hidden="true"
                    className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full align-middle"
                    style={{ backgroundColor: color }}
                  />
                  #{tag.name}
                  <span className="num ml-1 opacity-70">{tag.usageCount}</span>
                </button>
              )
            })}
            <button
              type="button"
              onClick={() => setTagManagerOpen(true)}
              className="ml-1 text-xs font-medium text-ai hover:underline"
            >
              + 管理标签
            </button>
          </div>
        )}

        <div className="mt-4 flex flex-wrap items-center justify-between gap-3 border-t border-line pt-3">
          <div className="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
            <span>
              共 <span className="num font-semibold text-fg">{stocks.length}</span> 只
            </span>
            <div className="inline-flex overflow-hidden rounded-lg border border-line">
              {([
                [null, '全部'],
                ['A_SHARE', 'A股'],
                ['HK_STOCK', '港股'],
              ] as const).map(([code, label]) => (
                <button
                  key={label}
                  type="button"
                  onClick={() => setParam('market', code)}
                  className={`px-2.5 py-1 text-xs font-medium transition ${
                    marketParam === code
                      ? 'bg-selected text-fg'
                      : 'bg-panel text-fg-muted hover:text-fg'
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
            {signalParam !== 'ALL' && (
              <button
                type="button"
                onClick={() => setParam('signal', null)}
                className="inline-flex items-center gap-1 rounded-full border border-ai-border bg-ai-bg px-2.5 py-0.5 text-xs font-medium text-ai hover:opacity-80"
                title="点击清除信号筛选"
              >
                信号：{WATCHLIST_SIGNAL_LABELS[signalParam]} ×
              </button>
            )}
            {stocksQuery.isFetching && <span className="text-fg-muted">刷新中…</span>}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-xs text-fg-muted">视图：</span>
            <div className="inline-flex overflow-hidden rounded-lg border border-line">
              {(Object.keys(PRESET_LABELS) as ColumnPreset[]).map((preset) => (
                <button
                  key={preset}
                  type="button"
                  className={`px-2.5 py-1 text-xs font-medium transition ${
                    columnState.preset === preset
                      ? 'bg-selected text-fg'
                      : 'bg-panel text-fg-muted hover:text-fg'
                  }`}
                  onClick={() => applyColumns({ preset, custom: columnState.custom })}
                >
                  {PRESET_LABELS[preset]}
                </button>
              ))}
            </div>
            <button
              type="button"
              className="btn-ghost min-h-[30px] shrink-0 whitespace-nowrap px-2.5 py-1 text-xs"
              onClick={() => setTagManagerOpen(true)}
            >
              标签管理
            </button>
            <button
              type="button"
              className="btn-ghost min-h-[30px] shrink-0 whitespace-nowrap px-2.5 py-1 text-xs"
              onClick={() => setImportOpen(true)}
            >
              导入
            </button>
            <button
              type="button"
              className="btn-ghost min-h-[30px] shrink-0 whitespace-nowrap px-2.5 py-1 text-xs"
              disabled={stocks.length === 0}
              onClick={() => setExportOpen(true)}
            >
              导出
            </button>
          </div>
        </div>
        {columnState.preset === 'custom' && (
          <div className="mt-2 flex flex-wrap items-center gap-2 text-xs text-fg-muted">
            <span>自定义列：</span>
            {COLUMN_KEYS.map((key) => (
              <button
                key={key}
                type="button"
                className={`rounded-full border px-2.5 py-0.5 transition ${
                  visibleColumns.has(key)
                    ? 'border-ai-border bg-ai-bg font-medium text-ai'
                    : 'border-line text-fg-muted hover:text-fg'
                }`}
                onClick={() => toggleColumn(key)}
              >
                {COLUMN_LABELS[key]}
              </button>
            ))}
            <span>列预设与筛选写入地址栏并本地记忆，刷新后保持。</span>
          </div>
        )}
      </section>

      {/* 按需浮现的批量操作条：未勾选时不占空间 */}
      {selectedCount > 0 && (
        <div className="flex flex-wrap items-center justify-between gap-3 rounded-card border border-ai-border bg-ai-bg px-4 py-2.5">
          <span className="text-xs font-semibold text-ai">
            已勾选 {selectedCount} 只标的（支持 2~5 只并排比较或批量发起 AI 估值）
          </span>
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              className="btn-ghost min-h-[30px] px-3 py-1 text-xs"
              disabled={selectedCount < 2}
              onClick={() => setCompareOpen(true)}
            >
              并排比较 ({selectedCount})
            </button>
            <button
              type="button"
              className="btn-primary min-h-[30px] px-3 py-1 text-xs"
              onClick={() => openValuationFor(compareStocks.map((stock) => stock.id))}
            >
              去 AI 估值 ({selectedCount})
            </button>
            <button
              type="button"
              className="text-xs text-fg-muted underline hover:text-fg"
              onClick={() => setSelectedIds(new Set())}
            >
              清空
            </button>
          </div>
        </div>
      )}

      <section className="card hidden overflow-x-auto p-0 lg:block">
        <table className="w-full min-w-[860px] text-center text-sm">
          <thead className="border-b border-line bg-surface text-xs text-fg-muted">
            <tr>
              <th className="w-10 px-2 py-3 text-center">
                <input type="checkbox" checked={allSelected} onChange={toggleAll} aria-label="全选" />
              </th>
              <th className="px-2.5 py-3 text-center">标的</th>
              {visibleColumns.has('groups') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.groups}</th>}
              {visibleColumns.has('quote') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.quote}</th>}
              {visibleColumns.has('decision') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.decision}</th>}
              {visibleColumns.has('ruler') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.ruler}</th>}
              {visibleColumns.has('space') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.space}</th>}
              {visibleColumns.has('valuation') && <th className="px-2.5 py-3 text-center">{COLUMN_LABELS.valuation}</th>}
              <th className="sticky right-0 z-10 border-l border-line/60 bg-surface px-2.5 py-3 text-center whitespace-nowrap">操作</th>
            </tr>
          </thead>
          <tbody>
            {stocks.map((stock) => {
              const decision = stock.decision
              const space = stock.tradingSpace
              const parsedLast =
                stock.quote?.last != null && Number.isFinite(Number(stock.quote.last))
                  ? Number(stock.quote.last)
                  : null
              return (
                <Fragment key={stock.id}>
                <tr
                  className={`table-row cursor-pointer ${selected?.id === stock.id ? 'bg-surface/80' : ''}`}
                  onClick={() => {
                    setSelectedId(stock.id)
                    setParam('stockId', String(stock.id))
                  }}
                >
                  <td className="px-3 py-3 text-center align-middle" onClick={(event) => event.stopPropagation()}>
                    <input
                      type="checkbox"
                      checked={selectedIds.has(stock.id)}
                      onChange={() => toggleSelect(stock.id)}
                      aria-label={`选择 ${stock.name}`}
                    />
                  </td>
                  <td className="px-3 py-3 text-center align-middle">
                    <div className="inline-flex items-center justify-center gap-1.5 whitespace-nowrap">
                      <button
                        type="button"
                        className="text-[10px] text-fg-muted hover:text-fg"
                        aria-expanded={expandedId === stock.id}
                        aria-label={`展开 ${stock.name} 档位`}
                        onClick={(event) => {
                          event.stopPropagation()
                          setExpandedId(expandedId === stock.id ? null : stock.id)
                        }}
                      >
                        {expandedId === stock.id ? '▾' : '▸'}
                      </button>
                      <button
                        type="button"
                        className="font-semibold text-fg transition hover:text-ai"
                        title="打开公司上下文（概况 / 证据 / 研报 / 估值 / A/H）"
                        onClick={(event) => {
                          event.stopPropagation()
                          openCompany({
                            market: stock.market,
                            secid: stock.secid,
                            name: stock.name,
                            stockId: stock.id,
                          })
                        }}
                      >
                        {stock.name}
                      </button>
                      <span className={`pill ${stock.market === 'A_SHARE' ? 'bg-info/15 text-info' : 'bg-ai-bg text-ai'}`}>
                        {marketLabel(stock.market)} · {stock.currency}
                      </span>
                    </div>
                    <div className="mt-0.5 font-mono text-[11px] text-fg-muted">{displayStockCode(stock.secid)}</div>
                  </td>
                  {visibleColumns.has('groups') && (
                  <td className="px-3 py-3 text-center align-middle">
                    <div className="mx-auto flex max-w-[200px] flex-wrap justify-center gap-1">
                      {stock.groups.slice(0, 2).map((group) => (
                        <button
                          key={`g-${group.id}`}
                          type="button"
                          className="rounded bg-ai-bg px-1.5 py-0.5 text-[11px] text-ai hover:opacity-80"
                          onClick={(event) => {
                            event.stopPropagation()
                            setParam('groupId', groupId === group.id ? null : String(group.id))
                          }}
                        >
                          {group.name}
                        </button>
                      ))}
                      {stock.tags.slice(0, 3).map((tag) => (
                        <button
                          key={`t-${tag.id}`}
                          type="button"
                          title={`按标签 #${tag.name} 筛选`}
                          className="rounded px-1.5 py-0.5 text-[11px] transition hover:opacity-80"
                          style={{
                            backgroundColor: tag.color ? `${tag.color}22` : 'rgba(100,116,139,0.14)',
                            color: tag.color ?? 'rgb(var(--sb-text))',
                          }}
                          onClick={(event) => {
                            event.stopPropagation()
                            setParam('tagId', tagId === tag.id ? null : String(tag.id))
                          }}
                        >
                          #{tag.name}
                        </button>
                      ))}
                      {stock.groups.length === 0 && stock.tags.length === 0 && (
                        <span className="text-[11px] text-fg-muted">{EMPTY}</span>
                      )}
                    </div>
                  </td>
                  )}
                  {visibleColumns.has('quote') && (
                  <td className="px-3 py-3 text-center align-middle whitespace-nowrap">
                    {stock.quote?.last == null ? (
                      <div className="text-fg-muted">{EMPTY}</div>
                    ) : (
                      <div className="flex flex-col items-center">
                        <div className="num text-sm font-semibold text-fg">{formatPrice(stock.quote.last, stock.currency)}</div>
                        <div className={`num text-[11px] ${trendClass(stock.quote.changePct)}`}>
                          {stock.quote.changePct === null ? EMPTY : `${stock.quote.changePct}%`}
                          {stock.quote.stale && <span className="ml-1 text-warning">缓存</span>}
                        </div>
                      </div>
                    )}
                  </td>
                  )}
                  {visibleColumns.has('decision') && (
                  <td className="px-3 py-3 text-center align-middle">
                    {decision === null ? (
                      <span className="text-[11px] text-fg-muted">{EMPTY}</span>
                    ) : (
                      <div className="flex flex-col items-center gap-1">
                        <span className={`pill ring-1 ${decisionTone(decision.zone)}`}>
                          {decision.label}
                        </span>
                        {decision.nextPrice !== null && (
                          <div className="whitespace-nowrap text-[11px] text-fg-muted">
                            下一{decision.nextType === 'sell' ? '卖' : '买'}
                            {decision.nextTier ?? ''}{' '}
                            <span className="font-mono font-medium text-fg">{formatPrice(decision.nextPrice, stock.currency)}</span>
                            {decision.distancePct !== null && (
                              <span className={`num ${trendClass(decision.distancePct)}`}>
                                {' '}({decision.distancePct > 0 ? '+' : ''}{decision.distancePct}%)
                              </span>
                            )}
                          </div>
                        )}
                        {stock.aiGapPct !== null && (
                          <div className="whitespace-nowrap text-[11px] text-fg-muted">
                            AI 折溢价{' '}
                            <span className={trendClass(stock.aiGapPct)}>
                              {stock.aiGapPct > 0 ? '+' : ''}{stock.aiGapPct}%
                            </span>
                          </div>
                        )}
                      </div>
                    )}
                  </td>
                  )}
                  {visibleColumns.has('ruler') && (
                  <td className="px-3 py-3 text-center align-middle">
                    <div className="mx-auto w-44">
                      <PriceLadderRuler
                        compact
                        price={parsedLast}
                        buyPrices={BUY_KEYS.map((key) => stock[key])}
                        sellPrices={SELL_KEYS.map((key) => stock[key])}
                        buyLevelsCount={stock.buyLevelsCount}
                        sellLevelsCount={stock.sellLevelsCount}
                        currency={stock.currency}
                      />
                    </div>
                  </td>
                  )}
                  {visibleColumns.has('space') && (
                  <td className="px-3 py-3 text-center align-middle whitespace-nowrap">
                    {space === null || space.value === null ? (
                      <span className="text-[11px] text-fg-muted">{EMPTY}</span>
                    ) : (
                      <div className="flex flex-col items-center gap-1">
                        <span className={`num pill ${spaceTone(space.tone)}`}>
                          {space.value}%
                        </span>
                        <div className="text-[11px] text-fg-muted">{space.label ?? EMPTY}</div>
                      </div>
                    )}
                  </td>
                  )}
                  {visibleColumns.has('valuation') && (
                  <td className="px-3 py-3 text-center align-middle whitespace-nowrap">
                    {stock.latestValuation === null ? (
                      <span className="text-[11px] text-fg-muted">{EMPTY}</span>
                    ) : (
                      <div className="flex flex-col items-center">
                        <div className="num text-sm font-medium text-fg">
                          {stock.latestValuation.currency} {formatNumber(stock.latestValuation.weightedValue)}
                        </div>
                        <div className="text-[11px] text-fg-muted">
                          {uncertaintyLabel(stock.latestValuation.uncertainty)} · {formatDateTime(stock.latestValuation.createdAt)}
                        </div>
                      </div>
                    )}
                  </td>
                  )}
                  <td className="sticky right-0 z-10 border-l border-line/60 bg-panel px-2 py-3 text-center align-middle whitespace-nowrap">
                    <div className="inline-flex items-center justify-center gap-1">
                      <button
                        type="button"
                        className="rounded-lg border border-line bg-panel px-2 py-1 text-xs text-fg transition hover:bg-surface"
                        onClick={(event) => {
                          event.stopPropagation()
                          openEdit(stock)
                        }}
                      >
                        编辑
                      </button>
                      <details className="relative" onClick={(event) => event.stopPropagation()}>
                        <summary
                          className="list-none cursor-pointer rounded-lg border border-line bg-panel px-2 py-1 text-xs text-fg-muted transition hover:bg-surface hover:text-fg"
                          aria-label="更多操作"
                        >
                          …
                        </summary>
                        <div className="absolute right-0 z-30 mt-1 w-28 rounded-lg border border-line bg-panel p-1 shadow-pop text-left">
                          <button
                            type="button"
                            className="block w-full rounded px-2.5 py-1.5 text-left text-xs text-fg hover:bg-surface"
                            onClick={() => setHistoryFor(stock)}
                          >
                            变更历史
                          </button>
                          <button
                            type="button"
                            className="block w-full rounded px-2.5 py-1.5 text-left text-xs text-danger hover:bg-danger/10"
                            onClick={() => void requestDelete(stock)}
                          >
                            删除标的
                          </button>
                        </div>
                      </details>
                    </div>
                  </td>
                </tr>
                {expandedId === stock.id && (
                  <tr className="bg-surface/60">
                    <td />
                    <td colSpan={visibleColumns.size + 2} className="px-3 pb-4 pt-2 text-left">
                      <div className="grid gap-3 lg:grid-cols-[1.2fr_0.8fr]">
                        <div className="rounded-xl border border-line bg-panel p-3">
                          <div className="mb-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-fg-muted">
                            <span>
                              买入档位 · 启用 <span className="font-mono font-semibold text-fg">{stock.buyLevelsCount}</span> / 5
                            </span>
                            <span>休眠档保留历史价，不参与决策</span>
                          </div>
                          <div className="flex flex-wrap gap-2">
                            {BUY_KEYS.map((key, index) => {
                              const active = index < stock.buyLevelsCount
                              return (
                                <span
                                  key={key}
                                  className={`rounded border px-2 py-1 font-mono text-[11px] ${
                                    active
                                      ? 'border-down/40 bg-down/10 text-down'
                                      : 'border-line bg-surface text-fg-muted'
                                  }`}
                                >
                                  B{index + 1} {stock[key] === null ? EMPTY : formatNumber(stock[key])}
                                  {!active && <span className="ml-1 text-[10px]">休眠</span>}
                                </span>
                              )
                            })}
                          </div>
                          <div className="mb-2 mt-3 flex flex-wrap items-center justify-between gap-2 text-[11px] text-fg-muted">
                            <span>
                              卖出档位 · 启用 <span className="font-mono font-semibold text-fg">{stock.sellLevelsCount}</span> / 5
                            </span>
                            <span>首档买价需低于首档卖价</span>
                          </div>
                          <div className="flex flex-wrap gap-2">
                            {SELL_KEYS.map((key, index) => {
                              const active = index < stock.sellLevelsCount
                              return (
                                <span
                                  key={key}
                                  className={`rounded border px-2 py-1 font-mono text-[11px] ${
                                    active
                                      ? 'border-up/40 bg-up/10 text-up'
                                      : 'border-line bg-surface text-fg-muted'
                                  }`}
                                >
                                  S{index + 1} {stock[key] === null ? EMPTY : formatNumber(stock[key])}
                                  {!active && <span className="ml-1 text-[10px]">休眠</span>}
                                </span>
                              )
                            })}
                          </div>
                        </div>
                        <div className="rounded-xl border border-line bg-panel p-3 text-[11px] text-fg-muted">
                          <div className="mb-2 font-semibold text-fg">最近 AI 估值与操作</div>
                          <div className="space-y-1.5">
                            <div className="flex justify-between">
                              <span>AI 加权现值</span>
                              <span className="font-mono font-medium text-fg">
                                {stock.latestValuation === null
                                  ? EMPTY
                                  : `${stock.latestValuation.currency} ${formatNumber(stock.latestValuation.weightedValue)}`}
                              </span>
                            </div>
                            <div className="flex justify-between">
                              <span>不确定性</span>
                              <span className="text-fg">{uncertaintyLabel(stock.latestValuation?.uncertainty)}</span>
                            </div>
                            <div className="flex justify-between">
                              <span>估值时间</span>
                              <span className="font-mono text-fg">
                                {formatDateTime(stock.latestValuation?.createdAt ?? null)}
                              </span>
                            </div>
                          </div>
                          <div className="mt-3 flex justify-end gap-2">
                            <button
                              type="button"
                              className="btn-ghost !min-h-[28px] !px-2.5 !py-0.5 text-[11px]"
                              onClick={(event) => {
                                event.stopPropagation()
                                openValuationFor([stock.id])
                              }}
                            >
                              去估值
                            </button>
                            <button
                              type="button"
                              className="btn-ghost !min-h-[28px] !px-2.5 !py-0.5 text-[11px]"
                              onClick={(event) => {
                                event.stopPropagation()
                                openEdit(stock)
                              }}
                            >
                              编辑档位
                            </button>
                          </div>
                        </div>
                      </div>
                    </td>
                  </tr>
                )}
                </Fragment>
              )
            })}
            {stocksQuery.isError && (
              <tr>
                <td colSpan={visibleColumns.size + 3} className="py-4">
                  <ErrorState
                    error={stocksQuery.error}
                    title="自选列表读取失败"
                    onRetry={() => void stocksQuery.refetch()}
                    compact
                  />
                </td>
              </tr>
            )}
            {stocks.length === 0 && !stocksQuery.isError && (
              <tr>
                <td colSpan={visibleColumns.size + 3} className="py-10 text-center text-sm text-slate-500">
                  {stocksQuery.isLoading ? '加载中…' : '当前筛选下暂无自选标的。'}
                </td>
              </tr>
            )}
          </tbody>
        </table>
      </section>

      {/* 手机端自选卡片视图（430px 零横向滚动） */}
      <section className="space-y-3 lg:hidden">
        {stocksQuery.isError && (
          <ErrorState
            error={stocksQuery.error}
            title="自选列表读取失败"
            onRetry={() => void stocksQuery.refetch()}
            compact
          />
        )}
        {stocks.map((stock) => {
          const decision = stock.decision
          const parsedLast =
            stock.quote?.last != null && Number.isFinite(Number(stock.quote.last))
              ? Number(stock.quote.last)
              : null
          return (
            <div
              key={`mob-${stock.id}`}
              className={`card space-y-3 p-4 ${selected?.id === stock.id ? 'border-ai/60' : ''}`}
              onClick={() => {
                setSelectedId(stock.id)
                setParam('stockId', String(stock.id))
              }}
            >
              <div className="flex items-start justify-between gap-2">
                <div className="flex items-start gap-2.5">
                  <input
                    type="checkbox"
                    className="mt-1"
                    checked={selectedIds.has(stock.id)}
                    onClick={(event) => event.stopPropagation()}
                    onChange={() => toggleSelect(stock.id)}
                    aria-label={`选择 ${stock.name}`}
                  />
                  <div>
                    <button
                      type="button"
                      className="text-left text-base font-bold text-fg hover:text-ai"
                      onClick={(event) => {
                        event.stopPropagation()
                        openCompany({
                          market: stock.market,
                          secid: stock.secid,
                          name: stock.name,
                          stockId: stock.id,
                        })
                      }}
                    >
                      {stock.name}
                    </button>
                    <div className="num text-xs text-fg-muted">
                      {marketLabel(stock.market)} · {displayStockCode(stock.secid)}
                    </div>
                  </div>
                </div>
                <div className="num text-right">
                  {stock.quote?.last == null ? (
                    <span className="text-sm text-fg-muted">—</span>
                  ) : (
                    <>
                      <div className="text-base font-bold text-fg">
                        {formatMoneyPrice(stock.quote.last, stock.currency)}
                      </div>
                      <div className={`text-xs ${trendClass(stock.quote.changePct)}`}>
                        {stock.quote.changePct === null ? '—' : `${stock.quote.changePct}%`}
                      </div>
                    </>
                  )}
                </div>
              </div>

              <PriceLadderRuler
                price={parsedLast}
                buyPrices={BUY_KEYS.map((key) => stock[key])}
                sellPrices={SELL_KEYS.map((key) => stock[key])}
                buyLevelsCount={stock.buyLevelsCount}
                sellLevelsCount={stock.sellLevelsCount}
                currency={stock.currency}
              />

              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2.5">
                <div className="flex flex-wrap items-center gap-1.5">
                  {decision !== null && (
                    <span className={`pill ring-1 ${decisionTone(decision.zone)}`}>
                      {decision.label}
                    </span>
                  )}
                  {stock.tags.slice(0, 2).map((tag) => (
                    <span
                      key={`mob-tag-${tag.id}`}
                      className="rounded px-1.5 py-0.5 text-[11px]"
                      style={{
                        backgroundColor: tag.color ? `${tag.color}22` : 'rgba(100,116,139,0.14)',
                        color: tag.color ?? 'rgb(var(--sb-text))',
                      }}
                    >
                      #{tag.name}
                    </span>
                  ))}
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs"
                    onClick={(event) => {
                      event.stopPropagation()
                      openEdit(stock)
                    }}
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    className="btn-ai min-h-[30px] px-2.5 py-1 text-xs"
                    onClick={(event) => {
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
                </div>
              </div>
            </div>
          )
        })}
        {stocks.length === 0 && !stocksQuery.isError && (
          <div className="card py-10 text-center text-sm text-fg-muted">
            {stocksQuery.isLoading ? '加载中…' : '当前筛选下暂无自选标的。'}
          </div>
        )}
      </section>

      <div className="grid gap-6 xl:grid-cols-[1.35fr_0.65fr]">
        <section className="card scroll-mt-20" id="watchlist-kline">
          <div className="mb-3 flex flex-wrap items-start justify-between gap-3">
            <div>
              <h2 className="text-base font-bold text-fg">
                {kline?.overlay?.valuation?.low != null && kline?.overlay?.valuation?.high != null
                  ? 'K 线 · 买卖档位 · AI 估值带'
                  : 'K 线 · 买卖档位 · AI 估值参考'}
              </h2>
              <p className="text-[11px] text-fg-muted">
                {selected ? `${selected.name} · ${marketLabel(selected.market)} ${displayStockCode(selected.secid)}` : '请选择标的'}
                {kline?.asOf ? ` · 数据时点 ${formatDateTime(kline.asOf)}` : ''}
                {kline?.source ? ` · 来源 ${klineSourceLabel(kline.source)}` : ''}
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              {selected?.quote?.last != null && (
                <span className="num rounded bg-surface px-2 py-0.5 text-xs text-fg">
                  现价 {formatMoneyPrice(selected.quote.last, selected.currency)}
                </span>
              )}
              {latestValuation !== null && latestValuation.weightedValue !== null && (
                <span className="num rounded bg-ai-bg px-2 py-0.5 text-xs font-medium text-ai">
                  AI 估值 {formatMoneyPrice(latestValuation.weightedValue, latestValuation.currency)}
                </span>
              )}
              {selected !== null && (
                <button
                  type="button"
                  className="rounded-lg border border-line bg-panel px-2.5 py-1 text-[11px] text-fg transition hover:bg-surface"
                  onClick={() =>
                    openCompany({
                      market: selected.market,
                      secid: selected.secid,
                      name: selected.name,
                      stockId: selected.id,
                    })
                  }
                >
                  公司上下文
                </button>
              )}
              <div className="inline-flex overflow-hidden rounded-lg border border-line bg-surface">
                {RANGES.map((option) => (
                  <button
                    key={option}
                    type="button"
                    className={`px-2.5 py-1 text-[11px] font-medium transition ${
                      range === option
                        ? 'bg-ai-bg text-ai'
                        : 'text-fg-muted hover:text-fg'
                    }`}
                    onClick={() => setRange(option)}
                  >
                    {option.toUpperCase()}
                  </button>
                ))}
              </div>
            </div>
          </div>
          {klineQuery.isPending && selected !== null ? (
            <div className="flex h-[300px] items-center justify-center rounded-xl border border-dashed border-line bg-surface/40 text-xs text-fg-muted">
              正在加载日 K 线…
            </div>
          ) : klineQuery.isError ? (
            <ErrorState
              error={klineQuery.error}
              title="K 线加载失败"
              onRetry={() => void klineQuery.refetch()}
              compact
            />
          ) : (
            <ValuationChart
              weightedValue={latestValuation?.weightedValue ?? null}
              buy={latestValuation?.referenceBuy ?? NO_LEVELS}
              sell={latestValuation?.referenceSell ?? NO_LEVELS}
              kline={kline}
              stockName={selected?.name ?? null}
              onRetry={() => void klineQuery.refetch()}
              retrying={klineQuery.isFetching}
            />
          )}
          <div className="mt-3 grid gap-2 text-[11px] text-fg-muted sm:grid-cols-3">
            <div className="rounded-lg border border-line bg-surface/60 px-2.5 py-1.5">
              <span>K 线</span>{' '}
              <span className="font-mono font-medium text-fg">
                {kline === null ? EMPTY : `${klineRangeLabel(kline.range)} · ${kline.points.length} 个交易日`}
              </span>
            </div>
            <div className="rounded-lg border border-line bg-surface/60 px-2.5 py-1.5">
              <span>有效档位</span>{' '}
              <span className="font-mono font-medium text-fg">
                {kline?.overlay == null
                  ? EMPTY
                  : `买 ${kline.overlay.buyLevels.length} / 卖 ${kline.overlay.sellLevels.length}`}
              </span>
            </div>
            <div className="rounded-lg border border-line bg-surface/60 px-2.5 py-1.5">
              <span>AI 参考区间</span>{' '}
              <span className="font-mono font-medium text-fg">
                {kline?.overlay?.valuation == null
                  ? EMPTY
                  : `${kline.overlay.valuation.low ?? EMPTY} ~ ${kline.overlay.valuation.high ?? EMPTY}`}
              </span>
            </div>
          </div>
        </section>

        <section className="card flex flex-col justify-between">
          <div>
            <h2 className="text-base font-bold text-fg">配置与估值摘要</h2>
            {selected === null ? (
              <div className="py-8 text-center text-sm text-fg-muted">请选择标的</div>
            ) : (
              <div className="mt-3 space-y-2.5 text-xs text-fg-muted">
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">标的</span>
                  <span className="text-right font-medium text-fg">
                    {selected.name} · {displayStockCode(selected.secid)}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">分组</span>
                  <span className="text-right text-fg">
                    {selected.groups.length === 0 ? EMPTY : selected.groups.map((group) => group.name).join(' / ')}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">标签</span>
                  <span className="flex flex-wrap justify-end gap-1">
                    {selected.tags.length === 0 ? (
                      <span className="text-fg-muted">{EMPTY}</span>
                    ) : (
                      selected.tags.map((tag) => (
                        <span
                          key={`sum-t-${tag.id}`}
                          className="rounded px-1.5 py-0.5 text-[11px]"
                          style={{
                            backgroundColor: tag.color ? `${tag.color}22` : 'rgba(100,116,139,0.14)',
                            color: tag.color ?? 'rgb(var(--sb-text))',
                          }}
                        >
                          #{tag.name}
                        </span>
                      ))
                    )}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">启用档位</span>
                  <span className="text-right font-mono font-medium text-fg">
                    买 {selected.buyLevelsCount} / 卖 {selected.sellLevelsCount}
                  </span>
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">决策状态</span>
                  {selected.decision === null ? (
                    <span className="text-fg-muted">{EMPTY}</span>
                  ) : (
                    <span className={`pill ring-1 ${decisionTone(selected.decision.zone)}`}>
                      {selected.decision.label}
                    </span>
                  )}
                </div>
                <div className="flex items-center justify-between gap-2">
                  <span className="shrink-0 whitespace-nowrap">买卖空间</span>
                  <span className="text-right font-medium text-fg">
                    {selected.tradingSpace?.value == null
                      ? EMPTY
                      : `${selected.tradingSpace.value}%（${selected.tradingSpace.label ?? ''}）`}
                  </span>
                </div>
                {selected.latestValuation !== null && (
                  <>
                    <div className="flex items-center justify-between gap-2">
                      <span className="shrink-0 whitespace-nowrap">AI 加权现值</span>
                      <span className="text-right font-mono font-semibold text-fg">
                        {selected.latestValuation.weightedValue === null
                          ? EMPTY
                          : formatMoneyPrice(selected.latestValuation.weightedValue, selected.latestValuation.currency)}
                      </span>
                    </div>
                    <div className="flex items-center justify-between gap-2">
                      <span className="shrink-0 whitespace-nowrap">不确定性</span>
                      <span className="text-right text-fg">{uncertaintyLabel(selected.latestValuation.uncertainty)}</span>
                    </div>
                  </>
                )}
                {latestValuation !== null && (
                  <>
                    <div className="flex items-center justify-between gap-2">
                      <span className="shrink-0 whitespace-nowrap">最小报价单位</span>
                      <span className="text-right text-fg">{tickRuleLabel(latestValuation.tickRule)}</span>
                    </div>
                    <div className="flex items-center justify-between gap-2">
                      <span className="shrink-0 whitespace-nowrap">结构状态</span>
                      <StatusPill status={latestValuation.structureStatus} />
                    </div>
                  </>
                )}
                <div className="rounded-xl border border-line bg-surface/60 p-2.5 text-[11px] leading-relaxed text-fg-muted">
                  列表与分档均由服务端统一计算；点下方可快速改档或发起 AI 估值，参考区间不会自动覆盖您的自选档位。
                </div>
              </div>
            )}
          </div>
          {selected !== null && (
            <div className="mt-4 grid grid-cols-2 gap-2 border-t border-line pt-3">
              <button
                type="button"
                className="btn-ghost min-h-[32px] whitespace-nowrap px-2.5 py-1 text-xs"
                onClick={() => openEdit(selected)}
              >
                编辑档位
              </button>
              <button
                type="button"
                className="btn-primary min-h-[32px] whitespace-nowrap px-2.5 py-1 text-xs"
                onClick={() => openValuationFor([selected.id])}
              >
                发起 AI 估值
              </button>
              <button
                type="button"
                className="btn-ai col-span-2 min-h-[32px] w-full whitespace-nowrap px-3 py-1 text-xs"
                onClick={() =>
                  openCompany({
                    market: selected.market,
                    secid: selected.secid,
                    name: selected.name,
                    stockId: selected.id,
                  })
                }
              >
                公司详情
              </button>
            </div>
          )}
        </section>
      </div>

      <Modal
        open={editorOpen}
        title={editing === null ? '新增自选标的' : `编辑 ${editing.name}`}
        onClose={() => void closeEditor()}
        width="max-w-3xl"
      >
        {draftSavedAt !== null && (
          <div className="mb-4 flex flex-wrap items-center justify-between gap-2 rounded-xl border border-brand/30 bg-brand/10 px-3 py-2 text-[11px] text-brand">
            <span>已恢复本次会话草稿（保存于 {formatDateTime(draftSavedAt)}），保存成功或关闭标签页后自动丢弃。</span>
            <button
              type="button"
              className="rounded border border-brand/40 px-2 py-0.5 text-brand hover:bg-brand/10"
              onClick={() => void discardEditorDraft()}
            >
              清空草稿
            </button>
          </div>
        )}
        <form
          className="space-y-5"
          onSubmit={(event) => {
            event.preventDefault()
            const validationError = validateTierForm(form)
            if (validationError !== null) {
              setError(validationError)
              return
            }
            setError(null)
            saveMutation.mutate(toPayload(form))
          }}
        >
          <div className="rounded-xl border border-line bg-ink/40 p-3">
            <label className="label" htmlFor="wl-resolve-query">按名称或代码检索（仅 A 股 / 港股，A/H 分别列出）</label>
            <div className="flex gap-2">
              <input
                id="wl-resolve-query"
                className="input min-w-0 flex-1"
                value={resolveQuery}
                placeholder="中国平安 / 601318 / 00700"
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
                className="shrink-0 whitespace-nowrap rounded-lg border border-line px-3 text-xs text-slate-300 hover:text-white"
                disabled={resolving}
                onClick={() => void runResolve()}
              >
                {resolving ? '检索中…' : '检索'}
              </button>
            </div>
            {resolveError !== null && <div className="mt-2 text-[11px] text-amber-300">{resolveError}</div>}
            {resolveResults.length > 0 && (
              <ul className="mt-2 divide-y divide-line/60">
                {resolveResults.map((candidate) => (
                  <li key={`${candidate.market}:${candidate.secid}`}>
                    <button
                      type="button"
                      className="flex w-full items-center justify-between gap-3 py-2 text-left text-xs hover:text-white"
                      onClick={() => applyCandidate(candidate)}
                    >
                      <span className="flex items-center gap-2">
                        <span className="font-semibold text-fg">{candidate.name}</span>
                        <span className="font-mono text-[11px] text-fg-muted">{displayStockCode(candidate.secid)}</span>
                        {candidate.inWatchlist && (
                          <span className="rounded bg-surface px-1 text-[10px] text-fg-muted">已在自选</span>
                        )}
                      </span>
                      <span className="text-[11px] text-slate-400">
                        {marketLabel(candidate.market)} · {candidate.currency}
                        {candidate.board ? ` · ${candidate.board}` : ''}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            )}
          </div>
          <div className="grid gap-4 md:grid-cols-3">
            <div>
              <label className="label" htmlFor="wl-form-name">名称</label>
              <input id="wl-form-name" className="input" value={form.name} onChange={(event) => setForm({ ...form, name: event.target.value })} required />
            </div>
            <div>
              <label className="label" htmlFor="wl-form-market">市场</label>
              <select id="wl-form-market" className="input" value={form.market} onChange={(event) => setForm({ ...form, market: event.target.value as Market })}>
                <option value="A_SHARE">A 股（CNY）</option>
                <option value="HK_STOCK">港股（HKD）</option>
              </select>
            </div>
            <div>
              <label className="label" htmlFor="wl-form-secid">股票代码</label>
              <input id="wl-form-secid" className="input font-mono" value={form.secid} onChange={(event) => setForm({ ...form, secid: event.target.value })} placeholder="如 600519 / 300750 / 00700" required />
            </div>
          </div>
          <div className="grid gap-4 md:grid-cols-3">
            <div>
              <label className="label" htmlFor="wl-form-group">分组</label>
              <input id="wl-form-group" className="input" value={form.groupName} onChange={(event) => setForm({ ...form, groupName: event.target.value })} />
            </div>
            <div>
              <label className="label" htmlFor="wl-form-buy-count">启用买入档数</label>
              <select id="wl-form-buy-count" className="input" value={form.buyLevelsCount} onChange={(event) => setForm({ ...form, buyLevelsCount: Number(event.target.value) })}>
                {[1, 2, 3, 4, 5].map((count) => <option key={count} value={count}>{count} 档</option>)}
              </select>
            </div>
            <div>
              <label className="label" htmlFor="wl-form-sell-count">启用卖出档数</label>
              <select id="wl-form-sell-count" className="input" value={form.sellLevelsCount} onChange={(event) => setForm({ ...form, sellLevelsCount: Number(event.target.value) })}>
                {[1, 2, 3, 4, 5].map((count) => <option key={count} value={count}>{count} 档</option>)}
              </select>
            </div>
          </div>
          <div className="space-y-2">
            <div className="flex items-center justify-between gap-2">
              <div className="label !mb-0">标签（可多选）</div>
              <button
                type="button"
                className="text-xs font-medium text-ai hover:underline"
                onClick={() => setTagManagerOpen(true)}
              >
                管理全部标签 →
              </button>
            </div>
            <div className="flex flex-wrap gap-2">
              {(tagsQuery.data ?? []).map((tag) => {
                const active = formTagIds.includes(tag.id)
                const color = tag.color ?? TAG_PALETTE[7]
                return (
                  <button
                    key={tag.id}
                    type="button"
                    className={`rounded-full border px-2.5 py-1 text-xs transition ${
                      active
                        ? 'border-ai bg-ai-bg font-semibold text-ai'
                        : 'border-line bg-surface text-fg-muted hover:text-fg'
                    }`}
                    onClick={() =>
                      setFormTagIds((current) =>
                        current.includes(tag.id)
                          ? current.filter((id) => id !== tag.id)
                          : [...current, tag.id],
                      )
                    }
                  >
                    <span
                      aria-hidden="true"
                      className="mr-1.5 inline-block h-1.5 w-1.5 rounded-full align-middle"
                      style={{ backgroundColor: color }}
                    />
                    #{tag.name}
                  </button>
                )
              })}
            </div>
            <div className="flex items-center gap-2 pt-1">
              <input
                className="input h-8 max-w-[220px] text-xs"
                maxLength={20}
                value={quickTagName}
                placeholder="新建标签（如：核心持仓）"
                onChange={(event) => setQuickTagName(event.target.value)}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' && quickTagName.trim() !== '') {
                    event.preventDefault()
                    createQuickTagMutation.mutate(quickTagName.trim())
                  }
                }}
              />
              <button
                type="button"
                className="btn-ghost !min-h-[32px] shrink-0 whitespace-nowrap !px-2.5 !py-1 text-xs"
                disabled={quickTagName.trim() === '' || createQuickTagMutation.isPending}
                onClick={() => createQuickTagMutation.mutate(quickTagName.trim())}
              >
                {createQuickTagMutation.isPending ? '添加中…' : '+ 添加标签'}
              </button>
            </div>
          </div>
          <div className="grid gap-4 md:grid-cols-2">
            <div>
              <div className="label text-down">
                买入价（{form.market === 'HK_STOCK' ? 'HKD' : 'CNY'}，买1 最接近现价，休眠档保留历史价）
              </div>
              <div className="grid grid-cols-5 gap-2">
                {BUY_KEYS.map((key, index) => {
                  const dormant = index >= form.buyLevelsCount
                  return (
                    <div key={key} className="space-y-0.5">
                      <div className="flex items-center justify-between text-[10px]">
                        <label htmlFor={`wl-${key}`} className={dormant ? 'text-fg-muted' : 'text-down'}>买{index + 1}</label>
                        {dormant && (
                          <span className="rounded bg-surface px-1 text-[9px] text-fg-muted">休眠</span>
                        )}
                      </div>
                      <input
                        id={`wl-${key}`}
                        className="input !px-2 font-mono text-xs"
                        value={form[key]}
                        disabled={dormant}
                        title={dormant ? '休眠档位不参与触发，历史价保留不擦除' : undefined}
                        onChange={(event) => updatePrice(key, event.target.value)}
                        placeholder={`买${index + 1}`}
                      />
                    </div>
                  )
                })}
              </div>
              <div className="mt-1 text-[11px] text-fg-muted">可先留空后续再补，启用 {enabledBuy.length} 档；未启用档位仅休眠。</div>
            </div>
            <div>
              <div className="label text-up">
                卖出价（{form.market === 'HK_STOCK' ? 'HKD' : 'CNY'}，卖1 最低，依次递增）
              </div>
              <div className="grid grid-cols-5 gap-2">
                {SELL_KEYS.map((key, index) => {
                  const dormant = index >= form.sellLevelsCount
                  return (
                    <div key={key} className="space-y-0.5">
                      <div className="flex items-center justify-between text-[10px]">
                        <label htmlFor={`wl-${key}`} className={dormant ? 'text-fg-muted' : 'text-up'}>卖{index + 1}</label>
                        {dormant && (
                          <span className="rounded bg-surface px-1 text-[9px] text-fg-muted">休眠</span>
                        )}
                      </div>
                      <input
                        id={`wl-${key}`}
                        className="input !px-2 font-mono text-xs"
                        value={form[key]}
                        disabled={dormant}
                        title={dormant ? '休眠档位不参与触发，历史价保留不擦除' : undefined}
                        onChange={(event) => updatePrice(key, event.target.value)}
                        placeholder={`卖${index + 1}`}
                      />
                    </div>
                  )
                })}
              </div>
              <div className="mt-1 text-[11px] text-fg-muted">可先留空后续再补，启用 {enabledSell.length} 档；若同时填写须满足买1价 &lt; 卖1价。</div>
            </div>
          </div>
          {error !== null && <div className="text-xs text-red-300">{error}</div>}
          <div className="flex justify-end gap-3">
            <button type="button" className="btn-ghost" onClick={() => void closeEditor()}>取消</button>
            <button className="btn-primary" disabled={saveMutation.isPending}>
              {saveMutation.isPending ? '保存中…' : '保存并写入历史版本'}
            </button>
          </div>
        </form>
      </Modal>

      <Modal
        open={historyFor !== null}
        title={`${historyFor?.name ?? ''} · 配置历史`}
        onClose={() => setHistoryFor(null)}
      >
        <div className="space-y-3">
          {(historyQuery.data ?? []).map((entry) => {
            const diffChips = summarizeHistorySnapshot(entry.snapshot)
            return (
            <div key={entry.id} className="flex flex-wrap items-start justify-between gap-3 rounded-xl border border-line bg-surface/60 px-3 py-2.5">
              <div className="min-w-0 flex-1">
                <div className="text-sm font-medium text-fg">
                  {entry.changeSource === 'RESTORE'
                    ? '历史还原'
                    : entry.changeSource === 'AI_APPLY_RESULTS'
                      ? 'AI 应用结果'
                      : '手动修改'}{' '}
                  · #{entry.id}
                </div>
                <div className="num text-[11px] text-fg-muted">{formatDateTime(entry.createdAt)}</div>
                {diffChips.length > 0 && (
                  <div className="mt-1.5 flex flex-wrap gap-1.5">
                    {diffChips.map((chip, idx) => (
                      <span
                        key={`${entry.id}-diff-${idx}`}
                        className="num rounded border border-line bg-panel px-1.5 py-0.5 text-[11px] text-fg"
                      >
                        {chip}
                      </span>
                    ))}
                  </div>
                )}
              </div>
              <button
                className="shrink-0 rounded-lg border border-brand/40 px-3 py-1 text-xs text-brand hover:bg-brand/10"
                disabled={restoreMutation.isPending}
                onClick={() => historyFor !== null && restoreMutation.mutate({ id: historyFor.id, historyId: entry.id })}
              >
                还原此版本
              </button>
            </div>
            )
          })}
          {historyQuery.data !== undefined && historyQuery.data.length === 0 && (
            <div className="py-8 text-center text-sm text-slate-500">暂无历史版本</div>
          )}
        </div>
      </Modal>

      <Modal
        open={trashOpen}
        title="回收站"
        onClose={() => setTrashOpen(false)}
        width="max-w-3xl"
      >
        <div className="space-y-3">
          <p className="text-[11px] text-slate-500">
            回收站只保留本人已软删除的自选；恢复时若同一标的已有活跃记录会返回冲突（409）。
          </p>
          {(trashQuery.data ?? []).map((row: TrashStock) => (
            <div key={row.id} className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-line bg-ink/50 px-3 py-2">
              <div>
                <div className="flex items-center gap-2">
                  <span className="text-sm font-semibold text-fg">{row.name}</span>
                  <span className="font-mono text-[11px] text-fg-muted">{displayStockCode(row.secid)}</span>
                  <span className="pill bg-surface text-fg-muted">{marketLabel(row.market)}</span>
                </div>
                <div className="text-[11px] text-slate-500">
                  删除于 {formatDateTime(row.deletedAt)}
                </div>
              </div>
              <div className="flex gap-2">
                <button
                  className="rounded-lg border border-brand/40 px-3 py-1 text-xs text-brand hover:bg-brand/10"
                  disabled={restoreTrashMutation.isPending}
                  onClick={() => restoreTrashMutation.mutate(row.id)}
                >
                  恢复
                </button>
                <button
                  className="rounded-lg border border-red-500/30 px-3 py-1 text-xs text-red-300 hover:bg-red-500/10"
                  disabled={purgeMutation.isPending}
                  onClick={async () => {
                    const ok = await confirm({
                      title: '彻底删除自选',
                      description: `彻底删除「${row.name}」及其档位历史？该操作不可恢复。`,
                      confirmText: '彻底删除',
                      danger: true,
                    })
                    if (ok) {
                      purgeMutation.mutate(row.id)
                    }
                  }}
                >
                  彻底删除
                </button>
              </div>
            </div>
          ))}
          {(trashQuery.data ?? []).length === 0 && (
            <div className="py-8 text-center text-sm text-slate-500">
              {trashQuery.isLoading ? '加载中…' : '回收站为空'}
            </div>
          )}
        </div>
      </Modal>

      <Modal
        open={compareOpen}
        title={`并排比较 · ${compareStocks.length} 只`}
        onClose={() => setCompareOpen(false)}
        width="max-w-6xl"
      >
        {compareStocks.length < 2 ? (
          <EmptyState
            title="至少选择 2 只标的"
            description="在列表左侧勾选 2–5 只后即可并排查看决策、买卖空间与 AI 折溢价。"
            compact
          />
        ) : (
          <div className="space-y-4">
            <p className="text-[11px] text-slate-500">
              只读比较，不写业务表；决策、买卖空间与 AI 折溢价均为服务端计算结果，A/H 分别列示。
            </p>
            <div className="overflow-x-auto">
              <table className="w-full text-left text-xs">
                <thead>
                  <tr className="text-[11px] uppercase tracking-wider text-slate-500">
                    <th className="pb-2 pr-3">指标</th>
                    {compareStocks.map((stock) => (
                      <th key={stock.id} className="pb-2 pr-3">
                        <div className="text-sm font-semibold text-fg">{stock.name}</div>
                        <div className="font-mono text-[10px] text-fg-muted">
                          {marketLabel(stock.market)} · {displayStockCode(stock.secid)}
                        </div>
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody className="text-slate-300">
                  {COMPARE_METRICS.map((metric) => (
                    <tr key={metric.key} className="border-t border-line/60 align-top">
                      <td className="py-2 pr-3 text-[11px] text-slate-500">{metric.label}</td>
                      {compareStocks.map((stock) => (
                        <td key={`${metric.key}-${stock.id}`} className="py-2 pr-3">
                          {metric.render(stock)}
                        </td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="flex justify-end gap-2">
              <button className="btn-ghost" onClick={() => setCompareOpen(false)}>
                关闭
              </button>
              <button
                className="btn-primary"
                onClick={() => {
                  setCompareOpen(false)
                  openValuationFor(compareStocks.map((stock) => stock.id))
                }}
              >
                去估值这 {compareStocks.length} 只
              </button>
            </div>
          </div>
        )}
      </Modal>

      <Modal open={exportOpen} title="导出预览" onClose={() => setExportOpen(false)} width="max-w-4xl">
        <div className="space-y-3">
          <p className="text-[11px] text-slate-500">
            导出当前筛选结果（{stocks.length} 只），UTF-8 BOM CSV，可直接用 Excel 打开；缺失价格留空不补零。
          </p>
          <div className="overflow-x-auto rounded-xl border border-line">
            <table className="w-full text-left text-[11px]">
              <thead className="bg-ink/60 text-slate-500">
                <tr>
                  {['market', 'secid', 'name', 'buyLevelsCount', 'sellLevelsCount', 'buy1', 'sell1'].map((header) => (
                    <th key={header} className="px-2 py-1.5 font-mono">
                      {header}
                    </th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {stocks.slice(0, 5).map((stock) => (
                  <tr key={stock.id} className="border-t border-line/60 text-slate-300">
                    <td className="px-2 py-1.5 font-mono">{stock.market}</td>
                    <td className="px-2 py-1.5 font-mono">{stock.secid}</td>
                    <td className="px-2 py-1.5">{stock.name}</td>
                    <td className="px-2 py-1.5 font-mono">{stock.buyLevelsCount}</td>
                    <td className="px-2 py-1.5 font-mono">{stock.sellLevelsCount}</td>
                    <td className="px-2 py-1.5 font-mono">{stock.buyPrice1 === null ? '' : stock.buyPrice1}</td>
                    <td className="px-2 py-1.5 font-mono">{stock.sellPrice1 === null ? '' : stock.sellPrice1}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {stocks.length > 5 && (
            <div className="text-[11px] text-slate-500">仅预览前 5 行，实际导出 {stocks.length} 行。</div>
          )}
          <div className="flex justify-end gap-2">
            <button className="btn-ghost" onClick={() => setExportOpen(false)}>
              取消
            </button>
            <button
              className="btn-primary"
              onClick={() => {
                downloadCsv(`watchlist-${exportStamp()}.csv`, toCsv(stocks))
                toast.success(`已导出 ${stocks.length} 只自选`)
                setExportOpen(false)
              }}
            >
              下载 CSV
            </button>
          </div>
        </div>
      </Modal>

      <Modal open={importOpen} title="导入自选（预览后写入）" onClose={() => setImportOpen(false)} width="max-w-5xl">
        <div className="space-y-3">
          <p className="text-[11px] text-slate-500">
            列顺序：market,secid,name,groupName,buyLevelsCount,sellLevelsCount,buy1..buy5,sell1..sell5。
            已有 A/H 记录按 market+secid 更新，否则新增；A 股与港股不合并。
          </p>
          <textarea
            className="input h-28 w-full font-mono text-[11px]"
            value={importText}
            onChange={(event) => setImportText(event.target.value)}
            placeholder={'A_SHARE,1.601318,中国平安,核心持仓,4,3,48.5,45,42,39,,60,63,66,'}
          />
          <div className="flex flex-wrap items-center gap-2">
            <label className="btn-ghost cursor-pointer">
              选择 CSV 文件
              <input
                type="file"
                accept=".csv,.txt"
                className="hidden"
                onChange={(event) => {
                  const file = event.target.files?.[0]
                  if (file === undefined) {
                    return
                  }
                  const reader = new FileReader()
                  reader.onload = () => {
                    const text = String(reader.result ?? '')
                    setImportText(text)
                    setImportRows(parseCsv(text, stocks))
                  }
                  reader.readAsText(file, 'utf-8')
                }}
              />
            </label>
            <button
              className="btn-ghost"
              disabled={importText.trim() === ''}
              onClick={() => setImportRows(parseCsv(importText, stocks))}
            >
              解析预览
            </button>
            <span className="text-[11px] text-slate-500">解析后先预览，确认无误再写入。</span>
          </div>
          {importRows.length > 0 && (
            <div className="max-h-64 overflow-auto rounded-xl border border-line">
              <table className="w-full text-left text-[11px]">
                <thead className="sticky top-0 bg-ink text-slate-500">
                  <tr>
                    <th className="px-2 py-1.5">行</th>
                    <th className="px-2 py-1.5">标的</th>
                    <th className="px-2 py-1.5">档位</th>
                    <th className="px-2 py-1.5">动作</th>
                    <th className="px-2 py-1.5">校验</th>
                  </tr>
                </thead>
                <tbody>
                  {importRows.map((row) => (
                    <tr key={`${row.line}-${row.market}-${row.secid}`} className="border-t border-line/60">
                      <td className="px-2 py-1.5 font-mono text-slate-500">{row.line}</td>
                      <td className="px-2 py-1.5">
                        <div className="text-slate-200">{row.name || EMPTY}</div>
                        <div className="font-mono text-slate-500">
                          {row.market} · {row.secid || EMPTY}
                        </div>
                      </td>
                      <td className="px-2 py-1.5 font-mono text-slate-400">
                        买 {row.buyLevelsCount} / 卖 {row.sellLevelsCount}
                      </td>
                      <td className="px-2 py-1.5">
                        <span
                          className={`pill ${
                            row.action === 'update'
                              ? 'bg-sky-500/15 text-sky-300'
                              : 'bg-emerald-500/15 text-emerald-300'
                          }`}
                        >
                          {row.action === 'update' ? '更新' : '新增'}
                        </span>
                      </td>
                      <td className="px-2 py-1.5">
                        {row.errors.length === 0 ? (
                          <span className="text-emerald-300">通过</span>
                        ) : (
                          <span className="text-red-300">{row.errors.join('；')}</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-[11px] text-slate-500">
              预计新增 {importRows.filter((row) => row.action === 'create' && row.errors.length === 0).length} 只、
              更新 {importRows.filter((row) => row.action === 'update' && row.errors.length === 0).length} 只、
              错误 {importRows.filter((row) => row.errors.length > 0).length} 行。
            </span>
            <div className="flex gap-2">
              <button className="btn-ghost" onClick={() => setImportOpen(false)}>
                取消
              </button>
              <button
                className="btn-primary"
                disabled={importMutation.isPending || importRows.length === 0}
                onClick={() => importMutation.mutate(importRows)}
              >
                {importMutation.isPending ? '写入中…' : `确认导入（${importRows.length}）`}
              </button>
            </div>
          </div>
        </div>
      </Modal>

      <TagManagerModal
        open={tagManagerOpen}
        tags={tagsQuery.data ?? []}
        onClose={() => setTagManagerOpen(false)}
        onTagDeleted={(deletedId) => {
          setFormTagIds((current) => current.filter((id) => id !== deletedId))
          if (tagId === deletedId) {
            setParam('tagId', null)
          }
        }}
      />
    </div>
  )
}
