import type { Market } from '../api/types'

export interface ResearchSubject {
  market: Market
  secid: string
  stockName: string
  currency?: string
}

export type RagSourceType =
  | 'ANNUAL_REPORT'
  | 'INTERIM_REPORT'
  | 'QUARTERLY_REPORT'
  | 'ANNOUNCEMENT'
  | 'OTHER'

export const MAX_PDF_BYTES = 20 * 1024 * 1024

export const RAG_SOURCE_TYPES: readonly { value: RagSourceType; label: string }[] = [
  { value: 'ANNUAL_REPORT', label: '年报' },
  { value: 'INTERIM_REPORT', label: '中报' },
  { value: 'QUARTERLY_REPORT', label: '季报' },
  { value: 'ANNOUNCEMENT', label: '公告' },
  { value: 'OTHER', label: '其他' },
]

export const QUICK_FISCAL_PERIODS = ['2025A', '2025H1', '2024A', '2024H1', '2023A'] as const

const SOURCE_TYPE_LABELS: Record<string, string> = {
  ANNUAL_REPORT: '年报',
  INTERIM_REPORT: '中报',
  QUARTERLY_REPORT: '季报',
  ANNOUNCEMENT: '公告',
  OTHER: '其他',
}

export function sourceTypeLabel(sourceType: string | null | undefined): string {
  if (!sourceType) {
    return '其他'
  }
  return SOURCE_TYPE_LABELS[sourceType.toUpperCase()] ?? sourceType
}

export function marketLabel(market: Market): string {
  return market === 'HK_STOCK' ? '港股' : 'A 股'
}

export function marketShortTag(market: Market): string {
  return market === 'HK_STOCK' ? 'H' : 'A'
}

export function currencyOfMarket(market: Market): 'CNY' | 'HKD' {
  return market === 'HK_STOCK' ? 'HKD' : 'CNY'
}

export function displayCodeFromSecid(secid: string): string {
  return secid.replace(/^(?:[012]|116)\./, '')
}

export function subjectKey(market: Market, secid: string): string {
  return `${market}:${secid}`
}

export function formatFileSize(bytes: number): string {
  if (bytes >= 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
  }
  return `${Math.max(1, Math.round(bytes / 1024))} KB`
}

export function validatePdfFile(file: File): string | null {
  if (!file.name.toLowerCase().endsWith('.pdf')) {
    return '仅支持 PDF 格式文件（.pdf）'
  }
  if (file.size <= 0) {
    return '请上传非空 PDF 文件'
  }
  if (file.size > MAX_PDF_BYTES) {
    return '单文件不得超过 20MB'
  }
  return null
}

export function isValidSecidForMarket(market: Market, secid: string): boolean {
  const trimmed = secid.trim()
  return market === 'HK_STOCK' ? /^116\.\d{5}$/.test(trimmed) : /^[012]\.\d{6}$/.test(trimmed)
}

export interface ParsedPdfMeta {
  sourceType: RagSourceType
  fiscalPeriod: string
  title: string
  stockKeyword: string | null
  matchedKnownSubjects: ResearchSubject[]
}

const NAME_SUFFIX_PATTERN = /(?:股份有限公司|有限公司|股份|集团|控股|银行)$/
const FILENAME_STOPWORDS_PATTERN =
  /年度报告|年报|中期业绩|中期报告|半年度报告|半年报|中报|第一季度|第三季度|季度报告|季报|业绩|公告|通知|摘要|正文|全文|修订版|更新版|关于|股份有限公司|有限公司|股份|集团|控股|annual|interim|quarterly|report/gi

function extractShortAliases(stockName: string): string[] {
  const trimmed = stockName.trim()
  if (trimmed.length < 2) {
    return []
  }
  const aliases = new Set<string>([trimmed])
  const stripped = trimmed.replace(NAME_SUFFIX_PATTERN, '').trim()
  if (stripped.length >= 2) {
    aliases.add(stripped)
  }
  if (trimmed.startsWith('中国') && trimmed.length >= 4) {
    const withoutCn = trimmed.slice(2)
    if (withoutCn.length >= 2) {
      aliases.add(withoutCn)
    }
  }
  return Array.from(aliases)
}

