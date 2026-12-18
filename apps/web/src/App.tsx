import { Navigate, Route, Routes } from 'react-router-dom'
import { useStartupPage } from './api/hooks'
import { useAuth } from './auth/AuthContext'
import ErrorState from './components/ErrorState'
import Layout from './components/Layout'
import PageSkeleton from './components/PageSkeleton'
import { startupPath } from './lib/preferences'
import { lazyWithRetry } from './lib/lazyWithRetry'
import LoginPage from './pages/LoginPage'

// 路由级懒加载：每个页面独立 chunk，配合 Layout 内的 Suspense 骨架，
// 首屏只加载工作台，避免一次拉齐全部页面代码。
// 发版后旧 chunk 失效时自动刷新一次，失败再交给页面级错误边界。
const WorkbenchPage = lazyWithRetry(() => import('./pages/WorkbenchPage'))
const WatchlistPage = lazyWithRetry(() => import('./pages/WatchlistPage'))
const PortfolioPage = lazyWithRetry(() => import('./pages/PortfolioPage'))
const TasksPage = lazyWithRetry(() => import('./pages/TasksPage'))
const ValuationPage = lazyWithRetry(() => import('./pages/ValuationPage'))
const ResearchPage = lazyWithRetry(() => import('./pages/ResearchPage'))
const ResearchLibraryPage = lazyWithRetry(() => import('./pages/ResearchLibraryPage'))
const AskDypPage = lazyWithRetry(() => import('./pages/AskDypPage'))
const MarketPage = lazyWithRetry(() => import('./pages/MarketPage'))
const HelpPage = lazyWithRetry(() => import('./pages/HelpPage'))
const SettingsEvalPage = lazyWithRetry(() => import('./pages/SettingsEvalPage'))
const SecurityPage = lazyWithRetry(() => import('./pages/SecurityPage'))

function BootSkeleton() {
  return (
    <div className="mx-auto w-full max-w-[1440px] px-4 py-6 lg:px-8">
      <div className="mb-4 flex items-center gap-2 text-xs text-slate-500">
        <span
          aria-hidden="true"
          className="h-3 w-3 animate-spin rounded-full border-2 border-slate-600 border-t-brand"
        />
        正在恢复登录态（本地 token + HttpOnly Cookie）…
      </div>
      <PageSkeleton />
    </div>
  )
}

/**
 * 根路由按服务端启动页偏好落地：默认工作台；偏好读取失败或未知值一律回退工作台，
 * 不因为一次设置请求失败把首页变成错误页。
 */
function StartupGate() {
  const { page, isPending, isError } = useStartupPage()
  if (isPending && !isError) {
    return (
      <div className="space-y-4">
        <div className="text-xs text-slate-500">正在读取启动页偏好…</div>
        <PageSkeleton />
      </div>
    )
  }
  if (page !== 'workbench') {
    return <Navigate to={startupPath(page)} replace />
  }
  return <WorkbenchPage />
}

function Protected() {
  const { user, loading, restoreError, sessionExpired, retryRestore } = useAuth()
  if (loading) {
    return <BootSkeleton />
  }
  if (restoreError !== null) {
    return (
      <div className="flex min-h-screen items-center justify-center px-4">
        <div className="w-full max-w-lg space-y-3">
          <ErrorState error={restoreError} title="登录态校验失败" onRetry={retryRestore} />
          <p className="text-center text-xs leading-relaxed text-slate-500">
            本地凭证仍保留；网络恢复后点「重试」即可继续，不会因为一次网络抖动被强制退出。
          </p>
        </div>
      </div>
    )
  }
  if (!user) {
    return <Navigate to="/login" replace state={{ expired: sessionExpired }} />
  }
  return <Layout />
}

export default function App() {
  const { user } = useAuth()
  return (
    <Routes>
      <Route path="/login" element={user ? <Navigate to="/" replace /> : <LoginPage />} />
      <Route element={<Protected />}>
        <Route index element={<StartupGate />} />
        <Route path="/watchlist" element={<WatchlistPage />} />
        <Route path="/market" element={<MarketPage />} />
        <Route path="/portfolio" element={<PortfolioPage />} />
        <Route path="/tasks" element={<TasksPage />} />
        <Route path="/valuation" element={<ValuationPage />} />
        <Route path="/research" element={<ResearchPage />} />
        <Route path="/research/library" element={<ResearchLibraryPage />} />
        <Route path="/research/ask" element={<AskDypPage />} />
        <Route path="/settings" element={<SettingsEvalPage />} />
        <Route path="/security" element={<SecurityPage />} />
        <Route path="/help" element={<HelpPage />} />
      </Route>
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  )
}
