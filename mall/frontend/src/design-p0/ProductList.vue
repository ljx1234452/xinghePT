<script setup lang="ts">
/**
 * B 端商品列表管理视图：
 * 承载商品状态页签计数、防抖关键字搜索（商品名/编号）、库存与价格区间筛选、表头双向排序、
 * 单品上下架快捷操作、本页多选批量上下架，以及全店“缺货一键下架”入口。
 */
import { computed, nextTick, shallowRef, useTemplateRef, watch } from 'vue'
import ProductImage from '../ProductImage.vue'
import PriceRangeFilter from './PriceRangeFilter.vue'
import { hasPartialStock, highestPrice, variantCount, type ListQuery, type Product, type ProductPage } from './model'

const { query, result, loading, error, writingId, feedback, href, selectedIds, batchBusy, loadSortProducts, saveSortOrder } = defineProps<{
  query: ListQuery
  result?: ProductPage
  loading: boolean
  error?: string
  writingId?: string
  feedback?: { id: string; message: string }
  href: (route: 'new' | 'edit' | 'preview', id?: string) => string
  selectedIds: ReadonlySet<string>
  batchBusy: boolean
  loadSortProducts?: () => Promise<Product[]>
  saveSortOrder?: (productIds: string[]) => Promise<void>
}>()

const emit = defineEmits<{
  change: [patch: Partial<ListQuery>]
  reset: []
  retry: []
  publication: [product: Product]
  'toggle-selection': [id: string, checked: boolean]
  'toggle-page-selection': [checked: boolean]
  'clear-selection': []
  'batch-publication': [published: boolean]
  'unpublish-out-of-stock': []
}>()

const statuses = [
  { id: 'all', label: '全部' },
  { id: 'published', label: '已上架' },
  { id: 'unpublished', label: '未上架' },
] as const

const inventory = [
  { id: 'all', label: '全部库存' },
  { id: 'inStock', label: '有货' },
  { id: 'outOfStock', label: '缺货' },
] as const

const sorts = [
  { id: 'newest', label: '最近更新' },
  { id: 'displayOrder', label: '店铺展示顺序' },
  { id: 'oldest', label: '最早更新' },
  { id: 'productNoAsc', label: '商品编号升序' },
  { id: 'productNoDesc', label: '商品编号降序' },
  { id: 'nameAsc', label: '商品名正序' },
  { id: 'nameDesc', label: '商品名倒序' },
  { id: 'priceAsc', label: '最低售价从低到高' },
  { id: 'priceDesc', label: '最高售价从高到低' },
  { id: 'stockAsc', label: '库存从少到多' },
  { id: 'stockDesc', label: '库存从多到少' },
] as const

const money = new Intl.NumberFormat('zh-CN', {
  style: 'currency',
  currency: 'CNY',
  minimumFractionDigits: 2,
})
const quantity = new Intl.NumberFormat('zh-CN')
const localTime = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
})

const searchField = useTemplateRef<HTMLInputElement>('searchField')
const panel = useTemplateRef<HTMLElement>('panel')
const pageSelection = useTemplateRef<HTMLInputElement>('pageSelection')
const searchText = shallowRef(query.keyword)
let lastSubmittedKeyword: string | undefined

const pageCount = computed(() => Math.max(1, Math.ceil((result?.total ?? 0) / query.pageSize)))
const hasActiveFilters = computed(() => Boolean(query.keyword)
  || query.status !== 'all' || query.inventory !== 'all' || query.sort !== 'newest'
  || query.minPriceCents !== undefined || query.maxPriceCents !== undefined
  || query.page !== 1 || query.pageSize !== 20)
const selectedProducts = computed(() => (result?.items ?? []).filter(product => selectedIds.has(product.id)))
const allSelected = computed(() => selectedProducts.value.length > 0 && selectedProducts.value.length === result?.items.length)
const canPublish = computed(() => selectedProducts.value.some(product => !product.published))
const canUnpublish = computed(() => selectedProducts.value.some(product => product.published))
const selectionLocked = computed(() => loading || Boolean(error || writingId) || batchBusy)

async function clearSelection() {
  emit('clear-selection')
  await nextTick()
  pageSelection.value?.focus()
}

// 批量操作结束后若原焦点丢失，自动恢复至保留勾选的失败项复选框或表头全选框，保障键盘可访问性
watch(() => batchBusy, async busy => {
  if (busy) return
  await nextTick()
  if (document.activeElement !== document.body) return
  const retained = panel.value?.querySelector<HTMLInputElement>('.selected-row input[type="checkbox"]:enabled')
  const nextControl = retained ?? pageSelection.value ?? panel.value
  nextControl?.focus()
})

