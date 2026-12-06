/**
 * B/C 端商品领域模型与价格/多款式派生工具：
 * - 定义商品及多款式（SKU）数据结构、列表分页查询参数与批量上下架结果类型；
 * - 提供多款式价格区间、部分缺货判定等纯函数供列表、编辑器与店铺页共用。
 */

import type { DeliveryKind, DeliveryMode } from '../digital/api'

/** 商品款式（SKU）：售价统一以“分”（priceCents）存储，避免浮点数精度误差 */
export interface ProductVariant {
  id?: string
  name: string
  priceCents: number
  stock: number
  paymentAvailable?: boolean
  sellable?: boolean
  imageUrl: string
  warrantyTag?: string
  badgeText?: string
  deliveryMode?: DeliveryMode
  deliveryKind?: DeliveryKind
  upstreamCode?: string
  upstreamRace?: string
  upstreamSkuJson?: string
  buyerFieldsJson?: string
}

export interface ProductInput {
  name: string
  priceCents: number
  stock: number
  published: boolean
  imageUrl: string
  description: string
  variants?: ProductVariant[]
  productType?: 'physical' | 'digital'
  categoryName?: string
  warrantyTag?: string
  usageGuide?: string
  deliveryMode?: DeliveryMode
}

/** 商品完整视图模型，`revision` 承载乐观锁版本号（真实模式下对应后端 version） */
export interface Product extends ProductInput {
  id: string
  productNo?: number
  updatedAt: string
  revision: number | string
  paymentAvailable?: boolean
  sellable?: boolean
  maxPriceCents?: number
  variantCount?: number
  outOfStockVariantCount?: number
}

export type PublicationItem = Pick<Product, 'id' | 'name' | 'stock' | 'published' | 'revision'>
export type PublicationOutcome = 'saved' | 'skipped' | 'missing' | 'conflict' | 'failed'
export type PublicationResult = { id: string; state: PublicationOutcome }

export interface ListQuery {
  keyword: string
  status: 'all' | 'published' | 'unpublished'
  inventory: 'all' | 'inStock' | 'outOfStock'
  sort: 'newest' | 'displayOrder' | 'oldest' | 'nameAsc' | 'nameDesc' | 'priceAsc' | 'priceDesc' | 'stockAsc' | 'stockDesc'
    | 'productNoAsc' | 'productNoDesc'
  minPriceCents?: number
  maxPriceCents?: number
  page: number
  pageSize: 20 | 50
}

export interface ProductPage {
  items: Product[]
  total: number
  counts: { all: number; published: number; unpublished: number }
  shopTotal: number
  page: number
}

export const defaultQuery: ListQuery = {
  keyword: '', status: 'all', inventory: 'all', sort: 'newest', page: 1, pageSize: 20,
}

const asciiLower = (value: string) => value.replace(/[A-Z]/g, letter => letter.toLowerCase())

/** 判定商品是否命中列表查询条件（纯数字关键字匹配商品编号，多款式商品只要任一款式落入价格区间即命中） */
export function matchesQuery(product: Product, query: ListQuery) {
  const keyword = asciiLower(query.keyword.trim())
  const matchesText = /^\d+$/.test(keyword)
    ? keyword.length <= 80 && product.productNo === Number(keyword)
    : !keyword || asciiLower(product.name).includes(keyword) || asciiLower(product.id) === keyword
  const matchesStock = query.inventory === 'all' || (query.inventory === 'inStock' ? product.stock > 0 : product.stock === 0)
  const matchesStatus = query.status === 'all' || product.published === (query.status === 'published')
  if (!matchesText || !matchesStock || !matchesStatus) return false
  if (query.minPriceCents === undefined && query.maxPriceCents === undefined) return true
  const lower = query.minPriceCents ?? 0
  const upper = query.maxPriceCents ?? Infinity
  if (product.variants?.length) {
    return product.variants.some(variant => variant.priceCents >= lower && variant.priceCents <= upper)
  }
  return product.priceCents >= lower && product.priceCents <= upper
}

export const priceLabel = (cents: number) => (cents / 100).toLocaleString('zh-CN', {
  style: 'currency', currency: 'CNY', minimumFractionDigits: 2,
})

/** 计算商品最高售价（多款式商品优先取后端聚合字段 maxPriceCents 或各款式最高价） */
export function highestPrice(product: Product) {
  if (product.maxPriceCents !== undefined) return product.maxPriceCents
  return Math.max(product.priceCents, ...(product.variants ?? []).map(variant => variant.priceCents))
}

export function variantCount(product: Product) {
  return product.variantCount ?? product.variants?.length ?? 0
}

/** 判定多款式商品是否处于“总库存有货、但部分子款式已售罄”的状态 */
export function hasPartialStock(product: Product) {
  return product.stock > 0 && (product.outOfStockVariantCount ?? product.variants?.filter(variant => !variant.stock).length ?? 0) > 0
}

/** 格式化商品展示价格：单价直接展示，多款式存在价差时展示“最低价 – 最高价”区间 */
export function priceRangeLabel(product: Product) {
  const high = highestPrice(product)
  return high === product.priceCents ? priceLabel(high) : `${priceLabel(product.priceCents)} – ${priceLabel(high)}`
}
