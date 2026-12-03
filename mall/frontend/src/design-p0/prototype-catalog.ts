import { newRequestId } from '../request-id'
import {
  highestPrice, matchesQuery, type ListQuery, type Product, type ProductInput, type ProductPage,
  type ProductVariant, type PublicationItem, type PublicationOutcome, type PublicationResult,
} from './model'

interface MockProduct extends Product {
  revision: number
}

export const shops = {
  a: { name: '青屿文具', mark: '青', category: '纸笔与桌面好物' },
  b: { name: '山岚杂货', mark: '山', category: '日常器物与家居杂货' },
} as const

export type ShopId = keyof typeof shops
export const shopIds: ShopId[] = ['a', 'b']
const deskMat = './demo-assets/cloud-desk-mat.webp'
const stationery = [
  '云朵护腕桌垫', '雾蓝网格手账', '青柚便签组 · 草稿', '松烟中性笔套装', '淡墨书签尺',
  '象牙白活页本', '日落黄长尾夹', '晚星纸胶带', '棉纸文稿袋', '低饱和荧光笔',
  '线装方格本', '薄荷简约笔袋', '石墨速写本', '栗色手账夹', '棉麻收纳袋',
  '极细勾线笔', '青瓷笔筒', '木质桌面笔架', '月历计划贴', '砂白文件夹',
  '雾蓝周计划本', '纸质标签 100%_', '青屿信笺套装', '雾蓝方格本', '橄榄绿便签',
  '透明索引贴', '轻便算盘尺', '原木印章托', '月白书衣', '棕色绘图铅笔',
  '山茶插页卡', '雾蓝书签组', '北岛软抄本', '竹纹便签座', '陶白修正带',
  '素色牛皮纸袋', '钴蓝万用尺', '长页书写垫板', '豆沙红档案袋', '青灰笔记夹',
  '细纹书写纸', '方孔活页替芯', '米灰信封组', '松木便签夹', '折页月计划',
  '交叉纹文件盒', '晨光分隔卡', '函套空白本', '横线读书卡', '翡翠回形针',
  '年度计划台历', '雾蓝窄版手账', '墨蓝方格纸', '青灰铅笔套',
]
const homeGoods = [
  '砂岩陶瓷杯', '棉麻杯垫', '白瓷餐盘 · 草稿', '胡桃木托盘', '亚麻茶巾',
  '素色香薰罐', '水纹玻璃杯', '山岚收纳篮', '针织午休毯', '圆边竹餐匙',
  '浅灰随行袋', '墨绿水壶', '藤编餐垫', '浅陶色花器', '米白置物盒',
  '砂白皂碟', '橡木衣钩', '松石小碗', '松纹门垫', '茶色双层杯',
  '山白折叠伞', '灰雾餐桌布', '麻布抽绳袋', '浅木筷架', '麦白便当袋', '深棕置物盘',
]

function seedShop(shop: ShopId, names: string[]): MockProduct[] {
  return names.map((name, index) => ({
    id: `${shop.toUpperCase()}-${String(index + 1).padStart(4, '0')}`,
    productNo: index + 1,
    name,
    priceCents: index === 0 ? 3990 : [1590, 2990, 4200, 1650, 8900][index % 5],
    stock: index === 0 ? 12 : index % 6 === 1 ? 0 : (index * 7) % 86 + 3,
    published: index % 4 !== 2,
    imageUrl: shop === 'a' && index === 0 ? deskMat : '',
    variants: shop === 'a' && index === 0 ? [
      { id: 'A-0001-L', name: '标准款', priceCents: 3990, stock: 12, imageUrl: deskMat },
      { id: 'A-0001-XL', name: '加宽款', priceCents: 5990, stock: 0, imageUrl: '' },
    ] : undefined,
    description: shop === 'a' && index === 0
      ? '雾蓝色云朵造型，柔软承托手腕。适合书桌与办公桌日常使用。'
      : `${name.replace(' · 草稿', '')}，适合日常使用。`,
    updatedAt: new Date(Date.UTC(2026, 10, 21, 2, 36) - Math.floor(index / 2) * 6_000_000).toISOString(),
    revision: 1,
  }))
}

type Catalog = Record<ShopId, MockProduct[]>
const catalogKey = 'xinghe-p0-design-catalog-v1'
let catalog: Catalog | undefined
let useStorage = true

function readCatalog(): Catalog {
  if (useStorage) {
    try {
      const saved = localStorage.getItem(catalogKey)
      if (saved) {
        const candidate = JSON.parse(saved) as Catalog
        if (Array.isArray(candidate.a) && Array.isArray(candidate.b)) {
          catalog = candidate
          for (const shop of shopIds) {
            let next = nextProductNo(catalog[shop])
            for (const product of catalog[shop]) product.productNo ??= next++
          }
        }
      }
    } catch {
      useStorage = false
    }
  }
  return catalog ??= { a: seedShop('a', stationery), b: seedShop('b', homeGoods) }
}

function writeCatalog(value: Catalog) {
  catalog = value
  if (useStorage) {
    try { localStorage.setItem(catalogKey, JSON.stringify(value)) }
    catch { useStorage = false }
  }
}

export function resetCatalog() {
  writeCatalog({ a: seedShop('a', stationery), b: seedShop('b', homeGoods) })
}

export function emptyShop(shop: ShopId) {
  writeCatalog({ ...readCatalog(), [shop]: [] })
}

