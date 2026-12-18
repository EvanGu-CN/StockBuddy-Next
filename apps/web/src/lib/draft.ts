/**
 * 会话内表单草稿。
 *
 * 只写 `sessionStorage`：草稿只属于当前标签页会话，刷新可恢复、关闭标签页即丢弃，
 * 不入服务端、不跨设备，也绝不缓存行情 / 估值 / 任务结果等服务端事实。
 */
import { useEffect } from 'react'

const PREFIX = 'sb.draft.'

export interface StoredDraft<T> {
  /** 写入时刻（ISO 8601），用于提示「草稿保存于 …」。 */
  savedAt: string
  data: T
}

/** 生成带命名空间的草稿槽位；同一表单的不同实体（如不同自选股）各自独立。 */
export function draftSlot(name: string, scope?: string | number): string {
  return scope === undefined ? `${PREFIX}${name}` : `${PREFIX}${name}.${scope}`
}

function storage(): Storage | null {
  try {
    return window.sessionStorage
  } catch {
    return null
  }
}

export function saveDraft<T>(key: string, data: T): void {
  const store = storage()
  if (store === null) {
    return
  }
  try {
    const envelope: StoredDraft<T> = { savedAt: new Date().toISOString(), data }
    store.setItem(key, JSON.stringify(envelope))
  } catch {
    // 配额已满或隐私模式禁用存储：静默降级，页面仍可编辑，只是没有草稿
  }
}

export function loadDraft<T>(key: string): StoredDraft<T> | null {
  const store = storage()
  if (store === null) {
    return null
  }
  try {
    const raw = store.getItem(key)
    if (raw === null) {
      return null
    }
    const parsed = JSON.parse(raw) as Partial<StoredDraft<T>>
    if (typeof parsed.savedAt !== 'string' || parsed.data === undefined) {
      return null
    }
    return { savedAt: parsed.savedAt, data: parsed.data as T }
  } catch {
    return null
  }
}

export function clearDraft(key: string): void {
  const store = storage()
  if (store === null) {
    return
  }
  try {
    store.removeItem(key)
  } catch {
    // 同 saveDraft：存储不可用时无需打断用户
  }
}

/**
 * 未保存内容的离开提醒。
 *
 * 只在浏览器要关闭标签页 / 刷新 / 跨站跳转时弹出原生确认；
 * 站内路由切换不丢草稿（sessionStorage 跟随标签页），因此不做拦截。
 */
export function useUnsavedGuard(active: boolean): void {
  useEffect(() => {
    if (!active) {
      return
    }
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault()
      event.returnValue = ''
    }
    window.addEventListener('beforeunload', onBeforeUnload)
    return () => window.removeEventListener('beforeunload', onBeforeUnload)
  }, [active])
}
