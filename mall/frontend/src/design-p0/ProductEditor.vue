<script setup lang="ts">
/**
 * B 端商品新建与编辑表单组件：
 * - 单款/多款式（最多 20 款）双模式切换：多款式下自动聚合最低/最高售价与总库存（校验总库存不溢出 32 位有符号整数）；
 * - 金额换算：表单以“元”字符串编辑，提交前精确解析为整数“分”（priceCents）；
 * - 图片处理：校验文件体积（<= 1MB）与文件头魔数（JPG/PNG/WebP）后转为 Data URL，支持款式独立配图或回退主封面；
 * - 并发冲突与脏状态保护：向父级实时同步 dirty / pendingImage 状态以拦截误离开，遇 409 版本冲突时保留用户输入并提示重载核对。
 */
import { computed, nextTick, reactive, shallowRef, useTemplateRef, watch } from 'vue'
import ProductImage from '../ProductImage.vue'
import { formatPrice } from '../format-price'
import type { Product, ProductInput, ProductVariant } from './model'
import type { MerchantSession } from '../product-api'
import { modeNames, type DeliveryKind, type DeliveryMode } from '../digital/api'
import { parseDigitalGuide } from '../digital/digital-guide'
import UpstreamBinding from '../digital/UpstreamBinding.vue'

type Field = 'name' | 'price' | 'stock' | 'imageUrl' | 'description'
type FieldErrors = Record<string, string | undefined>
type SaveAction = 'save' | 'publish'
type VariantField = 'name' | 'price' | 'stock' | 'imageUrl'
type VariantDraft = { key: number; id?: string; warrantyTag: string; badgeText: string; deliveryMode: DeliveryMode | '';
  deliveryKind: DeliveryKind; upstreamCode: string; upstreamRace: string; upstreamSkuJson: string; buyerFieldsJson: string }
  & Record<VariantField, string>
type VariantErrors = Partial<Record<VariantField, string>>

const props = defineProps<{
  product?: Product
  busy: boolean
  error?: string
  conflict?: boolean
  fieldErrors?: FieldErrors
  session?: MerchantSession
}>()

const emit = defineEmits<{
  save: [input: ProductInput]
  cancel: []
  reload: []
  dirty: [value: boolean]
  pendingImage: [value: boolean]
}>()

const rechargeModes = { upstream_api: modeNames.upstream_api, manual: modeNames.manual }
const automaticStockMode = (mode: DeliveryMode | '') => mode !== 'manual'
const productStockIsAutomatic = computed(() => draft.productType === 'digital' && automaticStockMode(draft.deliveryMode))
const maxStock = 2_147_483_647
const maxPriceCents = 999_999_999
const maxCoverBytes = 1024 * 1024
const maxVariants = 20
const currency = (cents: number) => (cents / 100).toFixed(2)
const form = useTemplateRef<HTMLFormElement>('form')
const numberInput = useTemplateRef<HTMLInputElement>('numberInput')
const draft = reactive({
  name: '',
  price: '',
  stock: '',
  imageUrl: '',
  description: '',
  productType: 'physical' as 'physical' | 'digital',
  categoryName: '',
  warrantyTag: '',
  usageGuide: '',
  deliveryMode: 'local_then_upstream' as DeliveryMode,
})
const saved = shallowRef({ ...draft })
const variantMode = shallowRef(false)
const variants = reactive<VariantDraft[]>([])
const savedVariants = shallowRef<VariantDraft[]>([])
const localErrors = reactive<FieldErrors>({})
const editedFields = reactive(new Set<Field>())
const variantErrors = reactive<Record<number, VariantErrors>>({})
const editedVariantFields = reactive(new Set<string>())
const variantStructureChanged = shallowRef(false)
const variantFormError = shallowRef('')
const readingImage = shallowRef<number | 'cover' | null>(null)
const copyMessage = shallowRef('')
const action = shallowRef<SaveAction>('save')
let nextVariantKey = 0
let imageReadVersion = 0

// 深度比对基础字段、款式模式与子款式顺序/内容，精准驱动离开页面前的未保存拦截
const dirty = computed(() => Object.keys(draft).some(
  key => draft[key as keyof typeof draft] !== saved.value[key as keyof typeof draft],
) || variantMode.value !== (savedVariants.value.length > 0) || (variantMode.value && (
  variants.length !== savedVariants.value.length || variants.some((variant, index) => {
    const original = savedVariants.value[index]
    return JSON.stringify(variant) !== JSON.stringify(original)
  })
)))
const pending = computed(() => props.busy || readingImage.value !== null)
const displayName = computed(() => draft.name.trim())
const guideStatus = computed(() => {
  const raw = draft.usageGuide.trim()
  if (!raw) return '未填写（支持纯文本或 digital_guide_v1 结构化 JSON）'
  const parsed = parseDigitalGuide(raw)
  if (parsed) return `已识别结构化详情：${parsed.sections.length} 个分节`
  return raw.startsWith('{') ? 'JSON 格式未完整匹配 digital_guide_v1，将按纯文本展示' : '纯文本模式'
})
const variantPrices = computed(() => variants.map(variant => parseAmount(variant.price)))
const variantStock = computed(() => variants.map(variant => parseStock(variant.stock)))
// 多款式模式下商品基准价取所有款式的最低价，最高价用于实时预览区间展示
const amount = computed(() => variantMode.value ? boundPrice(variantPrices.value, Math.min) : parseAmount(draft.price))
const maximumAmount = computed(() => variantMode.value ? boundPrice(variantPrices.value, Math.max) : amount.value)
// 多款式模式下总库存为各款式库存之和，且总和不得超过后端 INT32 上限
const stock = computed(() => {
  if (!variantMode.value) return parseStock(draft.stock)
  const quantities = variantStock.value
  if (!quantities.length || !quantities.every(quantity => quantity !== null)) return null
  const count = quantities.reduce((total, quantity) => total + quantity, 0)
  return count <= maxStock ? count : null
})
const previewPrice = computed(() => {
  const low = amount.value
  const high = maximumAmount.value
  if (low === null || high === null) return '¥ —'
  return low === high ? formatPrice(low) : `${formatPrice(low)}–${formatPrice(high)}`
})
const previewImage = computed(() => draft.imageUrl || (variantMode.value ? variants.find(row => row.imageUrl)?.imageUrl : '') || '')
const variantIssue = computed(() => variantFormError.value || (!variantStructureChanged.value && props.fieldErrors?.variants))
const stockMessage = computed(() => {
  if (stock.value === null && productStockIsAutomatic.value) return '自动计算'
  if (stock.value === null) return '待填写库存'
  return stock.value === 0 ? '缺货' : '库存 ' + stock.value.toLocaleString('zh-CN') + ' 件'
})
const saveLabel = computed(() => {
  if (props.busy && action.value === 'save') return '正在保存…'
  return props.product ? '保存修改' : '保存草稿'
})
const publicationHelp = computed(() => {
  if (props.product?.published) return '保存后商品继续对顾客可见。'
  if (stock.value === 0) return '上架后顾客可查看商品，并会看到缺货提示。'
  return '保存草稿后可从商家后台预览，上架后顾客即可查看。'
})

