<script setup lang="ts">
/**
 * 顾客端核心路由容器（orders.html 根组件）。
 * 基于 URL 查询参数与 Hash 路由统一编排：登录鉴权拦截（CustomerAuth）、未登录加购恢复（#add-to-cart）、
 * 购物车（#cart）、直接购买/购物车勾选结算（#checkout / #cart-checkout）、地址簿（#addresses）、
 * 订单列表与详情/售后（#orders / #orders/:number）以及智能客服/人工客服工作台（#support）。
 * 通过递增 sequence 序号保证快速切换 Hash 或退出登录时不会出现旧请求回写串页。
 */
import { computed, nextTick, onMounted, onUnmounted, shallowRef, useTemplateRef } from 'vue'
import CustomerAuth from './CustomerAuth.vue'
import CustomerAddressBook from './CustomerAddressBook.vue'
import CustomerAfterSales from './CustomerAfterSales.vue'
import OrderCheckout from './OrderCheckout.vue'
import OrderDetails from './OrderDetails.vue'
import CustomerOrderLists from './CustomerOrderLists.vue'
import ShoppingCart from './ShoppingCart.vue'
import SupportWorkspace from './SupportWorkspace.vue'
import CustomerHeader from './CustomerHeader.vue'
import CustomerAccountActions from './CustomerAccountActions.vue'
import { shopAssistantHref, supportEntry } from './support'
import * as api from './live-api'
import { clearPendingCart, readPendingCart, saveCartNotice, type CartDraft } from './cart-resume'
import { loadPublicProduct, loadPublicShops } from '../design-p0/live-api'
import { readRoute, readShopFilters, shopHref } from '../design-p0/routes'
import { orderHref } from '../digital/api'
import type { CartItem, CartSelection, CheckoutRequest, CheckoutResult, Customer, OrderAction, OrderView, SavedAddress, Variant } from './model'

const params = new URLSearchParams(window.location.search)
const entry = supportEntry(params)
// 指定 assistant=shop 或从订单详情发起客服时，默认路由至该店铺的智能客服面板；否则走常规人工会话入口
const shopAssistant = params.get('assistant') === 'shop' || entry?.reference?.kind === 'order' ? entry : undefined
const initialSupport = shopAssistant ? undefined : entry
const focusedTicket = params.get('ticket') ?? undefined
const shop = params.get('shop') ?? ''
// 只重建当前店铺的公开路由，回跳目的地始终位于本商城。
const returnHash = params.get('returnTo') ?? ''
const source = readRoute(returnHash).route
const storefrontReturn = shop && source.kind === 'shop' && source.shop === shop
  ? '/live.html' + shopHref(shop, source.id, readShopFilters(returnHash)) : undefined
const productId = params.get('product') ?? ''
const variantId = params.get('variant')
const quantity = Number(params.get('quantity'))
const initialQuantity = Number.isSafeInteger(quantity) && quantity > 0 ? quantity : 1
const hash = shallowRef(window.location.hash)
// 解析当前 Hash 子视图状态（如 #cart-checkout/:shopId/:itemIds 或 #orders/:orderNumber）
const route = computed(() => {
  const [view, key, ids] = hash.value.slice(1).split('/')
  const checkout = view === 'checkout' || view === 'cart-checkout'
  const cart = view === 'cart'
  const adding = view === 'add-to-cart'
  const addresses = view === 'addresses'
  const support = view === 'support'
  const order = view === 'orders' ? key ?? '' : ''
  const kind: 'digital' | 'physical' | undefined = !key && (view === 'digital' || view === 'physical') ? view : undefined
  return { checkout, cart, adding, addresses, support, order, list: !checkout && !cart && !adding && !addresses && !support && !order,
    cartShop: view === 'cart-checkout' ? key ?? '' : '', ids: ids?.split(',') ?? [], kind }
})
const customer = shallowRef<api.CustomerSession | null>(null)
const pendingCart = shallowRef<CartDraft>()
const active = shallowRef<OrderView>()
const quote = shallowRef<{ item: { shopId: string; shopName: string; name: string }; option: Variant; cartItems?: CartItem[] }>()
const returnCheckout = shallowRef(productId && shop ? '#checkout' : undefined)
const addressBook = shallowRef<{ entries: SavedAddress[]; unavailable: boolean }>({ entries: [], unavailable: false })
const loading = shallowRef(true)
const error = shallowRef('')
const message = shallowRef('')
const signingOut = shallowRef(false)
const stage = useTemplateRef<HTMLElement>('stage')
// 路由加载竞态计数器：每次 reload、signOut 或卸载时自增，过期请求返回后直接丢弃
let sequence = 0

