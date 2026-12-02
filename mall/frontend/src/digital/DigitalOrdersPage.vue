<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import CustomerHeader from '../order-design/CustomerHeader.vue'
import DigitalOrderView from './DigitalOrderView.vue'
import { customerOrders, DigitalRequestError, message, orderHref, rememberedToken, rememberToken,
  statusLabels, type BuyerOrder } from './api'
import './digital.css'

const hash = shallowRef(window.location.hash)
const publicOrder = computed(() => hash.value.startsWith('#order/') ? hash.value.slice(7) : '')
const mine = computed(() => hash.value === '#mine')
watch(mine, value => { document.title = value ? '我的数字订单 · 星河商城' : '订单查询 · 星河商城' }, { immediate: true })
const number = shallowRef('')
const token = shallowRef('')
const selected = shallowRef<{ number: string; token?: string }>()
const orders = shallowRef<BuyerOrder[]>([])
const loading = shallowRef(false)
const error = shallowRef('')
const mustLogin = shallowRef(false)
const storeHref = computed(() => {
  const shop = new URLSearchParams(window.location.search).get('shop') ?? orders.value[0]?.shopId
  return shop ? '/live.html#shop/' + encodeURIComponent(shop) : '/live.html#shop'
})
const sync = () => { hash.value = window.location.hash }
onMounted(() => window.addEventListener('hashchange', sync))
onUnmounted(() => window.removeEventListener('hashchange', sync))

watch(publicOrder, value => {
  if (!value) { selected.value = undefined; return }
  try {
    number.value = decodeURIComponent(value)
    token.value = rememberedToken(number.value) ?? ''
    if (selected.value?.number !== number.value || !selected.value.token) {
      selected.value = { number: number.value, token: token.value || undefined }
    }
  } catch { selected.value = undefined }
}, { immediate: true })

watch(mine, async (isMine, _previous, onCleanup) => {
  if (!isMine) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  error.value = ''
  mustLogin.value = false
  try { orders.value = await customerOrders(controller.signal) }
  catch (cause) {
    if (controller.signal.aborted) return
    mustLogin.value = cause instanceof DigitalRequestError && cause.status === 401
    if (!mustLogin.value) error.value = message(cause)
  } finally { if (!controller.signal.aborted) loading.value = false }
}, { immediate: true })

function lookup() {
  const queryNumber = number.value.trim()
  const queryToken = token.value.trim()
  if (!queryNumber || !queryToken) return
  rememberToken(queryNumber, queryToken)
  selected.value = { number: queryNumber, token: queryToken }
  const target = '#order/' + encodeURIComponent(queryNumber)
  if (target !== hash.value) window.location.hash = target
}
</script>

<template>
  <CustomerHeader :store-href="storeHref" customer-pages="/orders.html" digital-only />
  <main class="digital-page">
    <nav class="digital-nav" aria-label="数字订单">
      <a :href="orderHref()" :aria-current="!mine ? 'page' : undefined">订单查询</a>
      <a href="#mine" :aria-current="mine ? 'page' : undefined">我的数字订单</a>
    </nav>
    <template v-if="mine">
      <section class="digital-panel">
        <h1>我的数字订单</h1>
        <p v-if="loading" role="status">正在读取订单…</p>
        <p v-else-if="error" class="digital-error" role="alert">{{ error }}</p>
        <p v-else-if="mustLogin"><a class="button primary" href="/orders.html#orders">登录顾客账号</a></p>
        <p v-else-if="!orders.length">暂无数字订单。</p>
        <ul v-else class="digital-list">
          <li v-for="item in orders" :key="item.number">
            <a :href="orderHref(item.number)">
              <strong>{{ item.itemName }} · {{ item.variantName }}</strong>
              <span>{{ item.status === 'delivered' && item.deliveryKind === 'direct_recharge' ? '已充值' : statusLabels[item.status] }}</span>
              <span>{{ formatPrice(item.totalCents) }}</span>
            </a>
          </li>
        </ul>
      </section>
    </template>
    <template v-else>
      <DigitalOrderView v-if="selected" :key="selected.number + ':' + Boolean(selected.token)"
        :order-number="selected.number" :query-token="selected.token" />
      <details v-if="selected" class="digital-panel digital-query-more">
        <summary>使用游客查询凭证查单</summary>
        <form class="digital-fields" @submit.prevent="lookup">
          <label>订单号 <input v-model="number" required maxlength="36" autocomplete="off" /></label>
          <label>查询凭证 <input v-model="token" required maxlength="43" autocomplete="off" /></label>
          <button type="submit" class="button primary">查询订单</button>
        </form>
      </details>
      <form v-else class="digital-panel digital-fields" @submit.prevent="lookup">
        <h1>查询订单</h1>
        <label>订单号 <input v-model="number" required maxlength="36" autocomplete="off" /></label>
        <label>查询凭证 <input v-model="token" required maxlength="43" autocomplete="off" /></label>
        <button type="submit" class="button primary">查询订单</button>
      </form>
    </template>
  </main>
</template>