// 当传入的商品 ID 或乐观锁版本号变化（例如冲突后点击“重新加载商品”）时，重置草稿快照与校验状态
watch(() => [props.product?.id, props.product?.revision], () => {
  const product = props.product
  imageReadVersion++
  readingImage.value = null
  Object.assign(draft, {
    name: product?.name ?? '',
    price: product ? currency(product.priceCents) : '',
    stock: product ? String(product.stock) : '',
    imageUrl: product?.imageUrl ?? '',
    description: product?.description ?? '',
    productType: product?.productType ?? 'physical',
    categoryName: product?.categoryName ?? 'AI 会员',
    warrantyTag: product?.warrantyTag ?? '',
    usageGuide: product?.usageGuide ?? '',
    deliveryMode: product?.deliveryMode ?? 'local_then_upstream',
  })
  saved.value = { ...draft }
  const restored = (product?.variants ?? []).map(variant => makeVariant({
    id: variant.id, name: variant.name, price: currency(variant.priceCents),
    stock: String(variant.stock), imageUrl: variant.imageUrl ?? '',
    warrantyTag: variant.warrantyTag ?? '', badgeText: variant.badgeText ?? '',
    deliveryMode: variant.deliveryMode ?? '', deliveryKind: variant.deliveryKind ?? 'card_secret',
    upstreamCode: variant.upstreamCode ?? '', upstreamRace: variant.upstreamRace ?? '',
    upstreamSkuJson: variant.upstreamSkuJson ?? '', buyerFieldsJson: variant.buyerFieldsJson ?? '',
  }))
  variants.splice(0, variants.length, ...restored)
  savedVariants.value = restored.map(variant => ({ ...variant }))
  variantMode.value = restored.length > 0
  variantFormError.value = ''
  variantStructureChanged.value = false
  for (const field of Object.keys(localErrors)) delete localErrors[field]
  for (const key of Object.keys(variantErrors)) delete variantErrors[Number(key)]
  editedFields.clear()
  editedVariantFields.clear()
  copyMessage.value = ''
}, { immediate: true })
watch(dirty, value => emit('dirty', value), { flush: 'sync' })
watch(readingImage, value => emit('pendingImage', value !== null), { flush: 'sync' })
watch(() => props.fieldErrors, () => {
  editedFields.clear()
  editedVariantFields.clear()
  variantStructureChanged.value = false
})

function makeVariant(values: Partial<Omit<VariantDraft, 'key'>> = {}): VariantDraft {
  return { key: nextVariantKey++, name: '', price: '', stock: '', imageUrl: '', warrantyTag: '', badgeText: '',
    deliveryMode: '', deliveryKind: 'card_secret', upstreamCode: '', upstreamRace: '', upstreamSkuJson: '', buyerFieldsJson: '', ...values }
}

function changeProductType() {
  if (draft.productType === 'digital') setVariantMode(true)
}

function variantModeFor(variant: VariantDraft): DeliveryMode {
  const mode = variant.deliveryMode || draft.deliveryMode
  return variant.deliveryKind === 'direct_recharge' && !(mode in rechargeModes) ? 'upstream_api' : mode
}

function changeDeliveryKind(variant: VariantDraft) {
  if (variant.deliveryKind === 'direct_recharge' && variant.deliveryMode && !(variant.deliveryMode in rechargeModes)) {
    variant.deliveryMode = ''
  }
}

function bindVariant(variant: VariantDraft, value: { code: string; race: string; sku: string; fields?: string }) {
  variant.upstreamCode = value.code
  variant.upstreamRace = value.race
  variant.upstreamSkuJson = value.sku
  if (value.fields) variant.buyerFieldsJson = value.fields
}

function boundPrice(values: (number | null)[], bound: (...values: number[]) => number) {
  return values.length && values.every(value => value !== null) ? bound(...values) : null
}

/** 切换单款/多款式模式：首次切入多款式时继承当前单款价格与库存生成首行；切回单款时回填聚合最低价与总库存 */
function setVariantMode(multiple: boolean) {
  if (pending.value || variantMode.value === multiple) return
  if (multiple && !variants.length) {
    variants.push(makeVariant({ name: props.product ? '默认款' : '', price: draft.price, stock: draft.stock }))
  }
  if (!multiple) {
    if (parseAmount(draft.price) === null && amount.value !== null) draft.price = currency(amount.value)
    if (parseStock(draft.stock) === null && stock.value !== null) draft.stock = String(stock.value)
  }
  variantMode.value = multiple
  variantFormError.value = ''
  clearError('price')
  clearError('stock')
}

function addVariant() {
  if (pending.value || variants.length >= maxVariants) return
  const row = makeVariant()
  variants.push(row)
  variantStructureChanged.value = true
  variantFormError.value = ''
  void nextTick(() => form.value?.querySelector<HTMLInputElement>(`#p0-variant-${row.key}-name`)?.focus())
}

function removeVariant(row: VariantDraft) {
  if (pending.value || variants.length <= 1) return
  const index = variants.findIndex(variant => variant.key === row.key)
  if (index === -1) return
  variants.splice(index, 1)
  delete variantErrors[row.key]
  variantStructureChanged.value = true
  variantFormError.value = ''
  const neighbor = variants[Math.min(index, variants.length - 1)]
  void nextTick(() => form.value?.querySelector<HTMLInputElement>(`#p0-variant-${neighbor.key}-name`)?.focus())
}

