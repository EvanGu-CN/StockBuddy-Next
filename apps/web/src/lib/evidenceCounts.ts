/**
 * 证据链统计单一数据源（P1-13）：
 * 折叠标题、来源汇总与证据卡片条数统一从实际采用的证据列表聚合，
 * 候选数（report.counts）只作为诊断信息分列展示，绝不混入“采用”括号求和。
 */
export interface EvidenceCountItem {
  source_type?: string | null
}

export function countEvidenceBySource(items: EvidenceCountItem[]): Record<string, number> {
  const counts: Record<string, number> = {}
  for (const item of items) {
    const key = item.source_type ?? 'UNKNOWN'
    counts[key] = (counts[key] ?? 0) + 1
  }
  return counts
}

export function sumCounts(counts: Record<string, number>): number {
  return Object.values(counts).reduce((total, value) => total + value, 0)
}

export function resolveAdoptedCounts(
  report: {
    total?: number
    returnedCounts?: Record<string, number>
    counts?: Record<string, number>
  } | null,
  items?: EvidenceCountItem[],
): Record<string, number> {
  if (items !== undefined && items.length > 0) {
    return countEvidenceBySource(items)
  }
  if (report?.returnedCounts !== undefined && sumCounts(report.returnedCounts) > 0) {
    return report.returnedCounts
  }
  // 历史数据缺少 returnedCounts 时，只有当 counts 之和与采用总数一致才可复用，避免把候选分布当成采用分布。
  if (report?.counts !== undefined && sumCounts(report.counts) === (report.total ?? -1)) {
    return report.counts
  }
  return {}
}

export function resolveAdoptedTotal(
  report: { total?: number } | null,
  adoptedCounts: Record<string, number>,
  items?: EvidenceCountItem[],
): number {
  if (items !== undefined && items.length > 0) {
    return items.length
  }
  if (typeof report?.total === 'number') {
    return report.total
  }
  return sumCounts(adoptedCounts)
}
