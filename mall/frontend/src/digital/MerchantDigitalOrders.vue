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
const syncBusy = shallowRef(false)
const syncMessage = shallowRef('')
const busy = shallowRef(false)
const error = shallowRef('')
const balanceError = shallowRef('')
const search = shallowRef('')
const exceptionsOnly = shallowRef(false)
const page = shallowRef(0)
const pageSize = 30
async function changePage(index: number) {
  page.value = index
  await refresh()
}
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
  try {
    const endpoint = exceptionsOnly.value ? 'digital-orders/exceptions?page=' + page.value : 'digital-orders'
    orders.value = await merchant<MerchantOrder[]>(props.session, endpoint)
    if (exceptionsOnly.value && !orders.value.length && page.value > 0) {
      page.value--
      orders.value = await merchant<MerchantOrder[]>(props.session, 'digital-orders/exceptions?page=' + page.value)
    }
  }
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

async function syncStock() {
  if (syncBusy.value) return
  syncBusy.value = true
  balanceError.value = ''
  syncMessage.value = ''
  try {
    const result = await merchant<{ synced: number; failed: number }>(props.session, 'upstream/sync-stock', 'POST')
    syncMessage.value = result.failed > 0
      ? `已同步 ${result.synced} 个规格的官方库存（${result.failed} 个失败）`
      : `已同步 ${result.synced} 个规格的官方库存`
  } catch (cause) { balanceError.value = message(cause) }
  finally { syncBusy.value = false }
}

onMounted(() => { void refresh(); void balance() })
</script>

<template>
  <section class="digital-panel">
    <div class="digital-section-heading">
      <div>
        <h1>数字订单</h1>
        <p v-if="!exceptionsOnly" class="digital-muted">待核款 {{ pending }} 笔</p>
      </div>
      <div class="digital-actions">
        <span v-if="upstream?.connected">上游余额 <strong>{{ formatPrice(upstream.balanceCents ?? 0) }}</strong></span>
        <span v-else class="digital-muted">{{ upstream?.enabled ? '上游暂不可用' : '上游未启用' }}</span>
        <button type="button" class="button secondary" :disabled="balanceBusy" @click="balance">刷新余额</button>
        <button v-if="upstream?.enabled" type="button" class="button secondary" :disabled="syncBusy" @click="syncStock">
          {{ syncBusy ? '同步中…' : '同步官方库存' }}
        </button>
      </div>
    </div>
    <p v-if="syncMessage" class="digital-muted" role="status">{{ syncMessage }}</p>
    <p v-if="balanceError || upstream?.error" class="digital-error">{{ balanceError || upstream?.error }}</p>
    <template v-if="!number">
      <div class="digital-section-heading digital-order-filter">
        <label><input v-model="exceptionsOnly" type="checkbox" :disabled="busy" @change="changePage(0)" /> 已付款待交付异常</label>
        <label>搜索订单 <input v-model="search" type="search" placeholder="订单号、手机号或商品" /></label>
        <button type="button" class="button secondary" :disabled="busy" @click="refresh">刷新订单</button>
      </div>
      <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
      <p v-else-if="busy && !orders.length" role="status">正在读取数字订单…</p>
      <p v-else-if="!visible.length" class="digital-muted">暂无符合条件的订单。</p>
      <ul v-else class="digital-list digital-merchant-orders">
        <li v-for="item in visible" :key="item.number" :class="{ 'needs-confirmation': item.status === 'paid_pending_confirm' || item.exceptionStatus === 'open' }">
          <a :href="'#digital/orders/' + encodeURIComponent(item.number)">
            <strong>{{ item.itemName }} · {{ item.variantName }}</strong>
            <span>{{ item.buyerPhone }}</span><span>{{ formatPrice(item.totalCents) }}</span>
            <span>{{ statusLabels[item.status] }}<template v-if="item.exceptionStatus === 'open'"> · 待认领</template>
              <template v-else-if="item.exceptionStatus === 'claimed'"> · 已认领</template></span>
          </a>
        </li>
      </ul>
      <nav v-if="exceptionsOnly" class="digital-actions" aria-label="异常订单分页">
        <button type="button" class="button secondary" :disabled="busy || page === 0" @click="changePage(page - 1)">上一页</button>
        <span>第 {{ page + 1 }} 页</span>
        <button type="button" class="button secondary" :disabled="busy || orders.length < pageSize" @click="changePage(page + 1)">下一页</button>
      </nav>
    </template>
  </section>
  <MerchantDigitalOrderDetail v-if="number" :key="number" :number="number" :session="session"
    :upstream-enabled="upstream?.enabled ?? false" @changed="refresh" />
</template>
