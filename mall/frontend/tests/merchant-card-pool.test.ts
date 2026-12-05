import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import MerchantCardPool from '../src/digital/MerchantCardPool.vue'
import type { LocalCardPage } from '../src/digital/api'
import type { MerchantSession } from '../src/product-api'
import { deferred, reply } from './digital-fixtures'

const productA = '11111111-1111-4111-8111-111111111111'
const variantA = '22222222-2222-4222-8222-222222222222'
const cardAvail = 'aaaaaaaa-1111-4111-8111-111111111111'
const cardReserved = 'bbbbbbbb-2222-4222-8222-222222222222'
const cardSold = 'cccccccc-3333-4333-8333-333333333333'
const cardUnknown = 'dddddddd-4444-4444-8444-444444444444'

function session(tenantId = 'a'): MerchantSession {
  return {
    tenantId,
    shopName: tenantId === 'a' ? '青屿文具' : '山岚杂货',
    csrfHeader: 'X-CSRF-TOKEN',
    csrfParameter: '_csrf',
    csrfToken: 'csrf-' + tenantId,
    mustChangePassword: false,
  }
}

function samplePage(overrides: Partial<LocalCardPage> = {}): LocalCardPage {
  return {
    items: [
      {
        id: cardAvail,
        shortId: 'aaaaaaaa',
        productId: productA,
        variantId: variantA,
        secretPreview: 'Sh***79@gmail.com',
        status: 'available',
        orderNumber: null,
        createdAt: '2026-12-01T10:00:00Z',
        reservedAt: null,
        soldAt: null,
      },
      {
        id: cardReserved,
        shortId: 'bbbbbbbb',
        productId: productA,
        variantId: null,
        secretPreview: '****',
        status: 'reserved',
        orderNumber: '99999999-9999-4999-8999-999999999999',
        createdAt: '2026-12-01T09:00:00Z',
        reservedAt: '2026-12-01T09:30:00Z',
        soldAt: null,
      },
      {
        id: cardSold,
        shortId: 'cccccccc',
        productId: productA,
        variantId: variantA,
        secretPreview: '****',
        status: 'sold',
        orderNumber: '88888888-8888-4888-8888-888888888888',
        createdAt: '2026-12-01T08:00:00Z',
        reservedAt: null,
        soldAt: '2026-12-01T08:45:00Z',
      },
      {
        id: cardUnknown,
        shortId: 'dddddddd',
        productId: productA,
        variantId: null,
        secretPreview: '****',
        status: 'legacy_weird',
        orderNumber: null,
        createdAt: '2026-12-01T07:00:00Z',
        reservedAt: null,
        soldAt: null,
      },
    ],
    truncated: true,
    counts: { available: 1, reserved: 1, sold: 1, scope: 'page' },
    ...overrides,
  }
}

enableAutoUnmount(afterEach)
beforeEach(() => {
  vi.restoreAllMocks()
})
afterEach(() => {
  vi.unstubAllGlobals()
})

async function mountWithProduct(fetchMock: ReturnType<typeof vi.fn>) {
  vi.stubGlobal('fetch', fetchMock)
  const wrapper = mount(MerchantCardPool, { props: { session: session('a') } })
  await flushPromises()
  await wrapper.get('select').setValue(productA)
  await flushPromises()
  return wrapper
}

