/**
 * B/C 端真实后端联调接口层（live 模式）：
 * - 商品管理：支持分页查询、多款式保存、单品/批量上下架、缺货商品扫描，通过 `X-Expected-Tenant` 与 `X-Product-Version` 保证租户隔离与乐观锁并发安全；
 * - C 端店铺：提供公开店铺列表、店内上架目录与商品详情实时读取；
 * - 智能客服配置：封装店铺政策草稿保存、知识库索引重试、试聊预览、版本发布与线上开关接口。
 */
import { getMerchantSession, getPublicShops, type MerchantSession, type Product as ApiProduct, type PublicShopSummary } from '../product-api'
import { MerchantSignInError, signIn, signOut } from '../merchant-session'
import { queryParams } from './routes'
import type { ListQuery, Product, ProductInput, ProductPage, ProductVariant, PublicationItem, PublicationResult } from './model'

const productsUrl = '/api/merchant/products'
type FieldName = 'name' | 'price' | 'stock' | 'imageUrl' | 'description' | 'variants' | `variants[${number}].${string}`
export type FieldErrors = Partial<Record<FieldName, string>>
type VersionedProduct = ApiProduct & {
  version?: string; coverUrl?: string; variants?: ProductVariant[]; maxPriceCents?: number
  variantCount?: number; outOfStockVariantCount?: number
} & Pick<Product, 'productType' | 'categoryName' | 'warrantyTag' | 'usageGuide' | 'deliveryMode' | 'paymentAvailable' | 'sellable'>
type BatchCandidate = Omit<PublicationItem, 'revision'> & { version: string }

/** 携带 HTTP 状态码与服务端字段级校验错误的请求异常 */
export class LiveRequestError extends Error {
  constructor(public status: number, message: string, public fieldErrors?: FieldErrors) {
    super(message)
  }
}

async function request(path: string, init?: RequestInit) {
  const response = await fetch(path, init)
  if (response.ok) return response
  const problem = await response.json().catch(() => null) as { detail?: string; fieldErrors?: FieldErrors } | null
  throw new LiveRequestError(response.status, problem?.detail || ({
    401: '登录已失效，请重新登录。',
    403: '本次请求未通过会话校验，请重试。',
    404: '无法访问该商品。',
    409: '商品已在另一会话更新，请核对后重试。',
  } as Record<number, string>)[response.status] || `请求失败（${response.status}），请重试。`, problem?.fieldErrors)
}

async function json<T>(path: string, init?: RequestInit): Promise<T> {
  return (await request(path, init)).json()
}

function productUrl(id: string) {
  return `${productsUrl}/${encodeURIComponent(id)}`
}

/** 将后端商品 DTO 归一化为前端统一 Product 结构（对齐封面字段 coverUrl 与乐观锁版本 version -> revision） */
function normalize(product: VersionedProduct): Product {
  return {
    id: product.id, productNo: product.productNo, name: product.name, priceCents: product.priceCents,
    stock: product.stock, published: product.published,
    paymentAvailable: product.paymentAvailable, sellable: product.sellable,
    imageUrl: product.coverUrl ?? product.imageUrl ?? '', description: product.description ?? '',
    updatedAt: product.updatedAt ?? '', revision: product.version ?? product.updatedAt ?? '',
    variants: product.variants, maxPriceCents: product.maxPriceCents,
    variantCount: product.variantCount, outOfStockVariantCount: product.outOfStockVariantCount,
    productType: product.productType, categoryName: product.categoryName, warrantyTag: product.warrantyTag,
    usageGuide: product.usageGuide, deliveryMode: product.deliveryMode,
  }
}

/** 构造商家写请求：附带 CSRF 令牌、期望租户头及可选的商品乐观锁版本号 `X-Product-Version` */
function write(session: MerchantSession, method: 'PUT' | 'POST', body: object, revision?: Product['revision']): RequestInit {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json', [session.csrfHeader]: session.csrfToken, 'X-Expected-Tenant': session.tenantId,
  }
  if (revision !== undefined) headers['X-Product-Version'] = String(revision)
  return { method, headers, body: JSON.stringify(body) }
}

export { getMerchantSession, MerchantSignInError, signIn, signOut }
export type { MerchantSession, PublicShopSummary }

function merchantRead(shop: string): RequestInit {
  return { headers: { 'X-Expected-Tenant': shop } }
}

export async function loadPage(shop: string, query: ListQuery): Promise<ProductPage> {
  const result = await json<Omit<ProductPage, 'items' | 'shopTotal'> & {
    items: VersionedProduct[]; storeTotal: number
  }>(`${productsUrl}/page?${queryParams(query)}`, merchantRead(shop))
  return { ...result, shopTotal: result.storeTotal, items: result.items.map(normalize) }
}

async function loadOne(path: string, init?: RequestInit) {
  try { return normalize(await json<VersionedProduct>(path, init)) }
  catch (error) {
    if (error instanceof LiveRequestError && error.status === 404) return undefined
    throw error
  }
}

