<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, shallowRef, useTemplateRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import CustomerHeader from '../order-design/CustomerHeader.vue'
import DigitalOrderLookupCard from './DigitalOrderLookupCard.vue'
import DigitalOrderView from './DigitalOrderView.vue'
import { listMyDigitalOrders, lookupGuestProgress, DigitalRequestError, message, orderHref,
  statusLabels, type BuyerOrder, type PublicOrderLookupView } from './api'
import { clearGuestSession, clearRecentGuestOrders, rememberedToken, rememberRecentOrder,
  recentGuestOrders, recentGuestOrdersKey } from './guest-orders'
import './digital.css'

const hash = shallowRef(window.location.hash)
const publicOrder = computed(() => hash.value.startsWith('#order/') ? hash.value.slice(7) : '')
const mine = computed(() => hash.value === '#mine')
const shop = new URLSearchParams(window.location.search).get('shop') || undefined
const customerPages = '/orders.html' + (shop ? '?shop=' + encodeURIComponent(shop) : '')
const myOrdersHref = customerPages + '#orders'
const claimOrdersHref = customerPages + '#digital'
watch(mine, value => { document.title = value ? '我的数字订单 · 星河商城' : '订单查询 · 星河商城' }, { immediate: true })
const number = shallowRef('')
const token = shallowRef('')
const phone = shallowRef('')
const mode = shallowRef<'progress' | 'credential'>(publicOrder.value ? 'credential' : 'progress')
const lookupResult = shallowRef<PublicOrderLookupView>()
const lookupLoading = shallowRef(false)
const lookupError = shallowRef('')
const lookupNotFound = shallowRef(false)
const tokenInput = useTemplateRef<HTMLInputElement>('token-input')
let lookupSequence = 0
let lookupController: AbortController | undefined
const selected = shallowRef<{ number: string; token?: string }>()
const recent = shallowRef(recentGuestOrders())
const orders = shallowRef<BuyerOrder[]>([])
const dateFormat = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const loading = shallowRef(false)
const error = shallowRef('')
const mustLogin = shallowRef(false)
const storeHref = computed(() => {
  const store = shop ?? orders.value[0]?.shopId
  return store ? '/live.html#shop/' + encodeURIComponent(store) : '/live.html#shop'
})
const sync = () => { hash.value = window.location.hash }

function clearLookup() {
  ++lookupSequence
  lookupController?.abort()
  lookupController = undefined
  lookupResult.value = undefined
  lookupError.value = ''
  lookupNotFound.value = false
  lookupLoading.value = false
}

function exitLookup() {
  clearLookup()
  number.value = phone.value = ''
}

watch([number, phone, hash, mode], clearLookup, { flush: 'sync' })

function resetSelection() {
  exitLookup()
  selected.value = undefined
  token.value = ''
  if (publicOrder.value) window.history.replaceState(null, '', window.location.pathname + window.location.search)
  sync()
}

function switchMode(next: 'progress' | 'credential', focusToken = false) {
  if (next === 'progress' && publicOrder.value) resetSelection()
  mode.value = next
  phone.value = token.value = ''
  if (focusToken) void nextTick(() => tokenInput.value?.focus())
}

function storageChanged(event: StorageEvent) {
  if (event.key !== recentGuestOrdersKey && event.key !== null) return
  if (!event.newValue) {
    clearGuestSession()
    if (selected.value?.token) resetSelection()
    else exitLookup()
  }
  recent.value = recentGuestOrders()
}

onMounted(() => {
  window.addEventListener('hashchange', sync)
  window.addEventListener('storage', storageChanged)
  window.addEventListener('pagehide', exitLookup)
})
onUnmounted(() => {
  window.removeEventListener('hashchange', sync)
  window.removeEventListener('storage', storageChanged)
  window.removeEventListener('pagehide', exitLookup)
  clearLookup()
})

watch(publicOrder, value => {
  if (!value) { selected.value = undefined; return }
  mode.value = 'credential'
  try {
    const orderNumber = decodeURIComponent(value)
    number.value = orderNumber
    if (selected.value?.number === orderNumber && selected.value.token) return
    token.value = rememberedToken(orderNumber) ?? ''
    selected.value = { number: orderNumber, token: token.value || undefined }
  } catch { selected.value = undefined }
}, { immediate: true })

watch(mine, async (isMine, _previous, onCleanup) => {
  if (!isMine) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  error.value = ''
  mustLogin.value = false
  try {
    const rows = await listMyDigitalOrders(controller.signal)
    if (!controller.signal.aborted) orders.value = rows
  }
  catch (cause) {
    if (controller.signal.aborted) return
    mustLogin.value = cause instanceof DigitalRequestError && cause.status === 401
    if (!mustLogin.value) error.value = message(cause)
  } finally { if (!controller.signal.aborted) loading.value = false }
}, { immediate: true })

async function queryProgress() {
  clearLookup()
  const orderNumber = number.value.trim()
  const buyerPhone = phone.value.trim()
  if (!orderNumber || !buyerPhone) return
  const current = lookupSequence
  const controller = new AbortController()
  lookupController = controller
  lookupLoading.value = true
  try {
    const result = await lookupGuestProgress({ orderNumber, phone: buyerPhone, shopSlug: shop }, controller.signal)
    if (current === lookupSequence) lookupResult.value = result
  } catch (cause) {
    if (current !== lookupSequence) return
    lookupNotFound.value = cause instanceof DigitalRequestError && cause.status === 404
    if (!lookupNotFound.value) {
      lookupError.value = cause instanceof DigitalRequestError && cause.status === 429
        ? '查询过于频繁，请稍后再试。' : '暂时无法查询订单，请重试。'
    }
  } finally {
    if (current === lookupSequence) {
      lookupController = undefined
      lookupLoading.value = false
    }
  }
}

