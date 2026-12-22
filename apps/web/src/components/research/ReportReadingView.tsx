import { useMemo, useState } from 'react'
import type { ReportSection } from '../../api/types'
import { EMPTY } from '../../lib/format'
import { formatEvidenceSnippet } from '../../lib/evidenceLabels'
import {
  buildCitationRegistry,
  formatReportCitationLocation,
  formatReportCitationSource,
  formatReportCitationTitle,
  normalizeReportMarkdown,
  parseCitations,
  sourceTypeLabel,
  splitReportSections,
} from '../../lib/reportReading'
import MarkdownView from '../MarkdownView'

/**
 * 研究阅读视图：保留原始章节结构，将正文引用折叠为紧凑上标数字，
 * 支持一键切换纯净阅读、就地查看当前引用溯源卡片与底部编号来源列表。
 */
export default function ReportReadingView({
  markdown,
  citationsJson,
  citationsLabel = '引用',
}: {
  markdown: string
  citationsJson: string | null
  citationsLabel?: string
}) {
  const [openCitation, setOpenCitation] = useState<string | null>(null)
  const [hideCitations, setHideCitations] = useState(false)

  const displayMarkdown = useMemo(() => normalizeReportMarkdown(markdown), [markdown])
  const sections: ReportSection[] = useMemo(() => splitReportSections(displayMarkdown), [displayMarkdown])
  const rawCitations = useMemo(() => parseCitations(citationsJson), [citationsJson])
  const { indexMap, metaMap, orderedCitations } = useMemo(
    () => buildCitationRegistry(markdown, rawCitations),
    [markdown, rawCitations],
  )
  const activeCitation = openCitation !== null ? (metaMap.get(openCitation) ?? null) : null

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
        <div className="flex flex-wrap items-center gap-2">
          <span className="pill bg-surface text-fg-muted">结构化阅读</span>
          <span>保留原始章节；正文引用已折叠为数字角标，点击即可溯源</span>
        </div>
        <button
          type="button"
          onClick={() => {
            setHideCitations((prev) => !prev)
            setOpenCitation(null)
          }}
          className="rounded-lg border border-line bg-surface px-2.5 py-1 text-[11px] font-medium text-fg transition hover:border-ai-border hover:text-ai"
        >
          {hideCitations ? '显示角标 [1]' : '隐藏角标'}
        </button>
      </div>

      {activeCitation !== null && (
        <div className="sticky top-2 z-20 rounded-xl border border-ai-border bg-panel p-3.5 shadow-md">
          <div className="flex items-start justify-between gap-3">
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <span className="inline-flex h-5 min-w-[20px] items-center justify-center rounded-full bg-ai px-1.5 font-mono text-[11px] font-semibold text-white">
                {activeCitation.index}
              </span>
              <span className="pill bg-ai-bg text-ai">
                {sourceTypeLabel(activeCitation.sourceType, activeCitation.chunkUid)}
              </span>
              <span className="font-semibold text-fg">
                {formatReportCitationTitle(activeCitation)}
              </span>
              {activeCitation.asOf && (
                <span className="num text-fg-muted">{activeCitation.asOf}</span>
              )}
            </div>
            <button
              type="button"
              onClick={() => setOpenCitation(null)}
              className="shrink-0 rounded-md border border-line px-2 py-0.5 text-[11px] text-fg-muted hover:text-fg"
            >
              关闭
            </button>
          </div>
          {activeCitation.snippet && (
            <div className="mt-2 rounded-lg bg-surface px-3 py-2 text-xs leading-relaxed text-fg">
              {formatEvidenceSnippet(activeCitation.snippet)}
            </div>
          )}
          <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-fg-muted">
            <details className="text-[10px] text-fg-muted">
              <summary className="cursor-pointer select-none hover:text-fg">技术编号</summary>
              <span className="mt-0.5 block break-all font-mono text-fg">{activeCitation.chunkUid}</span>
            </details>
            {activeCitation.url && /^https?:\/\//i.test(activeCitation.url) && (
              <a
                href={activeCitation.url}
                target="_blank"
                rel="noreferrer"
                className="font-medium text-ai underline"
              >
                打开原始来源链接 →
              </a>
            )}
          </div>
        </div>
      )}

      {sections.map((section) => (
        <section key={section.key} className="space-y-2 rounded-xl border border-line bg-surface p-4">
          <div className="text-xs font-bold uppercase tracking-wider text-ai">{section.title}</div>
          <MarkdownView
            content={section.body}
            citationIndexMap={indexMap}
            citationMetaMap={metaMap}
            hideCitations={hideCitations}
            onCitationClick={(uid) =>
              setOpenCitation((current) => (current === uid ? null : uid))
            }
          />
        </section>
      ))}

      <section className="rounded-xl border border-line bg-surface p-4">
        <div className="text-xs font-bold text-fg">
          {citationsLabel}（{orderedCitations.length} 条，编号与正文角标一一对应）
        </div>
        {orderedCitations.length === 0 ? (
          <div className="mt-2 text-xs text-fg-muted">
            该版本没有引用记录：可能由手工导入，或生成时未检索到可引用证据。
          </div>
        ) : (
          <div className="mt-2.5 space-y-1.5">
            {orderedCitations.map((citation) => {
              const isOpen = openCitation === citation.chunkUid
              const typeLabel = sourceTypeLabel(citation.sourceType, citation.chunkUid)
              const displayTitle = formatReportCitationTitle(citation)
              return (
                <div
                  key={citation.chunkUid}
                  className={`rounded-lg border transition ${
                    isOpen ? 'border-ai-border bg-ai-bg' : 'border-line bg-panel'
                  }`}
                >
                  <button
                    type="button"
                    className="flex w-full items-center justify-between gap-2 px-3 py-2 text-left text-xs text-fg hover:opacity-85"
                    onClick={() => setOpenCitation(isOpen ? null : citation.chunkUid)}
                    aria-expanded={isOpen}
                  >
                    <span className="flex min-w-0 items-center gap-2">
                      <span className="inline-flex h-5 min-w-[20px] shrink-0 items-center justify-center rounded-full bg-ai/10 px-1.5 font-mono text-[10px] font-semibold text-ai">
                        {citation.index}
                      </span>
                      <span className="shrink-0 rounded bg-surface px-1.5 py-0.5 text-[10px] font-medium text-fg-muted">
                        {typeLabel}
                      </span>
                      <span className="truncate font-medium text-fg">{displayTitle}</span>
                    </span>
                    <span className="shrink-0 text-[11px] text-fg-muted">
                      {citation.asOf ?? (citation.pageNo !== null ? `第 ${citation.pageNo} 页` : EMPTY)} ·{' '}
                      {isOpen ? '收起' : '展开'}
                    </span>
                  </button>
                  {isOpen && (
                    <div className="space-y-1.5 border-t border-line/70 px-3 py-2.5 text-xs text-fg-muted">
                      <div>来源：<span className="text-fg">{formatReportCitationSource(citation)}</span></div>
                      {citation.asOf && <div>报告/时点：<span className="num text-fg">{citation.asOf}</span></div>}
                      <div>位置：{formatReportCitationLocation(citation)}</div>
                      {citation.snippet ? (
                        <div className="rounded bg-surface px-2.5 py-2 leading-relaxed text-fg">
                          {formatEvidenceSnippet(citation.snippet)}
                        </div>
                      ) : (
                        <div className="rounded bg-surface px-2.5 py-2 leading-relaxed text-fg-muted">
                          历史版本未保存原文摘要，可在资料库检索该文档原文。
                        </div>
                      )}
                      {citation.url && /^https?:\/\//i.test(citation.url) ? (
                        <a
                          href={citation.url}
                          target="_blank"
                          rel="noreferrer"
                          className="inline-block font-medium text-ai underline"
                        >
                          打开原始来源链接 →
                        </a>
                      ) : (
                        <div>完整原文存放在内部资料库；本页展示关联摘要。</div>
                      )}
                      <details className="text-[10px] text-fg-muted">
                        <summary className="cursor-pointer select-none hover:text-fg">技术编号</summary>
                        <div className="mt-0.5 break-all font-mono text-fg">{citation.chunkUid}</div>
                      </details>
                    </div>
                  )}
                </div>
              )
            })}
          </div>
        )}
      </section>
    </div>
  )
}
