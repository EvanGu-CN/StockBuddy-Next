import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useMemo, useState } from 'react'
import { api } from '../api/client'
import type {
  IndexQuoteView,
  IndexValuationView,
  MarketOverviewView,
  MarketSectionView,
  MarketSectorRow,
} from '../api/types'
import EmptyState from '../components/EmptyState'
import PageHeader from '../components/PageHeader'
import QueryGate from '../components/QueryGate'
import { useToast } from '../components/Toast'
import SectionNav, { type MarketSectionAnchor } from '../components/market/SectionNav'
import ValuationSparkline from '../components/market/ValuationSparkline'
import { errorText } from '../lib/errors'
import { EMPTY, formatCompactMoney, formatDateTime, formatNumber, formatPct, formatSignedPct, trendClass } from '../lib/format'

/** 段锚点保持模块级常量：SectionNav 的 IntersectionObserver 依赖引用稳定。 */
const SECTIONS: MarketSectionAnchor[] = [
  { id: 'market-indices', label: '大盘指数' },
  { id: 'market-external', label: '外部市场' },
  { id: 'market-valuation', label: '指数估值分位' },
  { id: 'market-breadth', label: '资金与广度' },
  { id: 'market-sectors', label: '行业与风格' },
  { id: 'market-coverage', label: '数据源与口径' },
]

const STYLE_CODES: { code: string; label: string }[] = [
  { code: '000016', label: '大盘（上证50）' },
  { code: '000300', label: '核心（沪深300）' },
  { code: '000905', label: '中盘（中证500）' },
  { code: '000852', label: '小盘（中证1000）' },
]

const STATUS_LABELS: Record<string, string> = {
  OK: '正常',
  MISSING: '暂无数据',
  DOWN: '暂不可用',
  NO_SOURCE: '暂无免费数据源',
  INSUFFICIENT_SAMPLES: '历史数据不足',
}

const STATUS_STYLES: Record<string, string> = {
  OK: 'bg-emerald-500/15 text-emerald-300',
  MISSING: 'bg-amber-500/15 text-amber-300',
  DOWN: 'bg-red-500/15 text-red-300',
  NO_SOURCE: 'bg-slate-500/15 text-slate-300',
  INSUFFICIENT_SAMPLES: 'bg-amber-500/15 text-amber-300',
}

function statusLabel(status: string): string {
  return STATUS_LABELS[status] ?? '状态未知'
}

function StatusPill({ status }: { status: string }) {
  return <span className={`pill ${STATUS_STYLES[status] ?? 'bg-slate-500/15 text-slate-300'}`}>{statusLabel(status)}</span>
}

/** 成交额 / 市值 / 主力净流入：按亿 / 万缩写，负号前置，缺失一律 —（不补零）。 */
function formatAmount(value: number | null, currency?: string | null): string {
  return formatCompactMoney(value, currency, 2)
}

const SOURCE_LABELS: Record<string, string> = {
  TENCENT: '腾讯行情',
  SINA: '新浪财经',
  CSINDEX: '中证指数',
  EASTMONEY: '东方财富',
}

const SECTION_LABELS: Record<string, string> = {
  indices: 'A 股核心指数',
  external: '港股与海外指数',
  valuations: '指数估值分位',
  breadth: '资金与市场广度',
  sectors: '行业与风格',
}

const METHOD_LABELS: Record<string, string> = {
  PAGE_BINARY_SEARCH: '全市场盘中统计',
}

function formatMarketTime(asOf: string | null | undefined, tradeDate: string | null | undefined): string {
  if (asOf && /^\d{4}-\d{2}-\d{2}$/.test(asOf.trim())) {
    return `${asOf.replace(/-/g, '/')} 收盘`
  }
  if (asOf) {
    return formatDateTime(asOf)
  }
  if (tradeDate) {
    return `${tradeDate.replace(/-/g, '/')} 收盘`
  }
  return EMPTY
}

function formatLagTag(tradeDate: string | null | undefined): string | null {
  if (!tradeDate) return null
  const todayStr = new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
  if (tradeDate < todayStr) {
    return `最近交易日 ${tradeDate}`
  }
  return null
}

