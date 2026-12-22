import { useState } from 'react'

const STORAGE_KEY = 'sb.onboarding.workbench.v1'

/**
 * 工作台首次引导：只在第一次进入时出现，关闭后写入 localStorage 不再打扰。
 * 不阻塞任何操作——卡片固定在区块下方，随时可关。
 */
export default function OnboardingTip({ completedAll = false }: { completedAll?: boolean }) {
  const [dismissed, setDismissed] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem(STORAGE_KEY) === '1'
    } catch {
      return true
    }
  })

  if (dismissed || completedAll) {
    return null
  }

  const close = () => {
    try {
      window.localStorage.setItem(STORAGE_KEY, '1')
    } catch {
      // 隐私模式下写入失败也不影响当前会话关闭
    }
    setDismissed(true)
  }

  return (
    <aside
      className="rounded-xl border border-ai-border bg-ai-bg p-3.5"
      role="note"
      aria-label="首次使用引导"
    >
      <div className="flex items-start justify-between gap-3">
        <div>
          <div className="text-sm font-bold text-ai">第一次使用？三步跑通核心闭环</div>
          <ol className="mt-1.5 space-y-1 text-xs text-fg-muted">
            <li>1. 在「自选与计划」添加 A 股或港股，配置 1~5 档买卖执行价。</li>
            <li>2. 进入「AI 估值」发起一次两阶段取证估值，查看三情景与证据溯源。</li>
            <li>3. 在「成果库」阅读不可变版本研报或估值报告，并支持一键复用。</li>
          </ol>
        </div>
        <button type="button" className="btn-ghost shrink-0 min-h-[32px] px-3 py-1 text-xs" onClick={close}>
          不再提示
        </button>
      </div>
    </aside>
  )
}
