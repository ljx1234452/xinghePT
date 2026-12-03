<script setup lang="ts">
import { computed, reactive, shallowRef, useTemplateRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import { getCustomerSession } from '../order-design/live-api'
import type { ProductVariant } from '../design-p0/model'
import { buyerFields, channelNames, message, newGuestToken, newRequestId, orderHref, paymentInfo, placeOrder,
  DigitalRequestError, type BuyerOrder, type PaymentChannel, type PaymentInfo } from './api'
import { rememberRecentOrder, rememberedToken } from './guest-orders'
import { isNightReviewTime, nightReviewMessage, useNightReviewTime } from './platform-notice'
import DigitalOrderView from './DigitalOrderView.vue'

const props = defineProps<{ shop: string; productId: string; variant?: ProductVariant }>()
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
const channels = computed(() => {
  const result: PaymentChannel[] = []
  if (payment.value?.wechatEnabled) result.push('wechat_qr')
  if (payment.value?.alipayEnabled) result.push('alipay_qr')
  return result
})
const single = computed(() => recharge.value || Boolean(payment.value?.fixedAmount))
const maximum = computed(() => single.value ? Math.min(1, props.variant?.stock ?? 0) : Math.min(100, props.variant?.stock ?? 0))
const total = computed(() => (props.variant?.priceCents ?? 0) * (Number(quantity.value) || 0))
const channelSelection = shallowRef<PaymentChannel>('wechat_qr')
const session = shallowRef<Awaited<ReturnType<typeof getCustomerSession>>>()
let attempt: { fingerprint: string; id: string; token?: string } | undefined

watch(() => [props.shop, props.productId, props.variant?.id] as const, async ([shop, product, variant], _previous, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  cancelConfirmation()
  loading.value = true
  error.value = ''
  try {
    payment.value = undefined
    if (!variant) return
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
  confirmation.value?.close()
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

async function createOrder(selectedChannel: PaymentChannel) {
  const variant = props.variant
  if (busy.value || !channels.value.includes(selectedChannel) || !variant?.id || quantity.value < 1 || quantity.value > maximum.value) return
  busy.value = true
  error.value = ''
  const input = {
    shopId: props.shop, productId: props.productId, variantId: variant.id, quantity: quantity.value,
    phone: phone.value.trim(), paymentChannel: selectedChannel, buyerInputs: { ...inputs }, confirmedPrice: variant.priceCents,
  }
  try {
    if (session.value === undefined) session.value = await getCustomerSession()
    const fingerprint = (session.value ? 'customer:' : 'guest:') + JSON.stringify(input)
    if (attempt?.fingerprint !== fingerprint) {
      attempt = { fingerprint, id: newRequestId(), token: !session.value ? newGuestToken() : undefined }
    }
    const result = await placeOrder({ ...input, requestId: attempt.id, guestQueryToken: attempt.token }, session.value ?? undefined)
    if (attempt.token) rememberRecentOrder(result, attempt.token)
    placed.value = { order: result, token: attempt.token }
    const next = orderHref(result.number, result.shopId)
    // For browsers that reject sessionStorage, keep the authorized receipt on this page.
    if (!attempt.token || rememberedToken(result.number)) window.location.assign(next)
  } catch (cause) {
    if (cause instanceof DigitalRequestError && cause.status === 401) session.value = undefined
    if (!placed.value) error.value = message(cause)
  } finally { busy.value = false }
}
</script>

<template>
  <section v-if="!placed" class="digital-purchase" aria-labelledby="digital-purchase-heading">
    <h2 id="digital-purchase-heading">购买此规格</h2>
    <p v-if="loading" role="status">正在读取付款方式…</p>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-if="!loading && !channels.length && !error">当前暂无可用的付款方式。</p>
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
        <p class="digital-purchase-total">应付 <strong>{{ formatPrice(total) }}</strong></p>
        <p v-if="night" class="night-review-note">{{ nightReviewMessage }}</p>
        <div class="digital-actions">
          <button v-for="entry in channels" :key="entry" class="button primary" type="submit" :value="entry">{{ channelNames[entry] }}</button>
        </div>
      </fieldset>
    </form>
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
