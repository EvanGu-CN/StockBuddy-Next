import { useEffect, useState } from 'react'

/**
 * 标签页可见性：隐藏时调用方暂停 SSE / 轮询，恢复时重新连接。
 * 后台标签页保留长连接既浪费浏览器并发槽位，也会让服务端 emitter 空转。
 */
export function useDocumentVisible(): boolean {
  const [visible, setVisible] = useState(() => !document.hidden)
  useEffect(() => {
    const onChange = () => setVisible(!document.hidden)
    document.addEventListener('visibilitychange', onChange)
    return () => document.removeEventListener('visibilitychange', onChange)
  }, [])
  return visible
}
