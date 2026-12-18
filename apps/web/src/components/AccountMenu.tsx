import { useQuery } from '@tanstack/react-query'
import { useEffect, useRef, useState } from 'react'
import { Link, useLocation, useNavigate } from 'react-router-dom'
import { api } from '../api/client'
import { useAuth } from '../auth/AuthContext'
import { formatDate, formatNumber } from '../lib/format'
import Skeleton from './Skeleton'

const ROLE_LABELS: Record<string, string> = {
  USER: '普通用户',
  ADMIN: '管理员',
}

/**
 * 顶栏账号菜单：角色、积分余额与 7 天周期、常用入口与退出。
 * 积分按 `['points']` 与设置页共享缓存；读取失败只降级为「—」+ 重试，不阻塞导航。
 */
export default function AccountMenu() {
  const { user, logout } = useAuth()
  const navigate = useNavigate()
  const location = useLocation()
  const [open, setOpen] = useState(false)
  const [pending, setPending] = useState(false)
  const containerRef = useRef<HTMLDivElement | null>(null)

  const pointsQuery = useQuery({
    queryKey: ['points'],
    queryFn: api.points.summary,
    retry: false,
    refetchInterval: 60_000,
  })
  const points = pointsQuery.data
  const usedPct =
    points !== undefined && points.weeklyLimit > 0
      ? Math.min(100, Math.max(0, Math.round(((points.weeklyLimit - points.balance) / points.weeklyLimit) * 100)))
      : 0

  useEffect(() => {
    setOpen(false)
  }, [location.pathname])

  useEffect(() => {
    if (!open) {
      return
    }
    const onClick = (event: MouseEvent) => {
      if (containerRef.current !== null && !containerRef.current.contains(event.target as Node)) {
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

  const handleLogout = async () => {
    setPending(true)
    try {
      await logout()
    } catch {
      // 本地凭证与缓存已在 AuthContext 的 finally 中清理
    } finally {
      setPending(false)
      setOpen(false)
      navigate('/login', { replace: true })
    }
  }

  const initial = (user?.username ?? '?').slice(0, 1).toUpperCase()
  const roleLabel = user === null ? '' : ROLE_LABELS[user.role] ?? user.role

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        className="flex h-8 items-center gap-2 rounded-lg border border-line bg-panel px-2.5 text-xs font-medium text-fg transition hover:bg-surface"
        onClick={() => setOpen((value) => !value)}
        aria-haspopup="menu"
        aria-expanded={open}
        aria-label="账号菜单"
      >
        <span className="flex h-5 w-5 items-center justify-center rounded-full bg-ai-bg text-xs font-bold text-ai">
          {initial}
        </span>
        <span className="hidden max-w-[7rem] truncate sm:inline">{user?.username}</span>
        <span aria-hidden="true" className="text-xs text-fg-muted">
          ▾
        </span>
      </button>

      {open && (
        <div
          role="menu"
          className="absolute right-0 z-40 mt-2 w-72 rounded-xl border border-line bg-panel p-3 shadow-pop"
        >
          <div className="flex items-start justify-between gap-2">
            <div className="min-w-0">
              <div className="truncate text-sm font-bold text-fg">{user?.username}</div>
              <div className="mt-1 flex flex-wrap items-center gap-1.5">
                <span className="pill bg-ai-bg text-ai">{roleLabel}</span>
                <span className="pill bg-surface text-fg-muted">VIP {user?.vipLevel ?? 0}</span>
              </div>
            </div>
            <span className="num shrink-0 text-xs text-fg-muted">ID {user?.id}</span>
          </div>

          <div className="mt-3 rounded-lg border border-line bg-surface p-2.5">
            <div className="flex items-center justify-between text-xs text-fg-muted">
              <span>积分余额</span>
              {pointsQuery.isPending ? (
                <Skeleton className="h-3 w-16" />
              ) : (
                <span className="num font-semibold text-fg">
                  {points === undefined ? '—' : formatNumber(points.balance, 0)}
                  <span className="font-normal text-fg-muted">
                    {' '}
                    / {points === undefined ? '—' : formatNumber(points.weeklyLimit, 0)}
                  </span>
                </span>
              )}
            </div>
            <div className="mt-2 h-1.5 overflow-hidden rounded-full bg-line">
              <div
                className={`h-full rounded-full transition-all ${usedPct >= 100 ? 'bg-danger' : 'bg-ai'}`}
                style={{ width: `${usedPct}%` }}
              />
            </div>
            <div className="mt-1.5 flex items-center justify-between text-xs text-fg-muted">
              <span>7 天额度 · 已用 {usedPct}%</span>
              <span>{points === undefined ? '—' : `至 ${formatDate(points.periodEnd)}`}</span>
            </div>
            {pointsQuery.isError && (
              <div className="mt-1.5 flex items-center justify-between text-xs text-warning">
                <span>积分读取失败</span>
                <button
                  type="button"
                  className="text-ai underline"
                  onClick={() => void pointsQuery.refetch()}
                >
                  重试
                </button>
              </div>
            )}
          </div>

          <div className="mt-2 space-y-1">
            <Link
              role="menuitem"
              to="/settings"
              className="flex items-center justify-between rounded-lg px-2.5 py-2 text-xs font-medium text-fg hover:bg-surface"
            >
              <span>账号与设置</span>
              <span className="text-xs text-fg-muted">计费 / 密钥 / 偏好</span>
            </Link>
            <Link
              role="menuitem"
              to="/tasks"
              className="flex items-center justify-between rounded-lg px-2.5 py-2 text-xs font-medium text-fg hover:bg-surface"
            >
              <span>任务中心</span>
              <span className="text-xs text-fg-muted">进度 / 退款</span>
            </Link>
          </div>

          <button
            role="menuitem"
            type="button"
            className="mt-2 w-full rounded-lg border border-danger/30 bg-danger/5 px-3 py-2 text-left text-xs font-medium text-danger transition hover:bg-danger/10 disabled:opacity-60"
            disabled={pending}
            onClick={() => void handleLogout()}
          >
            {pending ? '退出中…' : '退出登录'}
          </button>
          <p className="mt-2 text-xs leading-relaxed text-fg-muted">
            退出会同时清空本地查询缓存，避免下一个账号看到上一个账号的私有数据。
          </p>
        </div>
      )}
    </div>
  )
}
