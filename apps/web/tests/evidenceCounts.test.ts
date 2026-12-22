import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  countEvidenceBySource,
  resolveAdoptedCounts,
  resolveAdoptedTotal,
  sumCounts,
} from '../src/lib/evidenceCounts.ts'

test('historical valuation #37 aggregates adopted counts from actual cards only', () => {
  // 14 adopted cards: 2 RAG + 1 QUOTE + 1 DIVIDEND + 6 ANNOUNCEMENT + 2 EXTERNAL_WEB + 1 FUNDAMENTALS + 1 VALUATION_HISTORY
  const items = [
    { source_type: 'RAG' },
    { source_type: 'RAG' },
    { source_type: 'QUOTE' },
    { source_type: 'DIVIDEND' },
    ...Array.from({ length: 6 }, () => ({ source_type: 'ANNOUNCEMENT' })),
    { source_type: 'EXTERNAL_WEB' },
    { source_type: 'EXTERNAL_WEB' },
    { source_type: 'FUNDAMENTALS' },
    { source_type: 'VALUATION_HISTORY' },
  ]
  const report = {
    total: 14,
    candidates: 20,
    // candidate distribution (legacy field) used to be shown as "adopted" by mistake
    counts: { RAG: 2, QUOTE: 1, DIVIDEND: 1, ANNOUNCEMENT: 6, EXTERNAL_WEB: 8, FUNDAMENTALS: 1, VALUATION_HISTORY: 1 },
    returnedCounts: { RAG: 2, QUOTE: 1, DIVIDEND: 1, ANNOUNCEMENT: 6, EXTERNAL_WEB: 2, FUNDAMENTALS: 1, VALUATION_HISTORY: 1 },
  }

  const adopted = resolveAdoptedCounts(report, items)
  assert.equal(adopted.EXTERNAL_WEB, 2)
  assert.equal(sumCounts(adopted), 14)
  assert.equal(resolveAdoptedTotal(report, adopted, items), items.length)
  assert.equal(sumCounts(countEvidenceBySource(items)), 14)
})

test('report-only refusal panel keeps candidate counts separate from adopted counts', () => {
  const report = {
    total: 0,
    candidates: 0,
    counts: {},
    returnedCounts: { RAG: 0, FUNDAMENTALS: 0, ANNOUNCEMENT: 0, EXTERNAL_WEB: 0 },
  }
  const adopted = resolveAdoptedCounts(report, [])
  assert.equal(sumCounts(adopted), 0)
  assert.equal(resolveAdoptedTotal(report, adopted, []), 0)
})
