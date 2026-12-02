<script setup lang="ts">
/**
 * 订单详情与操作模态框组件（顾客端与商家端共用，按 role 差异化展示）。
 * - 顾客视角：支持待发货订单发起“申请取消”（进入待商家审批态）、已发货订单“确认收货”，以及携带订单上下文唤起店铺智能客服；
 * - 商家视角：展示买家账号信息，支持待发货订单“登记发货”/“取消订单”，或在顾客发起取消申请时执行“批准取消”（退款回库）与“驳回取消申请”。
 */
import { computed, nextTick, reactive, shallowRef, useId, useTemplateRef } from 'vue'
import { amount, cancellationReasonLimit, cancellationRefundSucceeded, dateTime, orderItems, orderStatusText, orderTotal, waitingForCancelApproval, type OrderAction, type OrderView, type Role, type Shipping } from './model'

type Action = OrderAction['type']
const { order, role, apply, contactHref } = defineProps<{
  order: OrderView
  role: Role
  apply: (action: OrderAction) => string | undefined | Promise<string | undefined>
  contactHref?: string
}>()
const emit = defineEmits<{ back: [] }>()
const dialog = useTemplateRef<HTMLDialogElement>('operation')
const action = shallowRef<Action>('ship')
const shipping = reactive<Shipping>({ carrier: '', tracking: '' })
const cancelReason = shallowRef('')
const requestId = shallowRef('')
const cancelInput = useId()
const cancelHelp = `${cancelInput}-help`
const error = shallowRef('')
const notice = shallowRef('')
const busy = shallowRef(false)
// 订单是否正处于等待商家审批取消申请的状态（期间冻结商家发货入口）
const waiting = computed(() => waitingForCancelApproval(order))
const needsReason = computed(() => action.value === 'cancel' || action.value === 'reject-cancel')
// 根据订单是否已取消动态构建履约进度时间轴节点
const steps = computed(() => [
  { label: '下单成功', at: order.createdAt },
  ...(order.status === 'cancelled'
    ? [{ label: '已取消', at: order.closedAt }]
    : [{ label: '商家发货', at: order.shippedAt }, { label: '确认收货', at: order.closedAt }]),
])
const description = {
  ship: '请核对填写的信息，顾客将在订单详情看到物流记录。',
  cancel: '确认后订单将取消，商品数量会回到可售库存。',
  receive: '确认后订单将标记为已完成。请确认已收到商品。',
  'approve-cancel': '批准后订单将取消，商品数量会回到可售库存。',
  'reject-cancel': '驳回后可以继续发货，顾客会在订单详情看到驳回原因。',
}
const operationDescription = computed(() => role === 'customer' && action.value === 'cancel'
  ? '提交后由商家审批。审批期间会暂停发货。'
  : description[action.value])
const actionLabel = computed(() => ({ ship: '登记发货', cancel: role === 'customer' ? '申请取消' : '取消订单', receive: '确认收货',
  'approve-cancel': '批准取消', 'reject-cancel': '驳回取消申请' })[action.value])
const confirmLabel = computed(() => ({ ship: '确认发货', cancel: role === 'customer' ? '提交取消申请' : '确认取消', receive: '确认收货',
  'approve-cancel': '确认批准', 'reject-cancel': '确认驳回' })[action.value])
const success = computed(() => ({ ship: '发货已登记。', cancel: role === 'customer' ? '取消申请已提交。' : '订单已取消，库存已回补。',
  receive: '已确认收货。', 'approve-cancel': '退款成功，库存已回补。', 'reject-cancel': '已驳回取消申请。' }))

function open(next: Action) {
  Object.assign(shipping, { carrier: '', tracking: '' })
  cancelReason.value = ''
  requestId.value = order.cancelRequest?.id ?? ''
  action.value = next
  error.value = ''
  void nextTick(() => dialog.value?.showModal())
}

