import { useQueryClient } from '@tanstack/react-query'
import { useMemo, useState, type FormEvent } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { ApiError, api } from '../api/client'
import { useAuth } from '../auth/AuthContext'
import { errorText } from '../lib/errors'
import {
  STARTUP_SETTING_KEY,
  normalizeStartupPage,
  startupPath,
} from '../lib/preferences'
import { useTheme } from '../lib/theme'

type Mode = 'login' | 'register'
type Field = 'username' | 'password'

interface FieldErrors {
  username?: string
  password?: string
}

const USERNAME_PATTERN = /^[A-Za-z0-9_]+$/

/** 与后端 RegisterRequest 对齐：用户名 3–32 位字母数字下划线，密码 6–64 位。 */
function validateCredentials(username: string, password: string): FieldErrors {
  const errors: FieldErrors = {}
  const name = username.trim()
  if (name === '') {
    errors.username = '请输入用户名'
  } else if (name.length < 3 || name.length > 32) {
    errors.username = '用户名需为 3–32 个字符'
  } else if (!USERNAME_PATTERN.test(name)) {
    errors.username = '用户名仅允许字母、数字与下划线'
  }
  if (password === '') {
    errors.password = '请输入密码'
  } else if (password.length < 6) {
    errors.password = '密码至少 6 位'
  } else if (password.length > 64) {
    errors.password = '密码最多 64 位'
  }
  return errors
}

/** 登录失败文案：401 保留服务端「用户名或密码错误」，网络类走统一映射。 */
function authErrorText(error: unknown): string {
  if (error instanceof ApiError && error.status === 401) {
    return error.message.trim() === '' ? '用户名或密码错误' : error.message
  }
  return errorText(error, '登录失败，请稍后重试')
}

