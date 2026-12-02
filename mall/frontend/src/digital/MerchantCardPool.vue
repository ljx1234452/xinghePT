<script setup lang="ts">
import { computed, onMounted, shallowRef, watch } from 'vue'
import type { MerchantSession } from '../product-api'
import { merchant, message, type CardProduct, type LocalCard } from './api'

const props = defineProps<{ session: MerchantSession }>()
const products = shallowRef<CardProduct[]>([])
const variants = shallowRef<NonNullable<CardProduct['variants']>>([])
const cards = shallowRef<LocalCard[]>([])
const productId = shallowRef('')
const variantId = shallowRef('')
const text = shallowRef('')
const busy = shallowRef(false)
const error = shallowRef('')
const feedback = shallowRef('')
const available = computed(() => cards.value.filter(item => item.status === 'available').length)

async function refresh() {
  const product = productId.value
  if (!product) return
  const result = await merchant<LocalCard[]>(props.session, 'card-keys?productId=' + encodeURIComponent(product))
  if (product === productId.value) cards.value = result
}

watch(productId, async (product, _previous, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  variants.value = []
  variantId.value = ''
  cards.value = []
  error.value = feedback.value = ''
  if (!product) return
  busy.value = true
  try {
    const [detail] = await Promise.all([
      merchant<CardProduct>(props.session, 'products/' + encodeURIComponent(product)),
      refresh(),
    ])
    if (current) variants.value = (detail.variants ?? []).filter(value => value.deliveryKind === 'card_secret')
  } catch (cause) { if (current) error.value = message(cause) }
  finally { if (current) busy.value = false }
})

async function add() {
  busy.value = true
  error.value = feedback.value = ''
  try {
    const result = await merchant<{ imported: number }>(props.session, 'card-keys/batch', 'POST',
      { productId: productId.value, variantId: variantId.value || null, cards: text.value })
    text.value = ''
    feedback.value = '已导入 ' + result.imported + ' 条卡密'
    await refresh()
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function remove(id: string) {
  if (!window.confirm('删除这一条未售卡密？')) return
  busy.value = true
  error.value = ''
  try { await merchant<void>(props.session, 'card-keys/' + encodeURIComponent(id), 'DELETE'); await refresh() }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

onMounted(async () => {
  try { products.value = (await merchant<CardProduct[]>(props.session, 'products')).filter(value => value.productType === 'digital') }
  catch (cause) { error.value = message(cause) }
})
</script>

<template>
  <section class="digital-panel">
    <h1>本地卡密池</h1>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-if="feedback" role="status">{{ feedback }}</p>
    <form class="digital-fields digital-operation" @submit.prevent="add">
      <label>数字商品
        <select v-model="productId" required :disabled="busy">
          <option value="">请选择商品</option>
          <option v-for="item in products" :key="item.id" :value="item.id">{{ item.name }}</option>
        </select>
      </label>
      <template v-if="productId">
        <label>适用规格
          <select v-model="variantId" :disabled="busy">
            <option value="">任一卡密规格</option>
            <option v-for="item in variants" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <label>每行一条卡密 <textarea v-model="text" rows="5" required maxlength="250000" autocomplete="off" /></label>
        <button class="button primary" type="submit" :disabled="busy">批量导入</button>
      </template>
    </form>
    <template v-if="productId">
      <h2 class="digital-operation">库存记录</h2>
      <p class="digital-muted">当前列表可用 {{ available }} 条，已售 {{ cards.length - available }} 条</p>
      <ul class="digital-list">
        <li v-for="item in cards" :key="item.id" class="digital-card-row">
          <span>{{ item.status === 'available' ? '可用' : '已售' }}</span>
          <span>{{ variants.find(variant => variant.id === item.variantId)?.name ?? '商品通用' }}</span>
          <time :datetime="item.createdAt">{{ new Date(item.createdAt).toLocaleString() }}</time>
          <a v-if="item.orderNumber" :href="'#digital/orders/' + item.orderNumber">查看订单</a>
          <button v-else type="button" class="button secondary" :disabled="busy" @click="remove(item.id)">删除</button>
        </li>
      </ul>
    </template>
  </section>
</template>
