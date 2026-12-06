<script setup lang="ts">
/**
 * C 端公开店铺橱窗目录页：
 * 展示店铺招牌、联系商家客服入口与店内已上架商品网格；
 * 支持按中文商品名实时忽略大小写搜索与“仅看有货”过滤（筛选条件由外层 `DesignApp` 同步至 URL Hash，并在从商品详情返回时恢复滚动位置）。
 */
import { computed, nextTick, shallowRef, useTemplateRef, watch } from 'vue'
import ProductImage from '../ProductImage.vue'
import xingheLogo from '../assets/brand/xinghe-logo.jpg'
import { priceRangeLabel, type Product } from './model'

const props = defineProps<{
  shopName: string
  products: Product[]
  keyword: string
  inStock: boolean
  category?: string
  loading: boolean
  error?: string
  detailHref: (id: string) => string
  contactHref?: string
}>()

const emit = defineEmits<{
  search: [keyword: string]
  stock: [inStock: boolean]
  category: [category?: string]
  retry: []
}>()

const searchText = shallowRef(props.keyword)
const searchInput = useTemplateRef<HTMLInputElement>('searchInput')
const searchTerm = computed(() => searchText.value.trim().toLocaleLowerCase('zh-CN'))
function productCategory(product: Product) {
  return product.productType === 'digital' ? product.categoryName || 'AI 会员' : '常规商品'
}
const categories = computed(() => [...new Set(props.products.map(productCategory))])
function isSellable(product: Product) {
  return product.sellable ?? product.stock > 0
}

// 在前端对本店已上架目录执行实时关键词与“仅看有货”组合过滤，无需每次按键重刷接口
const visibleProducts = computed(() => props.products.filter(product =>
  (!props.category || productCategory(product) === props.category)
  && (!props.inStock || isSellable(product)) && product.name.toLocaleLowerCase('zh-CN').includes(searchTerm.value),
))

watch(() => props.keyword, keyword => {
  if (keyword !== searchText.value.trim()) searchText.value = keyword
})

// 搜索词变化时通知父组件以 `replaceState` 写回 URL Hash，支持刷新或从详情返回时保留筛选条件
watch(searchText, value => {
  const keyword = value.trim()
  if (keyword !== props.keyword) emit('search', keyword)
})

function formatWarrantyBadge(tag?: string) {
  const label = tag?.trim()
  return label && !['是', '否', '无'].includes(label) ? label : ''
}

const leadingEmojiPattern = /^[\p{Extended_Pictographic}\u2600-\u27BF]/u

/** 仅对店内前 1~2 款有货主推商品克制点缀单个 🔥 或 ✨，避免堆砌表情 */
const featuredMarkers = computed(() => {
  const markers = new Map<string, string>()
  const icons = ['🔥', '✨']
  let assigned = 0
  for (const product of props.products) {
    if (assigned >= icons.length) break
    if (!isSellable(product)) continue
    if (!leadingEmojiPattern.test(product.name.trim())) {
      markers.set(product.id, icons[assigned])
      assigned++
    }
  }
  return markers
})

function stockBadge(product: Product) {
  const { stock } = product
  if (stock <= 0) return { label: '暂时缺货', tone: 'badge-stock-out' }
  if (!isSellable(product)) return { label: '暂不可售', tone: 'badge-stock-out' }
  if (stock <= 5) return { label: '库存 即将售罄', tone: 'badge-stock-low' }
  if (stock <= 30) return { label: '库存 充足', tone: 'badge-stock-ok' }
  return { label: '库存 非常多', tone: 'badge-stock-abundant' }
}

/** 严格基于已有后端字段推导交付形态徽章（款式 deliveryKind 优先，否则回退数字商品分类名） */
function fulfillmentKindBadge(product: Product) {
  if (product.productType !== 'digital') return ''
  const kinds = [...new Set((product.variants ?? []).map(variant => variant.deliveryKind).filter(Boolean))]
  if (kinds.length === 1) return kinds[0] === 'direct_recharge' ? '官方充值' : '成品账号'
  if (kinds.length > 1) return '充值 / 账号'
  const categoryName = product.categoryName?.trim()
  if (categoryName && categoryName !== formatWarrantyBadge(product.warrantyTag)) return categoryName
  return ''
}

function showAutoDeliveryBadge(product: Product) {
  if (product.productType !== 'digital') return false
  if (product.deliveryMode === 'manual') return false
  return !formatWarrantyBadge(product.warrantyTag).includes('自动发货')
}

function updateStock(event: Event) {
  emit('stock', (event.target as HTMLInputElement).checked)
}

