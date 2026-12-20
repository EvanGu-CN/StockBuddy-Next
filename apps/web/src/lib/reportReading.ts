import type { ReportSection } from '../api/types'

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

export const CITATION_UID_LIKE_RE =
  /^(?:(?:fund|web|quote|valhist|ann|div|rag|fetched):[A-Za-z0-9_.:-]+|c-[A-Za-z0-9_.:-]+|demo-[A-Za-z0-9_.:-]+|[a-f0-9]{12,}(?:-p\d+-[ct]\d+)?|\S+-p\d+-[ct]\d+)$/i

export const CITATION_BRACKET_SCAN_RE = /\[([A-Za-z0-9][A-Za-z0-9_.:-]{1,96})\]/g

export function sourceTypeLabel(sourceType?: string | null, chunkUid?: string): string {
  const type = (sourceType ?? '').trim().toUpperCase()
  if (type === 'FUNDAMENTALS') return '财报'
  if (type === 'QUOTE') return '行情'
  if (type === 'VALUATION_HISTORY') return '历史分位'
  if (type === 'DIVIDEND') return '分红'
  if (type === 'ANNOUNCEMENT') return '公告'
  if (type === 'EXTERNAL_WEB') return '网页'
  if (type === 'RAG') return '资料库'

  const uid = (chunkUid ?? '').trim().toLowerCase()
  if (uid.startsWith('fund:')) return '财报'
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

export function buildCitationRegistry(
  markdown: string,
  citations: ReportCitation[],
): {
  indexMap: Map<string, number>
  metaMap: Map<string, IndexedReportCitation>
  orderedCitations: IndexedReportCitation[]
} {
  const byUid = new Map<string, ReportCitation>()
  for (const item of citations) {
    if (!byUid.has(item.chunkUid)) {
      byUid.set(item.chunkUid, item)
    }
  }

  const indexMap = new Map<string, number>()
  const metaMap = new Map<string, IndexedReportCitation>()
  const orderedCitations: IndexedReportCitation[] = []

  const register = (uid: string) => {
    if (indexMap.has(uid)) {
      return
    }
    const nextIndex = orderedCitations.length + 1
    const base = byUid.get(uid) ?? {
      chunkUid: uid,
      pageNo: null,
      sectionPath: null,
    }
    const indexed: IndexedReportCitation = { ...base, index: nextIndex }
    indexMap.set(uid, nextIndex)
    metaMap.set(uid, indexed)
    orderedCitations.push(indexed)
  }

  for (const match of (markdown ?? '').matchAll(CITATION_BRACKET_SCAN_RE)) {
    const uid = match[1]
    if (uid === 'UNTRUSTED_WEB_DATA') {
      continue
    }
    if (byUid.has(uid) || CITATION_UID_LIKE_RE.test(uid)) {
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
