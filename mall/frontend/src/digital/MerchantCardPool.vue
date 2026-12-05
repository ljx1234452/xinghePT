<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, watch } from 'vue'
import { copyText } from '../copy-text'
import type { MerchantSession } from '../product-api'
import {
  merchant,
  message,
  type CardProduct,
  type LocalCard,
  type LocalCardBatchDeleteResult,
  type LocalCardPage,
  type LocalCardPageCounts,
  type LocalCardSecret,
} from './api'

const SHARED_VARIANT = '__shared__'

const props = defineProps<{ session: MerchantSession }>()
const products = shallowRef<CardProduct[]>([])
const variants = shallowRef<NonNullable<CardProduct['variants']>>([])
const cards = shallowRef<LocalCard[]>([])
const truncated = shallowRef(false)
const counts = shallowRef<LocalCardPageCounts>({ available: 0, reserved: 0, sold: 0, scope: 'page' })

const productId = shallowRef('')
const variantId = shallowRef('')
const text = shallowRef('')

const filterVariantId = shallowRef('')
const filterStatus = shallowRef('')
const searchInput = shallowRef('')
const activeQuery = shallowRef('')

const selectedIds = shallowRef<Set<string>>(new Set())
const revealedSecrets = shallowRef<Map<string, string>>(new Map())
const loadingSecrets = shallowRef<Set<string>>(new Set())

const busy = shallowRef(false)
const error = shallowRef('')
const feedback = shallowRef('')

let requestGen = 0
let listController: AbortController | null = null
const secretControllers = new Map<string, AbortController>()
const rowGens = new Map<string, number>()

const availableIds = computed(() => cards.value.filter(item => item.status === 'available').map(item => item.id))
const selectedAvailableIds = computed(() => {
  const allowed = new Set(availableIds.value)
  return [...selectedIds.value].filter(id => allowed.has(id))
})
const allAvailableSelected = computed(() =>
  availableIds.value.length > 0 && selectedAvailableIds.value.length === availableIds.value.length,
)

function bumpRowGen(id: string) {
  const next = (rowGens.get(id) ?? 0) + 1
  rowGens.set(id, next)
  return next
}

function abortRowSecret(id: string) {
  const controller = secretControllers.get(id)
  if (controller) {
    controller.abort()
    secretControllers.delete(id)
  }
}

function clearSecretsAndAbort() {
  requestGen += 1
  if (listController) {
    listController.abort()
    listController = null
  }
  for (const controller of secretControllers.values()) {
    controller.abort()
  }
  secretControllers.clear()
  rowGens.clear()
  if (revealedSecrets.value.size > 0) revealedSecrets.value = new Map()
  if (loadingSecrets.value.size > 0) loadingSecrets.value = new Set()
}

function statusLabel(status: string) {
  if (status === 'available') return '可用'
  if (status === 'reserved') return '已预占'
  if (status === 'sold') return '已售'
  return '未知状态'
}

function statusClass(status: string) {
  if (status === 'available') return 'card-status-available'
  if (status === 'reserved') return 'card-status-reserved'
  if (status === 'sold') return 'card-status-sold'
  return 'card-status-unknown'
}

function variantLabel(id: string | null) {
  if (!id) return '商品通用'
  return variants.value.find(variant => variant.id === id)?.name ?? '已删除规格'
}

function formatTime(value: string | null) {
  if (!value) return ''
  return new Date(value).toLocaleString()
}

function isAbortError(cause: unknown) {
  return cause instanceof DOMException && cause.name === 'AbortError'
    || (cause instanceof Error && cause.name === 'AbortError')
}

async function loadProducts() {
  const tenant = props.session.tenantId
  try {
    const list = (await merchant<CardProduct[]>(props.session, 'products'))
      .filter(value => value.productType === 'digital')
    if (tenant !== props.session.tenantId) return
    products.value = list
  } catch (cause) {
    if (tenant === props.session.tenantId && !isAbortError(cause)) {
      error.value = message(cause)
    }
  }
}

