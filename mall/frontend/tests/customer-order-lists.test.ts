import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import LiveOrders from '../src/order-design/LiveOrders.vue'
import { buyerOrder, deferred, firstNumber, reply, secondNumber } from './digital-fixtures'

const physicalPath = '/api/customer/orders'
const digitalPath = '/api/customer/digital-orders'
const physicalOrder = {
  number: secondNumber, shopId: 'a', shopName: '合成实物店', itemName: '合成实物商品', price: 1500,
  quantity: 1, variantName: '', status: 'pending', createdAt: Date.parse('2026-12-04T02:00:00Z'),
}

enableAutoUnmount(afterEach)
afterEach(() => vi.unstubAllGlobals())

function mountOrders(hash: string, load: (path: string) => Promise<Response>, params = '') {
  window.history.replaceState(null, '', '/orders.html' + params + hash)
  vi.stubGlobal('scrollTo', vi.fn())
  const fetch = vi.fn((path: string) => {
    if (path === '/api/customer/session') return Promise.resolve(reply({ nickname: '合成顾客' }))
    return load(path)
  })
  vi.stubGlobal('fetch', fetch)
  const wrapper = mount(LiveOrders, { global: { stubs: { CustomerMessagesLink: true } } })
  return { wrapper, fetch }
}

async function navigate(hash: string) {
  window.history.replaceState(null, '', window.location.pathname + window.location.search + hash)
  window.dispatchEvent(new HashChangeEvent('hashchange'))
  await flushPromises()
}

it('requests both lists in parallel and only switches after confirmed empty physical results', async () => {
  const pending = deferred<Response>()
  const { wrapper, fetch } = mountOrders('#orders',
    path => path === physicalPath ? pending.promise : Promise.resolve(reply([buyerOrder()])), '?shop=shop-a')
  await flushPromises()
  expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/api/customer/session', digitalPath, physicalPath])
  expect(wrapper.get('[aria-current="page"][href="#physical"]').text()).toBe('实物订单')
  expect(wrapper.text()).toContain('正在加载实物订单')
  pending.resolve(reply([]))
  await flushPromises()
  expect(wrapper.get('[aria-current="page"][href="#digital"]').text()).toContain('1')
  expect(wrapper.get('[href="#physical"]').text()).toContain('0')
  expect(wrapper.text()).toContain('合成店铺 B')
  expect(wrapper.get('.order-card a').attributes('href')).toBe('/digital.html?shop=shop-a#order/' + firstNumber)
  await navigate('#physical')
  expect(wrapper.get('[aria-current="page"][href="#physical"]').text()).toContain('0')
  expect(fetch).toHaveBeenCalledTimes(3)
})

it.each([physicalPath, digitalPath])('isolates a failing list and retries only that side (%s)', async failing => {
  let failed = false
  const { wrapper, fetch } = mountOrders('#orders', async path => {
    if (path === failing && !failed) {
      failed = true
      return reply({}, 503)
    }
    return reply(path === digitalPath ? [buyerOrder()] : failing === digitalPath ? [physicalOrder] : [])
  })
  await flushPromises()
  expect(wrapper.get('[aria-current="page"][href="#physical"]').exists()).toBe(true)
  if (failing === physicalPath) {
    expect(wrapper.get('[role=alert]').text()).toContain('无法读取实物订单')
    await navigate('#digital')
    expect(wrapper.text()).toContain('合成数字商品')
    await navigate('#orders')
  } else {
    expect(wrapper.text()).toContain('合成实物商品')
    await navigate('#digital')
    expect(wrapper.get('[role=alert]').text()).toContain('无法读取数字订单')
  }
  const healthy = failing === digitalPath ? physicalPath : digitalPath
  expect(wrapper.get('[href="#' + (failing === digitalPath ? 'digital' : 'physical') + '"]').text()).toContain('加载失败')
  await wrapper.get('[role=alert] button').trigger('click')
  await flushPromises()
  const paths = fetch.mock.calls.map(([path]) => path)
  expect(paths.filter(path => path === failing)).toHaveLength(2)
  expect(paths.filter(path => path === healthy)).toHaveLength(1)
  expect(wrapper.text()).toContain('合成数字商品')
})

it('respects explicit digital entry, displays the 100-row limit and filters both recharge and refund as processing', async () => {
  const records = Array.from({ length: 100 }, (_, index) => buyerOrder({
    number: '00000000-0000-4000-8000-' + String(index + 1).padStart(12, '0'),
    status: index === 0 ? 'delivering' : index === 1 ? 'refund_pending' : 'delivered',
    deliveryKind: index === 0 ? 'direct_recharge' : 'card_secret',
  }))
  const { wrapper } = mountOrders('#digital', async path => reply(path === digitalPath ? records : [physicalOrder]))
  await flushPromises()
  expect(wrapper.get('[aria-current="page"][href="#digital"]').text()).toContain('100')
  expect(wrapper.findAll('.order-card')).toHaveLength(100)
  expect(wrapper.text()).toContain('当前展示最近 100 条数字订单')
  expect(wrapper.get('.order-card a').attributes('href')).toBe('/digital.html#order/' + firstNumber)
  await wrapper.findAll('[aria-label="数字订单状态筛选"] button').find(button => button.text() === '处理中')!.trigger('click')
  expect(wrapper.findAll('.order-card')).toHaveLength(2)
  expect(wrapper.text()).toContain('充值处理中')
  expect(wrapper.text()).toContain('退款处理中')
  await navigate('#physical')
  expect(wrapper.text()).toContain('合成实物商品')
})
