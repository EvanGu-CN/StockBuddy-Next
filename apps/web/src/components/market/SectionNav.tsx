import { useEffect, useState } from 'react'

export interface MarketSectionAnchor {
  id: string
  label: string
}

/**
 * 6 段锚点吸顶导航：停靠在顶部栏（57px）下方，点击平滑滚动并写入 URL hash（可直接深链），
 * 滚动时用 IntersectionObserver 高亮当前段。段容器统一带 `scroll-mt-32`，避免被顶栏或吸顶条遮住。
 */
export default function SectionNav({ sections }: { sections: MarketSectionAnchor[] }) {
  const [active, setActive] = useState(sections[0]?.id ?? '')

  useEffect(() => {
    const elements = sections
      .map((section) => document.getElementById(section.id))
      .filter((element): element is HTMLElement => element !== null)
    if (elements.length === 0) {
      return
    }
    const observer = new IntersectionObserver(
      (entries) => {
        const visible = entries
          .filter((entry) => entry.isIntersecting)
          .sort((left, right) => left.boundingClientRect.top - right.boundingClientRect.top)
        if (visible.length > 0) {
          setActive(visible[0].target.id)
        }
      },
      { rootMargin: '-120px 0px -60% 0px', threshold: 0.01 },
    )
    elements.forEach((element) => observer.observe(element))
    return () => observer.disconnect()
  }, [sections])

  useEffect(() => {
    const hash = window.location.hash.replace('#', '')
    if (hash === '') {
      return
    }
    const target = document.getElementById(hash)
    if (target !== null) {
      setActive(hash)
      target.scrollIntoView({ block: 'start' })
    }
    // 仅在首屏生效：刷新后保持深链位置。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const jump = (id: string) => {
    setActive(id)
    document.getElementById(id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
    window.history.replaceState(null, '', `#${id}`)
  }

  return (
    <nav
      aria-label="市场观察分段导航"
      className="sticky top-[57px] z-20 -mx-1 flex gap-1.5 overflow-x-auto border-b border-line bg-ink/95 px-1 py-2 backdrop-blur"
    >
      {sections.map((section) => (
        <button
          key={section.id}
          type="button"
          onClick={() => jump(section.id)}
          aria-current={active === section.id ? 'true' : undefined}
          className={`pill shrink-0 border transition ${
            active === section.id
              ? 'border-ai-border bg-ai-bg text-ai'
              : 'border-line bg-surface text-fg-muted hover:text-fg'
          }`}
        >
          {section.label}
        </button>
      ))}
    </nav>
  )
}
