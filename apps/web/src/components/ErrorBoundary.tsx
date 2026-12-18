import { Component, type ErrorInfo, type ReactNode } from 'react'

interface Props {
  children: ReactNode
  /**
   * app：整页兜底（根节点）；page：只替换当前页内容，
   * 侧边导航、顶栏与切换栏目仍然可用。
   */
  scope?: 'app' | 'page'
}

interface State {
  error: Error | null
}

/** 发版后旧 chunk 被删除、弱网中断都会以这几种文案冒出来。 */
const CHUNK_ERROR = /Failed to fetch dynamically imported module|Importing a module script failed|Loading chunk|ChunkLoadError/i

export default class ErrorBoundary extends Component<Props, State> {
  state: State = { error: null }

  static getDerivedStateFromError(error: Error): State {
    return { error }
  }

  componentDidCatch(error: Error, info: ErrorInfo): void {
    console.error('[StockBuddy] 页面渲染异常', error, info.componentStack)
  }

  render(): ReactNode {
    if (this.state.error === null) {
      return this.props.children
    }
    const isPage = this.props.scope === 'page'
    const chunkFailed = CHUNK_ERROR.test(this.state.error.message)
    return (
      <div className={isPage ? 'py-10' : 'flex min-h-[60vh] items-center justify-center p-6'}>
        <div className="card w-full max-w-lg">
          <div className="text-xs font-semibold uppercase tracking-wider text-red-300">
            {chunkFailed ? '页面资源加载失败' : '页面渲染异常'}
          </div>
          <h1 className="mt-2 text-xl font-bold text-white">
            {chunkFailed ? '这一页没能加载，其余栏目不受影响' : '这个页面暂时无法显示'}
          </h1>
          <p className="mt-2 text-sm leading-relaxed text-slate-400">
            {chunkFailed
              ? '通常是版本更新后旧资源已下线或网络中断。重新加载即可拿到最新版本；若是网络问题，恢复后重试同样有效。'
              : isPage
                ? '前端异常已被这一页捕获，侧边导航与其它页面仍然可用。可以重试渲染，或刷新后继续。'
                : '前端异常已被捕获，其他页面不受影响。可以尝试刷新；若持续出现，请把下方错误信息反馈给开发者。'}
          </p>
          <pre className="mt-3 max-h-32 overflow-auto rounded-control border border-line bg-ink/60 p-3 font-mono text-2xs text-red-200">
            {this.state.error.message}
          </pre>
          <div className="mt-4 flex gap-2">
            <button className="btn-primary" onClick={() => window.location.reload()}>
              {chunkFailed ? '重新加载' : '刷新页面'}
            </button>
            {!chunkFailed && (
              <button className="btn-ghost" onClick={() => this.setState({ error: null })}>
                重试渲染
              </button>
            )}
          </div>
        </div>
      </div>
    )
  }
}
