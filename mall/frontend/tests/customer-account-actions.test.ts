import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, expect, it, vi } from 'vitest'
import CustomerAccountActions from '../src/order-design/CustomerAccountActions.vue'
import { reply } from './digital-fixtures'

enableAutoUnmount(afterEach)
afterEach(() => vi.unstubAllGlobals())

const session = {
  nickname: '合成顾客', email: null, maskedEmail: null,
  csrfHeader: 'X-CSRF-Customer', csrfToken: 'csrf-synthetic', csrfParameter: '_csrf',
}

it('claims with the original order credentials and refreshes the digital list without showing order details', async () => {
  const fetch = vi.fn(async (_path: string, _init?: RequestInit) => new Response(null, { status: 204 }))
  vi.stubGlobal('fetch', fetch)
  const wrapper = mount(CustomerAccountActions, { props: { session, claiming: true } })
  await wrapper.get('input').setValue('synth-order-123')
  await wrapper.findAll('input')[1].setValue('synthetic-guest-query-token')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  expect(fetch).toHaveBeenCalledWith('/api/customer/digital-orders/claim', expect.objectContaining({
    method: 'POST', headers: expect.objectContaining({ 'X-CSRF-Customer': 'csrf-synthetic' }),
  }))
  expect(JSON.parse(String(fetch.mock.calls[0][1]?.body))).toEqual({ orderNumber: 'synth-order-123', guestQueryToken: 'synthetic-guest-query-token' })
  expect(wrapper.emitted('claimed')).toHaveLength(1)
  expect(wrapper.text()).toContain('认领成功')
  expect(wrapper.text()).not.toContain('卡密')
})

it('keeps a uniform not-found message for bad credentials and provides old-account email binding', async () => {
  const fetch = vi.fn(async () => reply({ detail: '订单不存在或查询凭证无效' }, 404))
  vi.stubGlobal('fetch', fetch)
  const wrapper = mount(CustomerAccountActions, { props: { session, binding: true, claiming: true } })
  ;(wrapper.get('details').element as HTMLDetailsElement).open = true
  await wrapper.get('details').trigger('toggle')
  await flushPromises()
  expect(fetch).toHaveBeenCalledWith('/api/customer/auth/captcha', expect.any(Object))
  expect(wrapper.text()).toContain('绑定邮箱')
  expect(wrapper.text()).toContain('当前密码')
  await wrapper.findAll('input')[0].setValue('synth-order-123')
  await wrapper.findAll('input')[1].setValue('wrong-token')
  await wrapper.findAll('form').at(-1)!.trigger('submit')
  await flushPromises()
  expect(wrapper.get('[role="alert"]').text()).toContain('订单不存在或查询凭证无效')
  expect(wrapper.text()).not.toContain('归属')
})

it('rechecks the current password to request a binding code and updates the current customer email', async () => {
  const calls: Array<[string, RequestInit | undefined]> = []
  vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
    calls.push([path, init])
    if (path === '/api/customer/auth/captcha') return reply({ challengeId: 'captcha-synthetic', image: 'data:image/png;base64,c3ludGhldGlj' })
    if (path === '/api/customer/email/bind/send') return reply({ challengeId: 'bind-synthetic', cooldownSeconds: 60 })
    if (path === '/api/customer/email/bind/verify') return reply({ email: 'buyer@example.test', maskedEmail: 'b***@example.test' })
    return reply({}, 404)
  }))
  const wrapper = mount(CustomerAccountActions, { props: { session, binding: true } })
  ;(wrapper.get('details').element as HTMLDetailsElement).open = true
  await wrapper.get('details').trigger('toggle')
  await flushPromises()
  await wrapper.find('input[type="email"]').setValue('buyer@example.test')
  await wrapper.find('input[type="password"]').setValue('Synthetic-Pass-42')
  const captchaInput = wrapper.findAll('input').find(input => input.attributes('maxlength') === '4')!
  await captchaInput.setValue('A2BC')
  await wrapper.findAll('form')[0].trigger('submit')
  await flushPromises()
  const sent = calls.find(([path]) => path === '/api/customer/email/bind/send')
  expect(sent?.[1]?.headers).toMatchObject({ 'X-CSRF-Customer': 'csrf-synthetic' })
  expect(JSON.parse(String(sent?.[1]?.body))).toMatchObject({ email: 'buyer@example.test', currentPassword: 'Synthetic-Pass-42' })
  expect(wrapper.text()).toContain('验证码已发送')
  await wrapper.find('input[autocomplete="one-time-code"]').setValue('123456')
  await wrapper.findAll('form')[0].trigger('submit')
  await flushPromises()
  expect(wrapper.emitted('bound')).toEqual([['buyer@example.test', 'b***@example.test']])
  expect(wrapper.text()).toContain('邮箱已绑定')
})
