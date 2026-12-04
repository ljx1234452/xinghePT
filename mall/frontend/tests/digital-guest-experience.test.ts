import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { ProductVariant } from '../src/design-p0/model'
import DigitalOrderView from '../src/digital/DigitalOrderView.vue'
import DigitalOrdersPage from '../src/digital/DigitalOrdersPage.vue'
import DigitalPurchase from '../src/digital/DigitalPurchase.vue'
import { rememberRecentOrder } from '../src/digital/guest-orders'
import LiveOrders from '../src/order-design/LiveOrders.vue'
import { buyerOrder, deferred, firstNumber, progressOrder, reply, secondNumber, testPhone, testToken } from './digital-fixtures'

const sessionPath = '/api/customer/session'
const publicPath = '/api/public/orders'
const customerPath = '/api/customer/digital-orders'
const variant = { id: 'pack', name: '合成规格', priceCents: 645, stock: 3 } as ProductVariant
const customer = { nickname: '合成顾客', csrfHeader: 'X-CSRF-Test', csrfToken: 'fixture' }
const payment = { wechatEnabled: true, alipayEnabled: false, fixedAmount: false }

enableAutoUnmount(afterEach)
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
  vi.setSystemTime(new Date('2026-12-04T04:00:00Z'))
  localStorage.clear()
  sessionStorage.clear()
  window.history.replaceState(null, '', '/live.html#shop/b/test-product')
})
afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

function setHash(hash: string) {
  window.history.replaceState(null, '', '/live.html' + hash)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
}

function checkout(probe: () => Promise<Response>, place: () => Promise<Response> = async () => reply({}, 503)) {
  const fetch = vi.fn((path: string, _init?: RequestInit) => {
    if (path === sessionPath) return probe()
    if (path === publicPath || path === customerPath) return place()
    return Promise.resolve(reply(payment))
  })
  vi.stubGlobal('fetch', fetch)
  const wrapper = mount(DigitalPurchase, { props: { shop: 'b', productId: 'test-product', variant } })
  return { wrapper, fetch, writes: () => fetch.mock.calls.filter(([path]) => path === publicPath || path === customerPath) }
}

async function fillPhone(wrapper: ReturnType<typeof mount<typeof DigitalPurchase>>) {
  await flushPromises()
  await wrapper.get('input[type=tel]').setValue(testPhone)
}

it('shows the guest link on 401 and preserves all three same-product filters across the orders entry', async () => {
  const hash = '#shop/b/test-product?q=%E5%90%88%E6%88%90%2B%E6%90%9C%E7%B4%A2&inStock=1&category=a%26b'
  setHash(hash)
  const { wrapper } = checkout(async () => reply({}, 401))
  await flushPromises()
  const href = wrapper.get('.digital-guest-login-tip a').attributes('href')
  const destination = new URL(href, window.location.origin)
  expect(destination.pathname + destination.hash).toBe('/orders.html#orders')
  expect(destination.searchParams.get('shop')).toBe('b')
  expect(destination.searchParams.get('returnTo')).toBe(hash)
  wrapper.unmount()
  vi.stubGlobal('scrollTo', vi.fn())
  window.history.replaceState(null, '', href)
  const orders = mount(LiveOrders)
  await flushPromises()
  expect(orders.text()).toContain('登录后返回刚才浏览的商品。')
})

it.each(['#shop/a/test-product?q=old&inStock=1&category=old', '#shop/b/other?q=old&inStock=1&category=old'])(
  'rebuilds a storefront link when the hash names a different shop or product', async hash => {
    setHash(hash)
    const { wrapper } = checkout(async () => reply({}, 401))
    await flushPromises()
    const href = wrapper.get('.digital-guest-login-tip a').attributes('href')
    expect(new URL(href, window.location.origin).searchParams.get('returnTo')).toBe('#shop/b/test-product')
  },
)

