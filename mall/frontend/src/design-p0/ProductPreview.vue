<script setup lang="ts">
import { newRequestId } from '../request-id'
/**
 * 商品详情与商家预览双模组件：
 * - `merchant = true`（B 端商家预览）：展示上下架可见性提示、具体库存件数及返回编辑/查看公开页快捷入口，隐藏购买按钮；
 * - `merchant = false`（C 端公开商品详情）：提供多款式（SKU）选择器（默认优先选中首个有货款式，联动切换价格、库存与款式图）、
 *   立即购买跳转、加购确认弹窗（未登录时暂存加购意图并引导登录恢复）、复制分享链接及联系店铺客服入口。
 */
import { computed, nextTick, shallowRef, useTemplateRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import type { Product } from './model'
import { addCartItem, getCustomerSession, OrderRequestError } from '../order-design/live-api'
import { cartHref, clearPendingCart, readPendingCart, resumeCartAfterLogin, savePendingCart, takeCartNotice, type CartDraft } from '../order-design/cart-resume'
import { shopAssistantHref } from '../order-design/support'
import DigitalPurchase from '../digital/DigitalPurchase.vue'
import DigitalGuideView from '../digital/DigitalGuideView.vue'
import { parseDigitalGuide } from '../digital/digital-guide'

const {
  product, shopName, merchant, listHref, editHref, publicHref, shareHref, purchaseShop,
} = defineProps<{
  product: Product
  shopName: string
  merchant: boolean
  listHref: string
  editHref?: string
  publicHref?: string
  shareHref?: string
  purchaseShop?: string
}>()

const selectedVariant = shallowRef<string>()
const quantity = shallowRef(1)
const adding = shallowRef(false)
const added = shallowRef(false)
const cartError = shallowRef('')
const cartDraft = shallowRef<CartDraft>()
const cartDialog = useTemplateRef<HTMLDialogElement>('cartDialog')
const digitalPurchase = useTemplateRef<HTMLElement>('digitalPurchase')
const purchaseAboveViewport = shallowRef(false)
watch(digitalPurchase, (section, _, onCleanup) => {
  purchaseAboveViewport.value = false
  if (!section) return
  const observer = new IntersectionObserver(([entry]) => {
    purchaseAboveViewport.value = !entry.isIntersecting && entry.boundingClientRect.bottom <= (entry.rootBounds?.top ?? 0)
  }, { rootMargin: '-105px 0px 0px' })
  observer.observe(section)
  onCleanup(() => observer.disconnect())
}, { flush: 'post' })

const isDigital = computed(() => product.productType === 'digital')
const failedImages = shallowRef<ReadonlySet<string>>(new Set())
const shareState = shallowRef<'idle' | 'copied' | 'manual'>('idle')
const shareInput = useTemplateRef<HTMLInputElement>('shareInput')

// 款式选中策略：用户手动选择的款式优先，否则默认选中第一个有货款式，全部缺货时回退首款
const variants = computed(() => (product.variants ?? []).map(variant => ({
  ...variant,
  key: variant.id ?? variant.name,
})))
const activeVariant = computed(() => variants.value.find(variant => variant.key === selectedVariant.value)
  ?? variants.value.find(variant => variant.sellable ?? variant.stock > 0)
  ?? variants.value[0])
const activePrice = computed(() => activeVariant.value?.priceCents ?? product.priceCents)
const activeStock = computed(() => activeVariant.value?.stock ?? product.stock)
const activeSellable = computed(() => activeVariant.value
  ? activeVariant.value.sellable ?? activeStock.value > 0
  : product.sellable ?? activeStock.value > 0)
const canBuy = computed(() => Number.isSafeInteger(quantity.value) && quantity.value > 0 && quantity.value <= activeStock.value)
const purchaseHref = computed(() => {
  if (!purchaseShop || !canBuy.value || isDigital.value) return undefined
  const params = new URLSearchParams({ shop: purchaseShop, product: product.id, quantity: String(quantity.value) })
  if (activeVariant.value?.id) params.set('variant', activeVariant.value.id)
  return `/orders.html?${params}#checkout`
})
// 图片加载失败时自动从款式图降级到商品主图，若均失败则展示无图占位
function imageFor(variantImage?: string) {
  return [variantImage, product.imageUrl].find(source => source && !failedImages.value.has(source))
}
const activeImage = computed(() => imageFor(activeVariant.value?.imageUrl))
const cartVariantImage = computed(() => variants.value.find(variant => variant.id === cartDraft.value?.variantId)?.imageUrl)
const cartImage = computed(() => imageFor(cartVariantImage.value))
const imageAlt = computed(() => [
  product.name,
  activeImage.value === activeVariant.value?.imageUrl ? activeVariant.value?.name : '',
  '商品图片',
].filter(Boolean).join(' '))
const stockLabel = computed(() => {
  if (activeStock.value <= 0) return '暂时缺货 · 12小时内补货'
  if (!merchant && !activeSellable.value) return '暂不可售'
  if (merchant) return `有货 · 库存 ${activeStock.value.toLocaleString('zh-CN')} 件`
  if (activeStock.value <= 5) return '库存 即将售罄'
  if (activeStock.value <= 30) return '库存 充足'
  return '库存 非常多'
})
const digitalDeliveryKindLabel = computed(() => {
  if (!isDigital.value) return ''
  return activeVariant.value?.deliveryKind === 'direct_recharge' ? '官方直充' : '成品账号'
})
const digitalDeliveryModeLabel = computed(() => {
  if (!isDigital.value) return ''
  const mode = activeVariant.value?.deliveryMode ?? product.deliveryMode
  return mode === 'manual' ? '人工发货' : '自动发货'
})
const description = computed(() => product.description.trim())
const parsedGuide = computed(() => parseDigitalGuide(product.usageGuide))
const visibilityMessage = computed(() => product.published
  ? '此商品已上架，顾客可以查看公开详情。'
  : '此商品未上架，仅有权限的本店商家可预览。')

// 切换商品或从登录页回跳时，恢复暂存的待加购款式/数量与加购成功提示
watch(() => [purchaseShop, product.id] as const, () => {
  const notice = purchaseShop ? takeCartNotice(purchaseShop, product.id) : undefined
  const restored = notice ?? (purchaseShop ? readPendingCart(purchaseShop, product.id) : undefined)
  selectedVariant.value = restored?.variantId ?? undefined
  quantity.value = restored?.quantity ?? 1
  added.value = !!notice
  cartDialog.value?.close()
  cartError.value = ''
  failedImages.value = new Set()
}, { immediate: true })
watch(activeStock, stock => { if (stock > 0 && quantity.value > stock) quantity.value = stock })
watch(() => shareHref, () => { shareState.value = 'idle' })

/** 打开加购确认弹窗，生成幂等 requestId 防止网络重试或登录回跳导致重复加购 */
function confirmCartSelection() {
  if (!purchaseShop || !canBuy.value || adding.value) return
  const variantId = activeVariant.value?.id ?? null
  const pending = readPendingCart(purchaseShop, product.id)
  const requestId = pending?.variantId === variantId && pending.quantity === quantity.value ? pending.requestId : newRequestId()
  cartDraft.value = { shopId: purchaseShop, productId: product.id, variantId, quantity: quantity.value, requestId,
    itemName: product.name, variantName: activeVariant.value?.name }
  cartError.value = ''
  void nextTick(() => cartDialog.value?.showModal())
}

/** 执行加入购物车：若顾客尚未登录或会话过期（401），将草稿持久化并跳转顾客登录流自动续接 */
async function addToCart() {
  const input = cartDraft.value
  if (!input || adding.value) return
  adding.value = true
  cartError.value = ''
  added.value = false
  try {
    savePendingCart(input)
    const session = await getCustomerSession()
    if (!session) { window.location.href = resumeCartAfterLogin(input); return }
    await addCartItem(session, input)
    clearPendingCart(input)
    if (product.id === input.productId) {
      added.value = true
      cartDialog.value?.close()
    }
  } catch (cause) {
    if (cause instanceof OrderRequestError && cause.status === 401) { window.location.href = resumeCartAfterLogin(input); return }
    if (product.id === input.productId) cartError.value = cause instanceof Error ? cause.message : '加入购物车失败，请重试。'
  } finally { adding.value = false }
}

function markImageFailed(event: Event) {
  const source = (event.currentTarget as HTMLImageElement).getAttribute('src')
  if (source) failedImages.value = new Set([...failedImages.value, source])
}

async function copyLink() {
  const url = shareHref
  if (!url) return
  try {
    await navigator.clipboard.writeText(url)
    if (url === shareHref) shareState.value = 'copied'
  } catch {
    if (url !== shareHref) return
    shareState.value = 'manual'
    await nextTick()
    shareInput.value?.focus()
    shareInput.value?.select()
  }
}
</script>

<template>
  <div class="preview-page" :class="{ 'public-detail': !merchant }">
    <header v-if="merchant" class="preview-toolbar">
      <div>
        <a class="preview-back" :href="listHref">返回商品列表</a>
        <h1>商家预览</h1>
      </div>
      <div class="toolbar-actions">
        <a v-if="editHref" :href="editHref" class="button secondary">编辑商品</a>
        <a v-if="product.published && publicHref" :href="publicHref" class="button primary">查看店铺详情</a>
      </div>
    </header>

    <div v-if="merchant" class="visibility-bar">
      <span class="preview-status" :class="{ 'preview-status-live': product.published }">
        {{ product.published ? '已上架' : '未上架' }}
      </span>
      <p>{{ visibilityMessage }}</p>
    </div>

    <article class="shop-card" :aria-labelledby="merchant ? 'merchant-product-preview-name' : 'public-product-detail-name'">
      <header v-if="merchant" class="shop-head">
        <span class="shop-mark" aria-hidden="true">{{ shopName.charAt(0) }}</span>
        <strong>{{ shopName }}</strong>
      </header>

      <div class="preview-detail" :class="{ 'without-intro': !description && !isDigital, 'without-actions': merchant,
        'digital-detail': isDigital, 'digital-no-image': isDigital && !activeImage }">
        <figure v-if="!isDigital || activeImage" class="hero-cover">
          <img v-if="activeImage" :key="activeImage" :src="activeImage" :alt="imageAlt" @error="markImageFailed">
          <div v-else class="missing-cover">
            <span class="missing-cover-mark" aria-hidden="true"></span>
            <span>暂无商品图片</span>
          </div>
        </figure>

        <div class="detail-information">
          <div class="detail-summary">
            <component
              :is="merchant ? 'h2' : 'h1'"
              :id="merchant ? 'merchant-product-preview-name' : 'public-product-detail-name'"
              class="detail-name"
            >{{ product.name }}</component>
            <div class="detail-pricing" aria-live="polite" aria-atomic="true">
              <p class="detail-price">{{ formatPrice(activePrice) }}</p>
              <p class="detail-stock" :class="{ 'detail-stock-empty': activeStock <= 0 || (!merchant && !activeSellable) }">{{ stockLabel }}</p>
            </div>
            <div v-if="isDigital" class="detail-trust-pills">
              <span v-if="digitalDeliveryKindLabel" class="detail-pill detail-pill-kind">{{ digitalDeliveryKindLabel }}</span>
              <span v-if="digitalDeliveryModeLabel" class="detail-pill" :class="digitalDeliveryModeLabel === '人工发货' ? 'detail-pill-manual' : 'detail-pill-auto'">
                {{ digitalDeliveryModeLabel }}
              </span>
              <span v-if="activeVariant?.warrantyTag || product.warrantyTag" class="detail-pill detail-pill-warranty">
                {{ activeVariant?.warrantyTag || product.warrantyTag }}
              </span>
            </div>
          </div>

          <fieldset v-if="variants.length" class="detail-variants">
            <legend>选择规格</legend>
            <div class="detail-variant-options">
              <label v-for="variant in variants" :key="variant.key" class="detail-variant-option">
                <input
                  type="radio"
                  :name="merchant ? 'merchant-preview-variant' : 'public-product-variant'"
                  :value="variant.key"
                  :checked="activeVariant?.key === variant.key"
                  @change="selectedVariant = variant.key"
                >
                <span class="detail-variant-name">{{ variant.name }}</span>
                <span class="detail-variant-price">{{ formatPrice(variant.priceCents) }}</span>
                <span v-if="variant.badgeText" class="digital-warranty">{{ variant.badgeText }}</span>
                <span v-if="variant.stock <= 0 || (!merchant && variant.sellable === false)" class="detail-variant-stock">{{ variant.stock <= 0 ? '缺货' : '暂不可售' }}</span>
              </label>
            </div>
          </fieldset>

          <div v-if="!merchant && isDigital && purchaseShop" ref="digitalPurchase" class="digital-checkout-anchor digital-hero-purchase">
            <DigitalPurchase
              :key="product.id"
              :shop="purchaseShop"
              :product-id="product.id"
              :variant="activeVariant"
              :delivery-mode="activeVariant?.deliveryMode ?? product.deliveryMode"
            />
            <a class="preview-back" :href="shopAssistantHref(purchaseShop, 'product', product.id)">联系商家</a>
          </div>
        </div>

        <section v-if="description && !isDigital" class="detail-intro">
          <component :is="merchant ? 'h3' : 'h2'" class="intro-heading">商品介绍</component>
          <p>{{ description }}</p>
        </section>

        <div v-if="isDigital" class="detail-intro digital-supplement">
          <section v-if="description">
            <h2 class="intro-heading">商品介绍</h2>
            <p>{{ description }}</p>
          </section>
          <section v-if="parsedGuide" class="digital-structured-guide">
            <h2 class="intro-heading">宝贝详情</h2>
            <DigitalGuideView
              :guide="parsedGuide"
              :support-href="!merchant && purchaseShop ? shopAssistantHref(purchaseShop, 'product', product.id) : undefined"
            />
          </section>
          <section v-else-if="product.usageGuide">
            <h2 class="intro-heading">使用说明</h2>
            <p class="digital-pre">{{ product.usageGuide }}</p>
          </section>
        </div>
        <div v-if="!merchant && isDigital && purchaseShop" v-show="purchaseAboveViewport" class="detail-actions digital-buybar">
          <span class="digital-buybar-price">{{ formatPrice(activePrice) }}</span>
          <button type="button" class="button primary" :disabled="!activeSellable"
            @click="digitalPurchase?.scrollIntoView({ block: 'start' })">{{ activeSellable ? '立即购买' : activeStock > 0 ? '暂不可售' : '暂时缺货' }}</button>
        </div>
        <div v-if="!merchant && !isDigital" class="detail-actions">
          <label v-if="purchaseShop && activeStock" class="detail-quantity">数量
            <input v-model.number="quantity" type="number" min="1" :max="activeStock" :disabled="adding" />
          </label>
          <div class="action-buttons">
            <a v-if="purchaseHref" class="button primary" :href="purchaseHref">立即购买</a>
            <button v-else-if="purchaseShop" type="button" class="button secondary" disabled>{{ activeStock ? '核对数量' : '暂时缺货' }}</button>
            <button v-if="purchaseShop" type="button" class="button secondary" :disabled="adding || !canBuy" @click="confirmCartSelection">加入购物车</button>
            <button v-if="shareHref" type="button" class="button secondary" @click="copyLink">
              {{ shareState === 'copied' ? '已复制商品链接' : '复制商品链接' }}
            </button>
            <a class="button secondary" :href="listHref">返回店铺</a>
            <a v-if="purchaseShop" class="button secondary" :href="shopAssistantHref(purchaseShop, 'product', product.id)">联系商家</a>
          </div>
          <p v-if="added" class="cart-notice" role="status">已加入购物车。 <a class="preview-back" :href="cartHref(purchaseShop)">查看购物车</a></p>
          <p v-if="shareState === 'copied'" class="visually-hidden" role="status">商品链接已复制。</p>
          <label v-if="shareState === 'manual' && shareHref" class="share-fallback">
            <span>长按或使用复制快捷键复制商品链接</span>
            <input
              ref="shareInput"
              type="text"
              :value="shareHref"
              readonly
              aria-label="可手动复制的商品链接"
              @focus="shareInput?.select()"
            >
          </label>
        </div>
      </div>
    </article>
    <dialog v-if="purchaseShop && !isDigital" ref="cartDialog" class="cart-confirmation" aria-labelledby="cart-confirm-title" @cancel="adding && $event.preventDefault()">
      <h2 id="cart-confirm-title">确认加入购物车</h2>
      <div v-if="cartDraft" class="cart-selection">
        <div class="cart-selection-image">
          <img v-if="cartImage" :key="cartImage" :src="cartImage" :alt="cartImage === cartVariantImage ? `${cartDraft.variantName}款式图` : `${cartDraft.itemName}商品图`"
            width="88" height="88" @error="markImageFailed" />
          <span v-else>暂无图片</span>
        </div>
        <dl class="cart-selection-details">
          <dt>商品</dt><dd>{{ cartDraft.itemName }}</dd>
          <dt>款式</dt><dd>{{ cartDraft.variantName || '单款' }}</dd>
          <dt>数量</dt><dd>{{ cartDraft.quantity }} 件</dd>
        </dl>
      </div>
      <p v-if="cartError" class="cart-notice cart-error" role="alert">{{ cartError }}</p>
      <div class="cart-confirm-actions">
        <button type="button" class="button secondary" autofocus :disabled="adding" @click="cartDialog?.close()">返回修改</button>
        <button type="button" class="button primary" :disabled="adding" @click="addToCart">{{ adding ? '正在加入…' : cartError ? '重试加购' : '确认加入' }}</button>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.preview-page { max-width: 75rem; margin-inline: auto; }
