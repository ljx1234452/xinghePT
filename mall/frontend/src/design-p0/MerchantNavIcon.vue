<script setup lang="ts">
/** B 端商家工作台侧边栏导航图标组件（商品/订单/售后/监控中台/人工客服/智能客服/店铺橱窗） */
defineProps<{ name: 'products' | 'orders' | 'after-sales' | 'monitor' | 'support' | 'assistant' | 'storefront' }>()
</script>

<template>
  <span class="merchant-nav-icon" aria-hidden="true">
    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65"
      stroke-linecap="round" stroke-linejoin="round" focusable="false">
      <g v-if="name === 'products'">
        <path d="m12 3 8 4.5v9L12 21l-8-4.5v-9L12 3Z" fill="currentColor" fill-opacity=".12" />
        <path d="m4.2 7.6 7.8 4.5 7.8-4.5M12 12.1V21M8 5.3l8 4.5" />
      </g>
      <g v-else-if="name === 'orders'">
        <path d="M6 4h12v16l-3-1.6L12 20l-3-1.6L6 20V4Z" fill="currentColor" fill-opacity=".12" />
        <path d="M9 8h6m-6 4h6m-6 4h3" />
      </g>
      <g v-else-if="name === 'after-sales'">
        <path d="M4 11a8 8 0 1 1 2.3 6.7M4 6.5V11h4.5" />
        <path d="m9.6 12.5 1.6 1.6 3.3-3.3" />
      </g>
      <g v-else-if="name === 'monitor'">
        <rect x="3.5" y="4.5" width="17" height="12.5" rx="2" fill="currentColor" fill-opacity=".12" />
        <path d="M7 11h2.4l1.5-2.8 2.2 5.2 1.5-2.4H17M9 20h6m-3-3v3" />
      </g>
      <g v-else-if="name === 'support'">
        <path d="M4 13v-1a8 8 0 0 1 16 0v1m0 4v.5a3 3 0 0 1-3 3h-3" />
        <rect x="3.5" y="12" width="4" height="5.5" rx="1.35" fill="currentColor" fill-opacity=".16" />
        <rect x="16.5" y="12" width="4" height="5.5" rx="1.35" fill="currentColor" fill-opacity=".16" />
      </g>
      <g v-else-if="name === 'assistant'">
        <path d="M4 6h16v11H9l-5 3V6Z" fill="currentColor" fill-opacity=".12" />
        <path d="M8 10h8m-8 3h5" />
      </g>
      <g v-else>
        <path d="M5 10.5V20h14v-9.5M10 20v-5h4v5" />
        <path d="M5.5 4h13l2 4v.8a2.8 2.8 0 0 1-5.6 0 2.9 2.9 0 0 1-5.8 0 2.8 2.8 0 0 1-5.6 0V8l2-4Z" fill="currentColor" fill-opacity=".16" />
      </g>
    </svg>
  </span>
</template>
