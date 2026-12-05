import { enableAutoUnmount, flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import CustomerAuth from '../src/order-design/CustomerAuth.vue'
import { reply } from './digital-fixtures'

enableAutoUnmount(afterEach)
beforeEach(() => { vi.useFakeTimers() })
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals() })

it('keeps the prototype password/register flow isolated unless the live email option is enabled', async () => {
  const authenticate = vi.fn()
  const wrapper = mount(CustomerAuth, { props: { next: 'orders', authenticate } })
  expect(wrapper.text()).toContain('账号密码')
  expect(wrapper.text()).not.toContain('邮箱验证码登录')
  await wrapper.get('button[aria-pressed="false"]').trigger('click')
  expect(wrapper.findAll('input').map(input => input.attributes('name'))).toContain('username')
  expect(authenticate).not.toHaveBeenCalled()
})

it('sends OTP with CSRF, displays the cooldown, and refreshes customer session after verify', async () => {
  const calls: Array<[string, RequestInit | undefined]> = []
  vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
    calls.push([path, init])
    if (path === '/api/customer/auth/captcha') return reply({ challengeId: 'captcha-synthetic', image: 'data:image/png;base64,c3ludGhldGlj' })
    if (path === '/api/customer/csrf') return reply({ csrfHeader: 'X-CSRF-Customer', csrfToken: 'csrf-synthetic', csrfParameter: '_csrf' })
    if (path === '/api/customer/auth/email/send') return reply({ challengeId: 'otp-synthetic', cooldownSeconds: 60 })
    if (path === '/api/customer/auth/email/verify') return reply({ csrfToken: 'rotated-synthetic' })
    if (path === '/api/customer/session') return reply({ nickname: '合成顾客', email: 'buyer@example.test', maskedEmail: 'b***@example.test', csrfHeader: 'X-CSRF-Customer', csrfToken: 'rotated-synthetic', csrfParameter: '_csrf' })
    return reply({}, 404)
  }))
  const wrapper = mount(CustomerAuth, { props: { next: 'orders', emailOtp: true, authenticate: vi.fn() } })
  await flushPromises()
  expect(wrapper.get('h1').text()).toBe('邮箱验证码登录')
  await wrapper.get('input[type="email"]').setValue('buyer@example.test')
  await wrapper.findAll('input').find(input => input.attributes('placeholder') === '输入图片中的字符')!.setValue('A2BC')
  await wrapper.get('button[aria-label="刷新图形验证码"]').trigger('click')
  const send = wrapper.findAll('button').find(button => button.text().includes('发送邮箱验证码'))!
  await send.trigger('click')
  await flushPromises()
  expect(wrapper.text()).toContain('请等待 60 秒')
  expect(send.attributes('disabled')).toBeDefined()
  const otpWrite = calls.find(([path]) => path === '/api/customer/auth/email/send')
  expect(otpWrite?.[1]?.headers).toMatchObject({ 'X-CSRF-Customer': 'csrf-synthetic' })
  expect(JSON.parse(String(otpWrite?.[1]?.body))).toMatchObject({ email: 'buyer@example.test', captchaId: 'captcha-synthetic', captchaAnswer: 'A2BC' })

  await wrapper.get('input[autocomplete="one-time-code"]').setValue('123456')
  await wrapper.get('form.email-auth-fields').trigger('submit')
  await flushPromises()
  expect(calls.map(([path]) => path)).toContain('/api/customer/auth/email/verify')
  expect(calls.map(([path]) => path)).toContain('/api/customer/session')
  expect(wrapper.emitted('signedIn')).toHaveLength(1)
  expect(calls.some(([path, init]) => path === '/api/customer/auth/email/verify' && init?.headers && (init.headers as Record<string, string>)['X-CSRF-Customer'] === 'csrf-synthetic')).toBe(true)
})

it('recovers from throttled sends with a refreshed captcha and leaves password login available', async () => {
  let captchaCount = 0
  vi.stubGlobal('fetch', vi.fn(async (path: string) => {
    if (path === '/api/customer/auth/captcha') return reply({ challengeId: `captcha-${++captchaCount}`, image: 'data:image/png;base64,c3ludGhldGlj' })
    if (path === '/api/customer/csrf') return reply({ csrfHeader: 'X-CSRF-Customer', csrfToken: 'csrf-synthetic' })
    if (path === '/api/customer/auth/email/send') return reply({ detail: '请求过于频繁，请稍后再试。' }, 429)
    return reply({}, 404)
  }))
  const authenticate = vi.fn()
  const wrapper = mount(CustomerAuth, { props: { next: 'orders', emailOtp: true, authenticate } })
  await flushPromises()
  await wrapper.get('input[type="email"]').setValue('buyer@example.test')
  await wrapper.findAll('input').find(input => input.attributes('placeholder') === '输入图片中的字符')!.setValue('A2BC')
  await wrapper.findAll('button').find(button => button.text().includes('发送邮箱验证码'))!.trigger('click')
  await flushPromises()
  expect(wrapper.get('[role="alert"]').text()).toContain('请求过于频繁')
  expect(captchaCount).toBe(2)
  await wrapper.get('button[aria-pressed="false"]').trigger('click')
  expect(wrapper.text()).toContain('用户名')
  expect(authenticate).not.toHaveBeenCalled()
})
