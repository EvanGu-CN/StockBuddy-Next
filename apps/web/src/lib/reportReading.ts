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
