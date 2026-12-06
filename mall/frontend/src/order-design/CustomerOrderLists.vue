<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, type ShallowRef } from 'vue'
import { listMyDigitalOrders, orderHref, statusLabels, type BuyerOrder } from '../digital/api'
import { formatPrice } from '../format-price'
import OrderDirectory from './OrderDirectory.vue'
import CustomerAccountActions from './CustomerAccountActions.vue'
import { listOrders, type CustomerSession } from './live-api'
import { dateTime, type OrderView } from './model'

type Kind = 'digital' | 'physical'
type ListState<T> = { status: 'loading' | 'error' } | { status: 'ready'; items: T[] }
const props = defineProps<{ kind?: Kind; shop?: string; session: CustomerSession }>()
const emit = defineEmits<{ open: [OrderView]; browse: [] }>()
const physical = shallowRef<ListState<OrderView>>({ status: 'loading' })
const digital = shallowRef<ListState<BuyerOrder>>({ status: 'loading' })
const active = computed<Kind>(() => props.kind ??
  (physical.value.status === 'ready' && physical.value.items.length === 0 &&
    digital.value.status === 'ready' && digital.value.items.length > 0 ? 'digital' : 'physical'))
const tabs = [{ kind: 'digital', label: '数字订单' }, { kind: 'physical', label: '实物订单' }] as const
const filters = [
  { key: 'all', label: '全部' }, { key: 'unpaid', label: '待支付' }, { key: 'processing', label: '处理中' },
  { key: 'delivered', label: '已交付' }, { key: 'cancelled', label: '已取消' },
] as const
const filter = shallowRef<typeof filters[number]['key']>('all')
const digitalItems = computed(() => digital.value.status === 'ready' ? digital.value.items : [])
const visibleDigital = computed(() => digitalItems.value.filter(order => {
  if (filter.value === 'all') return true
  if (filter.value !== 'processing') return order.status === filter.value
  return order.status !== 'unpaid' && order.status !== 'delivered' && order.status !== 'cancelled'
}))
const queryHref = computed(() => orderHref(undefined, props.shop))
let mounted = true

async function load<T>(state: ShallowRef<ListState<T>>, request: () => Promise<T[]>) {
  state.value = { status: 'loading' }
  try {
    const items = await request()
    if (mounted) state.value = { status: 'ready', items }
  } catch {
    if (mounted) state.value = { status: 'error' }
  }
}

const reloadDigital = () => load(digital, () => listMyDigitalOrders())
const reloadPhysical = () => load(physical, () => listOrders('customer'))
const retry = (kind: Kind) => kind === 'digital' ? reloadDigital() : reloadPhysical()
const list = computed(() => active.value === 'digital' ? digital.value : physical.value)
const count = (kind: Kind) => {
  const state = kind === 'digital' ? digital.value : physical.value
  return state.status === 'ready' ? state.items.length : undefined
}

function statusText(order: BuyerOrder) {
  if (order.deliveryKind === 'direct_recharge') {
    if (order.status === 'delivered') return '已充值'
    if (order.status === 'delivering') return '充值处理中'
  }
  return order.status === 'delivered' ? '已交付' : statusLabels[order.status]
}

onMounted(() => { void reloadDigital(); void reloadPhysical() })
onUnmounted(() => { mounted = false })
</script>

