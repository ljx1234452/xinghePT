<script setup lang="ts">
import { computed, onMounted, shallowRef } from 'vue'
import { formatPrice } from '../format-price'
import ReceiptImageInput from './ReceiptImageInput.vue'
import MerchantRefundOrder from './MerchantRefundOrder.vue'
import type { MerchantSession } from '../product-api'
import { buyerProgressOptions, type BuyerProgressCode, channelNames, merchant, message, modeNames, paymentIssueNames, statusLabels, type DeliveryMode, type MerchantOrder, type PaymentReceipt, type PaymentReview, type ReceiptCandidate } from './api'

const props = defineProps<{ session: MerchantSession; number: string; upstreamEnabled: boolean }>()
const emit = defineEmits<{ changed: [] }>()
const order = shallowRef<MerchantOrder>()
const error = shallowRef('')
const busy = shallowRef(false)
const mode = shallowRef<DeliveryMode>('manual')
const secret = shallowRef('')
const deliveryNote = shallowRef('')
const evidence = shallowRef('')
const upstreamReference = shallowRef('')
const claimDialog = shallowRef<HTMLDialogElement>()
const buyerProgressCode = shallowRef<BuyerProgressCode>('checking')
const nextReplyAt = shallowRef('')
const outcome = shallowRef<'not_charged' | 'refunded'>('not_charged')
const verification = shallowRef('')
const payment = shallowRef<PaymentReview>()
const receivedAt = shallowRef('')
const payerLabel = shallowRef('')
const received = shallowRef('')
const qrId = shallowRef('')
const proofImage = shallowRef<string>()
const proofRevision = shallowRef(0)
const proofPending = shallowRef(false)
const proofPreview = shallowRef<{ key: string; url: string }>()
const previewPending = shallowRef(false)
const refundReference = shallowRef('')
const refundKey = shallowRef('')
const refundCandidates = computed(() => payment.value?.receipts.filter(item => item.outcome === 'late') ?? [])
const orderPath = computed(() => 'digital-orders/' + encodeURIComponent(props.number))
const needReceipt = computed(() => Boolean(order.value?.paymentQrLabel) && order.value?.status === 'paid_pending_confirm')
const canRecordAdditional = computed(() => Boolean(payment.value?.attempts.length && (
  order.value?.status === 'cancelled' || (order.value?.confirmedPaidAt && order.value.status !== 'refund_pending')
)))
const canStartRefund = computed(() => {
  const row = order.value
  return row?.status === 'paid_pending_confirm'
    || (row?.status === 'fulfill_failed' && (!row.upstreamRequestNo || ['rejected', 'not_charged', 'refunded'].includes(row.upstreamStatus ?? '')))
    || (row?.status === 'delivering' && row.deliveryMode === 'manual')
})
const canConfirm = computed(() => order.value?.status === 'paid_pending_confirm' || order.value?.status === 'fulfill_failed')
const recharge = computed(() => order.value?.deliveryKind === 'direct_recharge')
const availableModes = computed<DeliveryMode[]>(() => {
  const modes: DeliveryMode[] = []
  if (order.value?.status !== 'fulfill_failed') {
    if (!recharge.value) modes.push('local_then_upstream')
    if (props.upstreamEnabled) modes.push('upstream_api')
  }
  if (!recharge.value) modes.push('local_pool')
  modes.push('manual')
  return modes
})
const canReconcile = computed(() => order.value?.deliveryMode === 'upstream_api' && !!order.value.upstreamRequestNo
  && ['fulfilling', 'reconcile_required', 'delivering'].includes(order.value.status))
const canResolve = computed(() => canReconcile.value && order.value?.status !== 'fulfilling')
const canComplete = computed(() => recharge.value && order.value?.status === 'delivering'
  && (order.value.deliveryMode !== 'upstream_api' || !!order.value.upstreamTradeNo))
const canCancel = computed(() => order.value?.status === 'unpaid' || order.value?.status === 'paid_pending_confirm')
const selectedMode = computed(() => availableModes.value.includes(mode.value) ? mode.value : recharge.value ? 'manual' : 'local_pool')

