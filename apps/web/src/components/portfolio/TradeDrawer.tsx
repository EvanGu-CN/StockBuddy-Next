import { useMutation } from '@tanstack/react-query'
import { useEffect, useMemo, useState } from 'react'
import { api } from '../../api/client'
import type {
  Currency,
  Holding,
  HoldingTransaction,
  Stock,
  TransactionInput,
  TransactionType,
} from '../../api/types'
import { errorText } from '../../lib/errors'
import { EMPTY, formatMoney, formatNumber, formatPrice, trendClass } from '../../lib/format'

const TX_OPTIONS: { value: TransactionType; label: string }[] = [
  { value: 'BUY', label: '买入' },
  { value: 'SELL', label: '卖出' },
  { value: 'DIVIDEND', label: '分红' },
  { value: 'FEE', label: '费用' },
  { value: 'OPENING', label: '期初' },
  { value: 'ADJUSTMENT', label: '调整' },
]

function today(): string {
  return new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' })
}

export interface TradeDrawerProps {
  open: boolean
  onClose: () => void
  holdings: Holding[]
  watchlistStocks: Stock[]
  cashByCurrency: Record<Currency, number | null>
  initialHoldingId: number | null
  editingTransaction?: HoldingTransaction | null
  onSuccess: (message: string) => void
}

