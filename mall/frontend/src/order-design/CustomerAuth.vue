<script setup lang="ts">
/**
 * 顾客登录 / 注册表单卡片（真实环境 LiveOrders 与本地交互原型 OrderDesign 复用）。
 * 根据拦截前的目标意图（next，如结算、加购续传、客服咨询等）展示对应的上下文引导文案。
 */
import { reactive, shallowRef } from 'vue'
import { examples, type Customer } from './model'

type AuthInput = Customer & { password: string }
const { next, authenticate } = defineProps<{
  next: 'checkout' | 'orders' | 'addresses' | 'cart' | 'add-to-cart' | 'product' | 'shop' | 'support'
  authenticate: (input: AuthInput, isRegistration: boolean) => string | undefined | Promise<string | undefined>
}>()
const showExamples = import.meta.env.MODE === 'prototype'
const emit = defineEmits<{ signedIn: []; back: [] }>()
const register = shallowRef(false)
const error = shallowRef('')
const busy = shallowRef(false)
const form = reactive<AuthInput>({ username: '', nickname: '', password: '' })

function switchMode(next: boolean) {
  register.value = next
  error.value = ''
  form.password = ''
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
    error.value = await authenticate({ ...form }, register.value) ?? ''
    if (error.value) return
    form.password = ''
    emit('signedIn')
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : '暂时无法登录，请重试。'
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="auth-page">
    <button type="button" class="back text" @click="emit('back')">‹ 返回店铺</button>
    <div class="card auth-card">
      <div class="choice-row auth-tabs" aria-label="登录或注册">
        <button type="button" :aria-pressed="!register" :disabled="busy" @click="switchMode(false)">登录</button>
        <button type="button" :aria-pressed="register" :disabled="busy" @click="switchMode(true)">注册</button>
      </div>
      <h1>{{ register ? '注册顾客账号' : '顾客登录' }}</h1>
      <p v-if="next === 'checkout'" class="subtle">登录后继续购买，已选商品和款式会保留。</p>
      <p v-else-if="next === 'product'" class="subtle">登录后返回刚才浏览的商品。</p>
      <p v-else-if="next === 'shop'" class="subtle">登录后返回刚才浏览的店铺。</p>
      <p v-else-if="next === 'orders'" class="subtle">登录后查看你的订单。</p>
      <p v-else-if="next === 'addresses'" class="subtle">登录后管理常用收货地址。</p>
      <p v-else-if="next === 'add-to-cart'" class="subtle">登录后会加入刚选的商品，并返回商品详情。</p>
      <p v-else-if="next === 'cart'" class="subtle">登录后查看你的购物车。</p>
      <p v-else-if="next === 'support'" class="subtle">登录后向店铺发送消息，或查看已有咨询。</p>
      <form class="fields" @submit.prevent="submit">
        <label>用户名<input v-model="form.username" name="username" autocomplete="username" required maxlength="32" placeholder="输入用户名" /></label>
        <label v-if="register">昵称<input v-model="form.nickname" name="nickname" required maxlength="24" placeholder="输入昵称" /></label>
        <label>密码<input v-model="form.password" type="password" :autocomplete="register ? 'new-password' : 'current-password'" required maxlength="72" :placeholder="register ? '至少 8 个字符' : '输入密码'" /></label>
        <p v-if="error" class="feedback error" role="alert">{{ error }}</p>
        <button type="submit" class="button primary" :disabled="busy">{{ busy ? '正在处理…' : register ? '注册并登录' : '登录' }}</button>
      </form>
      <div v-if="showExamples && !register" class="example-actions">
        <button type="button" class="text" @click="fillExample(0)">填入演示账号</button>
        <button type="button" class="text" @click="fillExample(1)">使用顾客乙</button>
      </div>
      <p v-if="showExamples" class="subtle small">请使用示例账号和信息体验。</p>
    </div>
  </section>
</template>
