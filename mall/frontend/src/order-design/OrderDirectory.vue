<script setup lang="ts">
/**
 * 多角色订单列表与筛选目录组件。
 * - 顾客视角（role='customer'）：按状态胶囊筛选卡片流；
 * - 商家视角（role='merchant'）：表格化展示，支持状态 Tab 计数、订单号/买家/收货人多维检索、起止日期合法性校验，
 *   以及工作台模式（workspace=true）下的“查看待审批”与“查看待发货”快捷入口和回车直达匹配订单。
 */
import { computed, reactive, shallowRef, useId } from 'vue'
import OrderDateFilter from './OrderDateFilter.vue'
import { amount, dateKey, dateTime, orderItems, orderStatusText, orderTotal, statusLabels, statuses, waitingForCancelApproval, type OrderView, type OrderStatus, type Role } from './model'

const { role, orders, loading = false, error = '', workspace = false, showHeading = true } = defineProps<{
  role: Role; orders: OrderView[]; loading?: boolean; error?: string; workspace?: boolean; showHeading?: boolean
}>()
const emit = defineEmits<{ open: [order: OrderView]; browse: []; retry: [] }>()
const customer = computed(() => role === 'customer')
const status = shallowRef<OrderStatus | 'all'>('all')
const approvalOnly = shallowRef(false)
const filters = reactive({ number: '', start: '', end: '' })
const searchId = useId()
const dateErrorId = useId()

// 严格校验 YYYY-MM-DD 格式与日历真实性（如拦截 2026-02-30 等溢出自动进位的伪合法日期）
function isInvalidDate(value: string) {
  if (!value) return false
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || value.startsWith('0000')) return true
  const date = new Date(`${value}T00:00:00Z`)
  return !Number.isFinite(+date) || date.toISOString().slice(0, 10) !== value
}

const invalidStart = computed(() => workspace && isInvalidDate(filters.start))
const invalidEnd = computed(() => workspace && isInvalidDate(filters.end))
const invalidPeriod = computed(() => !!filters.start && !!filters.end && filters.start > filters.end)
const dateError = computed(() => {
  if (invalidStart.value || invalidEnd.value) return '请输入有效的日期，格式为 2026-01-31。'
  return invalidPeriod.value ? '结束日期应晚于或等于开始日期。' : ''
})
// 第一阶段过滤：按关键词与下单日期区间筛选，供各状态 Tab 统计徽标共享基数
const filtered = computed(() => {
  if (dateError.value) return []
  const query = filters.number.trim().toLowerCase()
  return orders.filter(order => {
    const date = dateKey(order.createdAt)
    const matchesSearch = order.number.toLowerCase().includes(query) || (workspace &&
      [order.buyer?.nickname, order.buyer?.username, order.address.recipient].some(value => value?.toLowerCase().includes(query)))
    return matchesSearch && (!filters.start || date >= filters.start) && (!filters.end || date <= filters.end)
  })
})
// 第二阶段过滤：叠加订单状态或“仅看待审批取消申请”条件
const visible = computed(() => filtered.value.filter(order => (status.value === 'all' || order.status === status.value)
  && (!approvalOnly.value || waitingForCancelApproval(order))))
const pendingTotal = computed(() => orders.filter(order => order.status === 'pending').length)
const approvalTotal = computed(() => orders.filter(waitingForCancelApproval).length)
// 搜索框精确命中订单号或筛选后唯一剩余一笔订单时，激活“打开订单”快捷操作与回车直达
const searchOrder = computed(() => {
  const query = filters.number.trim().toLowerCase()
  if (!query || loading || error) return undefined
  return orders.find(order => order.number.toLowerCase() === query) ?? (visible.value.length === 1 ? visible.value[0] : undefined)
})
const counts = computed(() => {
  const result = { all: filtered.value.length, pending: 0, shipped: 0, completed: 0, cancelled: 0 }
  for (const order of filtered.value) result[order.status]++
  return result
})
const merchantStatuses = ['all', ...statuses] as const
const hasFilters = computed(() => approvalOnly.value || status.value !== 'all' || !!(filters.number || filters.start || filters.end))

function clear() {
  status.value = 'all'
  approvalOnly.value = false
  Object.assign(filters, { number: '', start: '', end: '' })
}

function showApprovals() {
  clear()
  approvalOnly.value = true
}

function showPending() {
  clear()
  status.value = 'pending'
}

function openSearchResult(event?: KeyboardEvent) {
  if (event?.isComposing || !searchOrder.value) return
  event?.preventDefault()
  emit('open', searchOrder.value)
}
</script>

