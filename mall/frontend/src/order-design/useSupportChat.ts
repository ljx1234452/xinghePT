import { newRequestId } from '../request-id'
/**
 * 人工客服会话状态管理 Composable（同时支持顾客端、商家客服工作台及 AssistantPane 内嵌人工对话模式）。
 * 核心机制：
 * - 增量游标同步（syncedThrough -> after 游标循环追平到 thread.lastMessage，避免把未确认中间消息漏掉）；
 * - 历史截断水位线（thread.historyAfter 过滤已被单侧删除的旧消息）；
 * - 发件箱幂等（outbox 缓存 requestId）与切换会话竞态计数（selection）；
 * - SSE 推送事件（subscribeSupportUpdates）+ 定时轮询 + refreshPending 队列合并忙时刷新。
 */
import { computed, onMounted, onUnmounted, shallowRef, watch } from 'vue'
import type { SessionCsrf } from '../product-api'
import { closeSupportThread, deleteSupportThread, listSupportThreads, loadSupportMessages, markSupportRead, OrderRequestError, sendSupportMessage } from './live-api'
import type { Role } from './model'
import { customerSupportReadEvent, type SupportEntry, type SupportMessage, type SupportSend, type SupportThread } from './support'
import { subscribeSupportUpdates, supportPollInterval } from './support-events'

