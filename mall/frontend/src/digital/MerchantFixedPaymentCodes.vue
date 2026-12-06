<script setup lang="ts">
import { computed, onMounted, reactive, shallowRef, watch } from 'vue'
import { formatPrice } from '../format-price'
import type { MerchantSession } from '../product-api'
import { channelNames, merchant, message, type CardProduct, type PaymentChannel } from './api'

const props = defineProps<{ session: MerchantSession }>()
interface Code {
  id: string; label: string; channel: PaymentChannel; amountCents: number; productId: string | null; variantId: string | null
  enabled: boolean; revoked: boolean; verifiedAt: string | null; verifiedBy: string | null; imageOk: boolean; checkedAt: string | null
}
const codes = shallowRef<Code[]>([])
const currentCodes = computed(() => codes.value.filter(code => !code.revoked))
const revokedCodes = computed(() => codes.value.filter(code => code.revoked))
const products = shallowRef<CardProduct[]>([])
const variants = shallowRef<NonNullable<CardProduct['variants']>>([])
const preview = shallowRef<{ code: Code; url: string }>()
const error = shallowRef('')
const feedback = shallowRef('')
const image = shallowRef('')
const busy = shallowRef(false)
const uploadRevision = shallowRef(0)
const form = reactive({ label: '', channel: 'alipay_qr' as PaymentChannel, amount: '', productId: '', variantId: '' })
const productNames = computed(() => new Map(products.value.map(product => [product.id, product.name])))

async function load() {
  codes.value = await merchant<Code[]>(props.session, 'payment-qrs')
}

async function run(task: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = feedback.value = ''
  try { await task() }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

watch(() => form.productId, async (product, _previous, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  variants.value = []
  form.variantId = ''
  if (!product) return
  try {
    const result = await merchant<CardProduct>(props.session, 'products/' + encodeURIComponent(product))
    if (current) variants.value = result.variants ?? []
  } catch (cause) { if (current) error.value = message(cause) }
})

async function upload(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  image.value = ''
  if (!file) return
  await run(async () => {
    if (file.size > 1048576) throw new Error('收款码图片最多 1 MB')
    image.value = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(String(reader.result))
      reader.onerror = () => reject(new Error('读取图片失败'))
      reader.readAsDataURL(file)
    })
  })
}

function create() {
  return run(async () => {
    if (!image.value) throw new Error('请上传收款码图片')
    await merchant(props.session, 'payment-qrs', 'POST', {
      label: form.label, channel: form.channel, amountCents: Math.round(Number(form.amount) * 100),
      productId: form.productId || null, variantId: form.variantId || null, imageUrl: image.value,
    })
    form.label = ''
    image.value = ''
    uploadRevision.value++
    await load()
  })
}

function show(code: Code) {
  return run(async () => {
    const data = await merchant<{ url: string }>(props.session, 'payment-qrs/' + code.id + '/image')
    preview.value = { code, url: data.url }
  })
}

function enable(code: Code) {
  return run(async () => {
    await merchant(props.session, 'payment-qrs/' + code.id + '/verify', 'POST')
    preview.value = undefined
    await load()
  })
}

function checkBuyerPayment(code: Code) {
  void run(async () => {
    const result = await merchant<{ available: boolean }>(props.session, 'payment-qrs/' + code.id + '/buyer-payment-check')
    if (!result.available) throw new Error('买家付款页无法读取该渠道和金额的收款码')
    feedback.value = '买家付款页可读取该渠道和金额的收款码'
  })
}

function deactivate(code: Code, revoke: boolean) {
  return run(async () => {
    if (!window.confirm(revoke ? '旧单也会停止展示这张码。确定紧急撤销？' : '确定停止给新单分配？')) return
    await merchant(props.session, 'payment-qrs/' + code.id + '/deactivate?revoke=' + revoke, 'POST')
    preview.value = undefined
    await load()
  })
}

onMounted(() => run(async () => {
  await Promise.all([load(), merchant<CardProduct[]>(props.session, 'products').then(items => {
    products.value = items.filter(item => item.productType === 'digital')
  })])
}))
</script>