.digital-warranty { color: #254d8d; font-size: .82rem; font-weight: 600; margin: 0; }
.detail-trust-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: .55rem;
}
.detail-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: .76rem;
  font-weight: 620;
  line-height: 1.45;
}
.detail-pill-kind { background: #fefce8; color: #854d0e; }
.detail-pill-auto { background: #dcfce7; color: #166534; }
.detail-pill-manual { background: #eff6ff; color: #1d4ed8; }
.detail-pill-warranty { background: #f5f3ff; color: #5b21b6; }
.detail-variant-price {
  color: #92400e;
  font-size: .84rem;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.digital-buybar { display: none; }
.digital-buybar-price {
  flex: 0 0 auto;
  color: #b45309;
  font-size: 1.2rem;
  font-weight: 750;
  font-variant-numeric: tabular-nums;
}
@media (max-width: 640px) {
  .public-detail:has(.digital-buybar) { padding-bottom: 4.5rem; }
  .digital-buybar {
    display: flex;
    align-items: center;
    gap: 12px;
    position: fixed;
    z-index: 6;
    inset: auto 0 0;
    padding: .55rem 1rem max(.55rem, env(safe-area-inset-bottom));
    background: #fff;
    border-top: 1px solid #d9e3f0;
    box-shadow: 0 -4px 16px rgba(15, 23, 42, 0.06);
  }
  .digital-buybar button { flex: 1; }
}
.preview-toolbar {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: .75rem 1.2rem;
  margin-bottom: clamp(1.2rem, 2.6vw, 1.65rem);
}
.preview-toolbar h1 {
  margin: .45rem 0 0;
  color: var(--ink);
  font-size: clamp(1.6rem, 3vw, 2rem);
  font-weight: 730;
  line-height: 1.3;
}
.preview-back {
  display: inline-flex;
  align-items: center;
  gap: .6rem;
  min-height: 2.5rem;
  color: var(--blue);
  font-size: .9375rem;
  font-weight: 620;
}
.preview-back::before {
  inline-size: .45rem;
  block-size: .45rem;
  margin-inline-start: .16rem;
  border: solid currentColor;
  border-width: 0 0 1.5px 1.5px;
  transform: rotate(45deg);
  content: '';
}
.preview-back:hover { text-decoration: underline; text-underline-offset: .22em; }
.toolbar-actions { display: flex; flex-wrap: wrap; gap: .5rem; padding-bottom: .15rem; }

.visibility-bar {
  display: flex;
  align-items: center;
  gap: .75rem;
  margin-bottom: 1.05rem;
  border: 1px solid var(--line);
  border-radius: .65rem;
  padding: .75rem .95rem;
  color: var(--muted);
  background: var(--surface);
  font-size: .9375rem;
}
.visibility-bar p { margin: 0; }
.preview-status {
  flex-shrink: 0;
  padding: .3rem .65rem;
  border-radius: .45rem;
  color: var(--muted);
  background: var(--bg);
  font-size: .875rem;
  font-weight: 600;
  line-height: 1.25;
  white-space: nowrap;
}
.preview-status-live { color: var(--success); background: #e8f4ec; }

.shop-card {
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: .95rem;
  color: var(--ink);
  background: var(--surface);
}
.shop-head {
  display: flex;
  align-items: center;
  gap: .65rem;
  padding: .85rem clamp(.95rem, 3.5vw, 2.4rem);
  border-bottom: 1px solid var(--line);
  background: #f9fbfe;
}
.shop-head strong { min-width: 0; overflow-wrap: anywhere; font-size: 1rem; font-weight: 650; }
.shop-head .shop-mark {
  display: grid;
  width: 2rem;
  height: 2rem;
  flex: 0 0 2rem;
  place-items: center;
  border-radius: .55rem;
  color: #214eaa;
  background: #e9effe;
  font-size: .9375rem;
  font-weight: 650;
}
.preview-detail {
  display: grid;
  grid-template-columns: minmax(0, 1.17fr) minmax(0, 1fr);
  grid-template-areas: 'photo information' 'photo actions' 'intro intro';
  grid-template-rows: auto 1fr auto;
  align-items: start;
  column-gap: clamp(1.75rem, 4.5vw, 4rem);
  row-gap: 1.4rem;
  padding: clamp(1rem, 3.5vw, 2.4rem);
}
.without-intro { grid-template-areas: 'photo information' 'photo actions'; grid-template-rows: auto 1fr; }
.without-actions { grid-template-areas: 'photo information' 'intro intro'; grid-template-rows: auto auto; }
.without-actions.without-intro { grid-template-areas: 'photo information'; grid-template-rows: auto; }
.preview-detail.digital-detail { grid-template-areas: 'photo information' 'intro intro'; grid-template-rows: auto auto; }
.preview-detail.digital-no-image { grid-template: 'information' 'intro' / minmax(0, 1fr); }
.digital-supplement { display: grid; gap: 1.25rem; min-width: 0; max-width: 100%; }
.digital-structured-guide { min-width: 0; max-width: 100%; }
.digital-hero-purchase { margin-top: 1.25rem; }
.digital-checkout-anchor > a { display: inline-flex; margin-top: .75rem; }

.hero-cover {
  grid-area: photo;
  display: grid;
  place-items: center;
  min-width: 0;
  aspect-ratio: 4 / 3;
  margin: 0;
  overflow: hidden;
  border: 1px solid #e3ebf7;
  border-radius: .7rem;
  background: #f0f4fb;
}
.hero-cover img {
  display: block;
  width: 100%;
  height: 100%;
  min-height: 0;
  object-fit: contain;
}
.missing-cover { display: grid; justify-items: center; gap: .65rem; color: var(--muted); font-size: .875rem; }
.missing-cover-mark {
  position: relative;
  width: 3.25rem;
  aspect-ratio: 5 / 4;
  overflow: hidden;
  border: 1.5px solid #acbddd;
  border-radius: .4rem;
}
.missing-cover-mark::before {
  position: absolute;
  inset: .42rem .45rem auto auto;
  width: .35rem;
  aspect-ratio: 1;
  border: 1.5px solid #acbddd;
  border-radius: 50%;
  content: '';
}
.missing-cover-mark::after {
  position: absolute;
  inset: 53% auto auto 14%;
  width: 73%;
  height: 105%;
  transform: rotate(45deg);
  border: 1.5px solid #acbddd;
  border-radius: .25rem;
  content: '';
}

.detail-information { grid-area: information; min-width: 0; padding-top: .18rem; }
.detail-name {
  margin: 0;
  overflow-wrap: anywhere;
  font-size: clamp(1.55rem, 3vw, 2.35rem);
  font-weight: 720;
  letter-spacing: -.02em;
  line-height: 1.3;
}
.detail-pricing { display: flex; align-items: center; flex-wrap: wrap; gap: .45rem .85rem; margin-top: .9rem; }
.detail-price {
  margin: 0;
  color: var(--blue);
  font-family: var(--font-numeric, inherit);
  font-size: clamp(1.75rem, 3vw, 2rem);
  font-weight: 720;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
  line-height: 1.2;
}
.detail-stock {
  display: inline-flex;
  align-items: center;
  gap: .37rem;
  margin: 0;
  padding: .28rem .62rem;
  border-radius: .42rem;
  background: #eaf5ef;
  color: #17624e;
  font-size: .875rem;
  font-weight: 620;
  font-variant-numeric: tabular-nums;
}
.detail-stock::before { inline-size: .38rem; block-size: .38rem; border-radius: 50%; background: currentColor; content: ''; }
.detail-stock-empty { background: #fff4e5; color: #8b4c13; }

.detail-variants {
  min-width: 0;
  margin: 1.5rem 0 0;
  padding: .55rem 0 0;
  border: 0;
}
.detail-variants legend { padding: 0; font-size: 1rem; font-weight: 660; }
.detail-variant-options { display: flex; flex-wrap: wrap; gap: .52rem; }
.detail-variant-option {
  position: relative;
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: .25rem .45rem;
  min-height: 2.65rem;
  max-width: 100%;
  padding: .42rem .78rem;
  border: 1px solid var(--line);
  border-radius: .5rem;
  background: var(--surface);
  font-size: .9375rem;
  cursor: pointer;
}
.detail-variant-option:hover { border-color: #95aedf; }
.detail-variant-option:has(input:checked) { border-color: var(--blue); color: var(--blue-deep); background: #edf3ff; }
.detail-variant-option:has(input:focus-visible) { outline: 2px solid #4876d3; outline-offset: 3px; }
.detail-variant-option input {
  position: absolute;
  width: 1px;
  height: 1px;
  margin: 0;
  opacity: 0;
}
.detail-variant-name { min-width: 0; overflow-wrap: anywhere; }
.detail-variant-stock { flex: 0 0 auto; color: #8b4c13; font-size: .8125rem; }

.detail-intro {
  grid-area: intro;
  min-width: 0;
  padding-top: 1.25rem;
  border-top: 1px solid var(--line);
}
.intro-heading { margin: 0 0 .45rem; font-size: 1.125rem; font-weight: 680; }
.detail-intro p {
  max-width: 68ch;
  margin: 0;
  overflow-wrap: anywhere;
  color: #4f607a;
  font-size: 1rem;
  line-height: 1.75;
  white-space: pre-wrap;
}
.detail-actions { grid-area: actions; min-width: 0; padding-top: .3rem; }
.detail-quantity { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; font-size: 14px; font-weight: 600; }
.detail-quantity input { width: 68px; min-height: 36px; padding: 4px 8px; border: 1px solid var(--line); border-radius: 6px; }
.cart-notice { margin-top: 7px; color: var(--success); font-size: 14px; }
.cart-notice a { min-height: 32px; }
.cart-notice a::before { display: none; }
.cart-error { color: var(--danger); }
.cart-confirmation { width: min(400px, calc(100% - 28px)); padding: 22px; border: 1px solid var(--line); border-radius: 12px; color: var(--ink); background: var(--surface); }
.cart-confirmation::backdrop { background: #12254580; }
.cart-confirmation h2 { font-size: 19px; }
.cart-selection { display: grid; grid-template-columns: clamp(56px, 22vw, 88px) minmax(0, 1fr); align-items: center; gap: 12px; margin: 13px 0; padding: 12px; border-radius: 7px; background: var(--bg); font-size: 14px; }
.cart-selection-image { display: grid; place-items: center; aspect-ratio: 1; overflow: hidden; border: 1px solid var(--line); border-radius: 6px; color: var(--muted); background: var(--surface); font-size: 12px; }
.cart-selection-image img { display: block; width: 100%; height: 100%; object-fit: contain; }
.cart-selection-details { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 7px 10px; margin: 0; }
.cart-selection dt { color: var(--muted); }
.cart-selection dd { margin: 0; overflow-wrap: anywhere; }
.cart-confirm-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; margin-top: 15px; }
.action-buttons { display: flex; align-items: center; flex-wrap: wrap; gap: .5rem; }
.action-buttons > .button { min-height: 2.75rem; padding-inline: 1rem; }
.share-fallback { display: grid; gap: .42rem; margin-top: .8rem; color: var(--muted); font-size: .875rem; }
.share-fallback input {
  min-width: 0;
  width: 100%;
  padding: .55rem .7rem;
  border: 1px solid var(--line);
  border-radius: .45rem;
  color: var(--ink);
  background: #f6f8fd;
  font-size: 1rem;
}
.visually-hidden {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
}

@media (max-width: 760px) {
  .preview-detail, .preview-detail.without-intro, .preview-detail.without-actions, .preview-detail.digital-detail {
    display: flex;
    flex-direction: column;
    align-items: stretch;
    gap: 1.2rem;
  }
  .detail-actions { padding-top: .1rem; }
  .detail-variants { margin-top: 1.15rem; }
}
@media (max-width: 440px) {
  .preview-toolbar { align-items: flex-start; }
  .visibility-bar { align-items: flex-start; }
  .toolbar-actions { width: 100%; }
  .toolbar-actions .button { flex: 1; white-space: nowrap; }
  .action-buttons > .button { flex: 1 1 auto; }
}
@media (max-width: 640px) {
  .public-detail .preview-detail.digital-detail {
    display: grid;
    grid-template: "photo information" auto / 88px minmax(0, 1fr);
    gap: 14px 12px;
    padding: 14px;
  }
  .public-detail .preview-detail.digital-no-image { grid-template: "information" auto / minmax(0, 1fr); }
  .public-detail .digital-detail .detail-information { display: contents; }
  .public-detail .digital-detail .hero-cover {
    width: 88px;
    height: 88px;
    aspect-ratio: 1;
    padding: 6px;
    border-radius: 14px;
    border-color: #e6edf7;
    background: #f8fafc;
  }
  .public-detail .digital-detail .detail-summary { grid-area: information; min-width: 0; }
  .public-detail .digital-detail .detail-name { font-size: 1.1rem; line-height: 1.35; }
  .public-detail .digital-detail .detail-pricing { margin-top: .38rem; gap: .4rem .55rem; }
  .public-detail .digital-detail .detail-price { font-size: 1.45rem; }
  .public-detail .digital-detail :is(.detail-variants, .digital-hero-purchase, .digital-supplement) {
    grid-area: auto / 1 / auto / -1;
    margin-top: 0;
  }
  .public-detail .digital-detail .detail-variants { padding-top: .2rem; }
  .public-detail .digital-detail .detail-variant-option {
    flex: 1 1 calc(50% - .3rem);
    justify-content: space-between;
  }
  .public-detail .digital-hero-purchase { scroll-margin-top: calc(var(--customer-header-height) + 8px); }
}
</style>

