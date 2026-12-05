/**
 * 真实后端 HTTP / SSE 接口封装层。
 * 覆盖顾客认证、地址簿、购物车、订单生命周期、售后工单、人工客服会话及智能客服流式问答（SSE POST）。
 */
import type { ActionDraftCard, AssistantConversation, AssistantShopStatus, AssistantMessage, AssistantPage, AssistantSend, AssistantThread, AssistantTransfer } from './assistant'
import { loginBlockMessage, postSessionForm, submitLogin, type MerchantSession, type SessionCsrf } from '../product-api'
import type { Address, CartAdd, CartItem, CartSelection, CheckoutRequest, OrderAction, OrderView, Role, SavedAddress } from './model'
import type { AfterSaleAction, AfterSaleApplication, AfterSaleTicket } from './after-sales'
import type { SentSupportMessage, SupportPage, SupportRecipient, SupportSend, SupportThread } from './support'

export type CustomerSession = SessionCsrf & { nickname: string; email: string | null; maskedEmail: string | null }
export type EmailCaptcha = { challengeId: string; image: string }
// 结构化业务请求异常：额外携带下单冲突时的最新单价（latestPrice/latestPrices）或剩余库存（available）供前端原地更新确认
export class OrderRequestError extends Error {
  constructor(readonly status: number, message: string, readonly latestPrice?: number, readonly available?: number, readonly latestPrices?: Record<string, number>) {
    super(message)
  }
}

// 统一响应状态检查：解析 Problem JSON 详情并按状态码映射兜底中文提示
async function checked(response: Response) {
  if (response.ok) return response
  const problem = await response.json().catch(() => null) as { detail?: string; latestPrice?: number; available?: number; latestPrices?: Record<string, number> } | null
  throw new OrderRequestError(response.status, problem?.detail || ({
    401: '请重新登录后继续。', 403: '会话校验失败，请刷新页面后重试。', 404: '找不到该订单。',
    429: '请求过于频繁，请稍后再试。',
  } as Record<number, string>)[response.status] || '请求失败，请重试。', problem?.latestPrice, problem?.available, problem?.latestPrices)
}

async function json<T>(path: string, init?: RequestInit): Promise<T> {
  return (await checked(await fetch(path, { cache: 'no-store', ...init }))).json()
}

// 构造带 CSRF 令牌及可选商家租户断言头（X-Expected-Tenant，防止多店铺切换串租户）的写请求配置
function write(session: SessionCsrf, body: object, tenant?: string): RequestInit {
  return {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [session.csrfHeader]: session.csrfToken, ...(tenant ? { 'X-Expected-Tenant': tenant } : {}) },
    body: JSON.stringify(body),
  }
}

// 顾客会话探测：未登录（401）返回 null，不视为异常
export async function getCustomerSession(signal?: AbortSignal) {
  const response = await fetch('/api/customer/session', { cache: 'no-store', signal })
  return response.status === 401 ? null : (await checked(response)).json() as Promise<CustomerSession>
}

// 顾客注册与登录：注册成功后紧接着执行表单登录并拉取最新会话与 CSRF 令牌
export async function authenticate(input: { username: string; nickname: string; password: string }, register: boolean) {
  if (register) {
    const csrf = await json<SessionCsrf>('/api/customer/csrf')
    await checked(await fetch('/api/customer/register', write(csrf, input)))
  }
  const response = await submitLogin('/api/customer/login', '/api/customer/csrf', input.username, input.password)
  const blocked = loginBlockMessage(response)
  if (blocked) throw new OrderRequestError(response.status, blocked)
  if (response.status === 401) throw new Error('用户名或密码有误，请重试。')
  await checked(response)
  const session = await getCustomerSession()
  if (!session) throw new Error('登录会话已失效，请重试。')
  return session
}

export async function fetchEmailCaptcha(signal?: AbortSignal) {
  return json<EmailCaptcha>('/api/customer/auth/captcha', { signal })
}

async function customerCsrf() {
  return json<SessionCsrf>('/api/customer/csrf')
}

export async function sendEmailLoginOtp(input: { email: string; captchaId: string; captchaAnswer: string }) {
  const session = await customerCsrf()
  return json<{ challengeId: string; cooldownSeconds: number }>('/api/customer/auth/email/send', write(session, input))
}

export async function verifyEmailLoginOtp(input: { email: string; challengeId: string; code: string }) {
  const session = await customerCsrf()
  const response = await checked(await fetch('/api/customer/auth/email/verify', write(session, input)))
  // OTP verification rotates both the customer session ID and CSRF token; read the newly persisted context.
  const current = await getCustomerSession()
  if (!current) throw new Error('登录会话已失效，请重试。')
  return current
}