<template>
  <section class="digital-operation">
    <h2>固定金额收款码</h2>
    <p>图片由系统自动检查。收款码有变动时，请上传新图片。</p>
    <p v-if="feedback" role="status">{{ feedback }}</p>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <form class="digital-fields" @submit.prevent="create">
      <label>收款码备注 <input v-model.trim="form.label" required maxlength="64" placeholder="支付宝 ¥90 主码" /></label>
      <label>渠道
        <select v-model="form.channel"><option value="alipay_qr">支付宝远程收款</option><option value="wechat_qr">微信</option></select>
      </label>
      <label>固定金额（元） <input v-model="form.amount" type="number" min="0.01" step="0.01" required /></label>
      <label>适用商品
        <select v-model="form.productId">
          <option value="">全店同金额商品</option>
          <option v-for="product in products" :key="product.id" :value="product.id">{{ product.name }}</option>
        </select>
      </label>
      <label v-if="form.productId">适用规格
        <select v-model="form.variantId">
          <option value="">该商品的同金额规格</option>
          <option v-for="variant in variants" :key="variant.id" :value="variant.id">{{ variant.name }}</option>
        </select>
      </label>
      <label>收款码图片 <input :key="uploadRevision" type="file" required accept="image/png,image/jpeg" @change="upload" /></label>
      <button class="button primary" type="submit" :disabled="busy || !image">上传并检查</button>
    </form>
    <div v-if="preview" class="digital-operation">
      <h3>{{ preview.code.label }}</h3>
      <img class="digital-qr" :src="preview.url" alt="收款码预览" />
      <p>{{ channelNames[preview.code.channel] }} {{ formatPrice(preview.code.amountCents) }}</p>
      <div class="digital-actions">
        <button type="button" class="button secondary" @click="preview = undefined">收起</button>
      </div>
    </div>
    <div v-for="code in currentCodes" :key="code.id" class="digital-operation">
      <h3>{{ code.label }} · {{ channelNames[code.channel] }} {{ formatPrice(code.amountCents) }}</h3>
      <p>
        {{ code.productId ? productNames.get(code.productId) || '已移除商品' : '全店同金额' }}
        {{ code.variantId ? ' · 指定规格' : '' }} ·
        {{ code.enabled ? '已启用' : code.verifiedAt ? '已停用' : '待启用' }}
        · {{ code.imageOk ? '图片可识别' : '图片检查尚未通过' }}
      </p>
      <p v-if="code.checkedAt">最近自动检查 {{ new Date(code.checkedAt).toLocaleString() }}</p>
      <p v-if="code.verifiedAt">启用登记 {{ new Date(code.verifiedAt).toLocaleString() }} · {{ code.verifiedBy }}</p>
      <div class="digital-actions">
        <button type="button" class="button secondary" :disabled="busy" @click="show(code)">预览</button>
        <button v-if="!code.enabled && !code.revoked" type="button" class="button primary" :disabled="busy" @click="enable(code)">检查并启用</button>
        <button v-if="code.enabled" type="button" class="button secondary" :disabled="busy" @click="checkBuyerPayment(code)">验证买家付款页</button>
        <button v-if="code.enabled" type="button" class="button secondary" :disabled="busy" @click="deactivate(code, false)">停用</button>
        <button v-if="!code.revoked" type="button" class="button secondary" :disabled="busy" @click="deactivate(code, true)">紧急撤销</button>
      </div>
    </div>
    <details v-if="revokedCodes.length" class="digital-operation">
      <summary>查看已撤销的历史收款码（{{ revokedCodes.length }} 张）</summary>
      <div v-for="code in revokedCodes" :key="code.id" class="digital-operation">
        <h3>{{ code.label }} · {{ channelNames[code.channel] }} {{ formatPrice(code.amountCents) }}</h3>
        <button type="button" class="button secondary" :disabled="busy" @click="show(code)">预览</button>
      </div>
    </details>
  </section>
</template>
