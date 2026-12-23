import assert from 'node:assert/strict'
import { test } from 'node:test'

import {
  buildCitationRegistry,
  CITATION_UID_LIKE_RE,
  formatReportCitationLocation,
  formatReportCitationSource,
  formatReportCitationTitle,
  normalizeReportMarkdown,
  stripLegacyEvidenceSection,
  translateSourceEnums,
  unwrapCitationToken,
} from '../src/lib/reportReading.ts'

test('normalizeReportMarkdown drops legacy appendix and translates English enums', () => {
  const raw = [
    '## 核心结论',
    '营收增长 8% [fund:A_SHARE:1.601318:2026-09-30]。',
    '',
    '## 证据与引用',
    '- 3（FUNDAMENTALS，2026-09-30） 4（DIVIDEND，2026-06-30） 20（RAG，2026-06-30）',
  ].join('\n')

  const normalized = normalizeReportMarkdown(raw)
  assert.equal(normalized.includes('证据与引用'), false)
  assert.equal(normalized.includes('FUNDAMENTALS'), false)
  assert.equal(normalized.includes('DIVIDEND'), false)
  assert.equal(normalized.includes('RAG'), false)
  assert.match(normalized, /营收增长 8%/)
  // 正文内的引用角标保留，由 MarkdownView 映射为数字角标
  assert.equal(normalized.includes('[fund:A_SHARE:1.601318:2026-09-30]'), true)
})

test('translateSourceEnums maps every internal enum to Chinese', () => {
  assert.equal(
    translateSourceEnums('FUNDAMENTALS EXTERNAL_WEB ANNOUNCEMENT DIVIDEND QUOTE RAG'),
    '财报数据 联网资料 公告 分红记录 实时行情 资料库',
  )
})

test('translateSourceEnums handles uncertainty variants such as 为MEDIUM', () => {
  assert.equal(
    translateSourceEnums('综合判断不确定性为MEDIUM：近两年财报齐备'),
    '综合判断不确定性为中：近两年财报齐备',
  )
  assert.equal(translateSourceEnums('不确定性是HIGH'), '不确定性是高')
  assert.equal(translateSourceEnums('不确定性 MEDIUM'), '不确定性：中')
})

test('legacy evidence section is removed only for that heading', () => {
  const raw = '## 核心结论\n内容\n## 证据与引用\n- 旧清单\n## 风险\n风险内容'
  const stripped = stripLegacyEvidenceSection(raw)
  assert.equal(stripped.includes('证据与引用'), false)
  assert.equal(stripped.includes('旧清单'), false)
  assert.equal(stripped.includes('## 风险'), true)
  assert.equal(stripped.includes('风险内容'), true)
})

test('formatReportCitationTitle never exposes RAG 片段 or chunk hashes', () => {
  assert.equal(
    formatReportCitationTitle({
      chunkUid: '62748ad1ab12cd34ef56-p1-c0',
      pageNo: 1,
      sectionPath: null,
      title: '【示例数据】中国平安 2025 年度报告节选',
      sourceType: 'RAG',
      asOf: '2026-06-30',
    }),
    '【示例数据】中国平安 2025 年度报告节选',
  )
  assert.equal(
    formatReportCitationTitle({
      chunkUid: '62748ad1ab12cd34ef56-p2-c0',
      pageNo: 2,
      sectionPath: null,
      title: 'RAG 片段',
      sourceType: 'RAG',
      asOf: '2026-06-30',
    }),
    '资料库文档（2026-06-30，第 2 页）',
  )
  assert.equal(
    formatReportCitationTitle({
      chunkUid: 'fund:A_SHARE:1.601318:2026-09-30',
      pageNo: null,
      sectionPath: null,
      title: null,
      sourceType: 'FUNDAMENTALS',
      asOf: '2026-09-30',
    }),
    '财报快照（2026-09-30）',
  )
})

test('citation source and location never show internal RAG wording', () => {
  const legacyRag = {
    chunkUid: '62748ad1ab12cd34ef56-p1-c0',
    pageNo: 1,
    sectionPath: 'RAG 片段',
    title: 'RAG 片段',
    sourceType: 'RAG',
    asOf: '2026-06-30',
  }
  assert.equal(formatReportCitationSource(legacyRag), '内部资料库')
  assert.equal(formatReportCitationLocation(legacyRag), '第 1 页')

  assert.equal(
    formatReportCitationLocation({
      chunkUid: 'cb1490fc7145a99dbee52e484947ce6a5d213226af7dfb6472659a7ca162622e-p1-c0',
      pageNo: null,
      sectionPath: null,
      title: 'RAG 片段',
      sourceType: 'RAG',
    }),
    '第 1 页',
  )

  assert.equal(
    formatReportCitationSource({
      chunkUid: 'fund:A_SHARE:1.601318:2026-09-30',
      pageNo: null,
      sectionPath: null,
      sourceType: 'FUNDAMENTALS',
    }),
    '财报数据',
  )
  assert.equal(
    formatReportCitationLocation({
      chunkUid: 'web:1',
      pageNo: null,
      sectionPath: '管理层讨论与分析',
      sourceType: 'EXTERNAL_WEB',
    }),
    '管理层讨论与分析',
  )
})

test('CITATION_UID_LIKE_RE and unwrapCitationToken handle wrapped chunk_uid and extra prefixes', () => {
  assert.equal(CITATION_UID_LIKE_RE.test('chunk_uid:158691908efe373f7138'), true)
  assert.equal(CITATION_UID_LIKE_RE.test('chunk_uid:fund:158691908efe373f7138'), true)
  assert.equal(CITATION_UID_LIKE_RE.test('chunk_uid=158691908efe373f7138'), true)
  assert.equal(CITATION_UID_LIKE_RE.test('fx:abc12345'), true)
  assert.equal(CITATION_UID_LIKE_RE.test('task:abc12345'), true)
  assert.equal(unwrapCitationToken('chunk_uid:158691908efe373f7138'), '158691908efe373f7138')
  assert.equal(unwrapCitationToken('chunk_uid=fund:158691908efe373f7138'), 'fund:158691908efe373f7138')
  assert.equal(unwrapCitationToken('uid: 158691908efe373f7138'), '158691908efe373f7138')
})

test('buildCitationRegistry maps wrapped chunk_uid suffix back to canonical citation without duplicates', () => {
  const citations = [
    {
      chunkUid: 'fund:158691908efe373f7138',
      pageNo: null,
      sectionPath: null,
      title: '宁德时代 2025 年报快照',
      sourceType: 'FUNDAMENTALS',
      asOf: '2026-12-22',
    },
  ]
  const md = '归母净利 722.01 亿元 [chunk_uid:158691908efe373f7138]，再次提及 [fund:158691908efe373f7138]。'
  const { indexMap, metaMap, orderedCitations } = buildCitationRegistry(md, citations)

  assert.equal(orderedCitations.length, 1)
  assert.equal(orderedCitations[0].chunkUid, 'fund:158691908efe373f7138')
  assert.equal(orderedCitations[0].title, '宁德时代 2025 年报快照')
  assert.equal(indexMap.get('chunk_uid:158691908efe373f7138'), 1)
  assert.equal(indexMap.get('fund:158691908efe373f7138'), 1)
  assert.equal(metaMap.get('chunk_uid:158691908efe373f7138')?.chunkUid, 'fund:158691908efe373f7138')
})
