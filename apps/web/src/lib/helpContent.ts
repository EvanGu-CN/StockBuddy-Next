import type { SystemLimits } from '../api/types'

/**
 * 帮助中心内容。
 *
 * 所有数字都通过 `limits()` 从服务端实时取，正文里不出现硬编码的积分/并发/限流值——
 * 这样「帮助内容与系统设置一致」是结构保证，而不是靠人工同步文案。
 */
export interface HelpEntry {
  id: string
  /** 对应路由，用于「?」深链定位与分组 */
  page: string
  pageLabel: string
  title: string
  keywords: string[]
  lines: (limits: SystemLimits) => string[]
}

export const HELP_ENTRIES: HelpEntry[] = [
  {
    id: 'workbench',
    page: '/',
    pageLabel: '工作台',
    title: '工作台能做什么',
    keywords: ['工作台', '首页', '上手', '入口'],
    lines: () => [
      '四个入口：AI 估值、深度研报、发现机会、问投研；进行中的任务会实时显示进度。',
      '「四步上手」按真实数据判断完成度，不会因为空数据而假装完成。',
      '最近成果可直接点开只读详情；提醒铃铛汇总价格触发与财报复核。',
    ],
  },
  {
    id: 'watchlist',
    page: '/watchlist',
    pageLabel: '自选与档位',
    title: '买卖档位与决策口径',
    keywords: ['档位', '买入', '卖出', '决策', '休眠', '行情刷新'],
    lines: (limits) => [
      '每只股票固定保存 5 档买价与 5 档卖价，启用档数 1~5；减少启用档数只会让末端档位休眠，不会擦掉历史价。',
      '决策区按现价与启用档位计算「已触发 / 等待」，现价缺失时显示 —，不做估算。',
      '「刷新行情」按用户限流：每 ' +
        `${limits.quoteRefreshWindowSeconds} 秒最多 ${limits.quoteRefreshLimit} 次` +
        '，超限返回 429。',
    ],
  },
  {
    id: 'valuation',
    page: '/valuation',
    pageLabel: 'AI 估值',
    title: '估值怎么扣费、怎么降级',
    keywords: ['估值', '积分', '扣费', '降级', '证据', '合同校验'],
    lines: (limits) => [
      `每个标的扣 ${limits.valuationUnitPoints} 积分；同时最多 ${limits.maxConcurrentBatches} 个批次，每分钟最多 ${limits.rateLimitPerMinute} 次请求。`,
      '模型输出不可直接作为结论：系统会先联网与资料库取证再生成结构化数据，并由服务端精确复算加权现值与区间合理性，不合规时显式降级。',
      '参考分档只读推导，只有显式点「应用到自选」才会写回档位并记一条价格历史。',
    ],
  },
  {
    id: 'research',
    page: '/research',
    pageLabel: '研究',
    title: '单篇、四视角团队与发现机会',
    keywords: ['研报', '四视角', '团队', '发现机会', '自选动态', '公告'],
    lines: (limits) => [
      `发起研究扣 ${limits.researchUnitPoints} 积分；问投研扣 ${limits.askDypPoints} 积分。`,
      '四视角团队（价值 / 成长 / 逆向 / 风险）各自只引用命中自身关键词的证据；某个视角没有证据会明确写「证据不足」，不补写常识。',
      '发现机会的候选池只来自你的自选、研报库与 A/H 双重上市清单，不是全市场扫描。',
      '自选动态的四行摘要逐字段取自公告原文（类型 / 时间 / 金额 / 链接），不改写不推测。',
    ],
  },
  {
    id: 'library',
    page: '/research/library',
    pageLabel: '成果库',
    title: '成果版本与阅读顺序',
    keywords: ['成果库', '版本', '不可变', '只读', '引用'],
    lines: () => [
      '研报正文按不可变版本保存：追加新版本不会覆盖旧版本，历史版本可随时切回查看。',
      '阅读页按「观察 → 指标 → 趋势 → 来源」归组，只按标题分组、不改写正文；引用可点开查看证据块与页码。',
      '估值成果是只读视图，直接读估值表，因此没有版本历史，也不能删除。',
    ],
  },
  {
    id: 'market',
    page: '/market',
    pageLabel: '市场观察',
    title: '数据源与缺失口径',
    keywords: ['市场', '指数', '分位', '广度', '行业', '数据源'],
    lines: (limits) => [
      '六段各带数据时点与来源；单段失败只影响该段，其余段照常展示。',
      `指数估值分位由服务端精确复算，样本少于 ${limits.indexMinSamples} 个时只报「样本不足」而不给分位。`,
      `「刷新市场数据」每 ${limits.marketRefreshWindowSeconds} 秒最多 ${limits.marketRefreshLimit} 次。`,
      '两融、北向资金实时、PB 分位没有可用免费源，页面显式标注未接入，不补零不估算。',
    ],
  },
  {
    id: 'tasks',
    page: '/tasks',
    pageLabel: '任务中心',
    title: '任务状态与退款',
    keywords: ['任务', '退款', '幂等', 'SSE', '失败'],
    lines: () => [
      '任务失败会自动按子项退回积分，重复触发不会重复退费；使用自有模型密钥免扣积分，也不涉及退款。',
      '详情弹窗展示错误原因说明、步骤耗时与字符消耗统计；未记录的字段显示 —。',
      '实时进度推送断线时会自动重连，同时保留定时刷新兜底。',
    ],
  },
  {
    id: 'points',
    page: '/settings',
    pageLabel: '账号与设置',
    title: '积分周期、计费方式与自有密钥',
    keywords: ['积分', '周期', 'BYOK', '密钥', '启动页', '计费'],
    lines: (limits) => [
      `积分按 7 天周期计：当前周期上限 ${limits.weeklyPointsLimit} 积分，余额与周期可在右上角账号菜单查看。`,
      '您可在「账号与设置」中配置自有模型密钥并统一选择「使用站内积分」或「自有模型免扣费」；密钥仅在服务端加密存储，页面只显示脱敏尾号。',
      '「启动页偏好」保存在服务端，切换设备登录后同样生效。',
    ],
  },
]