const shopLink = computed(() => '/live.html' + shopHref(shop || active.value?.shopId || 'a'))
const productLink = computed(() => productId && shop ? '/live.html' + shopHref(shop, productId) : shopLink.value)
const listLink = '#orders'

function explanation(cause: unknown) {
  return cause instanceof Error ? cause.message : '暂时无法读取订单，请重试。'
}

// 单商品立即购买前的实时报价与规格库存核验
async function loadCheckout() {
  const [product, shops] = await Promise.all([loadPublicProduct(shop, productId), loadPublicShops()])
  const store = shops.find(candidate => candidate.id === shop)
  if (!product || !store) throw new Error('商品或店铺暂不可用，请返回店铺。')
  const variant = product.variants?.find(candidate => candidate.id === variantId)
  if ((product.variants?.length || variantId) && !variant) throw new Error('该款式已变化，请返回商品详情重新选择。')
  return {
    item: { shopId: shop, shopName: store.name, name: product.name },
    option: variant ? { id: variant.id!, name: variant.name, price: variant.priceCents, stock: variant.stock, image: variant.imageUrl || product.imageUrl }
      : { id: 'single', name: '', price: product.priceCents, stock: product.stock, image: product.imageUrl },
  }
}

// 地址簿读取失败时降级为临时手填地址，不阻断主下单链路
async function loadAddressOptions() {
  try { return { entries: await api.listAddresses(), unavailable: false } }
  catch { return { entries: [], unavailable: true } }
}

// 购物车多商品合并结算：校验勾选项是否仍全部存在且未失效（下架/缺货）
async function loadCartCheckout(shop: string, ids: string[]) {
  const rows = await api.listCart()
  const cartItems = rows.filter(row => row.shopId === shop && ids.includes(row.id))
  if (!cartItems.length || cartItems.length !== ids.length || cartItems.some(row => row.unavailable)) {
    throw new Error('所选商品发生变化，请返回购物车调整后再结算。')
  }
  const first = cartItems[0]
  return { item: { shopId: shop, shopName: first.shopName, name: first.itemName }, option: {
    id: first.variantId ?? 'single', name: first.variantName, stock: first.stock, price: first.price, image: first.image,
  }, cartItems }
}

// 核心数据加载器：校验顾客会话后，按当前子路由拉取对应数据或完成登录后的自动加购回跳
async function reload() {
  const request = ++sequence
  const current = route.value
  const pending = current.adding ? readPendingCart(shop, productId) : undefined
  pendingCart.value = pending
  loading.value = true
  error.value = ''
  try {
    const viewer = await api.getCustomerSession()
    if (request !== sequence) return
    customer.value = viewer
    if (!viewer) return
    if (current.adding) {
      // 未登录加购续传：登录成功后自动将 sessionStorage 中的待加购草稿写入服务端，随后跳回原商品详情页展示横幅
      if (pending) {
        await api.addCartItem(viewer, pending)
        clearPendingCart(pending)
        saveCartNotice(pending)
      }
      if (request === sequence) window.location.replace(productLink.value)
    } else if (current.checkout) {
      const [result, options] = await Promise.all([
        current.cartShop ? loadCartCheckout(current.cartShop, current.ids) : loadCheckout(), loadAddressOptions(),
      ])
      if (request === sequence) {
        quote.value = result
        addressBook.value = options
      }
    } else if (current.order) {
      const result = await api.loadOrder('customer', current.order)
      if (request === sequence) active.value = result
    }
  } catch (cause) {
    if (request === sequence) error.value = explanation(cause)
  } finally {
    if (request === sequence) loading.value = false
  }
}