export function useSupportChat(role: Role, session: SessionCsrf & { tenantId?: string }, initialEntry?: SupportEntry,
  sessionError?: (cause: unknown) => Promise<boolean>, isConversationVisible = () => true,
  options: { conversationOnly?: boolean; pollInterval?: number } = {}) {
  const threads = shallowRef<SupportThread[]>([])
  const selected = shallowRef<SupportThread>()
  const entry = shallowRef(initialEntry)
  const messages = shallowRef<SupportMessage[]>([])
  const listLoading = shallowRef(true)
  const loading = shallowRef(false)
  const older = shallowRef(false)
  const busy = shallowRef(false)
  const syncing = shallowRef(false)
  const error = shallowRef('')
  const syncWarning = shallowRef('')
  const draft = shallowRef('')
  // 已连续同步完备的最大消息 ID 水位线（不含本地刚发出但中间可能夹有他人消息的空洞回执）
  const syncedThrough = shallowRef<number>()
  const tail = computed(() => syncedThrough.value ?? 0)
  let beforeCursor: number | undefined
  let outbox: SupportSend | undefined
  // 会话选择代数：每次打开、重置、结束或删除会话时递增，丢弃过期的异步响应
  let selection = 0
  let disposed = false
  // 当正在发送/加载时收到 SSE 或定时器刷新信号，先记为挂起，待空闲时立即补刷一次
  let refreshPending = false
  let timer: ReturnType<typeof setInterval>
  let unsubscribe: (() => void) | undefined

  async function showError(cause: unknown) {
    if (disposed || await sessionError?.(cause)) return
    error.value = cause instanceof Error ? cause.message : '咨询暂时无法更新，请重试。'
  }

  async function showSyncWarning(cause: unknown, current: number) {
    if (disposed || current !== selection || await sessionError?.(cause)) return
    if (disposed || current !== selection) return
    if (cause instanceof OrderRequestError && cause.status === 404 && selected.value) {
      threads.value = threads.value.filter(item => item.id !== selected.value?.id)
      reset()
      syncWarning.value = '该对话已不可查看。'
    } else syncWarning.value = '消息同步暂时失败，可以点击「刷新」重试。'
  }

  // 更新列表中的会话摘要，并在 historyAfter 推进时裁剪本地已清除的历史消息
  function update(thread: SupportThread) {
    threads.value = [thread, ...threads.value.filter(item => item.id !== thread.id)].sort((a, b) => b.lastMessage - a.lastMessage)
    if (selected.value?.id !== thread.id) return
    if (thread.historyAfter > selected.value.historyAfter) {
      messages.value = messages.value.filter(message => message.id > thread.historyAfter)
      beforeCursor = messages.value[0]?.id
      older.value = false
    }
    selected.value = thread
  }

  function reset(next?: SupportEntry) {
    ++selection
    selected.value = undefined
    entry.value = next
    resetHistory()
    draft.value = ''
    outbox = undefined
    error.value = ''
    syncWarning.value = ''
    loading.value = false
  }

  function resetHistory() {
    messages.value = []
    older.value = false
    syncedThrough.value = undefined
    beforeCursor = undefined
  }

  function mergeMessages(incoming: SupportMessage[]) {
    const known = new Set(messages.value.map(message => message.id))
    const additions = incoming.filter(message => !known.has(message.id))
    if (additions.length) messages.value = [...messages.value, ...additions].sort((a, b) => a.id - b.id)
  }

  // 仅当会话面板真实可见且页面处于前台时，上报已读水位并派发顾客端未读数更新事件
  async function markVisible(thread: SupportThread, current: number) {
    if (!thread.unread || !tail.value || !isConversationVisible() || document.visibilityState !== 'visible') return
    const updated = await markSupportRead(role, session, thread.id, tail.value)
    if (role === 'customer') window.dispatchEvent(new Event(customerSupportReadEvent))
    if (!disposed && current === selection) update(updated)
  }

  async function open(thread: SupportThread, next?: SupportEntry) {
    if (busy.value) return
    reset(next)
    selected.value = thread
    const current = selection
    loading.value = true
    try {
      await refreshMessages(thread.id, current)
    } catch (cause) { await showSyncWarning(cause, current) }
    finally { if (current === selection) loading.value = false }
  }

  // 根据入口上下文发起咨询：若非强制新建且该店铺已有未结束会话，则直接打开既有活跃会话
  async function start(next: SupportEntry) {
    if (busy.value) return
    if (next.newThread) {
      reset(next)
      return
    }
    const active = threads.value.find(thread => thread.shopId === next.shopId && thread.status !== 'closed')
    if (active) await open(active, next)
    else reset(next)
  }

  // 循环按 after 游标增量拉取新消息，直至追平服务端最新消息 ID（thread.lastMessage），再触发已读标记
  async function refreshMessages(id: string, current: number) {
    for (;;) {
      const after = syncedThrough.value
      const page = await loadSupportMessages(role, session, id, after === undefined ? undefined : { after })
      if (disposed || current !== selection) return
      mergeMessages(page.messages)
      if (after === undefined) {
        beforeCursor = page.messages[0]?.id
        older.value = page.older
      }
      // 发送回执的 ID 可能超前于已同步历史且中间夹有对方并发消息，因此仅以连续拉取到的末尾为准推进 syncedThrough
      const through = page.messages.at(-1)?.id ?? after ?? 0
      syncedThrough.value = through
      update(page.thread)
      if (!page.messages.length || through >= page.thread.lastMessage) {
        await markVisible(page.thread, current)
        return
      }
    }
  }

  // 同步会话列表与当前会话增量消息；conversationOnly=true 时跳过列表拉取（用于内嵌人工聊天或发送后快速补齐）
  async function sync({ manual = false, conversationOnly = options.conversationOnly } = {}) {
    if (disposed || syncing.value || busy.value || loading.value || (!manual && document.visibilityState !== 'visible')) return
    syncing.value = true
    if (manual) error.value = ''
    const current = selection
    try {
      if (!conversationOnly) {
        const items = await listSupportThreads(role, session)
        if (disposed || current !== selection) return
        threads.value = items
        if (selected.value && !items.some(item => item.id === selected.value?.id)) {
          reset()
          return
        }
      }
      if (selected.value) await refreshMessages(selected.value.id, current)
      else if (entry.value && !entry.value.newThread && messages.value.length === 0 && !draft.value.trim()) {
        const active = threads.value.find(thread => thread.shopId === entry.value?.shopId && thread.status !== 'closed')
        if (active) await open(active, entry.value)
      }
      if (!disposed && current === selection) syncWarning.value = ''
    } catch (cause) { await showSyncWarning(cause, current) }
    finally { syncing.value = false; listLoading.value = false }
  }

  async function earlier() {
    const thread = selected.value
    const before = beforeCursor
    if (!thread || before === undefined || syncing.value || busy.value) return
    const current = selection
    syncing.value = true
    try {
      const page = await loadSupportMessages(role, session, thread.id, { before })
      if (disposed || current !== selection) return
      mergeMessages(page.messages)
      beforeCursor = page.messages[0]?.id ?? before
      older.value = page.older
      update(page.thread)
      syncWarning.value = ''
    } catch (cause) { await showSyncWarning(cause, current) }
    finally { syncing.value = false }
  }

  // 发送消息：相同草稿重试复用 outbox.requestId；发送成功后异步触发一次单会话增量同步以追平 syncedThrough
  async function send() {
    const text = draft.value.trim()
    const thread = selected.value
    if (!text || busy.value || syncing.value || loading.value || (role === 'merchant' && !thread && !entry.value?.customerId)) return
    const current = selection
    const shopId = entry.value?.shopId ?? thread?.shopId
    if (!shopId) return
    if (outbox?.text !== text) {
      outbox = { ...entry.value, requestId: newRequestId(), text, shopId, threadId: thread?.id }
    }
    busy.value = true
    error.value = ''
    let delivered = false
    try {
      const sent = await sendSupportMessage(role, session, outbox)
      if (disposed || current !== selection) return
      outbox = undefined
      draft.value = ''
      entry.value = undefined
      if (thread?.id !== sent.thread.id) {
        resetHistory()
        selected.value = sent.thread
      }
      mergeMessages([sent.message])
      update(sent.thread)
      delivered = true
    } catch (cause) { if (current === selection) await showError(cause) }
    finally { if (current === selection) busy.value = false }
    if (delivered) void sync({ conversationOnly: true })
  }

  // 商家结束会话：携带当前已读末尾消息 ID（expected），若期间顾客刚发来新消息则由服务端 409 拒绝并触发重同步
  async function end(expected: number) {
    if (!selected.value || busy.value) return
    const current = ++selection
    busy.value = true
    error.value = ''
    try {
      const closed = await closeSupportThread(session, selected.value.id, expected)
      if (current === selection && !disposed) update(closed)
    } catch (cause) { if (current === selection) await showError(cause) }
    finally { if (current === selection) busy.value = false }
    if (error.value) void sync()
  }

  // 删除当前侧会话历史（传入 lastMessage 作为并发水位校验）
  async function remove(thread: SupportThread) {
    if (busy.value || loading.value) return false
    const current = ++selection
    busy.value = true
    error.value = ''
    try {
      await deleteSupportThread(role, session, thread.id, thread.lastMessage)
      if (disposed || current !== selection) return false
      threads.value = threads.value.filter(item => item.id !== thread.id)
      if (selected.value?.id === thread.id) reset()
      if (role === 'customer') window.dispatchEvent(new Event(customerSupportReadEvent))
      return true
    } catch (cause) {
      if (current === selection) await showError(cause)
      return false
    } finally { busy.value = false }
  }

  // 当忙碌锁释放且存在挂起的刷新请求时立即执行补刷
  function flushRefresh() {
    if (!refreshPending || disposed || busy.value || loading.value || syncing.value || document.hidden
        || (options.conversationOnly && (!selected.value || !isConversationVisible()))) return
    refreshPending = false
    void sync()
  }

  function requestRefresh() {
    refreshPending = true
    flushRefresh()
  }

  watch([busy, loading, syncing], flushRefresh)
  onMounted(() => {
    if (!options.conversationOnly) void sync({ manual: true })
    unsubscribe = subscribeSupportUpdates(role, requestRefresh)
    timer = setInterval(requestRefresh, options.pollInterval ?? supportPollInterval)
    document.addEventListener('visibilitychange', requestRefresh)
  })
  onUnmounted(() => {
    disposed = true
    unsubscribe?.()
    clearInterval(timer)
    document.removeEventListener('visibilitychange', requestRefresh)
  })

  return { threads, selected, entry, messages, listLoading, loading, older, busy, syncing, error, syncWarning, draft, tail, open, start, reset, sync, earlier, send, end, remove }
}
