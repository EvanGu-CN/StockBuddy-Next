import type { ReportSection } from '../api/types'
import { formatPageSection } from './evidenceLabels.ts'

/**
 * 按原始 `##` 二级标题拆分研报章节，完整保留每个章节的标题与顺序，
 * 不再丢弃标题、合并财务/估值或把风险段落塞进「其他」。
 */
export function splitReportSections(markdown: string): ReportSection[] {
  const lines = (markdown ?? '').split('\n')
  const sections: ReportSection[] = []
  let currentTitle: string | null = null
  let currentLines: string[] = []
  let hasHeading = false

  const flush = (title: string | null, rawLines: string[]) => {
    const body = rawLines.join('\n').trim()
    if (body === '') {
      return
    }
    const label = title !== null ? title.trim() : '概览'
    sections.push({
      key: `${sections.length}-${label}`,
      title: label,
      body,
    })
  }

  for (const line of lines) {
    const match = /^##\s+(.*)$/.exec(line)
    if (match !== null) {
      if (currentTitle !== null) {
        flush(currentTitle, currentLines)
      } else {
        // 首个二级标题前若有实质引导语才保留为「概览」
        const meaningful = currentLines.some((item) => {
          const trimmed = item.trim()
          return trimmed !== '' && !trimmed.startsWith('>') && !trimmed.startsWith('**研究问题**')
        })
        if (meaningful) {
          flush(null, currentLines)
        }
      }
      hasHeading = true
      currentTitle = match[1].trim()
      currentLines = []
      continue
    }
    if (/^#\s+/.test(line)) {
      // 一级标题（报告名）不作为分段，正文顶部已单独展示
      continue
    }
    currentLines.push(line)
  }

  if (!hasHeading) {
    const body = (markdown ?? '').trim()
    return body === '' ? [] : [{ key: '0-body', title: '正文', body }]
  }

  flush(currentTitle, currentLines)
  return sections
}

export const SOURCE_ENUM_LABELS: Record<string, string> = {
  FUNDAMENTALS: '财报数据',
  FINANCIAL_DETAILS: '三表明细',
  SEGMENT_BREAKDOWN: '主营构成',
  EXTERNAL_WEB: '联网资料',
  ANNOUNCEMENT: '公告',
  DIVIDEND: '分红记录',
  VALUATION_HISTORY: '历史估值',
  QUOTE: '实时行情',
  RAG: '资料库',
  FX: '汇率',
  TASK: '任务资料',
  FILED: '官方披露',
  FILED_FACT: '官方披露',
  OFFICIAL_DISCLOSURE: '官方披露',
  USER_DOC: '内部资料',
  EXTERNAL: '联网资料',
  EXTERNAL_UNVERIFIED: '待核实',
  UNVERIFIED: '待核实',
}

const SOURCE_ENUM_RE = new RegExp(`\\b(${Object.keys(SOURCE_ENUM_LABELS).join('|')})\\b`, 'g')

const UNCERTAINTY_ENUM_LABELS: Record<string, string> = {
  LOW: '低',
  MEDIUM: '中',
  HIGH: '高',
  VERY_HIGH: '极高',
}

const SCENARIO_ENUM_LABELS: Record<string, string> = {
  BEAR: '悲观',
  BASE: '中性',
  BULL: '乐观',
}

const PERIOD_ENUM_LABELS: Record<string, string> = {
  Q1: '一季报',
  Q2: '中报',
  Q3: '三季报',
  H1: '中报',
  H2: '下半年',
  FY: '年报',
}

const SCENARIO_ENUM_RE = /\b(bear|base|bull)\b/gi
const PERIOD_ENUM_RE = /\b(Q1|Q2|Q3|H1|H2|FY)\b/g
const CURRENCY_ENUM_LABELS: Record<string, string> = { CNY: '人民币', HKD: '港元', USD: '美元' }
const PERIOD_CURRENCY_RE = /\((Q1|Q2|Q3|H1|FY),\s*(CNY|HKD|USD)\)/g