function nextProductNo(products: Product[]) {
  return products.reduce((last, product) => Math.max(last, product.productNo ?? 0), 0) + 1
}

const productNames = new Intl.Collator('zh-CN')

const sortFunctions: Record<ListQuery['sort'], (a: Product, b: Product) => number> = {
  newest: (a, b) => b.updatedAt.localeCompare(a.updatedAt),
  displayOrder: (a, b) => (a.productNo ?? 0) - (b.productNo ?? 0),
  oldest: (a, b) => a.updatedAt.localeCompare(b.updatedAt),
  nameAsc: (a, b) => productNames.compare(a.name, b.name),
  nameDesc: (a, b) => productNames.compare(b.name, a.name),
  priceAsc: (a, b) => a.priceCents - b.priceCents,
  priceDesc: (a, b) => highestPrice(b) - highestPrice(a),
  stockAsc: (a, b) => a.stock - b.stock,
  stockDesc: (a, b) => b.stock - a.stock,
  productNoAsc: (a, b) => (a.productNo ?? 0) - (b.productNo ?? 0),
  productNoDesc: (a, b) => (b.productNo ?? 0) - (a.productNo ?? 0),
}

/** 离线演示分页查询：先统计忽略上架状态的各状态计数，再按当前状态过滤、排序并截取安全页码 */
export function getPage(shop: ShopId, query: ListQuery): ProductPage {
  const products = readCatalog()[shop]
  const candidates = products.filter(product => matchesQuery(product, { ...query, status: 'all' }))
  const published = candidates.filter(product => product.published).length
  const counts = { all: candidates.length, published, unpublished: candidates.length - published }
  const sorted = candidates
    .filter(product => query.status === 'all' || product.published === (query.status === 'published'))
    .sort((a, b) => sortFunctions[query.sort](a, b) || a.id.localeCompare(b.id))
  const page = Math.min(query.page, Math.max(1, Math.ceil(sorted.length / query.pageSize)))
  const offset = (page - 1) * query.pageSize
  return { items: sorted.slice(offset, offset + query.pageSize), total: sorted.length, counts, shopTotal: products.length, page }
}

export const getProduct = (shop: ShopId, id: string) => readCatalog()[shop].find(product => product.id === id)

export function getPublicProducts(shop: ShopId) {
  return readCatalog()[shop].filter(product => product.published)
    .sort((a, b) => sortFunctions.newest(a, b) || a.id.localeCompare(b.id))
}

const isPublishedAndOutOfStock = (product: Product) => product.published && product.stock === 0

export function getOutOfStockPublications(shop: ShopId) {
  return readCatalog()[shop].filter(isPublishedAndOutOfStock)
}

export function createProduct(shop: ShopId, input: ProductInput) {
  const source = readCatalog()
  const product = {
    ...input, ...withVariantIds(input.variants),
    id: `${shop.toUpperCase()}-${newRequestId().slice(0, 8).toUpperCase()}`,
    productNo: nextProductNo(source[shop]),
    revision: 1,
    updatedAt: new Date().toISOString(),
  }
  writeCatalog({ ...source, [shop]: [...source[shop], product] })
  return product
}

export type UpdateResult = { state: 'saved'; product: Product } | { state: 'missing' | 'conflict' }

function reviseProduct(product: MockProduct, input: Partial<ProductInput>): MockProduct {
  return { ...product, ...input, ...withVariantIds(input.variants), revision: product.revision + 1, updatedAt: new Date().toISOString() }
}

function withVariantIds(variants?: ProductVariant[]) {
  return variants === undefined ? {} : { variants: variants.map(variant => ({ ...variant, id: variant.id ?? newRequestId() })) }
}

/** 离线演示商品更新：校验乐观锁 revision，若已被并发修改则返回 conflict */
export function updateProduct(shop: ShopId, id: string, revision: Product['revision'], input: Partial<ProductInput>): UpdateResult {
  const source = readCatalog()
  const previous = source[shop].find(product => product.id === id)
  if (!previous) return { state: 'missing' }
  if (previous.revision !== revision) return { state: 'conflict' }
  const product = reviseProduct(previous, input)
  writeCatalog({ ...source, [shop]: source[shop].map(item => item.id === id ? product : item) })
  return { state: 'saved', product }
}

/** 离线演示批量上下架：逐条比对目标状态、缺货约束与 revision，返回每件商品的独立处理结果 */
export function updatePublications(
  shop: ShopId, targets: Pick<Product, 'id' | 'revision'>[], published: boolean,
  options: { onlyOutOfStock?: boolean } = {},
) {
  const source = readCatalog()
  const versions = new Map(targets.map(target => [target.id, target.revision]))
  const outcomes = new Map<string, PublicationOutcome>()
  let changed = false

  const products = source[shop].map(product => {
    const version = versions.get(product.id)
    if (version === undefined) return product
    if (product.published === published || (options.onlyOutOfStock && !isPublishedAndOutOfStock(product))) {
      outcomes.set(product.id, 'skipped')
      return product
    }
    if (product.revision !== version) {
      outcomes.set(product.id, 'conflict')
      return product
    }
    outcomes.set(product.id, 'saved')
    changed = true
    return reviseProduct(product, { published })
  })

  if (changed) writeCatalog({ ...source, [shop]: products })
  return targets.map(({ id }) => ({ id, state: outcomes.get(id) ?? 'missing' }))
}