// 浏览器前进/后退或重置筛选时同步外部 URL 关键词，但忽略本组件刚刚主动提交的值以免打断输入法组合
watch(() => query.keyword, keyword => {
  if (keyword !== lastSubmittedKeyword) searchText.value = keyword
  lastSubmittedKeyword = undefined
})

// 搜索框输入 240ms 防抖自动触发查询
watch(searchText, (_keyword, _previous, onCleanup) => {
  if (searchText.value.trim() === query.keyword) return
  const timer = window.setTimeout(applySearch, 240)
  onCleanup(() => window.clearTimeout(timer))
})

/** 变更任一筛选或排序条件时，同步带上当前未提交的搜索词并将页码重置回第 1 页 */
function changeFilters(patch: Partial<ListQuery>) {
  const keyword = searchText.value.trim()
  if (keyword !== query.keyword) lastSubmittedKeyword = keyword
  emit('change', { keyword, ...patch, page: 1 })
}

function applySearch() {
  if (searchText.value.trim() !== query.keyword) changeFilters({})
}

function clearSearch() {
  searchText.value = ''
  applySearch()
  searchField.value?.focus()
}

function resetFilters() {
  searchText.value = ''
  lastSubmittedKeyword = undefined
  emit('reset')
}

function setInventory(event: Event) {
  changeFilters({ inventory: (event.target as HTMLSelectElement).value as ListQuery['inventory'] })
}

function setSort(event: Event) {
  changeFilters({ sort: (event.target as HTMLSelectElement).value as ListQuery['sort'] })
}

function sortDirection(field: 'name' | 'price' | 'stock' | 'productNo') {
  if (query.sort === `${field}Asc`) return 'ascending' as const
  if (query.sort === `${field}Desc`) return 'descending' as const
  return undefined
}

function toggleSort(field: 'name' | 'price' | 'stock' | 'productNo') {
  changeFilters({ sort: query.sort === `${field}Asc` ? `${field}Desc` : `${field}Asc` })
}

function setPriceRange(minPriceCents?: number, maxPriceCents?: number) {
  changeFilters({ minPriceCents, maxPriceCents })
}

function setPageSize(event: Event) {
  changeFilters({ pageSize: (event.target as HTMLSelectElement).value === '50' ? 50 : 20 })
  focusList()
}

function changePage(page: number) {
  if (searchText.value.trim() !== query.keyword) {
    applySearch()
  } else {
    emit('change', { page })
  }
  focusList()
}

function focusList() {
  panel.value?.scrollIntoView({ block: 'start' })
  panel.value?.focus({ preventScroll: true })
}

const sortDialog = useTemplateRef<HTMLDialogElement>('sortDialog')
const sortItems = shallowRef<Product[]>([])
const sortLoading = shallowRef(false)
const sortSaving = shallowRef(false)
const sortError = shallowRef('')

async function openSortModal() {
  if (!loadSortProducts) return
  sortError.value = ''
  sortLoading.value = true
  sortItems.value = []
  sortDialog.value?.showModal()
  try {
    sortItems.value = await loadSortProducts()
  } catch (cause) {
    sortError.value = cause instanceof Error ? cause.message : '加载商品列表失败，请重试。'
  } finally {
    sortLoading.value = false
  }
}

function moveSortItem(index: number, delta: number) {
  const target = index + delta
  if (target < 0 || target >= sortItems.value.length) return
  const next = [...sortItems.value]
  const [moved] = next.splice(index, 1)
  next.splice(target, 0, moved)
  sortItems.value = next
}

function pinSortTop(index: number) {
  if (index <= 0 || index >= sortItems.value.length) return
  const next = [...sortItems.value]
  const [moved] = next.splice(index, 1)
  next.unshift(moved)
  sortItems.value = next
}

async function submitSortOrder() {
  if (!saveSortOrder || sortSaving.value || !sortItems.value.length) return
  sortSaving.value = true
  sortError.value = ''
  try {
    await saveSortOrder(sortItems.value.map(item => item.id))
    sortDialog.value?.close()
  } catch (cause) {
    sortError.value = cause instanceof Error ? cause.message : '保存排序失败，请重试。'
  } finally {
    sortSaving.value = false
  }
}
</script>

