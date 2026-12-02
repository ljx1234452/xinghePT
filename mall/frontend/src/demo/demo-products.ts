import { newRequestId } from '../request-id'
export type DemoProduct = {
  id: string
  name: string
  imageUrl: string
  description: string
  priceCents: number
  stock: number
  published: boolean
  updatedAt: string
}

export type DemoProductInput = Omit<DemoProduct, 'id' | 'updatedAt'>

export const demoExample: DemoProductInput = {
  name: '云灰鼠标垫（演示）',
  imageUrl: '/demo-assets/cloud-desk-mat.webp',
  description: '细织布面，移动顺滑。防滑背面贴合桌面，适合日常办公和学习。',
  priceCents: 3990,
  stock: 20,
  published: false,
}

const storageKey = 'xinghe-commerce:product-demo:v1'

const seedProducts: DemoProduct[] = [
  {
    ...demoExample,
    id: 'cloud-desk-mat',
    name: '云灰鼠标垫',
    published: true,
    updatedAt: '2026-11-21T05:30:00.000Z',
  },
  {
    id: 'grid-notebook',
    name: '方格笔记本',
    imageUrl: '',
    description: '浅灰方格内页，适合记录计划和随手画图。',
    priceCents: 1800,
    stock: 12,
    published: false,
    updatedAt: '2026-11-20T07:10:00.000Z',
  },
  {
    id: 'gel-pen',
    name: '雾蓝中性笔',
    imageUrl: '',
    description: '0.5 mm 黑色笔芯，握感柔和，适合日常书写。',
    priceCents: 890,
    stock: 48,
    published: true,
    updatedAt: '2026-11-19T02:20:00.000Z',
  },
  {
    id: 'brass-bookmark',
    name: '黄铜书签',
    imageUrl: '',
    description: '薄片黄铜书签，边角圆滑，夹进书页不鼓包。',
    priceCents: 2400,
    stock: 0,
    published: true,
    updatedAt: '2026-11-18T08:40:00.000Z',
  },
  {
    id: 'desk-tray',
    name: '桌面收纳盘',
    imageUrl: '',
    description: '放笔、回形针和便签的小托盘。',
    priceCents: 3200,
    stock: 8,
    published: false,
    updatedAt: '2026-11-17T04:15:00.000Z',
  },
]

let memoryProducts = seedProducts
let storageAvailable = true

function validateInput(input: DemoProductInput): DemoProductInput {
  const name = input.name.trim()
  const description = input.description.trim()
  const imageUrl = input.imageUrl.trim()

  if (!name || name.length > 80) throw new Error('商品名称需填写 1–80 个字符。')
  if (!Number.isInteger(input.priceCents) || input.priceCents < 1 || input.priceCents > 999_999_999) {
    throw new Error('售价须在 0.01 元至 9,999,999.99 元之间，最多两位小数。')
  }
  if (!Number.isInteger(input.stock) || input.stock < 0 || input.stock > 2_147_483_647) {
    throw new Error('库存须填写 0 至 2,147,483,647 之间的整数。')
  }
  if (description.length > 500) throw new Error('商品简介最多 500 个字符。')
  if (imageUrl && !/^(?:\/(?!\/)|https?:\/\/|data:image\/(?:jpeg|png|webp|gif|avif);base64,)/i.test(imageUrl)) {
    throw new Error('商品封面须使用有效的图片地址。')
  }

  return { ...input, name, imageUrl, description }
}

function isStoredProduct(value: unknown): value is DemoProduct {
  if (!value || typeof value !== 'object') return false
  const product = value as Partial<DemoProduct>
  return typeof product.id === 'string' && product.id.length > 0
    && typeof product.name === 'string'
    && typeof product.imageUrl === 'string'
    && typeof product.description === 'string'
    && typeof product.priceCents === 'number'
    && typeof product.stock === 'number'
    && typeof product.published === 'boolean'
    && typeof product.updatedAt === 'string' && Number.isFinite(Date.parse(product.updatedAt))
}

function readProducts(): DemoProduct[] {
  if (!storageAvailable) return memoryProducts
  try {
    const saved = globalThis.localStorage.getItem(storageKey)
    if (saved === null) return memoryProducts

    const parsed: unknown = JSON.parse(saved)
    if (!Array.isArray(parsed) || !parsed.every(isStoredProduct)) return memoryProducts
    if (new Set(parsed.map((product) => product.id)).size !== parsed.length) return memoryProducts

    memoryProducts = parsed.map((product) => {
      const { id, updatedAt, ...input } = product
      return { ...validateInput(input), id, updatedAt }
    })
  } catch {
    return memoryProducts
  }
  return memoryProducts
}

function saveProducts(products: DemoProduct[]) {
  if (storageAvailable) {
    try {
      globalThis.localStorage.setItem(storageKey, JSON.stringify(products))
    } catch (error) {
      if (error instanceof DOMException && error.name === 'QuotaExceededError') {
        throw new Error('浏览器存储空间不足。请尝试缩小或移除商品封面。')
      }
      storageAvailable = false
    }
  }
  memoryProducts = products
}

function replaceProduct(id: string, update: (product: DemoProduct) => DemoProduct): DemoProduct {
  const products = readProducts()
  const product = products.find((product) => product.id === id)
  if (!product) throw new Error('找不到这件商品。')

  const updated = { ...update(product), id, updatedAt: new Date().toISOString() }
  saveProducts([updated, ...products.filter((item) => item.id !== id)])
  return { ...updated }
}

export async function loadProducts(): Promise<DemoProduct[]> {
  return readProducts().map((product) => ({ ...product }))
}

export async function createProduct(input: DemoProductInput): Promise<DemoProduct> {
  const product: DemoProduct = {
    ...validateInput(input),
    id: newRequestId(),
    updatedAt: new Date().toISOString(),
  }
  saveProducts([product, ...readProducts()])
  return { ...product }
}

export async function updateProduct(id: string, input: DemoProductInput): Promise<DemoProduct> {
  return replaceProduct(id, (product) => ({ ...product, ...validateInput(input) }))
}

export async function setProductPublished(id: string, published: boolean): Promise<DemoProduct> {
  return replaceProduct(id, (product) => ({ ...product, published }))
}
