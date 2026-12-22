import { useQueryClient } from '@tanstack/react-query'
import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { ApiError, api, clearToken, setToken } from '../api/client'
import type { AuthUser } from '../api/types'

const SESSION_ACTIVE_KEY = 'sb2_session_active'

function readSessionActive(): boolean {
  try {
    return sessionStorage.getItem(SESSION_ACTIVE_KEY) === '1'
  } catch {
    return false
  }
}

function writeSessionActive(active: boolean): void {
  try {
    if (active) {
      sessionStorage.setItem(SESSION_ACTIVE_KEY, '1')
    } else {
      sessionStorage.removeItem(SESSION_ACTIVE_KEY)
    }
  } catch {
    // ignore storage failures
  }
}

interface AuthContextValue {
  user: AuthUser | null
  loading: boolean
  /** 登录态校验（/auth/me）失败但不是 401：保留凭证，页面展示错误态与重试。 */
  restoreError: unknown | null
  /** 会话因 401 失效（当前会话确实处于已登录状态），登录页据此提示原因。 */
  sessionExpired: boolean
  login: (username: string, password: string) => Promise<void>
  register: (username: string, password: string) => Promise<void>
  logout: () => Promise<void>
  retryRestore: () => void
  clearSessionExpired: () => void
}

const AuthContext = createContext<AuthContextValue | null>(null)

export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient()
  const [user, setUser] = useState<AuthUser | null>(null)
  const [loading, setLoading] = useState(true)
  const [restoreError, setRestoreError] = useState<unknown | null>(null)
  const [sessionExpired, setSessionExpired] = useState(false)
  const [attempt, setAttempt] = useState(0)
  const hadSessionRef = useRef(readSessionActive())

  useEffect(() => {
    if (user !== null) {
      hadSessionRef.current = true
      writeSessionActive(true)
    }
  }, [user])

  useEffect(() => {
    let active = true
    setLoading(true)
    setRestoreError(null)
    api.auth
      .me()
      .then((me) => {
        if (active) {
          hadSessionRef.current = true
          writeSessionActive(true)
          setUser(me)
        }
      })
      .catch((err: unknown) => {
        if (!active) {
          return
        }
        setUser(null)
        // 401 由 client 统一清理 token 并广播事件；其余错误（断网/超时/5xx）
        // 不代表未登录，保留凭证并让用户重试，避免网络抖动把登录态清掉。
        if (!(err instanceof ApiError && err.status === 401)) {
          setRestoreError(err)
        }
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [attempt])

  useEffect(() => {
    const onExpired = (event: Event) => {
      const hadToken = (event as CustomEvent<{ hadToken?: boolean }>).detail?.hadToken === true
      const hadActiveSession = hadSessionRef.current || readSessionActive()
      hadSessionRef.current = false
      writeSessionActive(false)
      setUser(null)
      setSessionExpired(hadToken && hadActiveSession)
      // 会话失效后必须清空查询缓存：积分、自选、估值等均为用户私有数据，
      // 不能在下一个账号登录后命中上一个账号的缓存。
      queryClient.clear()
    }
    window.addEventListener('sb:auth-expired', onExpired)
    return () => window.removeEventListener('sb:auth-expired', onExpired)
  }, [queryClient])

  const retryRestore = useCallback(() => setAttempt((value) => value + 1), [])
  const clearSessionExpired = useCallback(() => setSessionExpired(false), [])

  const value = useMemo<AuthContextValue>(
    () => ({
      user,
      loading,
      restoreError,
      sessionExpired,
      retryRestore,
      clearSessionExpired,
      login: async (username, password) => {
        const result = await api.auth.login(username, password)
        setToken(result.token)
        hadSessionRef.current = true
        writeSessionActive(true)
        setUser(result.user)
        setSessionExpired(false)
        setRestoreError(null)
      },
      register: async (username, password) => {
        const result = await api.auth.register(username, password)
        setToken(result.token)
        hadSessionRef.current = true
        writeSessionActive(true)
        setUser(result.user)
        setSessionExpired(false)
        setRestoreError(null)
      },
      logout: async () => {
        try {
          await api.auth.logout()
        } finally {
          clearToken()
          hadSessionRef.current = false
          writeSessionActive(false)
          setUser(null)
          setSessionExpired(false)
          queryClient.clear()
        }
      },
    }),
    [user, loading, restoreError, sessionExpired, retryRestore, clearSessionExpired, queryClient],
  )

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>
}

export function useAuth(): AuthContextValue {
  const context = useContext(AuthContext)
  if (context === null) {
    throw new Error('useAuth must be used inside AuthProvider')
  }
  return context
}
