import type { Market } from '../api/types'
import { EMPTY } from './format'

/**
 * 面向用户展示通用股票代码（剥离内部市场前缀）：
 * - `1.601318` / `0.300750` / `2.430047` -> `601318` / `300750` / `430047`
 * - `116.00700` -> `00700`
 * 缺失时返回 `—`，不修改底层提交用的 `(market, secid)` 标识。
 */
export function displayStockCode(secid: string | null | undefined): string {
  if (secid === null || secid === undefined) {
    return EMPTY
  }
  const trimmed = secid.trim()
  if (trimmed === '') {
    return EMPTY
  }
  const dot = trimmed.indexOf('.')
  return dot >= 0 ? trimmed.slice(dot + 1) : trimmed
}

/**
 * 规范化用户输入的股票搜索关键词，支持通用股票代码格式：
 * - `601318.SH` / `00700.HK` / `300750.SZ` / `SH601318` / `SZ300750` / `HK00700` / `1.601318`
 * 均提取为通用代码（如 `601318`、`00700`），以便同时命中后端自选过滤与全市场检索接口。
 */
export function normalizeStockSearchQuery(raw: string): string {
  const trimmed = raw.trim()
  if (trimmed === '') {
    return ''
  }
  // 兼容内部格式 1.601318 / 0.300750 / 116.00700
  const internalMatch = trimmed.match(/^(?:[012]|116)\.(\d{5,6})$/)
  if (internalMatch !== null) {
    return internalMatch[1]
  }
  // 兼容交易所后缀 601318.SH / 300750.SZ / 430047.BJ / 00700.HK
  const suffixMatch = trimmed.match(/^(\d{4,6})\.(?:sh|sz|bj|hk)$/i)
  if (suffixMatch !== null) {
    return suffixMatch[1]
  }
  // 兼容交易所前缀 SH601318 / SZ300750 / BJ430047 / HK00700 / HK700
  const prefixMatch = trimmed.match(/^(?:sh|sz|bj|hk)(\d{4,6})$/i)
  if (prefixMatch !== null) {
    return prefixMatch[1]
  }
  return trimmed
}

/**
 * 将用户输入的通用股票代码（如 `601318`、`300750`、`00700`、`700`、`601318.SH`、`00700.HK`）
 * 转换为后端 API 所需的内部 `secid` 格式；若已是合法内部格式则保持原样。
 */
export function toInternalSecid(market: Market, rawCode: string): string {
  const trimmed = rawCode.trim()
  if (trimmed === '') {
    return ''
  }
  if (market === 'A_SHARE') {
    if (/^[012]\.\d{6}$/.test(trimmed)) {
      return trimmed
    }
    const clean = trimmed
      .replace(/\.(?:sh|sz|bj)$/i, '')
      .replace(/^(?:sh|sz|bj)/i, '')
    if (/^\d{6}$/.test(clean)) {
      return `${clean.startsWith('6') ? '1' : '0'}.${clean}`
    }
    return trimmed
  }
  if (/^116\.\d{5}$/.test(trimmed)) {
    return trimmed
  }
  const cleanHk = trimmed
    .replace(/\.hk$/i, '')
    .replace(/^hk/i, '')
  if (/^\d{1,5}$/.test(cleanHk)) {
    return `116.${cleanHk.padStart(5, '0')}`
  }
  return trimmed
}

/** 估值不确定性中文口径映射（避免向普通用户直接暴露 LOW/MEDIUM/HIGH）。 */
export function uncertaintyLabel(value: string | null | undefined): string {
  if (value === null || value === undefined || value.trim() === '') {
    return EMPTY
  }
  switch (value.trim().toUpperCase()) {
    case 'LOW':
      return '低不确定性'
    case 'MEDIUM':
      return '中不确定性'
    case 'HIGH':
      return '高不确定性'
    case 'VERY_HIGH':
      return '极高不确定性'
    default:
      return value
  }
}

/** K 线数据源与状态平实化标签。 */
export function klineSourceLabel(source: string | null | undefined): string {
  if (!source) return EMPTY
  switch (source.toUpperCase()) {
    case 'TENCENT':
      return '腾讯行情'
    case 'EASTMONEY':
      return '东方财富'
    default:
      return source
  }
}

export function klineStatusLabel(status: string | null | undefined): string {
  if (!status) return EMPTY
  switch (status.toUpperCase()) {
    case 'OK':
      return '正常'
    case 'DOWN':
      return '暂不可用'
    case 'MISSING':
      return '暂无数据'
    default:
      return status
  }
}

/** 三情景名称中文化映射。 */
export function scenarioNameLabel(name: string | null | undefined): string {
  if (!name) return EMPTY
  switch (name.trim().toLowerCase()) {
    case 'bear':
      return '悲观情景'
    case 'base':
      return '中性情景'
    case 'bull':
      return '乐观情景'
    default:
      return name
  }
}

/** 最小报价单位规则中文化映射。 */
export function tickRuleLabel(rule: string | null | undefined): string {
  if (!rule) return EMPTY
  switch (rule.trim().toUpperCase()) {
    case 'A_SHARE_0.01':
      return 'A 股 0.01 元最小价位'
    case 'HKEX_TICK_BAND':
      return '港股分段价位表（HKEX）'
    default:
      return rule
  }
}

/** 估值结构状态中文化映射。 */
export function structureStatusLabel(status: string | null | undefined): string {
  if (!status) return EMPTY
  switch (status.trim().toUpperCase()) {
    case 'OK':
    case 'STRUCTURED':
      return '结构化完整'
    case 'DEGRADED_TEXT_ONLY':
      return '仅保留分析原文'
    case 'PARTIAL_DEGRADED':
      return '部分降级'
    default:
      return status
  }
}
