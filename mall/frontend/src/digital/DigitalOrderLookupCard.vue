<script setup lang="ts">
import { computed } from 'vue'
import { formatPrice } from '../format-price'
import { statusLabels, type DigitalStatus, type PublicOrderLookupView } from './api'

const props = defineProps<{ order: PublicOrderLookupView }>()
const emit = defineEmits<{ useCredential: [] }>()
const dateFormat = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const progress = computed(() => [
  { label: '已下单', at: props.order.createdAt },
  { label: '已提交付款信息', at: props.order.paidReportedAt },
  { label: '已确认收款', at: props.order.confirmedAt },
  { label: '已交付', at: props.order.deliveredAt },
].filter(step => step.at))
const guidance: Record<DigitalStatus, string> = {
  unpaid: '如需付款，请使用游客查询凭证打开完整订单。',
  paid_pending_confirm: '店主正在核实付款，请勿重复付款。',
  fulfilling: '店主正在处理订单，稍后可重新查询进度。',
  delivering: '订单正在交付，稍后可重新查询进度。',
  reconcile_required: '店主正在核对订单。',
  fulfill_failed: '如需了解处理进度，请联系店主。',
  refund_pending: '请留意原付款渠道的退款进度。',
  delivered: '如需核验交付情况或找回凭证，请联系店主。',
  cancelled: '如有付款或退款疑问，请联系店主核验。',
}
</script>

<template>
  <section class="digital-panel digital-lookup-result" aria-label="游客数字订单进度">
    <div class="digital-section-heading">
      <h2>订单进度</h2>
      <strong class="digital-lookup-status">{{ order.status === 'delivered' ? '已交付' : statusLabels[order.status] }}</strong>
    </div>
    <p class="digital-line-title"><strong>{{ order.productTitle }}</strong> · {{ order.variantName }} × {{ order.quantity }}</p>
    <dl class="digital-facts">
      <dt>订单号</dt><dd>{{ order.orderNumber }}</dd>
      <dt>订单金额</dt><dd>{{ formatPrice(order.totalCents) }}</dd>
    </dl>
    <ol class="digital-lookup-timeline" aria-label="进度记录">
      <li v-for="step in progress" :key="step.label">
        <span>{{ step.label }}</span>
        <time v-if="step.at" :datetime="step.at">{{ dateFormat.format(new Date(step.at)) }}</time>
      </li>
    </ol>
    <p v-if="order.buyerProgress" class="digital-muted">{{ order.buyerProgress }}
      <template v-if="order.nextReplyAt"> · 下次答复 {{ new Date(order.nextReplyAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}（北京时间）</template>
    </p>
    <p v-if="order.status === 'delivered' && order.canViewSecretWithGuestToken" class="digital-muted">
      请使用游客查询凭证查看卡密。凭证遗失时，可联系店主人工核验。
    </p>
    <p v-else class="digital-muted">{{ guidance[order.status] }}</p>
    <button v-if="order.status === 'delivered' && order.canViewSecretWithGuestToken"
      type="button" class="button secondary" @click="emit('useCredential')">使用游客查询凭证</button>
  </section>
</template>