async function authenticate(input: Customer & { password: string }, register: boolean): Promise<undefined> {
  await api.authenticate(input, register)
  return undefined
}

function signedIn() {
  if (storefrontReturn && hash.value === '#orders') window.location.replace(storefrontReturn)
  else void reload()
}

function emailBound(email: string, maskedEmail: string) {
  if (customer.value) customer.value = { ...customer.value, email, maskedEmail }
}

async function signOut() {
  if (!customer.value || signingOut.value) return
  signingOut.value = true
  try {
    await api.signOut(customer.value)
    ++sequence
    loading.value = false
    customer.value = null
    error.value = ''
    message.value = ''
    active.value = undefined
    quote.value = undefined
    addressBook.value = { entries: [], unavailable: false }
  } catch (cause) {
    message.value = explanation(cause)
  } finally { signingOut.value = false }
}

// 提交订单（兼容购物车结算与单品直购）；捕获 409 价格/库存变动时透传最新数值供 OrderCheckout 原地提示二次确认
async function checkout(input: CheckoutRequest, selection?: CartSelection[]): Promise<CheckoutResult> {
  if (!customer.value) return { error: '请先登录后继续下单。' }
  try {
    if (selection) {
      const { requestId, shopId, recipient, phone, address } = input
      return { order: await api.placeCart(customer.value, requestId, shopId, { recipient, phone, address }, selection) }
    }
    return { order: await api.place(customer.value, productId, input) }
  } catch (cause) {
    if (cause instanceof api.OrderRequestError && cause.status === 401) {
      customer.value = null
      message.value = cause.message
    }
    return cause instanceof api.OrderRequestError
      ? { error: cause.message, latestPrice: cause.latestPrice, available: cause.available, latestPrices: cause.latestPrices }
      : { error: explanation(cause) }
  }
}

function open(order: OrderView) {
  window.location.hash = listLink + '/' + encodeURIComponent(order.number)
}

function placed(order: OrderView) {
  message.value = '订单已提交。'
  open(order)
}

function backToProduct() {
  window.location.href = (hash.value === '#orders' && storefrontReturn) || productLink.value
}
function backToShop() { window.location.href = shopLink.value }
function backToList() { window.location.hash = listLink }
function backFromCheckout() {
  if (route.value.cartShop) window.location.hash = '#cart'
  else backToProduct()
}

function checkoutCart(shop: string, ids: string[]) {
  window.location.hash = `#cart-checkout/${shop}/${ids.join(',')}`
}

async function apply(action: OrderAction) {
  const order = active.value
  if (!order || !customer.value) return '会话已失效。'
  if (action.type !== 'cancel' && action.type !== 'receive') return '此操作不可用。'
  try {
    const result = await api.changeOrder('customer', customer.value, order.number, action)
    if (active.value?.number === order.number) active.value = result
  } catch (cause) {
    if (cause instanceof api.OrderRequestError && (cause.status === 401 || cause.status === 409)) void reload()
    return explanation(cause)
  }
}

function sync() {
  const fromList = route.value.list
  if (route.value.checkout) returnCheckout.value = hash.value
  hash.value = window.location.hash
  if (fromList && route.value.list) return
  void reload()
  void nextTick(() => { window.scrollTo(0, 0); stage.value?.focus({ preventScroll: true }) })
}

onMounted(() => {
  window.addEventListener('hashchange', sync)
  void reload()
})
onUnmounted(() => { ++sequence; window.removeEventListener('hashchange', sync) })
</script>

