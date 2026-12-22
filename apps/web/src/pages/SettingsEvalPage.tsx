import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import { useActiveAiProfile, useDefaultAiSource, useUserSettings } from '../api/hooks'
import type { AiProfile, ConnectivityTestResult, SearchProfile, SearchProviderType } from '../api/types'
import { useConfirm } from '../components/ConfirmDialog'
import ErrorState from '../components/ErrorState'
import Modal from '../components/Modal'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { formatEvalPercent } from '../components/governance/EvalPanel'
import { errorText } from '../lib/errors'
import { compactContextParts, EMPTY, formatDateTime } from '../lib/format'
import { useAuth } from '../auth/AuthContext'
import { ExampleBadge } from '../components/StatusPill'
import { stripExamplePrefix } from '../lib/demo'
import {
  AI_SOURCE_SETTING_KEY,
  STARTUP_PAGES,
  STARTUP_SETTING_KEY,
  normalizeStartupPage,
  type AiSourcePreference,
  type StartupPage,
} from '../lib/preferences'

interface SearchSubOptionConfig {
  label: string
  defaultValue: string
  options: Array<{ value: string; label: string }>
}

const SEARCH_PROVIDERS: Array<{
  type: SearchProviderType
  group: 'CN' | 'GLOBAL'
  label: string
  shortLabel: string
  defaultName: string
  defaultBase: string
  keyPlaceholder: string
  subOption?: SearchSubOptionConfig
}> = [
  {
    type: 'DEEPSEEK',
    group: 'CN',
    label: 'DeepSeek 官方搜索（推荐·国内直连）',
    shortLabel: 'DeepSeek 搜索',
    defaultName: 'deepseek-search',
    defaultBase: 'https://api.deepseek.com/v1/tools/search',
    keyPlaceholder: 'sk-...',
  },
  {
    type: 'BAIDU',
    group: 'CN',
    label: '百度千帆 AI 搜索',
    shortLabel: '百度千帆',
    defaultName: 'baidu-qianfan',
    defaultBase: 'https://qianfan.baidubce.com/v2/ai_search/web_search',
    keyPlaceholder: 'bce-v3/...',
  },
  {
    type: 'ZHIPU',
    group: 'CN',
    label: '智谱 BigModel 联网搜索',
    shortLabel: '智谱 BigModel',
    defaultName: 'zhipu-search',
    defaultBase: 'https://open.bigmodel.cn/api/paas/v4/web_search',
    keyPlaceholder: 'zhipu api key...',
    subOption: {
      label: '智谱搜索引擎版本',
      defaultValue: 'search_pro',
      options: [
        { value: 'search_pro', label: 'search_pro（高阶多引擎，推荐）' },
        { value: 'search_std', label: 'search_std（标准版）' },
        { value: 'search_pro_sogou', label: 'search_pro_sogou（搜狗）' },
        { value: 'search_pro_quark', label: 'search_pro_quark（夸克）' },
      ],
    },
  },
  {
    type: 'ALIYUN_IQS',
    group: 'CN',
    label: '阿里云 IQS 统一搜索',
    shortLabel: '阿里云 IQS',
    defaultName: 'aliyun-iqs',
    defaultBase: 'https://cloud-iqs.aliyuncs.com/search/unified',
    keyPlaceholder: '阿里云 IQS API Key...',
    subOption: {
      label: '阿里云 IQS 引擎档位',
      defaultValue: 'CNAuto',
      options: [
        { value: 'CNAuto', label: 'CNAuto（国内智能路由，推荐）' },
        { value: 'CNLiteBasic', label: 'CNLiteBasic（极速轻量版）' },
        { value: 'Generic', label: 'Generic（标准通用）' },
        { value: 'GenericAdvanced', label: 'GenericAdvanced（增强版）' },
      ],
    },
  },
  {
    type: 'BOCHA',
    group: 'CN',
    label: 'Bocha 博查（中文联网检索）',
    shortLabel: '博查 Bocha',
    defaultName: 'bocha-main',
    defaultBase: 'https://api.bochaai.com/v1/web-search',
    keyPlaceholder: 'sk-...',
  },
  {
    type: 'METASO',
    group: 'CN',
    label: '秘塔搜索 Metaso',
    shortLabel: '秘塔 Metaso',
    defaultName: 'metaso-search',
    defaultBase: 'https://metaso.cn/api/v1/search',
    keyPlaceholder: 'mk-...',
  },
  {
    type: 'TAVILY',
    group: 'GLOBAL',
    label: 'Tavily（海外·财经主题）',
    shortLabel: 'Tavily',
    defaultName: 'tavily-main',
    defaultBase: 'https://api.tavily.com/search',
    keyPlaceholder: 'tvly-...',
    subOption: {
      label: 'Tavily 搜索主题',
      defaultValue: 'finance',
      options: [
        { value: 'finance', label: 'finance（财经优先）' },
        { value: 'general', label: 'general（通用网页）' },
        { value: 'news', label: 'news（新闻资讯）' },
      ],
    },
  },
  {
    type: 'SERPER',
    group: 'GLOBAL',
    label: 'Serper（Google SERP）',
    shortLabel: 'Serper',
    defaultName: 'serper-main',
    defaultBase: 'https://google.serper.dev/search',
    keyPlaceholder: 'serper key...',
  },
  {
    type: 'BRAVE',
    group: 'GLOBAL',
    label: 'Brave Search',
    shortLabel: 'Brave',
    defaultName: 'brave-main',
    defaultBase: 'https://api.search.brave.com/res/v1/web/search',
    keyPlaceholder: 'BSA...',
  },
]

const CN_SEARCH_PROVIDERS = SEARCH_PROVIDERS.filter((item) => item.group === 'CN')
const GLOBAL_SEARCH_PROVIDERS = SEARCH_PROVIDERS.filter((item) => item.group === 'GLOBAL')

const SEARCH_PROVIDER_LABEL: Record<SearchProviderType, string> = Object.fromEntries(
  SEARCH_PROVIDERS.map((item) => [item.type, item.shortLabel]),
) as Record<SearchProviderType, string>

function findSearchProviderMeta(type: SearchProviderType) {
  return SEARCH_PROVIDERS.find((item) => item.type === type) ?? SEARCH_PROVIDERS[0]
}

function defaultSearchBase(type: SearchProviderType): string {
  return findSearchProviderMeta(type).defaultBase
}

function defaultSearchName(type: SearchProviderType): string {
  return findSearchProviderMeta(type).defaultName
}

function defaultSearchKeyPlaceholder(type: SearchProviderType): string {
  return findSearchProviderMeta(type).keyPlaceholder
}

function defaultSearchSubOption(type: SearchProviderType): string {
  return findSearchProviderMeta(type).subOption?.defaultValue ?? ''
}

