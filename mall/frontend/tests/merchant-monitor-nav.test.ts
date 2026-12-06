import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import DesignApp from '../src/design-p0/DesignApp.vue'
import { readRoute, routeHref } from '../src/design-p0/routes'
import MerchantDigitalWorkspace from '../src/digital/MerchantDigitalWorkspace.vue'
import type { MerchantSession } from '../src/product-api'
import { reply } from './digital-fixtures'

enableAutoUnmount(afterEach)

function merchantSession(tenantId = 'shop-a'): MerchantSession {
  return {
    tenantId,
    shopName: '合成数字店',
    csrfHeader: 'X-CSRF-TOKEN',
    csrfParameter: '_csrf',
    csrfToken: 'csrf-token-a',
    mustChangePassword: false,
  }
}

function monitorOverviewPayload() {
  return {
    checkedAt: '2026-12-06T08:00:00Z',
    running: false,
    activeAlerts: 2,
    webhookEnabled: true,
    webhookConfigured: true,
    upstream: {
      enabled: true,
      boundVariants: 2,
      freshVariants: 2,
      staleVariants: 0,
      connection: {
        checkedAt: '2026-12-06T08:00:00Z',
        ok: true,
        durationMs: 120,
        balanceCents: 18800,
        balanceCheckedAt: '2026-12-06T08:00:00Z',
      },
    },
    orders: {
      paidPendingConfirm: 1,
      reconcileRequired: 0,
      manualRecharge: 0,
      refundPending: 0,
      latePendingRefund: 0,
      fulfillmentExceptions: 0,
      oldestUnclaimedSeconds: 180,
      exceptionNotificationsFailed: 0,
    },
    alerts: [
      {
        key: 'order:pending-confirm',
        severity: 'warning',
        title: '存在待核款订单',
        detail: '请核实买家付款凭证',
        route: 'digital/orders/ORD-1001',
        status: 'active',
        updatedAt: '2026-12-06T08:00:00Z',
      },
      {
        key: 'cards:low',
        severity: 'warning',
        title: '本地卡密库存偏低',
        detail: '请及时补充卡密池',
        route: 'digital/cards',
        status: 'active',
        updatedAt: '2026-12-06T08:00:00Z',
      },
      {
        key: 'monitor:self',
        severity: 'warning',
        title: '聚合告警摘要',
        detail: '无需重复跳转中控台',
        route: 'digital/monitor',
        status: 'active',
        updatedAt: '2026-12-06T08:00:00Z',
      },
    ],
    notifications: [],
  }
}

function stubMerchantFetch() {
  const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input)
    if (url.includes('/api/merchant/session')) return reply(merchantSession())
    if (url.includes('/api/merchant/monitor/overview')) return reply(monitorOverviewPayload())
    if (url.includes('/api/merchant/digital-orders')) return reply([])
    if (url.includes('/api/merchant/upstream/status')) return reply({ enabled: false })
    if (url.includes('/api/merchant/payment-settings')) {
      return reply({
        paymentNotice: '',
        contactWechat: '',
        webhookUrl: '',
        webhookConfigured: false,
        wechatQrUrl: '',
        alipayQrUrl: '',
      })
    }
    if (url.includes('/api/merchant/payment-qrs')) return reply([])
    if (url.includes('/api/merchant/card-keys')) {
      return reply({ items: [], truncated: false, counts: { available: 0, reserved: 0, sold: 0, scope: 'page' } })
    }
    if (url === '/api/merchant/products') return reply([])
    if (url.includes('/api/merchant/products?')) {
      return reply({ items: [], page: 1, pageSize: 20, total: 0, totalPages: 1, counts: { all: 0, published: 0, unpublished: 0 } })
    }
    if (url.includes('/api/merchant/orders')) return reply({ items: [], total: 0 })
    return reply({})
  })
  vi.stubGlobal('fetch', fetchMock)
  return fetchMock
}

beforeEach(() => {
  window.scrollTo = vi.fn()
  window.history.replaceState(null, '', '#products')
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  window.history.replaceState(null, '', '#products')
})

