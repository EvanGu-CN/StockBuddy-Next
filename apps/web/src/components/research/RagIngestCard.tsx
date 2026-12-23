import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useEffect, useMemo, useRef, useState } from 'react'
import { api } from '../../api/client'
import type { RagDocument, RagSyncResult } from '../../api/types'
import { errorText } from '../../lib/errors'
import { EMPTY } from '../../lib/format'
import {
  QUICK_FISCAL_PERIODS,
  RAG_SOURCE_TYPES,
  currencyOfMarket,
  displayCodeFromSecid,
  formatFileSize,
  marketLabel,
  parsePdfFileName,
  sourceTypeLabel,
  subjectKey,
  validatePdfFile,
  type RagSourceType,
  type ResearchSubject,
} from '../../lib/ragIngest'
import ErrorState from '../ErrorState'
import StatusPill from '../StatusPill'

interface RagIngestCardProps {
  subject: ResearchSubject
  onSelectSubject: (next: ResearchSubject) => void
  knownSubjects: ResearchSubject[]
  documents: RagDocument[]
  documentsError: unknown
  onRetryDocuments: () => void
  onUploaded: (doc: RagDocument, wasDedup: boolean) => void
  onQuickSearchStock: (next: ResearchSubject) => void
}

interface CompletedIngestBanner {
  doc: RagDocument
  wasDedup: boolean
  targetSubject: ResearchSubject
}

function mergeSubjects(primary: ResearchSubject[], extra: ResearchSubject[]): ResearchSubject[] {
  const seen = new Set<string>()
  const merged: ResearchSubject[] = []
  for (const item of [...primary, ...extra]) {
    const key = subjectKey(item.market, item.secid)
    if (!seen.has(key)) {
      seen.add(key)
      merged.push(item)
    }
  }
  return merged
}

