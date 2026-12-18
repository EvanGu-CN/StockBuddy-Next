import type { ReactNode } from 'react'
import type { UseQueryResult } from '@tanstack/react-query'
import ErrorState from './ErrorState'
import { SkeletonText } from './Skeleton'

interface QueryGateProps<T> {
  query: UseQueryResult<T, Error>
  children: (data: T) => ReactNode
  skeleton?: ReactNode
  empty?: ReactNode
  isEmpty?: (data: T) => boolean
  compact?: boolean
  onRetry?: () => void
}

/**
 * 查询四态统一出口：加载骨架 → 错误态（可重试）→ 空态 → 内容。
 * 页面不再各自拼 `isLoading / isError / length === 0`，避免把「请求失败」显示成「暂无数据」。
 */
export default function QueryGate<T>({
  query,
  children,
  skeleton,
  empty,
  isEmpty,
  compact = false,
  onRetry,
}: QueryGateProps<T>) {
  if (query.isPending) {
    if (query.fetchStatus === 'idle') {
      return null
    }
    return <>{skeleton ?? <SkeletonText lines={3} />}</>
  }
  if (query.isError) {
    return (
      <ErrorState
        error={query.error}
        compact={compact}
        onRetry={onRetry ?? (() => void query.refetch())}
      />
    )
  }
  const data = query.data
  if (data === undefined) {
    return null
  }
  if (empty !== undefined && isEmpty !== undefined && isEmpty(data)) {
    return <>{empty}</>
  }
  return <>{children(data)}</>
}
