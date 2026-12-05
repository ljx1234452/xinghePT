<script setup lang="ts">
/**
 * 顾客登录 / 注册表单卡片（真实环境 LiveOrders 与本地交互原型 OrderDesign 复用）。
 * 根据拦截前的目标意图（next，如结算、加购续传、客服咨询等）展示对应的上下文引导文案。
 */
import { onMounted, onUnmounted, reactive, shallowRef } from 'vue'
import { examples, type Customer } from './model'
import { fetchEmailCaptcha, sendEmailLoginOtp, verifyEmailLoginOtp } from './live-api'

type AuthInput = Customer & { password: string }
const props = withDefaults(defineProps<{
  next: 'checkout' | 'orders' | 'addresses' | 'cart' | 'add-to-cart' | 'product' | 'shop' | 'support'
  authenticate: (input: AuthInput, isRegistration: boolean) => string | undefined | Promise<string | undefined>
  emailOtp?: boolean
}>(), { emailOtp: false })
const showExamples = import.meta.env.MODE === 'prototype'
const emit = defineEmits<{ signedIn: []; back: [] }>()
const authMode = shallowRef<'email' | 'password' | 'register'>(props.emailOtp ? 'email' : 'password')
const error = shallowRef('')
const busy = shallowRef(false)
const form = reactive<AuthInput>({ username: '', nickname: '', password: '' })
const email = shallowRef('')
const code = shallowRef('')
const challengeId = shallowRef('')
const captchaId = shallowRef('')
const captchaImage = shallowRef('')
const captchaAnswer = shallowRef('')
const cooldown = shallowRef(0)
let cooldownTimer: number | undefined

function switchMode(next: typeof authMode.value) {
  authMode.value = next
  error.value = ''
  form.password = ''
  if (next === 'email' && !captchaImage.value) void refreshCaptcha()
}

async function refreshCaptcha() {
  try {
    const result = await fetchEmailCaptcha()
    captchaId.value = result.challengeId
    captchaImage.value = result.image
    captchaAnswer.value = ''
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '图形验证码暂时无法加载。' }
}

async function requestCode() {
  if (busy.value || cooldown.value > 0) return
  busy.value = true
  error.value = ''
  try {
    const result = await sendEmailLoginOtp({ email: email.value.trim(), captchaId: captchaId.value, captchaAnswer: captchaAnswer.value.trim() })
    challengeId.value = result.challengeId
    cooldown.value = result.cooldownSeconds || 60
    window.clearInterval(cooldownTimer)
    cooldownTimer = window.setInterval(() => {
      if (cooldown.value <= 1) { cooldown.value = 0; window.clearInterval(cooldownTimer) }
      else cooldown.value--
    }, 1000)
    captchaAnswer.value = ''
    await refreshCaptcha()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '暂时无法发送验证码，请重试。'
    // Server consumes attempted challenges; require a fresh image after both bad answers and throttling.
    await refreshCaptcha()
  } finally { busy.value = false }
}

async function submitEmail() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const session = await verifyEmailLoginOtp({ email: email.value.trim(), challengeId: challengeId.value, code: code.value.trim() })
    if (!session) throw new Error('登录会话已失效，请重试。')
    code.value = ''
    emit('signedIn')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '验证码无效或已过期，请重新获取。'
    code.value = ''
  } finally { busy.value = false }
}

function fillExample(index: number) {
  const { username, password } = examples[index]
  form.username = username
  form.password = password
  error.value = ''
}

async function submit() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    error.value = await props.authenticate({ ...form }, authMode.value === 'register') ?? ''
    if (error.value) return
    form.password = ''
    emit('signedIn')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '暂时无法登录，请重试。'
  } finally {
    busy.value = false
  }
}

onMounted(() => { if (props.emailOtp) void refreshCaptcha() })
onUnmounted(() => window.clearInterval(cooldownTimer))
</script>