export default function LoginPage() {
  const { login, register, clearSessionExpired } = useAuth()
  const { theme, toggleTheme } = useTheme()
  const queryClient = useQueryClient()
  const navigate = useNavigate()
  const location = useLocation()
  const expiredFromState = (location.state as { expired?: boolean } | null)?.expired === true

  const [expiredDismissed, setExpiredDismissed] = useState(false)
  const [mode, setMode] = useState<Mode>('login')
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [showPassword, setShowPassword] = useState(false)
  const [touched, setTouched] = useState<Record<Field, boolean>>({ username: false, password: false })
  const [attempted, setAttempted] = useState(false)
  const [formError, setFormError] = useState<string | null>(null)
  const [submitting, setSubmitting] = useState(false)

  const expired = expiredFromState && !expiredDismissed

  const errors = useMemo(() => validateCredentials(username, password), [username, password])
  const visibleError = (field: Field): string | undefined =>
    touched[field] || attempted ? errors[field] : undefined

  const switchMode = (next: Mode) => {
    if (next === mode) {
      return
    }
    setMode(next)
    setPassword('')
    setShowPassword(false)
    setExpiredDismissed(true)
    clearSessionExpired()
    setTouched({ username: false, password: false })
    setAttempted(false)
    setFormError(null)
  }

  /** 登录后按服务端偏好落地；偏好读取失败不阻塞登录，回退工作台。 */
  const landingPath = async (): Promise<string> => {
    try {
      const settings = await api.settings.userSettings()
      queryClient.setQueryData(['user-settings'], settings)
      return startupPath(normalizeStartupPage(settings[STARTUP_SETTING_KEY]))
    } catch {
      return '/'
    }
  }

  const submit = async (event: FormEvent) => {
    event.preventDefault()
    setAttempted(true)
    setFormError(null)
    const next = validateCredentials(username, password)
    if (next.username !== undefined || next.password !== undefined) {
      return
    }
    setSubmitting(true)
    try {
      const name = username.trim()
      if (mode === 'login') {
        await login(name, password)
      } else {
        await register(name, password)
      }
      navigate(await landingPath(), { replace: true })
    } catch (err) {
      setFormError(authErrorText(err))
    } finally {
      setSubmitting(false)
    }
  }

  const inputClass = (field: Field): string =>
    `input ${visibleError(field) === undefined ? '' : 'border-danger/60 focus:border-danger focus:ring-danger/20'}`

  return (
    <div className="relative flex min-h-screen items-center justify-center bg-ink px-4 py-10 text-fg">
      <button
        type="button"
        onClick={toggleTheme}
        className="btn-ghost fixed right-5 top-5 min-h-[32px] px-3 py-1 text-xs"
      >
        {theme === 'dark' ? '浅色工作台' : '深色模式'}
      </button>

      <div className="grid w-full max-w-5xl gap-8 lg:grid-cols-[1.15fr_0.85fr]">
        <div className="sb-hero hidden flex-col justify-between p-10 lg:flex">
          <div>
            <div className="inline-flex items-center gap-2 rounded-full border border-ai-border bg-panel px-3 py-1 text-xs font-semibold text-ai">
              StockBuddy Next · AI 投研工作台
            </div>
            <h1 className="mt-5 text-3xl font-bold leading-tight text-fg">
              确定性金融计算
              <br />
              与可追溯 AI 估值证据链
            </h1>
            <p className="mt-4 max-w-md text-sm leading-relaxed text-fg-muted">
              A 股与港股独立管理，1~5 档买卖计划灵活启停并保留历史价位；AI 估值、深度研报与持仓账本一站闭环。
            </p>
          </div>
          <div className="grid grid-cols-3 gap-3 text-center">
            {[
              ['A / H', '双市场独立核算'],
              ['多视角', '深度协作研报'],
              ['可追溯', '财报与公告原文'],
            ].map(([title, hint]) => (
              <div key={title} className="rounded-xl border border-line bg-panel p-4">
                <div className="text-lg font-bold text-ai">{title}</div>
                <div className="mt-0.5 text-xs text-fg-muted">{hint}</div>
              </div>
            ))}
          </div>
        </div>

        <form onSubmit={submit} noValidate className="card flex flex-col justify-center p-8">
          <div className="mb-5 lg:hidden">
            <div className="text-xs font-semibold text-ai">StockBuddy Next</div>
            <div className="mt-1 text-xl font-bold text-fg">AI 投研工作台</div>
          </div>

          {expired && (
            <div className="mb-4 flex items-start justify-between gap-2 rounded-xl border border-warning/40 bg-warning/10 px-3 py-2 text-xs text-warning">
              <span>登录已失效（凭证过期或被服务端拒绝），请重新登录后继续。</span>
              <button
                type="button"
                aria-label="关闭提示"
                className="shrink-0 opacity-70 hover:opacity-100"
                onClick={() => {
                  setExpiredDismissed(true)
                  clearSessionExpired()
                }}
              >
                ×
              </button>
            </div>
          )}

          <div role="tablist" aria-label="登录或注册" className="mb-6 flex rounded-xl border border-line bg-surface p-1">
            {(['login', 'register'] as const).map((item) => (
              <button
                key={item}
                type="button"
                role="tab"
                aria-selected={mode === item}
                disabled={submitting}
                onClick={() => switchMode(item)}
                className={`flex-1 rounded-lg border px-3 py-2 text-sm font-semibold transition ${
                  mode === item
                    ? 'border-ai/50 bg-primary text-primary-fg shadow-card'
                    : 'border-transparent bg-transparent text-fg-muted hover:text-fg'
                }`}
              >
                {item === 'login' ? '登录' : '注册'}
              </button>
            ))}
          </div>

          <label className="label" htmlFor="login-username">
            用户名
          </label>
          <input
            id="login-username"
            className={`${inputClass('username')} ${visibleError('username') === undefined ? 'mb-4' : ''}`}
            value={username}
            disabled={submitting}
            onChange={(event) => setUsername(event.target.value)}
            onBlur={() => setTouched((current) => ({ ...current, username: true }))}
            placeholder="3–32 位字母、数字或下划线"
            autoComplete="username"
            autoFocus
            aria-invalid={visibleError('username') !== undefined}
            aria-describedby={visibleError('username') !== undefined ? 'login-username-error' : undefined}
          />
          {visibleError('username') !== undefined && (
            <p id="login-username-error" className="mb-4 mt-1 text-xs text-danger">
              {visibleError('username')}
            </p>
          )}

          <label className="label" htmlFor="login-password">
            密码
          </label>
          <div className={`relative ${visibleError('password') === undefined ? 'mb-5' : ''}`}>
            <input
              id="login-password"
              className={`${inputClass('password')} pr-10`}
              type={showPassword ? 'text' : 'password'}
              value={password}
              disabled={submitting}
              onChange={(event) => setPassword(event.target.value)}
              onBlur={() => setTouched((current) => ({ ...current, password: true }))}
              placeholder="6–64 位"
              autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
              aria-invalid={visibleError('password') !== undefined}
              aria-describedby={visibleError('password') !== undefined ? 'login-password-error' : undefined}
            />
            <button
              type="button"
              onClick={() => setShowPassword((value) => !value)}
              aria-label={showPassword ? '隐藏密码' : '显示密码'}
              aria-pressed={showPassword}
              className="absolute right-2.5 top-1/2 -translate-y-1/2 rounded p-1 text-fg-muted transition hover:text-fg"
            >
              {showPassword ? (
                <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
                  <path d="M9.88 9.88a3 3 0 1 0 4.24 4.24" />
                  <path d="M10.73 5.08A10.43 10.43 0 0 1 12 5c7 0 10 7 10 7a13.16 13.16 0 0 1-1.67 2.68" />
                  <path d="M6.61 6.61A13.526 13.526 0 0 0 2 12s3 7 10 7a9.74 9.74 0 0 0 5.39-1.61" />
                  <line x1="2" y1="2" x2="22" y2="22" />
                </svg>
              ) : (
                <svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round">
                  <path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7-10-7-10-7Z" />
                  <circle cx="12" cy="12" r="3" />
                </svg>
              )}
            </button>
          </div>
          {visibleError('password') !== undefined && (
            <p id="login-password-error" className="mb-5 mt-1 text-xs text-danger">
              {visibleError('password')}
            </p>
          )}

          {formError !== null && (
            <div role="alert" className="mb-4 rounded-xl border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {formError}
            </div>
          )}

          <button className="btn-primary w-full" type="submit" disabled={submitting} aria-busy={submitting}>
            {submitting ? (
              <span className="flex items-center justify-center gap-2">
                <span
                  aria-hidden="true"
                  className="h-3.5 w-3.5 animate-spin rounded-full border-2 border-primary-fg/30 border-t-primary-fg"
                />
                {mode === 'login' ? '正在登录…' : '正在创建…'}
              </span>
            ) : mode === 'login' ? (
              '登录工作台'
            ) : (
              '创建账号'
            )}
          </button>

          <p className="mt-4 text-center text-xs text-fg-muted">
            {mode === 'login'
              ? '支持刷新页面自动保持登录状态；退出登录后即时清理本机账户数据'
              : '密码仅在服务端加密保存；注册后默认进入工作台'}
          </p>
        </form>
      </div>
    </div>
  )
}
