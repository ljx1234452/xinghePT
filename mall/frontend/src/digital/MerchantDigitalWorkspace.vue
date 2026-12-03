<script setup lang="ts">
import type { MerchantSession } from '../product-api'
import MerchantDigitalOrders from './MerchantDigitalOrders.vue'
import MerchantPaymentSettings from './MerchantPaymentSettings.vue'
import MerchantCardPool from './MerchantCardPool.vue'
import MerchantMonitorCenter from './MerchantMonitorCenter.vue'
import './digital.css'

defineProps<{ session: MerchantSession; tab: 'orders' | 'settings' | 'cards' | 'monitor'; number?: string }>()
</script>

<template>
  <div class="digital-workspace">
    <nav class="digital-nav" aria-label="数字发货管理">
      <a href="#digital/orders" :aria-current="tab === 'orders' ? 'page' : undefined">数字订单</a>
      <a href="#digital/settings" :aria-current="tab === 'settings' ? 'page' : undefined">收款与通知</a>
      <a href="#digital/cards" :aria-current="tab === 'cards' ? 'page' : undefined">本地卡密池</a>
      <a href="#digital/monitor" :aria-current="tab === 'monitor' ? 'page' : undefined">监控中台</a>
    </nav>
    <MerchantDigitalOrders v-if="tab === 'orders'" :session="session" :number="number" />
    <MerchantPaymentSettings v-else-if="tab === 'settings'" :session="session" />
    <MerchantMonitorCenter v-else-if="tab === 'monitor'" :session="session" />
    <MerchantCardPool v-else :session="session" />
  </div>
</template>
