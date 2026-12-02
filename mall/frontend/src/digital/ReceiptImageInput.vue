<script setup lang="ts">
import { onBeforeUnmount, shallowRef } from 'vue'
import type { MerchantSession } from '../product-api'
import { formatPrice } from '../format-price'
import { channelNames, merchant, message, type ParsedReceipt, type ReceiptCandidate } from './api'

const props = defineProps<{ session: MerchantSession; orderPath: string; disabled: boolean }>()
const emit = defineEmits<{ image: [image?: string]; recognized: [candidate: ReceiptCandidate]; pending: [pending: boolean] }>()
const image = shallowRef<string>()
const result = shallowRef<ParsedReceipt>()
const selected = shallowRef<number>()
const busy = shallowRef(false)
const error = shallowRef('')
const revision = shallowRef(0)
let active = 0

function clear() {
  ++active
  image.value = result.value = selected.value = undefined
  busy.value = false
  error.value = ''
  revision.value++
  emit('image', undefined)
  emit('pending', false)
}

onBeforeUnmount(() => { ++active; emit('pending', false) })

function choose(index: number) {
  const candidate = result.value?.candidates[index]
  if (!candidate) return
  selected.value = index
  emit('recognized', candidate)
}

async function prepare(file: File) {
  if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || file.size > 25_000_000) {
    throw new Error('请选择 25 MB 以内的 PNG、JPEG 或 WebP 截图')
  }
  const url = URL.createObjectURL(file)
  try {
    const source = new Image()
    source.src = url
    await source.decode()
    const edge = Math.max(source.naturalWidth, source.naturalHeight)
    if (!edge) throw new Error('读取截图失败')
    if (file.type !== 'image/webp' && edge <= 1600 && file.size <= 900_000) {
      return await new Promise<string>((resolve, reject) => {
        const reader = new FileReader()
        reader.onload = () => resolve(String(reader.result))
        reader.onerror = () => reject(new Error('读取截图失败'))
        reader.readAsDataURL(file)
      })
    }
    const canvas = document.createElement('canvas')
    for (const limit of [1600, 1280, 1024, 800]) {
      const scale = Math.min(1, limit / edge)
      canvas.width = Math.max(1, Math.round(source.naturalWidth * scale))
      canvas.height = Math.max(1, Math.round(source.naturalHeight * scale))
      const ctx = canvas.getContext('2d')
      if (!ctx) throw new Error('无法压缩截图')
      ctx.fillStyle = '#fff'
      ctx.fillRect(0, 0, canvas.width, canvas.height)
      ctx.drawImage(source, 0, 0, canvas.width, canvas.height)
      const encoded = canvas.toDataURL('image/jpeg', 0.85)
      if (encoded.startsWith('data:image/jpeg;') && encoded.length <= 1_398_126) return encoded
    }
    throw new Error('截图仍超过 1 MB，请裁剪到对应的到账记录')
  } finally { URL.revokeObjectURL(url) }
}

async function upload(file?: File) {
  if (!file || props.disabled) return
  clear()
  const current = active
  busy.value = true
  emit('pending', true)
  try {
    const prepared = await prepare(file)
    if (current !== active) return
    image.value = prepared
    emit('image', prepared)
    const parsed = await merchant<ParsedReceipt>(props.session, props.orderPath + '/parse-receipt-image', 'POST', { imageUrl: prepared })
    if (current !== active) return
    result.value = parsed
    if (parsed.candidates.length === 1) choose(0);
  } catch (cause) {
    if (current === active) error.value = message(cause)
  } finally {
    if (current === active) {
      busy.value = false
      emit('pending', false)
    }
  }
}

function paste(event: ClipboardEvent) {
  const file = Array.from(event.clipboardData?.files ?? []).find(item => item.type.startsWith('image/'))
  if (file) {
    event.preventDefault()
    void upload(file)
  }
}
</script>

<template>
  <section class="receipt-proof-input" tabindex="0" @paste="paste">
    <label>收款截图（选填）
      <input :key="revision" type="file" accept="image/png,image/jpeg,image/webp" :disabled="disabled"
        @change="upload(($event.target as HTMLInputElement).files?.[0])" />
    </label>
    <p class="digital-muted">可在此粘贴截图。上传后会提交给通义千问识别，核款前请核对账单。</p>
    <div v-if="image || busy" class="digital-actions">
      <img v-if="image" :src="image" class="receipt-proof-thumbnail" alt="待登记收款截图" />
      <button type="button" class="button secondary" :disabled="disabled" @click="clear">清除截图</button>
    </div>
    <p v-if="busy" role="status">正在识别账单截图…</p>
    <p v-if="error || result?.message" role="status" :class="{ 'digital-error': Boolean(error || result?.duplicateProof) }">
      {{ error || result?.message }}
    </p>
    <template v-if="result">
      <p v-if="result.candidates.length > 1">检测到多笔到账。请选择本单记录，多笔入账请分别裁剪留证。</p>
      <div v-if="result.candidates.length > 1" class="digital-actions">
        <button v-for="(candidate, index) in result.candidates" :key="index" type="button" class="button secondary"
          :disabled="disabled" :aria-pressed="selected === index" @click="choose(index)">
          {{ candidate.channel ? channelNames[candidate.channel] : '' }}
          {{ candidate.receivedAt?.replace('T', ' ') || '时间待核对' }}
          {{ candidate.receivedCents ? formatPrice(candidate.receivedCents) : '金额待核对' }} {{ candidate.payerLabel }}
        </button>
      </div>
      <ul v-if="selected !== undefined && result.candidates[selected]?.warnings.length" class="digital-error">
        <li v-for="warning in result.candidates[selected]?.warnings" :key="warning">{{ warning }}</li>
      </ul>
    </template>
  </section>
</template>

<style scoped>
.receipt-proof-input { display: grid; gap: .5rem; }
.receipt-proof-input p, .receipt-proof-input ul { margin-block: 0; }
.receipt-proof-thumbnail { max-width: 8rem; max-height: 9rem; object-fit: contain; }
</style>
