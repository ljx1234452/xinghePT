<script setup lang="ts">
import { newRequestId } from '../request-id'
/**
 * 纯前端内存态双视角（C 端顾客 / B 端商家）订单闭环交互原型。
 * 内置“场景模拟”工具栏（实时改价、设库存售罄、商品上下架、店铺停用恢复），
 * 用于在不依赖后端服务的情况下演示验证下单冲突拦截、取消审批、库存回补与发货收货全流程。
 */
import { computed, nextTick, reactive, shallowRef, useTemplateRef } from 'vue'
import CustomerAuth from './CustomerAuth.vue'
import OrderCheckout from './OrderCheckout.vue'
import OrderDetails from './OrderDetails.vue'
import OrderDirectory from './OrderDirectory.vue'
import { amount, cancelOrder, examples, initialCatalog, initialOrders, placeOrder, receiveOrder, shipOrder, shops,
  type CheckoutRequest, type CheckoutResult, type Customer, type OrderAction, type OrderView, type Role, type ShopId } from './model'

type CustomerPage = 'product' | 'shop' | 'auth' | 'checkout' | 'orders' | 'detail'
type MerchantPage = 'orders' | 'detail'
type LoginDestination = 'checkout' | 'orders' | 'product' | 'shop'
const catalog = reactive(initialCatalog())
const orders = reactive(initialOrders(catalog))
const accounts = [...examples]
const customer = shallowRef<Customer>()
const role = shallowRef<Role>('customer')
const customerPage = shallowRef<CustomerPage>('product')
const merchantPage = shallowRef<MerchantPage>('orders')
const customerShop = shallowRef<ShopId>('a')
const merchantShop = shallowRef<ShopId>('a')
const options = reactive<Record<ShopId, string>>({ a: 'blue', b: 'single' })
const loginDestination = shallowRef<LoginDestination>('product')
const activeCustomerOrder = shallowRef('')
const activeMerchantOrder = shallowRef('')
const banner = shallowRef('')
const scenarioNote = shallowRef('')
const stage = useTemplateRef<HTMLElement>('stage')
const scenarioMenu = useTemplateRef<HTMLDetailsElement>('scenarioMenu')

const item = computed(() => catalog[customerShop.value])
const option = computed(() => item.value.variants.find(variant => variant.id === options[customerShop.value]) ?? item.value.variants[0])
const purchasable = computed(() => item.value.enabled && item.value.published && option.value.stock > 0)
const currentShop = computed(() => catalog[merchantShop.value])
const customerOrders = computed(() => orders.filter(order => order.owner === customer.value?.username))
const merchantOrders = computed(() => orders.filter(order => order.shopId === merchantShop.value))
const activeOrder = computed(() => role.value === 'customer'
  ? customerOrders.value.find(order => order.number === activeCustomerOrder.value)
  : merchantOrders.value.find(order => order.number === activeMerchantOrder.value))
const visibleShops = computed(() => shops.filter(id => catalog[id].enabled))

function go<T>(page: { value: T }, next: T) {
  page.value = next
  banner.value = ''
  void nextTick(() => { window.scrollTo(0, 0); stage.value?.focus({ preventScroll: true }) })
}

function goCustomer(page: CustomerPage) {
  go(customerPage, page)
}

function goMerchant(page: MerchantPage) {
  go(merchantPage, page)
}

function showRole(next: Role) {
  go(role, next)
  if (scenarioMenu.value) scenarioMenu.value.open = false
}

function showProduct(shopId = customerShop.value) {
  customerShop.value = shopId
  go(customerPage, 'product')
}

function requireCustomer(destination: LoginDestination) {
  loginDestination.value = destination
  go(customerPage, customer.value ? destination : 'auth')
}

function authenticate(input: Customer & { password: string }, register: boolean) {
  const username = input.username.trim().toLowerCase()
  const existing = accounts.find(account => account.username === username)
  if (register) {
    if (!/^[a-z0-9_.-]{3,32}$/.test(username)) return '用户名使用 3–32 个字母、数字、点、下划线或连字符。'
    if (existing) return '该用户名已注册，请直接登录。'
    if (!input.nickname.trim() || Array.from(input.password).length < 8) return '请输入昵称和至少 8 个字符的密码。'
    customer.value = { username, nickname: input.nickname.trim() }
    accounts.push({ ...customer.value, password: input.password })
  } else {
    if (!existing || existing.password !== input.password) return '用户名或密码有误，请重试。'
    customer.value = { username: existing.username, nickname: existing.nickname }
  }
}

function signOut() {
  customer.value = undefined
  activeCustomerOrder.value = ''
  showProduct()
}

function checkout(input: CheckoutRequest): CheckoutResult {
  if (!customer.value) return { error: '请先登录后继续下单。' }
  return placeOrder(catalog, orders, customer.value.username, input)
}

function openOrder(order: OrderView) {
  if (role.value === 'customer') {
    activeCustomerOrder.value = order.number
    go(customerPage, 'detail')
  } else {
    activeMerchantOrder.value = order.number
    go(merchantPage, 'detail')
  }
}

