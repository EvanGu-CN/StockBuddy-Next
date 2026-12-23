import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { api } from '../api/client'
import type { FeedbackRating, FeedbackReasonTag, FeedbackTargetType } from '../api/types'
import { errorText } from '../lib/errors'
import { useToast } from './Toast'

const REASON_OPTIONS: Array<{ value: FeedbackReasonTag; label: string }> = [
  { value: 'NUMBER_ERROR', label: '数字错误' },
  { value: 'MISSING_CITATION', label: '引用缺失' },
  { value: 'OVER_CONSERVATIVE', label: '过度保守' },
  { value: 'OTHER', label: '其他' },
]

interface FeedbackBarProps {
  targetType: FeedbackTargetType
  targetId: string | number
  market?: string | null
  secid?: string | null
  stockName?: string | null
  promptSnippet?: string | null
  initialRating?: FeedbackRating | null
  initialReason?: FeedbackReasonTag | null
}

/**
 * Compact 👍 / 👎 inline feedback control powering the badcase-to-eval regression loop.
 */
export default function FeedbackBar({
  targetType,
  targetId,
  market,
  secid,
  stockName,
  promptSnippet,
  initialRating = null,
  initialReason = null,
}: FeedbackBarProps) {
  const toast = useToast()
  const queryClient = useQueryClient()
  const idStr = String(targetId)

  const [rating, setRating] = useState<FeedbackRating | null>(initialRating)
  const [reason, setReason] = useState<FeedbackReasonTag>(initialReason ?? 'NUMBER_ERROR')
  const [comment, setComment] = useState('')
  const [panelOpen, setPanelOpen] = useState(false)

  useEffect(() => {
    setRating(initialRating)
    if (initialReason) {
      setReason(initialReason)
    }
    setPanelOpen(false)
    setComment('')
  }, [idStr, initialRating, initialReason])

  const submitMutation = useMutation({
    mutationFn: (payload: { rating: FeedbackRating; reasonTag?: FeedbackReasonTag | null; comment?: string | null }) =>
      api.feedback.submit({
        targetType,
        targetId: idStr,
        market: market ?? null,
        secid: secid ?? null,
        stockName: stockName ?? null,
        rating: payload.rating,
        reasonTag: payload.rating === 'DOWN' ? (payload.reasonTag ?? 'OTHER') : null,
        comment: payload.rating === 'DOWN' ? (payload.comment?.trim() || null) : null,
        promptSnippet: promptSnippet ? promptSnippet.slice(0, 480) : null,
      }),
    onSuccess: (saved) => {
      setRating(saved.rating)
      if (saved.reasonTag) {
        setReason(saved.reasonTag)
      }
      setPanelOpen(false)
      void queryClient.invalidateQueries({ queryKey: ['feedback'] })
      toast.success(
        saved.rating === 'UP'
          ? '已记录正向反馈'
          : '已记录 Badcase，可在「系统治理与评测」转为 Eval 用例',
      )
    },
    onError: (err) => toast.error(errorText(err, '反馈提交失败')),
  })

  return (
    <div className="inline-flex flex-col items-end gap-1.5">
      <div className="inline-flex items-center gap-1">
        <button
          type="button"
          aria-label="有帮助"
          disabled={submitMutation.isPending}
          onClick={() => submitMutation.mutate({ rating: 'UP' })}
          className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-xs transition ${
            rating === 'UP'
              ? 'border-success/50 bg-success/15 text-success'
              : 'border-line bg-surface text-fg-muted hover:text-fg'
          }`}
        >
          <span>👍</span>
        </button>
        <button
          type="button"
          aria-label="有问题（记录 Badcase）"
          disabled={submitMutation.isPending}
          onClick={() => setPanelOpen((open) => !open)}
          className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-xs transition ${
            rating === 'DOWN'
              ? 'border-danger/50 bg-danger/15 text-danger'
              : 'border-line bg-surface text-fg-muted hover:text-fg'
          }`}
        >
          <span>👎</span>
        </button>
      </div>

      {panelOpen && (
        <div className="z-10 w-64 space-y-2 rounded-xl border border-line bg-panel p-2.5 text-left text-xs shadow-lg">
          <div className="font-semibold text-fg">标记问题原因（回流 Eval）</div>
          <div className="flex flex-wrap gap-1.5">
            {REASON_OPTIONS.map((opt) => (
              <button
                key={opt.value}
                type="button"
                onClick={() => setReason(opt.value)}
                className={`rounded-md border px-2 py-0.5 text-[11px] transition ${
                  reason === opt.value
                    ? 'border-danger/50 bg-danger/15 text-danger'
                    : 'border-line bg-surface text-fg-muted hover:text-fg'
                }`}
              >
                {opt.label}
              </button>
            ))}
          </div>
          <input
            type="text"
            value={comment}
            maxLength={500}
            onChange={(event) => setComment(event.target.value)}
            placeholder="补充一句原因（可选）"
            className="input !min-h-[30px] !py-1 !text-xs"
          />
          <div className="flex items-center justify-end gap-1.5">
            <button
              type="button"
              className="btn-ghost !min-h-[26px] !px-2 !py-0.5 !text-[11px]"
              onClick={() => setPanelOpen(false)}
            >
              取消
            </button>
            <button
              type="button"
              className="btn-primary !min-h-[26px] !px-2.5 !py-0.5 !text-[11px]"
              disabled={submitMutation.isPending}
              onClick={() => submitMutation.mutate({ rating: 'DOWN', reasonTag: reason, comment })}
            >
              提交 Badcase
            </button>
          </div>
        </div>
      )}
    </div>
  )
}
