/**
 * 统一错误语义：把 HTTP 状态码、业务错误码与浏览器网络异常收敛为
 * 「断网 / 超时 / 无权限 / 不存在 / 限流 / 上游失败 / 服务端错误」几类，
 * 供页面错误态、Toast 与重试按钮共用同一套中文文案。
 *
 * 原则：文案只解释「发生了什么 + 能做什么」，不编造服务端未返回的原因；
 * 服务端原始信息保留在 `detail`，在错误态里折叠展示。
 */
import { ApiError } from '../api/client'

export type ErrorKind =
  | 'offline'
  | 'timeout'
  | 'unauthorized'
  | 'forbidden'
  | 'notFound'
  | 'conflict'
  | 'rateLimited'
  | 'paymentRequired'
  | 'badRequest'
  | 'upstream'
  | 'server'
  | 'unknown'

export interface ErrorDescriptor {
  kind: ErrorKind
  title: string
  description: string
  /** 是否值得原样重试（权限/参数类重试无意义）。 */
  retriable: boolean
  /** 建议动作：登录失效时引导重新登录。 */
  action: 'login' | null
  /** 服务端原始信息；为空时不展示折叠详情。 */
  detail: string | null
  code: string | null
  status: number | null
}

function isOffline(): boolean {
  return typeof navigator !== 'undefined' && navigator.onLine === false
}

function descriptor(patch: Partial<ErrorDescriptor> & Pick<ErrorDescriptor, 'kind' | 'title' | 'description'>): ErrorDescriptor {
  return {
    retriable: true,
    action: null,
    detail: null,
    code: null,
    status: null,
    ...patch,
  }
}

export function describeError(error: unknown): ErrorDescriptor {
  const status = error instanceof ApiError ? error.status : 0
  const code = error instanceof ApiError ? error.code : null
  const raw = error instanceof Error ? error.message.trim() : ''
  const detail = raw === '' ? null : raw

  // ---- 浏览器侧异常（请求未到达服务端）----
  if (code === 'NETWORK_ERROR') {
    return isOffline()
      ? descriptor({
          kind: 'offline',
          title: '网络不可用',
          description: '浏览器当前处于离线状态，请求没有发出。恢复网络后点「重试」即可继续，页面数据不会丢失。',
          detail,
          code,
        })
      : descriptor({
          kind: 'offline',
          title: '无法连接服务器',
          description: '请求没有到达 core-api（连接被拒绝或中断）。确认服务已启动、代理正常后重试。',
          detail,
          code,
        })
  }
  if (code === 'TIMEOUT') {
    return descriptor({
      kind: 'timeout',
      title: '请求超时',
      description: `${detail ?? '等待超时'}。可能是文件较大、网络较慢或上游处理中；长任务请到任务中心查看状态，不要重复提交。`,
      detail,
      code,
    })
  }

  // ---- 业务错误码优先于通用状态码（同一 429 有两种语义）----
  if (code === 'CONCURRENCY_EXCEEDED') {
    return descriptor({
      kind: 'rateLimited',
      title: '并发任务数已达上限',
      description: detail ?? '同时运行的任务已占满配额，等待其中一个结束后再发起。',
      retriable: false,
      detail,
      code,
      status,
    })
  }

  switch (status) {
    case 401:
      return descriptor({
        kind: 'unauthorized',
        title: '登录已失效',
        description: '登录态过期或凭证无效，页面数据无法读取。重新登录后会回到工作台。',
        retriable: false,
        action: 'login',
        detail,
        code,
        status,
      })
    case 403:
      return descriptor({
        kind: 'forbidden',
        title: '没有访问权限',
        description: '当前账号无权查看该资源。私有数据按 user_id 隔离，管理员身份也不构成越权理由。',
        retriable: false,
        detail,
        code,
        status,
      })
    case 404:
      return descriptor({
        kind: 'notFound',
        title: '内容不存在或无权访问',
        description: '资源可能已被删除，或属于其他账号（私有数据按 user_id 隔离）。请回到列表重新选择。',
        retriable: false,
        detail,
        code,
        status,
      })
    case 402:
      return descriptor({
        kind: 'paymentRequired',
        title: '积分不足',
        description: detail ?? '7 天周期额度已用尽。等待下个周期，或在「账号与设置」中配置自有模型密钥（免扣站内积分）。',
        retriable: false,
        detail,
        code,
        status,
      })
    case 409:
      return descriptor({
        kind: 'conflict',
        title: '状态冲突',
        description: detail ?? '资源当前状态不允许该操作，刷新后重试。',
        retriable: false,
        detail,
        code,
        status,
      })
    case 429:
      return descriptor({
        kind: 'rateLimited',
        title: '请求过于频繁',
        description: detail ?? '已触发按用户固定窗口限流，请稍候再试。',
        detail,
        code,
        status,
      })
    case 502:
    case 503:
    case 504:
      return descriptor({
        kind: 'upstream',
        title: '上游服务暂不可用',
        description:
          'core-api 未能从 AI 引擎或行情源取得结果。任务类请求失败不会扣费；稍后重试通常可恢复。',
        detail,
        code,
        status,
      })
    case 500:
      return descriptor({
        kind: 'server',
        title: '服务端内部错误',
        description: '服务端处理失败，错误已记录在 core-api 日志。重试通常可恢复；持续出现请携带时间点反馈。',
        detail,
        code,
        status,
      })
    case 400:
    case 422:
      return descriptor({
        kind: 'badRequest',
        title: '请求参数不合法',
        description: detail ?? '请按提示修改输入后重试。',
        retriable: false,
        detail,
        code,
        status,
      })
    case 413:
      return descriptor({
        kind: 'badRequest',
        title: '上传文件过大',
        description: detail ?? '单文件不得超过 20MB，请压缩或拆分后重试。',
        retriable: false,
        detail,
        code,
        status,
      })
    default:
      break
  }

  if (error instanceof ApiError) {
    return descriptor({
      kind: 'unknown',
      title: '请求失败',
      description: detail ?? '服务端返回了未识别的结果，请稍后重试。',
      detail,
      code,
      status: status === 0 ? null : status,
    })
  }

  return descriptor({
    kind: 'unknown',
    title: '操作未完成',
    description: detail ?? '前端未能完成该操作，请稍后重试。',
    detail,
  })
}

/**
 * 面向 Toast / 表单行内的短文案：
 * 参数校验、冲突、限流、积分不足保留服务端的具体说明，其余用统一标题，
 * 避免把 `Failed to fetch` 这类浏览器原文直接抛给用户。
 */
export function errorText(error: unknown, fallback = '操作失败，请稍后重试'): string {
  const info = describeError(error)
  if (
    (info.kind === 'badRequest' || info.kind === 'conflict' || info.kind === 'rateLimited' || info.kind === 'paymentRequired') &&
    info.detail !== null
  ) {
    return info.detail
      .replace(/买入价必须严格递减:\s*buy_(\d+)\s*>\s*buy_(\d+)/, '买$1价必须高于买$2价')
      .replace(/卖出价必须严格递增:\s*sell_(\d+)\s*<\s*sell_(\d+)/, '卖$1价必须低于卖$2价')
  }
  if (info.kind === 'unknown') {
    return info.detail ?? fallback
  }
  return info.title
}
