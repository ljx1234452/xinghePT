<script setup lang="ts">
import MerchantFixedPaymentCodes from './MerchantFixedPaymentCodes.vue'
import { onMounted, reactive, shallowRef } from 'vue'
import type { MerchantSession } from '../product-api'
import { merchant, message, type Settings } from './api'

const props = defineProps<{ session: MerchantSession }>()
const form = reactive<Settings>({
  wechatQrUrl: null, alipayQrUrl: null, paymentNotice: '', contactWechat: '',
  notifyWebhookUrl: null, lowBalanceThresholdCents: 10000,
})
const loading = shallowRef(true)
const busy = shallowRef(false)
const error = shallowRef('')
const feedback = shallowRef('')
const images = [
  { key: 'wechatQrUrl', label: '微信收款码' },
  { key: 'alipayQrUrl', label: '支付宝收款码' },
] as const

async function load() {
  loading.value = true
  error.value = ''
  try { Object.assign(form, await merchant<Settings>(props.session, 'payment-settings')) }
  catch (cause) { error.value = message(cause) }
  finally { loading.value = false }
}

async function upload(event: Event, key: 'wechatQrUrl' | 'alipayQrUrl') {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  error.value = ''
  if (file.size > 1024 * 1024 || !['image/png', 'image/jpeg', 'image/webp'].includes(file.type)) {
    error.value = '请选择 1 MB 以内的 PNG、JPG 或 WebP 图片'
    input.value = ''
    return
  }
  busy.value = true
  try {
    form[key] = await new Promise<string>((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => typeof reader.result === 'string' ? resolve(reader.result) : reject(new Error('无法读取收款码'))
      reader.onerror = () => reject(new Error('无法读取收款码'))
      reader.readAsDataURL(file)
    })
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false; input.value = '' }
}

async function save() {
  busy.value = true
  error.value = feedback.value = ''
  try {
    Object.assign(form, await merchant<Settings>(props.session, 'payment-settings', 'PUT', form))
    form.backupNotifyWebhookUrl = undefined
    feedback.value = '收款与通知设置已保存'
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

async function test() {
  busy.value = true
  error.value = feedback.value = ''
  try { await merchant<void>(props.session, 'payment-settings/test-notify', 'POST'); feedback.value = '测试通知已发送' }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

onMounted(load)
</script>

<template>
  <section class="digital-panel">
    <h1>收款与通知</h1>
    <p v-if="loading" role="status">正在读取配置…</p>
    <p v-if="error" class="digital-error" role="alert">{{ error }}</p>
    <p v-if="feedback" role="status">{{ feedback }}</p>
    <form v-if="!loading" class="digital-fields digital-operation" @submit.prevent="save">
      <div class="digital-image-fields">
        <div v-for="image in images" :key="image.key">
          <label>{{ image.label }}
            <input type="file" accept="image/png,image/jpeg,image/webp" :disabled="busy" @change="upload($event, image.key)" />
          </label>
          <img v-if="form[image.key]" class="digital-qr" :src="form[image.key]!" :alt="image.label" />
          <button v-if="form[image.key]" type="button" class="button secondary" :disabled="busy" @click="form[image.key] = null">移除收款码</button>
        </div>
      </div>
      <label>付款提示 <textarea v-model="form.paymentNotice" rows="3" maxlength="500" /></label>
      <label>客服微信 <input v-model="form.contactWechat" maxlength="64" /></label>
      <label>通知 Webhook <input v-model="form.notifyWebhookUrl" type="url" maxlength="500" autocomplete="off" /></label>
      <label>备班通知 Webhook
        <input v-model="form.backupNotifyWebhookUrl" type="password" maxlength="500" autocomplete="new-password" :placeholder="form.backupNotifyConfigured ? '已配置 · 填写以替换' : '填写备班通知地址'" />
      </label>
      <label>上游余额告警阈值（分） <input v-model.number="form.lowBalanceThresholdCents" type="number" min="0" required /></label>
      <div class="digital-actions">
        <button type="submit" class="button primary" :disabled="busy">保存设置</button>
        <button type="button" class="button secondary" :disabled="busy" @click="test">测试已保存的通知地址</button>
      </div>
    </form>
    <MerchantFixedPaymentCodes :session="session" />
  </section>
</template>