<template>
  <header class="heading"><h1>我的订单</h1></header>
  <nav class="customer-order-kinds" aria-label="订单类型">
    <a v-for="tab in tabs" :key="tab.kind" :href="'#' + tab.kind" :aria-current="active === tab.kind ? 'page' : undefined">
      {{ tab.label }}
      <span v-if="count(tab.kind) !== undefined" class="customer-order-count">{{ count(tab.kind) }}</span>
      <span v-else-if="(tab.kind === 'digital' ? digital : physical).status === 'error'" class="customer-order-count">加载失败</span>
    </a>
  </nav>

  <section v-if="list.status === 'loading'" class="card empty" role="status">正在加载{{ active === 'digital' ? '数字' : '实物' }}订单…</section>
  <section v-else-if="list.status === 'error'" class="card empty" role="alert">
    <h2>无法读取{{ active === 'digital' ? '数字' : '实物' }}订单</h2>
    <button type="button" class="button secondary" @click="retry(active)">重试</button>
  </section>
  <OrderDirectory v-else-if="active === 'physical' && physical.status === 'ready'" role="customer"
    :orders="physical.items" :show-heading="false" @open="emit('open', $event)" @browse="emit('browse')" />
  <section v-else aria-label="数字订单列表">
    <CustomerAccountActions :session="session" claiming @claimed="reloadDigital" />
    <p class="subtle customer-order-limit">
      {{ digitalItems.length >= 100 ? '当前展示最近 100 条数字订单。' : '数字订单列表按下单时间展示此账号最近 100 条记录。' }}
      <template v-if="digitalItems.length >= 100">
        更早的订单可凭订单号打开详情，游客订单可前往<a :href="queryHref">订单查询</a>。
      </template>
    </p>
    <div class="choice-row status-filters" role="group" aria-label="数字订单状态筛选">
      <button v-for="option in filters" :key="option.key" type="button" :aria-pressed="filter === option.key" @click="filter = option.key">
        {{ option.label }}
      </button>
    </div>
    <section v-if="!visibleDigital.length" class="card empty" aria-live="polite">
      <h2>{{ digitalItems.length ? '没有匹配的数字订单' : '暂无数字订单' }}</h2>
      <button v-if="digitalItems.length" type="button" class="button secondary" @click="filter = 'all'">查看全部订单</button>
      <button v-else type="button" class="button primary" @click="emit('browse')">返回店铺</button>
    </section>
    <div v-else class="buyer-list">
      <article v-for="item in visibleDigital" :key="item.number" class="card order-card">
        <header class="order-card-heading">
          <div><strong v-if="item.shopName || item.shopId">{{ item.shopName || item.shopId }}</strong><span class="subtle numeric">{{ item.number }}</span></div>
          <span class="status">{{ statusText(item) }}</span>
        </header>
        <div class="order-card-footer">
          <div><strong>{{ item.itemName }}</strong><p class="subtle">{{ item.variantName ? item.variantName + ' · ' : '' }}{{ item.quantity }} 件</p></div>
          <strong class="numeric">{{ formatPrice(item.totalCents) }}</strong>
        </div>
        <p v-if="item.buyerProgress" class="subtle">{{ item.buyerProgress }}
          <template v-if="item.nextReplyAt"> · 下次答复 {{ dateTime(Date.parse(item.nextReplyAt)) }}</template>
        </p>
        <footer class="order-card-footer">
          <time class="subtle numeric" :datetime="item.createdAt">{{ dateTime(Date.parse(item.createdAt)) }}</time>
          <a class="button secondary" :href="orderHref(item.number, shop)">查看订单 / 卡密</a>
        </footer>
      </article>
    </div>
  </section>
</template>

<style scoped>
.customer-order-kinds { display: flex; gap: .5rem; margin-bottom: 1rem; border-bottom: 1px solid var(--line); }
.customer-order-kinds a {
  display: inline-flex; flex-wrap: wrap; align-items: center; gap: .4rem; padding: .6rem clamp(.55rem, 2vw, 1.25rem);
  border-bottom: 3px solid transparent; text-decoration: none; color: var(--muted); font-weight: 700;
}
.customer-order-kinds a[aria-current] { color: var(--deep); border-bottom-color: var(--blue); }
.customer-order-kinds a:focus-visible { outline: 2px solid var(--blue); outline-offset: -2px; }
.customer-order-count { padding: .1rem .45rem; border-radius: 1rem; background: var(--soft-line); font-size: .8em; }
.customer-order-limit { margin: 0 0 .6rem; }
.order-card-heading div { overflow-wrap: anywhere; }
</style>
