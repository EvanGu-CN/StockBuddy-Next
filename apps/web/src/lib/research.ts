import type { Market, ResearchLibraryItem } from '../api/types'
import { stripExamplePrefix } from './demo.ts'
import { formatMoneyPrice } from './format.ts'
import { translateSourceEnums } from './reportReading.ts'
import { displayStockCode } from './stockCode.ts'

const INTERNAL_CITATION_MARKER_RE =
  /\[(?:chunk_uid|chunkUid|uid)\s*[:=]\s*[^\]\s]+\]|\[(?:quote|fund|doc|rag|web|fx|ann|div|valhist|fetched|task):[^\]\s]+\]|\[(?:c|demo)-[A-Za-z0-9_.:-]+\]|\[[0-9a-fA-F]{12,}(?:-p\d+-[ct]\d+)?\]/gi

/**
 * 历史摘要可能在引用标记中间被截断（如 `… [fund:b6e8`），
 * 这类半截标记没有右括号，需在展示前单独清掉（P1-06）。
 */
const DANGLING_CITATION_MARKER_RE =
  /\[(?:(?:chunk_uid|chunkUid|uid)\s*[:=]\s*[^\]\s]*|(?:quote|fund|doc|rag|web|fx|ann|div|valhist|fetched|task):[^\]\s]*)$/i

/** 清理摘要中的内部引用标记与英文枚举，保证列表/抽屉主视图不暴露内部 ID。 */
export function cleanReportSummary(raw: string | null | undefined): string {
  return translateSourceEnums(
    (raw ?? '').replace(INTERNAL_CITATION_MARKER_RE, '').replace(DANGLING_CITATION_MARKER_RE, ''),
  )
    .replace(/\s+([，。；：、）])/g, '$1')
    .replace(/\s{2,}/g, ' ')
    .trim()
}

export const RESEARCH_SOURCE_LABELS: Record<string, string> = {
  VALUATION: 'AI 估值',
  DEEP_RESEARCH: '深度研报',
  DISCOVERY: '发现机会',
  NEWS_DIGEST: '自选动态',
  ASK_DYP: '问段永平',
  IMPORT: '手工导入',
}

const LEGACY_TITLE_RE =
  /^(A_SHARE|HK_STOCK|A股|港股)\s+((?:[012]|116)\.\d{5,6}|\d{5,6})\s*(.*)$/

/**
 * 规范化成果标题（P2-04）：
 * - 剥离【示例】前缀；
 * - 历史遗留的 `A_SHARE 1.601318 投研报告` / `A股 601318 投研报告` 映射为
 *   `中国平安 · 投研报告（2026-12-18）`，查不到名称时退回 `601318 · 投研报告（日期）`，
 *   绝不暴露市场英文前缀或裸 secid 形态；
 * - A/H 实体按 (market, secid) 各自绑定，不合并。
 */
export function formatResearchTitle(
  title: string | null | undefined,
  _market: Market,
  secid: string,
  stockName?: string | null,
  createdAt?: string | null,
): { text: string; isExample: boolean } {
  const { text, isExample } = stripExamplePrefix(title ?? '')
  const trimmed = text.trim()
  const dateSuffix = createdAt && createdAt.trim() !== '' ? `（${createdAt.slice(0, 10)}）` : ''
  const legacyMatch = LEGACY_TITLE_RE.exec(trimmed)
  if (legacyMatch !== null) {
    const suffix = legacyMatch[3]?.trim() || '投研报告'
    const label = stockName?.trim() || displayStockCode(secid)
    return { text: `${label} · ${suffix}${dateSuffix}`, isExample }
  }
  return {
    text: trimmed || `${stockName?.trim() || displayStockCode(secid)} · 投研报告${dateSuffix}`,
    isExample,
  }
}

const LEGACY_VALUATION_SUMMARY_RE = /^加权现值\s+(-?\d+(?:\.\d+)?)\s+(CNY|HKD|USD)$/

/** 规范化成果列表摘要，确保估值金额带有币种符号、千分位与统一小数位。 */
export function formatLibrarySummary(item: Pick<ResearchLibraryItem, 'sourceType' | 'summary'>): string | null {
  if (item.summary === null || item.summary === undefined) {
    return null
  }
  const clean = cleanReportSummary(stripExamplePrefix(item.summary).text)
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