async function refresh() {
  const product = productId.value
  clearSecretsAndAbort()
  selectedIds.value = new Set()
  if (!product) {
    cards.value = []
    truncated.value = false
    counts.value = { available: 0, reserved: 0, sold: 0, scope: 'page' }
    return
  }

  const gen = requestGen
  const tenant = props.session.tenantId
  const controller = new AbortController()
  listController = controller
  const query = activeQuery.value.trim()

  try {
    let page: LocalCardPage
    if (query) {
      page = await merchant<LocalCardPage>(
        props.session,
        'card-keys/query',
        'POST',
        {
          productId: product,
          variantId: filterVariantId.value || null,
          status: filterStatus.value || null,
          query,
        },
        controller.signal,
      )
    } else {
      const params = new URLSearchParams({ productId: product })
      if (filterVariantId.value) params.set('variantId', filterVariantId.value)
      if (filterStatus.value) params.set('status', filterStatus.value)
      page = await merchant<LocalCardPage>(
        props.session,
        'card-keys?' + params.toString(),
        'GET',
        undefined,
        controller.signal,
      )
    }
    if (gen !== requestGen || tenant !== props.session.tenantId || product !== productId.value || controller.signal.aborted) {
      return
    }
    cards.value = page.items
    truncated.value = page.truncated
    counts.value = page.counts
  } catch (cause) {
    if (gen === requestGen && tenant === props.session.tenantId && !isAbortError(cause)) {
      error.value = message(cause)
    }
  } finally {
    if (listController === controller) listController = null
  }
}

async function fetchSecret(cardId: string): Promise<string | null> {
  abortRowSecret(cardId)
  const controller = new AbortController()
  secretControllers.set(cardId, controller)
  const gen = requestGen
  const rowGen = bumpRowGen(cardId)
  const tenant = props.session.tenantId

  const nextLoading = new Set(loadingSecrets.value)
  nextLoading.add(cardId)
  loadingSecrets.value = nextLoading

  try {
    const result = await merchant<LocalCardSecret>(
      props.session,
      'card-keys/' + encodeURIComponent(cardId) + '/secret',
      'GET',
      undefined,
      controller.signal,
    )
    if (
      gen !== requestGen
      || rowGens.get(cardId) !== rowGen
      || tenant !== props.session.tenantId
      || controller.signal.aborted
      || !cards.value.some(item => item.id === cardId)
    ) {
      return null
    }
    return result.secretText
  } catch (cause) {
    if (
      gen === requestGen
      && rowGens.get(cardId) === rowGen
      && tenant === props.session.tenantId
      && !isAbortError(cause)
    ) {
      error.value = message(cause)
    }
    return null
  } finally {
    if (secretControllers.get(cardId) === controller) secretControllers.delete(cardId)
    if (loadingSecrets.value.has(cardId)) {
      const updated = new Set(loadingSecrets.value)
      updated.delete(cardId)
      loadingSecrets.value = updated
    }
  }
}

async function revealSecret(cardId: string) {
  error.value = ''
  const secretText = await fetchSecret(cardId)
  if (secretText === null) return
  const next = new Map(revealedSecrets.value)
  next.set(cardId, secretText)
  revealedSecrets.value = next
}

function hideSecret(cardId: string) {
  bumpRowGen(cardId)
  abortRowSecret(cardId)
  if (revealedSecrets.value.has(cardId)) {
    const next = new Map(revealedSecrets.value)
    next.delete(cardId)
    revealedSecrets.value = next
  }
}

async function copySecret(cardId: string) {
  error.value = ''
  feedback.value = ''
  const existing = revealedSecrets.value.get(cardId)
  const gen = requestGen
  const tenant = props.session.tenantId
  const secretText = existing !== undefined ? existing : await fetchSecret(cardId)
  if (
    secretText === null
    || gen !== requestGen
    || tenant !== props.session.tenantId
    || !cards.value.some(item => item.id === cardId)
  ) {
    return
  }
  const copied = await copyText(secretText)
  if (gen !== requestGen || tenant !== props.session.tenantId) return
  if (copied) {
    feedback.value = '已复制到系统剪贴板（独立于页面内存保留，请妥善保管）'
  } else {
    error.value = '复制失败，请先点击“查看明文”后手动复制'
  }
}

function toggleSelect(cardId: string, checked: boolean) {
  const next = new Set(selectedIds.value)
  if (checked) next.add(cardId)
  else next.delete(cardId)
  selectedIds.value = next
}