<template>
  <header class="list-heading">
    <h1>商品列表</h1>
    <div class="list-heading-actions">
      <button
        v-if="loadSortProducts && saveSortOrder"
        type="button"
        class="button secondary"
        :disabled="selectionLocked"
        @click="openSortModal"
      >调整店铺排序</button>
      <button
        type="button"
        class="button secondary"
        :disabled="selectionLocked"
        @click="emit('unpublish-out-of-stock')"
      >缺货下架</button>
      <a class="button primary" :href="href('new')"><span class="add-sign" aria-hidden="true">＋</span>新增商品</a>
    </div>
  </header>

  <section ref="panel" tabindex="-1" class="catalog" aria-label="商品列表和筛选">
    <div class="status-filters" role="group" aria-label="上架状态">
      <button
        v-for="status in statuses"
        :key="status.id"
        class="status-filter"
        type="button"
        :aria-pressed="query.status === status.id"
        @click="changeFilters({ status: status.id })"
      >
        <span>{{ status.label }}</span>
        <span class="status-total">{{ result ? quantity.format(result.counts[status.id]) : '–' }}</span>
      </button>
    </div>

    <div class="filters">
      <form class="search" role="search" @submit.prevent="applySearch">
        <span class="search-icon" aria-hidden="true"></span>
        <input
          ref="searchField"
          v-model="searchText"
          class="search-input"
          type="search"
          aria-label="搜索商品名称或编号"
          placeholder="搜索商品名称或编号"
        />
        <button v-if="searchText" type="button" class="clear-button" aria-label="清除搜索" @click="clearSearch">×</button>
      </form>

      <label class="select-field">
        <span class="select-label">库存</span>
        <select :value="query.inventory" @change="setInventory">
          <option v-for="option in inventory" :key="option.id" :value="option.id">{{ option.label }}</option>
        </select>
      </label>

      <label class="select-field">
        <span class="select-label">排序</span>
        <select :value="query.sort" @change="setSort">
          <option v-for="option in sorts" :key="option.id" :value="option.id">{{ option.label }}</option>
        </select>
      </label>

      <PriceRangeFilter :min="query.minPriceCents" :max="query.maxPriceCents" @apply="setPriceRange" />
      <button class="button ghost filter-reset" type="button" :disabled="!hasActiveFilters && !searchText" @click="resetFilters">重置筛选</button>
    </div>

    <div v-if="selectedProducts.length" class="batch-toolbar" role="group" aria-label="批量操作">
      <span class="selection-summary" role="status">已选 <strong>{{ quantity.format(selectedProducts.length) }}</strong> 件</span>
      <div class="batch-actions">
        <button type="button" class="button primary" :disabled="selectionLocked || !canPublish" @click="emit('batch-publication', true)">批量上架</button>
        <button type="button" class="button secondary" :disabled="selectionLocked || !canUnpublish" @click="emit('batch-publication', false)">批量下架</button>
        <button type="button" class="button ghost" :disabled="selectionLocked" @click="clearSelection">取消选择</button>
      </div>
    </div>

    <div class="catalog-results" :aria-busy="loading || batchBusy">
      <div v-if="loading && !result" class="list-loading" role="status">
        <span class="loading-line" aria-hidden="true"></span>
        <p>正在加载商品列表…</p>
      </div>

      <div v-else-if="error" class="list-message" role="alert">
        <strong>商品列表加载失败</strong>
        <p>{{ error }}</p>
        <button type="button" class="button secondary" @click="emit('retry')">重试</button>
      </div>

      <table v-else-if="result?.items.length" class="product-table" role="table" aria-label="店铺商品">
        <colgroup>
          <col class="selection-column" />
          <col class="product-column" />
          <col class="number-column" />
          <col class="price-column" />
          <col class="variant-column" />
          <col class="stock-column" />
          <col class="publication-column" />
          <col class="updated-column" />
          <col class="actions-column" />
        </colgroup>
        <thead class="product-columns" role="rowgroup">
          <tr role="row">
            <th scope="col" role="columnheader" class="selection-cell">
              <label class="selection-control" title="全选本页">
                <input
                  ref="pageSelection"
                  type="checkbox"
                  :checked="allSelected"
                  :indeterminate.prop="!allSelected && selectedProducts.length > 0"
                  :disabled="selectionLocked"
                  @change="emit('toggle-page-selection', ($event.target as HTMLInputElement).checked)"
                />
                <span class="page-selection-label">全选本页</span>
              </label>
            </th>
            <th scope="col" role="columnheader" :aria-sort="sortDirection('name')">
              <button type="button" class="column-sort" @click="toggleSort('name')">商品<span class="sort-icon" aria-hidden="true"></span></button>
            </th>
            <th scope="col" role="columnheader" class="numeric" :aria-sort="sortDirection('productNo')">
              <button type="button" class="column-sort" @click="toggleSort('productNo')">商品编号<span class="sort-icon" aria-hidden="true"></span></button>
            </th>
            <th scope="col" role="columnheader" class="numeric" :aria-sort="sortDirection('price')">
              <button type="button" class="column-sort" title="升序按最低售价，降序按最高售价" @click="toggleSort('price')">售价<span class="sort-icon" aria-hidden="true"></span></button>
            </th>
            <th scope="col" role="columnheader">款式</th>
            <th scope="col" role="columnheader" class="stock-column-heading" :aria-sort="sortDirection('stock')">
              <span class="stock-level"><span><button type="button" class="column-sort" @click="toggleSort('stock')">库存<span class="sort-icon" aria-hidden="true"></span></button></span></span>
            </th>
            <th scope="col" role="columnheader">上架状态</th>
            <th scope="col" role="columnheader">更新时间</th>
            <th scope="col" role="columnheader" class="actions-column-heading">操作</th>
          </tr>
        </thead>

        <tbody class="product-rows" role="rowgroup">
          <tr v-for="product in result.items" :key="product.id" role="row" :class="{ 'selected-row': selectedIds.has(product.id) }">
            <td class="selection-cell" role="cell">
              <label class="selection-control">
                <input
                  type="checkbox"
                  :aria-label="`勾选 ${product.name}`"
                  :checked="selectedIds.has(product.id)"
                  :disabled="selectionLocked"
                  @change="emit('toggle-selection', product.id, ($event.target as HTMLInputElement).checked)"
                />
              </label>
            </td>
            <th class="product-cell" scope="row" role="rowheader">
              <div class="product-identity">
                <span class="product-cover" aria-hidden="true"><ProductImage :src="product.imageUrl" loading="lazy" /></span>
                <a class="product-name" :href="href('edit', product.id)">{{ product.name }}</a>
              </div>
            </th>

            <td class="number-cell numeric" role="cell">
              <span class="mobile-label" aria-hidden="true">商品编号</span>
              <span class="product-number">{{ product.productNo ?? '—' }}</span>
            </td>

            <td class="price-cell numeric" role="cell">
              <span class="mobile-label" aria-hidden="true">售价</span>
              <strong class="price-range"><span>{{ money.format(product.priceCents / 100) }}</span>
                <span v-if="highestPrice(product) !== product.priceCents">– {{ money.format(highestPrice(product) / 100) }}</span>
              </strong>
            </td>

            <td class="variant-cell" role="cell">
              <span class="mobile-label" aria-hidden="true">款式</span>
              <a v-if="variantCount(product)" class="variant-link" :href="href('edit', product.id)" :aria-label="`编辑 ${product.name} 的款式`">
                {{ quantity.format(variantCount(product)) }} 款
              </a>
              <span v-else class="single-variant">单款</span>
            </td>

            <td class="stock-cell numeric" role="cell">
              <span class="mobile-label" aria-hidden="true">库存</span>
              <span class="stock-level">
                <span class="stock-quantity"><span class="stock-number">{{ quantity.format(product.stock) }}</span> <small>件</small></span>
                <span v-if="product.stock === 0" class="stock-badge">缺货</span>
                <span v-else-if="hasPartialStock(product)" class="stock-badge">部分缺货</span>
              </span>
            </td>

            <td class="publication-cell" role="cell">
              <span class="publication-badge" :class="{ published: product.published }">{{ product.published ? '已上架' : '未上架' }}</span>
            </td>

            <td class="updated-cell" role="cell">
              <span class="mobile-label" aria-hidden="true">更新于</span>
              <time :datetime="product.updatedAt">{{ localTime.format(new Date(product.updatedAt)) }}</time>
            </td>

            <td class="actions-cell" role="cell">
              <div class="row-actions">
                <a class="row-action edit-action" :href="href('edit', product.id)" :aria-label="`编辑 ${product.name}`">编辑</a>
                <button
                  class="row-action publication-action"
                  type="button"
                  :disabled="selectionLocked"
                  :aria-busy="writingId === product.id"
                  :aria-label="`${product.published ? '下架' : '上架'} ${product.name}`"
                  @click="emit('publication', product)"
                >{{ writingId === product.id ? '处理中…' : product.published ? '下架' : '上架' }}</button>
                <a class="row-action" :href="href('preview', product.id)" :aria-label="`预览 ${product.name}`">预览</a>
              </div>
              <div v-if="feedback?.id === product.id" class="row-feedback" role="alert">
                <span>{{ feedback.message }}</span>
                <button type="button" class="row-action" :disabled="selectionLocked" @click="emit('publication', product)">重试</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-else-if="result?.shopTotal === 0" class="list-message">
        <strong>店铺还没有商品</strong>
        <p>新增商品后，可以先保存并预览，再决定是否上架。</p>
        <a class="button secondary" :href="href('new')">新增商品</a>
      </div>

      <div v-else-if="result" class="list-message">
        <strong>没有找到符合条件的商品</strong>
        <p>可修改关键词或筛选条件后再试。</p>
        <button type="button" class="button secondary" @click="resetFilters">重置筛选</button>
      </div>
    </div>

    <footer v-if="result && !error" class="list-footer">
      <p class="result-total" aria-live="polite">共 <strong>{{ quantity.format(result.total) }}</strong> 件</p>
      <label class="select-field page-size">
        <select :value="query.pageSize" aria-label="每页条数" :disabled="loading" @change="setPageSize">
          <option :value="20">每页 20 条</option>
          <option :value="50">每页 50 条</option>
        </select>
      </label>
      <nav class="pager" aria-label="商品列表分页">
        <button class="button secondary" type="button" :disabled="loading || result.page <= 1" @click="changePage(result.page - 1)">上一页</button>
        <span class="page-number" aria-live="polite">第 <strong>{{ result.page }}</strong> / {{ pageCount }} 页</span>
        <button class="button secondary" type="button" :disabled="loading || result.page >= pageCount" @click="changePage(result.page + 1)">下一页</button>
      </nav>
    </footer>
  </section>

  <dialog ref="sortDialog" class="sort-dialog" aria-labelledby="sort-dialog-title" @cancel="sortSaving && $event.preventDefault()">
    <div class="sort-dialog-head">
      <div>
        <h2 id="sort-dialog-title">调整 C 端店铺商品顺序</h2>
        <p class="sort-dialog-sub">排序从上到下对应 C 端店铺首页展示顺序，保存后立即生效。</p>
      </div>
      <button type="button" class="button secondary sort-close" :disabled="sortSaving" @click="sortDialog?.close()">关闭</button>
    </div>

    <p v-if="sortError" class="sort-error" role="alert">{{ sortError }}</p>
    <p v-if="sortLoading" class="sort-loading" role="status">正在读取当前店铺排序…</p>
    <p v-else-if="!sortItems.length && !sortError" class="sort-loading">暂无可排序的商品</p>

    <ol v-else class="sort-list">
      <li v-for="(item, index) in sortItems" :key="item.id" class="sort-row">
        <span class="sort-rank">{{ index + 1 }}</span>
        <div class="sort-info">
          <strong class="sort-name">{{ item.name }}</strong>
          <span class="sort-meta">
            {{ money.format(item.priceCents / 100) }} ·
            <span :class="item.published ? 'sort-live' : 'sort-draft'">{{ item.published ? '已上架' : '未上架' }}</span>
            <span v-if="item.stock <= 0" class="sort-oos"> · 缺货</span>
          </span>
        </div>
        <div class="sort-controls">
          <button type="button" class="sort-btn" :disabled="sortSaving || index === 0" @click="pinSortTop(index)">置顶</button>
          <button type="button" class="sort-btn" :disabled="sortSaving || index === 0" aria-label="上移" @click="moveSortItem(index, -1)">↑</button>
          <button type="button" class="sort-btn" :disabled="sortSaving || index === sortItems.length - 1" aria-label="下移" @click="moveSortItem(index, 1)">↓</button>
        </div>
      </li>
    </ol>

    <div class="sort-dialog-actions">
      <button type="button" class="button secondary" :disabled="sortSaving" @click="sortDialog?.close()">取消</button>
      <button type="button" class="button primary" :disabled="sortSaving || sortLoading || !sortItems.length" @click="submitSortOrder">
        {{ sortSaving ? '正在保存…' : '保存排序' }}
      </button>
    </div>
  </dialog>
