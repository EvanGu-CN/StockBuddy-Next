import type { Stock } from '../api/types'
import { EMPTY, formatNumber } from '../lib/format'
import { displayStockCode } from '../lib/stockCode'
import Modal from './Modal'

export interface ApplyLadderTarget {
  valuationId: number
  currency: string
  weightedValue: number | null
  referenceBuy: number[]
  referenceSell: number[]
}

export default function ApplyLadderModal({
  open,
  target,
  stock,
  pending,
  onClose,
  onConfirm,
}: {
  open: boolean
  target: ApplyLadderTarget | null
  stock: Stock | null
  pending: boolean
  onClose: () => void
  onConfirm: (valuationId: number, stockId: number) => void
}) {
  return (
    <Modal
      open={open && target !== null && stock !== null}
      title={stock ? `应用参考分档预览 · ${stock.name}` : '应用参考分档预览'}
      onClose={() => {
        if (!pending) onClose()
      }}
      width="max-w-2xl"
    >
      {target !== null && stock !== null && (() => {
        const buyKeys = ['buyPrice1', 'buyPrice2', 'buyPrice3', 'buyPrice4', 'buyPrice5'] as const
        const sellKeys = ['sellPrice1', 'sellPrice2', 'sellPrice3', 'sellPrice4', 'sellPrice5'] as const
        const previewRows = [
          ...buyKeys.map((key, idx) => {
            const enabled = idx < stock.buyLevelsCount
            const currentVal = stock[key]
            const nextVal = target.referenceBuy[idx] ?? null
            const changed = enabled && nextVal !== null && currentVal !== nextVal
            return { label: `买 ${idx + 1} (B${idx + 1})`, side: 'buy' as const, enabled, currentVal, nextVal, changed }
          }),
          ...sellKeys.map((key, idx) => {
            const enabled = idx < stock.sellLevelsCount
            const currentVal = stock[key]
            const nextVal = target.referenceSell[idx] ?? null
            const changed = enabled && nextVal !== null && currentVal !== nextVal
            return { label: `卖 ${idx + 1} (S${idx + 1})`, side: 'sell' as const, enabled, currentVal, nextVal, changed }
          }),
        ]
        return (
          <div className="space-y-4 text-xs">
            <div className="rounded-xl border border-line bg-surface p-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="font-semibold text-fg">
                  {stock.name} · {stock.market === 'A_SHARE' ? 'A 股' : '港股'} {displayStockCode(stock.secid)}
                </span>
                <span className="num text-fg-muted">
                  估值 #{target.valuationId} · 加权现值 {target.currency}{' '}
                  {target.weightedValue === null ? EMPTY : formatNumber(target.weightedValue)}
                </span>
              </div>
              <div className="mt-1 text-[11px] text-fg-muted">
                当前启用：买 {stock.buyLevelsCount} 档 / 卖 {stock.sellLevelsCount} 档（未启用末端档位保持休眠，历史价不擦除）
              </div>
            </div>

            <div className="overflow-x-auto rounded-xl border border-line">
              <table className="w-full text-center text-xs">
                <thead className="border-b border-line bg-surface text-[11px] text-fg-muted">
                  <tr>
                    <th className="px-3 py-2 text-left">档位</th>
                    <th className="px-3 py-2">状态</th>
                    <th className="px-3 py-2">当前自选档位 ({stock.currency})</th>
                    <th className="px-3 py-2">→</th>
                    <th className="px-3 py-2">本次参考档位 ({target.currency})</th>
                  </tr>
                </thead>
                <tbody className="text-fg">
                  {previewRows.map((row) => (
                    <tr
                      key={row.label}
                      className={`border-t border-line/60 ${
                        row.changed ? 'bg-ai-bg/45' : !row.enabled ? 'bg-surface/40 text-fg-muted' : ''
                      }`}
                    >
                      <td className={`px-3 py-2 text-left font-medium ${row.side === 'buy' ? 'text-down' : 'text-up'}`}>
                        {row.label}
                      </td>
                      <td className="px-3 py-2">
                        <span className={`pill ${row.enabled ? 'bg-info/15 text-info' : 'bg-surface text-fg-muted'}`}>
                          {row.enabled ? '启用' : '休眠'}
                        </span>
                      </td>
                      <td className="num px-3 py-2">{row.currentVal === null ? EMPTY : formatNumber(row.currentVal)}</td>
                      <td className="px-2 py-2 text-fg-muted">→</td>
                      <td className={`num px-3 py-2 ${row.changed ? 'font-bold text-ai' : ''}`}>
                        {row.nextVal === null ? EMPTY : formatNumber(row.nextVal)}
                        {row.changed && <span className="ml-1.5 text-[10px] font-semibold text-warning">将更新</span>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <ul className="space-y-1 rounded-xl border border-warning/30 bg-warning/10 px-3.5 py-2.5 text-[11px] leading-relaxed text-fg">
              <li>· 仅覆盖当前启用的买 / 卖档位价格；未启用的休眠档位保留原历史价不擦除。</li>
              <li>· 将写入一条配置历史，可随时在自选「历史」中还原到应用前版本。</li>
              <li>· 只影响该标的，不重新发起估值、不消耗积分。</li>
            </ul>

            <div className="flex justify-end gap-2 pt-1">
              <button
                type="button"
                className="btn-ghost text-xs"
                disabled={pending}
                onClick={onClose}
              >
                取消
              </button>
              <button
                type="button"
                className="btn-danger text-xs"
                disabled={pending}
                onClick={() => onConfirm(target.valuationId, stock.id)}
              >
                {pending ? '应用中…' : '确认应用到自选'}
              </button>
            </div>
          </div>
        )
      })()}
    </Modal>
  )
}
