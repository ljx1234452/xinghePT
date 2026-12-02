<script setup lang="ts">
import { computed, onMounted, shallowRef } from 'vue'
import { formatPrice } from '../format-price'
import type { MerchantSession } from '../product-api'
import { merchant, message, statusLabels, type MerchantOrder, type UpstreamStatus } from './api'
import MerchantDigitalOrderDetail from './MerchantDigitalOrderDetail.vue'

const props = defineProps<{ session: MerchantSession; number?: string }>()
const orders = shallowRef<MerchantOrder[]>([])
const upstream = shallowRef<UpstreamStatus>()
const balanceBusy = shallowRef(false)
const busy = shallowRef(false)
const error = shallowRef('')
const balanceError = shallowRef('')
const search = shallowRef('')
const pending = computed(() => orders.value.filter(order => order.status === 'paid_pending_confirm').length)
const visible = computed(() => {
  const query = search.value.trim().toLocaleLowerCase()
  return orders.value.filter(item => [item.number, item.buyerPhone, item.itemName, item.variantName]
    .some(value => value.toLocaleLowerCase().includes(query)))
})

async function refresh() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { orders.value = await merchant<MerchantOrder[]>(props.session, 'digital-orders') }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function balance() {
  if (balanceBusy.value) return
  balanceBusy.value = true
  balanceError.value = ''
  try { upstream.value = await merchant<UpstreamStatus>(props.session, 'upstream/status') }
  catch (cause) { balanceError.value = message(cause) }
  finally { balanceBusy.value = false }
}

onMounted(() => { void refresh(); void balance() })
</script>

<template>
  <section class="digital-panel">
    <div class="digital-section-heading">
      <div>
        <h1>数字订单</h1>
        <p class="digital-muted">待核款 {{ pending }} 笔</p>
      </div>
      <div class="digital-actions">
        <span v-if="upstream?.connected">上游余额 <strong>{{ formatPrice(upstream.balanceCents ?? 0) }}</strong></span>
        <span v-else class="digital-muted">{{ upstream?.enabled ? '上游暂不可用' : '上游未启用' }}</span>
        <button type="button" class="button secondary" :disabled="balanceBusy" @click="balance">刷新余额</button>
      </div>
    </div>
    <p v-if="balanceError || upstream?.error" class="digital-error">{{ balanceError || upstream?.error }}</p>
    <template v-if="!number">
      <div class="digital-section-heading digital-order-filter">
        <label>搜索订单 <input v-model="search" type="search" placeholder="订单号、手机号或商品" /></label>
        <button type="button" class="button secondary" :disabled="busy" @click="refresh">刷新订单</button>
      </div>
      <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
      <p v-else-if="busy && !orders.length" role="status">正在读取数字订单…</p>
      <p v-else-if="!visible.length" class="digital-muted">暂无符合条件的订单。</p>
      <ul v-else class="digital-list digital-merchant-orders">
        <li v-for="item in visible" :key="item.number" :class="{ 'needs-confirmation': item.status === 'paid_pending_confirm' }">
          <a :href="'#digital/orders/' + encodeURIComponent(item.number)">
            <strong>{{ item.itemName }} · {{ item.variantName }}</strong>
            <span>{{ item.buyerPhone }}</span><span>{{ formatPrice(item.totalCents) }}</span>
            <span>{{ statusLabels[item.status] }}</span>
          </a>
        </li>
      </ul>
    </template>
  </section>
  <MerchantDigitalOrderDetail v-if="number" :key="number" :number="number" :session="session"
    :upstream-enabled="upstream?.enabled ?? false" @changed="refresh" />
</template>