function variantFieldError(row: VariantDraft, index: number, field: VariantField) {
  return variantErrors[row.key]?.[field] || (!variantStructureChanged.value
    && !editedVariantFields.has(`${row.key}-${field}`) && props.fieldErrors?.[`variants[${index}].${field}`]) || undefined
}

function clearVariantError(row: VariantDraft, field: VariantField) {
  if (variantErrors[row.key]) delete variantErrors[row.key][field]
  editedVariantFields.add(`${row.key}-${field}`)
  variantFormError.value = ''
}

/** 将“元”文本解析为正整数“分”（0.01 ~ 9,999,999.99 元），非法输入返回 null */
function parseAmount(value: string): number | null {
  const normalized = value.trim()
  if (!/^(?:\d+(?:\.\d{1,2})?|\.\d{1,2})$/.test(normalized)) return null
  const [yuan, fraction = ''] = normalized.split('.')
  const cents = Number(yuan) * 100 + Number(fraction.padEnd(2, '0'))
  return cents > 0 && cents <= maxPriceCents ? cents : null
}

function parseStock(value: string): number | null {
  const normalized = value.trim()
  const quantity = Number(normalized)
  return /^\d+$/.test(normalized) && quantity <= maxStock ? quantity : null
}

function fieldError(field: Field) {
  return localErrors[field] || (!editedFields.has(field) && props.fieldErrors?.[field]) || undefined
}

function clearError(field: Field) {
  delete localErrors[field]
  editedFields.add(field)
}

async function copyProductNo() {
  const number = props.product?.productNo
  if (number === undefined) return
  try {
    await navigator.clipboard.writeText(String(number))
    copyMessage.value = '已复制商品编号'
  } catch {
    numberInput.value?.focus()
    numberInput.value?.select()
    copyMessage.value = '已选中商品编号，请按 Ctrl 或 Command + C 复制。'
  }
}

/** 通过读取文件前 12 字节魔数识别真实图片 MIME 类型，防止伪造扩展名上传 */
function detectImageType(header: Uint8Array) {
  const startsWith = (bytes: number[]) => bytes.every((byte, index) => header[index] === byte)
  if (startsWith([0xff, 0xd8, 0xff])) return 'image/jpeg'
  if (startsWith([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])) return 'image/png'
  const text = String.fromCharCode(...header)
  if (text.startsWith('RIFF') && text.slice(8) === 'WEBP') return 'image/webp'
  return ''
}

function readImage(blob: Blob) {
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result))
    reader.onerror = () => reject(reader.error)
    reader.readAsDataURL(blob)
  })
}

async function chooseImage(event: Event, variant?: VariantDraft) {
  const input = event.currentTarget as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || pending.value) return

  if (variant) clearVariantError(variant, 'imageUrl')
  else clearError('imageUrl')
  const version = ++imageReadVersion
  function rejectImage(message: string) {
    if (version !== imageReadVersion) return
    if (variant) variantErrors[variant.key] = { ...variantErrors[variant.key], imageUrl: message }
    else localErrors.imageUrl = message
  }
  if (file.size > maxCoverBytes) {
    rejectImage('图片需小于或等于 1 MB。')
    return
  }

  readingImage.value = variant?.key ?? 'cover'
  try {
    const header = new Uint8Array(await file.slice(0, 12).arrayBuffer())
    const mime = detectImageType(header)
    if (!mime) {
      rejectImage('请选择 JPG、PNG 或 WebP 图片。')
      return
    }
    const image = await readImage(file.slice(0, file.size, mime))
    if (version === imageReadVersion) (variant ?? draft).imageUrl = image
  } catch {
    rejectImage('图片读取失败，请重新选择。')
  } finally {
    if (version === imageReadVersion) readingImage.value = null
  }
}

function removeImage(variant?: VariantDraft) {
  if (variant) clearVariantError(variant, 'imageUrl')
  else clearError('imageUrl')
  const target = variant ?? draft
  target.imageUrl = ''
}

/** 校验全部子款式：检查名称非空且大小写不敏感唯一、单价与库存合法，以及款式总库存不越界 */
function validateVariants(): { items: ProductVariant[]; firstInvalid?: string } {
  const items: ProductVariant[] = []
  let firstInvalid: string | undefined
  const seenNames = new Set<string>()
  const fields = ['name', 'price', 'stock'] as const
  variants.forEach((variant, index) => {
    const name = variant.name.trim()
    const normalizedName = name.toLowerCase()
    const priceCents = variantPrices.value[index]
    const quantity = variantStock.value[index]
    const errors: VariantErrors = {}
    if (!name || name.length > 80) errors.name = '请输入 1–80 个字符的款式名称。'
    else if (seenNames.has(normalizedName)) errors.name = '款式名称已存在。'
    seenNames.add(normalizedName)
    if (priceCents === null) errors.price = '请输入 0.01–9,999,999.99 元，最多两位小数。'
    const automatic = draft.productType === 'digital' && automaticStockMode(variant.deliveryMode || draft.deliveryMode)
    if (quantity === null && !automatic) errors.stock = '请输入 0–2,147,483,647 的整数。'
    for (const field of fields) clearVariantError(variant, field)
    variantErrors[variant.key] = { ...variantErrors[variant.key], ...errors }
    const invalid = fields.find(field => errors[field])
    if (invalid) firstInvalid ??= `#p0-variant-${variant.key}-${invalid}`
    if (priceCents !== null && (quantity !== null || automatic)) {
      const digital = draft.productType === 'digital' ? {
        warrantyTag: variant.warrantyTag, badgeText: variant.badgeText, deliveryMode: variantModeFor(variant),
        deliveryKind: variant.deliveryKind, upstreamCode: variant.upstreamCode, upstreamRace: variant.upstreamRace,
        upstreamSkuJson: variant.upstreamSkuJson, buyerFieldsJson: variant.buyerFieldsJson,
      } : {}
      items.push({ id: variant.id, name, priceCents, stock: quantity ?? 0, imageUrl: variant.imageUrl, ...digital })
    }
  })
  const hasAutomaticVariants = draft.productType === 'digital'
    && variants.some(variant => automaticStockMode(variant.deliveryMode || draft.deliveryMode))
  if (!firstInvalid && stock.value === null && !hasAutomaticVariants) {
    variantFormError.value = '所有款式的库存总和不能超过 2,147,483,647 件。'
    firstInvalid = '#p0-variants-error'
  }
  return { items, firstInvalid }
}

