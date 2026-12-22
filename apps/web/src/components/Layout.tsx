import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Suspense, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { Link, NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { useActiveAiProfile, useDefaultAiSource } from '../api/hooks'
import { useAuth } from '../auth/AuthContext'
import { formatDateTime, formatNumber } from '../lib/format'
import { ACTIVE_TASK_STATUSES, taskStatusLabel, taskTypeLabel } from '../lib/tasks'
import { useTheme } from '../lib/theme'
import { useDocumentVisible } from '../lib/visibility'
import AccountMenu from './AccountMenu'
import CommandPalette from './CommandPalette'
import { CompanyDrawerProvider } from './CompanyDrawer'
import ErrorBoundary from './ErrorBoundary'
import PageSkeleton from './PageSkeleton'
import { ExampleBadge } from './StatusPill'
import { stripExamplePrefix } from '../lib/demo'

interface NavItem {
  to: string
  label: string
  icon: ReactNode
}

interface NavGroup {
  title: string
  items: NavItem[]
}

const SIDEBAR_COLLAPSED_KEY = 'sb.sidebar.collapsed.v1'

function readSidebarCollapsed(): boolean {
  try {
    return window.localStorage.getItem(SIDEBAR_COLLAPSED_KEY) === '1'
  } catch {
    return false
  }
}

const NAV_GROUPS: NavGroup[] = [
  {
    title: '投资执行',
    items: [
      {
        to: '/',
        label: '工作台',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <rect x="3" y="3" width="7" height="7" rx="1" />
            <rect x="14" y="3" width="7" height="7" rx="1" />
            <rect x="3" y="14" width="7" height="7" rx="1" />
            <rect x="14" y="14" width="7" height="7" rx="1" />
          </svg>
        ),
      },
      {
        to: '/watchlist',
        label: '自选与计划',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M12 2l3.09 6.26L22 9.27l-5 4.87 1.18 6.88L12 17.77l-6.18 3.25L7 14.14 2 9.27l6.91-1.01L12 2z" />
          </svg>
        ),
      },
      {
        to: '/portfolio',
        label: '我的持仓',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M21 12V7H5a2 2 0 0 1 0-4h14v4" />
            <path d="M3 5v14a2 2 0 0 0 2 2h16v-5" />
            <path d="M18 12a2 2 0 0 0 0 4h4v-4Z" />
          </svg>
        ),
      },
      {
        to: '/market',
        label: '市场观察',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M3 3v18h18" />
            <path d="m19 9-5 5-4-4-3 3" />
          </svg>
        ),
      },
    ],
  },
  {
    title: 'AI 投研',
    items: [
      {
        to: '/valuation',
        label: 'AI 估值',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M12 2v20M17 5H9.5a3.5 3.5 0 0 0 0 7h5a3.5 3.5 0 0 1 0 7H6" />
          </svg>
        ),
      },
      {
        to: '/research',
        label: '深度研报',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z" />
            <path d="M14 2v6h6" />
            <path d="M16 13H8M16 17H8" />
          </svg>
        ),
      },
      {
        to: '/research/ask',
        label: '问段永平',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z" />
          </svg>
        ),
      },
      {
        to: '/research/library',
        label: '成果库',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H20v20H6.5a2.5 2.5 0 0 1 0-5H20" />
          </svg>
        ),
      },
    ],
  },
  {
    title: '治理与设置',
    items: [
      {
        to: '/security',
        label: '系统治理与评测',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
          </svg>
        ),
      },
      {
        to: '/settings',
        label: '账号与设置',
        icon: (
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
            <circle cx="12" cy="12" r="3" />
            <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 0 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 0 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 0 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 0 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
          </svg>
        ),
      },
    ],
  },
]

