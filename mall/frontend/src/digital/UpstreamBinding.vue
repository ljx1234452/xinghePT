<script setup lang="ts">
import { computed, reactive, shallowRef, watch } from 'vue'
import type { MerchantSession } from '../product-api'
import { merchant, message } from './api'

const props = defineProps<{ session: MerchantSession }>()
const emit = defineEmits<{ bind: [binding: { code: string; race: string; sku: string; fields?: string }] }>()
type Entry = { code: string; name: string }
type RaceOption = { name: string; price?: string }
type SkuGroup = { name: string; options: string[] }
type OfficialStock = { count: number; deliveryWay: number; price: string | null }

const items = shallowRef<Entry[]>([])
const opened = shallowRef(false)
const busy = shallowRef(false)
const loadingDetail = shallowRef(false)
const loadingStock = shallowRef(false)
const error = shallowRef('')
const stockError = shallowRef('')
const selection = shallowRef('')
const detail = shallowRef<Record<string, unknown>>()
const selectedRace = shallowRef('')
const selectedSku = reactive<Record<string, string>>({})
const officialStock = shallowRef<OfficialStock>()

function entries(value: unknown): Entry[] {
  if (!Array.isArray(value)) return []
  return value.flatMap((item: { code?: unknown; name?: unknown; children?: unknown } | null) => {
    if (!item) return []
    if (typeof item.code === 'string' && typeof item.name === 'string') return [{ code: item.code, name: item.name }]
    return entries(item.children)
  })
}

function asObject(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {}
}

const raceOptions = computed<RaceOption[]>(() => {
  const data = detail.value
  if (!data) return []
  const category = asObject(asObject(data.config).category)
  const list = Object.entries(category).map(([name, price]) => ({
    name,
    price: typeof price === 'string' || typeof price === 'number' ? String(price) : undefined,
  }))
  if (list.length) return list
  const fallback = asObject(data.price_selection).race ?? data.race
  return typeof fallback === 'string' && fallback ? [{ name: fallback }] : []
})

const skuGroups = computed<SkuGroup[]>(() => {
  const data = detail.value
  if (!data) return []
  const rawSku = asObject(asObject(data.config).sku)
  return Object.entries(rawSku).flatMap(([name, value]) => {
    if (Array.isArray(value)) {
      const options = value.filter((item): item is string => typeof item === 'string' && item.length > 0)
      return options.length ? [{ name, options }] : []
    }
    const map = asObject(value)
    const options = Object.keys(map)
    return options.length ? [{ name, options }] : []
  })
})

const skuSnapshot = computed(() => Object.fromEntries(
  Object.entries(selectedSku).filter(([, value]) => typeof value === 'string' && value.length > 0),
))

async function load() {
  opened.value = true
  busy.value = true
  error.value = ''
  try { items.value = entries(await merchant<unknown>(props.session, 'upstream/items')) }
  catch (cause) { error.value = message(cause) }
  finally { busy.value = false }
}

watch(selection, async (code, _previous, onCleanup) => {
  let active = true
  onCleanup(() => { active = false })
  detail.value = undefined
  officialStock.value = undefined
  stockError.value = ''
  selectedRace.value = ''
  for (const key of Object.keys(selectedSku)) delete selectedSku[key]
  if (!code) return
  loadingDetail.value = true
  error.value = ''
  try {
    const data = asObject(await merchant<unknown>(props.session, 'upstream/items/' + encodeURIComponent(code)))
    if (!active) return
    detail.value = data
    const defaults = asObject(data.price_selection)
    const defaultRace = typeof defaults.race === 'string' ? defaults.race : typeof data.race === 'string' ? data.race : ''
    const races = raceOptions.value
    selectedRace.value = races.some(option => option.name === defaultRace) ? defaultRace : races[0]?.name ?? defaultRace
    const defaultSku = asObject(defaults.sku)
    for (const group of skuGroups.value) {
      const preset = defaultSku[group.name]
      selectedSku[group.name] = typeof preset === 'string' && group.options.includes(preset) ? preset : group.options[0] ?? ''
    }
    if (!skuGroups.value.length) {
      for (const [key, value] of Object.entries(defaultSku)) {
        if (typeof value === 'string') selectedSku[key] = value
      }
    }
  } catch (cause) {
    if (active) error.value = message(cause)
  } finally {
    if (active) loadingDetail.value = false
  }
})

