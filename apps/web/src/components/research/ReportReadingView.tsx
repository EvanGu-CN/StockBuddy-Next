import { useState } from 'react'
import type { ReportSection } from '../../api/types'
import { EMPTY } from '../../lib/format'
import { parseCitations, splitReportSections, type ReportCitation } from '../../lib/reportReading'
import MarkdownView from '../MarkdownView'

/**
 * 研究阅读视图：正文按「观察 → 指标 → 趋势 → 来源」重排，使用结构化 Markdown 渲染并支持点击 [chunk_uid] 引用。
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
  const sections: ReportSection[] = splitReportSections(markdown)
  const citations: ReportCitation[] = parseCitations(citationsJson)

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-center gap-2 text-xs text-fg-muted">
        <span className="pill bg-surface text-fg-muted">阅读顺序</span>
        <span>观察 → 指标 → 趋势 → 来源（按结构化段落展示，不改写原文内容）</span>
      </div>

      {sections.map((section) => (
        <section key={section.key} className="rounded-xl border border-line bg-surface p-4 space-y-2">
          <div className="text-xs font-bold uppercase tracking-wider text-ai">{section.title}</div>
          <MarkdownView
            content={section.body}
            onCitationClick={(uid) =>
              setOpenCitation((current) => (current === uid ? null : uid))
            }
          />
        </section>
      ))}

      <section className="rounded-xl border border-line bg-surface p-4">
        <div className="text-xs font-bold text-fg">
          {citationsLabel}（{citations.length} 条，点击展开元数据）
        </div>
        {citations.length === 0 ? (
          <div className="mt-2 text-xs text-fg-muted">
            该版本没有引用记录：可能由手工导入，或生成时未检索到可引用证据。
          </div>
        ) : (
          <div className="mt-2.5 space-y-1.5">
            {citations.map((citation) => {
              const isOpen = openCitation === citation.chunkUid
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
                    <span className="font-mono font-semibold text-ai">[{citation.chunkUid}]</span>
                    <span className="text-fg-muted">
                      第 {citation.pageNo ?? EMPTY} 页
                      {citation.sectionPath !== null ? ` · ${citation.sectionPath}` : ''}{' '}
                      {isOpen ? '收起' : '展开'}
                    </span>
                  </button>
                  {isOpen && (
                    <div className="space-y-1.5 border-t border-line/70 px-3 py-2.5 text-xs text-fg-muted">
                      <div>证据块：<span className="font-mono text-fg">{citation.chunkUid}</span></div>
                      {citation.title && <div>标题：<span className="text-fg">{citation.title}</span></div>}
                      {citation.asOf && <div>报告/时点：<span className="num text-fg">{citation.asOf}</span></div>}
                      <div>页码：{citation.pageNo ?? '原文档未记录页码'}</div>
                      <div>章节：{citation.sectionPath ?? '原文档未记录章节'}</div>
                      {citation.snippet && (
                        <div className="rounded bg-surface px-2.5 py-2 text-fg leading-relaxed">
                          {citation.snippet}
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
                        <div>完整原文切片存放在 RAG 资料库；本页展示绑定引用元数据。</div>
                      )}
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