export const loadMerchantProduct = (shop: string, id: string) => loadOne(productUrl(id), merchantRead(shop))
export const loadPublicProduct = (shop: string, id: string) => loadOne(`/api/shops/${encodeURIComponent(shop)}/products/${encodeURIComponent(id)}`, { cache: 'no-store' })

export async function loadPublicCatalog(shop: string) {
  try {
    const catalog = await json<{ products: VersionedProduct[] }>(`/api/shops/${encodeURIComponent(shop)}/products`, { cache: 'no-store' })
    return catalog.products.map(normalize)
  } catch (error) {
    if (error instanceof LiveRequestError && error.status === 404) return undefined
    throw error
  }
}

export const loadPublicShops = getPublicShops

/** 将整数“分”格式化为后端接口要求的两位小数“元”字符串（如 3990 -> "39.90"） */
function decimalPrice(cents: number) {
  return `${Math.trunc(cents / 100)}.${String(cents % 100).padStart(2, '0')}`
}

/** 创建或更新商品（含子款式列表），编辑既有商品时通过 `X-Product-Version` 校验并发冲突 */
export async function saveProduct(session: MerchantSession, { priceCents, variants, ...input }: ProductInput, product?: Product) {
  const body = {
    ...input, price: decimalPrice(priceCents),
    variants: variants?.map(({ priceCents: cents, ...variant }) => ({ ...variant, price: decimalPrice(cents) })),
  }
  const path = product ? productUrl(product.id) : productsUrl
  return normalize(await json<VersionedProduct>(path, write(session, product ? 'PUT' : 'POST', body, product?.revision)))
}

export async function publishProduct(session: MerchantSession, product: Product) {
  await request(`${productUrl(product.id)}/publication`, write(session, 'PUT', { published: !product.published }, product.revision))
}

/** 查询当前店铺全部已上架且总库存为 0 的商品，用于“缺货一键下架”前确认 */
export async function loadOutOfStock(shop: string): Promise<PublicationItem[]> {
  const products = await json<BatchCandidate[]>(`${productsUrl}/out-of-stock`, merchantRead(shop))
  return products.map(({ version, ...product }) => ({ ...product, revision: version }))
}

/** 批量提交上下架变更，每条商品独立附带版本号由服务端逐条判定 saved / skipped / conflict */
export async function publishBatch(session: MerchantSession, targets: PublicationItem[], published: boolean, onlyOutOfStock: boolean) {
  const items = targets.map(({ id, revision }) => ({ id, version: String(revision) }))
  return (await json<{ items: PublicationResult[] }>(`${productsUrl}/publication/batch`, write(session, 'POST', {
    published, onlyOutOfStock, items,
  }))).items
}

// --- 智能客服店铺政策配置与索引发布接口 ---
export interface AssistantPolicy {
  shipping: string
  carrier: string
  freeShipping: string
  afterSales: string
  faqs: { question: string; answer: string }[]
}
export interface AssistantSettings {
  enabled: boolean
  activeVersion: string | null
  draft: {
    id: string
    content: AssistantPolicy
    buildStatus: 'pending' | 'ready' | 'failed'
    previewed: boolean
  } | null
}
export interface AssistantPreview {
  versionId: string
  reply: string
  citations: { title: string; source: string }[]
}
const assistantUrl = '/api/merchant/assistant'
const draftUrl = (id: string) => assistantUrl + '/draft/' + encodeURIComponent(id)
export async function loadAllMerchantProducts(shop: string): Promise<Product[]> {
  const items = await json<VersionedProduct[]>(productsUrl, merchantRead(shop))
  return items.map(normalize)
}

export async function saveProductSortOrder(session: MerchantSession, productIds: string[]): Promise<void> {
  await request(`${productsUrl}/sort-order`, write(session, 'PUT', { productIds }))
}

export const loadAssistant = (shop: string) => json<AssistantSettings>(assistantUrl, merchantRead(shop))
export const saveAssistant = (session: MerchantSession, expectedDraftId: string | null, content: AssistantPolicy) =>
  json<AssistantSettings>(assistantUrl + '/draft', write(session, 'PUT', { expectedDraftId, content }))
export const buildAssistant = (session: MerchantSession, id: string) =>
  json<AssistantSettings>(draftUrl(id) + '/retry', write(session, 'POST', {}))
export const previewAssistant = (session: MerchantSession, id: string, message: string) =>
  json<AssistantPreview>(draftUrl(id) + '/preview', write(session, 'POST', { message }))
export const publishAssistant = (session: MerchantSession, id: string) =>
  json<AssistantSettings>(draftUrl(id) + '/publish', write(session, 'POST', {}))
export const enableAssistant = (session: MerchantSession, enabled: boolean) =>
  json<AssistantSettings>(assistantUrl + '/enabled', write(session, 'PUT', { enabled }))
