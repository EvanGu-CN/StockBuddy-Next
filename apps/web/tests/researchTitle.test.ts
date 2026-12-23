import assert from 'node:assert/strict'
import { test } from 'node:test'

import { cleanReportSummary, formatResearchTitle } from '../src/lib/research.ts'
import { compactContextParts } from '../src/lib/format.ts'

test('legacy report titles map to Chinese stock name with date and no market prefix', () => {
  assert.deepEqual(
    formatResearchTitle('A_SHARE 1.601318 投研报告', 'A_SHARE', '1.601318', '中国平安', '2026-12-18T09:30:00'),
    { text: '中国平安 · 投研报告（2026-12-18）', isExample: false },
  )
  assert.deepEqual(
    formatResearchTitle('A股 601318 投研报告', 'A_SHARE', '1.601318', null, '2026-12-18T09:30:00'),
    { text: '601318 · 投研报告（2026-12-18）', isExample: false },
  )
  assert.deepEqual(
    formatResearchTitle('HK_STOCK 116.00700 投研报告', 'HK_STOCK', '116.00700', '腾讯控股', '2026-12-18T09:30:00'),
    { text: '腾讯控股 · 投研报告（2026-12-18）', isExample: false },
  )
})

test('report summaries drop internal markers and English enums', () => {
  const summary = '总市值9721.99亿元 [quote:87fbfc496d1f0c274a06]，盈利与股东回报同步改善 [fund:b6e8dd91ec20bb6dd6e7]（FUNDAMENTALS）。'
  const cleaned = cleanReportSummary(summary)
  assert.equal(cleaned.includes('quote:'), false)
  assert.equal(cleaned.includes('fund:'), false)
  assert.equal(cleaned.includes('FUNDAMENTALS'), false)
  assert.equal(cleaned.includes('87fbfc496d1f0c274a06'), false)
  assert.match(cleaned, /总市值9721\.99亿元/)
})

test('truncated citation markers left by historical summaries are removed', () => {
  const cleaned = cleanReportSummary('营收同比增长 6.45%，盈利与股东回报同步改善 [fund:b6e8')
  assert.equal(cleaned, '营收同比增长 6.45%，盈利与股东回报同步改善')
  assert.equal(cleaned.includes('[fund'), false)
  assert.equal(cleaned.includes('b6e8'), false)
})

test('wrapped chunk_uid markers and truncated variants are removed from summaries', () => {
  const cleaned = cleanReportSummary('归母净利 722.01 亿元 [chunk_uid:158691908efe373f7138]，同比 +42.28% [chunk_uid:15869')
  assert.equal(cleaned, '归母净利 722.01 亿元，同比 +42.28%')
  assert.equal(cleaned.includes('chunk_uid'), false)
  assert.equal(cleaned.includes('158691908efe373f7138'), false)
})

test('ledger context parts do not repeat the stock name already in the conversation title', () => {
  assert.deepEqual(
    compactContextParts(['问段永平', '中国平安', '中国平安 · 刚才系统给中国平安算出的 AI 加权现值是 75…']),
    ['问段永平', '中国平安', '刚才系统给中国平安算出的 AI 加权现值是 75…'],
  )
  assert.deepEqual(compactContextParts(['AI 估值', '中国平安', '中国平安']), ['AI 估值', '中国平安'])
  assert.deepEqual(compactContextParts(['问段永平', null, '  ']), ['问段永平'])
})