function dedupeSubjects(subjects: ResearchSubject[]): ResearchSubject[] {
  const seen = new Set<string>()
  const result: ResearchSubject[] = []
  for (const item of subjects) {
    const key = subjectKey(item.market, item.secid)
    if (!seen.has(key)) {
      seen.add(key)
      result.push(item)
    }
  }
  return result
}

/**
 * 从 PDF 文件名智能解析文档类型、财期、规范标题及潜在标的线索（A/H 实体不合并）。
 */
export function parsePdfFileName(
  fileName: string,
  knownSubjects: ResearchSubject[],
): ParsedPdfMeta {
  const base = fileName.replace(/\.pdf$/i, '').trim()
  const lower = base.toLowerCase()

  const yearMatch = base.match(/(20[1-3]\d)/)
  const year = yearMatch ? yearMatch[1] : ''
  const defaultYear = year || String(new Date().getFullYear() - 1)

  let sourceType: RagSourceType = 'ANNOUNCEMENT'
  let fiscalPeriod = year ? `${year}A` : ''
  let title = base || '公告文档'

  if (/年报|年度报告|annual/i.test(base)) {
    sourceType = 'ANNUAL_REPORT'
    fiscalPeriod = `${defaultYear}A`
    title = `${defaultYear} 年年度报告`
  } else if (/中报|中期|半年度|半年报|h1|interim/i.test(base)) {
    sourceType = 'INTERIM_REPORT'
    fiscalPeriod = `${defaultYear}H1`
    title = `${defaultYear} 年中期报告`
  } else if (/一季|1q|q1/i.test(lower)) {
    sourceType = 'QUARTERLY_REPORT'
    fiscalPeriod = `${defaultYear}Q1`
    title = `${defaultYear} 年第一季度报告`
  } else if (/三季|3q|q3/i.test(lower)) {
    sourceType = 'QUARTERLY_REPORT'
    fiscalPeriod = `${defaultYear}Q3`
    title = `${defaultYear} 年第三季度报告`
  } else if (/季报|quarterly/i.test(lower)) {
    sourceType = 'QUARTERLY_REPORT'
    fiscalPeriod = `${defaultYear}Q1`
    title = `${defaultYear} 年季度报告`
  } else if (year !== '' && !/公告|通知|函|摘要/.test(base)) {
    sourceType = 'ANNUAL_REPORT'
    fiscalPeriod = `${year}A`
    title = `${year} 年年度报告`
  }

  // 1. 提取数字代码线索（6位 A 股或 5位港股）
  const codeA = base.match(/(?:^|\D)([036]\d{5})(?=\D|$)/)?.[1] ?? null
  const codeHk = base.match(/(?:^|\D)(0\d{4})(?=\D|$)/)?.[1] ?? null
  const matchedCode = codeA ?? codeHk

  // 2. 在已知标的（自选 + 已有资料库）中匹配代码或名称/简称，保留全部 A/H 候选
  const matched: ResearchSubject[] = []
  let matchedNameCue: string | null = null

  for (const candidate of knownSubjects) {
    const code = displayCodeFromSecid(candidate.secid)
    if (matchedCode !== null && code === matchedCode) {
      matched.push(candidate)
      continue
    }
    if (lower.includes(code.toLowerCase())) {
      matched.push(candidate)
      continue
    }
    const aliases = extractShortAliases(candidate.stockName)
    const hitAlias = aliases.find((alias) => lower.includes(alias.toLowerCase()))
    if (hitAlias !== undefined) {
      matched.push(candidate)
      if (matchedNameCue === null) {
        matchedNameCue = hitAlias
      }
    }
  }

  // 3. 提取关键词供在线 resolve 补全未加入自选或 A/H 对偶实体
  let stockKeyword: string | null = matchedCode ?? matchedNameCue
  if (stockKeyword === null) {
    const cleaned = base
      .replace(/20[1-3]\d/g, ' ')
      .replace(FILENAME_STOPWORDS_PATTERN, ' ')
      .replace(/[A-Za-z0-9_.\-()（）【】[\]·\s]+/g, ' ')
      .trim()
    const cnMatch = cleaned.match(/[\u4e00-\u9fa5]{2,8}/)
    if (cnMatch) {
      stockKeyword = cnMatch[0]
    }
  }

  return {
    sourceType,
    fiscalPeriod,
    title,
    stockKeyword,
    matchedKnownSubjects: dedupeSubjects(matched),
  }
}