async function clearFilters() {
  searchText.value = ''
  emit('stock', false)
  emit('category', undefined)
  await nextTick()
  searchInput.value?.focus({ preventScroll: true })
}
</script>

<template>
  <div class="public-shop" :class="{ 'has-contact': contactHref }">
    <header class="shop-sign">
      <div class="shop-emblem" aria-hidden="true">
        <img :src="xingheLogo" alt="" width="68" height="68" decoding="async" />
      </div>
      <div class="shop-sign-copy">
        <h1>{{ shopName }}</h1>
        <p class="shop-sign-meta">官方自助选购 · 自动发货 · 订单进度随时可查</p>
      </div>
      <a v-if="contactHref" class="shop-contact" :href="contactHref">联系商家</a>
    </header>

    <nav v-if="categories.length" class="catalog-categories" aria-label="商品分类">
      <button type="button" :aria-pressed="!category" @click="emit('category', undefined)">全部商品</button>
      <button v-for="name in categories" :key="name" type="button" :aria-pressed="category === name"
        @click="emit('category', name)">{{ name }}</button>
    </nav>
    <section class="shop-catalog" aria-labelledby="public-catalog-title" :aria-busy="loading">
      <div class="catalog-toolbar">
        <div class="catalog-heading">
          <h2 id="public-catalog-title">{{ category || '全部商品' }}</h2>
          <span v-if="!loading && !error && products.length" class="catalog-count" role="status">{{ visibleProducts.length }} 件</span>
        </div>

        <div class="catalog-filters" role="search" aria-label="筛选店内商品">
          <label class="shop-search">
            <span class="search-icon" aria-hidden="true"></span>
            <input ref="searchInput" v-model="searchText" aria-label="搜索店内商品" type="search" placeholder="搜索商品关键词" />
          </label>
          <label class="stock-filter">
            <input type="checkbox" :checked="inStock" @change="updateStock" />
            <span>仅看有货</span>
          </label>
        </div>
      </div>

      <div v-if="error" class="catalog-state" role="alert">
        <strong>商品加载失败</strong>
        <button class="button secondary" type="button" @click="emit('retry')">重试</button>
      </div>
      <p v-else-if="loading" class="catalog-state" role="status">正在加载商品…</p>
      <p v-else-if="!products.length" class="catalog-state">店铺暂无上架商品</p>
      <div v-else-if="!visibleProducts.length" class="catalog-state">
        <strong>没有符合条件的商品</strong>
        <button class="button secondary" type="button" @click="clearFilters">清除筛选</button>
      </div>

      <ul v-else class="public-product-grid" role="list">
        <li v-for="product in visibleProducts" :key="product.id" class="public-product-item">
          <a class="product-card" :href="detailHref(product.id)">
            <span class="product-media" aria-hidden="true">
              <ProductImage :src="product.imageUrl" loading="lazy" />
            </span>
            <span class="product-meta">
              <span class="product-name">
                <span v-if="featuredMarkers.get(product.id)" class="product-featured-icon" aria-hidden="true">{{ featuredMarkers.get(product.id) }}</span>
                <span>{{ product.name }}</span>
              </span>
              <span class="product-badges">
                <strong class="badge badge-price">{{ priceRangeLabel(product) }}</strong>
                <span class="badge" :class="stockBadge(product).tone">
                  {{ stockBadge(product).label }}
                </span>
                <span v-if="product.stock <= 0" class="badge badge-restock">补货中</span>
                <span v-if="fulfillmentKindBadge(product)" class="badge badge-kind">{{ fulfillmentKindBadge(product) }}</span>
                <template v-if="product.productType === 'digital'">
                  <span v-if="product.deliveryMode === 'manual'" class="badge badge-manual">人工发货</span>
                  <span v-else-if="showAutoDeliveryBadge(product)" class="badge badge-automatic">自动发货</span>
                </template>
                <span v-if="formatWarrantyBadge(product.warrantyTag)" class="badge badge-warranty">{{ formatWarrantyBadge(product.warrantyTag) }}</span>
              </span>
            </span>
            <span class="catalog-open" aria-hidden="true">详情 ›</span>
          </a>
        </li>
      </ul>
    </section>
  </div>
</template>

