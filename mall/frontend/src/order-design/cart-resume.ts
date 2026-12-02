import { newRequestId } from '../request-id'
/**
 * 未登录加购断点续传辅助模块（基于 sessionStorage）。
 * 流程：商品页未登录点击加购 -> savePendingCart 暂存意图并跳转 #add-to-cart 登录 ->
 * 登录成功后 LiveOrders 读取暂存意图自动调用加购 API -> clearPendingCart 清理暂存并写入 saveCartNotice ->
 * 跳回商品详情页由 takeCartNotice 一次性消费成功提示。
 */
import type { CartAdd } from './model'

export interface CartDraft extends CartAdd {
  requestId: string
  itemName?: string
  variantName?: string
}

// 待执行的加购意图存储键（登录前写入，登录后消费）
const pendingKey = 'xinghe-cart-add'
// 加购完成后的回跳提示存储键（跳回商品详情页后一次性读取并清除）
const noticeKey = 'xinghe-cart-added'

export function cartHref(shop?: string) {
  return `/orders.html${shop ? '?' + new URLSearchParams({ shop }) : ''}#cart`
}

// 生成引导登录后自动恢复加购的目标路由
export function resumeCartAfterLogin(input: CartDraft) {
  const params = new URLSearchParams({ shop: input.shopId, product: input.productId })
  if (input.variantId) params.set('variant', input.variantId)
  return `/orders.html?${params}#add-to-cart`
}

// 按店铺与商品校验读取 sessionStorage 草稿，防止跨商品串用旧缓存；JSON 损坏时自动清理
function read(key: string, shop: string, product: string): CartDraft | undefined {
  const value = sessionStorage.getItem(key)
  if (!value) return
  try {
    const input = JSON.parse(value) as CartDraft
    if (input?.shopId === shop && input.productId === product) return input
  } catch { sessionStorage.removeItem(key) }
}

export const savePendingCart = (input: CartDraft) => sessionStorage.setItem(pendingKey, JSON.stringify(input))

// 读取待恢复加购草稿；若缺少幂等 requestId 则补齐并回写，保证刷新或重试不会重复加购
export function readPendingCart(shop: string, product: string) {
  const input = read(pendingKey, shop, product)
  if (input && !input.requestId) {
    input.requestId = newRequestId()
    savePendingCart(input)
  }
  return input
}

// 仅当 requestId 一致时清除待加购草稿，避免误删并发更新的新意图
export function clearPendingCart(input: CartDraft) {
  if (read(pendingKey, input.shopId, input.productId)?.requestId === input.requestId) sessionStorage.removeItem(pendingKey)
}

// 一次性取出加购成功提示（阅后即焚）
export function takeCartNotice(shop: string, product: string) {
  const notice = read(noticeKey, shop, product)
  if (notice) sessionStorage.removeItem(noticeKey)
  return notice
}

export const saveCartNotice = (input: CartDraft) => sessionStorage.setItem(noticeKey, JSON.stringify(input))
