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
  const date = value instanceof Date ? value : new Date(value)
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

export function formatMoney(value: NumericInput, currency?: string | null, digits = 2): string {
  const formatted = formatNumber(value, digits)
  if (formatted === EMPTY) {
    return EMPTY
  }
  const symbol = currency === 'CNY' ? '¥' : currency === 'HKD' ? 'HK$' : currency === 'USD' ? '$' : ''
  return `${symbol}${formatted}`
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
  if (parsed === null) {
    return 'text-slate-400'
  }
  if (parsed === 0) {
    return 'text-slate-300'
  }
  return parsed > 0 ? 'text-red-400' : 'text-emerald-400'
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
