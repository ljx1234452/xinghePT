<script setup lang="ts">
/**
 * C 端公开店铺橱窗目录页：
 * 展示店铺招牌、联系商家客服入口与店内已上架商品网格；
 * 支持按中文商品名实时忽略大小写搜索与“仅看有货”过滤（筛选条件由外层 `DesignApp` 同步至 URL Hash，并在从商品详情返回时恢复滚动位置）。
 */
import { computed, nextTick, shallowRef, useTemplateRef, watch } from 'vue'
import ProductImage from '../ProductImage.vue'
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
const shopInitial = computed(() => Array.from(props.shopName)[0] ?? '')
const searchTerm = computed(() => searchText.value.trim().toLocaleLowerCase('zh-CN'))
function productCategory(product: Product) {
  return product.productType === 'digital' ? product.categoryName || 'AI 会员' : '常规商品'
}
const categories = computed(() => [...new Set(props.products.map(productCategory))])
// 在前端对本店已上架目录执行实时关键词与“仅看有货”组合过滤，无需每次按键重刷接口
const visibleProducts = computed(() => props.products.filter(product =>
  (!props.category || productCategory(product) === props.category)
  && (!props.inStock || product.stock > 0) && product.name.toLocaleLowerCase('zh-CN').includes(searchTerm.value),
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
      <div class="shop-emblem" aria-hidden="true">{{ shopInitial }}</div>
      <h1>{{ shopName }}</h1>
      <a v-if="contactHref" class="button secondary shop-contact" :href="contactHref">联系商家</a>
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
              <span class="product-name">{{ product.name }}</span>
              <span class="product-badges">
                <strong class="badge badge-price">{{ priceRangeLabel(product) }}</strong>
                <span class="badge" :class="{ 'badge-in-stock': product.stock > 0 }">
                  {{ product.stock > 0 ? '有货' : '暂时缺货' }}
                </span>
                <span v-if="product.stock <= 0" class="badge badge-restock">12小时内补货</span>
                <template v-if="product.productType === 'digital'">
                  <span v-if="product.deliveryMode === 'manual'" class="badge badge-manual">人工发货</span>
                  <span v-else-if="(!product.deliveryMode || product.deliveryMode === 'upstream_api' || product.deliveryMode === 'local_pool' || product.deliveryMode === 'local_then_upstream') && !formatWarrantyBadge(product.warrantyTag).includes('自动发货')"
                    class="badge badge-automatic">自动发货</span>
                </template>
                <span v-if="formatWarrantyBadge(product.warrantyTag)" class="badge badge-warranty">{{ product.warrantyTag?.trim() }}</span>
              </span>
            </span>
            <span class="catalog-open">查看详情</span>
          </a>
        </li>
      </ul>
    </section>

    <a v-if="contactHref" class="floating-contact" :href="contactHref">在线客服</a>
  </div>
</template>

<style scoped>
.shop-contact { flex-shrink: 0; margin-inline-start: auto; }
.public-shop { width: 100%; max-width: 1200px; min-width: 0; margin-inline: auto; }
.shop-sign {
  position: relative;
  isolation: isolate;
  display: flex;
  align-items: center;
  gap: clamp(16px, 2.8vw, 29px);
  min-height: clamp(118px, 16vw, 196px);
  padding: clamp(20px, 5vw, 56px);
  overflow: hidden;
  border: 1px solid #163769;
  border-radius: 16px;
  background: linear-gradient(116deg, #142e59 0%, #1b3b74 60%, #2856a0 100%);
  color: #fff;
}
.shop-sign::before {
  position: absolute;
  z-index: -1;
  inset: 0;
  background:
    radial-gradient(circle at 82% 34%, #e1ebffcc 0 1.5px, transparent 2px),
    radial-gradient(circle at 91% 71%, #e1ebff91 0 1px, transparent 1.8px),
    radial-gradient(circle at 72% 63%, #e1ebff80 0 1px, transparent 1.8px),
    radial-gradient(circle at 86% 19%, #e1ebff65 0 1px, transparent 1.8px);
  content: '';
}
.shop-sign::after {
  position: absolute;
  z-index: -1;
  top: 51%;
  right: -20px;
  width: clamp(165px, 33vw, 458px);
  height: 104px;
  transform: translateY(-50%) rotate(-20deg);
  border: 1px solid #d8e6ff52;
  border-radius: 50%;
  box-shadow: 0 0 0 17px #c5d9ff1b, 0 0 0 34px #c5d9ff12;
  pointer-events: none;
  content: '';
}
.shop-emblem {
  display: grid;
  flex: 0 0 auto;
  width: clamp(55px, 7vw, 83px);
  aspect-ratio: 1;
  place-items: center;
  border: 1px solid #fff9;
  border-radius: 14px;
  background: #edf3ff;
  box-shadow: inset 0 0 0 4px #fff;
  color: #2856bd;
  font-size: clamp(24px, 3vw, 37px);
  font-weight: 740;
}
.shop-sign h1 {
  margin: 0;
  color: inherit;
  font-size: clamp(1.75rem, 2.9vw, 2.5rem);
  font-weight: 750;
  line-height: 1.17;
  overflow-wrap: anywhere;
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
  grid-template-columns: 60px minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
  height: 100%;
  padding: 12px 14px;
  border: 1px solid #e5eaf3;
  border-radius: 14px;
  background: #fff;
  color: var(--ink, #142540);
  text-decoration: none;
}
.product-card:hover { border-color: #aabfdf; }
.product-card:focus-visible { outline-offset: 2px; }
.product-media {
  display: block;
  width: 100%;
  aspect-ratio: 1;
  overflow: hidden;
  border-radius: 12px;
  background: #eff3f9;
}
.product-media :deep(.product-image) { object-fit: contain; }
.product-media :deep(.product-image-fallback) { display: grid; place-items: center; background: #eff3f9; }
.product-media :deep(.product-image-fallback::before) {
  width: clamp(29px, 8.4%, 38px);
  aspect-ratio: 4 / 3;
  border: 1.5px solid #8ba5c9;
  border-radius: 5px;
  background: radial-gradient(circle at 32% 31%, #8ba5c9 0 2px, transparent 2.4px),
    linear-gradient(143deg, transparent 49%, #d2e0f2 50% 72%, transparent 73%);
  content: '';
}
.product-meta { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.product-name {
  display: -webkit-box;
  overflow: hidden;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  font-size: .95rem;
  font-weight: 650;
  line-height: 1.45;
  overflow-wrap: anywhere;
}
.product-badges { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.badge {
  max-width: 100%;
  padding: 3px 8px;
  border-radius: 999px;
  background: #f1f5f9;
  color: #475569;
  font-size: .75rem;
  font-weight: 600;
  line-height: 1.4;
  overflow-wrap: anywhere;
}
.badge-price { background: #fff4ed; color: #ac390c; font-weight: 750; font-variant-numeric: tabular-nums; }
.badge-in-stock { background: #ecfdf5; color: #166534; }
.badge-restock { background: #eff6ff; color: #1d4ed8; }
.badge-automatic { background: #eefbf3; color: #166534; }
.badge-manual { background: #eff6ff; color: #1d4ed8; }
.badge-warranty { background: #fefce8; color: #854d0e; }
.catalog-open { color: #50617b; font-size: .84rem; }
.public-shop.has-contact { padding-bottom: calc(68px + env(safe-area-inset-bottom)); }
.floating-contact {
  position: fixed;
  z-index: 2;
  right: max(16px, env(safe-area-inset-right));
  bottom: max(18px, env(safe-area-inset-bottom));
  padding: 12px 18px;
  border-radius: 999px;
  background: #111827;
  box-shadow: 0 8px 24px #0f172a33;
  color: #fff;
  font-size: .9rem;
  font-weight: 650;
  text-decoration: none;
}
@media (min-width: 960px) {
  .catalog-toolbar { grid-template-columns: minmax(0, 1fr) minmax(0, 26rem); align-items: center; }
  .public-product-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 720px) {
  .product-card { grid-template-columns: 52px minmax(0, 1fr); gap: 10px; }
  .catalog-open { display: none; }
  .shop-sign::after { right: -57px; opacity: .7; }
}
@media (max-width: 640px) {
  .shop-sign { min-height: 72px; padding: 12px 16px; gap: 12px; }
  .shop-sign h1 { font-size: 1.35rem; }
  .shop-emblem { width: 44px; font-size: 1.25rem; }
  .shop-contact { display: none; }
  .floating-contact { padding: 9px 14px; font-size: .84rem; }
}
</style>
