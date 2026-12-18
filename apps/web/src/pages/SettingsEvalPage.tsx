import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { api } from '../api/client'
import { useActiveAiProfile, useDefaultAiSource, useUserSettings } from '../api/hooks'
import ErrorState from '../components/ErrorState'
import PageHeader from '../components/PageHeader'
import { useToast } from '../components/Toast'
import { formatEvalPercent } from '../components/governance/EvalPanel'
import { errorText } from '../lib/errors'
import { EMPTY, formatDateTime } from '../lib/format'
import {
  AI_SOURCE_SETTING_KEY,
  STARTUP_PAGES,
  STARTUP_SETTING_KEY,
  normalizeStartupPage,
  type AiSourcePreference,
  type StartupPage,
} from '../lib/preferences'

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
            60s 分布式扫描 · 同一档位每日最多一次 · 首次建立状态不补发历史 · 改档自动重置状态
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
        <label className="flex items-center gap-2">
          <span className="text-fg-muted">接近阈值</span>
          <input
            className="input w-24"
            inputMode="decimal"
            value={nearPct}
            onChange={(event) => setNearPct(event.target.value)}
          />
          <span>%</span>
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

export default function SettingsEvalPage() {
  const queryClient = useQueryClient()
  const toast = useToast()
  const [providerName, setProviderName] = useState('deepseek')
  const [apiBase, setApiBase] = useState('https://api.deepseek.com/v1')
  const [modelName, setModelName] = useState('deepseek-chat')
  const [apiKey, setApiKey] = useState('')
  const [thinking, setThinking] = useState(true)
  const [webSearch, setWebSearch] = useState(true)
  const [message, setMessage] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)

  const pointsQuery = useQuery({ queryKey: ['points'], queryFn: api.points.summary })
  const ledgerQuery = useQuery({ queryKey: ['points-ledger'], queryFn: () => api.points.ledger(50) })
  const profilesQuery = useQuery({ queryKey: ['ai-profiles'], queryFn: api.settings.listProfiles })
  const evalQuery = useQuery({
    queryKey: ['eval-runs'],
    queryFn: api.eval.runs,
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

  const points = pointsQuery.data
  const latestEval = evalQuery.data?.[0] ?? null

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
        subtitle="统一配置 AI 计费与模型调用方式、7 天滚动积分额度、个人密钥加密保存、价格档位提醒与启动页偏好。"
        actions={
          <Link to="/security?tab=eval" className="btn-ghost !text-xs">
            系统治理与质量评测 →
          </Link>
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
                <span className="pill bg-surface text-fg-muted">需先在下方配置</span>
              ) : null}
            </div>
            <p className="mt-1 text-xs leading-relaxed text-fg-muted">
              {activeProfile === null
                ? '请先在下方填写并保存您自己的模型接口密钥，启用后即可全程免扣站内积分。'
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
          <div className="mt-4 rounded-xl border border-line bg-surface/60 px-3 py-2 text-[11px] text-fg-muted">
            <div>
              7 天周期：{points?.periodStart?.slice(0, 10) ?? EMPTY} ~ {points?.periodEnd?.slice(0, 10) ?? EMPTY}
            </div>
            <div className="mt-0.5">失败子任务按单价自动退回（自有密钥模式不扣费也不涉及退款）。</div>
          </div>
        </section>

        <section className="card xl:col-span-2">
          <div className="mb-3 flex flex-wrap items-baseline justify-between gap-2">
            <h2 className="text-base font-bold text-fg">自有模型密钥管理</h2>
            <span className="text-[11px] text-fg-muted">密钥仅在计算服务加密保管，页面仅展示脱敏尾号，不会泄露明文</span>
          </div>
          <div className="grid gap-3 md:grid-cols-2">
            <div>
              <label className="label">模型服务商</label>
              <input className="input" value={providerName} onChange={(event) => setProviderName(event.target.value)} />
            </div>
            <div>
              <label className="label">模型名称</label>
              <input className="input" value={modelName} onChange={(event) => setModelName(event.target.value)} />
            </div>
            <div className="md:col-span-2">
              <label className="label">接口地址</label>
              <input className="input font-mono" value={apiBase} onChange={(event) => setApiBase(event.target.value)} />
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
            <button
              type="button"
              className="btn-primary ml-auto !text-xs"
              disabled={apiKey.trim() === '' || saveProfile.isPending}
              onClick={() => saveProfile.mutate()}
            >
              {saveProfile.isPending ? '加密保存…' : '加密保存'}
            </button>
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
          <div className="mt-4 space-y-2">
            {profilesQuery.isError && (
              <ErrorState
                error={profilesQuery.error}
                title="自有模型配置读取失败"
                onRetry={() => void profilesQuery.refetch()}
                compact
              />
            )}
            {(profilesQuery.data ?? []).map((profile) => (
              <div
                key={profile.providerName}
                className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3 py-2 ${
                  profile.active ? 'border-ai-border bg-ai-bg/60' : 'border-line bg-surface/60'
                }`}
              >
                <div className="min-w-0">
                  <div className="text-sm font-medium text-fg">
                    {profile.providerName} · {profile.modelName}
                    {profile.active && (
                      <span className="ml-2 rounded-full bg-ai/15 px-2 py-0.5 text-[10px] font-semibold text-ai">
                        当前生效
                      </span>
                    )}
                  </div>
                  <div className="truncate text-[11px] text-fg-muted">{profile.apiBase}</div>
                </div>
                <div className="flex items-center gap-3 text-right">
                  <div>
                    <div className="font-mono text-xs font-medium text-ai">{profile.keyHint ?? '***'}</div>
                    <div className="text-[10px] text-fg-muted">密文已保存</div>
                  </div>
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
                </div>
              </div>
            ))}
          </div>
        </section>
      </div>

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

      <section className="card flex flex-wrap items-center justify-between gap-4">
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-2">
            <h2 className="text-base font-bold text-fg">离线质量评测基准（系统治理专区）</h2>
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

      <section className="card space-y-3">
        <h2 className="text-base font-bold text-fg">积分流水</h2>
        <div className="overflow-x-auto rounded-xl border border-line">
          <table className="w-full min-w-[600px] text-center text-sm">
            <thead className="border-b border-line bg-surface text-[11px] uppercase tracking-wider text-fg-muted">
              <tr>
                <th className="px-3 py-2.5 text-center">时间</th>
                <th className="px-3 py-2.5 text-center">动作</th>
                <th className="px-3 py-2.5 text-center">变动</th>
                <th className="px-3 py-2.5 text-center">余额</th>
                <th className="px-3 py-2.5 text-center">说明</th>
              </tr>
            </thead>
            <tbody>
              {(ledgerQuery.data ?? []).map((entry) => (
                <tr key={entry.id} className="table-row">
                  <td className="num px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg-muted">
                    {formatDateTime(entry.createdAt)}
                  </td>
                  <td className="px-3 py-2.5 text-center align-middle whitespace-nowrap text-xs text-fg">
                    {entry.action}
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
                  <td className="px-3 py-2.5 text-center align-middle text-xs text-fg-muted">{entry.detail}</td>
                </tr>
              ))}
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
