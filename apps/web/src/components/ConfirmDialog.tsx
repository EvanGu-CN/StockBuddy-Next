import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from 'react'
import { focusableWithin } from '../lib/focus'

export interface ConfirmOptions {
  title: string
  description?: ReactNode
  /** 明确的后果清单：危险操作必须写清「影响什么、能否恢复」，不只给一句笼统提示。 */
  consequences?: string[]
  confirmText?: string
  cancelText?: string
  danger?: boolean
}

type ConfirmFn = (options: ConfirmOptions) => Promise<boolean>

const ConfirmContext = createContext<ConfirmFn | null>(null)

interface PendingConfirm {
  options: ConfirmOptions
  resolve: (value: boolean) => void
}

export function ConfirmProvider({ children }: { children: ReactNode }) {
  const [pending, setPending] = useState<ConfirmOptions | null>(null)
  const pendingRef = useRef<PendingConfirm | null>(null)
  const dialogRef = useRef<HTMLDivElement | null>(null)
  const confirmRef = useRef<HTMLButtonElement | null>(null)
  const previousFocus = useRef<Element | null>(null)

  const confirm = useCallback<ConfirmFn>((options) => {
    previousFocus.current = document.activeElement
    return new Promise<boolean>((resolve) => {
      pendingRef.current = { options, resolve }
      setPending(options)
    })
  }, [])

  const settle = useCallback((value: boolean) => {
    const current = pendingRef.current
    pendingRef.current = null
    setPending(null)
    current?.resolve(value)
    if (previousFocus.current instanceof HTMLElement && document.contains(previousFocus.current)) {
      previousFocus.current.focus()
    }
    previousFocus.current = null
  }, [])

  useEffect(() => {
    if (pending === null) {
      return
    }
    const timer = window.setTimeout(() => confirmRef.current?.focus(), 0)
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault()
        settle(false)
        return
      }
      if (event.key !== 'Tab') {
        return
      }
      const root = dialogRef.current
      const list = focusableWithin(root)
      if (root === null || list.length === 0) {
        return
      }
      const first = list[0]
      const last = list[list.length - 1]
      const active = document.activeElement
      if (active === null || !root.contains(active)) {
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
    }
  }, [pending, settle])

  return (
    <ConfirmContext.Provider value={confirm}>
      {children}
      {pending !== null && (
        <div
          className="fixed inset-0 z-[70] flex items-center justify-center bg-black/60 p-4 backdrop-blur-sm"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) {
              settle(false)
            }
          }}
        >
          <div
            ref={dialogRef}
            role="alertdialog"
            aria-modal="true"
            aria-labelledby="sb-confirm-title"
            className="w-full max-w-md animate-dialog-in rounded-card border border-line bg-panel p-5 shadow-pop"
          >
            <h2 id="sb-confirm-title" className="text-base font-bold text-white">
              {pending.title}
            </h2>
            {pending.description !== undefined && (
              <div className="mt-2 text-sm leading-relaxed text-slate-300">{pending.description}</div>
            )}
            {pending.consequences !== undefined && pending.consequences.length > 0 && (
              <div className="mt-3 rounded-xl border border-amber-500/30 bg-amber-500/10 p-3">
                <p className="text-[11px] font-semibold tracking-wider text-amber-200">影响范围</p>
                <ul className="mt-1 space-y-1 text-xs leading-relaxed text-amber-100">
                  {pending.consequences.map((item) => (
                    <li key={item} className="flex gap-2">
                      <span aria-hidden="true">·</span>
                      <span>{item}</span>
                    </li>
                  ))}
                </ul>
              </div>
            )}
            <div className="mt-5 flex justify-end gap-2">
              <button className="btn-ghost" onClick={() => settle(false)}>
                {pending.cancelText ?? '取消'}
              </button>
              <button
                ref={confirmRef}
                className={pending.danger === true ? 'btn-danger' : 'btn-primary'}
                onClick={() => settle(true)}
              >
                {pending.confirmText ?? '确认'}
              </button>
            </div>
          </div>
        </div>
      )}
    </ConfirmContext.Provider>
  )
}

export function useConfirm(): ConfirmFn {
  const context = useContext(ConfirmContext)
  if (context === null) {
    throw new Error('useConfirm must be used inside ConfirmProvider')
  }
  return context
}