function AlertSettingsCard() {
  const queryClient = useQueryClient()
  const settingsQuery = useQuery({ queryKey: ['alert-settings'], queryFn: api.alerts.settings })
  const [priceEnabled, setPriceEnabled] = useState(true)
  const [nearEnabled, setNearEnabled] = useState(true)
  const [nearPct, setNearPct] = useState('1.00')
  const [message, setMessage] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    const data = settingsQuery.data
    if (data === undefined) {
      return
    }
    setPriceEnabled(data.priceEnabled)
    setNearEnabled(data.nearTriggerEnabled)
    setNearPct(data.nearTriggerPct)
  }, [settingsQuery.data])

  const save = useMutation({
    mutationFn: () =>
      api.alerts.updateSettings({
        priceEnabled,
        nearTriggerEnabled: nearEnabled,
        nearTriggerPct: nearPct,
      }),
    onSuccess: (data) => {
      setMessage(`已保存：价格提醒${data.priceEnabled ? '开启' : '关闭'}，接近阈值 ${data.nearTriggerPct}%`)
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['alert-settings'] })
    },
    onError: (err) => {
      setMessage(null)
      setError(errorText(err, '保存提醒设置失败'))
    },
  })

  return (
    <section className="card">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h2 className="text-base font-bold text-fg">价格档位提醒</h2>
          <p className="mt-1 text-xs text-fg-muted">
            交易时段自动监测价格档位；同一档位每日最多提醒一次，调整档位后重新生效。
          </p>
        </div>
        <button type="button" className="btn-primary !text-xs" disabled={save.isPending} onClick={() => save.mutate()}>
          {save.isPending ? '保存中…' : '保存提醒设置'}
        </button>
      </div>
      <div className="mt-4 flex flex-wrap items-center gap-5 text-xs text-fg">
        <label className="flex cursor-pointer items-center gap-2">
          <input
            type="checkbox"
            className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
            checked={priceEnabled}
            onChange={(event) => setPriceEnabled(event.target.checked)}
          />
          开启价格档位提醒
        </label>
        <label className="flex cursor-pointer items-center gap-2">
          <input
            type="checkbox"
            className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
            checked={nearEnabled}
            onChange={(event) => setNearEnabled(event.target.checked)}
          />
          开启接近预警
        </label>
        <label className="flex items-center gap-2 whitespace-nowrap">
          <span className="shrink-0 whitespace-nowrap text-fg-muted">接近阈值</span>
          <input
            className="input !w-24 shrink-0"
            inputMode="decimal"
            value={nearPct}
            onChange={(event) => setNearPct(event.target.value)}
          />
          <span className="shrink-0">%</span>
        </label>
      </div>
      {message !== null && (
        <div className="mt-3 rounded-lg border border-success/30 bg-success/10 px-3 py-2 text-xs text-success">
          {message}
        </div>
      )}
      {error !== null && (
        <div className="mt-3 rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
          {error}
        </div>
      )}
    </section>
  )
}

function EditAiProfileModal({
  profile,
  onClose,
  onUpdated,
}: {
  profile: AiProfile | null
  onClose: () => void
  onUpdated: (updated: AiProfile) => void
}) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [providerName, setProviderName] = useState('')
  const [modelName, setModelName] = useState('')
  const [apiBase, setApiBase] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [thinking, setThinking] = useState(true)
  const [webSearch, setWebSearch] = useState(true)
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (profile === null) {
      return
    }
    setProviderName(profile.providerName)
    setModelName(profile.modelName)
    setApiBase(profile.apiBase)
    setApiKey('')
    setThinking(profile.thinkingEnabled)
    setWebSearch(profile.webSearchEnabled)
    setError(null)
  }, [profile])

  const update = useMutation({
    mutationFn: () => {
      if (profile === null) {
        throw new Error('profile missing')
      }
      const trimmedKey = apiKey.trim()
      return api.settings.updateProfile(profile.id, {
        providerName,
        apiBase,
        modelName,
        ...(trimmedKey !== '' ? { apiKey: trimmedKey } : {}),
        thinkingEnabled: thinking,
        webSearchEnabled: webSearch,
      })
    },
    onSuccess: (updated) => {
      setApiKey('')
      setError(null)
      toast.success(`已更新模型配置「${updated.providerName} · ${updated.modelName}」`)
      void queryClient.invalidateQueries({ queryKey: ['ai-profiles'] })
      onUpdated(updated)
      onClose()
    },
    onError: (err) => setError(errorText(err, '更新模型配置失败')),
  })

  return (
    <Modal open={profile !== null} title="编辑模型密钥配置" onClose={onClose} width="max-w-lg">
      {profile !== null && (
        <div className="space-y-4">
          <div className="rounded-xl border border-line bg-surface/60 px-3 py-2 text-xs text-fg-muted">
            当前密钥尾号：<span className="font-mono font-semibold text-ai">{profile.keyHint ?? '***'}</span>
            <span className="ml-2">（不输入新密钥将保留原密文不变）</span>
          </div>
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label">模型服务商</label>
              <input className="input" value={providerName} onChange={(e) => setProviderName(e.target.value)} />
            </div>
            <div>
              <label className="label">模型名称</label>
              <input className="input" value={modelName} onChange={(e) => setModelName(e.target.value)} />
            </div>
            <div className="md:col-span-2">
              <label className="label">接口地址</label>
              <input className="input font-mono" value={apiBase} onChange={(e) => setApiBase(e.target.value)} />
            </div>
            <div className="md:col-span-2">
              <label className="label">更换密钥（可选，留空则保持原密钥不变）</label>
              <input
                className="input font-mono"
                type="password"
                value={apiKey}
                onChange={(e) => setApiKey(e.target.value)}
                placeholder="留空则保持原密钥不变"
                autoComplete="off"
              />
            </div>
          </div>
          <div className="flex flex-wrap items-center gap-4 text-xs text-fg">
            <label className="flex cursor-pointer items-center gap-2">
              <input
                type="checkbox"
                className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
                checked={thinking}
                onChange={(e) => setThinking(e.target.checked)}
              />
              开启深度思考
            </label>
            <label className="flex cursor-pointer items-center gap-2">
              <input
                type="checkbox"
                className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
                checked={webSearch}
                onChange={(e) => setWebSearch(e.target.checked)}
              />
              开启联网检索
            </label>
          </div>
          {error !== null && (
            <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {error}
            </div>
          )}
          <div className="flex justify-end gap-2 pt-1">
            <button type="button" className="btn-ghost !text-xs" onClick={onClose}>
              取消
            </button>
            <button
              type="button"
              className="btn-primary !text-xs"
              disabled={providerName.trim() === '' || modelName.trim() === '' || update.isPending}
              onClick={() => update.mutate()}
            >
              {update.isPending ? '保存中…' : '保存修改'}
            </button>
          </div>
        </div>
      )}
    </Modal>
  )
}