function toggleSelectAllAvailable() {
  if (allAvailableSelected.value) {
    selectedIds.value = new Set()
  } else {
    selectedIds.value = new Set(availableIds.value)
  }
}

async function applySearch() {
  error.value = ''
  feedback.value = ''
  activeQuery.value = searchInput.value.trim()
  await refresh()
}

async function clearSearch() {
  error.value = ''
  feedback.value = ''
  searchInput.value = ''
  activeQuery.value = ''
  filterVariantId.value = ''
  filterStatus.value = ''
  await refresh()
}

watch(() => props.session.tenantId, async () => {
  clearSecretsAndAbort()
  products.value = []
  variants.value = []
  cards.value = []
  truncated.value = false
  counts.value = { available: 0, reserved: 0, sold: 0, scope: 'page' }
  productId.value = ''
  variantId.value = ''
  filterVariantId.value = ''
  filterStatus.value = ''
  searchInput.value = ''
  activeQuery.value = ''
  selectedIds.value = new Set()
  error.value = ''
  feedback.value = ''
  await loadProducts()
})

watch(productId, async (product, _previous, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  clearSecretsAndAbort()
  variants.value = []
  variantId.value = ''
  filterVariantId.value = ''
  filterStatus.value = ''
  searchInput.value = ''
  activeQuery.value = ''
  selectedIds.value = new Set()
  cards.value = []
  truncated.value = false
  counts.value = { available: 0, reserved: 0, sold: 0, scope: 'page' }
  error.value = feedback.value = ''
  if (!product) return
  busy.value = true
  try {
    const [detail] = await Promise.all([
      merchant<CardProduct>(props.session, 'products/' + encodeURIComponent(product)),
      refresh(),
    ])
    if (current) variants.value = (detail.variants ?? []).filter(value => value.deliveryKind === 'card_secret')
  } catch (cause) { if (current && !isAbortError(cause)) error.value = message(cause) }
  finally { if (current) busy.value = false }
})

