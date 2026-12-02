<script setup lang="ts">
import { computed, shallowRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import { getCustomerSession } from '../order-design/live-api'
import { buyerOrder, channelNames, markPaid, message, statusLabels, type BuyerOrder } from './api'
import './digital.css'

const props = defineProps<{ orderNumber: string; queryToken?: string; initial?: BuyerOrder }>()
const order = shallowRef<BuyerOrder>()
const error = shallowRef('')
const copyStatus = shallowRef('')
const busy = shallowRef(false)
const loading = shallowRef(false)
const tracking = new Set(['paid_pending_confirm', 'fulfilling', 'reconcile_required', 'delivering'])
const recharge = computed(() => order.value?.deliveryKind === 'direct_recharge')
const status = computed(() => {
  const value = order.value?.status
  if (value === 'delivered' && recharge.value) return '已充值'
  if (value === 'delivering' && recharge.value) return '等待店主核验充值'
  return value ? statusLabels[value] : ''
})
let refresh: (() => void) | undefined
let generation = 0

watch(() => [props.orderNumber, props.queryToken] as const, ([number, token], _previous, onCleanup) => {
  const current = ++generation
  const controller = new AbortController()
  let timer: number | undefined
  let inFlight = false
  function schedule() {
    window.clearTimeout(timer)
    if (!controller.signal.aborted && order.value && tracking.has(order.value.status)) timer = window.setTimeout(load, 5000)
  }
  async function load() {
    if (inFlight || controller.signal.aborted) return
    inFlight = true
    try {
      const response = await buyerOrder(number, token, controller.signal)
      if (current === generation) {
        order.value = response
        error.value = ''
      }
    } catch (cause) {
      if (current === generation && !controller.signal.aborted) error.value = message(cause)
    } finally {
      inFlight = false
      if (current === generation && !controller.signal.aborted) {
        loading.value = false
        schedule()
      }
    }
  }
  onCleanup(() => { ++generation; controller.abort(); window.clearTimeout(timer); refresh = undefined })
  order.value = props.initial
  error.value = ''
  copyStatus.value = ''
  loading.value = !props.initial
  refresh = () => { window.clearTimeout(timer); void load() }
  if (number && !props.initial) refresh()
  else schedule()
}, { immediate: true })

async function paid() {
  if (busy.value || !order.value) return
  busy.value = true
  error.value = ''
  const current = generation
  try {
    const session = props.queryToken ? undefined : await getCustomerSession()
    if (!props.queryToken && !session) throw new Error('请重新登录后标记付款')
    const result = await markPaid(props.orderNumber, props.queryToken, session ?? undefined)
    if (current === generation) {
      order.value = result
      refresh?.()
    }
  } catch (cause) {
    if (current === generation) error.value = message(cause)
  } finally { busy.value = false }
}

async function copy(value: string) {
  try {
    await navigator.clipboard.writeText(value)
    copyStatus.value = '已复制'
  } catch { copyStatus.value = '请长按文字或使用系统复制功能' }
}
</script>

<template>
  <section class="digital-panel digital-receipt" aria-labelledby="receipt-heading">
    <div v-if="loading" role="status">正在查询订单…</div>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <template v-if="order">
      <header class="digital-section-heading">
        <div><p class="digital-muted">{{ order.shopName }}</p><h1 id="receipt-heading">{{ status }}</h1></div>
        <strong class="digital-price">{{ formatPrice(order.totalCents) }}</strong>
      </header>
      <p class="digital-line-title">{{ order.itemName }} · {{ order.variantName }} × {{ order.quantity }}</p>
      <div class="digital-receipt-number">
        <label>订单号 <input :value="order.number" readonly @focus="($event.target as HTMLInputElement).select()" /></label>
        <button type="button" class="button secondary" @click="copy(order.number)">复制订单号</button>
      </div>

      <div v-if="order.status === 'unpaid'" class="digital-paybox">
        <h2>{{ channelNames[order.paymentChannel] }}收银台</h2>
        <img v-if="order.qrUrl" class="digital-qr" :src="order.qrUrl" :alt="channelNames[order.paymentChannel] + '收款码'" />
        <p v-else class="digital-error">当前收款码不可用，请联系店主。</p>
        <p>{{ order.paymentNotice }}</p>
        <button type="button" class="button primary" :disabled="busy" @click="paid">
          {{ busy ? '正在提交…' : '我已支付' }}
        </button>
      </div>
      <div v-else-if="order.status === 'delivered'" class="digital-delivery">
        <label v-if="order.deliverySecret">交付内容
          <textarea readonly :value="order.deliverySecret" rows="4" @focus="($event.target as HTMLTextAreaElement).select()" />
        </label>
        <button v-if="order.deliverySecret" type="button" class="button primary" @click="copy(order.deliverySecret)">复制卡密</button>
        <p v-if="order.maskedRecipient">充值账号 {{ order.maskedRecipient }}</p>
        <p v-if="order.deliveryNote" class="digital-pre">{{ order.deliveryNote }}</p>
        <details v-if="order.usageGuide"><summary>使用说明</summary><p class="digital-pre">{{ order.usageGuide }}</p></details>
      </div>
      <div v-else class="digital-progress">
        <p v-if="order.status === 'paid_pending_confirm'">已提交付款信息，店主核实到账后开始发货。</p>
        <p v-else-if="order.status === 'cancelled'">订单已取消。若已完成转账，请联系店主核对。</p>
        <p v-else-if="order.status === 'fulfill_failed'">店主正在处理履约问题。</p>
        <p v-else>进度会自动更新。发货完成后可在这里查看交付结果。</p>
        <button type="button" class="button secondary" @click="refresh?.()">刷新进度</button>
      </div>

      <details v-if="queryToken" class="digital-token">
        <summary>保存游客查单凭证</summary>
        <label>查询凭证 <input :value="queryToken" readonly @focus="($event.target as HTMLInputElement).select()" /></label>
        <button type="button" class="button secondary"
          @click="copy('订单号 ' + order.number + '\n查询凭证 ' + queryToken)">复制查单信息</button>
      </details>
      <p v-if="copyStatus" class="digital-muted" role="status">{{ copyStatus }}</p>
      <p v-if="order.contactWechat" class="digital-muted">客服微信 {{ order.contactWechat }}</p>
    </template>
  </section>
</template>
