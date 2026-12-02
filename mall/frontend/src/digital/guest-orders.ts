import type { BuyerOrder } from './api'

export const recentGuestOrdersKey = 'xinghe:guest-orders:v1'
const legacyPrefix = 'xinghe:guest-order:'
const limit = 20
const tokenPattern = /^[A-Za-z0-9_-]{43}$/
type Summary = Pick<BuyerOrder, 'number' | 'shopId' | 'itemName' | 'variantName' | 'totalCents' | 'createdAt'>
export type RecentGuestOrder = Summary & { token: string }

function read(storage: Storage): RecentGuestOrder[] {
  const value: unknown = JSON.parse(storage.getItem(recentGuestOrdersKey) ?? '[]')
  if (!Array.isArray(value)) return []
  return value.filter((entry): entry is RecentGuestOrder =>
    Boolean(entry && typeof entry.number === 'string' && typeof entry.shopId === 'string'
      && typeof entry.itemName === 'string' && typeof entry.variantName === 'string'
      && Number.isSafeInteger(entry.totalCents) && Number.isFinite(Date.parse(entry.createdAt))
      && typeof entry.token === 'string' && tokenPattern.test(entry.token))).slice(0, limit)
}

export function recentGuestOrders(): RecentGuestOrder[] {
  try {
    const local = read(window.localStorage)
    const session = read(window.sessionStorage)
    return [...session, ...local.filter(entry => !session.some(item => item.number === entry.number))].slice(0, limit)
  } catch {
    try { return read(window.localStorage) } catch {
      try { return read(window.sessionStorage) } catch { return [] }
    }
  }
}

export function rememberRecentOrder(order: BuyerOrder, token: string) {
  if (!tokenPattern.test(token)) return
  const { number, shopId, itemName, variantName, totalCents, createdAt } = order
  const summary = { number, shopId, itemName, variantName, totalCents, createdAt, token }
  const list = recentGuestOrders()
  const encoded = JSON.stringify([summary, ...list.filter(item => item.number !== number)].slice(0, limit))
  try {
    window.localStorage.setItem(recentGuestOrdersKey, encoded)
  } catch {
    try { window.sessionStorage.setItem(recentGuestOrdersKey, encoded) } catch { /* storage disabled */ }
    return
  }
  try {
    window.sessionStorage.removeItem(recentGuestOrdersKey)
    for (const item of [summary, ...list]) window.sessionStorage.removeItem(legacyPrefix + item.number)
  } catch { /* storage disabled */ }
}

export function rememberedToken(number: string) {
  const token = recentGuestOrders().find(item => item.number === number)?.token
  if (token) return token
  try {
    const legacy = window.sessionStorage.getItem(legacyPrefix + number)
    return legacy && tokenPattern.test(legacy) ? legacy : undefined
  } catch { return undefined }
}

export function clearRecentGuestOrders() {
  try { window.localStorage.removeItem(recentGuestOrdersKey) } catch { /* storage disabled */ }
  clearGuestSession()
}

export function clearGuestSession() {
  try {
    window.sessionStorage.removeItem(recentGuestOrdersKey)
    for (let index = window.sessionStorage.length - 1; index >= 0; index--) {
      const key = window.sessionStorage.key(index)
      if (key?.startsWith(legacyPrefix)) window.sessionStorage.removeItem(key)
    }
  } catch { /* storage disabled */ }
}