<template>
  <section class="auth-page">
    <button type="button" class="back text" @click="emit('back')">‹ 返回店铺</button>
    <div class="card auth-card">
      <div class="choice-row auth-tabs" aria-label="登录方式">
        <button v-if="emailOtp" type="button" :aria-pressed="authMode === 'email'" :disabled="busy" @click="switchMode('email')">邮箱验证码</button>
        <button type="button" :aria-pressed="authMode === 'password'" :disabled="busy" @click="switchMode('password')">账号密码</button>
        <button type="button" :aria-pressed="authMode === 'register'" :disabled="busy" @click="switchMode('register')">注册</button>
      </div>
      <h1>{{ authMode === 'register' ? '注册顾客账号' : authMode === 'email' ? '邮箱验证码登录' : '顾客登录' }}</h1>
      <p v-if="next === 'checkout'" class="subtle">登录后继续购买，已选商品和款式会保留。</p>
      <p v-else-if="next === 'product'" class="subtle">登录后返回刚才浏览的商品。</p>
      <p v-else-if="next === 'shop'" class="subtle">登录后返回刚才浏览的店铺。</p>
      <p v-else-if="next === 'orders'" class="subtle">登录后查看你的订单。</p>
      <p v-else-if="next === 'addresses'" class="subtle">登录后管理常用收货地址。</p>
      <p v-else-if="next === 'add-to-cart'" class="subtle">登录后会加入刚选的商品，并返回商品详情。</p>
      <p v-else-if="next === 'cart'" class="subtle">登录后查看你的购物车。</p>
      <p v-else-if="next === 'support'" class="subtle">登录后向店铺发送消息，或查看已有咨询。</p>
      <form v-if="authMode === 'email'" class="fields email-auth-fields" @submit.prevent="submitEmail">
        <p class="subtle">已有旧账号？请先用账号密码登录，再到账号中绑定邮箱，避免创建重复账号。</p>
        <label>邮箱<input v-model="email" type="email" autocomplete="email" required maxlength="254" placeholder="输入邮箱地址" /></label>
        <div class="email-captcha-row">
          <label>图形验证码<input v-model="captchaAnswer" autocomplete="off" required maxlength="4" placeholder="输入图片中的字符" /></label>
          <button type="button" class="captcha-refresh" :disabled="busy" aria-label="刷新图形验证码" @click="refreshCaptcha">
            <img v-if="captchaImage" :src="captchaImage" alt="图形验证码" /><span v-else>加载验证码</span>
          </button>
        </div>
        <button type="button" class="button secondary" :disabled="busy || cooldown > 0 || !captchaId" @click="requestCode">
          {{ cooldown > 0 ? `请等待 ${cooldown} 秒` : '发送邮箱验证码' }}
        </button>
        <label>邮箱验证码<input v-model="code" inputmode="numeric" autocomplete="one-time-code" required pattern="[0-9]{6}" maxlength="6" placeholder="6 位验证码" /></label>
        <p v-if="cooldown" class="subtle small" role="status">60 秒内可重新发送（剩余 {{ cooldown }} 秒）。</p>
        <button type="submit" class="button primary" :disabled="busy || !challengeId">{{ busy ? '正在处理…' : '邮箱验证码登录' }}</button>
      </form>
      <form v-else class="fields" @submit.prevent="submit">
        <label>用户名<input v-model="form.username" name="username" autocomplete="username" required maxlength="32" placeholder="输入用户名" /></label>
        <label v-if="authMode === 'register'">昵称<input v-model="form.nickname" name="nickname" required maxlength="24" placeholder="输入昵称" /></label>
        <label>密码<input v-model="form.password" type="password" :autocomplete="authMode === 'register' ? 'new-password' : 'current-password'" required maxlength="72" :placeholder="authMode === 'register' ? '至少 8 个字符' : '输入密码'" /></label>
        <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
        <button type="submit" class="button primary" :disabled="busy">{{ busy ? '正在处理…' : authMode === 'register' ? '注册并登录' : '登录' }}</button>
      </form>
      <p v-if="authMode === 'email' && error" class="feedback error" role="alert">{{ error }}</p>
      <div v-if="showExamples && authMode === 'password'" class="example-actions">
        <button type="button" class="text" @click="fillExample(0)">填入演示账号</button>
        <button type="button" class="text" @click="fillExample(1)">使用顾客乙</button>
      </div>
      <p v-if="showExamples && authMode === 'password'" class="subtle small">请使用示例账号和信息体验。</p>
    </div>
  </section>
</template>

<style scoped>
.email-captcha-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: .75rem; }
.captcha-refresh { min-height: 3.2rem; padding: .25rem; border: 1px solid var(--line); border-radius: .65rem; background: white; cursor: pointer; }
.captcha-refresh img { display: block; width: 160px; height: 56px; object-fit: contain; }
</style>
