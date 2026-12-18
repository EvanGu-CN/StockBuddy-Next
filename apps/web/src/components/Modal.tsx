import { useEffect, useId, useRef, type ReactNode } from 'react'
import { focusableWithin } from '../lib/focus'

/**
 * 全局弹窗栈：只有最上层弹窗响应 Esc / Tab。
 * 确认框（role=alertdialog）浮在弹窗之上时，本组件让出键盘控制权，避免 Esc 连带关闭两层。
 */
const modalStack: symbol[] = []

function confirmDialogOpen(): boolean {
  return document.querySelector('[role="alertdialog"]') !== null
}

export default function Modal({
  open,
  title,
  children,
  onClose,
  width = 'max-w-2xl',
}: {
  open: boolean
  title: string
  children: ReactNode
  onClose: () => void
  width?: string
}) {
  const titleId = useId()
  const panelRef = useRef<HTMLDivElement | null>(null)
  const restoreFocusRef = useRef<HTMLElement | null>(null)
  /** onClose 多为内联箭头函数：存进 ref，避免每次输入重跑 effect 抢走焦点。 */
  const closeRef = useRef(onClose)
  closeRef.current = onClose

  useEffect(() => {
    if (!open) {
      return
    }
    const token = Symbol('modal')
    modalStack.push(token)
    restoreFocusRef.current = document.activeElement instanceof HTMLElement ? document.activeElement : null
    const timer = window.setTimeout(() => {
      const list = focusableWithin(panelRef.current)
      if (list.length > 0) {
        list[0].focus()
      } else {
        panelRef.current?.focus()
      }
    }, 0)

    const onKeyDown = (event: KeyboardEvent) => {
      if (modalStack[modalStack.length - 1] !== token || confirmDialogOpen()) {
        return
      }
      if (event.key === 'Escape') {
        event.preventDefault()
        closeRef.current()
        return
      }
      if (event.key !== 'Tab') {
        return
      }
      const list = focusableWithin(panelRef.current)
      if (list.length === 0) {
        event.preventDefault()
        panelRef.current?.focus()
        return
      }
      const first = list[0]
      const last = list[list.length - 1]
      const active = document.activeElement
      if (active === null || !panelRef.current?.contains(active)) {
        event.preventDefault()
        ;(event.shiftKey ? last : first).focus()
        return
      }
      if (event.shiftKey && active === first) {
        event.preventDefault()
        last.focus()
      } else if (!event.shiftKey && active === last) {
        event.preventDefault()
        first.focus()
      }
    }

    window.addEventListener('keydown', onKeyDown)
    return () => {
      window.clearTimeout(timer)
      window.removeEventListener('keydown', onKeyDown)
      const index = modalStack.indexOf(token)
      if (index >= 0) {
        modalStack.splice(index, 1)
      }
      const previous = restoreFocusRef.current
      restoreFocusRef.current = null
      if (previous !== null && document.contains(previous)) {
        previous.focus()
      }
    }
  }, [open])

  if (!open) {
    return null
  }

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center overflow-y-auto bg-black/60 p-4 backdrop-blur-sm"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) {
          closeRef.current()
        }
      }}
    >
      <div
        ref={panelRef}
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        className={`card my-8 w-full outline-none ${width}`}
      >
        <div className="mb-4 flex items-center justify-between gap-4">
          <h2 id={titleId} className="text-lg font-bold text-white">
            {title}
          </h2>
          <button
            className="rounded-lg border border-line px-2 py-1 text-xs text-slate-400 hover:text-white"
            onClick={onClose}
          >
            关闭
          </button>
        </div>
        {children}
      </div>
    </div>
  )
}