export async function sendEmailBindOtp(session: CustomerSession, input: {
  email: string; currentPassword: string; captchaId: string; captchaAnswer: string
}) {
  return json<{ challengeId: string; cooldownSeconds: number }>('/api/customer/email/bind/send', write(session, input))
}

export async function verifyEmailBindOtp(session: CustomerSession, input: { email: string; challengeId: string; code: string }) {
  return json<{ email: string; maskedEmail: string }>('/api/customer/email/bind/verify', write(session, input))
}

export async function claimGuestDigitalOrder(session: CustomerSession, input: { orderNumber: string; guestQueryToken: string }) {
  await checked(await fetch('/api/customer/digital-orders/claim', write(session, input)))
}

export async function signOut(session: CustomerSession) {
  await checked(await postSessionForm('/api/customer/logout', session))
}

// ==================== 收货地址簿接口 ====================
const addressPath = '/api/customer/addresses'

export function listAddresses() {
  return json<SavedAddress[]>(addressPath)
}

export function saveAddress(session: CustomerSession, address: Address, id?: string) {
  return json<SavedAddress>(id ? `${addressPath}/${encodeURIComponent(id)}` : addressPath, {
    ...write(session, address), method: id ? 'PUT' : 'POST',
  })
}

export async function deleteAddress(session: CustomerSession, id: string) {
  await checked(await fetch(`${addressPath}/${encodeURIComponent(id)}`, {
    method: 'DELETE', headers: { [session.csrfHeader]: session.csrfToken },
  }))
}

// ==================== 购物车与结算接口 ====================
type OrderData = Omit<OrderView, 'image' | 'variantName'> & { variantName?: string | null }
const display = (order: OrderData): OrderView => ({ ...order, image: '', variantName: order.variantName ?? '' })
const path = (role: Role, number?: string) => `/api/${role}/orders${number ? '/' + encodeURIComponent(number) : ''}`
const cartPath = '/api/customer/cart'
export const listCart = () => json<CartItem[]>(cartPath)
export const addCartItem = (session: CustomerSession, { shopId, productId, variantId, quantity, requestId }: CartAdd) =>
  json<CartItem>(`${cartPath}/items`, write(session, { shopId, productId, variantId, quantity, requestId }))
export const updateCartItem = (session: CustomerSession, id: string, quantity: number) =>
  json<CartItem>(`${cartPath}/items/${encodeURIComponent(id)}`, { ...write(session, { quantity }), method: 'PUT' })
export async function removeCartItem(session: CustomerSession, id: string) {
  await checked(await fetch(`${cartPath}/items/${encodeURIComponent(id)}`, { method: 'DELETE', headers: { [session.csrfHeader]: session.csrfToken } }))
}
export async function placeCart(session: CustomerSession, requestId: string, shopId: string, delivery: Address, items: CartSelection[]) {
  return display(await json<OrderData>(`${cartPath}/checkout`, write(session, { requestId, shopId, delivery, items })))
}
const merchantHeaders = (merchant?: MerchantSession): RequestInit => merchant ? { headers: { 'X-Expected-Tenant': merchant.tenantId } } : {}

// ==================== 售后工单接口（顾客端申请 & 商家端受理/裁决） ====================
const afterSalesPath = '/api/merchant/after-sales'
export const listCustomerAfterSales = (order: string) => json<AfterSaleTicket[]>(`${path('customer', order)}/after-sales`)
export const createAfterSale = (session: CustomerSession, order: string, input: AfterSaleApplication) =>
  json<AfterSaleTicket>(`${path('customer', order)}/after-sales`, write(session, input))
export const listMerchantAfterSales = (session: MerchantSession) => json<AfterSaleTicket[]>(afterSalesPath, merchantHeaders(session))
export const loadMerchantAfterSale = (session: MerchantSession, id: string) =>
  json<AfterSaleTicket>(`${afterSalesPath}/${encodeURIComponent(id)}`, merchantHeaders(session))
export const updateAfterSale = (session: MerchantSession, id: string, action: AfterSaleAction) =>
  json<AfterSaleTicket>(`${afterSalesPath}/${encodeURIComponent(id)}`, write(session, action, session.tenantId))

// ==================== 人工客服会话与消息接口 ====================
type SupportSession = SessionCsrf & { tenantId?: string }
const supportPath = (role: Role) => `/api/${role}/support`
function supportRead(session: SupportSession): RequestInit {
  return session.tenantId ? { headers: { 'X-Expected-Tenant': session.tenantId } } : {}
}
export const listSupportThreads = (role: Role, session: SupportSession) => json<SupportThread[]>(supportPath(role), supportRead(session))
export const listSupportRecipients = (session: SupportSession) =>
  json<SupportRecipient[]>(supportPath('merchant') + '/recipients', supportRead(session))
