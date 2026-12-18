import type { Stock } from '../api/types'

export type WatchlistSignal = 'ALL' | 'BUY_HIT' | 'SELL_HIT' | 'NEAR' | 'REVIEW_DUE'

export const WATCHLIST_SIGNAL_LABELS: Record<WatchlistSignal, string> = {
  ALL: '全部标的',
  BUY_HIT: '触及买档',
  SELL_HIT: '触及卖档',
  NEAR: '接近触发',
  REVIEW_DUE: '财报待复核',
}

export function normalizeWatchlistSignal(raw: string | null): WatchlistSignal {
  if (raw === 'BUY_HIT' || raw === 'SELL_HIT' || raw === 'NEAR' || raw === 'REVIEW_DUE') {
    return raw
  }
  return 'ALL'
}

export function stockMatchesSignal(stock: Stock, signal: WatchlistSignal): boolean {
  switch (signal) {
    case 'ALL':
      return true
    case 'BUY_HIT':
      return stock.decision?.zone === 'BUY_TRIGGERED'
    case 'SELL_HIT':
      return stock.decision?.zone === 'SELL_TRIGGERED'
    case 'NEAR':
      return (
        stock.decision?.zone === 'WAITING' &&
        stock.decision.distancePct !== null &&
        Math.abs(stock.decision.distancePct) <= 5
      )
    case 'REVIEW_DUE':
      return stock.financeReview?.needed === true
  }
}

export interface WatchlistSignalCounts {
  all: number
  buyHit: number
  sellHit: number
  near: number
  reviewDue: number
}

export function countWatchlistSignals(stocks: Stock[]): WatchlistSignalCounts {
  let buyHit = 0
  let sellHit = 0
  let near = 0
  let reviewDue = 0
  for (const stock of stocks) {
    if (stockMatchesSignal(stock, 'BUY_HIT')) {
      buyHit += 1
    }
    if (stockMatchesSignal(stock, 'SELL_HIT')) {
      sellHit += 1
    }
    if (stockMatchesSignal(stock, 'NEAR')) {
      near += 1
    }
    if (stockMatchesSignal(stock, 'REVIEW_DUE')) {
      reviewDue += 1
    }
  }
  return {
    all: stocks.length,
    buyHit,
    sellHit,
    near,
    reviewDue,
  }
}
