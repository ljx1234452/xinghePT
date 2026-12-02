<script setup lang="ts">
import { newRequestId } from '../request-id'
/**
 * 确认订单与提交结算组件（同时支持单品立即购买与购物车多商品合并结算）。
 * 核心机制：
 * - 实例级固定 requestId 保障弱网重试下的下单幂等性；
 * - 提交时携带前端已知的 confirmedPrice，若后端检测到商家改价或库存缩减，将返回 latestPrice / latestPrices / available，
 *   前端原地刷新展示最新金额并将按钮文案切换为“确认新价格并提交”，避免顾客盲目以变动后的价格成交。
 */
import { computed, reactive, shallowRef } from 'vue'
import AddressFields from './AddressFields.vue'
import { amount, exampleAddress, type CartItem, type CartSelection, type CheckoutRequest, type CheckoutResult, type OrderView, type SavedAddress, type Variant } from './model'

const { item, option, place, addresses = [], addressUnavailable = false, initialQuantity = 1, cartItems } = defineProps<{
  item: { shopId: string; shopName: string; name: string }
  option: Variant
  place: (input: CheckoutRequest, selection?: CartSelection[]) => CheckoutResult | Promise<CheckoutResult>
  addresses?: SavedAddress[]
  addressUnavailable?: boolean
  initialQuantity?: number
  cartItems?: CartItem[]
}>()
const showExamples = import.meta.env.MODE === 'prototype'
const emit = defineEmits<{ back: []; placed: [order: OrderView] }>()
const form = reactive({ recipient: '', phone: '', address: '' })
const quantity = shallowRef(initialQuantity)
const pricedItems = shallowRef(cartItems)
const selected = shallowRef(addresses[0]?.id ?? '')
const delivery = computed(() => addresses.find(entry => entry.id === selected.value)?.delivery)
const confirmedPrice = shallowRef(option.price)
const available = shallowRef(option.stock)
const problem = shallowRef('')
const priceChanged = shallowRef(false)
const saved = shallowRef(false)
const busy = shallowRef(false)
// 整个确认页生命周期共享同一个幂等键，防止网络超时后重交产生重复订单
const requestId = newRequestId()
const total = computed(() => pricedItems.value
  ? pricedItems.value.reduce((sum, line) => sum + line.quantity * line.price, 0)
  : (Number.isSafeInteger(quantity.value) && quantity.value > 0 ? quantity.value : 0) * confirmedPrice.value)

async function submit() {
  if (saved.value || busy.value) return
  busy.value = true
  let result: CheckoutResult
  try {
    result = await place({
      ...(delivery.value ?? form), requestId, shopId: item.shopId, optionId: option.id,
      quantity: Number(quantity.value), confirmedPrice: confirmedPrice.value,
    }, pricedItems.value?.map(line => ({ id: line.id, quantity: line.quantity, confirmedPrice: line.price })))
  } catch (error) {
    problem.value = error instanceof Error ? error.message : '订单提交失败，请重试。'
    return
  } finally {
    busy.value = false
  }
  // 服务端返回业务冲突时，同步最新可售库存与单价，引导用户核对后再次点击提交
  if ('error' in result) {
    problem.value = result.error
    if (result.available !== undefined) available.value = result.available
    if (result.latestPrice !== undefined) {
      confirmedPrice.value = result.latestPrice
      priceChanged.value = true
    }
    if (result.latestPrices && pricedItems.value) {
      const changes = result.latestPrices
      pricedItems.value = pricedItems.value.map(line => ({ ...line, price: changes[line.id] ?? line.price }))
      priceChanged.value = true
    }
    return
  }
  saved.value = true
  emit('placed', result.order)
}
</script>

