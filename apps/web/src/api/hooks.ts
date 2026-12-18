import { useQuery } from '@tanstack/react-query'
import type { AiProfile } from './types'
import { api } from './client'
import {
  AI_SOURCE_SETTING_KEY,
  DEFAULT_STARTUP_PAGE,
  STARTUP_SETTING_KEY,
  normalizeAiSourcePreference,
  normalizeStartupPage,
  type StartupPage,
} from '../lib/preferences'

/**
 * 当前生效的用户自有模型密钥配置（单一生效语义：保存即启用，可手动切换）。
 * 返回 null 表示用户尚未配置，任务将使用站内默认模型。
 */
export function useActiveAiProfile(): { profile: AiProfile | null; isPending: boolean } {
  const profilesQuery = useQuery({
    queryKey: ['ai-profiles'],
    queryFn: api.settings.listProfiles,
    retry: false,
  })
  const profile = (profilesQuery.data ?? []).find((item) => item.active) ?? null
  return { profile, isPending: profilesQuery.isPending }
}

/** 自由格式工作区偏好：查询失败不阻塞页面，调用方按默认值兜底。 */
export function useUserSettings() {
  return useQuery({
    queryKey: ['user-settings'],
    queryFn: api.settings.userSettings,
    retry: false,
    staleTime: 5 * 60_000,
  })
}

/**
 * 全局统一的 AI 计费与模型调用方式：
 * 1. 若用户在「账号与设置」明确选择使用站内积分（SITE），则返回 SITE；
 * 2. 若选择自有模型密钥（BYOK），需存在已生效密钥才返回 BYOK，否则安全回退 SITE；
 * 3. 若尚未设置偏好，则按原有行为：有已生效自有密钥时优先使用自有密钥，否则使用站内积分。
 */
export function useDefaultAiSource(): 'SITE' | 'BYOK' {
  const { profile } = useActiveAiProfile()
  const settingsQuery = useUserSettings()
  const preference = normalizeAiSourcePreference(settingsQuery.data?.[AI_SOURCE_SETTING_KEY])
  if (preference === 'SITE') {
    return 'SITE'
  }
  if (preference === 'BYOK') {
    return profile ? 'BYOK' : 'SITE'
  }
  return profile ? 'BYOK' : 'SITE'
}

export function useStartupPage(): {
  page: StartupPage
  isPending: boolean
  isError: boolean
} {
  const query = useUserSettings()
  return {
    page: query.data === undefined
      ? DEFAULT_STARTUP_PAGE
      : normalizeStartupPage(query.data[STARTUP_SETTING_KEY]),
    isPending: query.isPending,
    isError: query.isError,
  }
}
