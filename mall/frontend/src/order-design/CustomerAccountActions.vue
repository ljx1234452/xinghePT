<script setup lang="ts">
import { onUnmounted, shallowRef } from 'vue'
import { claimGuestDigitalOrder, fetchEmailCaptcha, sendEmailBindOtp, verifyEmailBindOtp, type CustomerSession } from './live-api'

const props = defineProps<{ session: CustomerSession; binding?: boolean; claiming?: boolean }>()
const emit = defineEmits<{
  bound: [email: string, maskedEmail: string]
  claimed: []
}>()
const open = shallowRef(false)
const busy = shallowRef(false)
const error = shallowRef('')
const notice = shallowRef('')
const email = shallowRef('')
const password = shallowRef('')
const challengeId = shallowRef('')
const otpId = shallowRef('')
const image = shallowRef('')
const answer = shallowRef('')
const code = shallowRef('')
const orderNumber = shallowRef('')
const guestQueryToken = shallowRef('')
const cooldown = shallowRef(0)
let timer: number | undefined

function opened(event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open && !challengeId.value) void refreshCaptcha()
}

async function refreshCaptcha() {
  try {
    const result = await fetchEmailCaptcha()
    challengeId.value = result.challengeId
    image.value = result.image
    answer.value = ''
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '图形验证码暂时无法加载。' }
}

async function sendCode() {
  if (busy.value || cooldown.value > 0) return
  busy.value = true
  error.value = notice.value = ''
  try {
    const result = await sendEmailBindOtp(props.session, {
      email: email.value.trim(), currentPassword: password.value,
      captchaId: challengeId.value, captchaAnswer: answer.value.trim(),
    })
    otpId.value = result.challengeId
    cooldown.value = result.cooldownSeconds || 60
    window.clearInterval(timer)
    timer = window.setInterval(() => {
      if (cooldown.value <= 1) { cooldown.value = 0; window.clearInterval(timer) }
      else cooldown.value--
    }, 1000)
    password.value = ''
    notice.value = '验证码已发送，请检查邮箱。'
    await refreshCaptcha()
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '暂时无法发送验证码，请重试。'
    await refreshCaptcha()
  } finally { busy.value = false }
}

async function verifyCode() {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    const result = await verifyEmailBindOtp(props.session, { email: email.value.trim(), challengeId: otpId.value, code: code.value.trim() })
    emit('bound', result.email, result.maskedEmail)
    notice.value = '邮箱已绑定。'
    email.value = code.value = otpId.value = ''
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '验证码无效或已过期，请重新获取。'
    code.value = ''
  } finally { busy.value = false }
}

async function claim() {
  if (busy.value) return
  busy.value = true
  error.value = notice.value = ''
  try {
    await claimGuestDigitalOrder(props.session, { orderNumber: orderNumber.value.trim(), guestQueryToken: guestQueryToken.value.trim() })
    orderNumber.value = guestQueryToken.value = ''
    notice.value = '认领成功，订单已加入当前账号。'
    emit('claimed')
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '订单不存在或查询凭证无效。' }
  finally { busy.value = false }
}

onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <details v-if="binding" class="customer-account-actions" @toggle="opened">
    <summary>账号设置</summary>
    <section class="customer-account-panel">
      <p v-if="session.email" class="subtle">已绑定邮箱：{{ session.maskedEmail || session.email }}</p>
      <template v-else>
        <h2>绑定邮箱</h2>
        <p class="subtle">绑定前需验证当前密码和邮箱验证码；邮箱仅用于登录。</p>
        <form v-if="!otpId" class="fields" @submit.prevent="sendCode">
          <label>邮箱<input v-model="email" type="email" autocomplete="email" required maxlength="254" /></label>
          <label>当前密码<input v-model="password" type="password" autocomplete="current-password" required maxlength="72" /></label>
          <div class="email-captcha-row">
            <label>图形验证码<input v-model="answer" autocomplete="off" required maxlength="4" /></label>
            <button type="button" class="captcha-refresh" :disabled="busy" aria-label="刷新图形验证码" @click="refreshCaptcha">
              <img v-if="image" :src="image" alt="图形验证码" /><span v-else>加载验证码</span>
            </button>
          </div>
          <button class="button secondary" type="submit" :disabled="busy || cooldown > 0 || !challengeId">
            {{ cooldown ? `请等待 ${cooldown} 秒` : '发送绑定验证码' }}
          </button>
        </form>
        <form v-else class="fields" @submit.prevent="verifyCode">
          <label>邮箱验证码<input v-model="code" inputmode="numeric" autocomplete="one-time-code" required pattern="[0-9]{6}" maxlength="6" /></label>
          <label>当前密码（重新发送时复验）<input v-model="password" type="password" autocomplete="current-password" maxlength="72" /></label>
          <div class="email-captcha-row">
            <label>重发用图形验证码<input v-model="answer" autocomplete="off" maxlength="4" /></label>
            <button type="button" class="captcha-refresh" :disabled="busy || !challengeId" aria-label="刷新图形验证码" @click="refreshCaptcha">
              <img v-if="image" :src="image" alt="图形验证码" /><span v-else>加载验证码</span>
            </button>
          </div>
          <p class="subtle">
            {{ cooldown ? '冷却中，可先填写图形码；倒计时结束后可以重新发送。' : '冷却结束，可填写图形码并复验当前密码重新发送。' }}
            图形码仅用于重新发送验证码；确认绑定只需填写邮箱验证码。
          </p>
          <button class="button secondary" type="button" :disabled="busy || cooldown > 0 || !password || !challengeId || !answer.trim()" @click="sendCode">
            {{ cooldown ? `请等待 ${cooldown} 秒` : '重新发送验证码' }}
          </button>
          <button class="button primary" type="submit" :disabled="busy">确认绑定</button>
        </form>
      </template>
    </section>
  </details>
  <section v-if="claiming" class="customer-claim-panel" aria-labelledby="claim-guest-title">
    <h2 id="claim-guest-title">认领游客数字订单</h2>
    <p class="subtle">输入下单后保存的订单号和游客查询凭证。只有凭证正确时订单才会加入当前账号。</p>
    <form class="fields" @submit.prevent="claim">
      <label>订单号<input v-model="orderNumber" required maxlength="36" autocomplete="off" /></label>
      <label>游客查询凭证<input v-model="guestQueryToken" required maxlength="43" autocomplete="off" /></label>
      <button type="submit" class="button secondary" :disabled="busy">{{ busy ? '正在认领…' : '认领订单' }}</button>
    </form>
  </section>
  <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
  <p v-else-if="notice" class="feedback" role="status">{{ notice }}</p>
</template>

<style scoped>
.customer-account-actions { position: relative; }
.customer-account-actions summary { cursor: pointer; font-weight: 700; }
.customer-account-panel, .customer-claim-panel { margin-block: .75rem 1.25rem; padding: 1rem; border: 1px solid var(--line); border-radius: .8rem; background: var(--surface, white); }
.customer-account-panel h2, .customer-claim-panel h2 { margin-top: 0; font-size: 1.1rem; }
.email-captcha-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: .75rem; }
.captcha-refresh { min-height: 3.2rem; padding: .25rem; border: 1px solid var(--line); border-radius: .65rem; background: white; cursor: pointer; }
.captcha-refresh img { display: block; width: 160px; height: 56px; object-fit: contain; }
</style>
