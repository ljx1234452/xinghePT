<script setup lang="ts">
import { computed } from 'vue'
import type { BuyerOrder } from './api'

const props = defineProps<{ order: BuyerOrder; lastRefresh?: Date; polling: boolean; refreshFailed: boolean }>()
const locale = { timeZone: 'Asia/Shanghai', hour12: false } as const
const dateFormat = new Intl.DateTimeFormat('zh-CN', {
  ...locale, month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
})
const timeFormat = new Intl.DateTimeFormat('zh-CN', {
  ...locale, hour: '2-digit', minute: '2-digit', second: '2-digit',
})
const stages = computed(() => {
  const order = props.order
  const cancelled = order.status === 'cancelled'
  const delivered = order.status === 'delivered'
  const processing = order.status === 'refund_pending' ? '店主正在处理退款'
    : order.confirmedPaidAt ? (order.deliveryKind === 'direct_recharge' ? '已核实到账，处理充值' : '已核实到账，处理发货')
    : order.merchantViewedAt ? '店主已查阅，核对到账' : '等待店主核款'
  const end = delivered ? (order.deliveryKind === 'direct_recharge' ? '已完成充值' : '已交付')
    : order.closeKind === 'refunded' ? '已退款并关闭'
    : order.closeKind === 'expired' ? '超时未付款，订单已关闭'
    : order.closeKind === 'merchant_cancelled' ? '店主已取消订单' : '订单已关闭'
  const closed = cancelled || delivered
  return [
    { title: '提交订单', at: order.createdAt, done: true },
    { title: cancelled && !order.buyerMarkedPaidAt ? '未报付款' : '已报付款', at: order.buyerMarkedPaidAt, done: Boolean(order.buyerMarkedPaidAt) },
    { title: closed ? (order.confirmedPaidAt ? '店主已核实到账' : order.merchantViewedAt ? '店主已查阅' : '店主处理')
        : processing, at: order.confirmedPaidAt || order.merchantViewedAt, done: Boolean(order.confirmedPaidAt || order.merchantViewedAt),
      current: !closed && Boolean(order.buyerMarkedPaidAt) },
    { title: closed ? end : '等待交付', at: order.deliveredAt || order.closedAt, done: closed, current: closed },
  ]
})
</script>

<template>
  <section class="order-progress" aria-label="订单处理进度">
    <h2>订单进度</h2>
    <ol class="progress-list">
      <li v-for="stage in stages" :key="stage.title" :aria-current="stage.current ? 'step' : undefined"
        :class="{ 'progress-done': stage.done }">
        <span>{{ stage.title }}</span>
        <time v-if="stage.at" :datetime="stage.at">{{ dateFormat.format(new Date(stage.at)) }}</time>
      </li>
    </ol>
    <p v-if="polling" class="digital-muted">
      {{ refreshFailed ? '刷新暂时失败，正在重试' : '每 5 秒自动更新' }}
      <span v-if="lastRefresh"> · 上次成功刷新 {{ timeFormat.format(lastRefresh) }}</span>
    </p>
    <p v-if="order.cancelReason" class="progress-reason">{{ order.cancelReason }}</p>
  </section>
</template>

<style scoped>
.order-progress { border: 1px solid #dce2ec; border-radius: .65rem; padding: .9rem 1rem; }
.order-progress h2 { font-size: 1rem; margin: 0 0 .65rem; }
.progress-list { display: grid; gap: .5rem; margin: 0; padding-inline-start: 1.3rem; color: #5b6473; }
.progress-list li { padding-inline-start: .25rem; }
.progress-list .progress-done, .progress-list [aria-current] { color: #172d56; }
.progress-list [aria-current] { font-weight: 600; }
.progress-list time { margin-inline-start: .5rem; font-size: .85rem; color: #5b6473; }
.progress-reason { overflow-wrap: anywhere; white-space: pre-wrap; }
</style>
