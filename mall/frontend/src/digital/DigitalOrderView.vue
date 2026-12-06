<script setup lang="ts">
import { computed, onBeforeUnmount, shallowRef, watch } from 'vue'
import { copyText } from '../copy-text'
import { formatPrice } from '../format-price'
import { getCustomerSession } from '../order-design/live-api'
import { buyerOrder, channelNames, markPaid, message, paymentAction, paymentIssueNames, statusLabels, type BuyerOrder, type PaymentIssue } from './api'
import { parseDigitalGuide } from './digital-guide'
import DigitalGuideView from './DigitalGuideView.vue'
import OrderProgress from './OrderProgress.vue'
import { useNightReviewTime } from './platform-notice'
import './digital.css'

const props = defineProps<{ orderNumber: string; queryToken?: string; initial?: BuyerOrder }>()
const emit = defineEmits<{ loaded: [order: BuyerOrder] }>()
const night = useNightReviewTime()
const order = shallowRef<BuyerOrder>()
const parsedGuide = computed(() => parseDigitalGuide(order.value?.usageGuide))
const lastRefresh = shallowRef<Date>()
const refreshFailed = shallowRef(false)
const error = shallowRef('')
type CopyField = 'number' | 'delivery' | 'credentials' | 'token' | 'wechat'
const copiedField = shallowRef<CopyField>()
const copyStatus = shallowRef('')
let copyTimer: number | undefined
let copySequence = 0
const busy = shallowRef(false)
const loading = shallowRef(false)
const issue = shallowRef<PaymentIssue>('invalid')
const issueStatus = shallowRef('')
const imageFailed = shallowRef(false)
const imageRevision = shallowRef(0)
const debitReported = shallowRef(false)
const now = shallowRef(Date.now())
const wechatBrowser = /MicroMessenger/i.test(navigator.userAgent)
const remaining = computed(() => {
  if (!order.value) return 0
  return Math.max(0, Math.ceil((Date.parse(order.value.paymentExpiresAt) - now.value) / 1000))
})
const countdown = computed(() => {
  const minutes = Math.floor(remaining.value / 60)
  return String(minutes).padStart(2, '0') + ':' + String(remaining.value % 60).padStart(2, '0')
})
const timedOut = computed(() => order.value?.status === 'unpaid' && remaining.value === 0)
watch(() => order.value?.status === 'unpaid', (unpaid, _previous, onCleanup) => {
  if (!unpaid) return
  now.value = Date.now()
  const timer = window.setInterval(() => { now.value = Date.now() }, 1000)
  onCleanup(() => window.clearInterval(timer))
})

const tracking = new Set(['paid_pending_confirm', 'fulfilling', 'reconcile_required', 'delivering', 'fulfill_failed', 'refund_pending'])
const paymentBlocked = computed(() => debitReported.value || order.value?.paymentReviewRequired)
const recharge = computed(() => order.value?.deliveryKind === 'direct_recharge')
const status = computed(() => {
  const value = order.value?.status
  if (value === 'delivered' && recharge.value) return '已充值'
  if (value === 'delivering' && recharge.value) return '等待店主核验充值'
  return value ? statusLabels[value] : ''
})
let refresh: (() => void) | undefined
let generation = 0

watch(() => [props.orderNumber, props.queryToken] as const, ([number, token], _previous, onCleanup) => {
  const current = ++generation
  const controller = new AbortController()
  let timer: number | undefined
  let inFlight = false
  function schedule() {
    window.clearTimeout(timer)
    if (!controller.signal.aborted && order.value) {
      if (tracking.has(order.value.status)) timer = window.setTimeout(load, 5000)
      else if (order.value.status === 'unpaid') timer = window.setTimeout(load, 15000)
    }
  }
  async function load() {
    if (inFlight || controller.signal.aborted) return
    inFlight = true
    try {
      const response = await buyerOrder(number, token, controller.signal)
      if (current === generation) {
        const firstRead = lastRefresh.value === undefined
        order.value = response
        lastRefresh.value = new Date()
        refreshFailed.value = false
        error.value = ''
        if (firstRead) emit('loaded', response)
      }
    } catch (cause) {
      if (current === generation && !controller.signal.aborted) {
        refreshFailed.value = true
        error.value = message(cause)
      }
    } finally {
      inFlight = false
      if (current === generation && !controller.signal.aborted) {
        loading.value = false
        schedule()
      }
    }
  }
  onCleanup(() => { ++generation; controller.abort(); window.clearTimeout(timer); refresh = undefined })
  debitReported.value = false
  issueStatus.value = ''
  imageFailed.value = false
  lastRefresh.value = undefined
  refreshFailed.value = false
  order.value = props.initial
  error.value = ''
  clearCopy()
  loading.value = !props.initial
  refresh = () => { window.clearTimeout(timer); void load() }
  if (number && !props.initial) refresh()
  else schedule()
}, { immediate: true })

watch(timedOut, expired => { if (expired) refresh?.() })