export async function loadCustomerUnread() {
  const response = await fetch(`${supportPath('customer')}/unread`, { cache: 'no-store' })
  if (response.status === 401) return null
  return (await (await checked(response)).json() as { unread: number }).unread
}
// 支持基于消息 ID 的双向增量游标：before 拉取更早历史，after 拉取最新未同步消息
export function loadSupportMessages(role: Role, session: SupportSession, id: string, cursor?: { before: number } | { after: number }) {
  const query = cursor ? 'before' in cursor ? '?before=' + cursor.before : '?after=' + cursor.after : ''
  return json<SupportPage>(`${supportPath(role)}/${encodeURIComponent(id)}/messages${query}`, supportRead(session))
}
export function sendSupportMessage(role: Role, session: SupportSession, input: SupportSend) {
  if (role === 'customer') return json<SentSupportMessage>(`${supportPath(role)}/send`, write(session, input))
  const { threadId, customerId, requestId, text } = input
  const path = threadId ? `${encodeURIComponent(threadId)}/messages` : 'send'
  return json<SentSupportMessage>(`${supportPath(role)}/${path}`,
    write(session, { requestId, text, customerId }, session.tenantId))
}
export const markSupportRead = (role: Role, session: SupportSession, id: string, lastMessageId: number) =>
  json<SupportThread>(`${supportPath(role)}/${encodeURIComponent(id)}/read`, write(session, { lastMessageId }, session.tenantId))
export const closeSupportThread = (session: SupportSession, id: string, lastMessageId: number) =>
  json<SupportThread>(`${supportPath('merchant')}/${encodeURIComponent(id)}/close`, write(session, { lastMessageId }, session.tenantId))
export async function deleteSupportThread(role: Role, session: SupportSession, id: string, lastMessageId: number) {
  await checked(await fetch(`${supportPath(role)}/${encodeURIComponent(id)}?lastMessageId=${lastMessageId}`, {
    method: 'DELETE', headers: write(session, {}, session.tenantId).headers,
  }))
}

// ==================== 订单查询与状态流转接口 ====================
export async function listOrders(role: Role, merchant?: MerchantSession) {
  return (await json<OrderData[]>(path(role), merchantHeaders(merchant))).map(display)
}
export async function loadOrder(role: Role, number: string, merchant?: MerchantSession) {
  return display(await json<OrderData>(path(role, number), merchantHeaders(merchant)))
}
export async function place(session: CustomerSession, productId: string, input: CheckoutRequest) {
  const { optionId, ...fields } = input
  return display(await json<OrderData>(path('customer'), write(session, {
    ...fields, productId, variantId: optionId === 'single' ? null : optionId,
  })))
}
// 统一订单动作入口：顾客取消/确认收货、商家发货/直接取消/审批顾客取消申请
export async function changeOrder(role: Role, session: SessionCsrf, number: string, action: OrderAction, tenant?: string) {
  if (action.type === 'approve-cancel' || action.type === 'reject-cancel') {
    return display(await json<OrderData>(`${path(role, number)}/cancel-request`, write(session, {
      action: action.type === 'approve-cancel' ? 'approve' : 'reject', requestId: action.requestId,
      reason: action.type === 'reject-cancel' ? action.reason : undefined,
    }, tenant)))
  }
  let body: object = {}
  if (action.type === 'ship') body = action.shipping
  if (action.type === 'cancel') body = { reason: action.reason }
  return display(await json<OrderData>(`${path(role, number)}/${action.type}`, write(session, body, tenant)))
}

// ==================== 智能客服问答、二次确认动作与 SSE 流式解析 ====================
const assistantPath = '/api/customer/assistant'
export const confirmAssistantAction = (session: SessionCsrf, draftId: string) =>
  json<ActionDraftCard>(`${assistantPath}/actions/${encodeURIComponent(draftId)}/confirm`, write(session, {}))
export const cancelAssistantAction = (session: SessionCsrf, draftId: string) =>
  json<ActionDraftCard>(`${assistantPath}/actions/${encodeURIComponent(draftId)}/cancel`, write(session, {}))