function EditSearchProfileModal({
  profile,
  onClose,
  onUpdated,
}: {
  profile: SearchProfile | null
  onClose: () => void
  onUpdated: (updated: SearchProfile) => void
}) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [providerName, setProviderName] = useState('')
  const [providerType, setProviderType] = useState<SearchProviderType>('DEEPSEEK')
  const [apiBase, setApiBase] = useState('')
  const [searchTopic, setSearchTopic] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    if (profile === null) {
      return
    }
    setProviderName(profile.providerName)
    setProviderType(profile.providerType)
    setApiBase(profile.apiBase)
    setSearchTopic(profile.searchTopic ?? defaultSearchSubOption(profile.providerType))
    setApiKey('')
    setError(null)
  }, [profile])

  const handleTypeChange = (nextType: SearchProviderType) => {
    const prevDefault = defaultSearchBase(providerType)
    setProviderType(nextType)
    if (apiBase.trim() === '' || apiBase.trim() === prevDefault) {
      setApiBase(defaultSearchBase(nextType))
    }
    setSearchTopic(defaultSearchSubOption(nextType))
  }

  const subOption = findSearchProviderMeta(providerType).subOption

  const update = useMutation({
    mutationFn: () => {
      if (profile === null) {
        throw new Error('profile missing')
      }
      const trimmedKey = apiKey.trim()
      return api.settings.updateSearchProfile(profile.id, {
        providerName,
        providerType,
        apiBase,
        ...(subOption !== undefined ? { searchTopic } : {}),
        ...(trimmedKey !== '' ? { apiKey: trimmedKey } : {}),
      })
    },
    onSuccess: (updated) => {
      setApiKey('')
      setError(null)
      toast.success(`已更新搜索配置「${updated.providerName}」`)
      void queryClient.invalidateQueries({ queryKey: ['search-profiles'] })
      onUpdated(updated)
      onClose()
    },
    onError: (err) => setError(errorText(err, '更新搜索配置失败')),
  })

  return (
    <Modal open={profile !== null} title="编辑联网搜索 API 配置" onClose={onClose} width="max-w-lg">
      {profile !== null && (
        <div className="space-y-4">
          <div className="rounded-xl border border-line bg-surface/60 px-3 py-2 text-xs text-fg-muted">
            当前密钥尾号：<span className="font-mono font-semibold text-ai">{profile.keyHint ?? '***'}</span>
            <span className="ml-2">（不输入新密钥将保留原密文不变）</span>
          </div>
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label">配置名称</label>
              <input className="input" value={providerName} onChange={(e) => setProviderName(e.target.value)} />
            </div>
            <div>
              <label className="label">搜索服务类型</label>
              <select
                className="input"
                value={providerType}
                onChange={(e) => handleTypeChange(e.target.value as SearchProviderType)}
              >
                <optgroup label="中国大陆搜索服务">
                  {CN_SEARCH_PROVIDERS.map((item) => (
                    <option key={item.type} value={item.type}>
                      {item.label}
                    </option>
                  ))}
                </optgroup>
                <optgroup label="海外搜索服务">
                  {GLOBAL_SEARCH_PROVIDERS.map((item) => (
                    <option key={item.type} value={item.type}>
                      {item.label}
                    </option>
                  ))}
                </optgroup>
              </select>
            </div>
            <div className={subOption !== undefined ? '' : 'md:col-span-2'}>
              <label className="label">接口地址</label>
              <input className="input font-mono" value={apiBase} onChange={(e) => setApiBase(e.target.value)} />
            </div>
            {subOption !== undefined && (
              <div>
                <label className="label">{subOption.label}</label>
                <select className="input" value={searchTopic} onChange={(e) => setSearchTopic(e.target.value)}>
                  {subOption.options.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </select>
              </div>
            )}
            <div className="md:col-span-2">
              <label className="label">更换 API Key（可选，留空则保持原密钥不变）</label>
              <input
                className="input font-mono"
                type="password"
                value={apiKey}
                onChange={(e) => setApiKey(e.target.value)}
                placeholder="留空则保持原密钥不变"
                autoComplete="off"
              />
            </div>
          </div>
          {error !== null && (
            <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {error}
            </div>
          )}
          <div className="flex justify-end gap-2 pt-1">
            <button type="button" className="btn-ghost !text-xs" onClick={onClose}>
              取消
            </button>
            <button
              type="button"
              className="btn-primary !text-xs"
              disabled={providerName.trim() === '' || update.isPending}
              onClick={() => update.mutate()}
            >
              {update.isPending ? '保存中…' : '保存修改'}
            </button>
          </div>
        </div>
      )}
    </Modal>
  )
}