async function paid() {
  if (busy.value || !order.value) return
  busy.value = true
  error.value = ''
  const current = generation
  try {
    const session = props.queryToken ? undefined : await getCustomerSession()
    if (!props.queryToken && !session) throw new Error('请重新登录后标记付款')
    const result = await markPaid(props.orderNumber, props.queryToken, session ?? undefined)
    if (current === generation) {
      order.value = result
      refresh?.()
    }
  } catch (cause) {
    if (current === generation) error.value = message(cause)
  } finally { busy.value = false }
}

async function resolvePayment(action: 'switch-payment-qr' | 'payment-issue') {
  const qrId = order.value?.paymentQrId
  if (busy.value || !qrId) return
  const switching = action === 'switch-payment-qr'
  if (switching && (paymentBlocked.value || !window.confirm('请先查看支付账单。确定没有扣款并换码？'))) return
  const current = generation
  busy.value = true
  error.value = issueStatus.value = ''
  try {
    const session = props.queryToken ? undefined : await getCustomerSession()
    if (!props.queryToken && !session) throw new Error('请重新登录')
    if (switching) {
      const replacement = await paymentAction<BuyerOrder>(props.orderNumber, action, { qrId, noDebit: true },
        props.queryToken, session ?? undefined)
      if (current === generation) {
        order.value = replacement
        imageFailed.value = false
        issueStatus.value = '已换码，请核对金额后付款'
      }
    } else {
      await paymentAction<void>(props.orderNumber, action, { qrId, reason: issue.value }, props.queryToken, session ?? undefined)
      if (current === generation) {
        debitReported.value ||= issue.value === 'debited'
        issueStatus.value = '已记录支付问题。需要帮助时请联系店主。'
      }
    }
  } catch (cause) { if (current === generation) error.value = message(cause) }
  finally { busy.value = false }
}

function reloadCode() {
  imageFailed.value = false
  imageRevision.value++
  refresh?.()
}

function clearCopy() {
  ++copySequence
  window.clearTimeout(copyTimer)
  copiedField.value = undefined
  copyStatus.value = ''
}

onBeforeUnmount(clearCopy)

async function copy(field: CopyField, value: string) {
  clearCopy()
  const sequence = copySequence
  const copied = await copyText(value)
  if (sequence !== copySequence) return
  copiedField.value = field
  copyStatus.value = copied ? '已复制' : '当前浏览器限制自动复制，请长按或手动选中上方文本复制'
  copyTimer = window.setTimeout(clearCopy, 5000)
}
</script>