async function submit() {
  const selected = action.value
  const reason = cancelReason.value.trim()
  if (busy.value || (needsReason.value && !reason)) return
  let operation: OrderAction = { type: 'receive' }
  if (selected === 'ship') operation = { type: 'ship', shipping: { ...shipping } }
  if (selected === 'cancel') operation = { type: 'cancel', reason }
  if (selected === 'approve-cancel') operation = { type: 'approve-cancel', requestId: requestId.value }
  if (selected === 'reject-cancel') operation = { type: 'reject-cancel', requestId: requestId.value, reason }
  busy.value = true
  try {
    error.value = await apply(operation) ?? ''
    if (error.value) return
    notice.value = success.value[selected]
    dialog.value?.close()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '操作失败，请重试。'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <button type="button" class="back text" @click="emit('back')">‹ {{ role === 'customer' ? '返回我的订单' : '返回订单列表' }}</button>
  <header class="heading"><div><h1>订单详情</h1><p class="subtle numeric">{{ order.number }}</p></div>
    <a v-if="contactHref" class="button secondary" :href="contactHref">客服</a>
  </header>
  <p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
  <section class="card tracking" aria-label="订单进度">
    <div class="tracking-intro"><span class="status" :class="order.status">{{ orderStatusText(order) }}</span></div>
    <ol class="timeline">
      <li v-for="step in steps" :key="step.label" :class="{ reached: step.at }">
        <span class="step-node" aria-hidden="true"></span>
        <div><strong>{{ step.label }}</strong><time v-if="step.at" class="numeric">{{ dateTime(step.at) }}</time></div>
      </li>
    </ol>
    <div v-if="order.status === 'cancelled'" class="cancellation-summary">
      <div class="cancellation-heading">
        <h2>取消原因</h2>
        <span v-if="order.cancelRequest?.status === 'approved'" class="subtle small">顾客申请 · 商家已批准</span>
        <span v-else-if="order.cancellation" class="subtle small">{{ order.cancellation.by === 'merchant' ? '商家取消' : '顾客取消' }}</span>
      </div>
      <p v-if="order.cancellation" class="cancellation-text">{{ order.cancellation.reason }}</p>
      <p v-else class="subtle">这笔订单未记录取消原因。</p>
      <p v-if="cancellationRefundSucceeded(order)" class="subtle">退款金额 {{ amount(orderTotal(order)) }}</p>
    </div>
    <div v-if="order.status !== 'cancelled' && order.cancelRequest" class="cancellation-summary" aria-label="取消申请">
      <div class="cancellation-heading">
        <h2>{{ waiting ? '取消申请待审批' : '取消申请已驳回' }}</h2>
        <time class="subtle small numeric">{{ dateTime(order.cancelRequest.reviewedAt ?? order.cancelRequest.requestedAt) }}</time>
      </div>
      <p class="cancellation-text">{{ order.cancelRequest.reason }}</p>
      <template v-if="order.cancelRequest.reviewReason"><p class="subtle small review-label">驳回原因</p><p class="cancellation-text">{{ order.cancelRequest.reviewReason }}</p></template>
    </div>
    <div v-if="order.status === 'pending' || (role === 'customer' && order.status === 'shipped')" class="tracking-actions">
      <template v-if="waiting && role === 'merchant'">
        <button type="button" class="button secondary" @click="open('reject-cancel')">驳回申请</button>
        <button type="button" class="button primary" @click="open('approve-cancel')">批准取消</button>
      </template>
      <template v-else-if="order.status === 'pending' && !waiting">
        <button type="button" class="button secondary danger-text" @click="open('cancel')">{{ role === 'customer' ? '申请取消' : '取消订单' }}</button>
        <button v-if="role === 'merchant'" type="button" class="button primary" @click="open('ship')">登记发货</button>
      </template>
      <button v-else-if="order.status === 'shipped'" type="button" class="button primary" @click="open('receive')">确认收货</button>
    </div>
  </section>
  <div class="detail-grid">
    <section class="card form-panel">
      <header class="panel-heading"><h2>商品信息</h2></header>
      <p class="receipt-shop">{{ order.shopName }}</p>
      <div v-for="(item, index) in orderItems(order)" :key="index" class="item-line">
        <img v-if="item.image" :src="item.image" alt="" /><span v-else class="item-placeholder" aria-hidden="true">商品</span>
        <div><strong>{{ item.itemName }}</strong><p class="subtle">{{ item.variantName ? item.variantName + ' · ' : '' }}{{ item.quantity }} 件 · {{ amount(item.price) }} / 件</p></div>
        <span class="numeric">{{ amount(item.price * item.quantity) }}</span>
      </div>
      <div class="receipt-total"><span>商品总额</span><strong class="numeric">{{ amount(orderTotal(order)) }}</strong></div>
    </section>
    <section class="card form-panel">
      <header class="panel-heading"><h2>{{ role === 'merchant' ? '顾客与配送' : '收货与物流' }}</h2></header>
      <dl class="kv">
        <div v-if="role === 'merchant'"><dt>下单顾客</dt><dd>{{ order.buyer?.nickname || '顾客信息不可用' }}</dd></div>
        <div v-if="role === 'merchant' && order.buyer"><dt>顾客账号</dt><dd class="numeric">{{ order.buyer.username }}</dd></div>
        <div><dt>收货人</dt><dd>{{ order.address.recipient }}</dd></div>
        <div><dt>联系电话</dt><dd class="numeric">{{ order.address.phone }}</dd></div>
        <div><dt>详细地址</dt><dd>{{ order.address.address }}</dd></div>
        <template v-if="order.shipping">
          <div><dt>快递公司</dt><dd>{{ order.shipping.carrier }}</dd></div>
          <div><dt>运单号</dt><dd class="numeric">{{ order.shipping.tracking }}</dd></div>
        </template>
      </dl>
      <p v-if="!order.shipping && order.status === 'pending'" class="subtle small">发货后会显示快递公司和运单号。</p>
    </section>
  </div>

  <dialog ref="operation" aria-labelledby="operation-title" class="card operation" @cancel="busy && $event.preventDefault()">
    <h2 id="operation-title">{{ actionLabel }}</h2>
    <p class="subtle">{{ operationDescription }}</p>
    <form class="fields" @submit.prevent="submit">
      <template v-if="action === 'ship'">
        <label>快递公司<input v-model="shipping.carrier" required maxlength="40" placeholder="例如 顺丰速运" /></label>
        <label>运单号<input v-model="shipping.tracking" required maxlength="48" placeholder="输入运单号" /></label>
      </template>
      <div v-else-if="needsReason" class="cancel-field">
        <label :for="cancelInput">{{ action === 'reject-cancel' ? '驳回原因' : '取消原因' }}</label>
        <textarea :id="cancelInput" v-model="cancelReason" class="cancel-reason" rows="3" :maxlength="cancellationReasonLimit" required autofocus
          :aria-describedby="cancelHelp" :disabled="busy"
          :placeholder="action === 'reject-cancel' ? '填写顾客可见的驳回原因' : role === 'merchant' ? '如商品缺货，暂时无法发货' : '如收货地址填错了'" />
        <p :id="cancelHelp" class="subtle small">商家和顾客均可查看，最多 {{ cancellationReasonLimit }} 字。</p>
      </div>
      <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
      <div class="form-actions">
        <button type="button" class="button secondary" :autofocus="!needsReason" :disabled="busy" @click="dialog?.close()">返回</button>
        <button type="submit" class="button" :disabled="busy || (needsReason && !cancelReason.trim())" :class="action === 'cancel' || action === 'approve-cancel' ? 'danger' : 'primary'">
          {{ confirmLabel }}
        </button>
      </div>
    </form>
  </dialog>
</template>

<style scoped>
.cancel-field { display: grid; gap: 5px; min-width: 0; }
.cancel-field label { font-size: 14px; font-weight: 650; }
.fields .cancel-reason { width: 100%; min-height: 84px; padding: 8px 10px; resize: vertical; border: 1px solid var(--line); border-radius: 7px; color: var(--ink); background: var(--surface); font-size: 16px; font-weight: 450; }
.cancellation-summary { margin-top: 15px; padding: 12px 14px; border: 1px solid var(--line); border-radius: 8px; background: #f4f7fc; font-size: 14px; }
.cancellation-heading { display: flex; align-items: baseline; justify-content: space-between; flex-wrap: wrap; gap: 4px 12px; margin-bottom: 4px; }
.cancellation-heading h2 { font-size: 14px; }
.cancellation-text { white-space: pre-wrap; overflow-wrap: anywhere; }
.review-label { margin-top: 8px; }
</style>
