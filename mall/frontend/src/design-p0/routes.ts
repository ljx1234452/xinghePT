/**
 * B 端商家工作台与 C 端店铺页的 Hash 路由编解码器：
 * 统一管理商品管理（列表/新增/编辑/预览）、订单、售后、人工客服、智能客服配置，
 * 以及 C 端公开店铺（`#shop/:shopId/:productId`）的路径解析与筛选参数序列化。
 */
import { defaultQuery, type ListQuery } from './model'

export type ProductRoute = 'new' | 'edit' | 'preview'
export type Route = { kind: 'list' | 'new' } | { kind: 'edit' | 'preview'; id: string }
  | { kind: 'shop'; shop: string; id?: string }
  | { kind: 'orders'; number?: string }
  | { kind: 'after-sales'; id?: string }
  | { kind: 'support' }
  | { kind: 'assistant' }
  | { kind: 'monitor' }
  | { kind: 'digital'; tab: 'orders' | 'settings' | 'cards'; number?: string }

export interface ShopFilters { keyword: string; inStock: boolean; category?: string }

function decodeSegment(value = '') {
  try { return decodeURIComponent(value) } catch { return '' }
}

// URL 查询参数与前端内部模型枚举之间的双向映射表
const stockFromUrl = { in: 'inStock', out: 'outOfStock' } as const
const sortableFields = {
  displayOrder: 'displayOrder',
  nameAsc: 'nameAsc', nameDesc: 'nameDesc', priceAsc: 'priceAsc', priceDesc: 'priceDesc',
  stockAsc: 'stockAsc', stockDesc: 'stockDesc', productNoAsc: 'productNoAsc', productNoDesc: 'productNoDesc',
} as const
const sortFromUrl = { updatedAsc: 'oldest', ...sortableFields } as const
const stockToUrl = { all: 'all', inStock: 'in', outOfStock: 'out' } as const
const sortToUrl = { newest: 'updatedDesc', oldest: 'updatedAsc', ...sortableFields } as const

function parseChoice<T extends string>(value: string | null, choices: Record<string, T>, fallback: T): T {
  return value && Object.hasOwn(choices, value) ? choices[value] : fallback
}

function parsePriceBound(value: string | null) {
  return value && /^\d{1,9}$/.test(value) ? Number(value) : undefined
}