/** 主视图去工程化：把服务端/上游等实现词替换为用户可理解的中文。 */
function humanizeMarketText(raw: string | null | undefined): string | null {
  if (raw === null || raw === undefined || raw.trim() === '') return null
  return raw
    .replace(/上游/g, '数据源')
    .replace(/服务端/g, '')
    .replace(/降级/g, '数据暂未更新')
    .replace(/\s{2,}/g, ' ')
    .trim()
}

function friendlySectionError(section: MarketSectionView<unknown>, title: string): string {
  const raw = (section.error ?? '').toLowerCase()
  if (raw.includes('timeout') || raw.includes('超时')) {
    return title.includes('资金与广度')
      ? '涨跌家数暂时获取失败，可点击重试'
      : `${title}数据源响应较慢，暂时未取到，可点击重试`
  }
  if (raw.includes('unavailable') || raw.includes('不可用') || raw.includes('失败')) {
    return `${title}数据暂时获取失败，可点击重试`
  }
  return `${title}数据暂时获取失败，可点击重试`
}

function staleSnapshotLabel(section: MarketSectionView<unknown>): string {
  const time = formatMarketTime(section.asOf, section.tradeDate)
  return time !== EMPTY
    ? `数据暂未更新，展示最近一次成功快照（${time}）`
    : '数据暂未更新，展示最近一次成功快照'
}

/** 段外壳：统一渲染标题、源 / 时点 / 状态，并处理该段自己的失败与空态。 */
function SectionShell({
  id,
  title,
  description,
  section,
  onRetry,
  children,
}: {
  id: string
  title: string
  description: string
  section: MarketSectionView<unknown>
  onRetry: () => void
  children: React.ReactNode
}) {
  const data = section.data

  return (
    <section id={id} className="card scroll-mt-32 space-y-3">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div>
          <h2 className="text-base font-bold text-fg">{title}</h2>
          <p className="mt-0.5 text-xs text-fg-muted">{description}</p>
        </div>
        <div className="flex flex-wrap items-center gap-2 text-[11px] text-fg-muted">
          {section.stale && section.status === 'OK' ? (
            <span className="pill bg-warning/10 text-warning">{staleSnapshotLabel(section)}</span>
          ) : (
            <>
              <StatusPill status={section.status} />
              {section.stale && <span className="pill bg-warning/10 text-warning">{staleSnapshotLabel(section)}</span>}
            </>
          )}
          {section.source !== null && (
            <span className="pill bg-surface text-fg-muted">{SOURCE_LABELS[section.source] ?? '其他公开来源'}</span>
          )}
          {formatLagTag(section.tradeDate) && (
            <span className="pill bg-warning/10 text-warning">{formatLagTag(section.tradeDate)}</span>
          )}
          {(section.asOf !== null || section.tradeDate !== null) && (
            <span>更新 {formatMarketTime(section.asOf, section.tradeDate)}</span>
          )}
        </div>
      </div>

      {section.status === 'DOWN' && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-200">
          <div>{friendlySectionError(section, title)}</div>
          <button className="btn-ghost mt-2" onClick={onRetry}>
            重试
          </button>
        </div>
      )}

      {section.status !== 'DOWN' && section.error !== null && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-200">
          <div>{friendlySectionError(section, title)}</div>
          <button className="btn-ghost mt-2" onClick={onRetry}>
            重试
          </button>
        </div>
      )}

      {section.status !== 'DOWN' && (data === null || (Array.isArray(data) && data.length === 0)) && (
        <EmptyState
          compact
          title={section.status === 'NO_SOURCE' ? '该指标暂无免费数据源' : '暂无数据'}
          description={humanizeMarketText(section.error) ?? '等待同步或点击右上角「刷新市场数据」'}
          action={
            <button className="btn-ghost" onClick={onRetry}>
              重试
            </button>
          }
        />
      )}

      {section.status !== 'DOWN' && data !== null && !(Array.isArray(data) && data.length === 0) && children}
    </section>
  )
}