/** 表单提交入口：执行前端全量校验并聚焦首个错误项；通过后根据触发按钮（保存草稿 vs 保存并上架）组装 ProductInput */
function submit(event: SubmitEvent) {
  if (pending.value || props.conflict) return
  const errors: FieldErrors = {}
  const name = displayName.value
  const priceCents = amount.value
  const stockCount = stock.value

  if (name.length < 1 || name.length > 80) errors.name = '请输入 1–80 个字符的商品名称。'
  if (!variantMode.value && priceCents === null) errors.price = '请输入 0.01–9,999,999.99 元，最多两位小数。'
  if (!variantMode.value && stockCount === null && !productStockIsAutomatic.value) errors.stock = '请输入 0–2,147,483,647 的整数。'
  if (draft.description.length > 500) errors.description = '商品简介最多 500 个字符。'

  const fields: Field[] = ['name', 'description', 'price', 'stock']
  for (const field of fields) clearError(field)
  Object.assign(localErrors, errors)
  const variantValidation = variantMode.value ? validateVariants() : { items: [] }
  const firstInvalid = fields.find(field => errors[field])
  const invalidInput = firstInvalid ? `[name="${firstInvalid}"]` : variantValidation.firstInvalid
  if (invalidInput) {
    void nextTick(() => form.value?.querySelector<HTMLElement>(invalidInput)?.focus())
    return
  }

  if (priceCents === null || (stockCount === null && !productStockIsAutomatic.value)) return
  action.value = event.submitter instanceof HTMLButtonElement && event.submitter.value === 'publish' ? 'publish' : 'save'
  emit('save', {
    name,
    priceCents,
    stock: stockCount ?? 0,
    imageUrl: draft.imageUrl,
    description: draft.description.trim(),
    published: action.value === 'publish' || Boolean(props.product?.published),
    variants: variantValidation.items,
    productType: draft.productType, categoryName: draft.categoryName, warrantyTag: draft.warrantyTag,
    usageGuide: draft.usageGuide, deliveryMode: draft.productType === 'digital' ? draft.deliveryMode : undefined,
  })
}
</script>

