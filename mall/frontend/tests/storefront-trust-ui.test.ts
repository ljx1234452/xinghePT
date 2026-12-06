import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Product, ProductVariant } from '../src/design-p0/model'
import ProductPreview from '../src/design-p0/ProductPreview.vue'
import PublicShop from '../src/design-p0/PublicShop.vue'
import StorefrontFooter from '../src/design-p0/StorefrontFooter.vue'
import StorefrontSupportWidget from '../src/design-p0/StorefrontSupportWidget.vue'
import DigitalPurchase from '../src/digital/DigitalPurchase.vue'
import CustomerHeader from '../src/order-design/CustomerHeader.vue'
import { reply } from './digital-fixtures'

enableAutoUnmount(afterEach)

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
  vi.setSystemTime(new Date('2026-12-06T04:00:00Z'))
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

function makeProduct(overrides: Partial<Product> = {}): Product {
  return {
    id: 'p-1',
    name: '合成数字商品',
    priceCents: 2000,
    stock: 40,
    published: true,
    imageUrl: '',
    description: '合成描述',
    updatedAt: '2026-12-06T00:00:00Z',
    revision: 1,
    productType: 'digital',
    categoryName: 'AI 会员',
    deliveryMode: 'local_then_upstream',
    ...overrides,
  }
}

it('renders semantic badges and limits featured icons to at most two in-stock items in PublicShop', () => {
  const products: Product[] = [
    makeProduct({ id: 'out', name: '缺货商品', stock: 0, priceCents: 1500 }),
    makeProduct({
      id: 'hot-1',
      name: '主推一号',
      stock: 50,
      priceCents: 5800,
      variants: [{ id: 'v1', name: '标准版', priceCents: 5800, stock: 50, imageUrl: '', deliveryKind: 'direct_recharge' }],
    }),
    makeProduct({
      id: 'hot-2',
      name: '主推二号',
      stock: 12,
      priceCents: 3500,
      variants: [{ id: 'v2', name: '成品号', priceCents: 3500, stock: 12, imageUrl: '', deliveryKind: 'card_secret' }],
    }),
    makeProduct({
      id: 'normal-3',
      name: '第三款商品',
      stock: 3,
      priceCents: 990,
      deliveryMode: 'manual',
      warrantyTag: '质保7天',
    }),
  ]

  const wrapper = mount(PublicShop, {
    props: {
      shopName: '星河数字店',
      products,
      keyword: '',
      inStock: false,
      loading: false,
      detailHref: id => `#shop/a/${id}`,
    },
  })

  const cards = wrapper.findAll('.product-card')
  expect(cards).toHaveLength(4)
  expect(wrapper.get('.shop-emblem img').attributes('src')).toBeTruthy()
  expect(wrapper.get('.shop-emblem').text()).toBe('')

  // Out-of-stock item gets no featured icon and shows out-of-stock badge
  expect(cards[0].find('.product-featured-icon').exists()).toBe(false)
  expect(cards[0].text()).toContain('暂时缺货')

  // First two in-stock items get 🔥 and ✨ respectively
  expect(cards[1].get('.product-featured-icon').text()).toBe('🔥')
  expect(cards[1].text()).toContain('库存 非常多')
  expect(cards[1].text()).toContain('官方充值')
  expect(cards[1].text()).toContain('自动发货')

  expect(cards[2].get('.product-featured-icon').text()).toBe('✨')
  expect(cards[2].text()).toContain('库存 充足')
  expect(cards[2].text()).toContain('成品账号')
  expect(cards[2].text()).toContain('自动发货')

  // Third in-stock item gets no featured icon, low stock badge, manual delivery, warranty tag
  expect(cards[3].find('.product-featured-icon').exists()).toBe(false)
  expect(cards[3].text()).toContain('库存 即将售罄')
  expect(cards[3].text()).toContain('人工发货')
  expect(cards[3].text()).toContain('质保7天')
})

it('keeps a stocked SKU without payment codes out of storefront purchase controls', async () => {
  const unavailable = makeProduct({
    id: 'without-payment',
    name: '待补收款码',
    stock: 3419,
    paymentAvailable: false,
    sellable: false,
    variants: [{
      id: 'v1', name: '标准版', priceCents: 2000, stock: 3419, imageUrl: '',
      paymentAvailable: false, sellable: false,
    }],
  })
  const catalog = mount(PublicShop, {
    props: {
      shopName: '星河数字店', products: [unavailable, makeProduct()], keyword: '',
      inStock: false, loading: false, detailHref: id => `#shop/a/${id}`,
    },
  })
  const unavailableCard = catalog.get('a[href="#shop/a/without-payment"]')
  expect(unavailableCard.get('.badge-stock-out').text()).toBe('暂不可售')
  expect(unavailableCard.find('.product-featured-icon').exists()).toBe(false)
  await catalog.setProps({ inStock: true })
  expect(catalog.find('a[href="#shop/a/without-payment"]').exists()).toBe(false)

  const fetch = vi.fn().mockResolvedValue(reply({}, 401))
  vi.stubGlobal('fetch', fetch)
  vi.stubGlobal('IntersectionObserver', class {
    observe() {}
    disconnect() {}
  })
  const detail = mount(ProductPreview, {
    props: {
      product: unavailable, shopName: '星河数字店', merchant: false,
      listHref: '#shop/a', purchaseShop: 'a',
    },
  })
  await flushPromises()
  expect(detail.get('.detail-stock').text()).toBe('暂不可售')
  expect(detail.get('.digital-buybar-price').text()).toContain('20')
  expect(detail.get('.digital-buybar button').attributes('disabled')).toBeDefined()
  expect(detail.get('.digital-hero-purchase').find('button[type="submit"]').exists()).toBe(false)
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/api/customer/session'])
})