watch([filterVariantId, filterStatus], async () => {
  if (!productId.value) return
  error.value = ''
  await refresh()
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

async function remove(item: LocalCard) {
  if (item.status !== 'available') return
  const confirmed = window.confirm(
    `将永久删除当前选中的可用卡密（#${item.shortId}），删除后无法通过版本回滚恢复。如需保留请先复制明文，确认删除？`,
  )
  if (!confirmed) return
  busy.value = true
  error.value = feedback.value = ''
  try {
    await merchant<void>(props.session, 'card-keys/' + encodeURIComponent(item.id), 'DELETE')
    feedback.value = `已永久删除卡密 #${item.shortId}`
    await refresh()
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function batchRemove() {
  const ids = selectedAvailableIds.value
  if (ids.length === 0) return
  const confirmed = window.confirm(
    `将永久删除当前选中的 ${ids.length} 条可用卡密，删除后无法通过版本回滚恢复。如需保留请先复制明文，确认批量下架？`,
  )
  if (!confirmed) return
  busy.value = true
  error.value = feedback.value = ''
  try {
    const result = await merchant<LocalCardBatchDeleteResult>(
      props.session,
      'card-keys/batch-delete',
      'POST',
      { ids },
    )
    feedback.value = result.skipped > 0
      ? `已永久下架 ${result.deleted} 条可用卡密，跳过 ${result.skipped} 条（已被预占、售出或受历史占位保护）`
      : `已永久下架 ${result.deleted} 条可用卡密`
    await refresh()
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

onMounted(loadProducts)
onUnmounted(clearSecretsAndAbort)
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

      <form class="digital-card-toolbar" @submit.prevent="applySearch">
        <label>按规格筛选
          <select v-model="filterVariantId" :disabled="busy">
            <option value="">全部规格</option>
            <option :value="SHARED_VARIANT">商品通用</option>
            <option v-for="item in variants" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <label>按状态筛选
          <select v-model="filterStatus" :disabled="busy">
            <option value="">全部状态</option>
            <option value="available">可用</option>
            <option value="reserved">已预占</option>
            <option value="sold">已售</option>
          </select>
        </label>
        <label class="digital-card-search">关键词 / 订单号 / 完整卡密
          <input
            v-model="searchInput"
            type="search"
            maxlength="2000"
            autocomplete="off"
            placeholder="输入订单号、完整卡密或 2~64 字片段"
            :disabled="busy"
          >
        </label>
        <div class="digital-actions">
          <button class="button primary" type="submit" :disabled="busy">搜索</button>
          <button class="button secondary" type="button" :disabled="busy" @click="clearSearch">重置</button>
          <button class="button secondary" type="button" :disabled="busy" @click="refresh">刷新</button>
        </div>
      </form>

      <p class="digital-muted" data-test="card-counts">
        当前列表统计：可用 {{ counts.available }} 条，已预占 {{ counts.reserved }} 条，已售 {{ counts.sold }} 条
        <span v-if="truncated" class="digital-card-truncated">（当前仅展示前 500 条，请缩小筛选范围）</span>
      </p>

      <div class="digital-actions digital-card-batch-bar">
        <button
          type="button"
          class="button secondary"
          :disabled="busy || availableIds.length === 0"
          @click="toggleSelectAllAvailable"
        >
          {{ allAvailableSelected ? '取消全选可用' : '全选当前可用' }}
        </button>
        <button
          type="button"
          class="button secondary"
          data-test="batch-delete-btn"
          :disabled="busy || selectedAvailableIds.length === 0"
          @click="batchRemove"
        >
          批量下架（{{ selectedAvailableIds.length }}）
        </button>
      </div>

      <p v-if="cards.length === 0" class="digital-muted">当前筛选条件下暂无卡密记录。</p>

      <ul v-else class="digital-list">
        <li v-for="item in cards" :key="item.id" class="digital-card-row" :data-card-id="item.id">
          <input
            v-if="item.status === 'available'"
            type="checkbox"
            class="digital-card-check"
            :checked="selectedIds.has(item.id)"
            :disabled="busy"
            :aria-label="'选择卡密 #' + item.shortId"
            @change="toggleSelect(item.id, ($event.target as HTMLInputElement).checked)"
          >
          <span v-else class="digital-card-check-placeholder" aria-hidden="true" />

          <span class="digital-card-badge" :class="statusClass(item.status)">{{ statusLabel(item.status) }}</span>
          <code class="digital-card-shortid">#{{ item.shortId }}</code>
          <span>{{ variantLabel(item.variantId) }}</span>

          <code v-if="revealedSecrets.has(item.id)" class="digital-card-secret" data-test="revealed-secret">
            {{ revealedSecrets.get(item.id) }}
          </code>
          <code v-else class="digital-card-preview" data-test="secret-preview">{{ item.secretPreview }}</code>

          <time :datetime="item.createdAt">导入 {{ formatTime(item.createdAt) }}</time>
          <time v-if="item.status === 'reserved' && item.reservedAt" :datetime="item.reservedAt">
            预占 {{ formatTime(item.reservedAt) }}
          </time>
          <time v-if="item.status === 'sold' && item.soldAt" :datetime="item.soldAt">
            售出 {{ formatTime(item.soldAt) }}
          </time>

          <div class="digital-actions digital-card-row-actions">
            <button
              v-if="revealedSecrets.has(item.id)"
              type="button"
              class="button secondary"
              data-test="hide-secret-btn"
              @click="hideSecret(item.id)"
            >
              隐藏明文
            </button>
            <button
              v-else
              type="button"
              class="button secondary"
              data-test="reveal-secret-btn"
              :disabled="loadingSecrets.has(item.id)"
              @click="revealSecret(item.id)"
            >
              {{ loadingSecrets.has(item.id) ? '读取中…' : '查看明文' }}
            </button>
            <button
              type="button"
              class="button secondary"
              data-test="copy-secret-btn"
              :disabled="loadingSecrets.has(item.id)"
              @click="copySecret(item.id)"
            >
              复制明文
            </button>
            <a v-if="item.orderNumber" :href="'#digital/orders/' + item.orderNumber">查看订单</a>
            <button
              v-if="item.status === 'available'"
              type="button"
              class="button secondary"
              data-test="delete-card-btn"
              :disabled="busy"
              @click="remove(item)"
            >
              删除
            </button>
            <span v-else class="digital-muted">不可下架</span>
          </div>
        </li>
      </ul>
    </template>
  </section>
</template>
