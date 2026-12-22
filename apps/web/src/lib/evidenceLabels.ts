/**
 * Shared Chinese labels and formatters for evidence sources, trust levels,
 * retrieval diagnostics, and deduplicated page/section captions (P1-06).
 */
export const SOURCE_TYPE_LABELS: Record<string, string> = {
  ANNUAL_REPORT: '年报',
  INTERIM_REPORT: '中报',
  QUARTERLY_REPORT: '季报',
  ANNOUNCEMENT: '公告',
  RESEARCH: '研报',
  DEEP_RESEARCH: '深度研报',
  OTHER: '文档资料',
  RAG: '内部资料',
  FUNDAMENTALS: '财报数据',
  EXTERNAL_WEB: '联网资料',
  WEB: '联网资料',
  WEB_SEARCH: '联网资料',
  QUOTE: '实时行情',
  FX: '参考汇率',
  DIVIDEND: '分红记录',
  VALUATION_HISTORY: '历史估值',
  NEWS: '资讯',
  TASK: '任务资料',
}

export function evidenceSourceLabel(sourceType: string | null | undefined): string {
  if (!sourceType) return '参考资料'
  const key = sourceType.trim().toUpperCase()
  return SOURCE_TYPE_LABELS[key] ?? '参考资料'
}

export const TRUST_LEVEL_LABELS: Record<string, string> = {
  OFFICIAL: '官方披露',
  FILED: '官方披露',
  FILED_FACT: '官方披露',
  OFFICIAL_DISCLOSURE: '官方披露',
  INTERNAL: '内部资料',
  USER_DOC: '内部资料',
  EXTERNAL: '联网资料',
  EXTERNAL_UNVERIFIED: '待核实',
  UNVERIFIED: '待核实',
  WEB: '待核实',
}

export function evidenceTrustLabel(trustLevel: string | null | undefined): string {
  if (!trustLevel) return '参考来源'
  const key = trustLevel.trim().toUpperCase()
  return TRUST_LEVEL_LABELS[key] ?? '参考来源'
}

const PROVIDER_SKIP_REASON_LABELS: Record<string, string> = {
  not_needed_for_a_share: 'A 股无需汇率换算',
  no_api_key: '未配置联网搜索密钥',
  no_search_provider: '未启用联网搜索',
  no_rag_provider: '未启用文档库检索',
  no_fundamental_provider: '财报数据源未启用',
  no_fx_provider: '汇率数据源未启用',
  no_quote_provider: '行情数据源未启用',
  rag_empty_for_entity: '暂无该标的内部文档',
  valuation_history_unavailable: '暂无历史估值序列',
  dividend_empty: '暂无分红记录',
  fundamentals_empty: '暂无财报记录',
  fx_unavailable: '暂无法获取参考汇率',
  quote_unavailable: '暂无法获取行情',
  unsupported_market: '当前市场暂不支持',
  DEMO_REFUSAL_SAMPLE: '演示拒答样本已跳过',
  missing_scope: '缺少标的标识',
}

export function providerReasonLabel(code: string | null | undefined): string {
  if (!code) return '未触发'
  const trimmed = code.trim()
  if (PROVIDER_SKIP_REASON_LABELS[trimmed]) {
    return PROVIDER_SKIP_REASON_LABELS[trimmed]
  }
  const colonIdx = trimmed.indexOf(':')
  if (colonIdx > 0) {
    const reason = trimmed.slice(colonIdx + 1).trim()
    if (PROVIDER_SKIP_REASON_LABELS[reason]) {
      return PROVIDER_SKIP_REASON_LABELS[reason]
    }
    return reason
  }
  return trimmed
}

/**
 * Deduplicate captions like sectionPath="第1页" + pageNo=1 -> "第 1 页".
 */
export function formatPageSection(
  pageNo: number | null | undefined,
  sectionPath: string | null | undefined,
): string {
  const section = (sectionPath ?? '').trim()
  const hasPage = typeof pageNo === 'number' && Number.isFinite(pageNo) && pageNo > 0
  if (hasPage && section) {
    const compact = section.replace(/\s+/g, '')
    if (compact === `第${pageNo}页`) {
      return `第 ${pageNo} 页`
    }
    return `${section} · 第 ${pageNo} 页`
  }
  if (hasPage) return `第 ${pageNo} 页`
  if (section) return section
  return '未标注章节'
}

/**
 * Fallback display formatter for legacy stored [fund:...] snippets containing raw yuan / long floats.
 */
export function formatEvidenceSnippet(raw: string | null | undefined): string {
  const text = (raw ?? '').trim()
  if (!text) return ''
  return text.replace(
    /(营收|营业收入|归母净利|归母净利润|扣非归母净利润)=(-?\d+(?:\.\d+)?)/g,
    (_, label: string, numStr: string) => {
      const n = Number(numStr)
      if (!Number.isFinite(n)) return `${label}=${numStr}`
      if (Math.abs(n) >= 1e7) {
        return `${label}=${(n / 1e8).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} 亿`
      }
      return `${label}=${n.toFixed(2)}`
    },
  ).replace(
    /(每股净资产|EPS|ROE\(%?\)|营收同比\(%?\)|净利同比\(%?\)|毛利率\(%?\)|净利率\(%?\))=(-?\d+\.\d{3,})/g,
    (_, label: string, numStr: string) => {
      const n = Number(numStr)
      return Number.isFinite(n) ? `${label}=${n.toFixed(2)}` : `${label}=${numStr}`
    },
  )
}

/**
 * Friendly display title for a citation entry, hiding raw hashes when a title exists.
 */
export function formatCitationDisplayTitle(
  cite: { chunkUid?: string | null; title?: string | null; fileName?: string | null; documentTitle?: string | null; sourceType?: string | null },
  index?: number,
): string {
  const title = (cite.documentTitle || cite.title || cite.fileName || '').trim()
  if (title && title !== 'RAG 片段') {
    return title
  }
  const uid = (cite.chunkUid ?? '').trim()
  if (uid.startsWith('fund:')) {
    const parts = uid.split(':')
    const date = parts[3] ?? ''
    return date ? `财报快照（${date}）` : '财报快照'
  }
  if (uid.startsWith('quote:')) {
    return '实时行情快照'
  }
  if (uid.startsWith('fx:')) {
    return '参考汇率快照'
  }
  if (cite.sourceType) {
    return evidenceSourceLabel(cite.sourceType)
  }
  return typeof index === 'number' ? `引用资料 ${index + 1}` : '引用资料'
}