watch(() => [selection.value, detail.value, selectedRace.value, JSON.stringify(skuSnapshot.value)] as const,
  async ([code, data, race], _previous, onCleanup) => {
    let active = true
    onCleanup(() => { active = false })
    officialStock.value = undefined
    stockError.value = ''
    if (!code || !data) return
    loadingStock.value = true
    try {
      const result = await merchant<OfficialStock>(props.session, 'upstream/inventory', 'POST', {
        code, race, sku: skuSnapshot.value,
      })
      if (active) officialStock.value = result
    } catch (cause) {
      if (active) stockError.value = message(cause)
    } finally {
      if (active) loadingStock.value = false
    }
  })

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

function bind() {
  const code = selection.value
  const data = detail.value
  if (!code || !data) return
  const skuEntries = Object.entries(skuSnapshot.value)
  const widget = data.widget ?? asObject(data.config).widget
  emit('bind', {
    code,
    race: selectedRace.value,
    sku: skuEntries.length ? JSON.stringify(Object.fromEntries(skuEntries)) : '',
    fields: fields(widget),
  })
  opened.value = false
}
</script>

<template>
  <div class="upstream-binding">
    <button v-if="!opened" type="button" class="button secondary" @click="load">从上游目录绑定</button>
    <template v-else>
      <p v-if="error" class="field-error" role="alert">{{ error }}</p>
      <p v-else-if="busy" role="status">正在读取上游商品…</p>
      <label v-if="items.length">选择上游商品
        <select v-model="selection" class="field-control" :disabled="busy || loadingDetail">
          <option value="">请选择</option>
          <option v-for="item in items" :key="item.code" :value="item.code">{{ item.name }}</option>
        </select>
      </label>
      <p v-if="loadingDetail" role="status">正在读取该商品的可选款式…</p>
      <label v-if="raceOptions.length">选择上游款式 / 类别
        <select v-model="selectedRace" class="field-control" :disabled="loadingDetail">
          <option v-for="option in raceOptions" :key="option.name" :value="option.name">
            {{ option.price ? `${option.name}（拿货 ¥${option.price}）` : option.name }}
          </option>
        </select>
      </label>
      <label v-for="group in skuGroups" :key="group.name">选择上游规格：{{ group.name }}
        <select v-model="selectedSku[group.name]" class="field-control" :disabled="loadingDetail">
          <option v-for="option in group.options" :key="option" :value="option">{{ option }}</option>
        </select>
      </label>
      <p v-if="loadingStock" class="stock-status" role="status">正在查询官方实时库存…</p>
      <p v-else-if="stockError" class="field-error" role="alert">官方库存查询失败：{{ stockError }}</p>
      <p v-else-if="officialStock" class="stock-status" :class="{ empty: officialStock.count <= 0 }">
        <strong v-if="officialStock.count > 0">官方有货（余 {{ officialStock.count }} 件）</strong>
        <strong v-else>官方暂时缺货（0 件）</strong>
        <span v-if="officialStock.deliveryWay === 0"> · 自动发货</span>
        <span v-else-if="officialStock.deliveryWay === 1"> · 人工发货</span>
        <span v-if="officialStock.price"> · 拿货 ¥{{ officialStock.price }}</span>
      </p>
      <div class="binding-actions">
        <button type="button" class="button primary" :disabled="!selection || !detail || busy || loadingDetail" @click="bind">应用绑定</button>
        <button v-if="error" type="button" class="button secondary" :disabled="busy" @click="load">重试</button>
        <button type="button" class="button secondary" :disabled="busy" @click="opened = false">关闭</button>
      </div>
    </template>
  </div>
</template>

<style scoped>
.upstream-binding { display: grid; gap: .5rem; grid-column: 1/-1; justify-items: start; }
.upstream-binding label { width: 100%; }
.stock-status { margin: 0; font-size: .92rem; color: #1d5b34; }
.stock-status.empty { color: #b42318; }
.binding-actions { display: flex; flex-wrap: wrap; gap: .5rem; }
</style>