</template>

<style scoped>
.list-heading-actions {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  margin-inline-start: auto;
}

.add-sign { font-size: 1rem; line-height: 1; }

.sort-dialog {
  width: min(640px, calc(100% - 24px));
  max-height: min(85vh, 720px);
  padding: 20px;
  border: 1px solid var(--line);
  border-radius: 14px;
  background: var(--surface);
  color: var(--ink);
}
.sort-dialog::backdrop { background: #12254580; }
.sort-dialog-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; margin-bottom: 12px; }
.sort-dialog-head h2 { margin: 0; font-size: 1.15rem; }
.sort-dialog-sub { margin: 4px 0 0; font-size: .85rem; color: var(--muted); }
.sort-close { min-height: 36px; padding-inline: 12px; }
.sort-error { margin: 0 0 10px; color: #b42318; font-size: .88rem; }
.sort-loading { margin: 20px 0; text-align: center; color: var(--muted); }
.sort-list {
  list-style: none;
  margin: 0;
  padding: 0;
  max-height: 52vh;
  overflow-y: auto;
  display: grid;
  gap: 8px;
}
.sort-row {
  display: grid;
  grid-template-columns: 28px minmax(0, 1fr) auto;
  align-items: center;
  gap: 10px;
  padding: 10px 12px;
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  background: #fafcff;
}
.sort-rank {
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 999px;
  background: #e8f0fe;
  color: #1e40af;
  font-size: .82rem;
  font-weight: 700;
}
.sort-info { display: grid; gap: 3px; min-width: 0; }
.sort-name { font-size: .92rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sort-meta { font-size: .8rem; color: var(--muted); }
.sort-live { color: #15803d; font-weight: 600; }
.sort-draft { color: #64748b; }
.sort-oos { color: #b45309; }
.sort-controls { display: flex; align-items: center; gap: 5px; }
.sort-btn {
  min-height: 32px;
  padding: 0 9px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  background: #fff;
  color: #1e293b;
  font: inherit;
  font-size: .82rem;
  font-weight: 600;
  cursor: pointer;
}
.sort-btn:hover:not(:disabled) { border-color: var(--blue); color: var(--blue); background: #eff6ff; }
.sort-btn:disabled { opacity: .4; cursor: default; }
.sort-dialog-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 14px; padding-top: 12px; border-top: 1px solid var(--line); }

.catalog {
  --stock-badge-slot: 3.7rem;
  --stock-gap: .375rem;
}

.filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 13px 20px;
}

.search {
  display: flex;
  flex: 0 1 292px;
  align-items: center;
  gap: 10px;
  height: 40px;
  padding: 0 10px 0 12px;
  border: 1px solid #d2ddeb;
  border-radius: 8px;
  background: #fcfdff;
}

.search:focus-within { border-color: var(--blue); box-shadow: 0 0 0 2px #2857bb28; }

.search-input {
  flex: 1;
  width: 100%;
  min-width: 0;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--ink);
  font-size: .875rem;
}

.search-input:focus-visible { outline: none; }
.search-input::placeholder { color: var(--muted); opacity: 1; }
.search-input::-webkit-search-cancel-button { appearance: none; }

.search-icon {
  position: relative;
  width: 13px;
  height: 13px;
  flex: 0 0 13px;
  border: 1.5px solid var(--muted);
  border-radius: 50%;
}

.search-icon::after {
  position: absolute;
  right: -5px;
  bottom: -2px;
  width: 6px;
  border-bottom: 1.5px solid var(--muted);
  transform: rotate(47deg);
  content: '';
}

.clear-button {
  width: 26px;
  height: 27px;
  flex: 0 0 26px;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: #f0f4f9;
  color: var(--ink);
  font-size: 1.06rem;
  line-height: 1;
}

.select-field {
  position: relative;
  display: inline-flex;
  align-items: center;
  min-height: 40px;
  border: 1px solid #d2ddeb;
  border-radius: 8px;
  background: var(--surface);
  font-size: .875rem;
  white-space: nowrap;
}

.select-field::after {
  position: absolute;
  top: 50%;
  right: 12px;
  width: 6px;
  height: 6px;
  border-right: 1.5px solid var(--muted);
  border-bottom: 1.5px solid var(--muted);
  transform: translateY(-70%) rotate(45deg);
  pointer-events: none;
  content: '';
}

.select-label { padding-left: 11px; color: var(--muted); }

.select-field select {
  min-height: 38px;
  max-width: 100%;
  padding: 0 28px 0 7px;
  border: 0;
  border-radius: inherit;
  appearance: none;
  background: transparent;
  color: var(--ink);
  font-weight: 600;
  cursor: pointer;
}

.filter-reset { white-space: nowrap; }
.catalog-results { min-width: 0; border-top: 1px solid var(--line); }

.batch-toolbar {
  position: sticky;
  z-index: 2;
  top: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 9px 20px;
  border-top: 1px solid #dbe6fb;
  background: #eef4ff;
}

.selection-summary { color: var(--blue-deep); font-size: .875rem; white-space: nowrap; }
.selection-summary strong { font-variant-numeric: tabular-nums; }
.batch-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 5px; }
.batch-actions .button { min-height: 36px; padding: 5px 9px; white-space: nowrap; }

.product-table {
  width: 100%;
  border-collapse: collapse;
  table-layout: fixed;
  text-align: left;
  font-size: .875rem;
}

.product-table :is(th, td) { padding: 12px clamp(10px, 1.15vw, 17px); vertical-align: middle; }
.product-columns { background: #f6f8fc; color: #465b77; }
.product-table .product-columns th { height: 44px; padding-block: 5px; font-weight: 600; white-space: nowrap; }
.selection-column { width: 3.25rem; }
.number-column { width: 6.5rem; }
.price-column { width: clamp(10rem, 14.3cqi, 12.75rem); }
.variant-column { width: 4.75rem; }
.stock-column { width: clamp(12.1rem, 15cqi, 14rem); }
.publication-column { width: clamp(6.5rem, 9cqi, 8rem); }
.updated-column { width: clamp(8.5rem, 12.6cqi, 10.5rem); }
.actions-column { width: clamp(9.25rem, 13.8cqi, 10.25rem); }
.product-table .selection-cell { padding-inline: 14px 0; }
.product-table :is(.actions-column-heading, .actions-cell) { padding-inline: 10px 14px; }
.column-sort {
  display: inline-flex; align-items: center; gap: 6px; padding: 3px 0;
  border: 0; background: none; color: inherit; font: inherit;
}
.column-sort:hover, th[aria-sort] .column-sort { color: var(--blue); }
.sort-icon { display: grid; gap: 2px; justify-items: center; }
.sort-icon::before, .sort-icon::after { content: ''; border: 3.5px solid transparent; opacity: .47; }
.sort-icon::before { border-top: 0; border-bottom-color: currentColor; }
.sort-icon::after { border-bottom: 0; border-top-color: currentColor; }
th[aria-sort='ascending'] .sort-icon::before, th[aria-sort='descending'] .sort-icon::after { opacity: 1; }
.selection-control { display: inline-flex; align-items: center; justify-content: center; gap: 7px; min-width: 32px; min-height: 32px; cursor: pointer; }
.selection-control:has(:disabled) { cursor: not-allowed; }
.selection-control input { width: 17px; height: 17px; margin: 0; accent-color: var(--blue); cursor: inherit; }
.batch-toolbar + .catalog-results .selection-control input { scroll-margin-top: 104px; }
.page-selection-label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
.product-rows tr { border-top: 1px solid #e7edf5; }
.product-rows tr:hover { background: #f8faff; }
.product-rows .selected-row { background: #f1f6ff; }
.product-rows .selected-row:hover { background: #ebf2ff; }

.product-identity { display: flex; align-items: center; gap: 12px; min-width: 0; }
.product-name { color: var(--ink); font-size: .9375rem; font-weight: 600; line-height: 1.45; text-decoration: none; overflow-wrap: anywhere; }
.product-name:hover { color: var(--blue); text-decoration: underline; text-underline-offset: 3px; }

.product-cover {
  display: block;
  width: 42px;
  height: 42px;
  flex: 0 0 42px;
  overflow: hidden;
  border: 1px solid #e3eaf4;
  border-radius: 8px;
  background: #f2f5fa;
}

.product-cover :deep(.product-image-fallback) { place-items: center; }

.product-cover :deep(.product-image-fallback::before) {
  width: 15px;
  height: 12px;
  border: 1.5px solid #8295b1;
  border-radius: 3px;
  background: linear-gradient(135deg, transparent 53%, #a7b8cf 54%, #a7b8cf 73%, transparent 74%);
  content: '';
}

.numeric,
.updated-cell time { font-variant-numeric: tabular-nums; }
.numeric { text-align: right; }
.stock-quantity { white-space: nowrap; }
.price-cell strong,
.product-number,
.stock-number,
.updated-cell time,
.page-number { font-family: var(--font-numeric, inherit); }
.price-cell strong { font-size: .9375rem; font-weight: 650; }
.price-range { display: flex; justify-content: flex-end; flex-wrap: wrap; column-gap: .35rem; line-height: 1.35; }
.price-range span, .variant-cell { white-space: nowrap; }
.variant-link { color: var(--blue-deep); font-weight: 600; }
.variant-link:hover { text-decoration: underline; text-underline-offset: 3px; }
.single-variant { color: var(--muted); }
.stock-level {
  display: grid;
  grid-template-columns: minmax(max-content, 1fr) var(--stock-badge-slot);
  align-items: center;
  column-gap: var(--stock-gap);
  text-align: right;
}
.stock-quantity { display: inline-grid; grid-template-columns: auto .875rem; justify-content: end; align-items: baseline; gap: 3px; }
.stock-number { font-size: .9375rem; font-weight: 600; }
.stock-quantity small { color: var(--muted); font-size: .75rem; text-align: center; }
.stock-badge {
  grid-column: 2;
  justify-self: start;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 3px 6px;
  border-radius: 5px;
  color: #89500e;
  background: #fff3df;
  font-size: .75rem;
  font-weight: 600;
  line-height: 1.25;
  white-space: nowrap;
}
.updated-cell { color: var(--muted); }
.updated-cell time { white-space: nowrap; }
.mobile-label { display: none; }

.publication-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 8px;
  border-radius: 6px;
  background: #edf1f7;
  color: #506582;
  font-size: .8125rem;
  font-weight: 600;
  white-space: nowrap;
}

.publication-badge::before { width: 6px; height: 6px; border-radius: 50%; background: currentColor; content: ''; }
.publication-badge.published { background: #e8f5ee; color: var(--success); }
.actions-column-heading { text-align: right; }
.row-actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 3px; }

.row-action {
  display: inline-grid;
  place-items: center;
  min-height: 34px;
  padding: 0 7px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  font-size: .875rem;
  font-weight: 550;
  white-space: nowrap;
  text-decoration: none;
}

.row-action:hover:not(:disabled) { background: #edf3fd; color: var(--blue); }
.row-action:disabled { opacity: .65; }
.edit-action { color: var(--blue); }
.publication-action { color: var(--ink); }
.row-feedback { color: var(--danger); font-size: .8rem; overflow-wrap: anywhere; }
.row-feedback .row-action { color: var(--blue); }

.list-message,
.list-loading {
  display: grid;
  justify-items: center;
  gap: 10px;
  min-height: 210px;
  padding: 36px 16px;
  align-content: center;
  text-align: center;
}

.list-message p,
.list-loading p { margin: 0; color: var(--muted); font-size: .875rem; }

.loading-line {
  width: 94px;
  height: 4px;
  border-radius: 5px;
  background: linear-gradient(90deg, #d6e3fb 25%, var(--blue), #d6e3fb 75%);
}

.list-footer {
  display: flex;
  align-items: center;
  gap: 13px;
  flex-wrap: wrap;
  padding: 13px 20px;
  border-top: 1px solid var(--line);
  color: var(--muted);
  font-size: .875rem;
  font-variant-numeric: tabular-nums;
}

.result-total { margin: 0; }
.result-total strong,
.page-number strong { color: var(--ink); }
.page-size { margin-left: auto; min-height: 35px; }
.page-size select { min-height: 33px; padding-left: 10px; }
.pager { display: flex; align-items: center; gap: 8px; }
.pager .button { min-height: 35px; padding: 0 9px; font-size: .875rem; }
.page-number { min-width: 4.7rem; text-align: center; white-space: nowrap; }

@container catalog (max-width: 1100px) {
  .product-table,
  .product-rows,
  .product-columns { display: block; }

  .product-table colgroup { display: none; }
  .product-columns tr { display: block; padding: 4px clamp(12px, 2.2vw, 20px); }
  .product-table .product-columns .selection-cell { display: inline-block; height: auto; padding: 0; }
  .product-columns .selection-control { min-height: 36px; }
  .page-selection-label { position: static; width: auto; height: auto; overflow: visible; clip-path: none; }

  .product-table .product-columns th:not(.selection-cell) {
    position: absolute;
    width: 1px;
    height: 1px;
    padding: 0;
    overflow: hidden;
    clip-path: inset(50%);
    white-space: nowrap;
  }
  .column-sort { display: none; }

  .product-rows tr {
    display: grid;
    grid-template-columns: 27px minmax(0, 1fr) minmax(10.5rem, 1fr);
    align-items: center;
    gap: 8px;
    padding: 12px clamp(12px, 2.2vw, 20px);
  }

  .product-table :is(th, td) { width: auto; min-width: 0; padding: 0; }
  .product-table :is(.selection-cell, .actions-cell) { padding: 0; }
  .product-rows .selection-cell { grid-row: 1; grid-column: 1; }
  .product-rows .selection-control { min-width: 27px; min-height: 36px; justify-content: flex-start; }
  .product-table .product-cell { grid-row: 1; grid-column: 2 / -1; padding-right: 80px; }
  .publication-cell { grid-row: 1; grid-column: 3; justify-self: end; }
  .product-identity { gap: 9px; }
  .price-cell { grid-row: 2; grid-column: 1 / 3; text-align: left; }
  .price-range { justify-content: flex-start; }
  .stock-cell { grid-row: 2; grid-column: 3; text-align: right; }
  .stock-level { display: inline-grid; }
  .variant-cell { grid-row: 3; grid-column: 1 / 3; }
  .updated-cell { grid-row: 3; grid-column: 3; text-align: right; }
  .number-cell { grid-row: 4; grid-column: 1 / -1; text-align: left; }
  .actions-cell { grid-column: 1 / -1; }
  .mobile-label { display: inline; margin-right: 5px; color: var(--muted); font-size: .8rem; }
  .row-actions { justify-content: flex-start; gap: 8px; }
  .row-action { min-height: 36px; padding-inline: 9px; }
}

@container catalog (max-width: 570px) {
  .filters,
  .batch-toolbar,
  .list-footer { padding-inline: 12px; }
  .search { flex-basis: 100%; }
  .select-field { min-width: 0; }
  .price-cell .mobile-label, .stock-cell .mobile-label { display: block; margin-right: 0; }
  .stock-cell .mobile-label { margin-inline-end: calc(var(--stock-badge-slot) + var(--stock-gap)); }
  .pager { flex-basis: 100%; justify-content: space-between; }
}

@container catalog (max-width: 340px) {
  .product-rows tr { column-gap: 6px; }
  .product-cover { width: 35px; height: 35px; flex-basis: 35px; }
  .product-identity { gap: 6px; }
  .price-cell strong, .stock-number { font-size: .875rem; }
  .updated-cell .mobile-label { display: none; }
}
</style>
