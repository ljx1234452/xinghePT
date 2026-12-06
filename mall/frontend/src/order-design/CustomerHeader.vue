<script setup lang="ts">
/**
 * 顾客端统一顶栏导航组件。
 * 包含品牌标识、返回店铺、我的订单、购物车、地址簿及带实时未读角标的“消息”入口；
 * 当 customerPages 未传入时处于商家预览店铺模式，隐藏个人中心导航项。
 */
import CustomerMessagesLink from './CustomerMessagesLink.vue'
import './customer-shell.css'

const { messagesEnabled = true } = defineProps<{
  storeHref: string
  customerPages?: string
  current?: 'store' | 'orders' | 'cart' | 'addresses' | 'messages'
  messagesEnabled?: boolean
  orderQueryHref?: string
  digitalOnly?: boolean
}>()
</script>

<template>
  <header class="customer-header">
    <div class="customer-header-inner">
      <a class="customer-brand" :href="storeHref">
        <span class="customer-brand-mark" aria-hidden="true"></span>
        <span class="customer-brand-name">星河商城</span>
      </a>
      <nav class="customer-nav" aria-label="顾客导航" :class="{ 'customer-nav-preview': customerPages === undefined,
        'customer-nav-digital': digitalOnly && customerPages !== undefined }">
        <a :href="storeHref" :aria-current="current === 'store' ? 'page' : undefined">{{ current === 'store' ? '店铺首页' : '返回店铺' }}</a>
        <template v-if="customerPages !== undefined">
          <a :href="customerPages + '#orders'" :aria-current="current === 'orders' ? 'page' : undefined">我的订单</a>
          <a :href="orderQueryHref || '/digital.html'">订单查询</a>
          <template v-if="!digitalOnly">
            <a :href="customerPages + '#cart'" :aria-current="current === 'cart' ? 'page' : undefined">购物车</a>
            <a :href="customerPages + '#addresses'" :aria-current="current === 'addresses' ? 'page' : undefined">地址簿</a>
            <CustomerMessagesLink :active="current === 'messages'" :enabled="messagesEnabled" />
          </template>
        </template>
      </nav>
      <div class="customer-header-actions"><slot /></div>
    </div>
  </header>
</template>