export default function RagIngestCard({
  subject,
  onSelectSubject,
  knownSubjects,
  documents,
  documentsError,
  onRetryDocuments,
  onUploaded,
  onQuickSearchStock,
}: RagIngestCardProps) {
  const queryClient = useQueryClient()
  const fileInputRef = useRef<HTMLInputElement>(null)
  const resolveSeqRef = useRef(0)
  const existingParsedUidsRef = useRef<Set<string>>(new Set())

  const [isDragging, setIsDragging] = useState(false)
  const [selectedFile, setSelectedFile] = useState<File | null>(null)
  const [fileError, setFileError] = useState<string | null>(null)

  const [sourceType, setSourceType] = useState<RagSourceType>('ANNUAL_REPORT')
  const [fiscalPeriod, setFiscalPeriod] = useState('')
  const [title, setTitle] = useState('')
  const [detectedSubjects, setDetectedSubjects] = useState<ResearchSubject[]>([])
  const [clueLabel, setClueLabel] = useState<string | null>(null)
  const [ignoreConflict, setIgnoreConflict] = useState(false)

  const [step1Done, setStep1Done] = useState(false)
  const [elapsedSec, setElapsedSec] = useState(0)
  const [completedBanner, setCompletedBanner] = useState<CompletedIngestBanner | null>(null)
  const [syncResult, setSyncResult] = useState<RagSyncResult | null>(null)
  const [docScope, setDocScope] = useState<'CURRENT' | 'ALL'>('CURRENT')

  const activeKey = subjectKey(subject.market, subject.secid)

  const syncMutation = useMutation({
    mutationFn: (target: ResearchSubject) =>
      api.rag.syncFilings({
        market: target.market,
        secid: target.secid,
        stockName: target.stockName,
        maxDocs: 3,
      }),
    onSuccess: (result) => {
      setSyncResult(result)
      void queryClient.invalidateQueries({ queryKey: ['rag-documents'] })
    },
  })

  useEffect(() => {
    setSyncResult(null)
    syncMutation.reset()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeKey])

  const uploadMutation = useMutation({
    mutationFn: async (payload: {
      file: File
      target: ResearchSubject
      docTitle: string
      docSourceType: RagSourceType
      docFiscalPeriod: string
    }) => {
      const form = new FormData()
      form.append('file', payload.file)
      form.append('market', payload.target.market)
      form.append('secid', payload.target.secid)
      form.append('stock_name', payload.target.stockName)
      form.append('title', payload.docTitle)
      form.append('source_type', payload.docSourceType)
      if (payload.docFiscalPeriod.trim() !== '') {
        form.append('fiscal_period', payload.docFiscalPeriod.trim())
      }
      return api.rag.upload(form)
    },
    onSuccess: (doc, variables) => {
      const wasDedup = existingParsedUidsRef.current.has(doc.docUid)
      setSelectedFile(null)
      setDetectedSubjects([])
      setClueLabel(null)
      setIgnoreConflict(false)
      setCompletedBanner({
        doc,
        wasDedup,
        targetSubject: variables.target,
      })
      void queryClient.invalidateQueries({ queryKey: ['rag-documents'] })
      onUploaded(doc, wasDedup)
    },
  })

  // 上传过程耗时计时与阶段 1 完成反馈
  useEffect(() => {
    if (!uploadMutation.isPending) {
      setStep1Done(false)
      setElapsedSec(0)
      return
    }
    setStep1Done(false)
    setElapsedSec(0)
    const stepTimer = window.setTimeout(() => setStep1Done(true), 1200)
    const secTimer = window.setInterval(() => {
      setElapsedSec((prev) => prev + 1)
    }, 1000)
    return () => {
      window.clearTimeout(stepTimer)
      window.clearInterval(secTimer)
    }
  }, [uploadMutation.isPending])

  function handlePickedFile(file: File | null) {
    setFileError(null)
    setCompletedBanner(null)
    uploadMutation.reset()

    if (file === null) {
      return
    }
    const validationError = validatePdfFile(file)
    if (validationError !== null) {
      setFileError(validationError)
      return
    }

    const parsed = parsePdfFileName(file.name, knownSubjects)
    setSelectedFile(file)
    setSourceType(parsed.sourceType)
    setFiscalPeriod(parsed.fiscalPeriod)
    setTitle(parsed.title)
    setDetectedSubjects(parsed.matchedKnownSubjects)
    setClueLabel(parsed.stockKeyword)
    setIgnoreConflict(false)

    // 当提取出标的线索，且本地匹配未命中当前标的或仅命中单边市场时，静默调用 resolve 补齐 A/H 候选
    const matchedActiveLocally = parsed.matchedKnownSubjects.some(
      (item) => subjectKey(item.market, item.secid) === activeKey,
    )
    const hasBothMarketsLocally =
      parsed.matchedKnownSubjects.some((item) => item.market === 'A_SHARE') &&
      parsed.matchedKnownSubjects.some((item) => item.market === 'HK_STOCK')

    if (parsed.stockKeyword !== null && (!matchedActiveLocally || !hasBothMarketsLocally)) {
      const seq = resolveSeqRef.current + 1
      resolveSeqRef.current = seq
      void api.stocks
        .resolve(parsed.stockKeyword)
        .then((res) => {
          if (resolveSeqRef.current !== seq) {
            return
          }
          const remoteSubjects: ResearchSubject[] = res.items.map((item) => ({
            market: item.market,
            secid: item.secid,
            stockName: item.name,
            currency: item.currency || currencyOfMarket(item.market),
          }))
          setDetectedSubjects((prev) => mergeSubjects(prev, remoteSubjects))
        })
        .catch(() => {
          // 行情联想失败时静默降级，仅使用本地已知标的匹配结果
        })
    }
  }

  function clearSelectedFile() {
    resolveSeqRef.current += 1
    setSelectedFile(null)
    setFileError(null)
    setDetectedSubjects([])
    setClueLabel(null)
    setIgnoreConflict(false)
    uploadMutation.reset()
  }

  function handleSubmit() {
    if (selectedFile === null || uploadMutation.isPending) {
      return
    }
    const trimmedTitle = title.trim()
    if (trimmedTitle === '') {
      setFileError('请输入文档标题')
      return
    }
    existingParsedUidsRef.current = new Set(
      documents.filter((doc) => doc.status === 'PARSED').map((doc) => doc.docUid),
    )
    uploadMutation.mutate({
      file: selectedFile,
      target: subject,
      docTitle: trimmedTitle,
      docSourceType: sourceType,
      docFiscalPeriod: fiscalPeriod,
    })
  }

  const conflictVisible =
    selectedFile !== null &&
    !uploadMutation.isPending &&
    !ignoreConflict &&
    detectedSubjects.length > 0 &&
    !detectedSubjects.some((item) => subjectKey(item.market, item.secid) === activeKey)

  const currentDocs = useMemo(
    () => documents.filter((doc) => subjectKey(doc.market, doc.secid) === activeKey),
    [documents, activeKey],
  )
  const visibleDocs = docScope === 'CURRENT' ? currentDocs : documents

  const submitSuffix = [subject.stockName, [fiscalPeriod.trim(), sourceTypeLabel(sourceType)].filter(Boolean).join(' ')]
    .filter(Boolean)
    .join(' · ')

  return (
    <section className="card space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 className="text-base font-bold text-white">公告 PDF 入库</h2>
          <p className="mt-0.5 text-xs text-slate-400">
            文件优先识别 · 自动绑定顶部标的 · SHA-256 重复文件秒传
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            className="btn-ghost px-3 py-1.5 text-xs font-medium"
            disabled={syncMutation.isPending || uploadMutation.isPending}
            onClick={() => {
              setSyncResult(null)
              syncMutation.mutate(subject)
            }}
          >
            {syncMutation.isPending ? '正在同步官方财报…' : '一键同步官方财报'}
          </button>
          <span className="num text-xs text-slate-500">PDF ≤ 20MB</span>
        </div>
      </div>

      {syncMutation.isError && (
        <div className="rounded-xl border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-300">
          {errorText(syncMutation.error, '官方财报同步失败，请稍后重试或手动上传 PDF')}
        </div>
      )}

      {syncResult !== null && !syncMutation.isPending && (
        <div className="rounded-xl border border-emerald-500/35 bg-emerald-500/10 p-3 space-y-2 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="font-semibold text-emerald-300">
              {syncResult.totalAvailable === 0
                ? '暂未检索到可自动拉取的官方定期报告 PDF，可在下方手动上传'
                : `官方财报同步完成：新入库 ${syncResult.ingestedCount} 份，已有跳过 ${syncResult.skippedCount} 份${syncResult.failedCount > 0 ? `，失败 ${syncResult.failedCount} 份` : ''}`}
            </span>
            <button
              type="button"
              onClick={() => onQuickSearchStock(subject)}
              className="btn-ghost px-2 py-0.5 text-xs"
            >
              立即检索
            </button>
          </div>
          {syncResult.synced.length > 0 && (
            <div className="text-slate-200">
              新增：{syncResult.synced.map((item) => item.title ?? item.fiscalPeriod ?? '报告').join('、')}
            </div>
          )}
        </div>
      )}

      {/* 文件优先拖拽热区 */}
      <div
        role="button"
        tabIndex={0}
        aria-label="拖拽公告或研报 PDF 到此处，或点击选择文件"
        onClick={() => fileInputRef.current?.click()}
        onKeyDown={(event) => {
          if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault()
            fileInputRef.current?.click()
          }
        }}
        onDragOver={(event) => {
          event.preventDefault()
          setIsDragging(true)
        }}
        onDragLeave={() => setIsDragging(false)}
        onDrop={(event) => {
          event.preventDefault()
          setIsDragging(false)
          const dropped = event.dataTransfer.files?.[0] ?? null
          handlePickedFile(dropped)
        }}
        className={`rounded-xl border-2 border-dashed px-4 py-5 text-center transition cursor-pointer ${
          isDragging
            ? 'border-brand bg-brand/10'
            : 'border-line bg-ink/40 hover:border-brand/60'
        }`}
      >
        <input
          ref={fileInputRef}
          type="file"
          accept="application/pdf,.pdf"
          className="hidden"
          onChange={(event) => {
            const picked = event.target.files?.[0] ?? null
            handlePickedFile(picked)
            event.target.value = ''
          }}
        />
        <div className="text-sm font-semibold text-slate-100">
          拖入公告 / 研报 PDF，或点击选择本地文件
        </div>
        <p className="mt-1 text-xs text-slate-400">
          系统将自动识别年份、报告类型、财期与标的线索，避免错挂或重复手填
        </p>
      </div>

      {fileError !== null && (
        <div className="rounded-xl border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-300">
          {fileError}
        </div>
      )}

      {/* 跨标的防呆纠偏条 */}
      {conflictVisible && (
        <div className="rounded-xl border border-amber-500/40 bg-amber-500/10 p-3.5 space-y-2.5">
          <div className="text-xs font-semibold text-amber-300">
            检测到文件名与当前研究标的不一致（防串台保护）
          </div>
          <p className="text-xs text-slate-200 leading-relaxed">
            文件名线索{clueLabel ? `「${clueLabel}」` : ''}与当前标的「{subject.stockName} ·{' '}
            {marketLabel(subject.market)} {displayCodeFromSecid(subject.secid)}」不匹配，直接入库会导致证据串台。
          </p>
          <div className="flex flex-wrap items-center gap-2">
            {detectedSubjects.slice(0, 4).map((candidate) => (
              <button
                key={subjectKey(candidate.market, candidate.secid)}
                type="button"
                onClick={() => onSelectSubject(candidate)}
                className="rounded-control bg-amber-400 px-3 py-1.5 text-xs font-semibold text-ink hover:bg-amber-300 transition"
              >
                切换为 {candidate.stockName} · {marketLabel(candidate.market)}{' '}
                {displayCodeFromSecid(candidate.secid)}
              </button>
            ))}
            <button
              type="button"
              onClick={() => setIgnoreConflict(true)}
              className="btn-ghost px-3 py-1.5 text-xs"
            >
              忽略并继续
            </button>
          </div>
        </div>
      )}

      {/* 极简元信息确认条（仅选入文件后展开） */}
      {selectedFile !== null && !uploadMutation.isPending && (
        <div className="rounded-xl border border-line bg-ink/50 p-4 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-line/70 pb-3">
            <div className="flex min-w-0 items-center gap-2">
              <span className="pill bg-brand/15 font-mono text-brand shrink-0">PDF</span>
              <span className="truncate text-sm font-semibold text-white">{selectedFile.name}</span>
              <span className="num text-xs text-slate-400 shrink-0">
                {formatFileSize(selectedFile.size)}
              </span>
            </div>
            <button
              type="button"
              onClick={clearSelectedFile}
              className="text-xs text-slate-400 hover:text-red-300 shrink-0"
            >
              移除文件
            </button>
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-line/80 bg-panel/60 px-3 py-2 text-xs">
            <div className="flex flex-wrap items-center gap-2">
              <span className="text-slate-400">入库归属：</span>
              <span className="font-semibold text-white">
                {subject.stockName} · {marketLabel(subject.market)}{' '}
                {displayCodeFromSecid(subject.secid)}
              </span>
              <span className="num text-slate-500">secid: {subject.secid}</span>
            </div>
            <span className="text-slate-500">如需变更请在顶部切换标的</span>
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between">
              <span className="text-xs font-medium text-slate-400">文档类型</span>
              <span className="text-xs text-brand">已自动识别</span>
            </div>
            <div className="flex flex-wrap gap-2">
              {RAG_SOURCE_TYPES.map((item) => {
                const active = sourceType === item.value
                return (
                  <button
                    key={item.value}
                    type="button"
                    onClick={() => setSourceType(item.value)}
                    className={`rounded-lg border px-3 py-1 text-xs font-medium transition ${
                      active
                        ? 'border-brand bg-brand text-ink font-semibold'
                        : 'border-line bg-ink/60 text-slate-200 hover:border-brand/50'
                    }`}
                  >
                    {item.label}
                  </button>
                )
              })}
            </div>
          </div>

          <div className="grid gap-3 sm:grid-cols-12 items-end">
            <div className="sm:col-span-5 space-y-1.5">
              <label className="block text-xs font-medium text-slate-400" htmlFor="rag-fiscal-input">
                财期
              </label>
              <div className="flex flex-wrap gap-1.5">
                {QUICK_FISCAL_PERIODS.map((fp) => (
                  <button
                    key={fp}
                    type="button"
                    onClick={() => setFiscalPeriod(fp)}
                    className={`num rounded-md border px-2 py-0.5 text-xs transition ${
                      fiscalPeriod === fp
                        ? 'border-brand bg-brand text-ink font-semibold'
                        : 'border-line bg-ink/60 text-slate-400 hover:text-slate-200'
                    }`}
                  >
                    {fp}
                  </button>
                ))}
              </div>
              <input
                id="rag-fiscal-input"
                className="input num py-1.5 text-xs"
                placeholder="如 2024A / 2024H1"
                value={fiscalPeriod}
                onChange={(event) => setFiscalPeriod(event.target.value)}
              />
            </div>

            <div className="sm:col-span-7 space-y-1.5">
              <div className="flex items-center justify-between">
                <label className="block text-xs font-medium text-slate-400" htmlFor="rag-title-input">
                  文档标题
                </label>
                <span className="text-xs text-slate-500">已自动识别，可微调</span>
              </div>
              <input
                id="rag-title-input"
                className="input py-1.5 text-xs"
                value={title}
                onChange={(event) => setTitle(event.target.value)}
              />
            </div>
          </div>

          {uploadMutation.isError && (
            <div className="rounded-xl border border-red-500/40 bg-red-500/10 px-3 py-2 text-xs text-red-300">
              {errorText(uploadMutation.error, '入库失败')}
            </div>
          )}

          <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
            <span className="text-xs text-slate-500">入库后自动同步至当前标的向量与 BM25 索引</span>
            <button
              type="button"
              className="btn-primary text-xs"
              disabled={title.trim() === '' || uploadMutation.isPending}
              onClick={handleSubmit}
            >
              确认入库（{submitSuffix}）
            </button>
          </div>
        </div>
      )}

      {/* 上传分步反馈（真实请求期间） */}
      {uploadMutation.isPending && (
        <div className="rounded-xl border border-brand/30 bg-ink/50 p-4 space-y-3">
          <div className="flex items-center justify-between gap-2">
            <div className="text-sm font-semibold text-white">正在解析入库：{title || selectedFile?.name}</div>
            <span className="num pill bg-brand/15 text-brand">已耗时 {elapsedSec}s</span>
          </div>
          <div className="grid gap-2 sm:grid-cols-3 text-xs">
            <div
              className={`rounded-lg border px-3 py-2 ${
                step1Done
                  ? 'border-emerald-500/40 bg-emerald-500/10 text-emerald-300'
                  : 'border-brand/40 bg-brand/10 text-brand'
              }`}
            >
              {step1Done ? '✓ ' : '● '}1. 上传文件与 SHA-256 去重校验
            </div>
            <div
              className={`rounded-lg border px-3 py-2 ${
                step1Done
                  ? 'border-brand/40 bg-brand/10 text-brand'
                  : 'border-line bg-ink/40 text-slate-400'
              }`}
            >
              {step1Done ? '● ' : '○ '}2. PDF 分页与表格感知切片
            </div>
            <div className="rounded-lg border border-line bg-ink/40 px-3 py-2 text-slate-400">
              ○ 3. 写入 Qdrant 与 BM25 索引
            </div>
          </div>
          <p className="text-xs text-slate-400">
            大型年报解析通常需 10~60 秒，请保持页面开启（最长等待 180 秒）。
          </p>
        </div>
      )}

      {/* 入库完成 / 秒传复用反馈条 */}
      {completedBanner !== null && !uploadMutation.isPending && (
        <div className="rounded-xl border border-emerald-500/40 bg-emerald-500/10 p-3.5 space-y-2.5">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="text-sm font-semibold text-emerald-300">
              {completedBanner.wasDedup
                ? `秒传复用（SHA-256 命中既有索引）：${completedBanner.doc.title}`
                : `入库完成：${completedBanner.doc.title}`}
            </div>
            <StatusPill status={completedBanner.doc.status} />
          </div>
          <div className="text-xs text-slate-200">
            归属：{completedBanner.targetSubject.stockName} ·{' '}
            {marketLabel(completedBanner.targetSubject.market)}{' '}
            {displayCodeFromSecid(completedBanner.targetSubject.secid)} ·{' '}
            {completedBanner.doc.pageCount ?? EMPTY} 页
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <button
              type="button"
              onClick={() => onQuickSearchStock(completedBanner.targetSubject)}
              className="btn-primary px-3 py-1.5 text-xs"
            >
              立即在右侧检索
            </button>
            <button
              type="button"
              onClick={() => {
                setCompletedBanner(null)
                fileInputRef.current?.click()
              }}
              className="btn-ghost px-3 py-1.5 text-xs"
            >
              继续上传下一份
            </button>
          </div>
        </div>
      )}

      {/* 知识库资料清单 */}
      <div className="space-y-2.5 pt-1">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <h3 className="text-sm font-bold text-slate-100">知识库资料清单</h3>
          <div className="inline-flex rounded-lg border border-line bg-ink/60 p-0.5 text-xs">
            <button
              type="button"
              onClick={() => setDocScope('CURRENT')}
              className={`num rounded-md px-2.5 py-1 font-medium transition ${
                docScope === 'CURRENT'
                  ? 'bg-brand text-ink font-semibold'
                  : 'text-slate-400 hover:text-slate-200'
              }`}
            >
              仅当前标的 ({currentDocs.length})
            </button>
            <button
              type="button"
              onClick={() => setDocScope('ALL')}
              className={`num rounded-md px-2.5 py-1 font-medium transition ${
                docScope === 'ALL'
                  ? 'bg-brand text-ink font-semibold'
                  : 'text-slate-400 hover:text-slate-200'
              }`}
            >
              全部资料 ({documents.length})
            </button>
          </div>
        </div>

        {documentsError !== null && documentsError !== undefined && (
          <ErrorState
            error={documentsError}
            title="资料列表读取失败"
            onRetry={onRetryDocuments}
            compact
          />
        )}

        <div className="max-h-60 space-y-2 overflow-y-auto pr-1">
          {visibleDocs.map((document) => (
            <div
              key={document.docUid}
              className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-line bg-ink/40 px-3 py-2.5"
            >
              <div className="min-w-0 space-y-1">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="truncate text-sm font-medium text-white">{document.title}</span>
                  <span className="pill bg-slate-500/15 text-slate-300">
                    {sourceTypeLabel(document.sourceType)}
                  </span>
                  {document.shared === true && (
                    <span className="pill bg-emerald-500/15 text-emerald-300">
                      官方同步
                    </span>
                  )}
                  {document.fiscalPeriod !== null && document.fiscalPeriod !== '' && (
                    <span className="num pill bg-ink/80 text-slate-300 border border-line">
                      {document.fiscalPeriod}
                    </span>
                  )}
                </div>
                <div className="num text-xs text-slate-500">
                  {document.stockName} · {marketLabel(document.market)}{' '}
                  {displayCodeFromSecid(document.secid)} · {document.pageCount ?? EMPTY} 页 ·{' '}
                  {document.docUid.slice(0, 10)}…
                </div>
              </div>
              <div className="flex shrink-0 items-center gap-2">
                <StatusPill status={document.status} />
                <button
                  type="button"
                  onClick={() =>
                    onQuickSearchStock({
                      market: document.market,
                      secid: document.secid,
                      stockName: document.stockName,
                      currency: currencyOfMarket(document.market),
                    })
                  }
                  className="btn-ghost px-2.5 py-1 text-xs"
                >
                  检索此标的
                </button>
              </div>
            </div>
          ))}

          {visibleDocs.length === 0 && !documentsError && (
            <div className="rounded-xl border border-dashed border-line bg-ink/30 px-3 py-6 text-center text-xs text-slate-500">
              {docScope === 'CURRENT'
                ? `「${subject.stockName} · ${marketLabel(subject.market)}」暂无已入库资料，请在上方拖入公告 PDF。`
                : '暂无已入库 PDF 资料。'}
            </div>
          )}
        </div>
      </div>
    </section>
  )
}