<style scoped>
.shop-contact {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  margin-inline-start: auto;
  min-height: 40px;
  padding: 0 18px;
  border: 1px solid rgba(255, 255, 255, 0.28);
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.12);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
  color: #f8fbff;
  font-size: 0.88rem;
  font-weight: 620;
  text-decoration: none;
  transition: background-color 150ms ease, border-color 150ms ease;
}
.shop-contact:hover {
  border-color: rgba(255, 255, 255, 0.48);
  background: rgba(255, 255, 255, 0.2);
}
.public-shop { width: 100%; max-width: 1200px; min-width: 0; margin-inline: auto; }
.shop-sign {
  position: relative;
  isolation: isolate;
  display: flex;
  align-items: center;
  gap: clamp(16px, 2.6vw, 26px);
  min-height: clamp(128px, 16vw, 192px);
  padding: clamp(22px, 4.2vw, 48px) clamp(20px, 4.5vw, 52px);
  overflow: hidden;
  border: 1px solid rgba(148, 184, 255, 0.22);
  border-radius: 18px;
  background-color: #091224;
  background-image:
    linear-gradient(100deg, rgba(8, 15, 32, 0.92) 0%, rgba(11, 21, 44, 0.74) 48%, rgba(11, 21, 44, 0.18) 100%),
    url('../assets/brand/xinghe-hero-bg.jpg');
  background-position: left center, right center;
  background-size: cover, cover;
  background-repeat: no-repeat;
  box-shadow: 0 14px 36px rgba(9, 17, 36, 0.16);
  color: #fff;
}
.shop-emblem {
  display: block;
  flex: 0 0 auto;
  width: clamp(54px, 6.4vw, 74px);
  aspect-ratio: 1;
  overflow: hidden;
  border: 1px solid rgba(186, 220, 255, 0.34);
  border-radius: 16px;
  background: rgba(12, 22, 46, 0.65);
  box-shadow: 0 8px 24px rgba(5, 10, 24, 0.45), 0 0 0 1px rgba(255, 255, 255, 0.08) inset;
}
.shop-emblem img {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: cover;
}
.shop-sign-copy { min-width: 0; }
.shop-sign h1 {
  margin: 0;
  color: inherit;
  font-size: clamp(1.65rem, 2.8vw, 2.35rem);
  font-weight: 750;
  line-height: 1.2;
  overflow-wrap: anywhere;
}
.shop-sign-meta {
  margin: 6px 0 0;
  color: rgba(235, 243, 255, 0.86);
  font-size: 0.875rem;
  font-weight: 500;
}

.catalog-categories {
  display: flex;
  gap: 8px;
  overflow-x: auto;
  margin-top: 16px;
  padding: 4px;
  scrollbar-width: none;
}
.catalog-categories::-webkit-scrollbar { display: none; }
.catalog-categories button {
  flex: none;
  min-height: 40px;
  padding: .45rem .95rem;
  border: 1px solid #e2e8f0;
  border-radius: 999px;
  background: #fff;
  color: #334155;
  font: inherit;
  white-space: nowrap;
  cursor: pointer;
}
.catalog-categories button[aria-pressed="true"] {
  border-color: #111827;
  background: #111827;
  color: #fff;
  font-weight: 700;
}

