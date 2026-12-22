/**
 * 统一数字、金额、百分比与时间格式化。
 * 口径：缺失值一律返回 `EMPTY`（—），不补零、不估算；时间统一按 Asia/Shanghai 展示。
 */

export const EMPTY = '—'

export type NumericInput = number | string | null | undefined
export type DateInput = string | number | Date | null | undefined

function toNumber(value: NumericInput): number | null {
  if (value === null || value === undefined || value === '') {
    return null
  }
  const parsed = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

function toDate(value: DateInput): Date | null {
  if (value === null || value === undefined || value === '') {
    return null
  }
  if (value instanceof Date) {
    return Number.isNaN(value.getTime()) ? null : value
  }
  if (typeof value === 'string') {
    let normalized = value.trim()
    if (normalized === '') {
      return null
    }
    // Java LocalDateTime/Instant 可能带纳秒小数位，截断到毫秒以确保各浏览器稳定解析。
    normalized = normalized.replace(/(\.\d{3})\d+/, '$1')
    // 将 "2026-12-19 22:06:53" 转为 ISO 形式，避免部分环境解析差异。
    if (/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(normalized)) {
      normalized = normalized.replace(' ', 'T')
    }
    const date = new Date(normalized)
    return Number.isNaN(date.getTime()) ? null : date
  }
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? null : date
}

export function formatNumber(value: NumericInput, digits = 2): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  return parsed.toLocaleString('zh-CN', {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
  })
}

function currencySymbol(currency?: string | null): string {
  return currency === 'CNY' ? '¥' : currency === 'HKD' ? 'HK$' : currency === 'USD' ? '$' : ''
}

export function priceDigitsForCurrency(currency?: string | null, value?: NumericInput): number {
  const parsed = toNumber(value)
  if (currency === 'HKD' && parsed !== null && Math.abs(parsed) < 1) {
    return 3
  }
  return 2
}

export function formatPrice(value: NumericInput, currency?: string | null): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  return formatNumber(parsed, priceDigitsForCurrency(currency, parsed))
}

export function formatMoney(value: NumericInput, currency?: string | null, digits = 2): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  const normalized = Object.is(parsed, -0) ? 0 : parsed
  const sign = normalized < 0 ? '-' : ''
  return `${sign}${currencySymbol(currency)}${formatNumber(Math.abs(normalized), digits)}`
}

export function formatMoneyPrice(value: NumericInput, currency?: string | null): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  return formatMoney(parsed, currency, priceDigitsForCurrency(currency, parsed))
}

/** 成交额 / 市值 / 主力净流入 / 财报金额：按亿 / 万缩写，负号位于币种符号前，缺失一律 —。 */
export function formatCompactMoney(value: NumericInput, currency?: string | null, digits = 2): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  const normalized = Object.is(parsed, -0) ? 0 : parsed
  const sign = normalized < 0 ? '-' : ''
  const abs = Math.abs(normalized)
  const divisor = abs >= 1e8 ? 1e8 : abs >= 1e4 ? 1e4 : 1
  const unit = abs >= 1e8 ? ' 亿' : abs >= 1e4 ? ' 万' : ''
  return `${sign}${currencySymbol(currency)}${formatNumber(abs / divisor, digits)}${unit}`
}

export function formatPct(value: NumericInput, digits = 2): string {
  const formatted = formatNumber(value, digits)
  return formatted === EMPTY ? EMPTY : `${formatted}%`
}

export function formatSignedPct(value: NumericInput, digits = 2): string {
  const parsed = toNumber(value)
  if (parsed === null) {
    return EMPTY
  }
  return `${parsed > 0 ? '+' : ''}${formatNumber(parsed, digits)}%`
}

/**
 * 涨跌颜色唯一口径：红涨、绿跌、零中性。
 * 所有行情涨跌、折溢价、盈亏都走这里，避免各页 rose/red/emerald 混用。
 */
export function trendClass(value: NumericInput): string {
  const parsed = toNumber(value)
  if (parsed === null || parsed === 0) {
    return 'text-fg-muted'
  }
  return parsed > 0 ? 'text-up' : 'text-down'
}

const dateTimeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
})

const dateFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
})

export function formatDateTime(value: DateInput): string {
  const date = toDate(value)
  return date === null ? EMPTY : dateTimeFormatter.format(date)
}

export function formatDate(value: DateInput): string {
  const date = toDate(value)
  return date === null ? EMPTY : dateFormatter.format(date)
}

/**
 * 流水上下文去重（P1-11）：会话标题常以标的名称开头，
 * 直接拼接会得到「问段永平 · 中国平安 · 中国平安 · …」，这里剥离已出现过的前缀。
 */
export function compactContextParts(parts: Array<string | null | undefined>): string[] {
  const result: string[] = []
  for (const raw of parts) {
    let part = (raw ?? '').trim()
    if (part === '') continue
    for (const existing of result) {
      if (part === existing) {
        part = ''
        break
      }
      if (part.startsWith(existing)) {
        part = part.slice(existing.length).replace(/^[\s·,，、:：-]+/, '').trim()
      }
    }
    if (part === '' || result.includes(part)) continue
    result.push(part)
  }
  return result
}

/**
 * 规范化历史持仓体检报告 Markdown 展示：
 * - 将 `生成时间：2026-12-19T22:06:53.991036100` 转为 `2026/12/19 22:06`
 * - 将 `HHI 10000.00` 转为千分位整数 `HHI 10,000`
 * - 为表格与币种正文中的大额裸小数（如 `476740.00`）补充千分位
 */
export function normalizeHealthReportMarkdown(markdown: string | null | undefined): string {
  if (!markdown) {
    return ''
  }
  return markdown
    .replace(
      /(生成时间[：:]\s*)(\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:?\d{2})?)/g,
      (_, prefix: string, raw: string) => `${prefix}${formatDateTime(raw)}`,
    )
    .replace(
      /HHI\s+(\d+(?:\.\d+)?)/g,
      (_, raw: string) => {
        const parsed = Number(raw)
        if (!Number.isFinite(parsed)) {
          return `HHI ${raw}`
        }
        return `HHI ${formatNumber(Math.round(parsed), 0)}`
      },
    )
    .replace(
      /(?<![A-Za-z0-9.,-])(-?\d{4,}\.\d{2})(?![%\dA-Za-z])/g,
      (_, raw: string) => {
        const parsed = Number(raw)
        return Number.isFinite(parsed) ? formatNumber(parsed, 2) : raw
      },
    )
}
