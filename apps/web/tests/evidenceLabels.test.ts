import assert from 'node:assert/strict'
import { test } from 'node:test'

import { formatEvidenceSnippet, formatScaledDecimal } from '../src/lib/evidenceLabels.ts'

test('raw yuan amounts convert to 亿 with thousands separators and two decimals', () => {
  assert.equal(formatScaledDecimal('700281340000', 8), '7,002.81')
  assert.equal(formatScaledDecimal('507538000000', 8), '5,075.38')
  assert.equal(formatScaledDecimal('96645000000', 8), '966.45')
  assert.equal(
    formatEvidenceSnippet('营收=700281340000，归母净利=96645000000'),
    '营收=7,002.81 亿，归母净利=966.45 亿',
  )
})

test('already formatted snippet values are idempotent (P0-04 regression)', () => {
  const formatted = '2026-09-30（三季报，人民币）：营收=7,002.81亿，归母净利=966.45亿，营收同比=-12.58%'
  assert.equal(formatEvidenceSnippet(formatted), formatted)
  assert.equal(
    formatEvidenceSnippet('2026-09-30(Q3, CNY)：营收=7,002.81亿'),
    '2026-09-30（三季报，人民币）：营收=7,002.81亿',
  )
})

test('negative percentages, missing values and HKD amounts stay legal', () => {
  assert.equal(formatEvidenceSnippet('营收同比=-12.58%，净利同比=—'), '营收同比=-12.58%，净利同比=—')
  assert.equal(formatEvidenceSnippet('营收=700281340000港元'), '营收=7,002.81 亿港元')
  assert.equal(formatEvidenceSnippet('营收=50753800港元'), '营收=5,075.38 万港元')
  assert.equal(formatEvidenceSnippet('营收=7,002.81亿港元'), '营收=7,002.81亿港元')
})