function placed(order: OrderView) {
  openOrder(order)
  banner.value = '测试订单已提交。'
}

// 原型模式下的订单状态流转处理器：区分顾客发起取消申请（待审批）与商家直接取消/审批/发货权限
function act(action: OrderAction) {
  const order = activeOrder.value
  if (!order) return '订单不可查看。'
  if (role.value === 'merchant' && !currentShop.value.enabled) return '店铺已停用，恢复后可继续处理订单。'
  const pending = order.cancelRequest?.status === 'pending' ? order.cancelRequest : undefined
  if (action.type === 'cancel') {
    if (pending) return '取消申请正在等待商家审批。'
    if (role.value === 'merchant') return cancelOrder(catalog, order, { by: 'merchant', reason: action.reason })
    if (order.status !== 'pending') return '订单状态已变化，请查看最新详情。'
    order.cancelRequest = { id: newRequestId(), status: 'pending', reason: action.reason, requestedAt: Date.now() }
    return
  }
  if (role.value === 'merchant') {
    if (action.type === 'ship') return pending ? '请先审批顾客的取消申请。' : shipOrder(order, action.shipping)
    if (action.type === 'approve-cancel' || action.type === 'reject-cancel') {
      if (!pending || pending.id !== action.requestId) return '取消申请已变化。'
      if (action.type === 'approve-cancel') {
        const error = cancelOrder(catalog, order, { by: 'customer', reason: pending.reason })
        if (error) return error
        order.cancelRequest = { ...pending, status: 'approved', reviewedAt: Date.now() }
      } else {
        order.cancelRequest = { ...pending, status: 'rejected', reviewReason: action.reason, reviewedAt: Date.now() }
      }
      return
    }
    return '此操作仅由顾客完成。'
  }
  if (action.type === 'receive') return receiveOrder(order)
  return '此操作仅由商家完成。'
}

function viewMerchantShop() {
  showRole('customer')
  showProduct(merchantShop.value)
}

// 故障与边界场景注入：用于测试结算页改价重确认、售罄禁用、商品下架与店铺停用表现
function changeScenario(kind: 'price' | 'stock' | 'publication' | 'shop') {
  const label = option.value.name || item.value.name
  if (kind === 'price') {
    option.value.price += 200
    scenarioNote.value = `「${label}」售价已更新为 ${amount(option.value.price)}。`
  } else if (kind === 'stock') {
    option.value.stock = 0
    scenarioNote.value = `「${label}」的可售库存已设为 0。`
  } else if (kind === 'publication') {
    item.value.published = !item.value.published
    scenarioNote.value = item.value.published ? '商品已恢复上架。' : '商品已下架。'
  } else {
    item.value.enabled = !item.value.enabled
    scenarioNote.value = item.value.enabled ? `${item.value.shopName}已恢复营业。` : `${item.value.shopName}已停用，顾客仍可处理历史订单。`
  }
  if (scenarioMenu.value) scenarioMenu.value.open = false
}
</script>