<template>
  <section class="digital-panel digital-receipt" aria-labelledby="receipt-heading">
    <div v-if="loading" role="status">正在查询订单…</div>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <template v-if="order">
      <header class="digital-section-heading">
        <div><p class="digital-muted">{{ order.shopName }}</p><h1 id="receipt-heading">{{ status }}</h1></div>
        <strong class="digital-price">{{ formatPrice(order.totalCents) }}</strong>
      </header>
      <p v-if="night && !paymentBlocked && ((order.status === 'unpaid' && !timedOut) || order.status === 'paid_pending_confirm')"
        class="night-review-note">夜间人工核款预计于北京时间当日 09:00 起陆续处理。{{ order.status === 'unpaid' ? '请在倒计时内付款。' : '已提交付款信息，请勿重复付款。' }}</p>
      <p class="digital-line-title">{{ order.itemName }} · {{ order.variantName }} × {{ order.quantity }}</p>
      <div v-if="order.status === 'delivered'" class="digital-delivery">
        <label v-if="order.deliverySecret">交付内容
          <textarea readonly :value="order.deliverySecret" rows="3" @focus="($event.target as HTMLTextAreaElement).select()" />
        </label>
        <div v-if="order.deliverySecret" class="digital-actions">
          <button type="button" class="button primary" @click="copy('delivery', order.deliverySecret)">复制卡密</button>
          <span v-if="copiedField === 'delivery'" class="digital-muted" role="status">{{ copyStatus }}</span>
        </div>
        <p v-if="order.maskedRecipient">充值账号 {{ order.maskedRecipient }}</p>
        <p v-if="order.deliveryNote" class="digital-pre">{{ order.deliveryNote }}</p>
        <details v-if="order.usageGuide" class="digital-guide-details">
          <summary>使用说明</summary>
          <DigitalGuideView v-if="parsedGuide" :guide="parsedGuide" :sticky-nav="false" compact />
          <p v-else class="digital-pre">{{ order.usageGuide }}</p>
        </details>
      </div>
      <div class="digital-receipt-number">
        <label>订单号 <input :value="order.number" readonly @focus="($event.target as HTMLInputElement).select()" /></label>
        <button type="button" class="button secondary" @click="copy('number', order.number)">复制订单号</button>
        <span v-if="copiedField === 'number'" class="digital-copy-note digital-muted" role="status">{{ copyStatus }}</span>
      </div>

      <section v-if="queryToken" class="digital-credential-card" aria-labelledby="guest-credential-heading">
        <h2 id="guest-credential-heading">请立即保存游客查单凭证</h2>
        <p>清除浏览器数据或换设备后，本地记录可能丢失。请保存订单号和查单凭证，以便查看交付内容。请勿将凭证发给他人。</p>
        <dl class="digital-facts">
          <dt>订单号</dt><dd><code>{{ order.number }}</code></dd>
          <dt>查单凭证</dt><dd><code class="digital-credential-token">{{ queryToken }}</code></dd>
        </dl>
        <div class="digital-actions">
          <div>
            <button type="button" class="button primary"
              @click="copy('credentials', '订单号 ' + order.number + '\n查询凭证 ' + queryToken)">一键复制订单号与查单凭证</button>
            <span v-if="copiedField === 'credentials'" class="digital-copy-note" role="status">{{ copyStatus }}</span>
          </div>
          <div>
            <button type="button" class="button secondary" @click="copy('token', queryToken)">仅复制查单凭证</button>
            <span v-if="copiedField === 'token'" class="digital-copy-note" role="status">{{ copyStatus }}</span>
          </div>
        </div>
      </section>

      <p v-if="order.buyerProgress" class="digital-muted">{{ order.buyerProgress }}
        <template v-if="order.nextReplyAt"> · 下次答复 {{ new Date(order.nextReplyAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}（北京时间）</template>
      </p>
      <OrderProgress v-if="order.status !== 'unpaid'" :order="order" :last-refresh="lastRefresh"
        :refresh-failed="refreshFailed" :polling="tracking.has(order.status)" />
      <div v-if="order.status === 'unpaid'" class="digital-paybox">
        <h2>{{ channelNames[order.paymentChannel] }}收银台</h2>
        <p v-if="timedOut" role="status">付款时间已到，正在确认订单状态。已经付款请点击「我已支付」或联系店主核对。</p>
        <p v-else>请在 <strong>{{ countdown }}</strong> 内完成付款</p>
        <img v-if="order.qrUrl && !imageFailed && !paymentBlocked && !timedOut" :key="order.paymentQrId + ':' + imageRevision"
          class="digital-qr" :src="order.qrUrl" :alt="channelNames[order.paymentChannel] + '收款码'" @error="imageFailed = true; issue = 'network'" />
        <p v-else-if="!timedOut" class="digital-error">{{ paymentBlocked ? '请先联系店主核对扣款' : '当前收款码未能显示，请重新加载或联系店主。' }}</p>
        <p v-if="wechatBrowser && order.paymentChannel === 'alipay_qr' && order.qrUrl && !imageFailed && !paymentBlocked && !timedOut">
          在微信里可长按保存收款码或截图，再打开支付宝扫一扫，从相册选择图片。
        </p>
        <p v-if="order.qrUrl && order.paymentQrId && !paymentBlocked && !timedOut">定额收款 {{ formatPrice(order.totalCents) }}</p>
        <div v-if="order.paymentQrId && !paymentBlocked && !timedOut" class="digital-actions">
          <button type="button" class="button secondary" :disabled="busy" @click="reloadCode">重新加载</button>
          <button type="button" class="button secondary" :disabled="busy" @click="resolvePayment('switch-payment-qr')">未扣款，换一张码</button>
        </div>
        <p v-if="!timedOut">{{ order.paymentNotice }}</p>
        <button type="button" class="button primary" :disabled="busy" @click="paid">
          {{ busy ? '正在提交…' : '我已支付' }}
        </button>
      </div>
      <div v-else-if="order.status !== 'delivered'" class="digital-progress">
        <p v-if="order.status === 'paid_pending_confirm'">已提交付款信息，店主核实到账后开始发货。</p>
        <p v-else-if="order.status === 'cancelled' && order.closeKind !== 'refunded'">若已完成转账，请联系店主核对。</p>
        <p v-else-if="order.status === 'refund_pending'">请留意原付款渠道的退款状态。</p>
        <p v-else-if="order.status === 'fulfill_failed'">店主正在处理履约问题。</p>
        <p v-else-if="order.status !== 'cancelled'">发货完成后可在这里查看交付结果。</p>
        <button type="button" class="button secondary" @click="refresh?.()">刷新进度</button>
      </div>

      <details v-if="order.paymentQrId && order.status !== 'delivered'" class="digital-token">
        <summary>反馈支付问题</summary>
        <label>问题类型
          <select v-model="issue">
            <option v-for="(label, value) in paymentIssueNames" :key="value" :value="value">{{ label }}</option>
          </select>
        </label>
        <button type="button" class="button secondary" :disabled="busy" @click="resolvePayment('payment-issue')">提交反馈</button>
      </details>
      <p v-if="issueStatus" role="status">{{ issueStatus }}</p>
      <div v-if="order.contactWechat" class="digital-actions">
        <span>客服微信 {{ order.contactWechat }}</span>
        <button type="button" class="button secondary" @click="copy('wechat', order.contactWechat)">复制客服微信</button>
        <span v-if="copiedField === 'wechat'" class="digital-muted" role="status">{{ copyStatus }}</span>
      </div>
    </template>
  </section>
</template>