function IndexTable({ items }: { items: IndexQuoteView[] }) {
  return (
    <div className="overflow-x-auto rounded-xl border border-line">
      <table className="w-full text-center text-xs">
        <thead className="border-b border-line bg-surface">
          <tr className="text-[11px] uppercase tracking-wider text-fg-muted">
            <th className="px-3 py-2.5 text-center">指数</th>
            <th className="px-3 py-2.5 text-center">最新</th>
            <th className="px-3 py-2.5 text-center">涨跌</th>
            <th className="px-3 py-2.5 text-center">涨跌幅</th>
            <th className="px-3 py-2.5 text-center">成交额</th>
            <th className="px-3 py-2.5 text-center">高 / 低</th>
            <th className="px-3 py-2.5 text-center">时点</th>
          </tr>
        </thead>
        <tbody className="text-fg">
          {items.map((item) => (
            <tr key={item.code} className="border-t border-line/60">
              <td className="px-3 py-2.5 text-center align-middle">
                <div className="font-medium text-fg">{item.name}</div>
                <div className="text-[11px] text-fg-muted">
                  {item.code} · {item.currency}
                </div>
              </td>
              <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap">{formatNumber(item.last)}</td>
              <td className={`num px-3 py-2.5 text-center align-middle whitespace-nowrap ${trendClass(item.change)}`}>{formatNumber(item.change)}</td>
              <td className={`num px-3 py-2.5 text-center align-middle whitespace-nowrap ${trendClass(item.changePct)}`}>{formatSignedPct(item.changePct)}</td>
              <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap">{formatAmount(item.turnover, item.currency)}</td>
              <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap">
                {formatNumber(item.high)} / {formatNumber(item.low)}
              </td>
              <td className="px-3 py-2.5 text-center align-middle text-[11px] text-fg-muted">
                {item.error !== null ? item.error : formatDateTime(item.asOf)}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

function ValuationPercentileBar({ percentile }: { percentile: number | null }) {
  if (percentile === null) {
    return <span className="num text-fg-muted">{EMPTY}</span>
  }
  const clamped = Math.max(0, Math.min(100, percentile))
  const zone =
    clamped < 35
      ? { label: '偏低估', barClass: 'bg-success', textClass: 'text-success' }
      : clamped <= 65
        ? { label: '适中', barClass: 'bg-info', textClass: 'text-info' }
        : { label: '偏高估', barClass: 'bg-danger', textClass: 'text-danger' }
  return (
    <div className="mx-auto inline-flex min-w-[140px] flex-col items-center gap-1">
      <div className="flex items-center gap-1.5">
        <span className={`text-[10px] font-semibold ${zone.textClass}`}>{zone.label}</span>
        <span className="num font-semibold text-fg">{formatPct(percentile)}</span>
      </div>
      <div className="h-1.5 w-28 overflow-hidden rounded-full bg-surface">
        <div className={`h-full rounded-full ${zone.barClass}`} style={{ width: `${clamped}%` }} />
      </div>
    </div>
  )
}

function ValuationSection({ items }: { items: IndexValuationView[] }) {
  const [selected, setSelected] = useState<string>('000300')
  const current = items.find((item) => item.indexCode === selected) ?? items[0]
  return (
    <div className="space-y-3">
      <div className="overflow-x-auto rounded-xl border border-line">
        <table className="w-full text-center text-xs">
          <thead className="border-b border-line bg-surface">
            <tr className="text-[11px] uppercase tracking-wider text-fg-muted">
              <th className="px-3 py-2.5 text-center">指数</th>
              <th className="px-3 py-2.5 text-center">估值倍数（近似 PE）</th>
              <th className="px-3 py-2.5 text-center">近 5 年分位</th>
              <th className="px-3 py-2.5 text-center">最新交易日</th>
              <th className="px-3 py-2.5 text-center">状态</th>
            </tr>
          </thead>
          <tbody className="text-fg">
            {items.map((item) => (
              <tr
                key={item.indexCode}
                className={`border-t border-line/60 transition ${
                  item.indexCode === current?.indexCode ? 'bg-selected/60' : 'hover:bg-surface/50'
                }`}
              >
                <td className="px-3 py-2.5 text-center align-middle">
                  <button
                    type="button"
                    className="font-medium text-fg hover:text-ai"
                    onClick={() => setSelected(item.indexCode)}
                  >
                    {item.name}
                  </button>
                  <div className="text-[11px] text-fg-muted">{item.indexCode}</div>
                </td>
                <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap">{formatNumber(item.current, 2)}</td>
                <td className="px-3 py-2.5 text-center align-middle whitespace-nowrap">
                  <ValuationPercentileBar percentile={item.percentile} />
                </td>
                <td className="px-3 py-2.5 text-center align-middle text-[11px] text-fg-muted">{item.latestTradeDate ?? EMPTY}</td>
                <td className="px-3 py-2.5 text-center align-middle">
                  <StatusPill status={item.status} />
                  {item.note !== null && (
                    <div className="mt-1 text-[11px] text-fg-muted">{humanizeMarketText(item.note)}</div>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {current !== undefined && current.series.length > 0 && (
        <div className="rounded-xl border border-line bg-surface/60 p-3">
          <div className="mb-2 flex flex-wrap items-baseline justify-between gap-2">
            <div className="text-xs font-medium text-fg">
              {current.name} · 估值倍数（近似 PE）{current.window} 序列
            </div>
          </div>
          <ValuationSparkline points={current.series} />
        </div>
      )}

      <details className="rounded-xl border border-line bg-ink/30 px-3 py-2 text-[11px] text-fg-muted">
        <summary className="cursor-pointer select-none hover:text-fg">口径与数据说明</summary>
        <div className="mt-2 space-y-1">
          <div>分位口径：p = (小于当前值数 + 0.5 × 等于当前值数) / 样本数 × 100，按近 5 年历史序列计算。</div>
          <div>数据来源：中证指数公开序列；暂不包含 PB 分位。</div>
          <div>
            样本数：
            {items.map((item, index) => (
              <span key={item.indexCode}>
                {index > 0 ? '；' : ''}
                {item.name} {item.sampleCount ?? EMPTY}
              </span>
            ))}
          </div>
        </div>
      </details>
    </div>
  )
}

function SectorTable({ title, rows }: { title: string; rows: MarketSectorRow[] }) {
  return (
    <div className="rounded-xl border border-line bg-surface/60 p-3">
      <div className="label">{title}</div>
      {rows.length === 0 ? (
        <div className="text-[11px] text-fg-muted">暂无数据</div>
      ) : (
        <table className="mt-2 w-full text-center text-xs">
          <thead>
            <tr className="border-b border-line text-[11px] text-fg-muted">
              <th className="px-2 py-1.5 text-center">#</th>
              <th className="px-2 py-1.5 text-center">板块</th>
              <th className="px-2 py-1.5 text-center">涨跌幅</th>
              <th className="px-2 py-1.5 text-center">主力净流入</th>
            </tr>
          </thead>
          <tbody className="text-fg">
            {rows.map((row) => (
              <tr key={`${title}-${row.code}`} className="border-t border-line/60">
                <td className="px-2 py-1.5 text-center align-middle text-[11px] text-fg-muted">{row.rank ?? EMPTY}</td>
                <td className="px-2 py-1.5 text-center align-middle">{row.name}</td>
                <td className={`num px-2 py-1.5 text-center align-middle whitespace-nowrap ${trendClass(row.changePct)}`}>{formatSignedPct(row.changePct)}</td>
                <td className="num px-2 py-1.5 text-center align-middle whitespace-nowrap">{formatAmount(row.mainNetInflow, 'CNY')}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  )
}

export default function MarketPage() {
  const queryClient = useQueryClient()
  const toast = useToast()

  const overviewQuery = useQuery({
    queryKey: ['market', 'overview'],
    queryFn: api.market.overview,
    staleTime: 30_000,
  })

  const refresh = useMutation({
    mutationFn: api.market.refresh,
    onSuccess: (data: MarketOverviewView) => {
      queryClient.setQueryData(['market', 'overview'], data)
      toast.success('市场数据已刷新')
    },
    onError: (error) => toast.error(errorText(error, '刷新失败')),
  })

  const retry = () => void overviewQuery.refetch()
  const styleRows = useMemo(() => {
    const items = overviewQuery.data?.indices.data ?? []
    return STYLE_CODES.map((entry) => ({
      label: entry.label,
      item: items.find((candidate) => candidate.code === entry.code) ?? null,
    }))
  }, [overviewQuery.data])

  return (
    <div className="space-y-6">
      <PageHeader
        title="市场观察"
        subtitle="指数快照 / 外部市场 / 指数估值分位 / 资金广度 / 行业与风格 / 数据源口径；数据为公开免费源实时抓取，缺失一律显示 —，不补零不估算"
        meta={
          overviewQuery.data === undefined
            ? undefined
            : `生成 ${formatDateTime(overviewQuery.data.generatedAt)} · ${
                overviewQuery.data.tradingSession ? 'A 股交易时段' : '非交易时段（展示最近交易日数据）'
              }`
        }
        actions={
          <button
            className="btn-primary"
            onClick={() => refresh.mutate()}
            disabled={refresh.isPending}
            aria-busy={refresh.isPending}
          >
            {refresh.isPending ? '刷新中…' : '刷新市场数据'}
          </button>
        }
      />

      <SectionNav sections={SECTIONS} />

      <QueryGate query={overviewQuery} onRetry={retry}>
        {(data) => (
          <div className="space-y-6">
            <SectionShell
              id="market-indices"
              title="大盘指数"
              description="A 股主要指数快照；成交额与时点以数据源返回为准，未给出时显示 —"
              section={data.indices}
              onRetry={retry}
            >
              {(() => {
                const rawIndices = data.indices.data ?? []
                const domesticIndices = rawIndices.filter((item) => item.region === 'CN')
                return <IndexTable items={domesticIndices.length > 0 ? domesticIndices : rawIndices} />
              })()}
            </SectionShell>

            <SectionShell
              id="market-external"
              title="外部市场"
              description="港股与美股指数仅作展示：指数不能加入自选或估值"
              section={data.external}
              onRetry={retry}
            >
              <IndexTable items={data.external.data ?? []} />
            </SectionShell>

            <SectionShell
              id="market-valuation"
              title="指数估值分位"
              description="按近 5 年估值序列计算分位，分位越高代表相对历史越贵；计算口径见下方「口径与数据说明」"
              section={data.valuations}
              onRetry={retry}
            >
              <ValuationSection items={data.valuations.data ?? []} />
            </SectionShell>

            <SectionShell
              id="market-breadth"
              title="资金与广度"
              description="涨跌家数按全市场统计；无法确认的家数保持为空，不做估算"
              section={data.breadth}
              onRetry={retry}
            >
              <div className="grid gap-3 md:grid-cols-4">
                <div className="rounded-xl border border-line bg-surface/60 p-3">
                  <div className="label">上涨 / 下跌</div>
                  <div className="num mt-1 text-lg font-black text-fg">
                    <span className="text-up">{data.breadth.data?.up ?? EMPTY}</span>
                    <span className="mx-1 text-fg-muted">/</span>
                    <span className="text-down">{data.breadth.data?.down ?? EMPTY}</span>
                  </div>
                  {data.breadth.data?.up !== null &&
                    data.breadth.data?.up !== undefined &&
                    data.breadth.data?.down !== null &&
                    data.breadth.data?.down !== undefined &&
                    (() => {
                      const upVal = data.breadth.data.up ?? 0
                      const flatVal = data.breadth.data.flat ?? 0
                      const downVal = data.breadth.data.down ?? 0
                      const sum = upVal + flatVal + downVal
                      if (sum <= 0) return null
                      const upPct = (upVal / sum) * 100
                      const flatPct = (flatVal / sum) * 100
                      const downPct = Math.max(0, 100 - upPct - flatPct)
                      return (
                        <div className="mt-2 flex h-1.5 w-full overflow-hidden rounded-full bg-surface" aria-hidden="true">
                          <div className="bg-up" style={{ width: `${upPct}%` }} />
                          <div className="bg-fg-muted/35" style={{ width: `${flatPct}%` }} />
                          <div className="bg-down" style={{ width: `${downPct}%` }} />
                        </div>
                      )
                    })()}
                  <div className="mt-1.5 text-[11px] text-fg-muted">
                    平盘 {data.breadth.data?.flat ?? EMPTY} · 未分类 {data.breadth.data?.unknown ?? EMPTY} · 总计{' '}
                    {data.breadth.data?.total ?? EMPTY}
                  </div>
                </div>
                <div className="rounded-xl border border-line bg-ink/40 p-3">
                  <div className="label">涨跌比</div>
                  <div className="num mt-1 text-lg font-black text-white">
                    {data.breadth.data?.upDownRatio === null || data.breadth.data?.upDownRatio === undefined
                      ? EMPTY
                      : formatNumber(data.breadth.data.upDownRatio, 4)}
                  </div>
                  <div className="mt-1 text-[11px] text-slate-500">上涨家数 ÷ 下跌家数</div>
                </div>
                <div className="rounded-xl border border-line bg-ink/40 p-3">
                  <div className="label">涨停 / 跌停</div>
                  <div className="num mt-1 text-lg font-black text-white">
                    {data.breadth.data?.limitUp ?? EMPTY} / {data.breadth.data?.limitDown ?? EMPTY}
                  </div>
                  <div className="mt-1 text-[11px] text-slate-500">涨跌停池家数</div>
                </div>
                <div className="rounded-xl border border-line bg-ink/40 p-3">
                  <div className="label">统计口径</div>
                  <div className="mt-1 text-xs text-slate-300">
                    {data.breadth.data?.method ? (METHOD_LABELS[data.breadth.data.method] ?? '全市场统计') : EMPTY}
                  </div>
                  <div className="mt-1 text-[11px] text-slate-500">涨跌家数与涨跌停池汇总</div>
                </div>
              </div>
              <p className="text-[11px] text-slate-500">
                两融余额与北向资金实时数据没有可用免费源（详见「数据源与口径」），此处不展示任何估算值。
              </p>
            </SectionShell>

            <SectionShell
              id="market-sectors"
              title="行业与风格"
              description="行业板块取当日涨跌幅与主力净流入的极值；风格用同一批指数快照派生，不新增数据源"
              section={data.sectors}
              onRetry={retry}
            >
              <div className="grid gap-3 lg:grid-cols-3">
                <SectorTable title="领涨板块" rows={data.sectors.data?.gainers ?? []} />
                <SectorTable title="领跌板块" rows={data.sectors.data?.losers ?? []} />
                <SectorTable title="主力净流入" rows={data.sectors.data?.inflows ?? []} />
              </div>
              <div className="rounded-xl border border-line bg-ink/40 p-3">
                <div className="label">风格对比（当日涨跌幅）</div>
                <div className="mt-2 grid gap-2 md:grid-cols-4">
                  {styleRows.map((row) => (
                    <div key={row.label} className="rounded-lg border border-line/60 px-3 py-2">
                      <div className="text-xs text-slate-400">{row.label}</div>
                      <div className={`num mt-1 text-sm ${trendClass(row.item?.changePct ?? null)}`}>
                        {formatSignedPct(row.item?.changePct ?? null)}
                      </div>
                      <div className="text-[11px] text-slate-500">{row.item?.name ?? EMPTY}</div>
                    </div>
                  ))}
                </div>
              </div>
            </SectionShell>

            <details id="market-coverage" className="card scroll-mt-32">
              <summary className="cursor-pointer select-none text-sm font-bold text-fg">
                口径与数据说明（展开查看来源与未接入指标）
              </summary>
              <div className="mt-3 space-y-3">
                <div className="overflow-x-auto rounded-xl border border-line">
                  <table className="w-full text-center text-xs">
                    <thead className="border-b border-line bg-surface">
                      <tr className="text-[11px] uppercase tracking-wider text-fg-muted">
                        <th className="px-3 py-2.5 text-center">模块</th>
                        <th className="px-3 py-2.5 text-center">来源</th>
                        <th className="px-3 py-2.5 text-center">状态</th>
                        <th className="px-3 py-2.5 text-center">更新时间</th>
                        <th className="px-3 py-2.5 text-center">说明</th>
                      </tr>
                    </thead>
                    <tbody className="text-fg">
                      {(data.coverage.data?.sources ?? []).map((source) => (
                        <tr key={source.section} className="border-t border-line/60">
                          <td className="px-3 py-2.5 text-center align-middle font-medium">
                            {SECTION_LABELS[source.section] ?? source.section}
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle text-[11px] text-fg-muted">
                            {source.source ? (SOURCE_LABELS[source.source] ?? '其他公开来源') : EMPTY}
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle">
                            <StatusPill status={source.status} />
                          </td>
                          <td className="num px-3 py-2.5 text-center align-middle text-[11px] text-fg-muted">
                            {formatMarketTime(source.asOf, source.tradeDate)}
                          </td>
                          <td className="px-3 py-2.5 text-center align-middle text-[11px] text-fg-muted">
                            {source.stale ? '最近一次成功快照' : source.error ? '暂不可用' : '正常'}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                <div className="rounded-xl border border-line bg-ink/40 p-3">
                  <div className="label">暂未接入的指标（不补零、不估算）</div>
                  <ul className="mt-2 space-y-1 text-xs text-slate-400">
                    {(data.coverage.data?.unavailable ?? []).map((entry) => (
                      <li key={entry}>· {entry}</li>
                    ))}
                  </ul>
                </div>
              </div>
            </details>
          </div>
        )}
      </QueryGate>
    </div>
  )
}