/** 将英文证据/口径枚举映射为中文（P1-06/P2-03），避免主视图出现内部枚举。 */
export function translateSourceEnums(text: string): string {
  if (!text) return text ?? ''
  const withUncertainty = text.replace(
    /不确定性(\s*[：:]\s*|\s*[为是]\s*|\s*)(LOW|MEDIUM|HIGH|VERY_HIGH)\b/g,
    (_, connector: string, level: string) => {
      const label = UNCERTAINTY_ENUM_LABELS[level] ?? level
      const prefix = connector.includes('为') ? '为' : connector.includes('是') ? '是' : '：'
      return `不确定性${prefix}${label}`
    },
  )
  return withUncertainty
    .replace(PERIOD_CURRENCY_RE, (_, period: string, currency: string) =>
      `（${PERIOD_ENUM_LABELS[period] ?? period}，${CURRENCY_ENUM_LABELS[currency] ?? currency}）`)
    .replace(SCENARIO_ENUM_RE, (token) => SCENARIO_ENUM_LABELS[token.toUpperCase()] ?? token)
    .replace(PERIOD_ENUM_RE, (token) => PERIOD_ENUM_LABELS[token] ?? token)
    .replace(SOURCE_ENUM_RE, (token) => SOURCE_ENUM_LABELS[token] ?? token)
}

/** 剥离历史标题中的内部 secid 前缀：`1.601318 财报快照` → `601318 财报快照`。 */
export function stripInternalSecidPrefix(text: string): string {
  return text.replace(/^(?:[012]|116)\.(\d{5,6})\s+/, '$1 ')
}

/** 去掉旧版报告正文末尾的裸编号「证据与引用」附录，由底部引用列表与正文角标承接。 */
export function stripLegacyEvidenceSection(markdown: string): string {
  const lines = (markdown ?? '').split(/\r?\n/)
  const kept: string[] = []
  let skipping = false
  for (const line of lines) {
    const heading = /^##\s+(.*)$/.exec(line.trim())
    if (heading !== null) {
      const title = heading[1].trim()
      skipping = title === '证据与引用' || title === '证据引用'
    }
    if (!skipping) {
      kept.push(line)
    }
  }
  return kept.join('\n').replace(/\n{3,}/g, '\n\n').trim()
}

/** 展示层报告正文清洗：去除旧附录与英文枚举，保留原始 Markdown 供“查看原始文本”。 */
export function normalizeReportMarkdown(markdown: string): string {
  return translateSourceEnums(stripLegacyEvidenceSection(markdown))
}

function looksLikeInternalUid(text: string): boolean {
  const value = text.trim()
  if (value === '') return true
  if (value === 'RAG 片段' || value === '内部资料') return true
  return CITATION_UID_LIKE_RE.test(value) || /^[0-9a-f]{12,}/i.test(value)
}

export interface ReportCitation {
  chunkUid: string
  pageNo: number | null
  sectionPath: string | null
  title?: string | null
  sourceType?: string | null
  asOf?: string | null
  url?: string | null
  snippet?: string | null
}

export interface IndexedReportCitation extends ReportCitation {
  index: number
}

const CITATION_WRAPPER_PREFIX_RE = /^(?:chunk_uid|chunkUid|uid)\s*[:=]\s*/i

/** 剥离模型偶发添加的 `chunk_uid:` / `chunkUid=` / `uid:` 外壳。 */
export function unwrapCitationToken(raw: string): string {
  return (raw ?? '').trim().replace(CITATION_WRAPPER_PREFIX_RE, '').trim()
}

export const CITATION_UID_LIKE_RE =
  /^(?:(?:chunk_uid|chunkUid|uid)\s*[:=]\s*[A-Za-z0-9_.:-]+|(?:fund|findet|seg|web|quote|valhist|ann|div|rag|fetched|fx|doc|task):[A-Za-z0-9_.:-]+|c-[A-Za-z0-9_.:-]+|demo-[A-Za-z0-9_.:-]+|[a-f0-9]{12,}(?:-p\d+-[ct]\d+)?|\S+-p\d+-[ct]\d+)$/i

