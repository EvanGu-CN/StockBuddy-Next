import { Fragment, type ReactNode } from 'react'

export interface MarkdownViewProps {
  content: string
  onCitationClick?: (chunkUid: string) => void
  className?: string
}

const CITATION_OR_INLINE_RE = /(\*\*[^*\n]+?\*\*|`[^`\n]+?`|\[[^\]]+?\]\(https?:\/\/[^\s)]+?\)|\[[A-Za-z0-9][A-Za-z0-9_.:-]{1,96}\])/g

function formatCitationLabel(uid: string): string {
  const longHex = uid.match(/^([0-9a-f]{8})[0-9a-f]{48,}(-.+)$/i)
  return longHex !== null ? `${longHex[1]}…${longHex[2]}` : uid
}

function renderInline(
  text: string,
  onCitationClick?: (chunkUid: string) => void,
): ReactNode[] {
  const parts: ReactNode[] = []
  let lastIndex = 0
  let key = 0

  for (const match of text.matchAll(CITATION_OR_INLINE_RE)) {
    const idx = match.index ?? 0
    if (idx > lastIndex) {
      parts.push(<Fragment key={`t-${key++}`}>{text.slice(lastIndex, idx)}</Fragment>)
    }
    const token = match[0]
    if (token.startsWith('**') && token.endsWith('**')) {
      parts.push(
        <strong key={`b-${key++}`} className="font-semibold text-fg">
          {token.slice(2, -2)}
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
      const label = formatCitationLabel(uid)
      if (onCitationClick !== undefined) {
        parts.push(
          <button
            key={`cite-${key++}`}
            type="button"
            onClick={() => onCitationClick(uid)}
            className="mx-0.5 inline-flex items-center whitespace-nowrap rounded border border-ai-border bg-ai-bg px-1.5 py-0.5 font-mono text-xs text-ai transition hover:brightness-95"
            title={`查看引用 [${uid}]`}
          >
            [{label}]
          </button>,
        )
      } else {
        parts.push(
          <span
            key={`cite-${key++}`}
            className="mx-0.5 inline-flex items-center whitespace-nowrap rounded border border-ai-border bg-ai-bg px-1.5 py-0.5 font-mono text-xs text-ai"
            title={`引用 [${uid}]`}
          >
            [{label}]
          </span>,
        )
      }
    }
    lastIndex = idx + token.length
  }

  if (lastIndex < text.length) {
    parts.push(<Fragment key={`tail-${key++}`}>{text.slice(lastIndex)}</Fragment>)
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
  className = '',
}: MarkdownViewProps) {
  const lines = content.replace(/\r\n/g, '\n').split('\n')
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
          {renderInline(text, onCitationClick)}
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
                    {renderInline(header, onCitationClick)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody className="divide-y divide-line">
              {rows.map((row, rIdx) => (
                <tr key={rIdx}>
                  {headers.map((_, cIdx) => (
                    <td key={cIdx} className="px-3 py-2 text-fg">
                      {renderInline(row[cIdx] ?? '', onCitationClick)}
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
              {renderInline(qLine, onCitationClick)}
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
            <li key={idx}>{renderInline(item, onCitationClick)}</li>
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
            <li key={idx}>{renderInline(item, onCitationClick)}</li>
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
        {renderInline(paraLines.join(' '), onCitationClick)}
      </p>,
    )
  }

  return <div className={`space-y-3 ${className}`}>{blocks}</div>
}