function SearchProfilesCard() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const confirm = useConfirm()

  const [providerName, setProviderName] = useState(defaultSearchName('DEEPSEEK'))
  const [providerType, setProviderType] = useState<SearchProviderType>('DEEPSEEK')
  const [apiBase, setApiBase] = useState(defaultSearchBase('DEEPSEEK'))
  const [searchTopic, setSearchTopic] = useState(defaultSearchSubOption('DEEPSEEK'))
  const [apiKey, setApiKey] = useState('')
  const [message, setMessage] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [editing, setEditing] = useState<SearchProfile | null>(null)
  const [testingId, setTestingId] = useState<number | null>(null)
  const [testResults, setTestResults] = useState<Record<number, ConnectivityTestResult>>({})
  const [draftTest, setDraftTest] = useState<ConnectivityTestResult | null>(null)
  const [draftTesting, setDraftTesting] = useState(false)

  const searchProfilesQuery = useQuery({
    queryKey: ['search-profiles'],
    queryFn: api.settings.listSearchProfiles,
  })

  const handleTypeChange = (nextType: SearchProviderType) => {
    const prevDefault = defaultSearchBase(providerType)
    const prevName = defaultSearchName(providerType)
    setProviderType(nextType)
    if (apiBase.trim() === '' || apiBase.trim() === prevDefault) {
      setApiBase(defaultSearchBase(nextType))
    }
    if (providerName.trim() === '' || providerName === prevName) {
      setProviderName(defaultSearchName(nextType))
    }
    setSearchTopic(defaultSearchSubOption(nextType))
  }

  const subOption = findSearchProviderMeta(providerType).subOption

  const saveSearchProfile = useMutation({
    mutationFn: () =>
      api.settings.saveSearchProfile({
        providerName,
        providerType,
        apiBase,
        ...(subOption !== undefined ? { searchTopic } : {}),
        apiKey,
      }),
    onSuccess: (profile) => {
      setApiKey('')
      setMessage(
        `已保存并启用搜索配置「${profile.providerName}（${SEARCH_PROVIDER_LABEL[profile.providerType] ?? profile.providerType}）」，服务端仅回显尾号 ${profile.keyHint ?? '—'}`,
      )
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['search-profiles'] })
    },
    onError: (err) => setError(errorText(err, '保存搜索 API 密钥失败')),
  })

  const activateSearchProfile = useMutation({
    mutationFn: (id: number) => api.settings.activateSearchProfile(id),
    onSuccess: (profile) => {
      setMessage(`已启用搜索配置「${profile.providerName}（${SEARCH_PROVIDER_LABEL[profile.providerType] ?? profile.providerType}）」`)
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['search-profiles'] })
    },
    onError: (err) => setError(errorText(err, '启用搜索配置失败')),
  })

  const deactivateSearchProfile = useMutation({
    mutationFn: (id: number) => api.settings.deactivateSearchProfile(id),
    onSuccess: (profile) => {
      setMessage(`已停用搜索配置「${profile.providerName}」，联网检索将回退至系统默认搜索配置`)
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['search-profiles'] })
    },
    onError: (err) => setError(errorText(err, '停用搜索配置失败')),
  })

  const deleteSearchProfile = useMutation({
    mutationFn: (id: number) => api.settings.deleteSearchProfile(id),
    onSuccess: (_data, id) => {
      if (editing?.id === id) {
        setEditing(null)
      }
      setMessage('已删除搜索 API 配置')
      setError(null)
      toast.success('已删除搜索 API 配置')
      void queryClient.invalidateQueries({ queryKey: ['search-profiles'] })
    },
    onError: (err) => setError(errorText(err, '删除搜索配置失败')),
  })

  const testSearchProfile = async (profile: SearchProfile) => {
    setTestingId(profile.id)
    try {
      const res = await api.settings.testSearchProfile(profile.id)
      setTestResults((current) => ({ ...current, [profile.id]: res }))
      if (res.ok) {
        toast.success(`「${profile.providerName}」连通成功 · ${res.latencyMs}ms`)
      } else {
        toast.error(`「${profile.providerName}」测试失败：${res.message}`)
      }
    } catch (err) {
      const msg = errorText(err, '测试失败')
      setTestResults((current) => ({
        ...current,
        [profile.id]: { ok: false, latencyMs: 0, message: msg, hits: 0, model: null },
      }))
      toast.error(msg)
    } finally {
      setTestingId((current) => (current === profile.id ? null : current))
    }
  }

  const testDraftSearchProfile = async () => {
    if (providerName.trim() === '' || apiKey.trim() === '') {
      return
    }
    setDraftTesting(true)
    setDraftTest(null)
    try {
      const res = await api.settings.testSearchProfileDraft({
        providerName,
        providerType,
        apiBase,
        ...(subOption !== undefined ? { searchTopic } : {}),
        apiKey: apiKey.trim(),
      })
      setDraftTest(res)
      if (res.ok) {
        toast.success(`连接成功 · 延迟 ${res.latencyMs}ms`)
      } else {
        toast.error(`连接失败：${res.message}`)
      }
    } catch (err) {
      const msg = errorText(err, '连接失败')
      setDraftTest({ ok: false, latencyMs: 0, message: msg, hits: 0, model: null })
      toast.error(`连接失败：${msg}`)
    } finally {
      setDraftTesting(false)
    }
  }

  const handleDelete = async (profile: SearchProfile) => {
    const ok = await confirm({
      title: `删除搜索配置「${profile.providerName}」？`,
      description: `将永久删除 ${SEARCH_PROVIDER_LABEL[profile.providerType] ?? profile.providerType} 搜索密钥（${profile.keyHint ?? '***'}）。`,
      consequences: [
        '删除后不可恢复，需重新填写 API Key 才能再次使用该搜索配置。',
        profile.active
          ? '当前配置正在生效：删除后不会自动启用其他搜索配置，将回退至系统默认搜索配置。'
          : '仅移除该条备用搜索配置，不影响当前正在使用的搜索源。',
      ],
      confirmText: '确认删除',
      danger: true,
    })
    if (ok) {
      deleteSearchProfile.mutate(profile.id)
    }
  }

  const profiles = searchProfilesQuery.data ?? []

  return (
    <section className="card space-y-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <div>
          <h2 className="text-base font-bold text-fg">联网搜索 API 管理</h2>
          <p className="mt-1 text-xs text-fg-muted">
            支持中国大陆（DeepSeek / 百度千帆 / 智谱 / 阿里云 IQS / 博查 / 秘塔）及海外（Tavily / Serper / Brave）搜索引擎密钥；未配置或全部停用时自动回退系统默认搜索。
          </p>
        </div>
        <span className="text-[11px] text-fg-muted">密钥仅在计算服务加密保管，页面仅展示脱敏尾号</span>
      </div>

      <div className="grid gap-3 md:grid-cols-2 lg:grid-cols-4">
        <div>
          <label className="label">搜索服务类型</label>
          <select
            className="input"
            value={providerType}
            onChange={(event) => handleTypeChange(event.target.value as SearchProviderType)}
          >
            <optgroup label="中国大陆搜索服务">
              {CN_SEARCH_PROVIDERS.map((item) => (
                <option key={item.type} value={item.type}>
                  {item.label}
                </option>
              ))}
            </optgroup>
            <optgroup label="海外搜索服务">
              {GLOBAL_SEARCH_PROVIDERS.map((item) => (
                <option key={item.type} value={item.type}>
                  {item.label}
                </option>
              ))}
            </optgroup>
          </select>
        </div>
        <div>
          <label className="label">配置名称</label>
          <input className="input" value={providerName} onChange={(event) => setProviderName(event.target.value)} />
        </div>
        <div className={subOption !== undefined ? '' : 'lg:col-span-2'}>
          <label className="label">接口地址</label>
          <input className="input font-mono" value={apiBase} onChange={(event) => setApiBase(event.target.value)} />
        </div>
        {subOption !== undefined && (
          <div>
            <label className="label">{subOption.label}</label>
            <select
              className="input"
              value={searchTopic}
              onChange={(event) => setSearchTopic(event.target.value)}
            >
              {subOption.options.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>
        )}
        <div className="md:col-span-2 lg:col-span-4 flex flex-wrap items-end gap-3">
          <div className="min-w-[240px] flex-1">
            <label className="label">搜索 API Key（仅提交一次，加密后不可反查明文）</label>
            <input
              className="input font-mono"
              type="password"
              value={apiKey}
              onChange={(event) => setApiKey(event.target.value)}
              placeholder={defaultSearchKeyPlaceholder(providerType)}
              autoComplete="off"
            />
          </div>
          <button
            type="button"
            className="btn-ghost !text-xs"
            disabled={providerName.trim() === '' || apiKey.trim() === '' || draftTesting}
            title={
              apiKey.trim() === ''
                ? '请先填写搜索 API Key 再测试连接'
                : providerName.trim() === ''
                  ? '请先填写配置名称'
                  : undefined
            }
            onClick={() => void testDraftSearchProfile()}
          >
            {draftTesting ? '测试中…' : '测试连接'}
          </button>
          <button
            type="button"
            className="btn-primary !text-xs"
            disabled={providerName.trim() === '' || apiKey.trim() === '' || saveSearchProfile.isPending}
            onClick={() => saveSearchProfile.mutate()}
          >
            {saveSearchProfile.isPending ? '加密保存…' : '加密保存'}
          </button>
        </div>
      </div>

      {draftTest !== null && (
        <div
          className={`rounded-lg border px-3 py-2 text-xs ${
            draftTest.ok
              ? 'border-success/30 bg-success/10 text-success'
              : 'border-danger/30 bg-danger/10 text-danger'
          }`}
        >
          {draftTest.ok ? `连接成功 · 延迟 ${draftTest.latencyMs}ms` : `连接失败：${draftTest.message}`}
        </div>
      )}
      {message !== null && (
        <div className="rounded-lg border border-success/30 bg-success/10 px-3 py-2 text-xs text-success">
          {message}
        </div>
      )}
      {error !== null && (
        <div className="rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
          {error}
        </div>
      )}

      <div className="space-y-2">
        {searchProfilesQuery.isError && (
          <ErrorState
            error={searchProfilesQuery.error}
            title="搜索 API 配置读取失败"
            onRetry={() => void searchProfilesQuery.refetch()}
            compact
          />
        )}
        {!searchProfilesQuery.isPending && !searchProfilesQuery.isError && profiles.length === 0 && (
          <div className="rounded-xl border border-dashed border-line bg-surface/40 px-4 py-3 text-xs text-fg-muted">
            尚未配置个人联网搜索密钥，当前将自动使用系统内置默认搜索配置（如有）。
          </div>
        )}
        {profiles.map((profile) => (
          <div
            key={profile.id}
            className={`flex flex-wrap items-center justify-between gap-3 rounded-xl border px-3 py-2.5 ${
              profile.active ? 'border-ai-border bg-ai-bg/60' : 'border-line bg-surface/60'
            }`}
          >
            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-2 text-sm font-medium text-fg">
                <span>{profile.providerName}</span>
                <span className="rounded-full border border-line bg-panel px-2 py-0.5 text-[10px] font-semibold text-fg-muted">
                  {SEARCH_PROVIDER_LABEL[profile.providerType] ?? profile.providerType}
                </span>
                {profile.searchTopic && (
                  <span className="rounded-full border border-line bg-panel px-2 py-0.5 text-[10px] text-fg-muted">
                    {profile.searchTopic}
                  </span>
                )}
                {profile.active && (
                  <span className="rounded-full bg-ai/15 px-2 py-0.5 text-[10px] font-semibold text-ai">
                    当前生效
                  </span>
                )}
              </div>
              <div className="mt-0.5 truncate font-mono text-[11px] text-fg-muted">{profile.apiBase}</div>
              {testResults[profile.id] !== undefined && (
                <div
                  className={`mt-1 text-[11px] ${
                    testResults[profile.id].ok ? 'text-success' : 'text-danger'
                  }`}
                >
                  {testResults[profile.id].ok
                    ? `连通 · ${testResults[profile.id].latencyMs}ms · ${testResults[profile.id].message}`
                    : `失败 · ${testResults[profile.id].message}`}
                </div>
              )}
            </div>
            <div className="flex flex-wrap items-center gap-2 text-right">
              <div className="mr-1">
                <div className="font-mono text-xs font-medium text-ai">{profile.keyHint ?? '***'}</div>
                <div className="text-[10px] text-fg-muted">密文已保存</div>
              </div>
              <button
                type="button"
                className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                disabled={testingId === profile.id}
                onClick={() => void testSearchProfile(profile)}
              >
                {testingId === profile.id ? '测试中…' : '测试连接'}
              </button>
              {profile.active ? (
                <button
                  type="button"
                  className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                  disabled={deactivateSearchProfile.isPending}
                  onClick={() => deactivateSearchProfile.mutate(profile.id)}
                >
                  停用
                </button>
              ) : (
                <button
                  type="button"
                  className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                  disabled={activateSearchProfile.isPending}
                  onClick={() => activateSearchProfile.mutate(profile.id)}
                >
                  设为生效
                </button>
              )}
              <button
                type="button"
                className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                onClick={() => setEditing(profile)}
              >
                编辑
              </button>
              <button
                type="button"
                className="btn-danger shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                disabled={deleteSearchProfile.isPending}
                onClick={() => void handleDelete(profile)}
              >
                删除
              </button>
            </div>
          </div>
        ))}
      </div>

      <EditSearchProfileModal
        profile={editing}
        onClose={() => setEditing(null)}
        onUpdated={(updated) => setMessage(`已更新搜索配置「${updated.providerName}」`)}
      />
    </section>
  )
}