it('renders three states, masked previews, truncation notice, and restricts selection/deletion to available cards', async () => {
  const fetchMock = vi.fn(async (path: string) => {
    if (path === '/api/merchant/products') {
      return reply([{ id: productA, name: '数字会员', productType: 'digital' }])
    }
    if (path === `/api/merchant/products/${productA}`) {
      return reply({ id: productA, name: '数字会员', variants: [{ id: variantA, name: '月卡', deliveryKind: 'card_secret' }] })
    }
    if (path.startsWith('/api/merchant/card-keys?')) {
      return reply(samplePage())
    }
    throw new Error('unexpected path: ' + path)
  })

  const wrapper = await mountWithProduct(fetchMock)

  const countsText = wrapper.get('[data-test="card-counts"]').text()
  expect(countsText).toContain('当前列表统计：可用 1 条，已预占 1 条，已售 1 条')
  expect(countsText).toContain('前 500 条')

  const rows = wrapper.findAll('.digital-card-row')
  expect(rows).toHaveLength(4)

  expect(rows[0].text()).toContain('可用')
  expect(rows[0].text()).toContain('#aaaaaaaa')
  expect(rows[0].text()).toContain('Sh***79@gmail.com')
  expect(rows[0].find('input[type="checkbox"]').exists()).toBe(true)
  expect(rows[0].find('[data-test="delete-card-btn"]').exists()).toBe(true)

  expect(rows[1].text()).toContain('已预占')
  expect(rows[1].find('input[type="checkbox"]').exists()).toBe(false)
  expect(rows[1].find('[data-test="delete-card-btn"]').exists()).toBe(false)
  expect(rows[1].text()).toContain('不可下架')

  expect(rows[2].text()).toContain('已售')
  expect(rows[2].find('input[type="checkbox"]').exists()).toBe(false)
  expect(rows[2].find('[data-test="delete-card-btn"]').exists()).toBe(false)

  expect(rows[3].text()).toContain('未知状态')
  expect(rows[3].find('input[type="checkbox"]').exists()).toBe(false)
  expect(rows[3].find('[data-test="delete-card-btn"]').exists()).toBe(false)
})

it('sends keyword search via POST JSON with CSRF and X-Expected-Tenant, never in URL query', async () => {
  const fetchMock = vi.fn(async (path: string, init?: RequestInit) => {
    if (path === '/api/merchant/products') {
      return reply([{ id: productA, name: '数字会员', productType: 'digital' }])
    }
    if (path === `/api/merchant/products/${productA}`) {
      return reply({ id: productA, name: '数字会员', variants: [] })
    }
    if (path.startsWith('/api/merchant/card-keys?')) {
      return reply(samplePage({ truncated: false }))
    }
    if (path === '/api/merchant/card-keys/query') {
      expect(init?.method).toBe('POST')
      expect(init?.cache).toBe('no-store')
      const headers = init?.headers as Record<string, string>
      expect(headers['X-Expected-Tenant']).toBe('a')
      expect(headers['X-CSRF-TOKEN']).toBe('csrf-a')
      expect(JSON.parse(String(init?.body))).toEqual({
        productId: productA,
        variantId: null,
        status: null,
        query: 'secret-keyword',
      })
      return reply(samplePage({ items: [samplePage().items[0]], truncated: false, counts: { available: 1, reserved: 0, sold: 0, scope: 'page' } }))
    }
    throw new Error('unexpected path: ' + path)
  })

  const wrapper = await mountWithProduct(fetchMock)
  await wrapper.get('input[type="search"]').setValue('secret-keyword')
  await wrapper.get('.digital-card-toolbar').trigger('submit')
  await flushPromises()

  const calledUrls = fetchMock.mock.calls.map(call => String(call[0]))
  expect(calledUrls.some(url => url.includes('secret-keyword'))).toBe(false)
  expect(calledUrls).toContain('/api/merchant/card-keys/query')
})

