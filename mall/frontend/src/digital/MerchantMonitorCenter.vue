<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef } from 'vue'
import type { MerchantSession } from '../product-api'
import { merchant } from './api'
import './digital.css'

const props = defineProps<{ session: MerchantSession }>()

type DeliveryStatus = 'pending' | 'sending' | 'waiting_config' | 'failed' | 'sent'
interface Overview {
  checkedAt: string | null
  running: boolean
  activeAlerts: number
  webhookEnabled: boolean
  webhookConfigured: boolean
  upstream: {
    enabled: boolean
    boundVariants: number
    freshVariants: number
    staleVariants: number
    connection: { checkedAt: string | null; ok: boolean | null; durationMs: number | null;
      balanceCents: number | null; balanceCheckedAt: string | null } | null
  }
  orders: { paidPendingConfirm: number; reconcileRequired: number; manualRecharge: number;
    refundPending: number; latePendingRefund: number; fulfillmentExceptions: number;
    oldestUnclaimedSeconds: number; exceptionNotificationsFailed: number }
  alerts: { key: string; severity: 'critical' | 'warning'; title: string; detail: string;
    route: string; status: 'active' | 'resolved'; updatedAt: string }[]
  notifications: { id: number; title: string; status: DeliveryStatus; attempts: number; createdAt: string }[]
}

const overview = shallowRef<Overview | null>(null)
const action = shallowRef<string | null>(null)
const error = shallowRef('')
const connection = computed(() => overview.value?.upstream.connection)
const connectionFresh = computed(() => Date.now() - Date.parse(connection.value?.checkedAt ?? '') < 15 * 60 * 1000)
const latestCheck = computed(() => overview.value?.checkedAt ? formatTime(overview.value.checkedAt) : '等待首次巡检')
const activeAlerts = computed(() => overview.value?.alerts.filter(item => item.status === 'active') ?? [])
const resolvedAlerts = computed(() => overview.value?.alerts.filter(item => item.status === 'resolved') ?? [])
const orders = computed(() => {
  const pending = overview.value?.orders
  return pending ? [
    { label: '已付款待交付异常', count: pending.fulfillmentExceptions },
    { label: '异常通知发送失败', count: pending.exceptionNotificationsFailed },
    { label: '待核款', count: pending.paidPendingConfirm },
    { label: '上游待核对', count: pending.reconcileRequired },
    { label: '直充待核验', count: pending.manualRecharge },
    { label: '退款中', count: pending.refundPending },
    { label: '迟到或重复付款待退', count: pending.latePendingRefund },
  ] : []
})
const deliveryLabels: Record<DeliveryStatus, string> = {
  pending: '等待发送 / 补发', sending: '发送中', waiting_config: '等待配置', failed: '发送失败', sent: '已送达',
}
const dateFormat = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' })
const currencyFormat = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY' })
const lifetime = new AbortController()
let poll: number | undefined
let requestVersion = 0

function formatTime(value: string) { return dateFormat.format(new Date(value)) }

async function refresh(endpoint = 'overview') {
  window.clearTimeout(poll)
  const writes = endpoint !== 'overview'
  const version = ++requestVersion
  if (writes) action.value = endpoint
  try {
    const result = await merchant<Overview>(props.session, 'monitor/' + endpoint, writes ? 'POST' : 'GET', undefined, lifetime.signal)
    if (version === requestVersion) {
      overview.value = result
      error.value = ''
    }
  } catch (cause) {
    if (!lifetime.signal.aborted && version === requestVersion) error.value = cause instanceof Error ? cause.message : '巡检数据读取失败'
  } finally {
    if (writes) action.value = null
    if (!lifetime.signal.aborted && version === requestVersion) {
      poll = window.setTimeout(refresh, overview.value?.running ? 1500 : 15000)
    }
  }
}

onMounted(() => void refresh())
onUnmounted(() => {
  window.clearTimeout(poll)
  lifetime.abort()
})
</script>

