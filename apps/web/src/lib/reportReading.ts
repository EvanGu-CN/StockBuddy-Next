import type { ReportSection } from '../api/types'

/**
 * 把研报正文按「观察 → 指标 → 趋势 → 来源」重排。
 *
 * 只做标题归组，不改写任何正文；未识别的段落统一进「其他」，没有对应标题时该段不渲染，
 * 从而避免为了凑齐四段而复制正文。
 */
const RULES: { key: ReportSection['key']; title: string; markers: string[] }[] = [
  { key: 'observation', title: '观察', markers: ['观察', '摘要', '结论', '研究问题', '行情', '概览'] },
  { key: 'metrics', title: '指标', markers: ['指标', '财务', '数字', '估值', '计算', '比率'] },
  { key: 'trend', title: '趋势', markers: ['趋势', '经营', '成长', '预测', '计划', '产能', '收入'] },
  { key: 'sources', title: '来源', markers: ['来源', '证据', '引用', '公告', '披露', '引用覆盖'] },
]

function classify(heading: string): ReportSection['key'] {
  for (const rule of RULES) {
    if (rule.markers.some((marker) => heading.includes(marker))) {
      return rule.key
    }
  }
  return 'other'
}

export function splitReportSections(markdown: string): ReportSection[] {
  const lines = (markdown ?? '').split('\n')
  const buckets = new Map<ReportSection['key'], string[]>()
  const order: ReportSection['key'][] = ['observation', 'metrics', 'trend', 'sources', 'other']
  let current: ReportSection['key'] = 'other'
  let hasHeading = false

  for (const line of lines) {
    const match = /^##\s+(.*)$/.exec(line)
    if (match !== null) {
      hasHeading = true
      current = classify(match[1])
      continue
    }
    if (/^#\s+/.test(line)) {
      // 一级标题（报告名）不作为分段，正文里已经单独展示
      continue
    }
    const bucket = buckets.get(current) ?? []
    bucket.push(line)
    buckets.set(current, bucket)
  }

  if (!hasHeading) {
    return [{ key: 'other', title: '正文', body: markdown.trim() }]
  }

  const sections: ReportSection[] = []
  for (const key of order) {
    const body = (buckets.get(key) ?? []).join('\n').trim()
    if (body === '') {
      continue
    }
    const rule = RULES.find((entry) => entry.key === key)
    sections.push({ key, title: rule?.title ?? '其他', body })
  }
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
