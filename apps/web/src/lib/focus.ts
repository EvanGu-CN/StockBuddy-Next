/** 弹窗类组件的焦点工具：统一可聚焦元素口径，供 Modal 与 ConfirmDialog 复用。 */
export const FOCUSABLE_SELECTOR = [
  'a[href]',
  'button:not([disabled])',
  'textarea:not([disabled])',
  'input:not([disabled])',
  'select:not([disabled])',
  '[tabindex]:not([tabindex="-1"])',
].join(', ')

export function focusableWithin(root: HTMLElement | null): HTMLElement[] {
  if (root === null) {
    return []
  }
  return Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR))
}