export default function TradeDrawer({
  open,
  onClose,
  holdings,
  watchlistStocks,
  cashByCurrency,
  initialHoldingId,
  editingTransaction = null,
  onSuccess,
}: TradeDrawerProps) {
  const isEditing = editingTransaction !== null
  const [txType, setTxType] = useState<TransactionType>('BUY')
  const [targetKey, setTargetKey] = useState('')
  const [tradeDate, setTradeDate] = useState(today)
  const [quantity, setQuantity] = useState('100')
  const [price, setPrice] = useState('')
  const [fee, setFee] = useState('0')
  const [cashAmount, setCashAmount] = useState('')
  const [note, setNote] = useState('')
  const [error, setError] = useState<string | null>(null)

  const holdingKeySet = useMemo(
    () => new Set(holdings.map((item) => `${item.market}:${item.secid}`)),
    [holdings],
  )

  const unheldWatchlist = useMemo(
    () => watchlistStocks.filter((stock) => !holdingKeySet.has(`${stock.market}:${stock.secid}`)),
    [watchlistStocks, holdingKeySet],
  )

  const stockByKey = useMemo(() => {
    const map = new Map<string, Stock>()
    for (const stock of watchlistStocks) {
      map.set(`${stock.market}:${stock.secid}`, stock)
    }
    return map
  }, [watchlistStocks])

  const canOpenNewStock = txType === 'BUY' || txType === 'OPENING'

  useEffect(() => {
    if (!open) {
      return
    }
    setError(null)
    if (editingTransaction !== null) {
      setTxType(editingTransaction.txType)
      setTargetKey(`holding:${editingTransaction.holdingId}`)
      setTradeDate(editingTransaction.tradeDate)
      setQuantity(String(editingTransaction.quantity ?? 0))
      setPrice(String(editingTransaction.price ?? 0))
      setFee(String(editingTransaction.fee ?? 0))
      setCashAmount(editingTransaction.cashAmount != null ? String(editingTransaction.cashAmount) : '')
      setNote(editingTransaction.note ?? '')
      return
    }
    setTxType('BUY')
    setTradeDate(today())
    setCashAmount('')
    setNote('')
    setFee('0')

    let nextKey = ''
    if (initialHoldingId !== null && holdings.some((h) => h.id === initialHoldingId)) {
      nextKey = `holding:${initialHoldingId}`
    } else if (holdings.length > 0) {
      const firstActive = holdings.find((h) => h.quantity > 0) ?? holdings[0]
      nextKey = `holding:${firstActive.id}`
    } else if (unheldWatchlist.length > 0) {
      nextKey = `stock:${unheldWatchlist[0].id}`
    }
    setTargetKey(nextKey)

    if (nextKey.startsWith('holding:')) {
      const id = Number(nextKey.slice('holding:'.length))
      const hit = holdings.find((h) => h.id === id)
      const matched = hit ? stockByKey.get(`${hit.market}:${hit.secid}`) : undefined
      setPrice(matched?.quote?.last ?? (hit && hit.averageCost > 0 ? String(hit.averageCost) : ''))
      setQuantity('100')
    } else if (nextKey.startsWith('stock:')) {
      const id = Number(nextKey.slice('stock:'.length))
      const hit = unheldWatchlist.find((s) => s.id === id)
      setPrice(hit?.quote?.last ?? '')
      setQuantity('100')
    } else {
      setPrice('')
    }
  }, [open, initialHoldingId, editingTransaction, holdings, unheldWatchlist, stockByKey])

  useEffect(() => {
    if (!open) {
      return
    }
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        onClose()
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = previousOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [open, onClose])

  useEffect(() => {
    if (!canOpenNewStock && targetKey.startsWith('stock:') && holdings.length > 0) {
      const first = holdings.find((h) => h.quantity > 0) ?? holdings[0]
      setTargetKey(`holding:${first.id}`)
    }
  }, [canOpenNewStock, targetKey, holdings])

  const selectedHolding = useMemo(() => {
    if (!targetKey.startsWith('holding:')) {
      return null
    }
    const id = Number(targetKey.slice('holding:'.length))
    return holdings.find((item) => item.id === id) ?? null
  }, [targetKey, holdings])

  const selectedWatchlistStock = useMemo(() => {
    if (!targetKey.startsWith('stock:')) {
      return null
    }
    const id = Number(targetKey.slice('stock:'.length))
    return unheldWatchlist.find((item) => item.id === id) ?? null
  }, [targetKey, unheldWatchlist])

  const targetCurrency: Currency | null = selectedHolding
    ? selectedHolding.currency
    : selectedWatchlistStock
      ? (selectedWatchlistStock.currency as Currency)
      : null

  const onSelectTarget = (nextKey: string) => {
    setTargetKey(nextKey)
    setError(null)
    if (nextKey.startsWith('holding:')) {
      const id = Number(nextKey.slice('holding:'.length))
      const hit = holdings.find((h) => h.id === id)
      const matched = hit ? stockByKey.get(`${hit.market}:${hit.secid}`) : undefined
      if (matched?.quote?.last) {
        setPrice(matched.quote.last)
      } else if (hit && hit.averageCost > 0) {
        setPrice(String(hit.averageCost))
      }
    } else if (nextKey.startsWith('stock:')) {
      const id = Number(nextKey.slice('stock:'.length))
      const hit = unheldWatchlist.find((s) => s.id === id)
      if (hit?.quote?.last) {
        setPrice(hit.quote.last)
      }
    }
  }

  const preview = useMemo(() => {
    if (targetCurrency === null) {
      return null
    }
    const oldQty = selectedHolding?.quantity ?? 0
    const oldAvg = selectedHolding?.averageCost ?? 0
    const cashBefore = cashByCurrency[targetCurrency]

    const qtyNum = quantity.trim() === '' ? 0 : Number(quantity)
    const priceNum = price.trim() === '' ? 0 : Number(price)
    const feeNum = fee.trim() === '' ? 0 : Number(fee)
    const overrideCash = cashAmount.trim() === '' ? null : Number(cashAmount)

    if (!Number.isFinite(qtyNum) || !Number.isFinite(priceNum) || !Number.isFinite(feeNum) || (overrideCash !== null && !Number.isFinite(overrideCash))) {
      return {
        oldQty,
        newQty: oldQty,
        oldAvg,
        newAvg: oldAvg,
        cashBefore,
        cashAfter: cashBefore,
        realizedPnl: null as number | null,
        blockReason: '数量、价格与费用必须为合法数字',
      }
    }

    const gross = qtyNum * priceNum
    let newQty = oldQty
    let newAvg = oldAvg
    let cashAfter = cashBefore
    let realizedPnl: number | null = null
    let blockReason: string | null = null

    if (txType === 'BUY') {
      if (qtyNum <= 0 || priceNum <= 0) {
        blockReason = '买入数量与成交价格必须大于 0'
      }
      newQty = oldQty + qtyNum
      newAvg = newQty > 0 ? (oldQty * oldAvg + gross + feeNum) / newQty : 0
      const cashDelta = overrideCash !== null ? overrideCash : gross + feeNum
      if (cashBefore !== null) {
        cashAfter = cashBefore - cashDelta
        if (cashAfter < 0) {
          blockReason = `${targetCurrency} 可用现金不足（缺口 ${formatNumber(Math.abs(cashAfter))}）`
        }
      }
    } else if (txType === 'SELL') {
      if (qtyNum <= 0 || priceNum <= 0) {
        blockReason = '卖出数量与成交价格必须大于 0'
      } else if (qtyNum > oldQty) {
        blockReason = `卖出数量超出当前持仓（最多 ${formatNumber(oldQty, 0)} 股）`
      }
      newQty = Math.max(0, oldQty - qtyNum)
      newAvg = newQty === 0 ? 0 : oldAvg
      const cashDelta = overrideCash !== null ? overrideCash : Math.max(0, gross - feeNum)
      if (cashBefore !== null) {
        cashAfter = cashBefore + cashDelta
      }
      realizedPnl = (priceNum - oldAvg) * qtyNum - feeNum
    } else if (txType === 'OPENING') {
      if (qtyNum <= 0 || priceNum <= 0) {
        blockReason = '期初建仓数量与成本价必须大于 0'
      }
      newQty = oldQty + qtyNum
      newAvg = newQty > 0 ? (oldQty * oldAvg + gross + feeNum) / newQty : 0
    } else if (txType === 'DIVIDEND') {
      const cashDelta = overrideCash !== null ? overrideCash : 0
      if (cashDelta <= 0) {
        blockReason = '请输入大于 0 的现金分红金额'
      }
      if (cashBefore !== null) {
        cashAfter = cashBefore + cashDelta
      }
    } else if (txType === 'FEE') {
      const cashDelta = overrideCash !== null ? overrideCash : feeNum
      if (cashDelta <= 0) {
        blockReason = '请输入大于 0 的费用金额'
      }
      if (cashBefore !== null) {
        cashAfter = cashBefore - cashDelta
        if (cashAfter < 0) {
          blockReason = `${targetCurrency} 可用现金不足以支付费用`
        }
      }
    } else if (txType === 'ADJUSTMENT') {
      if (note.trim() === '') {
        blockReason = '调整流水必须填写备注说明原因'
      }
    }

    return {
      oldQty,
      newQty,
      oldAvg,
      newAvg,
      cashBefore,
      cashAfter,
      realizedPnl,
      blockReason,
    }
  }, [targetCurrency, selectedHolding, cashByCurrency, quantity, price, fee, cashAmount, txType, note])

  const submitMutation = useMutation({
    mutationFn: async () => {
      if (!selectedHolding && !selectedWatchlistStock) {
        throw new Error('请选择持仓或自选标的')
      }
      let holding = selectedHolding
      if (holding === null && selectedWatchlistStock !== null) {
        holding = await api.portfolio.createHolding({
          stockId: selectedWatchlistStock.id,
          stockName: selectedWatchlistStock.name,
          market: selectedWatchlistStock.market,
          secid: selectedWatchlistStock.secid,
          currency: selectedWatchlistStock.currency as Currency,
          quantity: 0,
          averageCost: 0,
        })
      }
      if (holding === null) {
        throw new Error('未解析到目标持仓')
      }
      const cashOnly = txType === 'DIVIDEND' || txType === 'FEE' || txType === 'ADJUSTMENT'
      const payload: TransactionInput = {
        holdingId: holding.id,
        stockName: holding.stockName,
        market: holding.market,
        secid: holding.secid,
        txType,
        tradeDate,
        quantity: cashOnly || quantity.trim() === '' ? 0 : Number(quantity),
        price: cashOnly || price.trim() === '' ? 0 : Number(price),
        fee: fee.trim() === '' ? 0 : Number(fee),
        cashAmount: cashAmount.trim() === '' ? null : Number(cashAmount),
        note: note.trim() || null,
      }
      if (isEditing && editingTransaction !== null) {
        await api.portfolio.updateTransaction(editingTransaction.id, payload)
      } else {
        await api.portfolio.createTransaction(payload)
      }
      return holding.stockName
    },
    onSuccess: (stockName) => {
      onSuccess(
        isEditing
          ? `已修改「${stockName}」流水，持仓均价与现金账户已同步重算`
          : `已记账「${stockName}」，持仓均价与现金账户已同步重算`,
      )
      onClose()
    },
    onError: (err) => setError(errorText(err, '记账失败')),
  })

  if (!open) {
    return null
  }

  const heldQty = selectedHolding?.quantity ?? 0

  return (
    <div
      className="fixed inset-0 z-50 flex justify-end bg-black/45 backdrop-blur-[1px]"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          onClose()
        }
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="记一笔交易"
        className="animate-drawer-in flex h-full w-full max-w-[480px] flex-col border-l border-line bg-panel shadow-pop"
      >
        <div className="flex items-start justify-between gap-3 border-b border-line px-5 py-4">
          <div>
            <h2 className="text-base font-bold text-fg">{isEditing ? '编辑交易流水' : '记一笔交易'}</h2>
            <p className="mt-0.5 text-xs text-fg-muted">
              {isEditing ? '修改后自动重算持仓均价与可用现金' : '支持直接买入未持仓自选股；实时预演成交后股数、均价与现金余额'}
            </p>
          </div>
          <button type="button" className="btn-ghost min-h-[30px] px-2.5 py-1 text-xs" onClick={onClose}>
            关闭
          </button>
        </div>

        <div className="flex-1 space-y-4 overflow-y-auto px-5 py-4 text-xs">
          {error !== null && (
            <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {error}
            </div>
          )}

          <div>
            <label className="label">交易类型</label>
            <div className="grid grid-cols-3 gap-1.5 sm:grid-cols-6">
              {TX_OPTIONS.map((item) => (
                <button
                  key={item.value}
                  type="button"
                  onClick={() => {
                    setTxType(item.value)
                    setError(null)
                  }}
                  className={`min-h-[32px] rounded-lg border px-2 py-1 text-xs font-semibold transition ${
                    txType === item.value
                      ? 'border-primary bg-primary text-primary-fg'
                      : 'border-line bg-surface text-fg hover:bg-selected'
                  }`}
                >
                  {item.label}
                </button>
              ))}
            </div>
          </div>

          <div>
            <label className="label" htmlFor="trade-target">
              选择标的
            </label>
            <select
              id="trade-target"
              className="input"
              value={targetKey}
              onChange={(event) => onSelectTarget(event.target.value)}
            >
              {holdings.length === 0 && (!canOpenNewStock || unheldWatchlist.length === 0) && (
                <option value="">请先添加持仓或自选股</option>
              )}
              {holdings.length > 0 && (
                <optgroup label="已有持仓">
                  {holdings.map((item) => (
                    <option key={`h-${item.id}`} value={`holding:${item.id}`}>
                      {item.stockName} · {item.market === 'A_SHARE' ? 'A股' : '港股'} · {item.currency}（在持{' '}
                      {formatNumber(item.quantity, 0)} 股）
                    </option>
                  ))}
                </optgroup>
              )}
              {canOpenNewStock && unheldWatchlist.length > 0 && (
                <optgroup label="自选未持仓（记账自动建仓）">
                  {unheldWatchlist.map((stock) => (
                    <option key={`s-${stock.id}`} value={`stock:${stock.id}`}>
                      {stock.name} · {stock.market === 'A_SHARE' ? 'A股' : '港股'} · {stock.currency}
                      {stock.quote?.last ? ` · 现价 ${stock.quote.last}` : ''}
                    </option>
                  ))}
                </optgroup>
              )}
            </select>
          </div>

          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="label" htmlFor="trade-date">
                交易日期
              </label>
              <input
                id="trade-date"
                type="date"
                className="input"
                value={tradeDate}
                onChange={(event) => setTradeDate(event.target.value)}
              />
            </div>
            <div>
              <label className="label" htmlFor="trade-fee">
                手续费 ({targetCurrency ?? '—'})
              </label>
              <input
                id="trade-fee"
                type="number"
                step="0.01"
                className="input num"
                value={fee}
                onChange={(event) => setFee(event.target.value)}
              />
            </div>
          </div>

          {txType !== 'DIVIDEND' && txType !== 'FEE' && (
          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="label" htmlFor="trade-qty">
                数量（股）
              </label>
              <input
                id="trade-qty"
                type="number"
                className="input num"
                value={quantity}
                onChange={(event) => setQuantity(event.target.value)}
              />
              {(txType === 'BUY' || txType === 'OPENING') && (
                <div className="mt-1.5 flex gap-1.5">
                  {[100, 500].map((delta) => (
                    <button
                      key={delta}
                      type="button"
                      className="rounded border border-line bg-surface px-2 py-0.5 text-xs text-fg hover:bg-selected"
                      onClick={() =>
                        setQuantity(String(Math.max(0, (Number(quantity) || 0) + delta)))
                      }
                    >
                      +{delta}
                    </button>
                  ))}
                </div>
              )}
              {txType === 'SELL' && heldQty > 0 && (
                <div className="mt-1.5 flex flex-wrap gap-1.5">
                  {[
                    { label: '1/4', ratio: 0.25 },
                    { label: '1/2', ratio: 0.5 },
                    { label: '全部', ratio: 1 },
                  ].map((chip) => (
                    <button
                      key={chip.label}
                      type="button"
                      className="rounded border border-line bg-surface px-2 py-0.5 text-xs text-fg hover:bg-selected"
                      onClick={() =>
                        setQuantity(
                          String(
                            chip.ratio === 1
                              ? heldQty
                              : Math.max(1, Math.floor(heldQty * chip.ratio)),
                          ),
                        )
                      }
                    >
                      {chip.label}
                    </button>
                  ))}
                </div>
              )}
            </div>

            <div>
              <label className="label" htmlFor="trade-price">
                成交单价 ({targetCurrency ?? '—'})
              </label>
              <input
                id="trade-price"
                type="number"
                step="0.001"
                className="input num"
                value={price}
                placeholder="请输入价格"
                onChange={(event) => setPrice(event.target.value)}
              />
            </div>
          </div>
          )}

          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="label" htmlFor="trade-cash">
                {txType === 'DIVIDEND' ? `分红现金金额 (${targetCurrency ?? '—'})` : txType === 'FEE' ? `费用现金金额 (${targetCurrency ?? '—'})` : '现金金额（可选）'}
              </label>
              <input
                id="trade-cash"
                type="number"
                step="0.01"
                className="input num"
                value={cashAmount}
                placeholder={txType === 'DIVIDEND' || txType === 'FEE' ? '请输入现金金额' : '留空按 数量×价格'}
                onChange={(event) => setCashAmount(event.target.value)}
              />
            </div>
            <div>
              <label className="label" htmlFor="trade-note">
                备注{txType === 'ADJUSTMENT' ? '（必填）' : '（可选）'}
              </label>
              <input
                id="trade-note"
                className="input"
                value={note}
                placeholder={txType === 'ADJUSTMENT' ? '说明调整原因' : '如：触及买1执行'}
                onChange={(event) => setNote(event.target.value)}
              />
            </div>
          </div>

          {/* 成交后实时演算预览卡 */}
          {preview !== null && targetCurrency !== null && (
            <div className="rounded-xl border border-line bg-surface p-3.5 space-y-2">
              <div className="flex items-center justify-between font-bold text-fg">
                <span>成交后实时预演</span>
                <span className="pill bg-panel text-fg-muted">{targetCurrency} 账户</span>
              </div>
              <div className="flex items-center justify-between text-fg-muted">
                <span>持股数量</span>
                <span className="num font-semibold text-fg">
                  {formatNumber(preview.oldQty, 0)} → {formatNumber(preview.newQty, 0)} 股
                </span>
              </div>
              <div className="flex items-center justify-between text-fg-muted">
                <span>移动平均成本</span>
                <span className="num font-semibold text-fg">
                  {formatPrice(preview.oldAvg, targetCurrency)} → {formatPrice(preview.newAvg, targetCurrency)}
                </span>
              </div>
              <div className="flex items-center justify-between text-fg-muted">
                <span>{targetCurrency} 可用现金</span>
                <span
                  className={`num font-semibold ${
                    preview.cashAfter !== null && preview.cashAfter < 0 ? 'text-danger' : 'text-fg'
                  }`}
                >
                  {preview.cashBefore === null ? EMPTY : formatMoney(preview.cashBefore, targetCurrency)}{' '}
                  → {preview.cashAfter === null ? EMPTY : formatMoney(preview.cashAfter, targetCurrency)}
                </span>
              </div>
              {preview.realizedPnl !== null && (
                <div className="flex items-center justify-between text-fg-muted">
                  <span>预估本次已实现盈亏</span>
                  <span className={`num font-semibold ${trendClass(preview.realizedPnl)}`}>
                    {formatMoney(preview.realizedPnl, targetCurrency)}
                  </span>
                </div>
              )}
              {preview.blockReason !== null && (
                <div className="rounded-lg border border-danger/30 bg-danger/10 px-2.5 py-1.5 font-medium text-danger">
                  {preview.blockReason}
                </div>
              )}
            </div>
          )}
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-line px-5 py-3.5">
          <button type="button" className="btn-ghost" onClick={onClose}>
            取消
          </button>
          <button
            type="button"
            className="btn-primary"
            disabled={
              submitMutation.isPending ||
              preview === null ||
              preview.blockReason !== null
            }
            onClick={() => submitMutation.mutate()}
          >
            {submitMutation.isPending ? '提交中…' : isEditing ? '保存修改并重算' : '确认记账并重算'}
          </button>
        </div>
      </div>
    </div>
  )
}