const MOBILE_PRIMARY: { to: string; label: string; icon: ReactNode }[] = [
  {
    to: '/',
    label: '工作台',
    icon: (
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <rect x="3" y="3" width="7" height="7" rx="1" />
        <rect x="14" y="3" width="7" height="7" rx="1" />
        <rect x="3" y="14" width="7" height="7" rx="1" />
        <rect x="14" y="14" width="7" height="7" rx="1" />
      </svg>
    ),
  },
  {
    to: '/watchlist',
    label: '自选',
    icon: (
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 2l3.09 6.26L22 9.27l-5 4.87 1.18 6.88L12 17.77l-6.18 3.25L7 14.14 2 9.27l6.91-1.01L12 2z" />
      </svg>
    ),
  },
  {
    to: '/valuation',
    label: '估值',
    icon: (
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M12 2v20M17 5H9.5a3.5 3.5 0 0 0 0 7h5a3.5 3.5 0 0 1 0 7H6" />
      </svg>
    ),
  },
  {
    to: '/portfolio',
    label: '持仓',
    icon: (
      <svg aria-hidden="true" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
        <path d="M21 12V7H5a2 2 0 0 1 0-4h14v4" />
        <path d="M3 5v14a2 2 0 0 0 2 2h16v-5" />
        <path d="M18 12a2 2 0 0 0 0 4h4v-4Z" />
      </svg>
    ),
  },
]

/** 「更多」抽屉补齐其余一级栏目，保证 430px 下全站所有路由可达。 */
const MOBILE_MORE = [
  { to: '/research', label: '深度研报', hint: '多角色研报 / 机会 / 资料库' },
  { to: '/research/ask', label: '问段永平', hint: '绑定公司实时对话' },
  { to: '/research/library', label: '成果库', hint: '研报与估值阅读' },
  { to: '/market', label: '市场观察', hint: '指数 / 广度 / 行业' },
  { to: '/tasks', label: '任务中心', hint: '进度 / 取消与退款' },
  { to: '/security', label: '系统治理与评测', hint: '安全防护 / 30 股质量评测' },
  { to: '/help', label: '帮助中心', hint: '实时参数 / 检索' },
  { to: '/settings', label: '账号与设置', hint: '积分 / 计费方式 / 提醒 / 启动页' },
]

const categoryLabel: Record<string, string> = {
  PRICE: '档位',
  NEAR_PRICE: '接近',
  FINANCE: '财报',
  EVENT: '事件',
  CALENDAR: '日历',
  INDEX: '指数',
}

/** 每页固定的「?」入口：带上当前路径，帮助中心会定位到本页条目。 */
function HelpButton() {
  const location = useLocation()
  return (
    <Link
      to={`/help?page=${encodeURIComponent(location.pathname)}`}
      className="hidden h-8 w-8 items-center justify-center rounded-lg border border-line bg-panel text-xs font-semibold text-fg-muted transition hover:bg-surface hover:text-fg sm:flex"
      title="本页帮助"
      aria-label="本页帮助"
    >
      ?
    </Link>
  )
}

function ThemeToggleButton() {
  const { theme, toggleTheme } = useTheme()
  const isDark = theme === 'dark'
  return (
    <button
      type="button"
      onClick={toggleTheme}
      className="inline-flex h-8 items-center gap-1.5 rounded-lg border border-line bg-panel px-2 text-xs font-medium text-fg-muted transition hover:bg-surface hover:text-fg sm:px-2.5"
      title={isDark ? '切换至浅色工作台' : '切换至深色模式'}
      aria-label={isDark ? '切换至浅色工作台' : '切换至深色模式'}
    >
      {isDark ? (
        <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
          <circle cx="12" cy="12" r="4" />
          <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41" />
        </svg>
      ) : (
        <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
          <path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z" />
        </svg>
      )}
      <span className="hidden sm:inline">{isDark ? '浅色' : '深色'}</span>
    </button>
  )
}