export function loadAssistantMessages(threadId?: string, before?: number) {
  const query = new URLSearchParams()
  if (threadId) query.set('threadId', threadId)
  if (before !== undefined) query.set('before', String(before))
  return json<AssistantPage>(assistantPath + '/messages?' + query)
}
export type AssistantSent = {
  thread: AssistantThread
  userMessage: AssistantMessage
  agentMessage: AssistantMessage
  handoffThread: SupportThread | null
}
export type AssistantStreamCallbacks = {
  onStart?: (data: AssistantSent) => void
  onStatus?: (status: string) => void
  onToken?: (content: string) => void
}
export const sendAssistantMessage = (session: SessionCsrf, input: AssistantSend) =>
  json<AssistantSent>(assistantPath + '/send', write(session, input))
/**
 * 通过 fetch POST + ReadableStream 解析智能客服 SSE 事件流（text/event-stream）。
 * 按 `\n\n` 帧边界切分缓冲区，依次分发 start（建单回执）、status（工具调用阶段提示）、
 * token（增量生成文本）、done（最终完整消息与结构化卡片载荷）与 error 帧。
 */
export async function sendAssistantMessageStream(
  session: SessionCsrf,
  input: AssistantSend,
  callbacks: AssistantStreamCallbacks = {},
): Promise<AssistantSent> {
  const init = write(session, input)
  const response = await checked(await fetch(assistantPath + '/send/stream', {
    cache: 'no-store',
    ...init,
    headers: { ...(init.headers as Record<string, string>), Accept: 'text/event-stream' },
  }))
  if (!response.body) {
    throw new Error('当前浏览器不支持流式响应，请刷新重试。')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let finalResult: AssistantSent | undefined

  // 解析单个 SSE 帧（跳过空行与 `:` 心跳注释行，拼接多行 data JSON）
  const dispatchFrame = (frame: string) => {
    let eventName = 'message'
    const dataLines: string[] = []
    for (const rawLine of frame.split('\n')) {
      const line = rawLine.trimEnd()
      if (!line || line.startsWith(':')) continue
      if (line.startsWith('event:')) eventName = line.slice(6).trim()
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart())
    }
    if (!dataLines.length) return
    const payload = JSON.parse(dataLines.join('\n')) as Record<string, unknown>
    if (eventName === 'start') {
      callbacks.onStart?.(payload as unknown as AssistantSent)
    } else if (eventName === 'status' && typeof payload.status === 'string') {
      callbacks.onStatus?.(payload.status)
    } else if (eventName === 'token' && typeof payload.content === 'string') {
      callbacks.onToken?.(payload.content)
    } else if (eventName === 'done') {
      finalResult = payload as unknown as AssistantSent
    } else if (eventName === 'error') {
      throw new Error(typeof payload.detail === 'string' ? payload.detail : '智能客服暂时无法回复，请重试。')
    }
  }

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (value) buffer += decoder.decode(value, { stream: !done }).replace(/\r\n/g, '\n')
      let boundary = buffer.indexOf('\n\n')
      while (boundary !== -1) {
        const frame = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        if (frame.trim()) dispatchFrame(frame)
        boundary = buffer.indexOf('\n\n')
      }
      if (done) {
        const tail = (buffer + decoder.decode()).trim()
        if (tail) dispatchFrame(tail)
        break
      }
    }
  } finally {
    reader.releaseLock()
  }

  // 流正常关闭但未收到 done 终态帧时视为半途断连，交由调用方触发消息重同步
  if (!finalResult) {
    throw new Error('智能客服连接中断，正在同步最新消息。')
  }
  return finalResult
}
export const transferAssistant = (session: SessionCsrf, input: AssistantTransfer) =>
  json<{ thread: AssistantThread; assistantMessage: AssistantMessage; handoffThread: SupportThread }>(assistantPath + '/handoff', write(session, input))
const assistantThreads = assistantPath + '/threads'
const shopQuery = (shopId?: string) => shopId ? '?' + new URLSearchParams({ shopId }) : ''
export const loadAssistantShop = (shopId: string) => json<AssistantShopStatus>(assistantPath + '/shop' + shopQuery(shopId))
export const listAssistantThreads = (shopId?: string) => json<AssistantConversation[]>(assistantThreads + shopQuery(shopId))
export const createAssistantThread = (session: SessionCsrf, id: string, shopId?: string) =>
  json<AssistantThread>(`${assistantThreads}/${encodeURIComponent(id)}${shopQuery(shopId)}`, { ...write(session, {}), method: 'PUT' })
export async function deleteAssistantThread(session: SessionCsrf, id: string) {
  await checked(await fetch(`${assistantThreads}/${encodeURIComponent(id)}`, {
    method: 'DELETE', headers: { [session.csrfHeader]: session.csrfToken },
  }))
}
