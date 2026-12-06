<script setup lang="ts">
import { computed, reactive, shallowRef, useTemplateRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import { getCustomerSession, type CustomerSession } from '../order-design/live-api'
import type { ProductVariant } from '../design-p0/model'
import { readRoute, readShopFilters, shopHref } from '../design-p0/routes'
import { buyerFields, channelNames, message, newGuestToken, newRequestId, orderHref, paymentInfo, placeOrder,
  type BuyerOrder, type DeliveryMode, type PaymentChannel, type PaymentInfo } from './api'
import { rememberRecentOrder, rememberedToken } from './guest-orders'
import { isNightReviewTime, nightReviewMessage, useNightReviewTime } from './platform-notice'
import DigitalOrderView from './DigitalOrderView.vue'

const props = defineProps<{
  shop: string
  productId: string
  variant?: ProductVariant
  deliveryMode?: DeliveryMode
}>()
const night = useNightReviewTime()
const confirmation = useTemplateRef<HTMLDialogElement>('confirmation')
const purchaseForm = useTemplateRef<HTMLFormElement>('purchaseForm')
let pendingChannel: PaymentChannel | undefined
const payment = shallowRef<PaymentInfo>()
const loading = shallowRef(true)
const busy = shallowRef(false)
const error = shallowRef('')
const phone = shallowRef('')
const quantity = shallowRef(1)
const inputs = reactive<Record<string, string>>({})
const placed = shallowRef<{ order: BuyerOrder; token?: string }>()
const fields = computed(() => buyerFields(props.variant?.buyerFieldsJson))
const recharge = computed(() => props.variant?.deliveryKind === 'direct_recharge')
const effectiveDeliveryMode = computed(() => props.variant?.deliveryMode ?? props.deliveryMode)
const deliveryMethodLabel = computed(() => {
  const kind = recharge.value ? '官方直充' : '卡密 / 成品账号'
  const mode = effectiveDeliveryMode.value === 'manual' ? '人工发货' : '自动发货'
  return `${kind} · ${mode}`
})
const deliveryEtaLabel = computed(() => {
  if (night.value) return '夜间时段按核款提示时间处理'
  return effectiveDeliveryMode.value === 'manual' ? '核款确认后由店主人工发货' : '核款确认后系统自动发货'
})
const lookupHref = computed(() => orderHref(undefined, props.shop))
const channels = computed(() => {
  const result: PaymentChannel[] = []
  if (props.variant?.sellable === false) return result
  if (payment.value?.wechatEnabled) result.push('wechat_qr')
  if (payment.value?.alipayEnabled) result.push('alipay_qr')
  return result
})
const single = computed(() => recharge.value || Boolean(payment.value?.fixedAmount))
const maximum = computed(() => single.value ? Math.min(1, props.variant?.stock ?? 0) : Math.min(100, props.variant?.stock ?? 0))
const total = computed(() => (props.variant?.priceCents ?? 0) * (Number(quantity.value) || 0))
const channelSelection = shallowRef<PaymentChannel>('wechat_qr')
const sessionState = shallowRef<'loading' | 'authenticated' | 'guest' | 'unknown'>('loading')
const identityChoice = shallowRef<PaymentChannel>()
const shopHash = shallowRef(window.location.hash)
const loginHref = computed(() => {
  const hash = shopHash.value
  const source = readRoute(hash).route
  const filters = source.kind === 'shop' && source.shop === props.shop && source.id === props.productId
    ? readShopFilters(hash) : undefined
  const returnTo = shopHref(props.shop, props.productId, filters)
  return '/orders.html?' + new URLSearchParams({ shop: props.shop, returnTo }) + '#orders'
})
type Attempt = { id: string; session: CustomerSession; token?: never } | { id: string; session?: never; token: string }
const attempts = new Map<string, Attempt>()
let session: CustomerSession | undefined
let probeSeq = 0
let purchaseGeneration = 0
let probeController: AbortController | undefined
let probeTimer: number | undefined

function cancelProbe() {
  ++probeSeq
  probeController?.abort()
  probeController = undefined
  window.clearTimeout(probeTimer)
}

async function probeSession() {
  cancelProbe()
  const sequence = probeSeq
  const controller = new AbortController()
  probeController = controller
  sessionState.value = 'loading'
  probeTimer = window.setTimeout(() => {
    cancelProbe()
    sessionState.value = 'unknown'
  }, 5000)
  try {
    const result = await getCustomerSession(controller.signal)
    if (sequence !== probeSeq) return
    if (result === null) {
      session = undefined
      sessionState.value = 'guest'
    } else if (result && result.csrfHeader && result.csrfToken) {
      session = result
      sessionState.value = 'authenticated'
    } else {
      sessionState.value = 'unknown'
    }
  } catch {
    if (sequence === probeSeq) sessionState.value = 'unknown'
  } finally {
    if (sequence === probeSeq) {
      window.clearTimeout(probeTimer)
      probeController = undefined
    }
  }
}

watch(() => [props.shop, props.productId] as const, (_scope, _previous, onCleanup) => {
  attempts.clear()
  placed.value = undefined
  identityChoice.value = undefined
  busy.value = false
  session = undefined
  function onVisible() {
    if (document.visibilityState === 'visible') refreshSession()
  }
  function refreshSession() {
    syncHash()
    if (!busy.value && !placed.value) void probeSession()
  }
  function syncHash() { shopHash.value = window.location.hash }
  syncHash()
  window.addEventListener('hashchange', syncHash)
  window.addEventListener('pageshow', refreshSession)
  document.addEventListener('visibilitychange', onVisible)
  onCleanup(() => {
    ++purchaseGeneration
    cancelProbe()
    window.removeEventListener('hashchange', syncHash)
    window.removeEventListener('pageshow', refreshSession)
    document.removeEventListener('visibilitychange', onVisible)
  })
  void probeSession()
}, { immediate: true })

watch(() => [props.shop, props.productId, props.variant?.id, props.variant?.sellable] as const, async ([shop, product, variant, sellable], _previous, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  cancelConfirmation()
  identityChoice.value = undefined
  loading.value = true
  error.value = ''
  try {
    payment.value = undefined
    if (!variant || sellable === false) return
    const info = await paymentInfo(shop, product, variant, controller.signal)
    if (controller.signal.aborted) return
    payment.value = info
    channelSelection.value = info.wechatEnabled ? 'wechat_qr' : 'alipay_qr'
  } catch (cause) {
    if (!controller.signal.aborted) error.value = message(cause)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

watch(() => props.variant?.id, () => {
  quantity.value = 1
  for (const key of Object.keys(inputs)) delete inputs[key]
})

function cancelConfirmation() {
  pendingChannel = undefined
  if (confirmation.value?.open) confirmation.value.close()
}

watch(night, active => { if (!active) cancelConfirmation() })

function submit(event: SubmitEvent) {
  if (busy.value || confirmation.value?.open) return
  const channel = (event.submitter as HTMLButtonElement | null)?.value as PaymentChannel | undefined
  const selected = channel || channelSelection.value
  if (isNightReviewTime()) {
    pendingChannel = selected
    confirmation.value?.showModal()
    return
  }
  void createOrder(selected)
}

function confirmOrder() {
  const selected = pendingChannel
  cancelConfirmation()
  if (selected && purchaseForm.value?.reportValidity()) void createOrder(selected)
}

function proceedAsGuest() {
  const selected = identityChoice.value
  if (selected && purchaseForm.value?.reportValidity()) void createOrder(selected, true)
}

async function createOrder(selectedChannel: PaymentChannel, explicitGuest = false) {
  const variant = props.variant
  if (busy.value || !channels.value.includes(selectedChannel) || !variant?.id || quantity.value < 1 || quantity.value > maximum.value) return
  const input = {
    shopId: props.shop, productId: props.productId, variantId: variant.id, quantity: quantity.value,
    phone: phone.value.trim(), paymentChannel: selectedChannel, buyerInputs: { ...inputs }, confirmedPrice: variant.priceCents,
  }
  const fingerprint = JSON.stringify(input)
  let attempt = attempts.get(fingerprint)
  if (!attempt) {
    if (explicitGuest || sessionState.value === 'guest') {
      attempt = { id: newRequestId(), token: newGuestToken() }
    } else if (sessionState.value === 'authenticated' && session) {
      attempt = { id: newRequestId(), session }
    } else {
      identityChoice.value = selectedChannel
      return
    }
    attempts.set(fingerprint, attempt)
  }
  const current = purchaseGeneration
  busy.value = true
  error.value = ''
  identityChoice.value = undefined
  try {
    const result = await placeOrder({ ...input, requestId: attempt.id, guestQueryToken: attempt.token }, attempt.session)
    if (attempt.token) rememberRecentOrder(result, attempt.token)
    if (current !== purchaseGeneration) return
    placed.value = { order: result, token: attempt.token }
    const next = orderHref(result.number, result.shopId)
    // For browsers that reject sessionStorage, keep the authorized receipt on this page.
    if (!attempt.token || rememberedToken(result.number)) window.location.assign(next)
  } catch (cause) {
    if (current === purchaseGeneration && !placed.value) error.value = message(cause)
  } finally {
    if (current === purchaseGeneration) busy.value = false
  }
}
</script>

<template>
  <section v-if="!placed" class="digital-purchase" aria-labelledby="digital-purchase-heading">
    <h2 id="digital-purchase-heading">购买此规格</h2>
    <aside v-if="sessionState === 'guest'" class="digital-guest-login-tip">
      <span>用邮箱验证码登录可自动保存本次订单。也可以继续以游客身份购买并保存查询凭证。</span>
      <a :href="loginHref">邮箱验证码登录并购买</a>
    </aside>
    <aside v-if="identityChoice && (sessionState === 'unknown' || sessionState === 'loading')"
      class="digital-guest-login-tip" aria-label="选择下单身份">
      <p role="status">{{ sessionState === 'loading' ? '正在检测登录状态。' : '暂时无法确认登录状态。' }} 如要使用账号下单，请先确认登录状态。</p>
      <div class="digital-actions">
        <button type="button" class="button secondary" :disabled="sessionState === 'loading'" @click="probeSession">重试检测登录态</button>
        <button type="button" class="button secondary" @click="proceedAsGuest">明确以游客身份继续购买</button>
      </div>
    </aside>
    <p v-if="loading" role="status">正在读取付款方式…</p>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-if="variant?.sellable === false && variant.stock > 0">该规格暂不可售。</p>
    <p v-else-if="!loading && !channels.length && !error">当前暂无可用的付款方式。</p>
    <form ref="purchaseForm" v-if="channels.length" class="digital-purchase-form" :aria-busy="busy" @submit.prevent="submit">
      <fieldset :disabled="busy || maximum < 1">
        <label>手机号
          <input v-model="phone" type="tel" inputmode="numeric" autocomplete="tel-national" required pattern="1[0-9]{10}" maxlength="11" placeholder="用于订单联系" />
        </label>
        <label v-for="field in fields" :key="field.name">{{ field.label }}
          <input v-model="inputs[field.name]" :type="field.name.toLowerCase().includes('email') ? 'email' : 'text'"
            :required="field.required" :placeholder="field.placeholder" maxlength="512" />
        </label>
        <label v-if="!single">数量
          <input v-model.number="quantity" type="number" inputmode="numeric" min="1" :max="maximum" required />
        </label>
        <div v-if="channels.length > 1" class="digital-channel-group" role="radiogroup" aria-label="选择付款方式">
          <span class="digital-channel-title">付款方式</span>
          <div class="digital-channel-options">
            <label v-for="entry in channels" :key="entry" class="digital-channel-option" :class="{ active: channelSelection === entry }">
              <input v-model="channelSelection" type="radio" name="digital-payment-channel" :value="entry" />
              <span>{{ channelNames[entry] }}</span>
            </label>
          </div>
        </div>
        <div class="digital-checkout-summary">
          <p class="digital-purchase-total">实付 <strong>{{ formatPrice(total) }}</strong></p>
          <span class="digital-channel-chip">{{ channelNames[channelSelection] }}</span>
        </div>
        <p v-if="night" class="night-review-note">{{ nightReviewMessage }}</p>
        <div class="digital-actions digital-submit-row">
          <button class="button primary digital-submit-primary" type="submit" :value="channelSelection">
            {{ busy ? '正在创建订单…' : `立即支付 ${formatPrice(total)}（${channelNames[channelSelection]}）` }}
          </button>
        </div>
      </fieldset>
    </form>
    <dl class="digital-fulfillment-facts" aria-label="交付与售后说明">
      <div class="digital-fact-row">
        <dt>交付方式</dt>
        <dd>{{ deliveryMethodLabel }}</dd>
      </div>
      <div class="digital-fact-row">
        <dt>预计时效</dt>
        <dd>{{ deliveryEtaLabel }}</dd>
      </div>
      <div v-if="payment?.paymentNotice?.trim()" class="digital-fact-row">
        <dt>店铺提示</dt>
        <dd>{{ payment.paymentNotice.trim() }}</dd>
      </div>
      <div class="digital-fact-row">
        <dt>异常查单</dt>
        <dd><a class="digital-lookup-link" :href="lookupHref">前往查单与售后中心 ›</a></dd>
      </div>
    </dl>
    <dialog ref="confirmation" class="buyer-notice-dialog" aria-labelledby="night-confirm-title"
      @cancel="cancelConfirmation" @click.self="cancelConfirmation">
      <div class="buyer-notice-body">
        <h2 id="night-confirm-title">夜间订单处理时间</h2>
        <p>{{ nightReviewMessage }}</p>
        <p>完成转账后请点击「我已支付」。如需立即使用，请考虑核款等待时间。</p>
        <div class="digital-actions">
          <button type="button" class="button secondary" autofocus @click="cancelConfirmation">暂不下单</button>
          <button type="button" class="button primary" @click="confirmOrder">继续下单</button>
        </div>
      </div>
    </dialog>
    <p v-if="maximum < 1" class="digital-muted">该规格暂时缺货</p>
  </section>
  <DigitalOrderView v-else :key="placed.order.number" :order-number="placed.order.number" :query-token="placed.token" :initial="placed.order" />
</template>