function TaskPillPopover() {
  const [open, setOpen] = useState(false)
  const panelRef = useRef<HTMLDivElement | null>(null)
  const location = useLocation()

  const tasksQuery = useQuery({
    queryKey: ['tasks'],
    queryFn: () => api.tasks.list(20),
    refetchInterval: 15_000,
    retry: false,
  })

  const tasks = tasksQuery.data ?? []
  const activeTasks = useMemo(
    () => tasks.filter((task) => ACTIVE_TASK_STATUSES.has(task.status)),
    [tasks],
  )
  const previewTasks = activeTasks.length > 0 ? activeTasks.slice(0, 4) : tasks.slice(0, 3)

  useEffect(() => {
    setOpen(false)
  }, [location.pathname])

  useEffect(() => {
    if (!open) {
      return
    }
    const onClick = (event: MouseEvent) => {
      if (panelRef.current !== null && !panelRef.current.contains(event.target as Node)) {
        setOpen(false)
      }
    }
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onClick)
    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('mousedown', onClick)
      document.removeEventListener('keydown', onKeyDown)
    }
  }, [open])

  return (
    <div className="relative" ref={panelRef}>
      <button
        type="button"
        onClick={() => setOpen((value) => !value)}
        className="inline-flex h-8 items-center gap-1.5 rounded-lg border border-line bg-panel px-2 text-xs font-medium text-fg transition hover:bg-surface sm:px-2.5"
        aria-expanded={open}
        aria-label="后台任务进度"
      >
        <span
          aria-hidden="true"
          className={`h-2 w-2 rounded-full ${
            activeTasks.length > 0 ? 'animate-pulse bg-info' : 'bg-fg-muted/50'
          }`}
        />
        <span className="hidden sm:inline">任务</span>
        <span
          className={`num rounded px-1.5 py-0.5 text-xs font-semibold ${
            activeTasks.length > 0 ? 'bg-info/15 text-info' : 'bg-surface text-fg-muted'
          }`}
        >
          {activeTasks.length}
        </span>
      </button>

      {open && (
        <div className="absolute right-0 z-40 mt-2 w-80 max-w-[calc(100vw-2rem)] rounded-xl border border-line bg-panel p-3 shadow-pop sm:w-96">
          <div className="mb-2 flex items-center justify-between border-b border-line pb-2">
            <span className="text-sm font-bold text-fg">
              {activeTasks.length > 0 ? `进行中任务 (${activeTasks.length})` : '最近任务'}
            </span>
            <Link
              to="/tasks"
              onClick={() => setOpen(false)}
              className="text-xs font-medium text-ai hover:underline"
            >
              任务中心 →
            </Link>
          </div>
          <div className="max-h-72 space-y-2 overflow-y-auto">
            {previewTasks.map((task) => {
              const pct =
                task.progressTotal <= 0
                  ? task.status === 'DONE'
                    ? 100
                    : 0
                  : Math.min(100, Math.round((task.progressCurrent / task.progressTotal) * 100))
              return (
                <Link
                  key={task.id}
                  to={`/tasks?taskId=${encodeURIComponent(task.id)}`}
                  onClick={() => setOpen(false)}
                  className="block rounded-lg border border-line bg-surface p-2.5 text-xs transition hover:border-ai/40"
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="truncate font-semibold text-fg">
                      {task.title || taskTypeLabel(task.type)}
                    </span>
                    <span className="shrink-0 rounded bg-panel px-1.5 py-0.5 text-xs text-fg-muted">
                      {taskStatusLabel(task.status)}
                    </span>
                  </div>
                  <div className="mt-1.5 h-1.5 overflow-hidden rounded-full bg-line">
                    <div
                      className={`h-full rounded-full ${
                        task.status === 'ERROR' || task.status === 'FAILED'
                          ? 'bg-bad'
                          : task.status === 'CANCELLED'
                            ? 'bg-fg-subtle'
                            : task.status === 'PARTIAL'
                              ? 'bg-warn'
                              : task.status === 'DONE'
                                ? 'bg-ok'
                                : 'bg-info'
                      }`}
                      style={{ width: `${pct}%` }}
                    />
                  </div>
                  <div className="mt-1 flex items-center justify-between gap-2 text-[11px] text-fg-muted">
                    <span className="truncate">{task.progressText ?? '已记录'}</span>
                    <span className="num shrink-0">{formatDateTime(task.createdAt)}</span>
                  </div>
                </Link>
              )
            })}
            {previewTasks.length === 0 && (
              <div className="py-6 text-center text-xs text-fg-muted">暂无近期后台任务</div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}

function AlertBell() {
  const queryClient = useQueryClient()
  const navigate = useNavigate()
  const [open, setOpen] = useState(false)
  const panelRef = useRef<HTMLDivElement | null>(null)

  const unreadQuery = useQuery({
    queryKey: ['alerts-unread'],
    queryFn: api.alerts.unreadCount,
    refetchInterval: 60000,
  })
  const inboxQuery = useQuery({
    queryKey: ['alerts-inbox'],
    queryFn: () => api.alerts.list(false, 20),
    enabled: open,
  })

  // 标签页隐藏时断开 SSE，恢复可见时重连并补拉一次未读；异常断流采用指数退避，避免快速重连风暴。
  const visible = useDocumentVisible()
  useEffect(() => {
    if (!visible) {
      return
    }
    let source: EventSource | null = null
    let timer: number | null = null
    let disposed = false
    let retries = 0

    const connect = () => {
      if (disposed) {
        return
      }
      source = new EventSource(api.alerts.streamUrl(), { withCredentials: true })
      source.onopen = () => {
        retries = 0
        void queryClient.invalidateQueries({ queryKey: ['alerts'] })
      }
      source.addEventListener('alert', () => {
        void queryClient.invalidateQueries({ queryKey: ['alerts'] })
      })
      source.onerror = () => {
        source?.close()
        source = null
        if (disposed) {
          return
        }
        retries += 1
        const delay = Math.min(30_000, 1_500 * 2 ** Math.min(retries - 1, 4))
        timer = window.setTimeout(connect, delay)
      }
    }

    connect()
    return () => {
      disposed = true
      if (timer !== null) {
        window.clearTimeout(timer)
      }
      source?.close()
    }
  }, [queryClient, visible])

  useEffect(() => {
    if (!open) {
      return
    }
    const onClick = (event: MouseEvent) => {
      if (panelRef.current !== null && !panelRef.current.contains(event.target as Node)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onClick)
    return () => document.removeEventListener('mousedown', onClick)
  }, [open])

  const unread = unreadQuery.data?.unreadCount ?? 0

  const openAlert = async (alertId: number, stockId: number | null) => {
    await api.alerts.read(alertId)
    void queryClient.invalidateQueries({ queryKey: ['alerts'] })
    setOpen(false)
    if (stockId !== null) {
      navigate(`/watchlist?stockId=${stockId}`)
    }
  }

  return (
    <div className="relative" ref={panelRef}>
      <button
        type="button"
        className="relative inline-flex h-8 items-center gap-1.5 rounded-lg border border-line bg-panel px-2 text-xs font-medium text-fg transition hover:bg-surface sm:px-2.5"
        onClick={() => setOpen((value) => !value)}
        aria-label="提醒"
      >
        <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
          <path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9" />
          <path d="M13.73 21a2 2 0 0 1-3.46 0" />
        </svg>
        {unread > 0 && (
          <span className="on-dark num rounded-full bg-up px-1.5 text-xs font-bold leading-4 text-white">
            {unread > 99 ? '99+' : unread}
          </span>
        )}
      </button>
      {open && (
        <div className="absolute right-0 z-40 mt-2 w-96 max-w-[calc(100vw-2rem)] rounded-xl border border-line bg-panel p-3 shadow-pop">
          <div className="mb-2 flex items-center justify-between border-b border-line pb-2">
            <div className="text-sm font-bold text-fg">提醒</div>
            <button
              type="button"
              className="text-xs font-medium text-ai hover:underline"
              onClick={async () => {
                await api.alerts.readAll()
                void queryClient.invalidateQueries({ queryKey: ['alerts'] })
              }}
            >
              全部已读
            </button>
          </div>
          <div className="max-h-80 space-y-1.5 overflow-y-auto">
            {(inboxQuery.data ?? []).map((alert) => {
              const titleParts = stripExamplePrefix(alert.title)
              return (
                <button
                  key={alert.id}
                  type="button"
                  className={`w-full rounded-lg border px-3 py-2 text-left transition ${
                    alert.readAt === null
                      ? 'border-ai-border bg-ai-bg hover:brightness-95'
                      : 'border-line bg-surface hover:bg-selected'
                  }`}
                  onClick={() => void openAlert(alert.id, alert.stockId)}
                >
                  <div className="flex items-start justify-between gap-2">
                    <div className="flex min-w-0 items-center gap-1.5">
                      {titleParts.isExample && <ExampleBadge />}
                      <span className="line-clamp-2 break-words text-xs font-semibold text-fg">{titleParts.text}</span>
                    </div>
                    <span className="shrink-0 rounded border border-line bg-panel px-1.5 py-0.5 text-xs text-fg-muted">
                      {categoryLabel[alert.category] ?? alert.category}
                    </span>
                  </div>
                  {alert.summary !== null && (
                    <div className="mt-0.5 line-clamp-2 break-words text-xs text-fg-muted">{alert.summary}</div>
                  )}
                  <div className="mt-0.5 text-xs text-fg-muted">{formatDateTime(alert.createdAt)}</div>
                </button>
              )
            })}
            {(inboxQuery.data ?? []).length === 0 && (
              <div className="py-8 text-center text-xs text-fg-muted">暂无提醒</div>
            )}
          </div>
        </div>
      )}
    </div>
  )
}

function BillingStatusPill() {
  const { profile } = useActiveAiProfile()
  const aiSource = useDefaultAiSource()
  const pointsQuery = useQuery({
    queryKey: ['points'],
    queryFn: api.points.summary,
    retry: false,
    refetchInterval: 60_000,
  })
  const usingOwnKey = aiSource === 'BYOK' && profile !== null
  const balance = pointsQuery.data?.balance

  return (
    <Link
      to="/settings"
      className="hidden h-8 items-center gap-1.5 rounded-lg border border-line bg-panel px-2.5 text-xs font-medium text-fg transition hover:bg-surface md:inline-flex"
      title={
        usingOwnKey
          ? `当前使用自有模型密钥 (${profile.providerName})，点击前往账号设置切换`
          : '当前使用站内积分，点击前往账号设置管理额度或切换自有模型'
      }
    >
      <span
        aria-hidden="true"
        className={`h-2 w-2 rounded-full ${usingOwnKey ? 'bg-down' : 'bg-ai'}`}
      />
      <span className="num">
        {usingOwnKey
          ? '自有模型 · 免积分'
          : `积分 ${balance === undefined ? '—' : formatNumber(balance, 0)}`}
      </span>
    </Link>
  )
}

export default function Layout() {
  const { user, logout } = useAuth()
  const navigate = useNavigate()
  const location = useLocation()
  const { theme, toggleTheme } = useTheme()
  const [moreOpen, setMoreOpen] = useState(false)
  const [cmdkOpen, setCmdkOpen] = useState(false)
  const [collapsed, setCollapsed] = useState<boolean>(() => readSidebarCollapsed())

  const pointsQuery = useQuery({
    queryKey: ['points'],
    queryFn: api.points.summary,
    retry: false,
    refetchInterval: 60_000,
  })

  const toggleSidebar = () => {
    setCollapsed((current) => {
      const next = !current
      try {
        window.localStorage.setItem(SIDEBAR_COLLAPSED_KEY, next ? '1' : '0')
      } catch {
        // ignore storage failure
      }
      return next
    })
  }

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
        event.preventDefault()
        setCmdkOpen((current) => !current)
      }
    }
    window.addEventListener('keydown', onKeyDown)
    return () => window.removeEventListener('keydown', onKeyDown)
  }, [])

  return (
    <CompanyDrawerProvider>
      <div className="flex min-h-screen w-full overflow-x-clip bg-ink text-fg">
        {/* 桌面端分组可折叠侧栏 */}
        <aside
          className={`sticky top-0 hidden h-screen shrink-0 flex-col justify-between overflow-y-auto border-r border-line bg-side px-3 py-4 transition-[width] duration-150 lg:flex ${
            collapsed ? 'w-[68px]' : 'w-[220px]'
          }`}
        >
          <div>
            <div className={`mb-5 flex items-center gap-2 ${collapsed ? 'flex-col' : 'justify-between px-1'}`}>
              <Link to="/" className="flex min-w-0 items-center gap-2.5">
                <span className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary text-xs font-bold text-primary-fg">
                  SB
                </span>
                {!collapsed && (
                  <div className="min-w-0">
                    <div className="truncate text-sm font-bold text-fg">StockBuddy</div>
                    <div className="truncate text-xs text-fg-muted">AI 投研工作台</div>
                  </div>
                )}
              </Link>
              <button
                type="button"
                onClick={toggleSidebar}
                className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-fg-muted transition hover:bg-selected hover:text-fg"
                title={collapsed ? '展开侧栏' : '收起侧栏'}
                aria-label={collapsed ? '展开侧栏' : '收起侧栏'}
              >
                <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8">
                  <rect x="3" y="3" width="18" height="18" rx="2" />
                  <path d="M9 3v18" />
                </svg>
              </button>
            </div>

            <nav className="space-y-4" aria-label="主导航">
              {NAV_GROUPS.map((group) => {
                const visibleItems = group.items.filter((item) => item.to !== '/security' || user?.role === 'ADMIN')
                if (visibleItems.length === 0) return null
                return (
                <div key={group.title}>
                  {!collapsed && (
                    <div className="mb-1.5 px-2.5 text-xs font-medium text-fg-muted">{group.title}</div>
                  )}
                  <div className="space-y-0.5">
                    {visibleItems.map((item) => (
                      <NavLink
                        key={item.to}
                        to={item.to}
                        end={item.to === '/' || item.to === '/research'}
                        title={collapsed ? item.label : undefined}
                        className={({ isActive }) =>
                          `relative flex min-h-[38px] items-center gap-2.5 rounded-lg px-2.5 py-1.5 text-[13px] font-medium transition ${
                            collapsed ? 'justify-center px-0' : ''
                          } ${
                            isActive
                              ? 'bg-selected font-semibold text-fg'
                              : 'text-fg hover:bg-selected/70'
                          }`
                        }
                      >
                        {({ isActive }) => (
                          <>
                            <span
                              aria-hidden="true"
                              className={`shrink-0 ${isActive ? 'text-fg' : 'text-fg-muted'}`}
                            >
                              {item.icon}
                            </span>
                            {!collapsed && <span className="truncate">{item.label}</span>}
                            {isActive && (
                              <span
                                aria-hidden="true"
                                className={`h-1.5 w-1.5 rounded-full bg-ai ${
                                  collapsed ? 'absolute right-1.5 top-2' : 'ml-auto'
                                }`}
                              />
                            )}
                          </>
                        )}
                      </NavLink>
                    ))}
                  </div>
                </div>
                )
              })}
            </nav>
          </div>

          {!collapsed && (
            <div className="mt-4 space-y-2 border-t border-line pt-3">
              <div className="rounded-lg bg-surface px-2.5 py-2 text-xs">
                <div className="flex items-center justify-between gap-2">
                  <span className="truncate font-semibold text-fg">{user?.username}</span>
                  <span className="shrink-0 rounded bg-ai-bg px-1.5 py-0.5 text-xs font-medium text-ai">
                    VIP {user?.vipLevel ?? 0}
                  </span>
                </div>
                <div className="num mt-1 flex items-center justify-between text-fg-muted">
                  <span>积分余额</span>
                  <span className="font-semibold text-fg">
                    {pointsQuery.data === undefined
                      ? '—'
                      : `${formatNumber(pointsQuery.data.balance, 0)} / ${formatNumber(pointsQuery.data.weeklyLimit, 0)}`}
                  </span>
                </div>
              </div>
              <button
                type="button"
                className="w-full rounded-lg border border-line bg-panel px-3 py-1.5 text-xs font-medium text-fg-muted transition hover:bg-surface hover:text-fg"
                onClick={async () => {
                  await logout()
                  navigate('/login')
                }}
              >
                退出登录
              </button>
            </div>
          )}
        </aside>

        {/* 右侧主体 */}
        <div className="flex min-w-0 flex-1 flex-col">
          <header className="sticky top-0 z-30 border-b border-line bg-ink/95 px-3 py-2.5 backdrop-blur sm:px-4 lg:px-8">
            <div className="mx-auto flex w-full max-w-[1360px] items-center justify-between gap-2 sm:gap-3">
              <div className="flex min-w-0 flex-1 items-center gap-2 sm:gap-2.5">
                <Link
                  to="/"
                  className="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary text-xs font-bold text-primary-fg lg:hidden"
                >
                  SB
                </Link>
                <button
                  type="button"
                  onClick={() => setCmdkOpen(true)}
                  className="flex min-h-[36px] min-w-0 w-full max-w-[320px] items-center justify-between gap-2 overflow-hidden rounded-lg border border-line bg-surface px-2.5 text-xs text-fg-muted transition hover:border-ai/40 hover:text-fg sm:gap-3 sm:px-3"
                >
                  <span className="flex min-w-0 items-center gap-1.5 sm:gap-2">
                    <svg aria-hidden="true" width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" className="shrink-0">
                      <circle cx="11" cy="11" r="8" />
                      <path d="m21 21-4.3-4.3" />
                    </svg>
                    <span className="truncate sm:hidden">搜索…</span>
                    <span className="hidden truncate sm:inline">搜索股票、成果或功能…</span>
                  </span>
                  <kbd className="num hidden shrink-0 rounded border border-line bg-panel px-1.5 py-0.5 text-xs sm:inline">
                    Ctrl K
                  </kbd>
                </button>
              </div>

              <div className="flex shrink-0 items-center gap-1.5 sm:gap-2">
                <BillingStatusPill />
                <TaskPillPopover />
                <AlertBell />
                <ThemeToggleButton />
                <HelpButton />
                <AccountMenu />
              </div>
            </div>
          </header>

          <main className="mx-auto w-full max-w-[1360px] min-w-0 flex-1 overflow-x-clip px-4 pb-24 pt-5 lg:px-8 lg:pb-10">
            {/* 页面级错误边界：单页渲染异常或 chunk 加载失败只影响本页，导航仍然可用；
                以 pathname 作 key，切到别的栏目即自动恢复。 */}
            <ErrorBoundary key={location.pathname} scope="page">
              <Suspense fallback={<PageSkeleton />}>
                <Outlet />
              </Suspense>
            </ErrorBoundary>
          </main>
        </div>

        {/* 移动端底部 5 格导航 */}
        <nav
          aria-label="移动端主导航"
          className="fixed inset-x-0 bottom-0 z-40 border-t border-line bg-panel/95 pb-[env(safe-area-inset-bottom)] backdrop-blur lg:hidden"
        >
          <div className="mx-auto grid max-w-[430px] grid-cols-5">
            {MOBILE_PRIMARY.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                end={item.to === '/'}
                className={({ isActive }) =>
                  `flex min-h-[54px] flex-col items-center justify-center gap-0.5 text-xs font-medium transition ${
                    isActive ? 'text-ai' : 'text-fg-muted'
                  }`
                }
              >
                <span aria-hidden="true" className="flex h-5 w-5 items-center justify-center">
                  {item.icon}
                </span>
                {item.label}
              </NavLink>
            ))}
            <button
              type="button"
              aria-expanded={moreOpen}
              onClick={() => setMoreOpen((value) => !value)}
              className={`flex min-h-[54px] flex-col items-center justify-center gap-0.5 text-xs font-medium transition ${
                moreOpen ? 'text-ai' : 'text-fg-muted'
              }`}
            >
              <span aria-hidden="true" className="flex h-5 w-5 items-center justify-center">
                <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
                  <circle cx="5" cy="12" r="1.5" fill="currentColor" />
                  <circle cx="12" cy="12" r="1.5" fill="currentColor" />
                  <circle cx="19" cy="12" r="1.5" fill="currentColor" />
                </svg>
              </span>
              更多
            </button>
          </div>
        </nav>

        {moreOpen && (
          <div className="fixed inset-0 z-50 lg:hidden">
            <button
              type="button"
              className="absolute inset-0 bg-black/50"
              aria-label="关闭更多菜单"
              onClick={() => setMoreOpen(false)}
            />
            <div className="absolute inset-x-0 bottom-0 max-h-[82vh] overflow-y-auto rounded-t-2xl border-t border-line bg-panel p-4 pb-[calc(1rem+env(safe-area-inset-bottom))] shadow-pop">
              <div className="mb-3 flex items-center justify-between">
                <div>
                  <div className="text-sm font-bold text-fg">{user?.username}</div>
                  <div className="text-xs text-fg-muted">
                    {user?.role === 'ADMIN' ? '管理员' : '普通用户'} · VIP {user?.vipLevel}
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    className="btn-ghost min-h-[32px] px-2.5 py-1 text-xs"
                    onClick={toggleTheme}
                  >
                    {theme === 'dark' ? '浅色主题' : '深色主题'}
                  </button>
                  <button
                    type="button"
                    className="btn-ghost min-h-[32px] px-2.5 py-1 text-xs"
                    onClick={() => setMoreOpen(false)}
                  >
                    收起
                  </button>
                </div>
              </div>
              <div className="grid gap-1">
                {MOBILE_MORE.filter((item) => item.to !== '/security' || user?.role === 'ADMIN').map((item) => (
                  <NavLink
                    key={item.to}
                    to={item.to}
                    end={item.to === '/research'}
                    onClick={() => setMoreOpen(false)}
                    className={({ isActive }) =>
                      `flex items-center justify-between rounded-xl px-3 py-2.5 ${
                        isActive ? 'bg-selected font-semibold text-fg' : 'text-fg hover:bg-surface'
                      }`
                    }
                  >
                    <span className="text-sm">{item.label}</span>
                    <span className="text-xs text-fg-muted">{item.hint}</span>
                  </NavLink>
                ))}
              </div>
              <button
                type="button"
                className="mt-3 w-full rounded-xl border border-line bg-surface px-3 py-2.5 text-xs font-medium text-fg"
                onClick={async () => {
                  setMoreOpen(false)
                  await logout()
                  navigate('/login')
                }}
              >
                退出登录
              </button>
            </div>
          </div>
        )}

        <CommandPalette open={cmdkOpen} onClose={() => setCmdkOpen(false)} />
      </div>
    </CompanyDrawerProvider>
  )
}