it('shows a single primary submit button with channel switcher and real fulfillment facts in DigitalPurchase', async () => {
  const variant = {
    id: 'v-recharge',
    name: '月卡直充',
    priceCents: 3500,
    stock: 20,
    imageUrl: '',
    deliveryKind: 'direct_recharge',
  } as ProductVariant

  vi.stubGlobal('fetch', vi.fn((path: string) => {
    if (path === '/api/customer/session') return Promise.resolve(reply({}, 401))
    return Promise.resolve(reply({
      wechatEnabled: true,
      alipayEnabled: true,
      paymentNotice: '付款后请点击我已支付',
      contactWechat: 'xinghe_service_demo',
      fixedAmount: false,
    }))
  }))

  const wrapper = mount(DigitalPurchase, {
    props: { shop: 'demo-shop', productId: 'prod-1', variant, deliveryMode: 'local_then_upstream' },
  })
  await flushPromises()

  // Single primary submit button even when two payment channels are enabled
  const submits = wrapper.findAll('button[type="submit"]')
  expect(submits).toHaveLength(1)
  expect(submits[0].text()).toContain('立即支付')
  expect(submits[0].text()).toContain('微信支付')

  // Switching channel updates the single submit button value & label
  const radios = wrapper.findAll('input[name="digital-payment-channel"]')
  expect(radios).toHaveLength(2)
  await radios[1].setValue()
  expect(submits[0].attributes('value')).toBe('alipay_qr')
  expect(submits[0].text()).toContain('支付宝')

  // Fulfillment facts show real delivery method, ETA, notice, and lookup link
  const facts = wrapper.get('.digital-fulfillment-facts')
  expect(facts.text()).toContain('官方直充 · 自动发货')
  expect(facts.text()).toContain('核款确认后系统自动发货')
  expect(facts.text()).toContain('付款后请点击我已支付')
  expect(facts.get('a.digital-lookup-link').attributes('href')).toBe('/digital.html?shop=demo-shop')
})

it('opens floating support modal with real contactWechat and order lookup entry', async () => {
  const writeText = vi.fn().mockResolvedValue(undefined)
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })

  const wrapper = mount(StorefrontSupportWidget, {
    props: {
      shopName: '星河数字店',
      contactWechat: 'xinghe_cs_demo',
      contactHref: '/orders.html?shop=a#support',
      orderQueryHref: '/digital.html?shop=a',
      hasStickyBuyBar: true,
    },
  })

  expect(wrapper.get('.support-widget').classes()).toContain('has-sticky-buybar')
  const trigger = wrapper.get('button.floating-support-btn')
  expect(trigger.text()).toContain('在线客服 / 查单售后')

  await trigger.trigger('click')
  const dialog = wrapper.get('dialog.support-dialog')
  expect(dialog.text()).toContain('xinghe_cs_demo')
  expect(dialog.get('a.support-action-primary').attributes('href')).toBe('/digital.html?shop=a')
  expect(dialog.get('a.support-action-secondary').attributes('href')).toBe('/orders.html?shop=a#support')

  await dialog.get('button.support-action-secondary').trigger('click')
  await flushPromises()
  expect(writeText).toHaveBeenCalledWith('xinghe_cs_demo')
  expect(dialog.get('[role="status"]').text()).toBe('已复制')
})

it('renders factual brand footer and opens policy dialogs without fabricated claims', async () => {
  const wrapper = mount(StorefrontFooter, {
    props: { shopName: '星河数字店' },
  })

  expect(wrapper.get('img.footer-brand-mark').attributes('src')).toBeTruthy()
  const text = wrapper.text()
  expect(text).toContain('拓行 · 星河商城')
  expect(text).toContain('拓行独立运营 · 全站 HTTPS 加密 · 7×24 自动发货 · 邮箱与凭证查单找回')
  expect(text).not.toContain('香港公司')
  expect(text).not.toContain('ICP')

  const buttons = wrapper.findAll('button.footer-policy-btn')
  expect(buttons.map(button => button.text())).toEqual(['服务协议', '隐私政策', '售后与发货说明'])

  await buttons[0].trigger('click')
  await flushPromises()
  expect(wrapper.get('dialog.policy-dialog').text()).toContain('星河商城服务协议')

  await buttons[1].trigger('click')
  await flushPromises()
  expect(wrapper.get('dialog.policy-dialog').text()).toContain('星河商城隐私政策')

  await buttons[2].trigger('click')
  await flushPromises()
  expect(wrapper.get('dialog.policy-dialog').text()).toContain('售后与发货说明')
})

it('uses the custom star-river brand graphic in CustomerHeader instead of a single-character box', () => {
  const wrapper = mount(CustomerHeader, {
    props: { storeHref: '/live.html#shop/a', customerPages: '/orders.html?shop=a', digitalOnly: true },
  })

  const logo = wrapper.get('.customer-brand-mark')
  expect(logo.text()).toBe('')
  expect(wrapper.get('.customer-brand').text()).toBe('星河商城')
})