<template>
  <header class="review-bar">
    <div class="review-inner">
      <span class="preview-label">交互原型</span>
      <div class="review-switch" aria-label="原型视角">
        <button type="button" :aria-pressed="role === 'customer'" @click="showRole('customer')">C 端顾客</button>
        <button type="button" :aria-pressed="role === 'merchant'" @click="showRole('merchant')">B 端商家</button>
      </div>
      <details ref="scenarioMenu" class="scenarios">
        <summary>场景模拟</summary>
        <div class="scenario-actions">
          <p class="subtle small">{{ item.shopName }} · {{ option.name || item.name }}</p>
          <button type="button" @click="changeScenario('price')">上调当前款价格</button>
          <button type="button" @click="changeScenario('stock')">当前款售罄</button>
          <button type="button" @click="changeScenario('publication')">{{ item.published ? '下架商品' : '恢复上架' }}</button>
          <button type="button" @click="changeScenario('shop')">{{ item.enabled ? '停用店铺' : '恢复店铺' }}</button>
        </div>
      </details>
    </div>
  </header>
  <p v-if="scenarioNote" class="scenario-note" role="status">
    {{ scenarioNote }} <button type="button" class="text" aria-label="关闭场景提示" @click="scenarioNote = ''">×</button>
  </p>

  <template v-if="role === 'customer'">
    <header class="store-top">
      <div class="store-top-inner">
        <button type="button" class="brand text" @click="goCustomer('shop')"><span class="brand-mark" aria-hidden="true">星</span><span>星河商城</span></button>
        <nav aria-label="顾客导航">
          <button type="button" class="text" @click="goCustomer('shop')">店铺</button>
          <button type="button" class="text" @click="requireCustomer('orders')">我的订单</button>
          <template v-if="customer">
            <span class="account-label">{{ customer.nickname }}</span>
            <button type="button" class="text muted" @click="signOut">退出顾客账号</button>
          </template>
          <button v-else-if="customerPage !== 'auth'" type="button" class="button secondary small-button"
            @click="requireCustomer(customerPage === 'shop' ? 'shop' : 'product')">登录 / 注册</button>
        </nav>
      </div>
    </header>
    <main ref="stage" class="workspace customer-workspace" tabindex="-1">
      <p v-if="banner" class="feedback success" role="status">{{ banner }}</p>
      <template v-if="customerPage === 'product'">
        <button type="button" class="back text" @click="goCustomer('shop')">‹ 返回店铺</button>
        <section v-if="item.enabled && item.published" class="card product-detail">
          <div class="product-photo"><img :src="option.image" :alt="item.name + (option.name ? ' ' + option.name : '')" /></div>
          <div class="product-info">
            <p class="product-shop">{{ item.shopName }}</p>
            <h1>{{ item.name }}</h1>
            <p class="subtle product-copy">{{ item.description }}</p>
            <strong class="price numeric">{{ amount(option.price) }}</strong>
            <div v-if="item.variants.length > 1" class="variant-field">
              <h2>选择款式</h2>
              <div class="choice-row" aria-label="选择款式">
                <button v-for="variant in item.variants" :key="variant.id" type="button"
                  :aria-pressed="option.id === variant.id" @click="options[item.shopId] = variant.id">
                  {{ variant.name }}<span v-if="!variant.stock" class="small subtle">缺货</span>
                </button>
              </div>
            </div>
            <p class="stock" :class="{ depleted: !option.stock }">{{ option.stock ? '可售 ' + option.stock + ' 件' : '当前款暂时缺货' }}</p>
            <button type="button" class="button primary purchase" :disabled="!purchasable" @click="requireCustomer('checkout')">{{ purchasable ? '立即购买' : '暂时缺货' }}</button>
          </div>
        </section>
        <section v-else class="card empty" role="status">
          <h1>{{ item.enabled ? '商品暂不可用' : '店铺暂不可用' }}</h1>
          <button type="button" class="button primary" @click="requireCustomer('orders')">查看我的订单</button>
        </section>
      </template>
      <template v-else-if="customerPage === 'shop'">
        <header class="heading"><h1>店铺</h1></header>
        <div class="shop-grid">
          <article v-for="id in visibleShops" :key="id" class="card shop-card">
            <h2>{{ catalog[id].shopName }}</h2>
            <button v-if="catalog[id].published" type="button" class="shop-product" @click="showProduct(id)">
              <img :src="catalog[id].variants[0].image" alt="" /><span><strong>{{ catalog[id].name }}</strong><small class="numeric">{{ amount(catalog[id].variants[0].price) }}</small></span>
            </button>
            <p v-else class="subtle">暂无上架商品。</p>
          </article>
        </div>
        <p v-if="!visibleShops.length" class="card empty subtle">当前暂无营业店铺。</p>
      </template>
      <CustomerAuth v-else-if="customerPage === 'auth'" :next="loginDestination" :authenticate="authenticate"
        @signed-in="goCustomer(loginDestination)" @back="goCustomer(loginDestination === 'shop' ? 'shop' : 'product')" />
      <OrderCheckout v-else-if="customerPage === 'checkout' && customer" :item="item" :option="option" :place="checkout" @back="showProduct()" @placed="placed" />
      <OrderDirectory v-else-if="customerPage === 'orders'" role="customer" :orders="customerOrders" @open="openOrder" @browse="goCustomer('shop')" />
      <OrderDetails v-else-if="customerPage === 'detail' && activeOrder" :key="activeOrder.number" :order="activeOrder" role="customer" :apply="act" @back="goCustomer('orders')" />
    </main>
  </template>

  <div v-else class="merchant-shell">
    <aside class="merchant-rail">
      <button type="button" class="brand text" @click="goMerchant('orders')"><span class="brand-mark" aria-hidden="true">星</span><span>星河商城<small>商家工作台</small></span></button>
      <nav aria-label="商家导航"><button type="button" aria-current="page" @click="goMerchant('orders')">订单管理</button><button type="button" @click="viewMerchantShop">查看店铺</button></nav>
    </aside>
    <div class="merchant-main">
      <header class="merchant-top">
        <p>商家后台 <span aria-hidden="true">/</span> <strong>{{ merchantPage === 'detail' ? '订单详情' : '订单管理' }}</strong></p>
        <label>当前店铺<select v-model="merchantShop" @change="goMerchant('orders')"><option v-for="id in shops" :key="id" :value="id">{{ catalog[id].shopName }}</option></select></label>
      </header>
      <main ref="stage" class="workspace merchant-workspace" tabindex="-1">
        <section v-if="!currentShop.enabled" class="card empty">
          <h1>店铺已停用</h1><p class="subtle">恢复营业后可继续处理本店订单。</p>
        </section>
        <OrderDetails v-else-if="merchantPage === 'detail' && activeOrder" :key="activeOrder.number" :order="activeOrder" role="merchant" :apply="act" @back="goMerchant('orders')" />
        <OrderDirectory v-else :key="merchantShop" role="merchant" :orders="merchantOrders" @open="openOrder" />
      </main>
    </div>
  </div>
</template>