.shop-catalog { margin-top: 12px; }
.catalog-toolbar {
  display: grid;
  gap: 12px;
  margin-bottom: 10px;
  padding: 14px;
  border: 1px solid #e5eaf3;
  border-radius: 16px;
  background: #fff;
}
.catalog-heading { display: flex; align-items: center; gap: 10px; min-width: 0; }
.catalog-heading h2 { min-width: 0; margin: 0; font-size: 1.25rem; line-height: 1.3; overflow-wrap: anywhere; }
.catalog-count { flex: none; padding: 2px 8px; border-radius: 999px; background: #f1f5f9; color: #475569; font-size: .8rem; }
.catalog-filters { display: flex; align-items: center; gap: 8px; min-width: 0; }
.shop-search {
  display: flex;
  flex: 1;
  align-items: center;
  gap: 11px;
  min-width: 0;
  min-height: 44px;
  padding: 0 12px;
  border: 1px solid #cdd9eb;
  border-radius: 999px;
  background: #f8fafc;
}
.shop-search:focus-within { border-color: var(--blue, #2856bd); box-shadow: 0 0 0 2px #2856bd26; }
.shop-search input {
  width: 100%;
  min-width: 0;
  min-height: 42px;
  padding: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink, #142540);
  font: inherit;
  font-size: 1rem;
}
.shop-search input:focus-visible { outline: 0; }
.shop-search input::placeholder { color: var(--muted, #506581); }
.search-icon {
  position: relative;
  width: 13px;
  height: 13px;
  flex: 0 0 13px;
  border: 1.5px solid #596d89;
  border-radius: 100%;
}
.search-icon::after {
  position: absolute;
  right: -4px;
  bottom: -2px;
  width: 6px;
  border-bottom: 1.5px solid #596d89;
  transform: rotate(45deg);
  content: '';
}
.stock-filter {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 44px;
  padding: 0 11px;
  border: 1px solid #cdd9eb;
  border-radius: 999px;
  background: #fff;
  color: var(--ink, #142540);
  font-size: .9375rem;
  white-space: nowrap;
  cursor: pointer;
}
.stock-filter:has(input:checked) { border-color: #a7bce6; background: #edf3ff; color: #21458f; }
.stock-filter input { width: 16px; height: 16px; margin: 0; accent-color: var(--blue, #2856bd); }
.catalog-state {
  display: grid;
  justify-items: center;
  align-content: center;
  gap: 10px;
  min-height: 172px;
  margin: 0;
  padding: 24px 12px;
  border: 1px solid #dbe4f0;
  border-radius: 13px;
  background: var(--surface, #fff);
  color: var(--muted, #506581);
  text-align: center;
}
.catalog-state strong { color: var(--ink, #142540); }

.public-product-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 10px;
  margin: 0;
  padding: 0;
  list-style: none;
}
.public-product-item { min-width: 0; }
.product-card {
  display: grid;
  grid-template-columns: 58px minmax(0, 1fr) auto;
  align-items: center;
  gap: 14px;
  height: 100%;
  padding: 14px 16px;
  border: 1px solid #e6ebf2;
  border-radius: 14px;
  background: #fff;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
  color: #111827;
  text-decoration: none;
  transition: border-color 140ms ease, box-shadow 140ms ease;
}
.product-card:hover {
  border-color: #bfd0ea;
  box-shadow: 0 6px 16px rgba(15, 23, 42, 0.06);
}
.product-card:focus-visible { outline-offset: 2px; }
.product-media {
  display: block;
  width: 100%;
  aspect-ratio: 1;
  padding: 4px;
  overflow: hidden;
  border: 1px solid #eef2f7;
  border-radius: 12px;
  background: #f8fafc;
}
.product-media :deep(.product-image) { object-fit: contain; border-radius: 8px; }
.product-media :deep(.product-image-fallback) { display: grid; place-items: center; background: #f1f5f9; border-radius: 8px; }
.product-media :deep(.product-image-fallback::before) {
  width: clamp(26px, 48%, 34px);
  aspect-ratio: 4 / 3;
  border: 1.5px solid #94a3b8;
  border-radius: 5px;
  background: radial-gradient(circle at 32% 31%, #94a3b8 0 2px, transparent 2.4px),
    linear-gradient(143deg, transparent 49%, #cbd5e1 50% 72%, transparent 73%);
  content: '';
}
.product-meta { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.product-name {
  display: -webkit-box;
  overflow: hidden;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  color: #111827;
  font-size: 0.96rem;
  font-weight: 660;
  line-height: 1.42;
  overflow-wrap: anywhere;
}
.product-featured-icon { margin-inline-end: 4px; }
.product-badges { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.badge {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
  padding: 2px 9px;
  border-radius: 999px;
  background: #f1f5f9;
  color: #475569;
  font-size: 0.74rem;
  font-weight: 600;
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.badge-price {
  background: #fef3c7;
  color: #92400e;
  font-weight: 740;
  font-variant-numeric: tabular-nums;
}
.badge-stock-abundant,
.badge-stock-ok { background: #f1f5f9; color: #475569; }
.badge-stock-low { background: #fff7ed; color: #b45309; }
.badge-stock-out { background: #fef2f2; color: #991b1b; }
.badge-restock { background: #eff6ff; color: #1d4ed8; }
.badge-kind { background: #fefce8; color: #854d0e; }
.badge-automatic { background: #dcfce7; color: #166534; }
.badge-manual { background: #eff6ff; color: #1d4ed8; }
.badge-warranty { background: #f5f3ff; color: #5b21b6; }
.catalog-open { color: #64748b; font-size: 0.84rem; font-weight: 550; white-space: nowrap; }
@media (min-width: 960px) {
  .catalog-toolbar { grid-template-columns: minmax(0, 1fr) minmax(0, 26rem); align-items: center; }
  .public-product-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
}
@media (max-width: 720px) {
  .product-card { grid-template-columns: 52px minmax(0, 1fr); gap: 12px; padding: 13px 14px; }
  .catalog-open { display: none; }
}
@media (max-width: 640px) {
  .shop-sign {
    min-height: 92px;
    padding: 16px;
    gap: 12px;
    border-radius: 16px;
    background-position: left center, 78% center;
  }
  .shop-sign h1 { font-size: 1.32rem; }
  .shop-sign-meta { font-size: 0.78rem; margin-top: 3px; }
  .shop-emblem { width: 48px; border-radius: 12px; }
  .shop-contact { display: none; }
}
</style>
