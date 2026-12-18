import { useMutation, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { api } from '../../api/client'
import type { Tag } from '../../api/types'
import { errorText } from '../../lib/errors'
import { useConfirm } from '../ConfirmDialog'
import Modal from '../Modal'
import { useToast } from '../Toast'

export const TAG_PALETTE = [
  '#10b981',
  '#0ea5e9',
  '#f59e0b',
  '#ef4444',
  '#8b5cf6',
  '#ec4899',
  '#14b8a6',
  '#64748b',
] as const

interface TagManagerModalProps {
  open: boolean
  tags: Tag[]
  onClose: () => void
  onTagDeleted?: (deletedTagId: number) => void
}

/**
 * 自选标签管理器：支持新建彩色标签、行内改名/换色、删除（带影响确认）并同步刷新标签与自选列表缓存。
 */
export default function TagManagerModal({
  open,
  tags,
  onClose,
  onTagDeleted,
}: TagManagerModalProps) {
  const queryClient = useQueryClient()
  const toast = useToast()
  const confirm = useConfirm()

  const [newName, setNewName] = useState('')
  const [newColor, setNewColor] = useState<string>(TAG_PALETTE[0])
  const [editingId, setEditingId] = useState<number | null>(null)
  const [editName, setEditName] = useState('')
  const [editColor, setEditColor] = useState<string>(TAG_PALETTE[0])

  const invalidateAll = () => {
    void queryClient.invalidateQueries({ queryKey: ['tags'] })
    void queryClient.invalidateQueries({ queryKey: ['stocks'] })
  }

  const createMutation = useMutation({
    mutationFn: () => api.tags.create(newName.trim(), newColor, tags.length),
    onSuccess: (created) => {
      setNewName('')
      toast.success(`已创建标签 #${created.name}`)
      invalidateAll()
    },
    onError: (err) => toast.error(errorText(err, '创建标签失败')),
  })

  const updateMutation = useMutation({
    mutationFn: ({ id, name, color }: { id: number; name: string; color: string }) =>
      api.tags.update(id, { name: name.trim(), color }),
    onSuccess: (updated) => {
      setEditingId(null)
      toast.success(`已更新标签 #${updated.name}`)
      invalidateAll()
    },
    onError: (err) => toast.error(errorText(err, '更新标签失败')),
  })

  const deleteMutation = useMutation({
    mutationFn: (id: number) => api.tags.remove(id),
    onSuccess: (_data, deletedId) => {
      toast.success('标签已删除')
      onTagDeleted?.(deletedId)
      invalidateAll()
    },
    onError: (err) => toast.error(errorText(err, '删除标签失败')),
  })

  const requestDelete = async (tag: Tag) => {
    const ok = await confirm({
      title: `删除标签「#${tag.name}」？`,
      description:
        tag.usageCount > 0
          ? `当前共有 ${tag.usageCount} 只自选股带有此标签，删除后会自动解除关联。`
          : '该标签当前未被任何自选股使用。',
      consequences: ['仅移除标签与绑定关系，不会删除自选股票本身或买卖档位。'],
      confirmText: '确认删除',
      danger: true,
    })
    if (ok) {
      deleteMutation.mutate(tag.id)
    }
  }

  return (
    <Modal open={open} title="自选标签管理" onClose={onClose} width="max-w-xl">
      <div className="space-y-5">
        <form
          className="space-y-3 rounded-xl border border-line bg-surface p-3.5"
          onSubmit={(event) => {
            event.preventDefault()
            if (newName.trim() !== '') {
              createMutation.mutate()
            }
          }}
        >
          <div className="text-xs font-semibold text-fg">新建标签</div>
          <div className="flex flex-wrap items-center gap-2">
            <input
              className="input min-w-[160px] flex-1"
              maxLength={20}
              value={newName}
              placeholder="输入标签名（如：高股息 / 观察期 / 护城河）"
              onChange={(event) => setNewName(event.target.value)}
            />
            <button
              type="submit"
              className="btn-primary shrink-0 whitespace-nowrap"
              disabled={newName.trim() === '' || createMutation.isPending}
            >
              {createMutation.isPending ? '创建中…' : '创建标签'}
            </button>
          </div>
          <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
            <div className="flex flex-wrap items-center gap-1.5">
              <span className="text-fg-muted">颜色：</span>
              {TAG_PALETTE.map((hex) => (
                <button
                  key={hex}
                  type="button"
                  aria-label={`选择颜色 ${hex}`}
                  onClick={() => setNewColor(hex)}
                  className={`h-5 w-5 rounded-full border-2 transition ${
                    newColor === hex ? 'scale-110 border-fg' : 'border-transparent opacity-75 hover:opacity-100'
                  }`}
                  style={{ backgroundColor: hex }}
                />
              ))}
            </div>
            {newName.trim() !== '' && (
              <span
                className="rounded px-2 py-0.5 text-xs font-medium"
                style={{ backgroundColor: `${newColor}22`, color: newColor }}
              >
                #{newName.trim()}
              </span>
            )}
          </div>
        </form>

        <div className="space-y-2">
          <div className="flex items-center justify-between text-xs text-fg-muted">
            <span>已有标签（{tags.length}）</span>
            <span>可在自选编辑器或列表快速筛选中使用</span>
          </div>
          {tags.length === 0 ? (
            <div className="rounded-xl border border-dashed border-line bg-surface/40 py-8 text-center text-xs text-fg-muted">
              暂无标签，请在上方输入名称创建第一个标签。
            </div>
          ) : (
            <div className="max-h-72 divide-y divide-line overflow-y-auto rounded-xl border border-line bg-panel">
              {tags.map((tag) => {
                const isEditing = editingId === tag.id
                const color = tag.color ?? TAG_PALETTE[7]
                return (
                  <div key={tag.id} className="flex flex-wrap items-center justify-between gap-2 px-3 py-2.5">
                    {isEditing ? (
                      <div className="flex flex-1 flex-wrap items-center gap-2">
                        <input
                          className="input h-8 min-w-[120px] flex-1 text-xs"
                          maxLength={20}
                          value={editName}
                          onChange={(event) => setEditName(event.target.value)}
                        />
                        <div className="flex items-center gap-1">
                          {TAG_PALETTE.map((hex) => (
                            <button
                              key={hex}
                              type="button"
                              onClick={() => setEditColor(hex)}
                              className={`h-4 w-4 rounded-full border transition ${
                                editColor === hex ? 'scale-110 border-fg' : 'border-transparent opacity-70'
                              }`}
                              style={{ backgroundColor: hex }}
                            />
                          ))}
                        </div>
                        <div className="flex shrink-0 items-center gap-1.5">
                          <button
                            type="button"
                            className="btn-primary !min-h-[28px] !px-2.5 !py-0.5 text-xs"
                            disabled={editName.trim() === '' || updateMutation.isPending}
                            onClick={() =>
                              updateMutation.mutate({ id: tag.id, name: editName, color: editColor })
                            }
                          >
                            保存
                          </button>
                          <button
                            type="button"
                            className="btn-ghost !min-h-[28px] !px-2.5 !py-0.5 text-xs"
                            onClick={() => setEditingId(null)}
                          >
                            取消
                          </button>
                        </div>
                      </div>
                    ) : (
                      <>
                        <div className="flex items-center gap-2.5">
                          <span
                            className="rounded px-2 py-0.5 text-xs font-medium"
                            style={{ backgroundColor: `${color}22`, color }}
                          >
                            #{tag.name}
                          </span>
                          <span className="num text-xs text-fg-muted">
                            已标记 {tag.usageCount} 只
                          </span>
                        </div>
                        <div className="flex shrink-0 items-center gap-1.5">
                          <button
                            type="button"
                            className="btn-ghost !min-h-[28px] !px-2.5 !py-0.5 text-xs"
                            onClick={() => {
                              setEditingId(tag.id)
                              setEditName(tag.name)
                              setEditColor(color)
                            }}
                          >
                            编辑
                          </button>
                          <button
                            type="button"
                            className="btn-danger !min-h-[28px] !px-2.5 !py-0.5 text-xs"
                            disabled={deleteMutation.isPending}
                            onClick={() => void requestDelete(tag)}
                          >
                            删除
                          </button>
                        </div>
                      </>
                    )}
                  </div>
                )
              })}
            </div>
          )}
        </div>
      </div>
    </Modal>
  )
}
