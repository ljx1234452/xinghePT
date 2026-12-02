<script setup lang="ts">
import { computed, onMounted, shallowRef } from 'vue'
import { formatPrice } from '../format-price'
import type { MerchantSession } from '../product-api'
import { channelNames, merchant, message, modeNames, statusLabels, type DeliveryMode, type MerchantOrder } from './api'

const props = defineProps<{ session: MerchantSession; number: string; upstreamEnabled: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const order = shallowRef<MerchantOrder>()
const error = shallowRef('')
const busy = shallowRef(false)
const mode = shallowRef<DeliveryMode>('manual')
const secret = shallowRef('')
const deliveryNote = shallowRef('')
const evidence = shallowRef('')
const outcome = shallowRef<'not_charged' | 'refunded'>('not_charged')
const verification = shallowRef('')
const canConfirm = computed(() => order.value?.status === 'paid_pending_confirm' || order.value?.status === 'fulfill_failed')
const recharge = computed(() => order.value?.deliveryKind === 'direct_recharge')
const availableModes = computed<DeliveryMode[]>(() => [
  ...(props.upstreamEnabled && order.value?.status !== 'fulfill_failed' ? ['upstream_api' as const] : []),
  ...(!recharge.value ? ['local_pool' as const] : []),
  'manual',
])
const canReconcile = computed(() => order.value?.deliveryMode === 'upstream_api' && !!order.value.upstreamRequestNo
  && ['fulfilling', 'reconcile_required', 'delivering'].includes(order.value.status))
const canResolve = computed(() => canReconcile.value && order.value?.status !== 'fulfilling')
const canComplete = computed(() => recharge.value && order.value?.status === 'delivering'
  && (order.value.deliveryMode !== 'upstream_api' || !!order.value.upstreamTradeNo))
const canCancel = computed(() => order.value?.status === 'unpaid' || order.value?.status === 'paid_pending_confirm')
const selectedMode = computed(() => availableModes.value.includes(mode.value) ? mode.value : availableModes.value[0])

async function load() {
  busy.value = true
  error.value = ''
  try {
    order.value = await merchant<MerchantOrder>(props.session, 'digital-orders/' + encodeURIComponent(props.number))
    mode.value = order.value.deliveryMode
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function action(name: string, payload?: unknown, digitalPath = false) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    order.value = await merchant<MerchantOrder>(props.session,
      (digitalPath ? 'digital-orders/' : 'orders/') + encodeURIComponent(props.number) + '/' + name, 'POST', payload)
    secret.value = ''
    deliveryNote.value = ''
    evidence.value = ''
    verification.value = ''
    emit('changed')
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

function cancel() {
  if (!window.confirm('请确认尚未收到该订单款项。确定取消订单？')) return
  void action('cancel', undefined, true)
}

onMounted(load)
</script>

<template>
  <section class="digital-panel">
    <div class="digital-section-heading">
      <div>
        <a href="#digital/orders">返回数字订单</a>
        <h2>订单详情</h2>
      </div>
      <button type="button" class="button secondary" :disabled="busy" @click="load">刷新详情</button>
    </div>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-if="busy && !order" role="status">正在读取订单…</p>
    <template v-if="order">
      <dl class="digital-facts">
        <dt>订单号</dt><dd>{{ order.number }}</dd>
        <dt>商品</dt><dd>{{ order.itemName }} · {{ order.variantName }} × {{ order.quantity }}</dd>
        <dt>状态</dt><dd>{{ order.status === 'delivered' && recharge ? '已充值' : statusLabels[order.status] }}</dd>
        <dt>买家</dt><dd>{{ order.buyerPhone }}</dd>
        <dt>收款</dt><dd>{{ channelNames[order.paymentChannel] }} {{ formatPrice(order.totalCents) }}</dd>
        <dt>履约</dt><dd>{{ modeNames[order.deliveryMode] }}</dd>
        <template v-for="(value, key) in order.buyerInputs" :key="key"><dt>{{ key }}</dt><dd>{{ value }}</dd></template>
        <template v-if="order.upstreamRequestNo">
          <dt>上游请求号</dt><dd>{{ order.upstreamRequestNo }}</dd>
          <dt>上游订单号</dt><dd>{{ order.upstreamTradeNo || '待核对' }}</dd>
          <dt>上游状态</dt><dd>{{ order.upstreamError || order.upstreamStatus }}</dd>
        </template>
        <template v-if="order.upstreamCostCents !== null">
          <dt>拿货成本</dt><dd>{{ formatPrice(order.upstreamCostCents) }}</dd>
          <dt>毛利</dt><dd>{{ formatPrice(order.totalCents - order.upstreamCostCents) }}</dd>
        </template>
        <template v-if="order.verificationNote">
          <dt>直充核验</dt><dd>{{ order.verifiedBy }} · {{ order.verificationNote }}</dd>
        </template>
        <template v-if="order.resolutionNote">
          <dt>核对依据</dt><dd>{{ order.resolvedBy }} · {{ order.resolutionNote }}</dd>
        </template>
        <template v-if="order.deliverySecret"><dt>交付内容</dt><dd class="digital-pre">{{ order.deliverySecret }}</dd></template>
      </dl>
      <form v-if="canConfirm" class="digital-fields digital-operation"
        @submit.prevent="action('confirm-and-deliver', { mode: selectedMode, manualSecret: secret, manualNote: deliveryNote })">
        <label>发货方式
          <select :value="selectedMode" @change="mode = ($event.target as HTMLSelectElement).value as DeliveryMode">
            <option v-for="item in availableModes" :key="item" :value="item">{{ modeNames[item] }}</option>
          </select>
        </label>
        <label v-if="selectedMode === 'manual' && !recharge">交付卡密 <textarea v-model="secret" required rows="4" maxlength="12000" /></label>
        <label v-if="selectedMode !== 'upstream_api'">买家可见说明 <textarea v-model="deliveryNote" rows="2" maxlength="4000" /></label>
        <button type="submit" class="button primary" :disabled="busy">
          {{ order.status === 'fulfill_failed' ? '改用所选方式履约' : '确认收款并发货' }}
        </button>
      </form>
      <div v-if="canReconcile || canCancel" class="digital-actions digital-operation">
        <button v-if="canReconcile" type="button" class="button secondary" :disabled="busy" @click="action('reconcile-upstream')">核对上游状态</button>
        <button v-if="canCancel" type="button" class="button secondary" :disabled="busy" @click="cancel">取消未到账订单</button>
      </div>
      <details v-if="canResolve" class="digital-operation">
        <summary>记录已核实的采购结论</summary>
        <form class="digital-fields" @submit.prevent="action('resolve-upstream', { outcome, note: evidence })">
          <label>结论 <select v-model="outcome"><option value="not_charged">已核实未扣款</option><option value="refunded">已核实退款</option></select></label>
          <label>核对依据 <textarea v-model="evidence" rows="3" required maxlength="2000" /></label>
          <button type="submit" class="button secondary" :disabled="busy">保存核对结论</button>
        </form>
      </details>
      <form v-if="canComplete" class="digital-fields digital-operation"
        @submit.prevent="action('complete-recharge', { verificationNote: verification, deliveryNote })">
        <label>充值核验备注 <textarea v-model="verification" rows="3" required maxlength="2000" /></label>
        <label>买家可见说明 <textarea v-model="deliveryNote" rows="2" maxlength="4000" /></label>
        <button type="submit" class="button primary" :disabled="busy">标记直充完成</button>
      </form>
    </template>
  </section>
</template>