export const CITATION_BRACKET_SCAN_RE =
  /\[((?:chunk_uid|chunkUid|uid)\s*[:=]\s*[A-Za-z0-9_.:-]+|[A-Za-z0-9][A-Za-z0-9_.:-]{1,96})\]/gi

export function sourceTypeLabel(sourceType?: string | null, chunkUid?: string): string {
  const type = (sourceType ?? '').trim().toUpperCase()
  if (type === 'FUNDAMENTALS') return '财报'
  if (type === 'FINANCIAL_DETAILS') return '三表明细'
  if (type === 'SEGMENT_BREAKDOWN') return '主营构成'
  if (type === 'QUOTE') return '行情'
  if (type === 'VALUATION_HISTORY') return '历史分位'
  if (type === 'DIVIDEND') return '分红'
  if (type === 'ANNOUNCEMENT') return '公告'
  if (type === 'EXTERNAL_WEB') return '网页'
  if (type === 'RAG') return '资料库'

  const uid = (chunkUid ?? '').trim().toLowerCase()
  if (uid.startsWith('fund:')) return '财报'
  if (uid.startsWith('findet:')) return '三表明细'
  if (uid.startsWith('seg:')) return '主营构成'
  if (uid.startsWith('quote:')) return '行情'
  if (uid.startsWith('valhist:')) return '历史分位'
  if (uid.startsWith('div:')) return '分红'
  if (uid.startsWith('ann:')) return '公告'
  if (uid.startsWith('web:') || uid.startsWith('fetched:')) return '网页'
  if (uid.startsWith('rag:') || /-p\d+-[ct]\d+$/i.test(uid)) return '资料库'
  return '来源'
}

export function shortCitationUid(uid: string): string {
  const longHex = uid.match(/^([0-9a-f]{8})[0-9a-f]{24,}(-.+)?$/i)
  if (longHex !== null) {
    return `${longHex[1]}…${longHex[2] ?? ''}`
  }
  return uid.length > 20 ? `${uid.slice(0, 12)}…${uid.slice(-4)}` : uid
}

/**
 * 引用条目的主视图标题（P1-06）：
 * 优先真实文档名；旧 RAG 数据缺失文档名时给出「资料库文档（日期，第 N 页）」可区分标题，
 * 绝不直接展示 `RAG 片段` 或内部 chunk_uid/哈希。
 */
export function formatReportCitationTitle(citation: ReportCitation): string {
  const title = stripInternalSecidPrefix((citation.title ?? '').trim())
  if (title !== '' && !looksLikeInternalUid(title)) {
    return translateSourceEnums(title)
  }
  const uid = (citation.chunkUid ?? '').trim()
  const date = (citation.asOf ?? '').trim() || '日期未标注'
  const page = citation.pageNo !== null ? `第 ${citation.pageNo} 页` : null
  const pageFromUid = /-p(\d+)-[ct]\d+$/i.exec(uid)?.[1]
  const pageLabel = page ?? (pageFromUid !== undefined ? `第 ${Number(pageFromUid)} 页` : null)
  const location = pageLabel !== null ? `${date}，${pageLabel}` : date
  if (uid.startsWith('fund:')) {
    return `财报快照（${date}）`
  }
  if (uid.startsWith('findet:')) {
    return `三表明细（${date}）`
  }
  if (uid.startsWith('seg:')) {
    return `主营构成（${date}）`
  }
  if (uid.startsWith('quote:')) {
    return '实时行情快照'
  }
  if (uid.startsWith('fx:')) {
    return '参考汇率快照'
  }
  if (uid.startsWith('valhist:')) {
    return `历史估值分位（${date}）`
  }
  if (uid.startsWith('div:')) {
    return `分红记录（${date}）`
  }
  if (uid.startsWith('ann:')) {
    return `公司公告（${date}）`
  }
  if (
    uid.startsWith('rag:') ||
    uid.startsWith('doc:') ||
    /-p\d+-[ct]\d+$/i.test(uid) ||
    citation.sourceType?.toUpperCase() === 'RAG' ||
    citation.sourceType?.toUpperCase() === 'DEEP_RESEARCH'
  ) {
    return `资料库文档（${location}）`
  }
  const section = (citation.sectionPath ?? '').trim()
  if (section !== '' && !looksLikeInternalUid(section)) {
    return translateSourceEnums(section)
  }
  return sourceTypeLabel(citation.sourceType, uid)
}