it('aborts older probes on shop/product changes and removes lifecycle listeners on unmount', async () => {
  const old = deferred<Response>(), middle = deferred<Response>(), newest = deferred<Response>()
  const probe = vi.fn().mockReturnValueOnce(old.promise).mockReturnValueOnce(middle.promise).mockReturnValue(newest.promise)
  const { wrapper, fetch } = checkout(probe)
  await wrapper.setProps({ shop: 'c' })
  await wrapper.setProps({ productId: 'new-product' })
  const signals = () => fetch.mock.calls.filter(([path]) => path === sessionPath).map(([, init]) => init?.signal)
  expect(signals().map(signal => signal?.aborted)).toEqual([true, true, false])
  newest.resolve(reply(customer))
  middle.resolve(reply({}, 401))
  old.resolve(reply({}, 401))
  await flushPromises()
  expect(wrapper.find('.digital-guest-login-tip').exists()).toBe(false)
  window.dispatchEvent(new Event('pageshow'))
  expect(probe).toHaveBeenCalledTimes(4)
  wrapper.unmount()
  expect(signals().at(-1)?.aborted).toBe(true)
  window.dispatchEvent(new Event('pageshow'))
  document.dispatchEvent(new Event('visibilitychange'))
  expect(probe).toHaveBeenCalledTimes(4)
})

it.each(['503', 'timeout', 'network'])('requires an explicit choice after a %s session failure', async failure => {
  const stalled = deferred<Response>()
  const probe = vi.fn()
    .mockImplementationOnce(() => failure === 'timeout' ? stalled.promise :
      failure === 'network' ? Promise.reject(new TypeError('synthetic offline')) : Promise.resolve(reply({}, 503)))
    .mockResolvedValue(reply({}, 401))
  const { wrapper, fetch, writes } = checkout(probe)
  await fillPhone(wrapper)
  await flushPromises()
  expect(wrapper.find('.digital-guest-login-tip a').exists()).toBe(false)
  expect(wrapper.get('button[type=submit]').attributes('disabled')).toBeUndefined()
  await wrapper.get('form').trigger('submit')
  if (failure === 'timeout') {
    await vi.advanceTimersByTimeAsync(5000)
    expect(fetch.mock.calls.find(([path]) => path === sessionPath)?.[1]?.signal?.aborted).toBe(true)
  }
  expect(writes()).toHaveLength(0)
  const choice = wrapper.get('[aria-label="选择下单身份"]')
  expect(choice.text()).toContain('暂时无法确认登录状态')
  expect(choice.text()).toContain('明确以游客身份继续购买')
  await choice.get('button').trigger('click')
  await flushPromises()
  expect(wrapper.get('.digital-guest-login-tip a').exists()).toBe(true)
  expect(writes()).toHaveLength(0)
})

it('locks a guest attempt across a late authenticated probe, double click and retry with Storage disabled', async () => {
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new DOMException('fixture', 'SecurityError') })
  const stalled = deferred<Response>()
  const pendingOrder = deferred<Response>()
  const place = vi.fn().mockReturnValueOnce(pendingOrder.promise).mockResolvedValueOnce(reply(buyerOrder()))
  const { wrapper, writes } = checkout(() => stalled.promise, place)
  await fillPhone(wrapper)
  await flushPromises()
  await wrapper.get('form').trigger('submit')
  const choice = wrapper.get('[aria-label="选择下单身份"]')
  await choice.findAll('button')[1].trigger('click')
  await wrapper.get('form').trigger('submit')
  expect(writes()).toHaveLength(1)
  stalled.resolve(reply(customer))
  pendingOrder.resolve(reply({}, 503))
  await flushPromises()
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(writes().map(([path]) => path)).toEqual([publicPath, publicPath])
  expect(writes()[1][1]?.body).toBe(writes()[0][1]?.body)
  expect(JSON.parse(String(writes()[0][1]?.body)).guestQueryToken).toMatch(/^[A-Za-z0-9_-]{43}$/)
  expect(wrapper.get('.digital-credential-card').text()).toContain('请立即保存')
  expect(window.location.hash).toBe('#shop/b/test-product')
})

it('keeps an authenticated attempt on the customer endpoint even after 401 and an explicit guest probe result', async () => {
  const probe = vi.fn().mockResolvedValueOnce(reply(customer)).mockResolvedValue(reply({}, 401))
  const { wrapper, writes } = checkout(probe, async () => reply({}, 401))
  await fillPhone(wrapper)
  await flushPromises()
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  window.dispatchEvent(new Event('pageshow'))
  await flushPromises()
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(writes().map(([path]) => path)).toEqual([customerPath, customerPath])
  expect(writes()[0][1]?.body).toBe(writes()[1][1]?.body)
  expect(writes()[1][1]?.headers).toMatchObject({ 'X-CSRF-Test': 'fixture' })
  expect(JSON.parse(String(writes()[1][1]?.body))).not.toHaveProperty('guestQueryToken')
})

