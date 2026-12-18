import { lazy, type ComponentType, type LazyExoticComponent } from 'react'

const RETRY_FLAG_PREFIX = 'sb.chunk-retry:'

/**
 * 懒加载页面 chunk，失败时最多自动整页刷新一次。
 *
 * 触发场景：发版后旧 chunk 被删除（404 / MIME 错误）、弱网或代理中断。
 * 直接刷新可以拿到新的 index.html 与 chunk 名单，避免停在白屏；同一路径
 * 第二次仍失败则抛给页面级错误边界，由用户手动重试，防止刷新死循环。
 */
export function lazyWithRetry(
  loader: () => Promise<{ default: ComponentType }>,
): LazyExoticComponent<ComponentType> {
  return lazy(async () => {
    const flag = `${RETRY_FLAG_PREFIX}${window.location.pathname}`
    try {
      const module = await loader()
      sessionStorage.removeItem(flag)
      return module
    } catch (error) {
      if (sessionStorage.getItem(flag) === null) {
        sessionStorage.setItem(flag, String(Date.now()))
        window.location.reload()
        // 刷新过程中保持挂起，不再把异常抛给错误边界
        return new Promise<{ default: ComponentType }>(() => {})
      }
      sessionStorage.removeItem(flag)
      throw error
    }
  })
}