const CITATION_SOURCE_LABELS: Record<string, string> = {
  FUNDAMENTALS: '财报数据',
  FINANCIAL_DETAILS: '三表明细',
  SEGMENT_BREAKDOWN: '主营构成',
  QUOTE: '实时行情',
  VALUATION_HISTORY: '历史估值分位',
  DIVIDEND: '分红记录',
  ANNOUNCEMENT: '公司公告',
  EXTERNAL_WEB: '联网资料',
  RAG: '内部资料库',
  DEEP_RESEARCH: '内部资料库',
  FX: '参考汇率',
}

/**
 * 引用「来源」的中文口径（P1-06）：只给类别名，真实文档名由标题行承担；
 * 历史数据缺少文档名时也绝不回退成 `RAG 片段` 这类工程词。
 */
export function formatReportCitationSource(citation: ReportCitation): string {
  const uid = (citation.chunkUid ?? '').trim().toLowerCase()
  const sourceType = (citation.sourceType ?? '').trim().toUpperCase()
  if (sourceType !== '' && CITATION_SOURCE_LABELS[sourceType] !== undefined) {
    return CITATION_SOURCE_LABELS[sourceType]
  }
  if (uid.startsWith('fund:')) return '财报数据'
  if (uid.startsWith('quote:')) return '实时行情'
  if (uid.startsWith('valhist:')) return '历史估值分位'
  if (uid.startsWith('div:')) return '分红记录'
  if (uid.startsWith('ann:')) return '公司公告'
  if (uid.startsWith('fx:')) return '参考汇率'
  if (uid.startsWith('web:') || uid.startsWith('fetched:')) return '联网资料'
  if (uid.startsWith('rag:') || uid.startsWith('doc:') || /-p\d+-[ct]\d+$/i.test(uid)) {
    return '内部资料库'
  }
  return '公开资料'
}

/**
 * 引用「位置」的中文口径（P1-06）：`sectionPath` 只接受可读章节名，
 * `RAG 片段` 之类内部标记退回页码展示，避免出现“位置：RAG 片段”。
 */
export function formatReportCitationLocation(citation: ReportCitation): string {
  const section = (citation.sectionPath ?? '').trim()
  const usable = section !== '' && !looksLikeInternalUid(section)
  const pageFromUid = /-p(\d+)-[ct]\d+$/i.exec((citation.chunkUid ?? '').trim())?.[1]
  const pageNo = citation.pageNo ?? (pageFromUid !== undefined ? Number(pageFromUid) : null)
  return formatPageSection(pageNo, usable ? section : null)
}