<template>
  <CustomerHeader :store-href="shopLink" customer-pages="" :messages-enabled="!!customer" :order-query-href="orderHref(undefined, shop)"
    :current="route.support ? 'messages' : route.cart || route.cartShop ? 'cart' : route.addresses ? 'addresses' : route.checkout || route.adding ? undefined : 'orders'">
    <template v-if="customer">
      <span class="customer-header-name" :title="customer.nickname">{{ customer.nickname }}</span>
      <CustomerAccountActions :session="customer" binding @bound="emailBound" />
      <button type="button" aria-label="退出顾客账号" :disabled="signingOut" @click="signOut">退出</button>
    </template>
  </CustomerHeader>
  <main ref="stage" class="workspace customer-page" :class="{ 'customer-support-page': route.support && customer && !loading && !error }" tabindex="-1">
    <p v-if="message" class="feedback" role="status">{{ message }} <button type="button" class="text" aria-label="关闭提示" @click="message = ''">×</button></p>
    <section v-if="loading" class="card empty" role="status">正在加载…</section>
    <section v-else-if="error" class="card empty" role="alert">
      <h1>{{ route.adding ? '无法加入购物车' : route.checkout ? '无法确认订单' : '无法读取订单' }}</h1><p>{{ error }}</p>
      <p v-if="route.adding && pendingCart" class="subtle pending-cart">{{ pendingCart.itemName || '已选商品' }} · {{ pendingCart.variantName || (pendingCart.variantId ? '原选款式' : '单款') }} · {{ pendingCart.quantity }} 件</p>
      <button v-if="!route.adding || pendingCart" type="button" class="button primary" @click="reload">{{ route.adding ? '重试加购' : '重试' }}</button>
      <a class="text" :href="route.cartShop ? '#cart' : route.checkout || route.adding ? productLink : listLink">{{ route.adding ? '返回修改' : '返回' }}</a>
    </section>
    <CustomerAuth v-else-if="!customer" email-otp :next="storefrontReturn && hash === '#orders' ? (source.kind === 'shop' && source.id ? 'product' : 'shop') : route.support ? 'support' : route.adding ? 'add-to-cart' : route.checkout ? 'checkout' : route.addresses ? 'addresses' : route.cart ? 'cart' : 'orders'" :authenticate="authenticate"
      @signed-in="signedIn" @back="backToProduct" />
    <SupportWorkspace v-else-if="route.support" role="customer" :session="customer" :initial-entry="initialSupport" :shop-entry="shopAssistant" />
    <CustomerAddressBook v-else-if="route.addresses" :session="customer" :checkout-link="returnCheckout" />
    <ShoppingCart v-else-if="route.cart" :session="customer" @checkout="checkoutCart" />
    <OrderCheckout v-else-if="route.checkout && quote" :item="quote.item" :option="quote.option" :place="checkout"
      :addresses="addressBook.entries" :address-unavailable="addressBook.unavailable" :initial-quantity="initialQuantity" :cart-items="quote.cartItems"
      @placed="placed" @back="backFromCheckout" />
    <template v-else-if="route.order && active">
      <OrderDetails :key="active.number" :order="active" role="customer" :apply="apply" :contact-href="shopAssistantHref(active.shopId, 'order', active.number)" @back="backToList" />
      <CustomerAfterSales v-if="active.status === 'shipped' || active.status === 'completed'" :key="'after-sales-' + active.number" :order="active" :session="customer" :focused-ticket="focusedTicket" />
    </template>
    <CustomerOrderLists v-else-if="route.list && customer" :kind="route.kind" :shop="shop" :session="customer" @open="open" @browse="backToShop" />
  </main>
</template>

<style scoped>
main.customer-support-page {
  --support-shell-height: auto;
  display: flex;
  flex-direction: column;
  height: calc(100dvh - var(--customer-header-height));
  min-height: 440px;
  padding-block: clamp(12px, 2.4dvh, 24px);
}

.customer-support-page :deep(.support-workspace) { flex: 1; min-height: 0; }
.pending-cart { overflow-wrap: anywhere; }
</style>