<template>
  <button type="button" class="back text" @click="emit('back')">‹ {{ pricedItems ? '返回购物车' : '返回商品详情' }}</button>
  <header class="heading">
    <h1>确认订单</h1>
    <span class="test-tag">无需付款</span>
  </header>
  <form class="checkout-grid" @submit.prevent="submit">
    <section class="card form-panel" aria-labelledby="delivery-title">
      <header class="panel-heading">
        <h2 id="delivery-title">收货信息</h2>
        <a v-if="!showExamples" class="text" href="#addresses">管理地址</a>
        <button v-else type="button" class="text" @click="Object.assign(form, exampleAddress)">填入示例地址</button>
      </header>
      <div v-if="addresses.length" class="fields address-choice">
        <label>收货地址
          <select v-model="selected" :disabled="busy">
            <option v-for="entry in addresses" :key="entry.id" :value="entry.id">{{ entry.delivery.recipient }} · {{ entry.delivery.address }}</option>
            <option value="">临时填写新地址</option>
          </select>
        </label>
      </div>
      <p v-if="addressUnavailable" class="feedback warning address-choice" role="status">地址簿暂时无法读取，可以临时填写收货信息。</p>
      <div v-if="delivery" class="selected-address" aria-live="polite">
        <p><strong>{{ delivery.recipient }}</strong> <span class="subtle numeric">{{ delivery.phone }}</span></p>
        <p>{{ delivery.address }}</p>
      </div>
      <AddressFields v-else v-model:recipient="form.recipient" v-model:phone="form.phone" v-model:address="form.address" />
    </section>

    <section class="card receipt-panel" aria-labelledby="summary-title">
      <header class="panel-heading"><h2 id="summary-title">订单摘要</h2></header>
      <p class="receipt-shop">{{ item.shopName }}</p>
      <div v-for="line in pricedItems" :key="line.id" class="item-line">
        <img v-if="line.image" :src="line.image" alt="" /><span v-else class="item-placeholder" aria-hidden="true">商品</span>
        <div><strong>{{ line.itemName }}</strong><p class="subtle">{{ line.variantName ? line.variantName + ' · ' : '' }}{{ amount(line.price) }} × {{ line.quantity }} 件</p></div>
        <span class="numeric">{{ amount(line.price * line.quantity) }}</span>
      </div>
      <div v-if="!pricedItems" class="item-line">
        <img v-if="option.image" :src="option.image" alt="" /><span v-else class="item-placeholder" aria-hidden="true">商品</span>
        <div><strong>{{ item.name }}</strong><p v-if="option.name" class="subtle">{{ option.name }}</p></div>
        <span class="numeric">{{ amount(confirmedPrice) }}</span>
      </div>
      <div v-if="!pricedItems" class="quantity-line">
        <label for="quantity">购买数量</label>
        <div class="stepper">
          <button type="button" aria-label="减少数量" :disabled="quantity <= 1" @click="quantity--">−</button>
          <input id="quantity" v-model.number="quantity" type="number" min="1" :max="available || undefined" inputmode="numeric" required />
          <button type="button" aria-label="增加数量" :disabled="quantity >= available" @click="quantity++">+</button>
        </div>
        <span class="subtle small">可售 {{ available }} 件</span>
      </div>
      <div class="receipt-total"><span>商品总额</span><strong class="numeric">{{ amount(total) }}</strong></div>
      <p v-if="problem" class="feedback warning" role="alert">{{ problem }}</p>
      <button type="submit" class="button primary full" :disabled="saved || busy || (!pricedItems && available === 0)">{{ busy ? '正在提交…' : priceChanged ? '确认新价格并提交' : '提交订单' }}</button>
    </section>
  </form>
</template>

<style scoped>
.address-choice { margin-bottom: 14px; }
.address-choice select { text-overflow: ellipsis; }
.selected-address { display: grid; gap: 4px; padding: 12px 14px; border: 1px solid var(--line); border-radius: 8px; background: #f6f9ff; overflow-wrap: anywhere; white-space: pre-wrap; }
.selected-address strong { margin-inline-end: 7px; }
</style>