export function buildCitationRegistry(
  markdown: string,
  citations: ReportCitation[],
): {
  indexMap: Map<string, number>
  metaMap: Map<string, IndexedReportCitation>
  orderedCitations: IndexedReportCitation[]
} {
  const byUid = new Map<string, ReportCitation>()
  const suffixCounts = new Map<string, number>()
  const suffixCandidate = new Map<string, string>()

  for (const item of citations) {
    if (!byUid.has(item.chunkUid)) {
      byUid.set(item.chunkUid, item)
      const colonIdx = item.chunkUid.indexOf(':')
      if (colonIdx > 0) {
        const suffix = item.chunkUid.slice(colonIdx + 1).toLowerCase()
        if (suffix.length >= 8) {
          suffixCounts.set(suffix, (suffixCounts.get(suffix) ?? 0) + 1)
          suffixCandidate.set(suffix, item.chunkUid)
        }
      }
    }
  }

  const bySuffix = new Map<string, string>()
  for (const [suffix, count] of suffixCounts.entries()) {
    if (count === 1) {
      const target = suffixCandidate.get(suffix)
      if (target !== undefined) {
        bySuffix.set(suffix, target)
      }
    }
  }

  const resolveCanonical = (rawUid: string): string => {
    if (byUid.has(rawUid)) {
      return rawUid
    }
    const unwrapped = unwrapCitationToken(rawUid)
    if (byUid.has(unwrapped)) {
      return unwrapped
    }
    const fromSuffix = bySuffix.get(unwrapped.toLowerCase())
    if (fromSuffix !== undefined) {
      return fromSuffix
    }
    return unwrapped
  }

  const indexMap = new Map<string, number>()
  const metaMap = new Map<string, IndexedReportCitation>()
  const orderedCitations: IndexedReportCitation[] = []

  const register = (rawUid: string) => {
    const canonicalUid = resolveCanonical(rawUid)
    const existingIndex = indexMap.get(canonicalUid)
    if (existingIndex !== undefined) {
      const existingMeta = metaMap.get(canonicalUid)
      if (existingMeta !== undefined && !indexMap.has(rawUid)) {
        indexMap.set(rawUid, existingIndex)
        metaMap.set(rawUid, existingMeta)
      }
      return
    }
    const nextIndex = orderedCitations.length + 1
    const base = byUid.get(canonicalUid) ?? {
      chunkUid: canonicalUid,
      pageNo: null,
      sectionPath: null,
    }
    const indexed: IndexedReportCitation = { ...base, chunkUid: canonicalUid, index: nextIndex }
    indexMap.set(canonicalUid, nextIndex)
    metaMap.set(canonicalUid, indexed)
    if (rawUid !== canonicalUid) {
      indexMap.set(rawUid, nextIndex)
      metaMap.set(rawUid, indexed)
    }
    orderedCitations.push(indexed)
  }

  for (const match of (markdown ?? '').matchAll(CITATION_BRACKET_SCAN_RE)) {
    const uid = match[1]
    if (uid === 'UNTRUSTED_WEB_DATA') {
      continue
    }
    const unwrapped = unwrapCitationToken(uid)
    if (
      byUid.has(uid) ||
      byUid.has(unwrapped) ||
      bySuffix.has(unwrapped.toLowerCase()) ||
      CITATION_UID_LIKE_RE.test(uid)
    ) {
      register(uid)
    }
  }

  for (const item of citations) {
    register(item.chunkUid)
  }

  return { indexMap, metaMap, orderedCitations }
}

/** 解析 citationsJson：只接受带 chunk_uid 的条目，字段缺失保持 null。 */
export function parseCitations(raw: string | null | undefined): ReportCitation[] {
  if (raw === null || raw === undefined || raw.trim() === '') {
    return []
  }
  try {
    const parsed: unknown = JSON.parse(raw)
    const list = Array.isArray(parsed)
      ? parsed
      : typeof parsed === 'object' && parsed !== null && Array.isArray((parsed as { items?: unknown }).items)
        ? (parsed as { items: unknown[] }).items
        : []
    const items: ReportCitation[] = []
    for (const entry of list) {
      if (entry === null || typeof entry !== 'object') {
        continue
      }
      const record = entry as Record<string, unknown>
      const chunkUid =
        typeof record.chunk_uid === 'string'
          ? record.chunk_uid
          : typeof record.chunkUid === 'string'
            ? record.chunkUid
            : null
      if (chunkUid === null || chunkUid === '') {
        continue
      }
      items.push({
        chunkUid,
        pageNo: typeof record.page_no === 'number' ? record.page_no : null,
        sectionPath: typeof record.section_path === 'string' ? record.section_path : null,
        title: typeof record.title === 'string' ? record.title : null,
        sourceType: typeof record.source_type === 'string' ? record.source_type : null,
        asOf: typeof record.as_of === 'string' ? record.as_of : null,
        url:
          typeof record.url === 'string'
            ? record.url
            : typeof record.sourceUrl === 'string'
              ? record.sourceUrl
              : typeof record.source_url === 'string'
                ? record.source_url
                : null,
        snippet:
          typeof record.snippet === 'string'
            ? record.snippet
            : typeof record.note === 'string' && record.note !== ''
              ? record.note
              : null,
      })
    }
    return items
  } catch {
    return []
  }
}
