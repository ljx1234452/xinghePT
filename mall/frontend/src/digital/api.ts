import type { MerchantSession, SessionCsrf } from '../product-api'

export type PaymentChannel = 'wechat_qr' | 'alipay_qr'
export type DeliveryMode = 'upstream_api' | 'local_pool' | 'manual'
export type DeliveryKind = 'card_secret' | 'direct_recharge'
export type DigitalStatus = 'unpaid' | 'paid_pending_confirm' | 'fulfilling' | 'reconcile_required'
  | 'delivering' | 'fulfill_failed' | 'delivered' | 'cancelled'

export const statusLabels: Record<DigitalStatus, string> = {
  unpaid: '待付款',
  paid_pending_confirm: '待店主核款',
  fulfilling: '采购处理中',
  reconcile_required: '店主核对中',
  delivering: '发货中',
  fulfill_failed: '需要店主处理',
  delivered: '已发货',
  cancelled: '已取消',
}

export const channelNames: Record<PaymentChannel, string> = { wechat_qr: '微信支付', alipay_qr: '支付宝' }
export const modeNames: Record<DeliveryMode, string> = { upstream_api: '上游发货', local_pool: '本地卡密池', manual: '手动发货' }

export interface BuyerField { name: string; label: string; required: boolean; placeholder?: string }
export interface PaymentInfo { wechatEnabled: boolean; alipayEnabled: boolean; paymentNotice: string; contactWechat: string }
export interface Settings {
  wechatQrUrl: string | null; alipayQrUrl: string | null; paymentNotice: string; contactWechat: string
  notifyWebhookUrl: string | null; lowBalanceThresholdCents: number
}

export interface BuyerOrder {
  number: string; shopId: string; shopName: string; productId: string; itemName: string; variantName: string
  quantity: number; totalCents: number; status: DigitalStatus; paymentChannel: PaymentChannel; deliveryKind: DeliveryKind
  qrUrl: string | null; paymentNotice: string | null; contactWechat: string | null; deliverySecret: string | null
  deliveryNote: string | null; usageGuide: string | null; maskedRecipient: string | null; createdAt: string
  buyerMarkedPaidAt: string | null; confirmedPaidAt: string | null; deliveredAt: string | null
}

export interface MerchantOrder {
  number: string; shopId: string; productId: string; itemName: string; variantName: string; quantity: number
  totalCents: number; status: DigitalStatus; paymentChannel: PaymentChannel; buyerPhone: string
  deliveryMode: DeliveryMode; deliveryKind: DeliveryKind; buyerInputs: Record<string, string>; deliverySecret: string | null
  deliveryNote: string | null; createdAt: string; buyerMarkedPaidAt: string | null; confirmedPaidAt: string | null
  deliveredAt: string | null; verifiedBy: string | null; verificationNote: string | null; upstreamRequestNo: string | null
  upstreamTradeNo: string | null; upstreamCostCents: number | null; upstreamStatus: string | null; upstreamError: string | null
  resolvedBy: string | null; resolutionNote: string | null
}

export interface PlaceOrder {
  shopId: string; productId: string; variantId: string; quantity: number; phone: string; paymentChannel: PaymentChannel
  buyerInputs: Record<string, string>; requestId: string; guestQueryToken?: string; confirmedPrice: number
}
export interface UpstreamStatus { enabled: boolean; connected: boolean; shopName: string | null; balanceCents: number | null; error: string | null }
export interface LocalCard {
  id: string; productId: string; variantId: string | null; status: 'available' | 'sold'; orderNumber: string | null
  createdAt: string; soldAt: string | null
}
export interface CardProduct { id: string; name: string; productType?: string; variants?: { id: string; name: string; deliveryKind?: DeliveryKind }[] }

export class DigitalRequestError extends Error {
  constructor(public status: number, message: string) { super(message) }
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, { cache: 'no-store', ...init })
  if (!response.ok) {
    const problem = await response.json().catch(() => null) as { detail?: string } | null
    const label = response.status === 404 ? '订单不存在或查询凭证无效'
      : response.status === 429 ? '操作过于频繁，请稍后再试'
      : response.status === 401 || response.status === 403 ? '请登录或刷新会话后重试'
      : '请求未成功，请稍后重试'
    throw new DigitalRequestError(response.status, problem?.detail || label)
  }
  return response.status === 204 ? undefined as T : response.json()
}

function write(method: string, payload?: unknown, session?: SessionCsrf, headers?: Record<string, string>): RequestInit {
  return {
    method,
    headers: {
      ...(payload === undefined ? {} : { 'Content-Type': 'application/json' }),
      ...(session ? { [session.csrfHeader]: session.csrfToken } : {}),
      ...headers,
    },
    body: payload === undefined ? undefined : JSON.stringify(payload),
  }
}

export function merchant<T>(session: MerchantSession, endpoint: string, method = 'GET', payload?: unknown) {
  return request<T>('/api/merchant/' + endpoint,
    write(method, payload, method === 'GET' ? undefined : session, { 'X-Expected-Tenant': session.tenantId }))
}

export function paymentInfo(shop: string, signal?: AbortSignal) {
  return request<PaymentInfo>(`/api/public/shops/${encodeURIComponent(shop)}/payment-info`, { signal })
}

export function placeOrder(input: PlaceOrder, session?: SessionCsrf) {
  return request<BuyerOrder>(session ? '/api/customer/digital-orders' : '/api/public/orders', write('POST', input, session))
}

export const customerOrders = (signal?: AbortSignal) => request<BuyerOrder[]>('/api/customer/digital-orders', { signal })

export function buyerOrder(number: string, token?: string, signal?: AbortSignal) {
  const path = token ? '/api/public/orders/' : '/api/customer/digital-orders/'
  return request<BuyerOrder>(path + encodeURIComponent(number), {
    signal, ...(token ? { headers: { 'X-Guest-Query-Token': token } } : {}),
  })
}

export function markPaid(number: string, token?: string, session?: SessionCsrf) {
  const path = token ? '/api/public/orders/' : '/api/customer/orders/'
  return request<BuyerOrder>(path + encodeURIComponent(number) + '/mark-paid',
    write('POST', undefined, session, token ? { 'X-Guest-Query-Token': token } : {}))
}

export function orderHref(number?: string, shop?: string) {
  const base = shop ? '/digital.html?shop=' + encodeURIComponent(shop) : '/digital.html'
  return number ? base + '#order/' + encodeURIComponent(number) : base
}

export function newGuestToken() {
  const bytes = crypto.getRandomValues(new Uint8Array(32))
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

export function rememberToken(number: string, token: string) {
  try { sessionStorage.setItem('xinghe:guest-order:' + number, token) } catch { /* private browser storage */ }
}

export function rememberedToken(number: string) {
  try { return sessionStorage.getItem('xinghe:guest-order:' + number) || undefined } catch { return undefined }
}

export function buyerFields(raw?: string | null): BuyerField[] {
  if (!raw) return []
  try { return JSON.parse(raw) as BuyerField[] } catch { return [] }
}

export function message(error: unknown) {
  return error instanceof Error ? error.message : '请求失败，请重试'
}