const LLM_PROVIDERS = [
  { id: 'deepseek', label: 'DeepSeek', apiBase: 'https://api.deepseek.com/v1', model: 'deepseek-chat' },
  { id: 'qwen', label: '通义千问 (DashScope)', apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
  { id: 'zhipu', label: '智谱清言 (GLM)', apiBase: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-plus' },
  { id: 'moonshot', label: '月之暗面 (Kimi)', apiBase: 'https://api.moonshot.cn/v1', model: 'moonshot-v1-32k' },
  { id: 'siliconflow', label: '硅基流动 (SiliconFlow)', apiBase: 'https://api.siliconflow.cn/v1', model: 'deepseek-ai/DeepSeek-V3' },
  { id: 'openai', label: 'OpenAI', apiBase: 'https://api.openai.com/v1', model: 'gpt-4o-mini' },
  { id: 'openrouter', label: 'OpenRouter', apiBase: 'https://openrouter.ai/api/v1', model: 'openai/gpt-4o-mini' },
  { id: 'custom', label: '自定义 OpenAI 兼容接口', apiBase: '', model: '' },
] as const

const LEDGER_ACTION_LABELS: Record<string, { label: string; tone: string }> = {
  WEEKLY_GRANT: { label: '周期发放', tone: 'bg-ok/15 text-ok' },
  PERIOD_RESET: { label: '周期重置', tone: 'bg-info/15 text-info' },
  BATCH_CHARGE: { label: '投研扣费', tone: 'bg-surface text-fg-muted' },
  ITEM_REFUND: { label: '任务退款', tone: 'bg-ok/15 text-ok' },
  JOB_CHARGE: { label: '专项扣费', tone: 'bg-surface text-fg-muted' },
  JOB_REFUND: { label: '专项退款', tone: 'bg-ok/15 text-ok' },
  ADMIN_ADJUST: { label: '额度调整', tone: 'bg-warn/15 text-warn' },
}

export default function SettingsEvalPage() {
  const { user } = useAuth()
  const isAdmin = user?.role === 'ADMIN'
  const queryClient = useQueryClient()
  const toast = useToast()
  const confirm = useConfirm()
  const [llmPreset, setLlmPreset] = useState<string>('deepseek')
  const [providerName, setProviderName] = useState('deepseek')
  const [apiBase, setApiBase] = useState('https://api.deepseek.com/v1')
  const [modelName, setModelName] = useState('deepseek-chat')
  const [apiKey, setApiKey] = useState('')
  const [thinking, setThinking] = useState(true)
  const [webSearch, setWebSearch] = useState(true)
  const [message, setMessage] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [editingProfile, setEditingProfile] = useState<AiProfile | null>(null)
  const [testingProfileId, setTestingProfileId] = useState<number | null>(null)
  const [profileTestResults, setProfileTestResults] = useState<Record<number, ConnectivityTestResult>>({})
  const [draftProfileTest, setDraftProfileTest] = useState<ConnectivityTestResult | null>(null)
  const [draftProfileTesting, setDraftProfileTesting] = useState(false)

  const pointsQuery = useQuery({ queryKey: ['points'], queryFn: api.points.summary })
  const limitsQuery = useQuery({ queryKey: ['system-limits'], queryFn: api.system.limits, staleTime: 5 * 60_000 })
  const ledgerQuery = useQuery({ queryKey: ['points-ledger'], queryFn: () => api.points.ledger(50) })
  const profilesQuery = useQuery({ queryKey: ['ai-profiles'], queryFn: api.settings.listProfiles })
  const evalQuery = useQuery({
    queryKey: ['eval-runs'],
    queryFn: api.eval.runs,
    enabled: isAdmin,
    retry: false,
  })

  const saveProfile = useMutation({
    mutationFn: () =>
      api.settings.saveProfile({
        providerName,
        apiBase,
        modelName,
        apiKey,
        thinkingEnabled: thinking,
        webSearchEnabled: webSearch,
      }),
    onSuccess: (profile) => {
      setApiKey('')
      setMessage(`已保存并启用 ${profile.providerName} · ${profile.modelName}，服务端仅回显脱敏尾号 ${profile.keyHint ?? '—'}`)
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['ai-profiles'] })
    },
    onError: (err) => setError(errorText(err, '保存密钥失败')),
  })

  const activateProfile = useMutation({
    mutationFn: (name: string) => api.settings.activateProfile(name),
    onSuccess: (profile) => {
      setMessage(`已切换到 ${profile.providerName} · ${profile.modelName}`)
      setError(null)
      void queryClient.invalidateQueries({ queryKey: ['ai-profiles'] })
    },
    onError: (err) => setError(errorText(err, '切换失败')),
  })

  const deleteProfile = useMutation({
    mutationFn: (id: number) => api.settings.deleteProfile(id),
    onSuccess: (_data, id) => {
      if (editingProfile?.id === id) {
        setEditingProfile(null)
      }
      setMessage('已删除模型密钥配置')
      setError(null)
      toast.success('已删除模型密钥配置')
      void queryClient.invalidateQueries({ queryKey: ['ai-profiles'] })
    },
    onError: (err) => setError(errorText(err, '删除密钥失败')),
  })

  const testAiProfile = async (profile: AiProfile) => {
    setTestingProfileId(profile.id)
    try {
      const res = await api.settings.testProfile(profile.id)
      setProfileTestResults((current) => ({ ...current, [profile.id]: res }))
      if (res.ok) {
        toast.success(`「${profile.providerName}」连通成功 · ${res.latencyMs}ms`)
      } else {
        toast.error(`「${profile.providerName}」测试失败：${res.message}`)
      }
    } catch (err) {
      const msg = errorText(err, '测试失败')
      setProfileTestResults((current) => ({
        ...current,
        [profile.id]: { ok: false, latencyMs: 0, message: msg, hits: null, model: profile.modelName },
      }))
      toast.error(msg)
    } finally {
      setTestingProfileId((current) => (current === profile.id ? null : current))
    }
  }

  const testDraftAiProfile = async () => {
    if (providerName.trim() === '' || modelName.trim() === '' || apiKey.trim() === '') {
      return
    }
    setDraftProfileTesting(true)
    setDraftProfileTest(null)
    try {
      const res = await api.settings.testProfileDraft({
        providerName,
        apiBase,
        modelName,
        apiKey: apiKey.trim(),
        thinkingEnabled: thinking,
        webSearchEnabled: webSearch,
      })
      setDraftProfileTest(res)
      if (res.ok) {
        toast.success(`连接成功 · 延迟 ${res.latencyMs}ms`)
      } else {
        toast.error(`连接失败：${res.message}`)
      }
    } catch (err) {
      const msg = errorText(err, '连接失败')
      setDraftProfileTest({ ok: false, latencyMs: 0, message: msg, hits: null, model: modelName })
      toast.error(`连接失败：${msg}`)
    } finally {
      setDraftProfileTesting(false)
    }
  }

  const handleDeleteProfile = async (profile: AiProfile) => {
    const ok = await confirm({
      title: `删除模型密钥「${profile.providerName} · ${profile.modelName}」？`,
      description: `将永久移除该模型配置与已加密密钥（${profile.keyHint ?? '***'}）。`,
      consequences: [
        '删除后不可恢复，如需再次使用必须重新提交 API Key。',
        profile.active
          ? '当前配置正在生效：删除后不会自动启用其他配置，后续任务将自动回退使用站内积分（需先手动启用其他配置才能恢复自有模型）。'
          : '仅移除该条备用配置，不影响当前正在生效的模型。',
      ],
      confirmText: '确认删除',
      danger: true,
    })
    if (ok) {
      deleteProfile.mutate(profile.id)
    }
  }

  const points = pointsQuery.data
  const latestEval = evalQuery.data?.[0] ?? null
  const savedProfiles = profilesQuery.data ?? []

  const { profile: activeProfile } = useActiveAiProfile()
  const activeAiSource = useDefaultAiSource()
  const userSettingsQuery = useUserSettings()
  const startupPage = normalizeStartupPage(userSettingsQuery.data?.[STARTUP_SETTING_KEY])
  const saveAiSource = useMutation({
    mutationFn: (source: AiSourcePreference) => api.settings.saveUserSettings({ [AI_SOURCE_SETTING_KEY]: source }),
    onSuccess: (data, source) => {
      queryClient.setQueryData(['user-settings'], data)
      toast.success(source === 'BYOK' ? '全局计费已切换为：自有模型密钥（免扣积分）' : '全局计费已切换为：站内积分')
    },
    onError: (err) => toast.error(errorText(err, '保存计费方式失败')),
  })
  const saveStartupPage = useMutation({
    mutationFn: (page: StartupPage) => api.settings.saveUserSettings({ [STARTUP_SETTING_KEY]: page }),
    onSuccess: (data) => {
      queryClient.setQueryData(['user-settings'], data)
      toast.success('启动页偏好已保存')
    },
    onError: (err) => toast.error(errorText(err, '保存启动页偏好失败')),
  })

  const pointsPct =
    points && points.weeklyLimit > 0 ? Math.min(100, Math.max(0, Math.round((points.balance / points.weeklyLimit) * 100))) : null

  return (
    <div className="space-y-6">
      <PageHeader
        title="账号与设置"
        subtitle="统一配置 AI 计费与模型调用方式、7 天滚动积分额度、个人模型与搜索 API 密钥管理、价格档位提醒与启动页偏好。"
        actions={
          isAdmin ? (
            <Link to="/security?tab=eval" className="btn-ghost !text-xs">
              系统治理与质量评测 →
            </Link>
          ) : undefined
        }
      />

      {(pointsQuery.isError || ledgerQuery.isError) && (
        <ErrorState
          error={pointsQuery.error ?? ledgerQuery.error}
          title="积分账户读取失败"
          onRetry={() => {
            void pointsQuery.refetch()
            void ledgerQuery.refetch()
          }}
          compact
        />
      )}

      <section className="card space-y-3">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div>
            <h2 className="text-base font-bold text-fg">AI 计费与模型调用方式</h2>
            <p className="mt-1 text-xs text-fg-muted">
              全局生效：估值、深度研报、持仓体检与问段永平均统一遵循此处设置，无需每次发起任务时重复选择。
            </p>
          </div>
          {saveAiSource.isPending && <span className="text-[11px] text-fg-muted">保存中…</span>}
        </div>
        <div className="grid gap-3 md:grid-cols-2">
          <button
            type="button"
            aria-pressed={activeAiSource === 'SITE'}
            disabled={saveAiSource.isPending || userSettingsQuery.isPending}
            onClick={() => saveAiSource.mutate('SITE')}
            className={`rounded-xl border px-4 py-3 text-left transition disabled:opacity-60 ${
              activeAiSource === 'SITE'
                ? 'border-ai-border bg-ai-bg/60'
                : 'border-line bg-surface/60 hover:border-ai-border'
            }`}
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-sm font-semibold text-fg">使用站内积分</span>
              {activeAiSource === 'SITE' && <span className="pill bg-ai/15 text-ai">当前使用</span>}
            </div>
            <p className="mt-1 text-xs leading-relaxed text-fg-muted">
              使用平台内置模型，按次消耗 7 天免费积分，任务失败自动全额退回。
            </p>
          </button>

          <button
            type="button"
            aria-pressed={activeAiSource === 'BYOK'}
            disabled={activeProfile === null || saveAiSource.isPending || userSettingsQuery.isPending}
            onClick={() => saveAiSource.mutate('BYOK')}
            className={`rounded-xl border px-4 py-3 text-left transition disabled:cursor-not-allowed disabled:opacity-55 ${
              activeAiSource === 'BYOK'
                ? 'border-ai-border bg-ai-bg/60'
                : 'border-line bg-surface/60 hover:border-ai-border'
            }`}
          >
            <div className="flex items-center justify-between gap-2">
              <span className="text-sm font-semibold text-fg">使用自有模型密钥（免扣积分）</span>
              {activeAiSource === 'BYOK' ? (
                <span className="pill bg-down/15 text-down">当前使用</span>
              ) : activeProfile === null ? (
                <span className="pill bg-surface text-fg-muted">
                  {savedProfiles.length > 0 ? '需先启用下方配置' : '需先在下方配置'}
                </span>
              ) : null}
            </div>
            <p className="mt-1 text-xs leading-relaxed text-fg-muted">
              {activeProfile === null
                ? savedProfiles.length > 0
                  ? '您已保存模型配置，但当前无生效项。请在下方点击任意一条配置的「设为生效」即可恢复免扣积分。'
                  : '请先在下方填写并保存您自己的模型接口密钥，启用后即可全程免扣站内积分。'
                : `调用下方已启用的「${activeProfile.providerName} · ${activeProfile.modelName}」，不消耗站内积分。`}
            </p>
          </button>
        </div>
      </section>

      <div className="grid gap-6 xl:grid-cols-3">
        <section className="card flex flex-col justify-between">
          <div>
            <div className="text-xs font-medium uppercase tracking-wider text-fg-muted">当前可用积分</div>
            <div className="num mt-2 text-4xl font-black text-fg">{points?.balance ?? EMPTY}</div>
            {pointsPct !== null && (
              <div className="mt-3">
                <div className="h-2 overflow-hidden rounded-full bg-surface">
                  <div className="h-full rounded-full bg-info transition-all" style={{ width: `${pointsPct}%` }} />
                </div>
                <div className="num mt-1.5 flex justify-between text-[11px] text-fg-muted">
                  <span>剩余 {pointsPct}%</span>
                  <span>上限 {points?.weeklyLimit ?? EMPTY}</span>
                </div>
              </div>
            )}
          </div>
          <div className="mt-4 space-y-2 rounded-xl border border-line bg-surface/60 px-3 py-2.5 text-[11px]">
            <div className="font-semibold text-fg">功能积分单价表</div>
            <div className="grid grid-cols-2 gap-x-3 gap-y-1 text-fg-muted">
              <span>AI 估值（快/全）</span>
              <span className="num text-right text-fg">{limitsQuery.data?.valuationUnitPoints ?? 1} 积分/只</span>
              <span>深度研报</span>
              <span className="num text-right text-fg">{limitsQuery.data?.researchUnitPoints ?? 1} 积分/份</span>
              <span>问段永平</span>
              <span className="num text-right text-fg">{limitsQuery.data?.askDypPoints ?? 1} 积分/轮</span>
              <span>持仓体检</span>
              <span className="num text-right text-fg">{limitsQuery.data?.holdingHealthPoints ?? 2} 积分/次</span>
              <span>自选资讯/发现</span>
              <span className="text-right text-ok">免费</span>
              <span>自有密钥 (BYOK)</span>
              <span className="text-right text-ok">0 积分</span>
            </div>
          </div>
          <div className="mt-3 rounded-xl border border-line bg-surface/60 px-3 py-2 text-[11px] text-fg-muted">
            <div>
              7 天周期：{points?.periodStart?.slice(0, 10) ?? EMPTY} ~ {points?.periodEnd?.slice(0, 10) ?? EMPTY}
            </div>
            <div className="mt-0.5">
              周期结束后次日重置恢复至 {points?.weeklyLimit ?? 200} 积分，不跨周期累加；任务失败或取消自动退回，退款后不超过周期上限。
            </div>
          </div>
        </section>

        <section className="card xl:col-span-2">
          <div className="mb-3 flex flex-wrap items-baseline justify-between gap-2">
            <h2 className="text-base font-bold text-fg">自有模型密钥管理</h2>
            <span className="text-[11px] text-fg-muted">密钥仅在计算服务加密保管，页面仅展示脱敏尾号，不会泄露明文</span>
          </div>
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label">常用服务商预设</label>
              <select
                className="input"
                value={llmPreset}
                onChange={(event) => {
                  const id = event.target.value
                  setLlmPreset(id)
                  const preset = LLM_PROVIDERS.find((item) => item.id === id)
                  if (preset && preset.id !== 'custom') {
                    setProviderName(preset.id)
                    setApiBase(preset.apiBase)
                    setModelName(preset.model)
                  }
                }}
              >
                {LLM_PROVIDERS.map((preset) => (
                  <option key={preset.id} value={preset.id}>
                    {preset.label}
                  </option>
                ))}
              </select>
            </div>
            <div>
              <label className="label">服务商标识</label>
              <input className="input" value={providerName} onChange={(event) => setProviderName(event.target.value)} placeholder="如 deepseek" />
            </div>
            <div>
              <label className="label">模型名称</label>
              <input className="input" value={modelName} onChange={(event) => setModelName(event.target.value)} placeholder="如 deepseek-chat" />
            </div>
            <div>
              <label className="label">接口地址</label>
              <input className="input font-mono" value={apiBase} onChange={(event) => setApiBase(event.target.value)} placeholder="https://api.deepseek.com/v1" />
            </div>
            <div className="md:col-span-2">
              <label className="label">密钥（仅提交一次，加密后不可反查明文）</label>
              <input
                className="input font-mono"
                type="password"
                value={apiKey}
                onChange={(event) => setApiKey(event.target.value)}
                placeholder="sk-..."
                autoComplete="off"
              />
            </div>
          </div>
          <div className="mt-3 flex flex-wrap items-center gap-4 text-xs text-fg-muted">
            <label className="flex cursor-pointer items-center gap-2 text-fg">
              <input
                type="checkbox"
                className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
                checked={thinking}
                onChange={(event) => setThinking(event.target.checked)}
              />
              开启深度思考
            </label>
            <label className="flex cursor-pointer items-center gap-2 text-fg">
              <input
                type="checkbox"
                className="h-4 w-4 accent-[rgb(var(--sb-ai))]"
                checked={webSearch}
                onChange={(event) => setWebSearch(event.target.checked)}
              />
              开启联网检索
            </label>
            <span className="text-[11px] text-fg-muted">可先测试连接再保存；保存后也可在下方列表随时复测</span>
            <button
              type="button"
              className="btn-ghost ml-auto !text-xs"
              disabled={
                providerName.trim() === '' ||
                modelName.trim() === '' ||
                apiKey.trim() === '' ||
                draftProfileTesting
              }
              title={
                apiKey.trim() === ''
                  ? '请先填写 API Key 再测试连接'
                  : providerName.trim() === '' || modelName.trim() === ''
                    ? '请先填写服务商标识与模型名称'
                    : undefined
              }
              onClick={() => void testDraftAiProfile()}
            >
              {draftProfileTesting ? '测试中…' : '测试连接'}
            </button>
            <button
              type="button"
              className="btn-primary !text-xs"
              disabled={apiKey.trim() === '' || saveProfile.isPending}
              onClick={() => saveProfile.mutate()}
            >
              {saveProfile.isPending ? '加密保存…' : '加密保存'}
            </button>
          </div>
          {draftProfileTest !== null && (
            <div
              className={`mt-3 rounded-lg border px-3 py-2 text-xs ${
                draftProfileTest.ok
                  ? 'border-success/30 bg-success/10 text-success'
                  : 'border-danger/30 bg-danger/10 text-danger'
              }`}
            >
              {draftProfileTest.ok
                ? `连接成功 · 延迟 ${draftProfileTest.latencyMs}ms`
                : `连接失败：${draftProfileTest.message}`}
            </div>
          )}
          {message !== null && (
            <div className="mt-3 rounded-lg border border-success/30 bg-success/10 px-3 py-2 text-xs text-success">
              {message}
            </div>
          )}
          {error !== null && (
            <div className="mt-3 rounded-lg border border-danger/30 bg-danger/10 px-3 py-2 text-xs text-danger">
              {error}
            </div>
          )}
          <div className="mt-4 space-y-2">
            {profilesQuery.isError && (
              <ErrorState
                error={profilesQuery.error}
                title="自有模型配置读取失败"
                onRetry={() => void profilesQuery.refetch()}
                compact
              />
            )}
            {!profilesQuery.isPending && !profilesQuery.isError && savedProfiles.length === 0 && (
              <div className="rounded-xl border border-dashed border-line bg-surface/40 px-4 py-3 text-xs text-fg-muted">
                尚未保存个人模型密钥。填写上方表单后即可加密保存，支持随时切换、编辑或删除。
              </div>
            )}
            {savedProfiles.map((profile) => (
              <div
                key={profile.id}
                className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3 py-2 ${
                  profile.active ? 'border-ai-border bg-ai-bg/60' : 'border-line bg-surface/60'
                }`}
              >
                <div className="min-w-0 flex-1">
                  <div className="flex flex-wrap items-center gap-1.5 text-sm font-medium text-fg">
                    <span>
                      {profile.providerName} · {profile.modelName}
                    </span>
                    {profile.active && (
                      <span className="rounded-full bg-ai/15 px-2 py-0.5 text-[10px] font-semibold text-ai">
                        当前生效
                      </span>
                    )}
                    {profile.thinkingEnabled && (
                      <span className="rounded-full border border-line bg-panel px-2 py-0.5 text-[10px] text-fg-muted">
                        深度思考
                      </span>
                    )}
                    {profile.webSearchEnabled && (
                      <span className="rounded-full border border-line bg-panel px-2 py-0.5 text-[10px] text-fg-muted">
                        联网检索
                      </span>
                    )}
                  </div>
                  <div className="truncate text-[11px] text-fg-muted">{profile.apiBase}</div>
                  {profileTestResults[profile.id] !== undefined && (
                    <div
                      className={`mt-1 text-[11px] ${
                        profileTestResults[profile.id].ok ? 'text-success' : 'text-danger'
                      }`}
                    >
                      {profileTestResults[profile.id].ok
                        ? `连通 · ${profileTestResults[profile.id].latencyMs}ms · ${profileTestResults[profile.id].model ?? profile.modelName}`
                        : `失败 · ${profileTestResults[profile.id].message}`}
                    </div>
                  )}
                </div>
                <div className="flex flex-wrap items-center gap-2 text-right">
                  <div className="mr-1">
                    <div className="font-mono text-xs font-medium text-ai">{profile.keyHint ?? '***'}</div>
                    <div className="text-[10px] text-fg-muted">密文已保存</div>
                  </div>
                  <button
                    type="button"
                    className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                    disabled={testingProfileId === profile.id}
                    onClick={() => void testAiProfile(profile)}
                  >
                    {testingProfileId === profile.id ? '测试中…' : '测试连接'}
                  </button>
                  {!profile.active && (
                    <button
                      type="button"
                      className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                      disabled={activateProfile.isPending}
                      onClick={() => activateProfile.mutate(profile.providerName)}
                    >
                      设为生效
                    </button>
                  )}
                  <button
                    type="button"
                    className="btn-ghost shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                    onClick={() => setEditingProfile(profile)}
                  >
                    编辑
                  </button>
                  <button
                    type="button"
                    className="btn-danger shrink-0 !min-h-[30px] !px-2.5 !py-1 !text-xs"
                    disabled={deleteProfile.isPending}
                    onClick={() => void handleDeleteProfile(profile)}
                  >
                    删除
                  </button>
                </div>
              </div>
            ))}
          </div>
        </section>
      </div>

      <EditAiProfileModal
        profile={editingProfile}
        onClose={() => setEditingProfile(null)}
        onUpdated={(updated) => setMessage(`已更新模型配置「${updated.providerName} · ${updated.modelName}」`)}
      />

      <SearchProfilesCard />

      <section className="card">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div>
            <h2 className="text-base font-bold text-fg">启动页偏好</h2>
            <p className="mt-1 text-[11px] leading-relaxed text-fg-muted">
              登录成功与访问首页（/）时自动打开该页面，默认工作台。设置保存在云端，切换设备同样生效。
            </p>
          </div>
          {saveStartupPage.isPending && <span className="text-[11px] text-fg-muted">保存中…</span>}
        </div>
        <div className="mt-3 grid gap-2 sm:grid-cols-2 xl:grid-cols-4">
          {STARTUP_PAGES.map((option) => {
            const active = startupPage === option.value
            return (
              <button
                key={option.value}
                type="button"
                aria-pressed={active}
                disabled={saveStartupPage.isPending || userSettingsQuery.isPending}
                onClick={() => saveStartupPage.mutate(option.value)}
                className={`rounded-xl border px-3 py-2 text-left transition disabled:opacity-70 ${
                  active ? 'border-ai-border bg-ai-bg/60' : 'border-line bg-surface/60 hover:border-ai-border'
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="text-sm font-semibold text-fg">{option.label}</span>
                  {active && <span className="pill bg-ai/15 text-ai">当前</span>}
                </div>
                <div className="mt-1 text-[10px] leading-relaxed text-fg-muted">{option.hint}</div>
              </button>
            )
          })}
        </div>
        {userSettingsQuery.isError && (
          <ErrorState
            error={userSettingsQuery.error}
            title="启动页偏好读取失败"
            onRetry={() => void userSettingsQuery.refetch()}
            compact
            className="mt-3"
          />
        )}
      </section>

      <AlertSettingsCard />

      {isAdmin && (
        <section className="card flex flex-wrap items-center justify-between gap-4">
          <div className="min-w-0 flex-1">
            <div className="flex flex-wrap items-center gap-2">
              <h2 className="text-base font-bold text-fg">离线质量评测基准（管理员治理专区）</h2>
              {latestEval !== null && (
                <span className="num pill bg-info/15 text-info">最新基线 #{latestEval.id}</span>
              )}
            </div>
            <p className="mt-1 text-xs text-fg-muted">
              30 股离线质量评测与安全防护演练已统一收口至「系统治理与评测」专区，便于集中验真与对比。
            </p>
            {latestEval !== null && (
              <div className="mt-2 flex flex-wrap gap-2 text-xs">
                <span className="num rounded-lg border border-line bg-surface px-2.5 py-1 text-fg">
                  成功率 {formatEvalPercent(latestEval.successRate)}
                </span>
                <span className="num rounded-lg border border-line bg-surface px-2.5 py-1 text-fg">
                  拒答 {formatEvalPercent(latestEval.refusalAccuracy)}
                </span>
                <span className="num rounded-lg border border-line bg-surface px-2.5 py-1 text-fg">
                  校验 {formatEvalPercent(latestEval.contractPassRate)}
                </span>
                <span className="num rounded-lg border border-line bg-surface px-2.5 py-1 text-fg">
                  引用 {formatEvalPercent(latestEval.avgGroundingScore)}
                </span>
              </div>
            )}
          </div>
          <Link to="/security?tab=eval" className="btn-primary shrink-0 !text-xs">
            打开质量评测面板 →
          </Link>
        </section>
      )}

      <section id="points-ledger" className="card scroll-mt-24 space-y-3">
        <h2 className="text-base font-bold text-fg">积分流水</h2>
        <div className="overflow-x-auto rounded-xl border border-line">
          <table className="w-full min-w-[600px] text-center text-sm">
            <thead className="border-b border-line bg-surface text-[11px] uppercase tracking-wider text-fg-muted">
              <tr>
                <th className="px-3 py-2.5 text-center">时间</th>
                <th className="px-3 py-2.5 text-center">动作</th>
                <th className="px-3 py-2.5 text-center">变动</th>
                <th className="px-3 py-2.5 text-center">余额</th>
                <th className="px-3 py-2.5 text-left">说明</th>
              </tr>
            </thead>
            <tbody>
              {(ledgerQuery.data ?? []).map((entry) => {
                const actionMeta = LEDGER_ACTION_LABELS[entry.action] ?? { label: entry.action, tone: 'bg-surface text-fg-muted' }
                const detailParts = stripExamplePrefix(entry.detail)
                const contextParts = compactContextParts([entry.feature, entry.stockName, entry.contextTitle])
                const legacyTaskRef =
                  (entry.action === 'BATCH_CHARGE' || entry.action === 'JOB_CHARGE') &&
                  entry.refId != null &&
                  entry.refId.length >= 8 &&
                  !detailParts.text.includes('问段永平')
                const taskId = entry.taskId ?? (legacyTaskRef ? entry.refId : null)
                const conversationHref =
                  entry.conversationId != null
                    ? `/research/ask?conversationId=${entry.conversationId}${
                        entry.market != null ? `&market=${encodeURIComponent(entry.market)}` : ''
                      }${entry.secid != null ? `&secid=${encodeURIComponent(entry.secid)}` : ''}`
                    : null
                const hasAssociation =
                  conversationHref !== null || taskId !== null || contextParts.length > 0
                const taskIdValue = taskId ?? null
                return (
                  <tr key={entry.id} className="table-row">
                    <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg-muted">
                      {formatDateTime(entry.createdAt)}
                    </td>
                    <td className="px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs">
                      <span className={`pill ${actionMeta.tone}`}>{actionMeta.label}</span>
                    </td>
                    <td
                      className={`num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs font-semibold ${
                        entry.changePoints >= 0 ? 'text-success' : 'text-danger'
                      }`}
                    >
                      {entry.changePoints >= 0 ? '+' : ''}
                      {entry.changePoints}
                    </td>
                    <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg">
                      {entry.balanceAfter}
                    </td>
                    <td className="px-3 py-2.5 text-left align-middle text-xs text-fg-muted">
                      <div className="flex flex-wrap items-center gap-1.5">
                        {detailParts.isExample && <ExampleBadge />}
                        <span>{detailParts.text}</span>
                        {conversationHref !== null && (
                          <Link
                            to={conversationHref}
                            className="shrink-0 text-[11px] font-medium text-ai hover:underline"
                          >
                            查看会话
                          </Link>
                        )}
                        {conversationHref === null && taskIdValue !== null && (
                          <Link
                            to={`/tasks?taskId=${encodeURIComponent(taskIdValue)}`}
                            className="shrink-0 text-[11px] font-medium text-ai hover:underline"
                          >
                            查看任务
                          </Link>
                        )}
                        {!hasAssociation && (
                          <span className="shrink-0 rounded border border-line bg-surface px-1.5 py-0.5 text-[10px] text-fg-muted">
                            历史记录
                          </span>
                        )}
                      </div>
                      {contextParts.length > 0 && (
                        <div className="mt-0.5 text-[11px] text-fg-muted">
                          {contextParts.join(' · ')}
                          {entry.conversationId != null ? ` · 会话 #${entry.conversationId}` : ''}
                        </div>
                      )}
                    </td>
                  </tr>
                )
              })}
              {(ledgerQuery.data ?? []).length === 0 && (
                <tr>
                  <td colSpan={5} className="py-8 text-center text-xs text-fg-muted">
                    暂无流水
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  )
}
