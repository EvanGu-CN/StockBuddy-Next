import type { Market, ResearchLibraryItem } from '../api/types'
import { stripExamplePrefix } from './demo'
import { formatMoneyPrice } from './format'
import { displayStockCode } from './stockCode'

export const RESEARCH_SOURCE_LABELS: Record<string, string> = {
  VALUATION: 'AI 估值',
  DEEP_RESEARCH: '深度研报',
  DISCOVERY: '发现机会',
  NEWS_DIGEST: '自选动态',
  ASK_DYP: '问段永平',
  IMPORT: '手工导入',
}

const LEGACY_TITLE_RE = /^(A_SHARE|HK_STOCK)\s+((?:[012]|116)\.\d{5,6})\s*(.*)$/

/**
 * 规范化成果标题：剥离【示例】前缀，并将历史遗留的 `A_SHARE 1.601318 投研报告`
 * 映射为可读的中文股票名或通用代码标题。
 */
export function formatResearchTitle(
  title: string | null | undefined,
  market: Market,
  secid: string,
  stockName?: string | null,
): { text: string; isExample: boolean } {
  const { text, isExample } = stripExamplePrefix(title ?? '')
  const trimmed = text.trim()
  const legacyMatch = LEGACY_TITLE_RE.exec(trimmed)
  if (legacyMatch !== null) {
    const suffix = legacyMatch[3]?.trim() || '投研报告'
    const marketText = market === 'A_SHARE' ? 'A股' : '港股'
    const label = stockName?.trim() || `${marketText} ${displayStockCode(secid)}`
    return { text: `${label} · ${suffix}`, isExample }
  }
  return { text: trimmed || `${stockName?.trim() || displayStockCode(secid)} · 投研报告`, isExample }
}

const LEGACY_VALUATION_SUMMARY_RE = /^加权现值\s+(-?\d+(?:\.\d+)?)\s+(CNY|HKD|USD)$/

/** 规范化成果列表摘要，确保估值金额带有币种符号、千分位与统一小数位。 */
export function formatLibrarySummary(item: Pick<ResearchLibraryItem, 'sourceType' | 'summary'>): string | null {
  if (item.summary === null || item.summary === undefined) {
    return null
  }
  const clean = stripExamplePrefix(item.summary).text.trim()
  if (clean === '') {
    return null
  }
  if (item.sourceType === 'VALUATION') {
    const match = LEGACY_VALUATION_SUMMARY_RE.exec(clean)
    if (match !== null) {
      return `加权现值 ${formatMoneyPrice(match[1], match[2])}`
    }
  }
  return clean
}
