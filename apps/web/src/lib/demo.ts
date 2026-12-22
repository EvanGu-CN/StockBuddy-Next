/**
 * Unified detection & display helpers for seeded demo/example records (P1-02).
 */
const EXAMPLE_PREFIX_RE = /^(?:【示例数据】|【示例】|Example\s*Data\s*:\s*)\s*/i

export interface ExampleTextParts {
  isExample: boolean
  text: string
}

export function stripExamplePrefix(raw: string | null | undefined): ExampleTextParts {
  const value = (raw ?? '').trim()
  if (!value) return { isExample: false, text: '' }
  if (EXAMPLE_PREFIX_RE.test(value)) {
    return { isExample: true, text: value.replace(EXAMPLE_PREFIX_RE, '').trim() }
  }
  return { isExample: false, text: value }
}

export function isExampleRecord(opts: {
  title?: string | null
  content?: string | null
  fileName?: string | null
  qualityFlags?: string | null
}): boolean {
  if (opts.qualityFlags && opts.qualityFlags.toUpperCase().includes('EXAMPLE_SEED')) return true
  if (opts.fileName && opts.fileName.toLowerCase().endsWith('-demo.pdf')) return true
  if (stripExamplePrefix(opts.title).isExample) return true
  if (stripExamplePrefix(opts.content).isExample) return true
  if (opts.title && opts.title.includes('【示例')) return true
  return false
}