<template>
  <div class="editor-page">
    <header class="editor-heading">
      <button class="editor-return" type="button" :disabled="busy" @click="emit('cancel')">
        <svg width="16" height="16" viewBox="0 0 16 16" fill="none" aria-hidden="true">
          <path d="M10 3.5 5.5 8l4.5 4.5M6 8h7" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round" />
        </svg>
        返回商品列表
      </button>
      <h1>{{ product ? '编辑商品' : '新增商品' }}</h1>
    </header>

    <div v-if="error || conflict" class="editor-alert" :class="{ 'editor-conflict': conflict }" role="alert">
      <div>
        <strong>{{ conflict ? '商品已在其他会话更新' : '保存失败' }}</strong>
        <p>{{ error || '本次修改尚未保存。请先重新加载商品，核对最新内容后再提交。' }}</p>
      </div>
      <button v-if="conflict" class="button secondary" type="button" :disabled="pending" @click="emit('reload')">
        重新加载商品
      </button>
    </div>

    <form ref="form" class="editor-layout" novalidate :aria-busy="pending" @submit.prevent="submit">
      <div class="editor-fields">
        <section v-if="product" class="product-identity" aria-label="商品状态与编号">
          <div class="identity-status">
            <span class="meta-label">当前状态</span>
            <span class="editor-status" :class="{ 'editor-status-live': product.published }">
              {{ product.published ? '已上架' : '未上架' }}
            </span>
          </div>
          <div v-if="product.productNo !== undefined" class="identity-number">
            <label class="meta-label" for="p0-product-no">商品编号</label>
            <div class="id-controls">
              <input id="p0-product-no" ref="numberInput" class="id-input" type="text" readonly :value="product.productNo" />
              <button class="id-copy" type="button" @click="copyProductNo">复制编号</button>
            </div>
            <span v-if="copyMessage" class="copy-feedback" role="status">{{ copyMessage }}</span>
          </div>
        </section>

        <section class="editor-card" aria-labelledby="p0-basic-heading">
          <h2 id="p0-basic-heading">基础信息</h2>
          <div class="editor-card-content">
            <label class="digital-editor-field">商品类型
              <select v-model="draft.productType" class="field-control" :disabled="pending" @change="changeProductType">
                <option value="physical">实物商品</option><option value="digital">数字商品</option>
              </select>
            </label>
            <fieldset v-if="draft.productType === 'digital'" class="digital-editor-fields" :disabled="pending">
              <legend>数字商品展示与交付</legend>
              <label>商品分组 <input v-model="draft.categoryName" class="field-control" maxlength="40" /></label>
              <label>质保标签 <input v-model="draft.warrantyTag" class="field-control" maxlength="40" /></label>
              <label>默认发货方式
                <select v-model="draft.deliveryMode" class="field-control">
                  <option v-for="(title, mode) in modeNames" :key="mode" :value="mode">{{ title }}</option>
                </select>
              </label>
              <label class="digital-editor-wide">使用说明 / 结构化详情
                <textarea v-model="draft.usageGuide" class="field-control" rows="5" maxlength="50000" />
                <span class="field-hint">{{ guideStatus }}</span>
              </label>
            </fieldset>
            <div class="editor-field">
              <div class="field-label">
                <label for="p0-product-name">商品名称 <span class="required" aria-hidden="true">*</span></label>
                <span class="character-count" aria-hidden="true">{{ displayName.length }} / 80</span>
              </div>
              <input
                id="p0-product-name" v-model="draft.name" class="field-control" name="name" type="text"
                placeholder="例如 云灰鼠标垫" required :disabled="busy"
                :aria-invalid="fieldError('name') ? true : undefined"
                :aria-describedby="fieldError('name') ? 'p0-name-error' : undefined" @input="clearError('name')"
              />
              <p v-if="fieldError('name')" id="p0-name-error" class="field-error">{{ fieldError('name') }}</p>
            </div>

            <div class="editor-field">
              <label class="field-label" for="p0-product-cover">
                <span>商品封面 <span class="optional">可选</span></span>
              </label>
              <div class="cover-controls">
                <div class="cover-thumb"><ProductImage :src="draft.imageUrl" alt="商品封面" /></div>
                <div class="cover-actions">
                  <input
                    id="p0-product-cover" class="cover-file" name="imageUrl" type="file"
                    accept="image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp"
                    :disabled="pending" :aria-invalid="fieldError('imageUrl') ? true : undefined"
                    :aria-describedby="fieldError('imageUrl') ? 'p0-cover-hint p0-cover-error' : 'p0-cover-hint'"
                    @change="chooseImage"
                  />
                  <label for="p0-product-cover" class="button secondary">
                    {{ readingImage === 'cover' ? '正在读取…' : draft.imageUrl ? '更换封面' : '选择封面' }}
                  </label>
                  <button v-if="draft.imageUrl" class="button ghost" type="button" :disabled="pending" @click="removeImage()">
                    移除
                  </button>
                  <p id="p0-cover-hint" class="field-hint cover-hint">单张 JPG、PNG 或 WebP，最大 1 MB</p>
                </div>
              </div>
              <p v-if="fieldError('imageUrl')" id="p0-cover-error" class="field-error" role="alert">{{ fieldError('imageUrl') }}</p>
            </div>

            <div class="editor-field">
              <div class="field-label">
                <label for="p0-product-description">商品简介 <span class="optional">可选</span></label>
                <span class="character-count" aria-hidden="true">{{ draft.description.length }} / 500</span>
              </div>
              <textarea
                id="p0-product-description" v-model="draft.description" class="field-control field-textarea"
                name="description" rows="3" placeholder="简要介绍商品特色或用途" :disabled="busy"
                :aria-invalid="fieldError('description') ? true : undefined"
                :aria-describedby="fieldError('description') ? 'p0-description-error' : undefined"
                @input="clearError('description')"
              ></textarea>
              <p v-if="fieldError('description')" id="p0-description-error" class="field-error">{{ fieldError('description') }}</p>
            </div>
          </div>
        </section>

        <section class="editor-card" aria-labelledby="p0-price-heading">
          <h2 id="p0-price-heading">定价与库存</h2>
          <fieldset class="sale-mode" :disabled="pending || draft.productType === 'digital'">
            <legend>商品款式</legend>
            <div class="sale-mode-options">
              <label class="sale-mode-option">
                <input type="radio" name="pricingMode" :checked="!variantMode" @change="setVariantMode(false)" />
                <span>单款</span>
              </label>
              <label class="sale-mode-option">
                <input type="radio" name="pricingMode" :checked="variantMode" @change="setVariantMode(true)" />
                <span>多款式</span>
              </label>
            </div>
          </fieldset>
          <p v-if="!variantMode && savedVariants.length" class="mode-change-hint">
            保存为单款后，原有款式会被移除。售价和库存以此处填写为准。
          </p>
          <div v-if="!variantMode" class="editor-card-content number-fields">
            <div class="editor-field">
              <label class="field-label" for="p0-product-price">
                <span>售价（元） <span class="required" aria-hidden="true">*</span></span>
              </label>
              <input
                id="p0-product-price" v-model="draft.price" class="field-control" name="price"
                type="text" inputmode="decimal" placeholder="39.90" required :disabled="busy"
                :aria-invalid="fieldError('price') ? true : undefined"
                :aria-describedby="fieldError('price') ? 'p0-price-error' : 'p0-price-hint'" @input="clearError('price')"
              />
              <p v-if="fieldError('price')" id="p0-price-error" class="field-error">{{ fieldError('price') }}</p>
              <p v-else id="p0-price-hint" class="field-hint">支持两位小数，最低 0.01 元</p>
            </div>
            <div class="editor-field">
              <label class="field-label" for="p0-product-stock">
                <span>库存（件） <span class="required" aria-hidden="true">*</span></span>
              </label>
              <input
                id="p0-product-stock" v-model="draft.stock" class="field-control" name="stock"
                type="text" inputmode="numeric" placeholder="自动计算" required :disabled="busy || (draft.productType === 'digital' && automaticStockMode(draft.deliveryMode))"
                :aria-invalid="fieldError('stock') ? true : undefined"
                :aria-describedby="fieldError('stock') ? 'p0-stock-error' : 'p0-stock-hint'" @input="clearError('stock')"
              />
              <p v-if="fieldError('stock')" id="p0-stock-error" class="field-error">{{ fieldError('stock') }}</p>
              <p v-else id="p0-stock-hint" class="field-hint">{{ draft.productType === 'digital' && automaticStockMode(draft.deliveryMode) ? '库存由真实卡密与上游库存自动计算' : '填写 0 时显示缺货' }}</p>
            </div>
          </div>
          <div v-else class="editor-card-content variant-section">
            <p class="field-hint">每个款式可单独设置售价、库存和照片。未上传照片的款式使用商品封面。</p>
            <div class="variant-list">
              <fieldset v-for="(variant, index) in variants" :key="variant.key" class="variant-card" :disabled="busy">
                <legend class="variant-legend">款式 {{ index + 1 }}</legend>
                <div class="variant-card-content">
                  <div class="editor-field variant-photo">
                    <div class="cover-thumb"><ProductImage :src="variant.imageUrl || draft.imageUrl" :alt="`款式 ${index + 1} 照片`" /></div>
                    <div class="variant-photo-actions">
                      <input
                        :id="`p0-variant-${variant.key}-image`" class="cover-file" type="file"
                        accept="image/jpeg,image/png,image/webp,.jpg,.jpeg,.png,.webp" :disabled="pending"
                        :aria-label="`款式 ${index + 1} 照片`"
                        :aria-invalid="variantFieldError(variant, index, 'imageUrl') ? true : undefined"
                        :aria-describedby="variantFieldError(variant, index, 'imageUrl') ? `p0-variant-${variant.key}-image-error` : undefined"
                        @change="chooseImage($event, variant)"
                      />
                      <label :for="`p0-variant-${variant.key}-image`" class="button secondary">
                        {{ readingImage === variant.key ? '读取中…' : variant.imageUrl ? '更换照片' : '添加照片' }}
                      </label>
                      <button v-if="variant.imageUrl" type="button" class="button ghost" :disabled="pending"
                        :aria-label="`移除款式 ${index + 1} 照片`" @click="removeImage(variant)">移除</button>
                    </div>
                    <p v-if="variantFieldError(variant, index, 'imageUrl')" :id="`p0-variant-${variant.key}-image-error`" class="field-error" role="alert">
                      {{ variantFieldError(variant, index, 'imageUrl') }}
                    </p>
                  </div>
                  <div class="variant-fields">
                    <div class="editor-field variant-name">
                      <label :for="`p0-variant-${variant.key}-name`" class="field-label">款式名称</label>
                      <input
                        :id="`p0-variant-${variant.key}-name`" v-model="variant.name" type="text" class="field-control"
                        placeholder="例如 雾蓝" required :aria-invalid="variantFieldError(variant, index, 'name') ? true : undefined"
                        :aria-describedby="variantFieldError(variant, index, 'name') ? `p0-variant-${variant.key}-name-error` : undefined"
                        @input="clearVariantError(variant, 'name')"
                      />
                      <p v-if="variantFieldError(variant, index, 'name')" :id="`p0-variant-${variant.key}-name-error`" class="field-error">
                        {{ variantFieldError(variant, index, 'name') }}
                      </p>
                    </div>
                    <div class="editor-field">
                      <label :for="`p0-variant-${variant.key}-price`" class="field-label">售价（元）</label>
                      <input
                        :id="`p0-variant-${variant.key}-price`" v-model="variant.price" type="text" inputmode="decimal"
                        class="field-control variant-number" placeholder="39.90" required
                        :aria-invalid="variantFieldError(variant, index, 'price') ? true : undefined"
                        :aria-describedby="variantFieldError(variant, index, 'price') ? `p0-variant-${variant.key}-price-error` : undefined"
                        @input="clearVariantError(variant, 'price')"
                      />
                      <p v-if="variantFieldError(variant, index, 'price')" :id="`p0-variant-${variant.key}-price-error`" class="field-error">
                        {{ variantFieldError(variant, index, 'price') }}
                      </p>
                    </div>
                    <div class="editor-field">
                      <label :for="`p0-variant-${variant.key}-stock`" class="field-label">库存（件）</label>
                      <input
                        :id="`p0-variant-${variant.key}-stock`" v-model="variant.stock" type="text" inputmode="numeric"
                        class="field-control variant-number" placeholder="自动计算" required
                        :disabled="draft.productType === 'digital' && automaticStockMode(variant.deliveryMode || draft.deliveryMode)"
                        :aria-invalid="variantFieldError(variant, index, 'stock') ? true : undefined"
                        :aria-describedby="variantFieldError(variant, index, 'stock') ? `p0-variant-${variant.key}-stock-error` : undefined"
                        @input="clearVariantError(variant, 'stock')"
                      />
                      <p v-if="variantFieldError(variant, index, 'stock')" :id="`p0-variant-${variant.key}-stock-error`" class="field-error">
                        {{ variantFieldError(variant, index, 'stock') }}
                      </p>
                      <p v-else-if="draft.productType === 'digital' && automaticStockMode(variant.deliveryMode || draft.deliveryMode)" class="field-hint">由真实卡密与上游库存自动计算</p>
                    </div>
                  </div>
                  <fieldset v-if="draft.productType === 'digital'" class="digital-editor-fields digital-editor-wide">
                    <legend>规格交付</legend>
                    <label>质保 <input v-model="variant.warrantyTag" class="field-control" maxlength="40" /></label>
                    <label>亮点标签 <input v-model="variant.badgeText" class="field-control" maxlength="24" /></label>
                    <label>交付类型
                      <select v-model="variant.deliveryKind" class="field-control" @change="changeDeliveryKind(variant)">
                        <option value="card_secret">卡密</option><option value="direct_recharge">直充</option>
                      </select>
                    </label>
                    <label>发货方式
                      <select v-model="variant.deliveryMode" class="field-control">
                        <option value="">{{ variant.deliveryKind === 'direct_recharge' && !(draft.deliveryMode in rechargeModes) ? '默认上游发货' : '跟随商品默认' }}</option>
                        <option v-for="(title, mode) in variant.deliveryKind === 'direct_recharge' ? rechargeModes : modeNames"
                          :key="mode" :value="mode">{{ title }}</option>
                      </select>
                    </label>
                    <p v-if="variantModeFor(variant) === 'local_then_upstream'" class="field-hint digital-editor-wide">
                      可售库存由商家维护。若要在本地卡密不足时采购，请绑定上游商品。
                    </p>
                    <template v-if="variantModeFor(variant) === 'upstream_api' || variantModeFor(variant) === 'local_then_upstream'">
                      <UpstreamBinding v-if="session" :session="session" @bind="bindVariant(variant, $event)" />
                      <label>上游商品对接码 <input v-model="variant.upstreamCode" class="field-control" maxlength="64" /></label>
                      <label>上游类别 <input v-model="variant.upstreamRace" class="field-control" maxlength="80" /></label>
                      <label class="digital-editor-wide">上游规格 JSON
                        <textarea v-model="variant.upstreamSkuJson" class="field-control" rows="2" placeholder='{"时长":"月付"}' maxlength="4000" />
                      </label>
                    </template>
                    <label class="digital-editor-wide">买家字段 JSON
                      <textarea v-model="variant.buyerFieldsJson" class="field-control" rows="3"
                        placeholder='[{"name":"email","label":"接收邮箱","required":true}]' maxlength="8000" />
                    </label>
                  </fieldset>
                  <button v-if="variants.length > 1" type="button" class="button ghost variant-remove" :disabled="pending"
                    :aria-label="`移除款式 ${index + 1}`" @click="removeVariant(variant)">移除款式</button>
                </div>
              </fieldset>
            </div>
            <button type="button" class="button secondary variant-add" :disabled="pending || variants.length >= maxVariants" @click="addVariant">
              <span aria-hidden="true">＋</span> 添加款式
            </button>
            <p v-if="variants.length >= maxVariants" class="field-hint">每个商品最多可添加 {{ maxVariants }} 个款式。</p>
            <p v-if="variantIssue" id="p0-variants-error" class="field-error" tabindex="-1" role="alert">{{ variantIssue }}</p>
          </div>
        </section>
      </div>

      <aside class="editor-card editor-preview" aria-labelledby="p0-inline-preview-heading">
        <div class="inline-preview-heading">
          <h2 id="p0-inline-preview-heading">表单预览</h2>
          <p>随表单更新，保存后可打开商家预览。</p>
        </div>
        <div class="inline-preview-content">
          <div class="inline-preview-image">
            <ProductImage :src="previewImage" alt="商品封面预览" />
            <span v-if="!previewImage" class="inline-image-label" aria-hidden="true">暂无封面</span>
          </div>
          <div class="inline-preview-info">
            <h3>{{ displayName || '商品名称' }}</h3>
            <p v-if="variantMode" class="inline-variant-count">{{ variants.length }} 个款式</p>
            <p class="inline-price">{{ previewPrice }}</p>
            <p class="inline-stock" :class="{ 'inline-out-of-stock': stock === 0 }">{{ stockMessage }}</p>
            <p v-if="draft.description.trim()" class="inline-description">{{ draft.description.trim() }}</p>
          </div>
        </div>
      </aside>

      <footer class="editor-footer">
        <p class="publication-help">{{ publicationHelp }}</p>
        <div class="editor-actions">
          <button class="button ghost" type="button" :disabled="busy" @click="emit('cancel')">取消</button>
          <button class="button" :class="product?.published ? 'primary' : 'secondary'" type="submit"
            value="save" :disabled="pending || conflict">{{ saveLabel }}</button>
          <button v-if="!product?.published" class="button primary" type="submit"
            value="publish" :disabled="pending || conflict">
            {{ busy && action === 'publish' ? '正在保存…' : '保存并上架' }}
          </button>
        </div>
      </footer>
    </form>
  </div>
