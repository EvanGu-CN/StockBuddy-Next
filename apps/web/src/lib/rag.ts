import type { RagFreshness } from '../api/types'

export const FRESHNESS_LABEL: Record<RagFreshness, string> = {
  FRESH: '新鲜',
  RECENT: '近期',
  STALE: '偏旧',
  UNKNOWN: '未标注',
}

export const FRESHNESS_CLASS: Record<RagFreshness, string> = {
  FRESH: 'bg-emerald-500/15 text-emerald-300',
  RECENT: 'bg-sky-500/15 text-sky-300',
  STALE: 'bg-amber-500/15 text-amber-300',
  UNKNOWN: 'bg-slate-500/15 text-slate-400',
}

export const RAG_CHANNEL_LABEL: Record<string, string> = {
  dense: '语义检索',
  sparse: '关键词检索',
  fused: '综合排序',
  reranked: '精选排序',
}

export function rerankReasonsText(reasons: string[]): string {
  return reasons.length > 0 ? reasons.join(' · ') : '—'
}
