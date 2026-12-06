import type { MerchantSession, SessionCsrf } from '../product-api'

export type PaymentChannel = 'wechat_qr' | 'alipay_qr'
export type DeliveryMode = 'local_then_upstream' | 'upstream_api' | 'local_pool' | 'manual'
export type DeliveryKind = 'card_secret' | 'direct_recharge'
export type DigitalStatus = 'unpaid' | 'paid_pending_confirm' | 'fulfilling' | 'reconcile_required'
  | 'delivering' | 'fulfill_failed' | 'refund_pending' | 'delivered' | 'cancelled'

export const statusLabels: Record<DigitalStatus, string> = {
  unpaid: '待付款',
  paid_pending_confirm: '待店主核款',
  fulfilling: '采购处理中',
  reconcile_required: '店主核对中',
  delivering: '发货中',
  fulfill_failed: '需要店主处理',
  refund_pending: '退款处理中',
  delivered: '已发货',
  cancelled: '已取消',
}

export const channelNames: Record<PaymentChannel, string> = { wechat_qr: '微信支付', alipay_qr: '支付宝' }
export const modeNames: Record<DeliveryMode, string> = {
  local_then_upstream: '本地优先（缺货走上游）',
  upstream_api: '上游发货',
  local_pool: '本地卡密池',
  manual: '手动发货',
}

export interface BuyerField { name: string; label: string; required: boolean; placeholder?: string }
export interface PaymentInfo { wechatEnabled: boolean; alipayEnabled: boolean; paymentNotice: string; contactWechat: string; fixedAmount: boolean }
export interface Settings {
  wechatQrUrl: string | null; alipayQrUrl: string | null; paymentNotice: string; contactWechat: string
  notifyWebhookUrl: string | null; lowBalanceThresholdCents: number; backupNotifyWebhookUrl?: string; backupNotifyConfigured?: boolean
}

export type OrderCloseKind = 'expired' | 'merchant_cancelled' | 'refunded'

export const buyerProgressOptions = {
  checking: '商家正在核实订单',
  arranging_delivery: '商家正在安排交付',
  checking_refund: '商家正在核对退款进度',
}
export type BuyerProgressCode = keyof typeof buyerProgressOptions

export interface BuyerOrder {
  number: string; shopId: string; shopName: string; productId: string; itemName: string; variantName: string
  quantity: number; totalCents: number; status: DigitalStatus; paymentChannel: PaymentChannel; deliveryKind: DeliveryKind
  qrUrl: string | null; paymentNotice: string | null; contactWechat: string | null; deliverySecret: string | null
  deliveryNote: string | null; usageGuide: string | null; maskedRecipient: string | null; createdAt: string
  buyerMarkedPaidAt: string | null; confirmedPaidAt: string | null; deliveredAt: string | null
  paymentQrId: string | null; paymentReviewRequired: boolean; paymentExpiresAt: string
  buyerProgress?: string | null; nextReplyAt?: string | null
  merchantViewedAt: string | null; closedAt: string | null; closeKind: OrderCloseKind | null
}

export interface PublicOrderLookupView {
  orderNumber: string; status: DigitalStatus; productTitle: string; variantName: string
  quantity: number; totalCents: number; createdAt: string; paidReportedAt: string | null
  confirmedAt: string | null; deliveredAt: string | null; canViewSecretWithGuestToken: boolean
  buyerProgress?: string | null; nextReplyAt?: string | null
}

export interface MerchantOrder {
  number: string; shopId: string; productId: string; itemName: string; variantName: string; quantity: number
  totalCents: number; status: DigitalStatus; paymentChannel: PaymentChannel; buyerPhone: string
  deliveryMode: DeliveryMode; deliveryKind: DeliveryKind; buyerInputs: Record<string, string>; deliverySecret: string | null
  deliveryNote: string | null; createdAt: string; buyerMarkedPaidAt: string | null; confirmedPaidAt: string | null
  deliveredAt: string | null; verifiedBy: string | null; verificationNote: string | null; upstreamRequestNo: string | null
  upstreamTradeNo: string | null; upstreamCostCents: number | null; upstreamStatus: string | null; upstreamError: string | null
  resolvedBy: string | null; resolutionNote: string | null; paymentQrLabel: string | null
  exceptionStatus?: 'open' | 'claimed' | 'resolved' | null; exceptionKind?: string | null
  closedAt: string | null; closeKind: OrderCloseKind | null; cancelReason: string | null; refundPreviousStatus: DigitalStatus | null
}