</template>

<style scoped>
.editor-page { max-width: 72rem; margin-inline: auto; }
.editor-heading { margin-bottom: clamp(1.2rem, 2.6vw, 1.65rem); }
.editor-heading h1 {
  margin: .45rem 0 0;
  color: var(--ink);
  font-size: clamp(1.6rem, 3vw, 2rem);
  font-weight: 730;
  line-height: 1.3;
}
.editor-return,
.id-copy {
  border: 0;
  padding: 0;
  color: var(--blue);
  background: transparent;
  font: inherit;
  font-size: .875rem;
  font-weight: 600;
  cursor: pointer;
}
.editor-return { display: inline-flex; align-items: center; gap: .45rem; min-height: 2.15rem; }
.editor-return:not(:disabled):hover,
.id-copy:hover { text-decoration: underline; text-underline-offset: .2em; }
.editor-return:disabled { opacity: .55; cursor: not-allowed; }
.editor-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(14.5rem, 20.5rem);
  align-items: start;
  gap: 1.15rem 1.4rem;
}
.editor-fields { display: grid; min-width: 0; gap: 1.15rem; }
.editor-card,
.product-identity,
.editor-footer {
  min-width: 0;
  border: 1px solid var(--line);
  border-radius: .75rem;
  background: var(--surface);
}
.editor-card h2 { margin: 0; color: var(--ink); font-size: 1.125rem; font-weight: 700; line-height: 1.4; }
.editor-card > h2 {
  padding: 1.05rem 1.35rem 0;
}
.editor-card-content { display: grid; gap: 1.2rem; padding: 1rem 1.35rem 1.35rem; }
.editor-field { display: grid; align-content: start; min-width: 0; gap: .4rem; }
.field-label {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: .65rem;
  color: var(--ink);
  font-size: .9375rem;
  font-weight: 600;
}
.required { color: var(--danger, #a13839); }
.optional,
.character-count,
.field-hint {
  margin: 0;
  color: var(--muted);
  font-size: .875rem;
  font-weight: 500;
}
.optional { margin-inline-start: .25rem; }
.character-count { font-family: var(--font-numeric, inherit); font-variant-numeric: tabular-nums; white-space: nowrap; }
.field-control {
  width: 100%;
  min-height: 2.75rem;
  border: 1px solid #cbd7e8;
  border-radius: .5rem;
  padding: .55rem .8rem;
  color: var(--ink);
  background: var(--surface);
  font: inherit;
  font-size: 1rem;
  line-height: 1.5;
}
.field-control::placeholder { color: #5d6f88; }
.field-control[aria-invalid="true"] { border-color: var(--danger); }
.number-fields .field-control { font-family: var(--font-numeric, inherit); font-variant-numeric: tabular-nums; }
.field-control:disabled { opacity: .7; }
.field-textarea { resize: vertical; }
.field-error { margin: 0; color: var(--danger); font-size: .875rem; }
.cover-controls { display: flex; align-items: center; gap: .85rem; }
.cover-thumb {
  flex: 0 0 4.25rem;
  aspect-ratio: 1;
  overflow: hidden;
  border: 1px dashed #d2deec;
  border-radius: .55rem;
  background: #f3f6fb;
}
.cover-thumb :deep(.product-image-fallback),
.inline-preview-image :deep(.product-image-fallback) { place-items: center; }
.cover-thumb :deep(.product-image-fallback)::after,
.inline-preview-image :deep(.product-image-fallback)::after {
  width: 1.6rem;
  aspect-ratio: 5 / 4;
  border: 1px solid #7d94b3;
  border-radius: .24rem;
  color: #7d94b3;
  background: linear-gradient(144deg, transparent 58%, currentColor 60%, currentColor 64%, transparent 66%);
  content: "";
}
.cover-actions { display: flex; align-items: center; flex-wrap: wrap; gap: .32rem .5rem; min-width: 0; }
.cover-actions .button { min-height: 2.4rem; font-size: .875rem; }
.cover-hint { flex-basis: 100%; }
.cover-file { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
.cover-file:focus-visible + label { outline: 2px solid var(--blue, #2857bb); outline-offset: 3px; }
.cover-file:disabled + label { opacity: .6; cursor: not-allowed; }
.cover-file + label { cursor: pointer; }

.number-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.sale-mode {
  min-width: 0;
  margin: 1rem 1.35rem 0;
  padding: 0;
  border: 0;
}
.sale-mode legend { padding: 0; color: var(--ink); font-size: .9375rem; font-weight: 630; }
.sale-mode-options { display: flex; flex-wrap: wrap; gap: .45rem; margin-top: .35rem; }
.sale-mode-option {
  display: inline-flex;
  align-items: center;
  gap: .45rem;
  min-height: 2.5rem;
  border: 1px solid var(--line);
  border-radius: .45rem;
  padding: .3rem .75rem;
  color: var(--muted);
  font-size: .875rem;
  font-weight: 600;
  cursor: pointer;
}
.sale-mode-option:has(input:checked) { border-color: #adc1ec; background: #eef4ff; color: var(--blue); }
.sale-mode-option:has(input:disabled) { opacity: .7; cursor: not-allowed; }
.sale-mode-option input { margin: 0; accent-color: var(--blue); }
.mode-change-hint { margin: .75rem 1.35rem 0; color: #8c4b14; font-size: .875rem; }
.variant-section { gap: .8rem; }
.variant-list { display: grid; gap: .8rem; }
.variant-card {
  min-width: 0;
  margin: 0;
  padding: .55rem .85rem .85rem;
  border: 1px solid var(--line);
  border-radius: .55rem;
  background: #f9fbfe;
}
.variant-legend { padding-inline: .3rem; color: var(--ink); font-size: .875rem; font-weight: 670; }
.variant-card-content { display: grid; grid-template-columns: minmax(6rem, .36fr) minmax(0, 1fr); gap: .75rem 1rem; align-items: start; }
.variant-photo { grid-row: 1 / 3; justify-items: start; }
.variant-photo .cover-thumb { width: 4.25rem; }
.variant-photo-actions { display: flex; flex-wrap: wrap; gap: .25rem; }
.variant-photo-actions .button { min-height: 2.15rem; padding: .25rem .55rem; }
.variant-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: .65rem .75rem; }
.variant-name { grid-column: 1 / -1; }
.variant-number { font-family: var(--font-numeric, inherit); font-variant-numeric: tabular-nums; }
.variant-add { justify-self: start; }
.variant-remove { justify-self: end; grid-column: 2; min-height: 2.1rem; padding-block: .3rem; }
.variant-remove:not(:disabled):hover { color: var(--danger); }
.product-identity {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: .8rem 1.5rem;
  padding: 1rem 1.35rem;
}
.identity-status,
.identity-number { display: grid; gap: .28rem; }
.identity-number { min-width: 0; flex: 1; }
.meta-label { color: var(--muted); font-size: .875rem; }
.id-controls { display: flex; align-items: center; gap: .5rem; min-width: 0; }
.id-input {
  width: 100%;
  max-width: 8rem;
  min-width: 0;
  min-height: 2rem;
  border: 1px solid var(--line);
  border-radius: .4rem;
  padding: .15rem .5rem;
  color: var(--ink);
  background: var(--bg);
  font-size: .875rem;
  font-family: var(--font-numeric, inherit);
  font-variant-numeric: tabular-nums;
}
.id-copy { flex-shrink: 0; min-height: 2rem; }
.copy-feedback { color: var(--success); font-size: .875rem; }
.editor-status {
  justify-self: start;
  border-radius: .45rem;
  padding: .3rem .65rem;
  color: var(--muted);
  background: var(--bg);
  font-size: .875rem;
  font-weight: 600;
  line-height: 1.25;
  white-space: nowrap;
}
.editor-status-live { color: var(--success); background: #e8f4ec; }

.editor-preview { position: sticky; top: 1rem; }
.inline-preview-heading { padding: 1rem 1.15rem 0; }
.inline-preview-heading p { margin: .3rem 0 0; color: var(--muted); font-size: .875rem; }
.inline-preview-content { padding: 1rem 1.15rem 1.25rem; }
.inline-preview-image {
  position: relative;
  aspect-ratio: 4 / 3;
  overflow: hidden;
  border: 1px solid var(--line);
  border-radius: .55rem;
  background: var(--bg);
}
.inline-preview-image :deep(.product-image-fallback) { transform: translateY(-.45rem); }
.inline-preview-image :deep(.product-image-fallback)::after { width: 2rem; }
.inline-image-label {
  position: absolute;
  inset: 57% 0 auto;
  color: var(--muted);
  font-size: .875rem;
  text-align: center;
}
.inline-preview-info { padding-top: .95rem; overflow-wrap: anywhere; }
.inline-preview-info h3 { margin: 0; font-size: 1.0625rem; font-weight: 680; line-height: 1.45; }
.inline-variant-count { margin: .28rem 0; color: var(--muted); font-size: .875rem; }
.inline-price {
  margin: .2rem 0;
  color: var(--blue);
  font-family: var(--font-numeric, inherit);
  font-size: 1.5rem;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.inline-stock,
.inline-description { margin: .4rem 0 0; color: var(--muted); font-size: .875rem; line-height: 1.65; }
.inline-out-of-stock { color: #8c4b14; font-weight: 650; }
.inline-description {
  padding-top: .6rem;
  border-top: 1px solid var(--line);
  white-space: pre-wrap;
}

.editor-alert {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: .7rem;
  margin: 0 0 .9rem;
  border: 1px solid #edc4c6;
  border-radius: .65rem;
  padding: .72rem .95rem;
  color: var(--danger, #a13839);
  background: #fff5f5;
}
.editor-alert p { margin: .2rem 0 0; font-size: .875rem; }
.editor-conflict { border-color: #e8c994; color: #724507; background: #fff9eb; }

.editor-footer {
  display: flex;
  grid-column: 1 / -1;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: .75rem 1rem;
  padding: .9rem 1.35rem;
}
.publication-help { margin: 0; color: var(--muted); font-size: .875rem; }
.editor-actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: .5rem; margin-inline-start: auto; }

@media (max-width: 840px) {
  .editor-layout { grid-template-columns: minmax(0, 1fr); }
  .editor-preview { position: static; }
  .inline-preview-content {
    display: grid;
    align-items: start;
    grid-template-columns: minmax(7.5rem, 12rem) minmax(0, 1fr);
    gap: .85rem;
  }
  .inline-preview-info { padding-top: 0; }
}
@media (max-width: 440px) {
  .editor-card > h2,
  .editor-card-content,
  .editor-footer,
  .product-identity { padding-inline: .85rem; }
  .number-fields { grid-template-columns: minmax(0, 1fr); }
  .sale-mode, .mode-change-hint { margin-inline: .85rem; }
  .variant-card-content { grid-template-columns: minmax(0, 1fr); }
  .variant-photo { grid-row: auto; grid-template-columns: auto minmax(0, 1fr); align-items: center; }
  .variant-photo .field-error, .variant-remove { grid-column: 1 / -1; }
  .identity-id { flex-basis: 100%; }
  .inline-preview-content { grid-template-columns: minmax(5.75rem, .65fr) minmax(0, 1fr); }
  .editor-actions { width: 100%; justify-content: stretch; }
  .editor-actions .button { flex: 1; white-space: nowrap; }
}
</style>

