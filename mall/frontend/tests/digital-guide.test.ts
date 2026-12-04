import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import ProductPreview from '../src/design-p0/ProductPreview.vue'
import DigitalGuideView from '../src/digital/DigitalGuideView.vue'
import DigitalOrderView from '../src/digital/DigitalOrderView.vue'
import DigitalPurchase from '../src/digital/DigitalPurchase.vue'
import { parseDigitalGuide } from '../src/digital/digital-guide'
import { buyerOrder, firstNumber, guideJson, reply, testPhone } from './digital-fixtures'

enableAutoUnmount(afterEach)
afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('structured guide', () => {
  it('maps repeated overview and navigation targets onto the correct guide instance', async () => {
    const guide = parseDigitalGuide(guideJson)!
    const calls: string[] = []
    vi.stubGlobal('matchMedia', () => ({ matches: true }))
    const wrapper = mount(defineComponent({
      render: () => h('main', [h(DigitalGuideView, { guide }), h(DigitalGuideView, { guide })]),
    }), { attachTo: document.body })
    const sections = wrapper.findAll('.dg-section')
    for (const section of sections) {
      const node = section.element as HTMLElement
      node.scrollIntoView = () => calls.push(node.id)
    }
    const ids = sections.map(section => section.attributes('id'))
    expect(new Set(ids).size).toBe(4)
    for (const element of wrapper.findAll('.dg-overview-btn')) await element.trigger('click')
    for (const element of wrapper.findAll('.dg-nav-pill')) await element.trigger('click')
    expect(calls).toEqual([...ids, ...ids])
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('<img src=x onerror=alert(1)>')
  })

  it.each(['javascript:alert(1)', 'data:text/html,hello', '//example.invalid/path', '/\\example.invalid', '/\texample.invalid',
    'https://', 'mailto:demo@example.invalid'])('rejects unsafe or unsupported support URLs (%s)', supportHref => {
    const wrapper = mount(DigitalGuideView, { props: { guide: parseDigitalGuide(guideJson)!, supportHref } })
    expect(wrapper.find('a').exists()).toBe(false)
  })

  it.each(['/orders.html?shop=a#support', 'https://example.invalid/support', 'http://example.invalid/support'])(
    'keeps allowed support URLs (%s)', supportHref => {
      const wrapper = mount(DigitalGuideView, { props: { guide: parseDigitalGuide(guideJson)!, supportHref } })
      expect(wrapper.get('a').attributes('href')).toBe(supportHref)
    },
  )

  it('keeps the card secret before a closed compact guide in the delivered receipt', () => {
    const initial = buyerOrder()
    const wrapper = mount(DigitalOrderView, { props: { orderNumber: initial.number, initial } })
    expect((wrapper.get('textarea').element as HTMLTextAreaElement).value).toBe('synthetic-secret')
    const details = wrapper.get<HTMLDetailsElement>('details.digital-guide-details')
    expect(details.element.open).toBe(false)
    expect(details.get('summary').text()).toBe('使用说明')
    expect(wrapper.html().indexOf('复制卡密')).toBeLessThan(wrapper.html().indexOf('使用说明'))
    expect(details.get('.dg-compact').text()).toContain('第一节')
    expect(details.find('.dg-sticky-nav').exists()).toBe(false)
    expect(details.text()).not.toContain('digital_guide_v1')
  })

  it.each(['纯文本说明', '{"kind":"digital_guide_v1"', '{"kind":"digital_guide_v1","sections":[]}', '<svg onload=alert(1)>'])(
    'renders plain text and invalid guide data as text (%s)', usageGuide => {
      expect(parseDigitalGuide(usageGuide)).toBeNull()
      const initial = buyerOrder({ usageGuide })
      const wrapper = mount(DigitalOrderView, { props: { orderNumber: initial.number, initial } })
      expect(wrapper.get('.digital-guide-details .digital-pre').text()).toBe(usageGuide)
      expect(wrapper.find('.dg-root, svg[onload]').exists()).toBe(false)
    },
  )

  it('keeps the sticky navigation in the product preview', () => {
    const wrapper = mount(ProductPreview, { props: {
      product: { id: 'synthetic', name: '合成商品', productType: 'digital', published: true,
        description: '', priceCents: 990, stock: 2, usageGuide: guideJson },
      merchant: true, listHref: '#list', shopName: '合成店铺',
    } })
    expect(wrapper.get('.digital-structured-guide').text()).toContain('宝贝详情')
    expect(wrapper.get('.dg-sticky-nav').findAll('button')).toHaveLength(2)
    expect(wrapper.find('.dg-compact').exists()).toBe(false)
  })

  it('renders the same compact guide in the checkout receipt when session storage is unavailable', async () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('test storage disabled') })
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-04T03:00:00Z'))
    const fetch = vi.fn(async (url: string) => {
      if (url.includes('/payment-info')) return reply({ wechatEnabled: true, alipayEnabled: false, fixedAmount: false })
      if (url === '/api/customer/session') return reply({}, 401)
      if (url === '/api/public/orders') return reply(buyerOrder())
      throw new Error('unexpected API request')
    })
    vi.stubGlobal('fetch', fetch)
    const wrapper = mount(DigitalPurchase, { props: {
      shop: 'b', productId: 'test-product', variant: { id: 'variant', name: '款式', stock: 2, priceCents: 645 },
    } })
    await flushPromises()
    await wrapper.get('input[type=tel]').setValue(testPhone)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(wrapper.get('.digital-receipt-number input').attributes('value')).toBe(firstNumber)
    expect(wrapper.get('.digital-guide-details .dg-compact').text()).toContain('第一节')
    expect(fetch.mock.calls.map(([url]) => url)).toEqual([
      '/api/customer/session',
      '/api/public/shops/b/payment-info?productId=test-product&variantId=variant',
      '/api/public/orders',
    ])
  })
})