export interface PlaceOrder {
  shopId: string; productId: string; variantId: string; quantity: number; phone: string; paymentChannel: PaymentChannel
  buyerInputs: Record<string, string>; requestId: string; guestQueryToken?: string; confirmedPrice: number
}
export interface UpstreamStatus { enabled: boolean; connected: boolean; shopName: string | null; balanceCents: number | null; error: string | null }
export type LocalCardStatus = 'available' | 'reserved' | 'sold' | (string & {})
export interface LocalCard {
  id: string
  shortId: string
  productId: string
  variantId: string | null
  secretPreview: string
  status: LocalCardStatus
  orderNumber: string | null
  createdAt: string
  reservedAt: string | null
  soldAt: string | null
}
export interface LocalCardPageCounts {
  available: number
  reserved: number
  sold: number
  scope: 'page'
}
export interface LocalCardPage {
  items: LocalCard[]
  truncated: boolean
  counts: LocalCardPageCounts
}
export interface LocalCardSecret {
  id: string
  secretText: string
}
export interface LocalCardBatchDeleteResult {
  deleted: number
  skipped: number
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

export function merchant<T>(session: MerchantSession, endpoint: string, method = 'GET', payload?: unknown, signal?: AbortSignal) {
  return request<T>('/api/merchant/' + endpoint, {
    ...write(method, payload, method === 'GET' ? undefined : session, { 'X-Expected-Tenant': session.tenantId }), signal,
  })
}

export function paymentInfo(shop: string, productId: string, variantId: string, signal?: AbortSignal) {
  const query = new URLSearchParams({ productId, variantId })
  return request<PaymentInfo>(`/api/public/shops/${encodeURIComponent(shop)}/payment-info?${query}`, { signal })
}

export function shopPaymentInfo(shop: string, signal?: AbortSignal) {
  return request<PaymentInfo>(`/api/public/shops/${encodeURIComponent(shop)}/payment-info`, { signal })
}

export type PaymentIssue = 'invalid' | 'network' | 'failed' | 'debited'
export const paymentIssueNames: Record<PaymentIssue, string> = {
  invalid: '收款码失效', network: '二维码加载失败／网络超时',
  failed: '支付失败', debited: '已扣款或不确定是否扣款',
}
export interface PaymentReceipt {
  receiptKey: string; legacyTransactionNo: string | null; receivedCents: number
  receivedAt: string | null; payerLabel: string | null; extraPayment: boolean
  outcome: 'confirmed' | 'late' | 'refunded'; refundReference: string | null; hasProof: boolean
}
export interface ReceiptCandidate {
  channel: PaymentChannel | null
  receivedAt: string | null
  receivedCents: number | null
  payerLabel: string | null
  warnings: string[]
}
export interface ParsedReceipt {
  candidates: ReceiptCandidate[]
  duplicateProof: boolean
  message: string | null
}
export interface PaymentReview {
  currentQrId: string | null
  attempts: { id: string; label: string; assignedAt: string }[]
  receipts: PaymentReceipt[]
  reports: { label: string; reason: PaymentIssue; count: number; reportedAt: string }[]
}

export function paymentAction<T>(number: string, action: 'switch-payment-qr' | 'payment-issue',
                                 payload: unknown, token?: string, session?: SessionCsrf) {
  const path = token ? '/api/public/orders/' : '/api/customer/digital-orders/'
  return request<T>(path + encodeURIComponent(number) + '/' + action,
    write('POST', payload, session, token ? { 'X-Guest-Query-Token': token } : {}))
}

export function placeOrder(input: PlaceOrder, session?: SessionCsrf) {
  return request<BuyerOrder>(session ? '/api/customer/digital-orders' : '/api/public/orders', write('POST', input, session))
}

export const listMyDigitalOrders = (signal?: AbortSignal) => request<BuyerOrder[]>('/api/customer/digital-orders', { signal })

export function lookupGuestProgress(input: { orderNumber: string; phone: string; shopSlug?: string }, signal?: AbortSignal) {
  return request<PublicOrderLookupView>('/api/public/orders/lookup', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(input),
    signal,
  })
}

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

export { newRequestId } from '../request-id'

export function buyerFields(raw?: string | null): BuyerField[] {
  if (!raw) return []
  try { return JSON.parse(raw) as BuyerField[] } catch { return [] }
}

export function message(error: unknown) {
  return error instanceof Error ? error.message : '请求失败，请重试'
}
