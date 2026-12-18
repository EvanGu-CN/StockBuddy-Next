import type { ReactNode } from 'react'
import EmptyState from './EmptyState'
import ErrorState from './ErrorState'
import Skeleton from './Skeleton'

export interface DataTableColumn<T> {
  key: string
  header: ReactNode
  align?: 'left' | 'center' | 'right'
  className?: string
  render: (row: T) => ReactNode
}

interface DataTableProps<T> {
  columns: DataTableColumn<T>[]
  rows: T[]
  rowKey: (row: T) => string | number
  loading?: boolean
  empty?: ReactNode
  /** 查询错误：优先于空态展示，避免把「请求失败」伪装成「暂无数据」。 */
  error?: unknown
  onRetry?: () => void
  onRowClick?: (row: T) => void
  minWidth?: string
  skeletonRows?: number
  rowClassName?: (row: T) => string
}

const alignClass: Record<'left' | 'center' | 'right', string> = {
  left: 'text-left',
  center: 'text-center',
  right: 'text-right',
}

export default function DataTable<T>({
  columns,
  rows,
  rowKey,
  loading = false,
  empty,
  error,
  onRetry,
  onRowClick,
  minWidth,
  skeletonRows = 5,
  rowClassName,
}: DataTableProps<T>) {
  const showSkeleton = loading && rows.length === 0
  const hasError = error !== undefined && error !== null
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-center text-sm" style={minWidth === undefined ? undefined : { minWidth }}>
        <thead className="border-b border-line bg-surface text-xs text-fg-muted">
          <tr>
            {columns.map((column) => (
              <th
                key={column.key}
                className={`px-3 py-3 align-middle ${alignClass[column.align ?? 'center']} ${column.className ?? ''}`}
              >
                {column.header}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {showSkeleton &&
            Array.from({ length: skeletonRows }).map((_, rowIndex) => (
              <tr key={`skeleton-${rowIndex}`} className="border-b border-line/70">
                {columns.map((column) => (
                  <td key={column.key} className="px-3 py-3 text-center align-middle">
                    <Skeleton className="mx-auto h-4 w-full max-w-[140px]" />
                  </td>
                ))}
              </tr>
            ))}
          {!showSkeleton && !hasError &&
            rows.map((row) => (
              <tr
                key={rowKey(row)}
                className={`table-row ${onRowClick === undefined ? '' : 'cursor-pointer'} ${
                  rowClassName?.(row) ?? ''
                }`}
                onClick={onRowClick === undefined ? undefined : () => onRowClick(row)}
              >
                {columns.map((column) => (
                  <td
                    key={column.key}
                    className={`px-3 py-3 align-middle ${alignClass[column.align ?? 'center']} ${column.className ?? ''}`}
                  >
                    {column.render(row)}
                  </td>
                ))}
              </tr>
            ))}
          {!showSkeleton && hasError && (
            <tr>
              <td colSpan={columns.length} className="p-3">
                <ErrorState error={error} onRetry={onRetry} compact />
              </td>
            </tr>
          )}
          {!showSkeleton && !hasError && rows.length === 0 && (
            <tr>
              <td colSpan={columns.length} className="p-3">
                {empty ?? <EmptyState title="暂无数据" description="调整筛选条件或稍后再试。" compact />}
              </td>
            </tr>
          )}
        </tbody>
      </table>
    </div>
  )
}
