<script setup lang="ts">
import { computed, shallowRef } from 'vue'
import type { MerchantSession } from '../product-api'
import { formatPrice } from '../format-price'
import ReceiptImageInput from './ReceiptImageInput.vue'
import type { MerchantOrder, PaymentReview, ReceiptCandidate } from './api'

const props = defineProps<{ session: MerchantSession; order: MerchantOrder; payment: PaymentReview; busy: boolean }>()
const emit = defineEmits<{ finish: [payload: unknown]; resume: [] }>()
const original = computed(() => props.payment.receipts.find(receipt => receipt.outcome === 'confirmed'))
const orderPath = computed(() => 'digital-orders/' + encodeURIComponent(props.order.number))
const reason = shallowRef('')
const refundReference = shallowRef('')
const refundedAt = shallowRef('')
const refundAmount = shallowRef(((original.value?.receivedCents ?? props.order.totalCents) / 100).toFixed(2))
const refunded = shallowRef(false)
const receivedAt = shallowRef('')
const receivedAmount = shallowRef((props.order.totalCents / 100).toFixed(2))
const payer = shallowRef('')
const qrId = shallowRef(props.payment.currentQrId ?? '')
const proofImage = shallowRef<string>()
const proofPending = shallowRef(false)

function recognize(candidate: ReceiptCandidate) {
  if (candidate.receivedAt) receivedAt.value = candidate.receivedAt
  if (candidate.receivedCents !== null) receivedAmount.value = (candidate.receivedCents / 100).toFixed(2)
  if (candidate.payerLabel) payer.value = candidate.payerLabel
}

function finish() {
  if (props.busy || proofPending.value) return
  emit('finish', {
    reason: reason.value.trim(), refunded: refunded.value, refundCents: Math.round(Number(refundAmount.value) * 100),
    refundedAt: refundedAt.value, refundReference: refundReference.value.trim(),
    payment: original.value ? undefined : {
      receivedAt: receivedAt.value, receivedCents: Math.round(Number(receivedAmount.value) * 100),
      qrId: qrId.value || null, payerLabel: payer.value.trim(), proofImageUrl: proofImage.value,
    },
  })
}
</script>

<template>
  <form class="digital-fields digital-operation" @submit.prevent="finish">
    <h3>协商退款并关闭订单</h3>
    <p>发货已暂停。请在原付款渠道完成退款，再登记结果。</p>
    <p v-if="original">已登记原到账 {{ formatPrice(original.receivedCents) }} · {{ original.receivedAt?.replace('T', ' ') }}</p>
    <fieldset v-else class="digital-fields">
      <legend>补登记原到账</legend>
      <ReceiptImageInput :session="session" :order-path="orderPath" :disabled="busy"
        @image="proofImage = $event" @recognized="recognize" @pending="proofPending = $event" />
      <label v-if="payment.attempts.length">实际收款码
        <select v-model="qrId" required>
          <option v-for="attempt in payment.attempts" :key="attempt.id" :value="attempt.id">{{ attempt.label }}</option>
        </select>
      </label>
      <label>原到账时间（北京时间，含秒） <input v-model="receivedAt" type="datetime-local" step="1" required /></label>
      <label>原到账金额（元） <input v-model="receivedAmount" type="number" min="0.01" step="0.01" required /></label>
      <label>脱敏付款人（选填） <input v-model.trim="payer" maxlength="40" /></label>
    </fieldset>
    <label>退款成功时间（北京时间） <input v-model="refundedAt" type="datetime-local" step="1" required /></label>
    <label>实际退款金额（元） <input v-model="refundAmount" type="number" min="0.01" step="0.01" required /></label>
    <label>渠道退款凭证号 <input v-model.trim="refundReference" maxlength="80" required /></label>
    <label>关单备注（仅商家可见） <textarea v-model.trim="reason" maxlength="500" rows="3" required /></label>
    <label class="refund-attestation"><input v-model="refunded" type="checkbox" required /> 已核实原付款渠道显示退款成功</label>
    <div class="digital-actions">
      <button class="button primary" type="submit" :disabled="busy || proofPending">登记退款并关闭订单</button>
      <button class="button secondary" type="button" :disabled="busy" @click="emit('resume')">恢复原处理流程</button>
    </div>
  </form>
</template>

<style scoped>
.refund-attestation { display: flex; align-items: center; gap: .5rem; }
.refund-attestation input { width: auto; }
</style>