function openWithCredential() {
  const queryNumber = number.value.trim()
  const queryToken = token.value.trim()
  if (!queryNumber || !queryToken) return
  selected.value = { number: queryNumber, token: queryToken }
  const target = '#order/' + encodeURIComponent(queryNumber)
  if (target !== hash.value) {
    window.location.hash = target
    sync()
  }
}
function rememberAuthorizedOrder(order: BuyerOrder) {
  if (selected.value?.number !== order.number || !selected.value.token) return
  rememberRecentOrder(order, selected.value.token)
  recent.value = recentGuestOrders()
}

function forgetOrders() {
  clearRecentGuestOrders()
  recent.value = []
  resetSelection()
}
</script>

<template>
  <CustomerHeader :store-href="storeHref" :customer-pages="customerPages" :order-query-href="orderHref(undefined, shop)" digital-only />
  <main class="digital-page">
    <nav class="digital-nav" aria-label="数字订单">
      <a :href="orderHref(undefined, shop)" :aria-current="!mine ? 'page' : undefined">订单查询</a>
      <a href="#mine" :aria-current="mine ? 'page' : undefined">我的数字订单</a>
    </nav>
    <template v-if="mine">
      <section class="digital-panel">
        <h1>我的数字订单</h1>
        <p v-if="loading" role="status">正在读取订单…</p>
        <p v-else-if="error" class="digital-error" role="alert">{{ error }}</p>
        <p v-else-if="mustLogin"><a class="button primary" :href="myOrdersHref">邮箱验证码登录并查看订单</a></p>
        <p v-else-if="!orders.length">暂无数字订单。</p>
        <ul v-else class="digital-list">
          <li v-for="item in orders" :key="item.number">
            <a :href="orderHref(item.number, shop)">
              <strong>{{ item.itemName }} · {{ item.variantName }}</strong>
              <span>{{ item.status === 'delivered' && item.deliveryKind === 'direct_recharge' ? '已充值' : statusLabels[item.status] }}</span>
              <span>{{ formatPrice(item.totalCents) }}</span>
            </a>
          </li>
        </ul>
      </section>
    </template>
    <template v-else>
      <DigitalOrderView v-if="selected" :key="selected.number"
        :order-number="selected.number" :query-token="selected.token" @loaded="rememberAuthorizedOrder" />
      <section v-if="recent.length" class="digital-panel" aria-labelledby="recent-orders">
        <div class="digital-section-heading">
          <div>
            <h2 id="recent-orders">此浏览器最近订单</h2>
            <p class="digital-muted">这些记录仅保存在此浏览器。清除浏览器数据、退出无痕窗口或换设备后，记录可能丢失。请另行保存订单号和查单凭证。</p>
          </div>
          <button type="button" class="button secondary" @click="forgetOrders">清除此浏览器记录</button>
        </div>
        <ul class="digital-list">
          <li v-for="item in recent" :key="item.number">
            <a :href="orderHref(item.number, item.shopId)">
              <strong>{{ item.itemName }} · {{ item.variantName }}</strong>
              <span>{{ formatPrice(item.totalCents) }} · {{ dateFormat.format(new Date(item.createdAt)) }}</span>
            </a>
          </li>
        </ul>
      </section>
      <section class="digital-panel" aria-label="订单查询方式">
        <h1 v-if="!selected">查询游客数字订单</h1>
        <h2 v-else>查询其他订单</h2>
        <div class="digital-actions digital-lookup-modes" role="group" aria-label="查询方式">
          <button type="button" class="button" :class="{ primary: mode === 'progress' }" :aria-pressed="mode === 'progress'"
            @click="mode !== 'progress' && switchMode('progress')">手机号查进度</button>
          <button type="button" class="button" :class="{ primary: mode === 'credential' }" :aria-pressed="mode === 'credential'"
            @click="mode !== 'credential' && switchMode('credential')">凭证查订单 / 卡密</button>
        </div>
        <p class="digital-muted">已登录账号下单？请前往<a :href="myOrdersHref">我的订单</a>；要认领游客订单，登录后在<a :href="claimOrdersHref">数字订单</a>输入订单号和游客查询凭证。</p>
        <form v-if="mode === 'progress'" class="digital-fields" @submit.prevent="queryProgress">
          <label>订单号 <input v-model="number" required maxlength="36" autocomplete="off" /></label>
          <label>下单手机号 <input v-model="phone" required type="tel" inputmode="numeric" pattern="1[0-9]{10}" maxlength="11" autocomplete="off" /></label>
          <div class="digital-actions">
            <button type="submit" class="button primary">查询进度</button>
            <button v-if="lookupResult || lookupLoading || lookupError || lookupNotFound" type="button" class="button secondary" @click="exitLookup">结束查询</button>
          </div>
          <p v-if="lookupLoading" class="digital-muted" role="status">正在查询进度…</p>
          <p v-else-if="lookupNotFound" class="digital-error" role="alert">未查到对应的游客数字订单。若下单时已登录账号，请登录后前往「我的订单」查看；若为游客下单且丢失查询凭证，请联系客服人工核验。</p>
          <p v-else-if="lookupError" class="digital-error" role="alert">{{ lookupError }}</p>
        </form>
        <form v-else class="digital-fields" @submit.prevent="openWithCredential">
          <label>订单号 <input v-model="number" required maxlength="36" autocomplete="off" /></label>
          <label>游客查询凭证 <input ref="token-input" v-model="token" required maxlength="43" autocomplete="off" /></label>
          <button type="submit" class="button primary">查询完整订单</button>
        </form>
      </section>
      <DigitalOrderLookupCard v-if="lookupResult" :order="lookupResult" @use-credential="switchMode('credential', true)" />
    </template>
  </main>
</template>
