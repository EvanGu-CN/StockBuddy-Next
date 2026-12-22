import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react'

export type ToastTone = 'success' | 'error' | 'info'

interface ToastItem {
  id: number
  tone: ToastTone
  message: string
}

interface ToastApi {
  push: (message: string, tone?: ToastTone) => void
  success: (message: string) => void
  error: (message: string) => void
  info: (message: string) => void
}

const ToastContext = createContext<ToastApi | null>(null)

const toneClass: Record<ToastTone, string> = {
  success: 'border-success/40 bg-panel text-fg',
  error: 'border-danger/40 bg-panel text-fg',
  info: 'border-info/40 bg-panel text-fg',
}

const toneBadgeClass: Record<ToastTone, string> = {
  success: 'bg-success/15 text-success',
  error: 'bg-danger/15 text-danger',
  info: 'bg-info/15 text-info',
}

const toneLabel: Record<ToastTone, string> = {
  success: '成功',
  error: '失败',
  info: '提示',
}

export function ToastProvider({ children }: { children: ReactNode }) {
  const [items, setItems] = useState<ToastItem[]>([])
  const seq = useRef(0)
  const timers = useRef(new Map<number, number>())

  const dismiss = useCallback((id: number) => {
    const timer = timers.current.get(id)
    if (timer !== undefined) {
      window.clearTimeout(timer)
      timers.current.delete(id)
    }
    setItems((current) => current.filter((item) => item.id !== id))
  }, [])

  const push = useCallback(
    (message: string, tone: ToastTone = 'info') => {
      const id = seq.current + 1
      seq.current = id
      setItems((current) => [...current.slice(-4), { id, tone, message }])
      const timer = window.setTimeout(() => dismiss(id), tone === 'error' ? 6000 : 4000)
      timers.current.set(id, timer)
    },
    [dismiss],
  )

  useEffect(() => {
    const activeTimers = timers.current
    return () => {
      for (const timer of activeTimers.values()) {
        window.clearTimeout(timer)
      }
      activeTimers.clear()
    }
  }, [])

  const api = useMemo<ToastApi>(
    () => ({
      push,
      success: (message) => push(message, 'success'),
      error: (message) => push(message, 'error'),
      info: (message) => push(message, 'info'),
    }),
    [push],
  )

  return (
    <ToastContext.Provider value={api}>
      {children}
      <div
        className="pointer-events-none fixed left-1/2 top-4 z-[70] flex w-[min(92vw,420px)] -translate-x-1/2 flex-col gap-2"
        role="status"
        aria-live="polite"
      >
        {items.map((item) => (
          <div
            key={item.id}
            className={`pointer-events-auto animate-toast-in rounded-control border px-4 py-3 shadow-pop backdrop-blur ${toneClass[item.tone]}`}
          >
            <div className="flex items-start gap-2">
              <span className={`mt-0.5 shrink-0 rounded px-1.5 py-0.5 text-xs font-bold tracking-wider ${toneBadgeClass[item.tone]}`}>
                {toneLabel[item.tone]}
              </span>
              <p className="min-w-0 flex-1 text-sm leading-relaxed">{item.message}</p>
              <button
                className="shrink-0 text-xs opacity-60 hover:opacity-100"
                onClick={() => dismiss(item.id)}
                aria-label="关闭提示"
              >
                ×
              </button>
            </div>
          </div>
        ))}
      </div>
    </ToastContext.Provider>
  )
}

export function useToast(): ToastApi {
  const context = useContext(ToastContext)
  if (context === null) {
    throw new Error('useToast must be used inside ToastProvider')
  }
  return context
}
