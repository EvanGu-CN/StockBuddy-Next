import { Fragment, useMemo, type ReactNode } from 'react'
import {
  CITATION_BRACKET_SCAN_RE,
  CITATION_UID_LIKE_RE,
  sourceTypeLabel,
  translateSourceEnums,
  unwrapCitationToken,
} from '../lib/reportReading'

export interface CitationMetaHint {
  chunkUid?: string
  title?: string | null
  sourceType?: string | null
  asOf?: string | null
}

export interface MarkdownViewProps {
  content: string
  onCitationClick?: (chunkUid: string) => void
  citationIndexMap?: ReadonlyMap<string, number>
  citationMetaMap?: ReadonlyMap<string, CitationMetaHint>
  hideCitations?: boolean
  streaming?: boolean
  className?: string
}

const CITATION_OR_INLINE_RE =
  /(\*\*[^*\n]+?\*\*|`[^`\n]+?`|\[[^\]]+?\]\(https?:\/\/[^\s)]+?\)|\[\/?UNTRUSTED_WEB_DATA\]|\[(?:行情快照|财报快照|汇率快照)\]|\[(?:chunk_uid|chunkUid|uid)\s*[:=]\s*[A-Za-z0-9_.:-]+\]|\[[A-Za-z0-9][A-Za-z0-9_.:-]{1,96}\])/gi

const TRAILING_PARTIAL_CITATION_RE =
  /\[(?:[0-9a-fA-F]{6,}|(?:chunk_uid|chunkUid|uid)\s*[:=]|(?:fund|quote|rag|web|fx|valhist|ann|div|fetched|doc|task):)[^\]]*$/i

function isEvidenceCitation(
  uid: string,
  citationIndexMap?: ReadonlyMap<string, number>,
): boolean {
  return (
    (citationIndexMap?.has(uid) ?? false) ||
    (citationIndexMap?.has(unwrapCitationToken(uid)) ?? false) ||
    CITATION_UID_LIKE_RE.test(uid)
  )
}

function buildLocalIndexMap(content: string): Map<string, number> {
  const map = new Map<string, number>()
  const canonicalIndex = new Map<string, number>()
  for (const match of content.matchAll(CITATION_BRACKET_SCAN_RE)) {
    const uid = match[1]
    if (uid === 'UNTRUSTED_WEB_DATA') {
      continue
    }
    if (CITATION_UID_LIKE_RE.test(uid)) {
      const canonical = unwrapCitationToken(uid)
      let idx = canonicalIndex.get(canonical)
      if (idx === undefined) {
        idx = canonicalIndex.size + 1
        canonicalIndex.set(canonical, idx)
        map.set(canonical, idx)
      }
      if (!map.has(uid)) {
        map.set(uid, idx)
      }
    }
  }
  return map
}

function buildTooltip(
  uid: string,
  index: number | undefined,
  meta?: CitationMetaHint,
): string {
  const prefix = index !== undefined ? `[${index}]：` : ''
  const label = sourceTypeLabel(meta?.sourceType, uid)
  const title = (meta?.title ?? '').trim()
  const headline = title !== '' && title !== 'RAG 片段' ? title : label
  if (meta?.asOf && title !== '') {
    return `${prefix}${headline} · ${meta.asOf}`
  }
  return `${prefix}${headline}`
}

function renderInline(
  text: string,
  onCitationClick?: (chunkUid: string) => void,
  citationIndexMap?: ReadonlyMap<string, number>,
  citationMetaMap?: ReadonlyMap<string, CitationMetaHint>,
  hideCitations?: boolean,
  streaming?: boolean,
  allowBold = true,
): ReactNode[] {
  const baseText = streaming ? text.replace(TRAILING_PARTIAL_CITATION_RE, '') : text
  const cleaned = hideCitations
    ? baseText
        .replace(/\[\/UNTRUSTED_WEB_DATA\]/gi, '')
        .replace(/\s+\[(?=(?:(?:chunk_uid|chunkUid|uid)\s*[:=]\s*)?[A-Za-z0-9][A-Za-z0-9_.:-]{1,96}\])/gi, (m, offset: number) => {
          const rest = baseText.slice(offset + m.length - 1)
          const match = /^\[((?:chunk_uid|chunkUid|uid)\s*[:=]\s*[A-Za-z0-9_.:-]+|[A-Za-z0-9][A-Za-z0-9_.:-]{1,96})\]/i.exec(rest)
          if (match && isEvidenceCitation(match[1], citationIndexMap)) {
            return ' ['
          }
          return m
        })
    : baseText

  const parts: ReactNode[] = []
  let lastIndex = 0
  let key = 0

  for (const match of cleaned.matchAll(CITATION_OR_INLINE_RE)) {
    const idx = match.index ?? 0
    if (idx > lastIndex) {
      let chunk = cleaned.slice(lastIndex, idx)
      if (hideCitations && match[0].startsWith('[') && !match[0].includes('](')) {
        const maybeUid = match[0].slice(1, -1)
        if (maybeUid !== 'UNTRUSTED_WEB_DATA' && isEvidenceCitation(maybeUid, citationIndexMap)) {
          chunk = chunk.replace(/[ \t]+$/, '')
        }
      }
      if (chunk !== '') {
        parts.push(<Fragment key={`t-${key++}`}>{chunk}</Fragment>)
      }
    }
    const token = match[0]
    if (token.toUpperCase() === '[/UNTRUSTED_WEB_DATA]') {
      // 安全边界结束标记，不干扰阅读
    } else if (token.toUpperCase() === '[UNTRUSTED_WEB_DATA]') {
      parts.push(<Fragment key={`uw-${key++}`}>外部网页</Fragment>)
    } else if (token === '[行情快照]' || token === '[财报快照]' || token === '[汇率快照]') {
      parts.push(
        <span
          key={`snap-${key++}`}
          className="ml-0.5 inline-flex items-center rounded-full border border-ai-border bg-ai-bg px-1.5 py-0.5 align-middle text-[10px] font-medium leading-none text-ai"
        >
          {token.slice(1, -1)}
        </span>,
      )
    } else if (allowBold && token.startsWith('**') && token.endsWith('**')) {
      parts.push(
        <strong key={`b-${key++}`} className="font-semibold text-fg">
          {renderInline(
            token.slice(2, -2),
            onCitationClick,
            citationIndexMap,
            citationMetaMap,
            hideCitations,
            streaming,
            false,
          )}
        </strong>,
      )
    } else if (token.startsWith('`') && token.endsWith('`')) {
      parts.push(
        <code
          key={`c-${key++}`}
          className="rounded border border-line bg-surface px-1.5 py-0.5 font-mono text-xs text-fg"
        >
          {token.slice(1, -1)}
        </code>,
      )
    } else if (token.startsWith('[') && token.includes('](')) {
      const splitAt = token.indexOf('](')
      const label = token.slice(1, splitAt)
      const url = token.slice(splitAt + 2, -1)
      if (/^https?:\/\//i.test(url)) {
        parts.push(
          <a
            key={`a-${key++}`}
            href={url}
            target="_blank"
            rel="noreferrer"
            className="font-medium text-ai underline hover:opacity-80"
          >
            {label}
          </a>,
        )
      } else {
        parts.push(<Fragment key={`u-${key++}`}>{token}</Fragment>)
      }
    } else if (token.startsWith('[') && token.endsWith(']')) {
      const uid = token.slice(1, -1)
      if (!isEvidenceCitation(uid, citationIndexMap)) {
        parts.push(<Fragment key={`br-${key++}`}>{token}</Fragment>)
      } else if (!hideCitations) {
        const index = citationIndexMap?.get(uid) ?? citationIndexMap?.get(unwrapCitationToken(uid))
        const meta = citationMetaMap?.get(uid) ?? citationMetaMap?.get(unwrapCitationToken(uid))
        const targetUid = meta?.chunkUid ?? uid
        const displayText =
          index !== undefined ? String(index) : sourceTypeLabel(meta?.sourceType, targetUid)
        const tooltip = buildTooltip(targetUid, index, meta)
        if (onCitationClick !== undefined) {
          parts.push(
            <sup key={`cite-${key++}`} className="ml-0.5 align-super">
              <button
                type="button"
                onClick={() => onCitationClick(targetUid)}
                className="inline-flex h-4 min-w-[16px] -translate-y-0.5 items-center justify-center rounded-full bg-ai/10 px-1 font-mono text-[10px] font-semibold leading-none text-ai transition hover:bg-ai hover:text-white"
                title={tooltip}
                aria-label={`查看引用 ${tooltip}`}
              >
                {displayText}
              </button>
            </sup>,
          )
        } else {
          parts.push(
            <sup key={`cite-${key++}`} className="ml-0.5 align-super">
              <span
                className="inline-flex h-4 min-w-[16px] -translate-y-0.5 items-center justify-center rounded-full bg-ai/10 px-1 font-mono text-[10px] font-semibold leading-none text-ai"
                title={tooltip}
              >
                {displayText}
              </span>
            </sup>,
          )
        }
      }
    }
    lastIndex = idx + token.length
  }

  if (lastIndex < cleaned.length) {
    parts.push(<Fragment key={`tail-${key++}`}>{cleaned.slice(lastIndex)}</Fragment>)
  }
  return parts
}

function isTableSeparator(line: string): boolean {
  const trimmed = line.trim()
  return /^\|?(\s*:?-+:?\s*\|)+\s*:?-+:?\s*\|?$/.test(trimmed)
}

function splitTableRow(line: string): string[] {
  const trimmed = line.trim().replace(/^\|/, '').replace(/\|$/, '')
  return trimmed.split('|').map((cell) => cell.trim())
}

/**
 * 纯 React 安全 Markdown 渲染器（不使用 dangerouslySetInnerHTML）：
 * 支持标题、段落、无序/有序列表、引用块、分割线、表格、代码块与可点击 [chunk_uid] 引用。
 */
export default function MarkdownView({
  content,
  onCitationClick,
  citationIndexMap,
  citationMetaMap,
  hideCitations = false,
  streaming = false,
  className = '',
}: MarkdownViewProps) {
  const effectiveIndexMap = useMemo(
    () => citationIndexMap ?? buildLocalIndexMap(content),
    [citationIndexMap, content],
  )
  const inline = (text: string) =>
    renderInline(translateSourceEnums(text), onCitationClick, effectiveIndexMap, citationMetaMap, hideCitations, streaming)

  const lines = translateSourceEnums(content).replace(/\r\n/g, '\n').split('\n')
  const blocks: ReactNode[] = []
  let i = 0
  let key = 0

  while (i < lines.length) {
    const line = lines[i]
    const trimmed = line.trim()

    if (trimmed === '') {
      i += 1
      continue
    }

    // Fenced code block
    if (trimmed.startsWith('```')) {
      const codeLines: string[] = []
      i += 1
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i])
        i += 1
      }
      if (i < lines.length) {
        i += 1
      }
      blocks.push(
        <pre
          key={`pre-${key++}`}
          className="overflow-x-auto rounded-lg border border-line bg-surface p-3 font-mono text-xs leading-relaxed text-fg"
        >
          {codeLines.join('\n')}
        </pre>,
      )
      continue
    }

    // Horizontal rule
    if (/^(-{3,}|\*{3,})$/.test(trimmed)) {
      blocks.push(<hr key={`hr-${key++}`} className="border-line" />)
      i += 1
      continue
    }

    // Heading
    const headingMatch = trimmed.match(/^(#{1,4})\s+(.+)$/)
    if (headingMatch !== null) {
      const level = headingMatch[1].length
      const text = headingMatch[2]
      const sizeClass =
        level === 1
          ? 'text-lg font-bold text-fg pt-1'
          : level === 2
            ? 'text-base font-bold text-fg pt-1'
            : 'text-sm font-bold text-fg'
      blocks.push(
        <div key={`h-${key++}`} className={sizeClass}>
          {inline(text)}
        </div>,
      )
      i += 1
      continue
    }

    // Pipe table
    if (trimmed.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = splitTableRow(lines[i])
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].trim().includes('|') && lines[i].trim() !== '') {
        rows.push(splitTableRow(lines[i]))
        i += 1
      }
      blocks.push(
        <div key={`tbl-${key++}`} className="overflow-x-auto rounded-lg border border-line">
          <table className="w-full text-left text-xs">
            <thead className="border-b border-line bg-surface text-fg-muted">
              <tr>
                {headers.map((header, idx) => (
                  <th key={idx} className="px-3 py-2 font-semibold">
                    {inline(header)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody className="divide-y divide-line">
              {rows.map((row, rIdx) => (
                <tr key={rIdx}>
                  {headers.map((_, cIdx) => (
                    <td key={cIdx} className="px-3 py-2 text-fg">
                      {inline(row[cIdx] ?? '')}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>,
      )
      continue
    }

    // Blockquote
    if (trimmed.startsWith('>')) {
      const quoteLines: string[] = []
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        quoteLines.push(lines[i].trim().replace(/^>\s?/, ''))
        i += 1
      }
      blocks.push(
        <blockquote
          key={`bq-${key++}`}
          className="rounded-r-lg border-l-2 border-ai bg-surface px-3.5 py-2 text-xs leading-relaxed text-fg-muted"
        >
          {quoteLines.map((qLine, qIdx) => (
            <p key={qIdx} className={qIdx > 0 ? 'mt-1' : ''}>
              {inline(qLine)}
            </p>
          ))}
        </blockquote>,
      )
      continue
    }

    // Bullet list
    if (/^[-*+]\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^[-*+]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^[-*+]\s+/, ''))
        i += 1
      }
      blocks.push(
        <ul key={`ul-${key++}`} className="list-disc space-y-1.5 pl-5 text-sm leading-relaxed text-fg">
          {items.map((item, idx) => (
            <li key={idx}>{inline(item)}</li>
          ))}
        </ul>,
      )
      continue
    }

    // Ordered list
    if (/^\d+\.\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^\d+\.\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^\d+\.\s+/, ''))
        i += 1
      }
      blocks.push(
        <ol key={`ol-${key++}`} className="list-decimal space-y-1.5 pl-5 text-sm leading-relaxed text-fg">
          {items.map((item, idx) => (
            <li key={idx}>{inline(item)}</li>
          ))}
        </ol>,
      )
      continue
    }

    // Paragraph (collect consecutive non-special lines)
    const paraLines: string[] = []
    while (i < lines.length) {
      const next = lines[i].trim()
      if (
        next === '' ||
        next.startsWith('```') ||
        next.startsWith('>') ||
        /^(#{1,4})\s+/.test(next) ||
        /^(-{3,}|\*{3,})$/.test(next) ||
        /^[-*+]\s+/.test(next) ||
        /^\d+\.\s+/.test(next) ||
        (next.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
      ) {
        break
      }
      paraLines.push(next)
      i += 1
    }
    blocks.push(
      <p key={`p-${key++}`} className="text-sm leading-relaxed text-fg">
        {inline(paraLines.join(' '))}
      </p>,
    )
  }

  return <div className={`space-y-3 ${className}`}>{blocks}</div>
}
