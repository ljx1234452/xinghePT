import { newRequestId } from '../request-id'
/**
 * 智能客服会话状态管理 Composable（支持平台总客服与指定店铺智能客服两种作用域）。
 * 核心职责：
 * 1. 消息流式发送（SSE）与乐观上屏（optimisticUser）、增量文本拼接（streamingText / streamingStatus）；
 * 2. 发送与转人工的发件箱幂等去重（outbox / transferOutbox 复用同一 requestId，防止网络抖动重复生成回复或工单）；
 * 3. 并发竞态防护（refreshVersion 隔离过期轮询响应，selection 隔离切换对话后的在途请求）；
 * 4. SSE 客服变更通知 + 5s 可见性轮询同步多端状态。
 */
import { computed, onMounted, onUnmounted, shallowRef } from 'vue'
import type { SessionCsrf } from '../product-api'
import type { AssistantConversation, AssistantMessage, AssistantSend, AssistantShopStatus, AssistantThread, AssistantTransfer } from './assistant'
import { createAssistantThread, deleteAssistantThread, listAssistantThreads, loadAssistantMessages, loadAssistantShop, OrderRequestError, sendAssistantMessageStream, transferAssistant } from './live-api'
import { subscribeSupportUpdates } from './support-events'

export function useAssistantChat(session: SessionCsrf, shopId?: string) {
  const shop = shallowRef<AssistantShopStatus>()
  const messages = shallowRef<AssistantMessage[]>([])
  const conversations = shallowRef<AssistantConversation[]>([])
  const threadId = shallowRef<string>()
  const older = shallowRef(false)
  const busy = shallowRef(false)
  const sending = shallowRef(false)
  const transferring = shallowRef(false)
  const changing = shallowRef(false)
  const loading = shallowRef(true)
  const error = shallowRef('')
  // 记录最近一次可重试的失败提问（5xx、网络中断或 409 冲突），供顶部横幅一键重试
  const failedSend = shallowRef<Pick<AssistantSend, 'text' | 'focusedOrderNumber' | 'selectedOrderNumber' | 'productId'> | null>(null)
  // 服务端尚未返回 start 帧前的本地乐观用户消息气泡（负时间戳作为临时 ID）
  const optimisticUser = shallowRef<AssistantMessage | null>(null)
  // 当前正在通过 SSE 接收增量 token 的 Agent 消息 ID、累积正文与阶段状态提示
  const streamingMessageId = shallowRef<number | null>(null)
  const streamingText = shallowRef('')
  const streamingStatus = shallowRef('')
  const pending = computed(() => messages.value.slice().reverse().find(message => message.status === 'pending'))
  // 向上翻页加载历史消息的最小消息 ID 游标
  let cursor: number | undefined
  let disposed = false
  // 刷新代数计数器：丢弃晚到的旧 refresh 响应，避免覆盖新会话状态
  let refreshVersion = 0
  // 会话切换代数计数器：切换/清空对话时递增，使在途的流式回调、分页请求自动失效
  let selection = 0
  // 提问与转人工的幂等发件箱：相同参数重试时复用同一个 requestId，成功后清空
  let outbox: AssistantSend | undefined
  let transferOutbox: AssistantTransfer | undefined
  // 创建新对话时的幂等客户端 UUID 及在途 Promise 锁
  let newThreadId: string | undefined
  let creating: Promise<AssistantThread> | undefined
  let unsubscribe: (() => void) | undefined
  let timer: ReturnType<typeof setInterval>

  // 按消息 ID 合并增量消息，保护已完成状态与已绑定的转人工线程 ID 不被滞后的旧快照回退覆盖
  function merge(incoming: AssistantMessage[]) {
    const known = new Map(messages.value.map(message => [message.id, message]))
    for (const message of incoming) {
      const original = known.get(message.id)
      if (original?.status !== 'pending' && original && message.status === 'pending') continue
      if (original?.handoffThreadId && !message.handoffThreadId) continue
      known.set(message.id, message)
    }
    messages.value = [...known.values()].sort((a, b) => a.id - b.id)
  }

  function showError(cause: unknown) {
    error.value = cause instanceof Error ? cause.message : '智能客服暂时无法更新，请重试。'
  }

  // 拉取对话列表、店铺开关状态及当前活动会话的最新消息页
  async function refresh() {
    const version = ++refreshVersion
    const id = threadId.value
    try {
      const [threads, scope] = await Promise.all([
        listAssistantThreads(shopId), shopId ? loadAssistantShop(shopId) : undefined,
      ])
      if (disposed || version !== refreshVersion) return
      const activeId = shopId && !id ? threads[0]?.id : id
      const page = !shopId || activeId ? await loadAssistantMessages(activeId) : null
      if (disposed || version !== refreshVersion) return
      if (page?.thread && (page.thread.shopId ?? undefined) !== shopId) throw new Error('会话与当前店铺不匹配。')
      shop.value = scope
      conversations.value = threads
      threadId.value = page?.thread?.id
      if (page) {
        merge(page.messages)
        busy.value = page.busy
        if (cursor === undefined) {
          cursor = page.messages[0]?.id
          older.value = page.older
        }
      }
    } catch (cause) {
      if (disposed || version !== refreshVersion) return
      // 当前选中的会话已在其他终端删除时自动回退到默认会话
      if (id && cause instanceof OrderRequestError && cause.status === 404) {
        await select()
      } else showError(cause)
    }
    finally { if (!disposed && version === refreshVersion) loading.value = false }
  }

  // 向前分页加载更早的历史消息
  async function earlier() {
    if (cursor === undefined || loading.value) return
    const current = selection
    loading.value = true
    error.value = ''
    try {
      const page = await loadAssistantMessages(threadId.value, cursor)
      if (disposed || current !== selection) return
      merge(page.messages)
      cursor = page.messages[0]?.id ?? cursor
      older.value = page.older
    } catch (cause) { if (!disposed && current === selection) showError(cause) }
    finally { if (!disposed && current === selection) loading.value = false }
  }

  // 店铺智能客服模式下，首次提问或转人工前确保已幂等创建归属该店铺的会话线程
  async function ensureShopThread() {
    if (!shopId || threadId.value) return true
    const current = selection
    newThreadId ??= newRequestId()
    const request = creating ??= createAssistantThread(session, newThreadId, shopId)
    try {
      const thread = await request
      if (disposed || current !== selection) return false
      acceptThread(thread.id)
      newThreadId = undefined
      return true
    } catch (cause) {
      if (!disposed && current === selection) showError(cause)
      return false
    } finally {
      if (creating === request) creating = undefined
    }
  }

  // 发送顾客提问并消费 SSE 流式响应；freshRequest=true 用于历史失败消息重新发起独立请求
  async function send(text: string, focusedOrderNumber?: string, selectedOrderNumber?: string, freshRequest = false, productId?: string) {
    if (!text || sending.value || transferring.value || changing.value || busy.value) return
    if (shopId && !threadId.value && !await ensureShopThread()) return
    if (disposed || sending.value || transferring.value || changing.value || busy.value) return
    const current = selection
    if (freshRequest) outbox = undefined
    if (outbox && !outbox.threadId) outbox.threadId = threadId.value
    // 当内容或上下文变化时重新分配幂等 requestId，否则复用原 outbox 以支持安全重试
    if (!outbox || outbox.text !== text || outbox.focusedOrderNumber !== focusedOrderNumber
        || outbox.selectedOrderNumber !== selectedOrderNumber || outbox.threadId !== threadId.value || outbox.productId !== productId) {
      outbox = { requestId: newRequestId(), text, focusedOrderNumber, selectedOrderNumber, threadId: threadId.value, productId }
    }
    sending.value = true
    error.value = ''
    failedSend.value = null
    // 先渲染乐观用户气泡与“正在思考…”占位，待收到 SSE start 帧后无缝切换为真实落库消息
    optimisticUser.value = {
      id: -Date.now(),
      requestId: outbox.requestId,
      sender: 'customer',
      status: 'completed',
      text,
      orderNumber: selectedOrderNumber ?? focusedOrderNumber ?? null,
      handoffThreadId: null,
      sentAt: Date.now(),
      payload: null,
    }
    streamingMessageId.value = null
    streamingText.value = ''
    streamingStatus.value = '正在思考…'
    try {
      const result = await sendAssistantMessageStream(session, outbox, {
        onStart: data => {
          if (disposed || current !== selection) return
          optimisticUser.value = null
          acceptThread(data.thread.id)
          merge([data.userMessage, data.agentMessage])
          streamingMessageId.value = data.agentMessage.id
        },
        onStatus: status => {
          if (disposed || current !== selection) return
          streamingStatus.value = status
        },
        onToken: content => {
          if (disposed || current !== selection) return
          streamingText.value += content
        },
      })
      if (disposed || current !== selection) return
      optimisticUser.value = null
      streamingMessageId.value = null
      streamingText.value = ''
      streamingStatus.value = ''
      acceptThread(result.thread.id)
      merge([result.userMessage, result.agentMessage])
      outbox = undefined
      return result
    } catch (cause) {
      if (!disposed && current === selection) {
        showError(cause)
        // 4xx（除 409 并发冲突外）属于不可重试的请求校验/权限错误，直接清理发件箱；其余错误保留重试入口
        if (cause instanceof OrderRequestError && cause.status < 500 && cause.status !== 409) {
          outbox = undefined
          failedSend.value = null
        } else {
          failedSend.value = { text, focusedOrderNumber, selectedOrderNumber, productId }
        }
      }
      return
    } finally {
      optimisticUser.value = null
      streamingMessageId.value = null
      streamingText.value = ''
      streamingStatus.value = ''
      sending.value = false
      // 无论成功或断流，结束后对齐一次服务端持久化状态
      if (!disposed) void refresh()
    }
  }

  async function retry() {
    const target = failedSend.value
    if (!target) return
    return send(target.text, target.focusedOrderNumber, target.selectedOrderNumber, false, target.productId)
  }

  // 请求将当前咨询转接至指定店铺人工客服，返回创建/复用的 SupportThread
  async function handoff(input: Omit<AssistantTransfer, 'requestId' | 'threadId'>) {
    if (transferring.value || changing.value) return
    if (shopId && !threadId.value && !await ensureShopThread()) return
    if (disposed || transferring.value || changing.value) return
    const current = selection
    if (transferOutbox && !transferOutbox.threadId) transferOutbox.threadId = threadId.value
    if (!transferOutbox || transferOutbox.shopId !== input.shopId
        || transferOutbox.orderNumber !== input.orderNumber || transferOutbox.productId !== input.productId
        || transferOutbox.originalRequestId !== input.originalRequestId
        || transferOutbox.threadId !== threadId.value) {
      transferOutbox = { ...input, requestId: newRequestId(), threadId: threadId.value }
    }
    transferring.value = true
    error.value = ''
    try {
      const result = await transferAssistant(session, transferOutbox)
      if (disposed || current !== selection) return
      acceptThread(result.thread.id)
      merge([result.assistantMessage])
      transferOutbox = undefined
      return result.handoffThread
    } catch (cause) { if (!disposed && current === selection) showError(cause) }
    finally {
      transferring.value = false
      if (!disposed) void refresh()
    }
  }

  // 绑定服务端确认的会话 ID；若与原会话不同则重置本地消息栈，若是首次落库则推进 refreshVersion 屏障
  function acceptThread(id: string) {
    if (threadId.value && threadId.value !== id) clearMessages()
    else if (!threadId.value) ++refreshVersion
    threadId.value = id
  }

  function clearMessages() {
    ++selection
    ++refreshVersion
    messages.value = []
    failedSend.value = null
    optimisticUser.value = null
    streamingMessageId.value = null
    streamingText.value = ''
    streamingStatus.value = ''
    cursor = undefined
    older.value = false
    busy.value = false
    outbox = undefined
    transferOutbox = undefined
  }

  async function select(id?: string) {
    clearMessages()
    threadId.value = id
    loading.value = true
    error.value = ''
    await refresh()
  }

  async function open(id: string) {
    if (!id || id === threadId.value || sending.value || transferring.value || changing.value) return false
    await select(id)
    return !disposed
  }

  async function create() {
    if (sending.value || transferring.value || changing.value || creating) return false
    changing.value = true
    error.value = ''
    newThreadId ??= newRequestId()
    try {
      const thread = await createAssistantThread(session, newThreadId, shopId)
      newThreadId = undefined
      if (!disposed) await select(thread.id)
      return !disposed
    } catch (cause) {
      if (!disposed) showError(cause)
      return false
    } finally { changing.value = false }
  }

  async function remove(id: string) {
    if (sending.value || transferring.value || changing.value || id !== threadId.value) return false
    changing.value = true
    error.value = ''
    try {
      await deleteAssistantThread(session, id)
      if (disposed) return false
      conversations.value = conversations.value.filter(thread => thread.id !== id)
      if (id === threadId.value) await select()
      return !disposed
    } catch (cause) {
      if (!disposed) showError(cause)
      return false
    } finally { changing.value = false }
  }

  // 仅在标签页前台可见且未处于流式发送中时执行后台静默同步
  const visibleRefresh = () => { if (!document.hidden && !sending.value) void refresh() }
  onMounted(() => {
    void refresh()
    unsubscribe = subscribeSupportUpdates('customer', visibleRefresh)
    timer = setInterval(visibleRefresh, 5_000)
    document.addEventListener('visibilitychange', visibleRefresh)
  })
  onUnmounted(() => {
    disposed = true
    clearInterval(timer)
    unsubscribe?.()
    document.removeEventListener('visibilitychange', visibleRefresh)
  })
  return { shop, conversations, threadId, messages, older, busy, sending, transferring, changing, loading, pending, error,
    failedSend, optimisticUser, streamingMessageId, streamingText, streamingStatus,
    earlier, send, retry, handoff, create, open, remove, refresh }
}