it('parses both #monitor and legacy #digital/monitor into the top-level monitor route', () => {
  expect(readRoute('#monitor').route).toEqual({ kind: 'monitor' })
  expect(readRoute('#monitor/').route).toEqual({ kind: 'monitor' })
  expect(readRoute('#digital/monitor').route).toEqual({ kind: 'monitor' })
  expect(readRoute('#digital/monitor?from=feishu').route).toEqual({ kind: 'monitor' })
  expect(routeHref({ kind: 'monitor' })).toBe('#monitor')

  expect(readRoute('#digital/orders').route).toEqual({ kind: 'digital', tab: 'orders', number: undefined })
  expect(readRoute('#digital/orders/ORD-1001').route).toEqual({ kind: 'digital', tab: 'orders', number: 'ORD-1001' })
  expect(readRoute('#digital/settings').route).toEqual({ kind: 'digital', tab: 'settings', number: undefined })
  expect(readRoute('#digital/cards').route).toEqual({ kind: 'digital', tab: 'cards', number: undefined })
})

it('removes duplicate monitor tab from MerchantDigitalWorkspace', () => {
  stubMerchantFetch()
  const wrapper = mount(MerchantDigitalWorkspace, {
    props: { session: merchantSession(), tab: 'orders' },
  })
  const tabs = wrapper.findAll('.digital-nav a')
  expect(tabs.map(a => a.text())).toEqual(['数字订单', '收款与通知', '本地卡密池'])
  expect(tabs.map(a => a.attributes('href'))).toEqual(['#digital/orders', '#digital/settings', '#digital/cards'])
})

it('promotes monitor center to top-level navigation and highlights only monitor on #monitor', async () => {
  stubMerchantFetch()
  window.history.replaceState(null, '', '#monitor')

  const wrapper = mount(DesignApp)
  await flushPromises()

  const navLinks = wrapper.findAll('.nav-links a')
  const monitorLink = navLinks.find(a => a.attributes('href') === '#monitor')
  expect(monitorLink).toBeDefined()
  expect(monitorLink!.text()).toContain('监控中台')
  expect(monitorLink!.attributes('aria-current')).toBe('page')

  const activeNavLinks = navLinks.filter(a => a.attributes('aria-current') === 'page')
  expect(activeNavLinks).toHaveLength(1)
  expect(activeNavLinks[0].attributes('href')).toBe('#monitor')

  expect(wrapper.get('.breadcrumb').text()).toContain('监控中台')
  expect(wrapper.find('.digital-nav').exists()).toBe(false)
  expect(wrapper.get('.monitor-section h1').text()).toBe('监控中台')
})

it('keeps legacy #digital/monitor deep links working and highlights outer monitor nav', async () => {
  stubMerchantFetch()
  window.history.replaceState(null, '', '#digital/monitor')

  const wrapper = mount(DesignApp)
  await flushPromises()

  const activeNavLinks = wrapper.findAll('.nav-links a[aria-current="page"]')
  expect(activeNavLinks).toHaveLength(1)
  expect(activeNavLinks[0].attributes('href')).toBe('#monitor')
  expect(wrapper.get('.breadcrumb').text()).toContain('监控中台')
  expect(wrapper.find('.digital-nav').exists()).toBe(false)
  expect(wrapper.get('.monitor-section h1').text()).toBe('监控中台')

  // Quick links inside monitor center navigate to digital workspace and highlight outer digital nav
  const alertLinks = wrapper.findAll('.monitor-list .monitor-link')
  expect(alertLinks.map(a => a.attributes('href'))).toEqual(['#digital/orders/ORD-1001', '#digital/cards'])

  await wrapper.get('.monitor-box a[href="#digital/orders"]').trigger('click')
  await flushPromises()
  expect(window.location.hash).toBe('#digital/orders')
  const digitalActive = wrapper.findAll('.nav-links a[aria-current="page"]')
  expect(digitalActive).toHaveLength(1)
  expect(digitalActive[0].attributes('href')).toBe('#digital/orders')
  expect(wrapper.find('.digital-nav').exists()).toBe(true)

  // Navigate back to monitor via outer nav, then jump to settings and cards
  await wrapper.get('.nav-links a[href="#monitor"]').trigger('click')
  await flushPromises()
  expect(window.location.hash).toBe('#monitor')

  await wrapper.get('a[href="#digital/settings"]').trigger('click')
  await flushPromises()
  expect(window.location.hash).toBe('#digital/settings')
  expect(wrapper.get('.digital-nav a[href="#digital/settings"]').attributes('aria-current')).toBe('page')

  await wrapper.get('.nav-links a[href="#monitor"]').trigger('click')
  await flushPromises()
  await wrapper.get('a[href="#digital/cards"]').trigger('click')
  await flushPromises()
  expect(window.location.hash).toBe('#digital/cards')
  expect(wrapper.get('.digital-nav a[href="#digital/cards"]').attributes('aria-current')).toBe('page')
})