/** 从 `location.hash` 解析当前子页面路由及商品列表筛选/分页查询条件（非法区间与越界页码自动回退默认值） */
export function readRoute(hash: string): { route: Route; query: ListQuery } {
  const [path, search] = hash.replace(/^#/, '').split('?')
  const params = new URLSearchParams(search)
  const status = params.get('status')
  const page = Number(params.get('page'))
  const min = parsePriceBound(params.get('minPriceCents'))
  const max = parsePriceBound(params.get('maxPriceCents'))
  const validPriceRange = min === undefined || max === undefined || min <= max
  const query: ListQuery = {
    keyword: (params.get('q') ?? '').trim(),
    status: status === 'published' || status === 'unpublished' ? status : 'all',
    inventory: parseChoice<ListQuery['inventory']>(params.get('stock'), stockFromUrl, 'all'),
    sort: parseChoice<ListQuery['sort']>(params.get('sort'), sortFromUrl, 'newest'),
    minPriceCents: validPriceRange ? min : undefined,
    maxPriceCents: validPriceRange ? max : undefined,
    page: Number.isSafeInteger(page) && page > 0 ? page : 1,
    pageSize: params.get('pageSize') === '50' ? 50 : 20,
  }
  const [section, id, action, ...rest] = path.split('/')
  if (section === 'shop') {
    return { route: { kind: 'shop', shop: rest.length ? '' : decodeSegment(id), id: decodeSegment(action) || undefined }, query }
  }
  if (section === 'orders' && !action && !rest.length) {
    return { route: { kind: 'orders', number: decodeSegment(id) || undefined }, query }
  }
  if (section === 'monitor' && !id) return { route: { kind: 'monitor' }, query }
  if (section === 'digital' && !rest.length) {
    if (id === 'monitor' && !action) return { route: { kind: 'monitor' }, query }
    const tab = id === 'settings' || id === 'cards' ? id : 'orders'
    return { route: { kind: 'digital', tab, number: tab === 'orders' ? decodeSegment(action) || undefined : undefined }, query }
  }
  if (section === 'after-sales' && !action && !rest.length) {
    return { route: { kind: 'after-sales', id: decodeSegment(id) || undefined }, query }
  }
  if (section === 'assistant' && !id) return { route: { kind: 'assistant' }, query }
  if (section === 'support' && !id) return { route: { kind: 'support' }, query }
  if (section === 'products') {
    if (id === 'new' && !action) return { route: { kind: 'new' }, query }
    if (id && !rest.length && (action === 'edit' || action === 'preview')) {
      return { route: { kind: action, id }, query }
    }
  }
  return { route: { kind: 'list' }, query }
}

export function ordersHref(number?: string) {
  return number ? `#orders/${encodeURIComponent(number)}` : '#orders'
}

export function afterSalesHref(id?: string) {
  return id ? `#after-sales/${encodeURIComponent(id)}` : '#after-sales'
}

/** 解析 C 端公开店铺目录页的关键字与“仅看有货”筛选状态 */
export function readShopFilters(hash: string): ShopFilters {
  const params = new URLSearchParams(hash.split('?', 2)[1])
  return { keyword: (params.get('q') ?? '').trim(), inStock: params.get('inStock') === '1',
    category: (params.get('category') || '').trim().slice(0, 40) || undefined }
}

export function shopHref(shop: string, id?: string, filters?: ShopFilters) {
  const params = new URLSearchParams()
  if (filters?.keyword) params.set('q', filters.keyword)
  if (filters?.inStock) params.set('inStock', '1')
  if (filters?.category) params.set('category', filters.category)
  const path = `#shop/${encodeURIComponent(shop)}${id ? `/${encodeURIComponent(id)}` : ''}`
  return params.size ? `${path}?${params}` : path
}

/** 将非默认的商品列表查询条件编码为 URLSearchParams，供路由跳转与后端分页接口复用 */
export function queryParams(query: ListQuery) {
  const params = new URLSearchParams()
  if (query.keyword) params.set('q', query.keyword)
  if (query.status !== 'all') params.set('status', query.status)
  if (query.inventory !== 'all') params.set('stock', stockToUrl[query.inventory])
  if (query.sort !== 'newest') params.set('sort', sortToUrl[query.sort])
  if (query.minPriceCents !== undefined) params.set('minPriceCents', String(query.minPriceCents))
  if (query.maxPriceCents !== undefined) params.set('maxPriceCents', String(query.maxPriceCents))
  if (query.page !== 1) params.set('page', String(query.page))
  if (query.pageSize !== 20) params.set('pageSize', String(query.pageSize))
  return params
}

/** 根据目标路由与列表查询上下文生成对应的 Hash 链接（商品新建/编辑/预览会保留原列表筛选参数以便返回） */
export function routeHref(route: Route, query: ListQuery = defaultQuery) {
  const params = queryParams(query)
  const suffix = params.size > 0 ? `?${params}` : ''
  switch (route.kind) {
    case 'shop': return shopHref(route.shop, route.id)
    case 'orders': return ordersHref(route.number)
    case 'monitor': return '#monitor'
    case 'digital': return '#digital/' + route.tab + (route.number ? '/' + encodeURIComponent(route.number) : '')
    case 'after-sales': return afterSalesHref(route.id)
    case 'support': return '#support'
    case 'assistant': return '#assistant'
    case 'edit':
    case 'preview': return `#products/${route.id}/${route.kind}${suffix}`
    case 'new': return `#products/new${suffix}`
    case 'list': return `#products${suffix}`
  }
}
