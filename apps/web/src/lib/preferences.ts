/**
 * 用户工作区偏好：启动页与 AI 计费方式。
 *
 * 唯一事实源是服务端 `user_settings`（按 user_id 隔离），
 * 前端做白名单归一：未知值/缺失时使用安全默认，绝不送去不存在的页面或非法值。
 */
export type StartupPage = 'workbench' | 'watchlist' | 'valuation' | 'tasks'

export interface StartupPageOption {
  value: StartupPage
  label: string
  path: string
  hint: string
}

export const STARTUP_SETTING_KEY = 'workspace.startupPage'

export const STARTUP_PAGES: StartupPageOption[] = [
  { value: 'workbench', label: '工作台', path: '/', hint: '提醒 / 进行中任务 / 最近成果 / 上手清单' },
  { value: 'watchlist', label: '自选与档位', path: '/watchlist', hint: 'A/H 独立标的、决策状态与买卖空间' },
  { value: 'valuation', label: 'AI 估值', path: '/valuation', hint: '选股开跑与可追溯估值结果' },
  { value: 'tasks', label: '任务中心', path: '/tasks', hint: '任务进度、详情与退款明细' },
]

export const DEFAULT_STARTUP_PAGE: StartupPage = 'workbench'

export function normalizeStartupPage(value: unknown): StartupPage {
  if (typeof value !== 'string') {
    return DEFAULT_STARTUP_PAGE
  }
  const hit = STARTUP_PAGES.find((option) => option.value === value)
  return hit === undefined ? DEFAULT_STARTUP_PAGE : hit.value
}

export function startupPath(page: StartupPage): string {
  const hit = STARTUP_PAGES.find((option) => option.value === page)
  return hit === undefined ? '/' : hit.path
}

/**
 * AI 计费与模型调用方式偏好：`SITE` = 使用站内积分，`BYOK` = 使用用户自有模型密钥（免扣积分）。
 * 保存在 `user_settings['ai.source']`，所有 AI 入口统一遵循，无需每次发起时重复选择。
 */
export type AiSourcePreference = 'SITE' | 'BYOK'

export const AI_SOURCE_SETTING_KEY = 'ai.source'

export function normalizeAiSourcePreference(value: unknown): AiSourcePreference | null {
  if (value === 'SITE' || value === 'BYOK') {
    return value
  }
  return null
}
