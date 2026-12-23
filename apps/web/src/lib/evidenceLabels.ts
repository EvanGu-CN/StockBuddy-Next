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
  FINANCIAL_DETAILS: '三表明细',
  SEGMENT_BREAKDOWN: '主营构成',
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
  financial_details_unavailable: '暂无三表科目明细',
  segment_breakdown_unavailable: '暂无主营构成数据',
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

const AMOUNT_LABELS = '营收|营业收入|归母净利|归母净利润|扣非归母净利润|总市值|市值|成交额|主力净流入|已赚保费|新业务价值'
const ALREADY_FORMATTED_UNITS = new Set(['亿', '亿元', '亿港元', '万', '万元', '万港元'])

/**
 * 将十进制字符串除以 10^places 并按四舍五入保留 2 位小数，全程使用 BigInt 精确运算，
 * 不经过浮点数，避免金额量级错位。
 */
export function formatScaledDecimal(raw: string, places: number): string | null {
  const match = /^(-?)(\d+)(?:\.(\d+))?$/.exec(raw.trim())
  if (!match) return null
  const negative = match[1] === '-'
  const intPart = match[2]
  const fracPart = match[3] ?? ''
  const numerator = BigInt(intPart + fracPart)
  const divisorExp = fracPart.length + places - 2
  let scaled: bigint
  if (divisorExp <= 0) {
    scaled = numerator * 10n ** BigInt(-divisorExp)
  } else {
    const divisor = 10n ** BigInt(divisorExp)
    const quotient = numerator / divisor
    const remainder = numerator % divisor
    scaled = remainder * 2n >= divisor ? quotient + 1n : quotient
  }
  const whole = scaled / 100n
  const fraction = (scaled % 100n).toString().padStart(2, '0')
  const wholeText = whole.toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  const sign = negative && scaled !== 0n ? '-' : ''
  return `${sign}${wholeText}.${fraction}`
}

function magnitudeOf(raw: string): 'yi' | 'wan' | 'small' {
  const integerDigits = raw.replace('-', '').split('.')[0].replace(/^0+/, '')
  if (integerDigits.length >= 9) return 'yi'
  if (integerDigits.length >= 5) return 'wan'
  return 'small'
}

/**
 * 证据片段金额展示兜底：仅转换未经格式化的原始元金额（如 `700281340000` → `7,002.81 亿`）。
 * 已带 `亿/万` 单位或已含千分位的值原样保留，保证幂等且不会出现 `7.00,281.34亿` 这类错位。
 */
export function formatEvidenceSnippet(raw: string | null | undefined): string {
  const text = (raw ?? '').trim()
  if (!text) return ''
  const amountPattern = new RegExp(
    `(${AMOUNT_LABELS})=(-?[0-9][0-9,]*(?:\\.[0-9]+)?)(\\s*(?:亿港元|亿元|亿|万港元|万元|万|港元|元))?`,
    'g',
  )
  return text.replace(
    amountPattern,
    (whole: string, label: string, numStr: string, unitRaw?: string) => {
      const unit = (unitRaw ?? '').trim()
      if (ALREADY_FORMATTED_UNITS.has(unit) || numStr.includes(',')) {
        return whole
      }
      const currencySuffix = unit === '港元' ? '港元' : ''
      const magnitude = magnitudeOf(numStr)
      if (magnitude === 'small') {
        const formatted = formatScaledDecimal(numStr, 0)
        return `${label}=${formatted ?? numStr}${unit}`
      }
      const places = magnitude === 'yi' ? 8 : 4
      const suffix = magnitude === 'yi' ? ` 亿${currencySuffix}` : ` 万${currencySuffix}`
      const formatted = formatScaledDecimal(numStr, places)
      return `${label}=${formatted ?? numStr}${suffix}`
    },
  ).replace(
    /(每股净资产|EPS|ROE\(%?\)|营收同比\(%?\)|净利同比\(%?\)|毛利率\(%?\)|净利率\(%?\))=(-?\d+\.\d{3,})/g,
    (_, label: string, numStr: string) => {
      const n = Number(numStr)
      return Number.isFinite(n) ? `${label}=${n.toFixed(2)}` : `${label}=${numStr}`
    },
  ).replace(
    /\((Q1|Q2|Q3|H1|FY),\s*(CNY|HKD|USD)\)/g,
    (_, period: string, currency: string) => {
      const periodLabels: Record<string, string> = { Q1: '一季报', Q2: '中报', Q3: '三季报', H1: '中报', FY: '年报' }
      const currencyLabels: Record<string, string> = { CNY: '人民币', HKD: '港元', USD: '美元' }
      return `（${periodLabels[period] ?? period}，${currencyLabels[currency] ?? currency}）`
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
  const rawTitle = (cite.documentTitle || cite.title || cite.fileName || '').trim()
  const title = rawTitle.replace(/^(?:[012]|116)\.(\d{5,6})\s+/, '$1 ')
  if (title && title !== 'RAG 片段' && title !== '内部资料' && !/^[0-9a-f]{12,}/i.test(title)) {
    return title
  }
  const uid = (cite.chunkUid ?? '').trim()
  if (uid.startsWith('fund:')) {
    const parts = uid.split(':')
    const date = parts[3] ?? ''
    return date ? `财报快照（${date}）` : '财报快照'
  }
  if (uid.startsWith('findet:')) {
    return '三表核心科目明细'
  }
  if (uid.startsWith('seg:')) {
    return '主营业务构成'
  }
  if (uid.startsWith('quote:')) {
    return '实时行情快照'
  }
  if (uid.startsWith('fx:')) {
    return '参考汇率快照'
  }
  const pageMatch = /-p(\d+)-[ct]\d+$/i.exec(uid)
  if (pageMatch !== null) {
    return `资料库文档（第 ${Number(pageMatch[1])} 页）`
  }
  if (uid.startsWith('rag:') || uid.startsWith('doc:')) {
    return '资料库文档'
  }
  if (cite.sourceType) {
    return evidenceSourceLabel(cite.sourceType)
  }
  return typeof index === 'number' ? `引用资料 ${index + 1}` : '引用资料'
}
