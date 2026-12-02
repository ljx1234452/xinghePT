<script setup lang="ts">
import { shallowRef } from 'vue'
import type { MerchantSession } from '../product-api'
import { merchant, message } from './api'

const props = defineProps<{ session: MerchantSession }>()
const emit = defineEmits<{ bind: [binding: { code: string; race: string; sku: string; fields?: string }] }>()
type Entry = { code: string; name: string }
const items = shallowRef<Entry[]>([])
const opened = shallowRef(false)
const busy = shallowRef(false)
const error = shallowRef('')
const selection = shallowRef('')

function entries(value: unknown): Entry[] {
  if (!Array.isArray(value)) return []
  return value.flatMap((item: { code?: unknown; name?: unknown; children?: unknown } | null) => {
    if (!item) return []
    if (typeof item.code === 'string' && typeof item.name === 'string') return [{ code: item.code, name: item.name }]
    return entries(item.children)
  })
}

async function load() {
  opened.value = true
  busy.value = true
  error.value = ''
  try { items.value = entries(await merchant<unknown>(props.session, 'upstream/items')) }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

function asObject(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}

function fields(raw: unknown) {
  let value = raw
  if (typeof raw === 'string') {
    try { value = JSON.parse(raw) as unknown } catch { return undefined }
  }
  if (!Array.isArray(value)) return undefined
  const normalized = value.map(asObject).filter(entry => typeof entry.name === 'string').map(entry => ({
    name: entry.name,
    label: typeof entry.label === 'string' ? entry.label : typeof entry.title === 'string' ? entry.title : entry.name,
    required: entry.required === true || entry.required === 1 || entry.required === '1',
    placeholder: typeof entry.placeholder === 'string' ? entry.placeholder : '',
  }))
  return normalized.length ? JSON.stringify(normalized, null, 2) : undefined
}

async function bind() {
  if (!selection.value) return
  busy.value = true
  error.value = ''
  try {
    const code = selection.value
    const data = asObject(await merchant<unknown>(props.session, 'upstream/items/' + encodeURIComponent(code)))
    const defaults = asObject(data.price_selection)
    const race = defaults.race ?? data.race
    const sku = asObject(defaults.sku)
    const widget = data.widget ?? asObject(data.config).widget
    emit('bind', {
      code, race: typeof race === 'string' ? race : '',
      sku: Object.values(sku).every(option => typeof option === 'string') && Object.keys(sku).length ? JSON.stringify(sku) : '',
      fields: fields(widget),
    })
    opened.value = false
  } catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}
</script>

<template>
  <div class="upstream-binding">
    <button v-if="!opened" type="button" class="button secondary" @click="load">从上游目录绑定</button>
    <template v-else>
      <p v-if="error" class="field-error" role="alert">{{ error }}</p>
      <p v-else-if="busy" role="status">正在读取上游商品…</p>
      <label v-if="items.length">选择上游商品
        <select v-model="selection" class="field-control" :disabled="busy">
          <option value="">请选择</option>
          <option v-for="item in items" :key="item.code" :value="item.code">{{ item.name }}</option>
        </select>
      </label>
      <div class="binding-actions">
        <button type="button" class="button primary" :disabled="!selection || busy" @click="bind">应用绑定</button>
        <button v-if="error" type="button" class="button secondary" :disabled="busy" @click="load">重试</button>
        <button type="button" class="button secondary" :disabled="busy" @click="opened = false">关闭</button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.upstream-binding { display: grid; gap: .5rem; grid-column: 1/-1; justify-items: start; }
.upstream-binding label { width: 100%; }
.binding-actions { display: flex; flex-wrap: wrap; gap: .5rem; }
</style>