<template>
  <header v-if="showHeading" :class="workspace ? 'list-heading' : 'heading'">
    <h1>{{ customer ? '我的订单' : workspace ? '订单列表' : '订单管理' }}</h1>
    <div v-if="workspace && !customer" class="order-shortcuts">
      <button class="button secondary order-pending-shortcut" type="button" :disabled="loading || !!error"
        :aria-pressed="approvalOnly" @click="showApprovals">
        查看待审批 <span class="status-total">{{ loading || error ? '–' : approvalTotal }}</span>
      </button>
      <button class="button secondary order-pending-shortcut" type="button"
      :disabled="loading || !!error" @click="showPending">
      查看待发货 <span class="status-total">{{ loading || error ? '–' : pendingTotal }}</span>
      </button>
    </div>
  </header>
  <div v-if="customer" class="choice-row status-filters" aria-label="订单状态筛选">
    <button type="button" :aria-pressed="status === 'all'" @click="status = 'all'">全部</button>
    <button v-for="key in statuses" :key="key" type="button" :aria-pressed="status === key" @click="status = key">{{ statusLabels[key] }}</button>
  </div>
  <section v-if="customer && !visible.length" class="card empty" aria-live="polite">
    <h2>{{ orders.length ? '没有匹配的订单' : '暂无订单' }}</h2>
    <p v-if="orders.length" class="subtle">调整筛选条件后再查看。</p>
    <p v-else class="subtle">提交订单后，可以在这里查看进度。</p>
    <button v-if="orders.length" type="button" class="button secondary" @click="clear">查看全部订单</button>
    <button v-else type="button" class="button primary" @click="emit('browse')">返回店铺</button>
  </section>

  <div v-else-if="customer" class="buyer-list">
    <article v-for="order in visible" :key="order.number" class="card order-card">
      <header class="order-card-heading">
        <div><strong>{{ order.shopName }}</strong><span class="subtle numeric">{{ order.number }}</span></div>
        <span class="status" :class="order.status">{{ orderStatusText(order) }}</span>
      </header>
      <div v-for="(item, index) in orderItems(order)" :key="index" class="item-line">
        <img v-if="item.image" :src="item.image" alt="" /><span v-else class="item-placeholder" aria-hidden="true">商品</span>
        <div><strong>{{ item.itemName }}</strong><p class="subtle">{{ item.variantName ? item.variantName + ' · ' : '' }}{{ item.quantity }} 件</p></div>
        <strong class="numeric">{{ amount(item.price * item.quantity) }}</strong>
      </div>
      <div class="order-card-footer">
        <time class="subtle numeric">{{ dateTime(order.createdAt) }}</time>
        <button type="button" class="button secondary" :aria-label="'查看订单 ' + order.number" @click="emit('open', order)">查看订单</button>
      </div>
    </article>
  </div>

  <section v-else class="merchant-catalog" :class="workspace ? 'catalog' : 'card table-card'" aria-label="本店订单" :aria-busy="loading">
    <div :class="workspace ? 'status-filters' : 'order-status-tabs'" role="group" aria-label="订单状态">
      <button v-for="key in merchantStatuses" :key="key" type="button" :class="{ 'status-filter': workspace }" :aria-pressed="!approvalOnly && status === key" @click="approvalOnly = false; status = key">
        <span>{{ key === 'all' ? '全部' : statusLabels[key] }}</span><span :class="workspace ? 'status-total' : 'status-count'">{{ loading || error ? '–' : counts[key] }}</span>
      </button>
    </div>
    <div v-if="workspace" class="order-filters">
      <div class="order-filter-field order-search-field">
        <label :for="searchId">搜索订单</label>
        <div class="order-filter-control">
          <span class="order-search-icon" aria-hidden="true"></span>
          <input :id="searchId" v-model="filters.number" type="search" placeholder="订单号、顾客或收货人" autocomplete="off" @keydown.enter="openSearchResult" />
          <button v-if="searchOrder" type="button" class="text order-search-action" @click="openSearchResult()">打开订单</button>
        </div>
      </div>
      <OrderDateFilter v-model="filters.start" label="开始日期" :invalid="invalidStart || (!invalidEnd && invalidPeriod)" :error-id="dateErrorId" />
      <OrderDateFilter v-model="filters.end" label="结束日期" :invalid="invalidEnd || (!invalidStart && invalidPeriod)" :error-id="dateErrorId" />
      <button type="button" class="button ghost order-reset" :disabled="!hasFilters" @click="clear">重置筛选</button>
    </div>
    <div v-else class="filter-grid order-filters">
      <label>订单号<input v-model="filters.number" type="search" placeholder="输入订单号" /></label>
      <label>下单日期起<input v-model="filters.start" type="date" /></label>
      <label>下单日期止<input v-model="filters.end" type="date" /></label>
      <button type="button" class="button ghost" :disabled="!hasFilters" @click="clear">重置筛选</button>
    </div>
    <p v-if="dateError" :id="dateErrorId" class="feedback warning date-error" role="alert">{{ dateError }}</p>
    <div class="table-count" role="status">{{ loading ? '正在加载订单…' : error ? '订单加载失败' : dateError ? '请检查日期筛选' : '共 ' + visible.length + ' 笔' + (approvalOnly ? '待审批订单' : '订单') }}</div>
    <div v-if="error" class="empty" role="alert"><p>{{ error }}</p><button type="button" class="button secondary" @click="emit('retry')">重试</button></div>
    <div v-else-if="!loading && !dateError && !visible.length" class="empty">
      <h2>{{ hasFilters ? '没有匹配的订单' : '暂无订单' }}</h2>
      <p class="subtle">{{ hasFilters ? '调整筛选条件后再查看。' : '顾客提交的订单会显示在这里。' }}</p>
    </div>
    <div v-else-if="!loading && !dateError" class="table-scroll" :tabindex="workspace ? undefined : 0" role="region" aria-label="订单表格">
      <table>
        <thead><tr><th scope="col" class="order-number">订单号 / 下单时间</th><th scope="col" class="order-item">商品</th><th v-if="workspace" scope="col" class="order-buyer">下单顾客</th><th scope="col" class="order-amount">金额</th><th scope="col" class="order-recipient">收货人</th><th scope="col" class="order-state">状态</th><th scope="col" class="order-actions">操作</th></tr></thead>
        <tbody>
          <tr v-for="order in visible" :key="order.number">
            <th scope="row" class="order-number"><span class="mobile-label" aria-hidden="true">订单号</span>
              <a v-if="workspace" class="order-number-link numeric" :href="'#orders/' + encodeURIComponent(order.number)">{{ order.number }}</a>
              <strong v-else class="numeric">{{ order.number }}</strong><time class="subtle small numeric">{{ dateTime(order.createdAt) }}</time>
            </th>
            <td class="order-item"><span class="mobile-label" aria-hidden="true">商品</span><span>{{ order.itemName }}</span>
              <p class="subtle small">{{ orderItems(order).length > 1 ? '共 ' + orderItems(order).length + ' 项商品' : (order.variantName ? order.variantName + ' · ' : '') + order.quantity + ' 件' }}</p></td>
            <td v-if="workspace" class="order-buyer"><span class="mobile-label" aria-hidden="true">下单顾客</span>
              <span v-if="order.buyer">{{ order.buyer.nickname }}</span>
              <span v-else class="subtle">顾客信息不可用</span>
              <p v-if="order.buyer" class="subtle small numeric">{{ order.buyer.username }}</p>
            </td>
            <td class="order-amount numeric"><span class="mobile-label" aria-hidden="true">金额</span>{{ amount(orderTotal(order)) }}</td>
            <td class="order-recipient"><span class="mobile-label" aria-hidden="true">收货人</span>{{ order.address.recipient }}</td>
            <td class="order-state"><span class="status" :class="order.status">{{ orderStatusText(order) }}</span></td>
            <td class="order-actions"><button type="button" class="text" :aria-label="'查看订单 ' + order.number" @click="emit('open', order)">查看详情</button></td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.order-shortcuts { display: flex; flex-wrap: wrap; gap: 8px; }
.order-shortcuts [aria-pressed='true'] { border-color: var(--blue); background: #edf3fd; }
.merchant-catalog .order-filters { margin: 0; }
.order-status-tabs { display: flex; overflow-x: auto; align-items: stretch; padding: 0 12px; border-bottom: 1px solid var(--line); }
.order-status-tabs button { display: inline-flex; align-items: center; gap: 6px; padding: 14px 10px 12px; border: 0; border-bottom: 2px solid transparent; color: var(--muted); background: none; font-weight: 650; white-space: nowrap; }
.order-status-tabs button[aria-pressed="true"] { border-color: var(--blue); color: var(--blue); }
.status-count { min-width: 20px; padding: 1px 4px; border-radius: 4px; background: #edf3fc; color: #345d9d; text-align: center; font-size: 12px; }
.order-status-tabs button:focus-visible { outline-offset: -3px; }
.date-error { margin: 0 14px 10px; }
.table-card .mobile-label { display: none; }
</style>