it.each(['delivered', 'unpaid'] as const)('places credentials near the %s receipt in the correct reading order', status => {
  const order = buyerOrder({ status })
  const wrapper = mount(DigitalOrderView, { props: { orderNumber: order.number, initial: order, queryToken: testToken } })
  const card = wrapper.get('.digital-credential-card')
  const target = wrapper.get(status === 'unpaid' ? '.digital-paybox' : '.digital-delivery')
  expect(Boolean(card.element.compareDocumentPosition(target.element) & Node.DOCUMENT_POSITION_FOLLOWING)).toBe(status === 'unpaid')
  expect(card.get('code.digital-credential-token').text()).toBe(testToken)
  expect(card.text()).toContain(order.number)
  expect(card.findAll('button').map(button => button.text())).toEqual(['一键复制订单号与查单凭证', '仅复制查单凭证'])
})

it('copies combined details through Clipboard and then through the fallback, with local feedback', async () => {
  const writeText = vi.fn().mockResolvedValueOnce(undefined).mockRejectedValue(new Error('blocked'))
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })
  const fallback = vi.fn(() => true)
  vi.stubGlobal('document', document)
  Object.defineProperty(document, 'execCommand', { configurable: true, value: fallback })
  const order = buyerOrder()
  const wrapper = mount(DigitalOrderView, { props: { orderNumber: order.number, initial: order, queryToken: testToken } })
  const [combined, token] = wrapper.get('.digital-credential-card').findAll('button')
  await combined.trigger('click')
  await flushPromises()
  expect(writeText).toHaveBeenCalledWith('订单号 ' + order.number + '\n查询凭证 ' + testToken)
  expect(combined.element.parentElement?.querySelector('[role=status]')?.textContent).toBe('已复制')
  await token.trigger('click')
  await flushPromises()
  expect(fallback).toHaveBeenCalledWith('copy')
  expect(token.element.parentElement?.querySelector('[role=status]')?.textContent).toBe('已复制')
  expect(combined.element.parentElement?.querySelector('[role=status]')).toBeNull()
  await vi.advanceTimersByTimeAsync(5000)
  expect(wrapper.find('.digital-credential-card [role=status]').exists()).toBe(false)
  Reflect.deleteProperty(document, 'execCommand')
})

it('retains selectable text on copy failure and ignores feedback from a previous order', async () => {
  const late = deferred<void>()
  const writeText = vi.fn().mockRejectedValueOnce(new Error('blocked')).mockReturnValue(late.promise)
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } })
  const order = buyerOrder()
  const wrapper = mount(DigitalOrderView, { props: { orderNumber: order.number, initial: order, queryToken: testToken } })
  const tokenButton = wrapper.get('.digital-credential-card').findAll('button')[1]
  await tokenButton.trigger('click')
  await flushPromises()
  expect(tokenButton.element.parentElement?.querySelector('[role=status]')?.textContent).toContain('手动选中')
  expect(wrapper.get('.digital-credential-token').text()).toBe(testToken)
  await tokenButton.trigger('click')
  await wrapper.setProps({ orderNumber: secondNumber, initial: buyerOrder({ number: secondNumber }), queryToken: undefined })
  late.resolve()
  await flushPromises()
  expect(wrapper.find('.digital-credential-card').exists()).toBe(false)
  expect(wrapper.text()).not.toContain('已复制')
  expect(wrapper.get('.digital-delivery textarea').element.value).toBe('synthetic-secret')
})

it('warns about local caching and never adds credentials to a public progress card', async () => {
  rememberRecentOrder(buyerOrder(), testToken)
  vi.stubGlobal('fetch', vi.fn(async () => reply(progressOrder())))
  window.history.replaceState(null, '', '/digital.html?shop=b')
  const wrapper = mount(DigitalOrdersPage)
  expect(wrapper.get('[aria-labelledby=recent-orders]').text()).toContain('清除浏览器数据')
  await wrapper.get('input[maxlength="36"]').setValue(firstNumber)
  await wrapper.get('input[type="tel"]').setValue(testPhone)
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(wrapper.get('.digital-lookup-result').text()).toContain('已交付')
  expect(wrapper.find('.digital-credential-card').exists()).toBe(false)
  expect(wrapper.text()).not.toContain(testToken)
})