async function load() {
  busy.value = true
  error.value = ''
  try {
    order.value = await merchant<MerchantOrder>(props.session, 'digital-orders/' + encodeURIComponent(props.number))
    mode.value = order.value.deliveryMode
    await loadPayment()
    if (needReceipt.value && !received.value) received.value = (order.value.totalCents / 100).toFixed(2)
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function loadPayment() {
  payment.value = await merchant<PaymentReview>(props.session, orderPath.value + '/payment-review')
  qrId.value ||= payment.value.currentQrId ?? ''
  if (!refundCandidates.value.some(receipt => receipt.receiptKey === refundKey.value)) {
    refundKey.value = refundCandidates.value[0]?.receiptKey ?? ''
  }
}

function receiptInput() {
  return {
    receivedAt: receivedAt.value, receivedCents: Math.round(Number(received.value) * 100),
    qrId: qrId.value, payerLabel: payerLabel.value.trim(), proofImageUrl: proofImage.value,
  }
}

function applyRecognition(candidate: ReceiptCandidate) {
  if (candidate.receivedAt !== null) receivedAt.value = candidate.receivedAt
  if (candidate.receivedCents !== null) received.value = (candidate.receivedCents / 100).toFixed(2)
  if (candidate.payerLabel) payerLabel.value = candidate.payerLabel
}

async function showProof(key: string) {
  if (proofPreview.value?.key === key) {
    proofPreview.value = undefined
    return
  }
  previewPending.value = true
  error.value = ''
  try {
    const result = await merchant<{ imageUrl: string }>(
      props.session, orderPath.value + '/receipts/' + encodeURIComponent(key) + '/proof')
    proofPreview.value = { key, url: result.imageUrl }
  } catch (cause) { error.value = message(cause) }
  finally { previewPending.value = false }
}

function receiptLabel(receipt: PaymentReceipt) {
  const when = receipt.receivedAt?.replace('T', ' ') || receipt.legacyTransactionNo
  return [when, formatPrice(receipt.receivedCents), receipt.payerLabel].filter(Boolean).join(' · ')
}

async function claim() {
  if (busy.value) return
  const due = new Date(nextReplyAt.value)
  if (!Number.isFinite(due.getTime()) || due <= new Date()) {
    error.value = '下次答复时间须晚于当前时间'
    claimDialog.value?.close()
    return
  }
  busy.value = true
  error.value = ''
  try {
    await merchant(props.session, 'orders/' + encodeURIComponent(props.number) + '/exception/claim',
      'POST', { buyerProgressCode: buyerProgressCode.value, nextReplyAt: due.toISOString() })
    claimDialog.value?.close()
    await load()
    emit('changed')
  } catch (cause) {
    claimDialog.value?.close()
    error.value = message(cause)
  } finally { busy.value = false }
}

async function paymentUpdate(endpoint: 'late-payment' | 'late-refund') {
  if (busy.value || (endpoint === 'late-payment' && proofPending.value)) return
  busy.value = true
  error.value = ''
  try {
    const payload = endpoint === 'late-payment' ? receiptInput() : {
      receiptKey: refundKey.value, refundReference: refundReference.value.trim(),
    }
    payment.value = await merchant<PaymentReview>(props.session, orderPath.value + '/' + endpoint, 'POST', payload)
    refundKey.value = refundCandidates.value[0]?.receiptKey ?? ''
    if (endpoint === 'late-payment') {
      receivedAt.value = payerLabel.value = received.value = ''
      proofImage.value = undefined
      proofRevision.value++
    } else refundReference.value = ''
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function action(name: string, payload?: unknown, digitalPath = false) {
  if (busy.value || (name === 'confirm-and-deliver' && proofPending.value)) return
  busy.value = true
  error.value = ''
  try {
    order.value = await merchant<MerchantOrder>(props.session,
      (digitalPath ? 'digital-orders/' : 'orders/') + encodeURIComponent(props.number) + '/' + name, 'POST', payload)
    secret.value = ''
    deliveryNote.value = ''
    evidence.value = ''
    upstreamReference.value = ''
    verification.value = ''
    if (name === 'confirm-and-deliver') {
      receivedAt.value = received.value = payerLabel.value = ''
      proofImage.value = undefined
      proofRevision.value++
    }
    await loadPayment()
    if (needReceipt.value && !received.value) received.value = (order.value.totalCents / 100).toFixed(2)
    emit('changed')
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

function startRefund() {
  if (!window.confirm(order.value?.status === 'delivering'
    ? '确认手动履约尚未完成，或实际充值已撤销。开始退款并暂停发货？'
    : '开始退款后会暂停发货。继续吗？')) return
  void action('start-refund', { manualDeliveryClear: order.value?.status === 'delivering' }, true)
}

function resumeRefund() {
  if (!window.confirm('请确认尚未发起退款，或收款渠道已明确退款失败。恢复原处理流程？')) return
  void action('resume-after-refund', { noRefund: true }, true)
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
        <template v-if="order.exceptionStatus === 'open' || order.exceptionStatus === 'claimed'">
          <dt>异常处置</dt><dd>{{ order.exceptionStatus === 'open' ? '待认领' : '已认领' }}
            <button v-if="order.exceptionStatus === 'open'" type="button" class="button secondary" :disabled="busy"
              @click="claimDialog?.showModal()">认领异常</button>
          </dd>
        </template>
        <template v-if="order.cancelReason"><dt>关单说明</dt><dd>{{ order.cancelReason }}</dd></template>
        <dt>买家</dt><dd>{{ order.buyerPhone }}</dd>
        <dt>收款</dt><dd>{{ channelNames[order.paymentChannel] }} {{ formatPrice(order.totalCents) }}</dd>
        <template v-if="order.paymentQrLabel"><dt>当前收款码</dt><dd>{{ order.paymentQrLabel }}</dd></template>
        <template v-if="order.buyerMarkedPaidAt">
          <dt>买家报付款</dt><dd>{{ new Date(order.buyerMarkedPaidAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}</dd>
        </template>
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
      <div v-if="payment?.reports.length" class="digital-operation">
        <h3>支付问题</h3>
        <ul>
          <li v-for="report in payment.reports" :key="report.label + report.reason + report.reportedAt">
            {{ report.label }} · {{ paymentIssueNames[report.reason] }} × {{ report.count }}
          </li>
        </ul>
      </div>
      <div v-if="payment?.receipts.length" class="digital-operation">
        <h3>已登记到账</h3>
        <ul>
          <li v-for="receipt in payment.receipts" :key="receipt.receiptKey">
            {{ receiptLabel(receipt) }}
            · {{ { confirmed: '已核款', late: receipt.extraPayment ? '重复付款待退款' : '迟付待退款', refunded: '已退款' }[receipt.outcome] }}
            {{ receipt.refundReference }}
            <button v-if="receipt.hasProof" type="button" class="button secondary" :disabled="previewPending"
              @click="showProof(receipt.receiptKey)">{{ proofPreview?.key === receipt.receiptKey ? '收起截图' : '查看截图' }}</button>
            <p v-if="proofPreview?.key === receipt.receiptKey"><img :src="proofPreview.url" alt="收款留证截图" style="max-width: 100%" /></p>
          </li>
        </ul>
      </div>
      <form v-if="canConfirm" class="digital-fields digital-operation"
        @submit.prevent="action('confirm-and-deliver', { mode: selectedMode, manualSecret: secret, manualNote: deliveryNote, payment: needReceipt ? receiptInput() : undefined })">
        <template v-if="needReceipt">
          <ReceiptImageInput :key="proofRevision" :session="session" :order-path="orderPath" :disabled="busy"
            @image="proofImage = $event" @recognized="applyRecognition" @pending="proofPending = $event" />
          <label>实际收款码 <select v-model="qrId" required>
            <option v-for="attempt in payment?.attempts" :key="attempt.id" :value="attempt.id">{{ attempt.label }}</option>
          </select></label>
          <label>到账时间（北京时间，含秒） <input v-model="receivedAt" type="datetime-local" step="1" required /></label>
          <label>脱敏付款人（选填） <input v-model.trim="payerLabel" maxlength="40" placeholder="例如 **涛" /></label>
          <label>实收金额（元） <input v-model="received" type="number" min="0.01" step="0.01" required /></label>
        </template>
        <label>发货方式
          <select :value="selectedMode" @change="mode = ($event.target as HTMLSelectElement).value as DeliveryMode">
            <option v-for="item in availableModes" :key="item" :value="item">{{ modeNames[item] }}</option>
          </select>
        </label>
        <label v-if="selectedMode === 'manual' && !recharge">交付卡密 <textarea v-model="secret" required rows="4" maxlength="12000" /></label>
        <p v-if="selectedMode === 'local_then_upstream'" class="digital-muted">本地卡密足够时整单从本地发货。不足时整单向上游采购，请确认规格已绑定可用上游。</p>
        <label v-if="selectedMode !== 'upstream_api'">
          {{ selectedMode === 'local_then_upstream' ? '买家可见说明（本地发货时展示）' : '买家可见说明' }}
          <textarea v-model="deliveryNote" rows="2" maxlength="4000" />
        </label>
        <button type="submit" class="button primary" :disabled="busy || proofPending">
          {{ order.status === 'fulfill_failed' ? '改用所选方式履约' : '确认收款并发货' }}
        </button>
      </form>
      <div v-if="canReconcile || canCancel" class="digital-actions digital-operation">
        <button v-if="canReconcile" type="button" class="button secondary" :disabled="busy" @click="action('reconcile-upstream')">核对上游状态</button>
        <button v-if="canCancel" type="button" class="button secondary" :disabled="busy" @click="cancel">取消未到账订单</button>
      </div>
      <details v-if="canResolve" class="digital-operation">
        <summary>记录已核实的采购结论</summary>
        <form class="digital-fields" @submit.prevent="action('resolve-upstream', { outcome, note: evidence, reference: upstreamReference })">
          <label>上游账单或供货商凭证号 <input v-model.trim="upstreamReference" maxlength="80" required /></label>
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
      <div v-if="canStartRefund" class="digital-actions digital-operation">
        <button type="button" class="button secondary" :disabled="busy" @click="startRefund">开始协商退款</button>
      </div>
      <MerchantRefundOrder v-if="order.status === 'refund_pending' && payment" :key="order.number"
        :session="session" :order="order" :payment="payment" :busy="busy"
        @finish="action('refund-and-cancel', $event, true)" @resume="resumeRefund" />
      <details v-if="canRecordAdditional" class="digital-operation">
        <summary>{{ order.status === 'cancelled' ? '登记关单后到账（迟付）' : '登记重复付款' }}</summary>
        <form class="digital-fields"
          @submit.prevent="paymentUpdate('late-payment')">
          <ReceiptImageInput :key="proofRevision" :session="session" :order-path="orderPath" :disabled="busy"
            @image="proofImage = $event" @recognized="applyRecognition" @pending="proofPending = $event" />
          <label>实际收款码 <select v-model="qrId" required>
            <option v-for="attempt in payment?.attempts" :key="attempt.id" :value="attempt.id">{{ attempt.label }}</option>
          </select></label>
          <label>到账时间（北京时间，含秒） <input v-model="receivedAt" type="datetime-local" step="1" required /></label>
          <label>脱敏付款人（选填） <input v-model.trim="payerLabel" maxlength="40" placeholder="例如 **涛" /></label>
          <label>实收金额（元） <input v-model="received" type="number" min="0.01" step="0.01" required /></label>
          <button class="button secondary" type="submit" :disabled="busy || proofPending">登记额外到账</button>
        </form>
      </details>
      <form v-if="refundCandidates.length" class="digital-fields digital-operation"
        @submit.prevent="paymentUpdate('late-refund')">
        <label>已在原付款渠道退款的到账记录 <select v-model="refundKey" required>
          <option v-for="receipt in refundCandidates" :key="receipt.receiptKey"
            :value="receipt.receiptKey">{{ receiptLabel(receipt) }}</option>
        </select></label>
        <label>退款备注（选填） <input v-model.trim="refundReference" maxlength="80" /></label>
        <button class="button secondary" type="submit" :disabled="busy">记录退款结果</button>
      </form>
    </template>
  </section>
  <dialog ref="claimDialog">
    <form class="digital-fields" @submit.prevent="claim">
      <h2>认领已付款待交付异常</h2>
      <label>买家可见进度
        <select v-model="buyerProgressCode" required>
          <option v-for="(label, code) in buyerProgressOptions" :key="code" :value="code">{{ label }}</option>
        </select>
      </label>
      <label>下次答复时间（本机时区） <input v-model="nextReplyAt" type="datetime-local" required /></label>
      <div class="digital-actions">
        <button type="button" class="button secondary" :disabled="busy" @click="claimDialog?.close()">取消</button>
        <button type="submit" class="button primary" :disabled="busy">认领</button>
      </div>
    </form>
  </dialog>
</template>