<template>
  <div class="digital-workspace">
  <section class="digital-panel monitor-section">
    <header class="digital-section-heading">
      <div>
        <h1>监控中台</h1>
        <p class="digital-muted monitor-time">{{ latestCheck }}</p>
      </div>
      <button class="button primary" type="button" :disabled="!!action || overview?.running" @click="refresh('check-now')">
        {{ overview?.running || action === 'check-now' ? '巡检中…' : '立即巡检' }}
      </button>
    </header>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-else-if="!overview" class="digital-muted" role="status">正在读取巡检结果…</p>

    <div v-if="overview" class="monitor-summary">
      <article class="monitor-box">
        <h2>上游只读巡检</h2>
        <p v-if="!overview.upstream.enabled" class="digital-muted">本店未启用上游接口</p>
        <dl v-else class="digital-facts">
          <dt>鉴权与余额</dt>
          <dd v-if="connection?.ok == null">等待检查</dd>
          <dd v-else-if="!connectionFresh" class="digital-muted">检查结果已过期</dd>
          <dd v-else>{{ connection.ok ? '连接正常' : '查询失败' }} · {{ connection.durationMs }} ms</dd>
          <template v-if="connection?.balanceCents != null && connection.balanceCheckedAt">
            <dt>{{ connection.ok && connectionFresh ? '余额' : '上次余额' }}</dt>
            <dd>{{ currencyFormat.format(connection.balanceCents / 100) }} · {{ formatTime(connection.balanceCheckedAt) }}</dd>
          </template>
          <dt>在售规格库存</dt>
          <dd v-if="!overview.upstream.boundVariants">暂无绑定规格</dd>
          <dd v-else>
            {{ overview.upstream.freshVariants }} / {{ overview.upstream.boundVariants }} 项数据有效
            <span v-if="overview.upstream.staleVariants">，{{ overview.upstream.staleVariants }} 项查询失败或数据过期</span>
          </dd>
        </dl>
      </article>

      <article class="monitor-box">
        <h2>订单待办</h2>
        <dl class="monitor-order-counts">
          <div v-for="item in orders" :key="item.label">
            <dt>{{ item.label }}</dt>
            <dd>{{ item.count }}</dd>
          </div>
        </dl>
        <p>最老未认领 {{ Math.floor(overview.orders.oldestUnclaimedSeconds / 60) }} 分钟</p>
        <a class="monitor-link" href="#digital/orders">打开数字订单</a>
      </article>
    </div>
  </section>

  <section v-if="overview" class="digital-panel monitor-section">
    <h2>待处理告警 <span class="monitor-count">{{ overview.activeAlerts }}</span></h2>
    <p v-if="!activeAlerts.length" class="digital-muted">{{ overview.checkedAt ? '暂无待处理告警' : '巡检完成后显示告警' }}</p>
    <ul v-else class="monitor-list">
      <li v-for="item in activeAlerts" :key="item.key" class="monitor-row">
        <div>
          <strong>{{ item.title }}</strong>
          <span class="monitor-pill" :class="item.severity">{{ item.severity === 'critical' ? '紧急' : '提醒' }}</span>
          <p>{{ item.detail }}</p>
        </div>
        <a v-if="item.route !== 'digital/monitor' && item.route !== 'monitor'" class="monitor-link" :href="'#' + item.route">打开处理</a>
      </li>
    </ul>
    <details v-if="resolvedAlerts.length" class="digital-operation">
      <summary>近期已恢复（{{ resolvedAlerts.length }}）</summary>
      <ul class="monitor-list">
        <li v-for="item in resolvedAlerts" :key="item.key" class="monitor-row">
          <div><strong>{{ item.title }}</strong><p>{{ item.detail }}</p></div>
          <time :datetime="item.updatedAt" class="digital-muted">{{ formatTime(item.updatedAt) }}</time>
        </li>
      </ul>
    </details>
  </section>

  <section v-if="overview" class="digital-panel monitor-section">
    <header class="digital-section-heading">
      <h2>告警送达</h2>
      <a href="#digital/settings" class="monitor-link">收款与通知</a>
    </header>
    <p v-if="!overview.webhookEnabled" class="digital-muted">当前部署暂停自动发送，消息保存在队列。</p>
    <p v-else-if="!overview.webhookConfigured" class="digital-muted">保存 Webhook 后，队列会自动补发待发送消息。</p>
    <p v-if="!overview.notifications.length" class="digital-muted">暂无通知记录</p>
    <ul v-else class="monitor-list">
      <li v-for="item in overview.notifications" :key="item.id" class="monitor-row">
        <div><strong>{{ item.title }}</strong><p>{{ deliveryLabels[item.status] }} · {{ formatTime(item.createdAt) }}</p></div>
        <button v-if="item.status === 'failed' || item.status === 'waiting_config'" type="button" class="button"
          :disabled="!!action || !overview.webhookEnabled || !overview.webhookConfigured"
          @click="refresh('notifications/' + item.id + '/retry')">立即补发</button>
      </li>
    </ul>
  </section>
  </div>
</template>

<style scoped>
.monitor-time { padding-top: .4rem; }
.monitor-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 19rem), 1fr)); gap: 1rem; margin-top: 1.15rem; }
.monitor-box { min-width: 0; background: var(--digital-paper); border: 1px solid var(--digital-line); border-radius: .65rem; padding: .9rem; }
.monitor-box h2 { font-size: 1rem; }
.monitor-order-counts { display: flex; flex-wrap: wrap; gap: .85rem 1.2rem; margin: .7rem 0; }
.monitor-order-counts dt { font-size: .85rem; color: var(--digital-muted); }
.monitor-order-counts dd { margin: .1rem 0 0; font-size: 1.3rem; font-weight: 700; font-variant-numeric: tabular-nums; }
.monitor-list { margin: 0; padding: 0; list-style: none; }
.monitor-row { display: flex; justify-content: space-between; align-items: center; gap: .35rem 1rem; flex-wrap: wrap; padding: .75rem 0; border-top: 1px solid var(--digital-line); }
.monitor-row p { margin: .2rem 0 0; color: var(--digital-muted); overflow-wrap: anywhere; }
.monitor-count { color: var(--digital-muted); font-variant-numeric: tabular-nums; font-size: .95rem; padding-left: .2rem; }
.monitor-pill { display: inline-block; margin-left: .45rem; padding: .12rem .45rem; border-radius: .35rem; font-size: .75rem; }
.monitor-pill.critical { background: #fbe8ec; color: #9d2539; }
.monitor-pill.warning { background: #fff0d8; color: #805310; }
.monitor-link { color: var(--digital-blue); text-underline-offset: .2em; white-space: nowrap; }
</style>