it('drops late /secret responses after hide, refresh, or tenant switch without displaying or copying', async () => {
  const writeText = vi.fn(async () => undefined)
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })

  const lateReveal = deferred<Response>()
  const lateCopy = deferred<Response>()
  let secretCall = 0

  const fetchMock = vi.fn(async (path: string) => {
    if (path === '/api/merchant/products') {
      return reply([{ id: productA, name: '数字会员', productType: 'digital' }])
    }
    if (path === `/api/merchant/products/${productA}`) {
      return reply({ id: productA, name: '数字会员', variants: [] })
    }
    if (path.startsWith('/api/merchant/card-keys?')) {
      return reply(samplePage({ truncated: false }))
    }
    if (path === `/api/merchant/card-keys/${cardAvail}/secret`) {
      secretCall += 1
      return secretCall === 1 ? lateReveal.promise : lateCopy.promise
    }
    throw new Error('unexpected path: ' + path)
  })

  const wrapper = await mountWithProduct(fetchMock)
  const firstRow = wrapper.findAll('.digital-card-row')[0]

  // Trigger reveal, then switch tenant BEFORE /secret resolves
  await firstRow.get('[data-test="reveal-secret-btn"]').trigger('click')
  const revealSignal = fetchMock.mock.calls.find(call => String(call[0]).endsWith('/secret'))?.[1]?.signal as AbortSignal
  expect(revealSignal.aborted).toBe(false)

  await wrapper.setProps({ session: session('b') })
  await flushPromises()
  expect(revealSignal.aborted).toBe(true)

  // Even if late response resolves ignoring AbortSignal, it must NOT appear
  lateReveal.resolve(reply({ id: cardAvail, secretText: 'LEAKED-AFTER-SWITCH' }))
  await flushPromises()
  expect(wrapper.text()).not.toContain('LEAKED-AFTER-SWITCH')
  expect(writeText).not.toHaveBeenCalled()

  // Re-select product on tenant b, trigger copy, then immediately refresh before /secret resolves
  await wrapper.get('select').setValue(productA)
  await flushPromises()
  const rowB = wrapper.findAll('.digital-card-row')[0]
  await rowB.get('[data-test="copy-secret-btn"]').trigger('click')
  await wrapper.findAll('.digital-card-toolbar button').find(b => b.text() === '刷新')!.trigger('click')
  await flushPromises()

  lateCopy.resolve(reply({ id: cardAvail, secretText: 'LEAKED-COPY-AFTER-REFRESH' }))
  await flushPromises()
  expect(writeText).not.toHaveBeenCalled()
  expect(wrapper.text()).not.toContain('LEAKED-COPY-AFTER-REFRESH')
})

it('copies secret only on explicit click with notice and confirms permanent deletion for batch delete', async () => {
  const writeText = vi.fn(async () => undefined)
  Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
  const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)

  let batchPayload: unknown = null
  const fetchMock = vi.fn(async (path: string, init?: RequestInit) => {
    if (path === '/api/merchant/products') {
      return reply([{ id: productA, name: '数字会员', productType: 'digital' }])
    }
    if (path === `/api/merchant/products/${productA}`) {
      return reply({ id: productA, name: '数字会员', variants: [] })
    }
    if (path.startsWith('/api/merchant/card-keys?')) {
      return reply(samplePage({ truncated: false }))
    }
    if (path === `/api/merchant/card-keys/${cardAvail}/secret`) {
      return reply({ id: cardAvail, secretText: 'Shop12379@gmail.com----RealSecret99' })
    }
    if (path === '/api/merchant/card-keys/batch-delete') {
      batchPayload = JSON.parse(String(init?.body))
      return reply({ deleted: 1, skipped: 0 })
    }
    throw new Error('unexpected path: ' + path)
  })

  const wrapper = await mountWithProduct(fetchMock)
  const firstRow = wrapper.findAll('.digital-card-row')[0]

  // Copy explicitly
  await firstRow.get('[data-test="copy-secret-btn"]').trigger('click')
  await flushPromises()
  expect(writeText).toHaveBeenCalledWith('Shop12379@gmail.com----RealSecret99')
  expect(wrapper.get('[role="status"]').text()).toContain('已复制到系统剪贴板')

  // Select available card and batch delete
  await firstRow.get('input[type="checkbox"]').setValue(true)
  await wrapper.get('[data-test="batch-delete-btn"]').trigger('click')
  await flushPromises()

  expect(confirmSpy).toHaveBeenCalledTimes(1)
  expect(confirmSpy.mock.calls[0][0]).toContain('永久删除')
  expect(confirmSpy.mock.calls[0][0]).toContain('无法通过版本回滚恢复')
  expect(batchPayload).toEqual({ ids: [cardAvail] })
  expect(wrapper.get('[role="status"]').text()).toContain('已永久下架 1 条可用卡密')
})
