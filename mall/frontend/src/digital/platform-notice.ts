import { onMounted, onUnmounted, shallowRef } from 'vue'

export const NOTICE_VERSION = '2026-12-03.1'
const storageKey = 'xinghe:platform-notice:seen'
let dismissedInPage = false

export function shouldAutoOpenNotice() {
  if (dismissedInPage) return false
  try { return localStorage.getItem(storageKey) !== NOTICE_VERSION }
  catch { return true }
}

export function markNoticeDismissed() {
  dismissedInPage = true
  try { localStorage.setItem(storageKey, NOTICE_VERSION) }
  catch { /* Keep the dismissal for this page when browser storage is unavailable. */ }
}

export const nightReviewMessage = '夜间可正常下单付款。需人工核款的数字订单，预计于北京时间当日 09:00 起陆续处理。'
export const noticeRules = [
  { title: '付款与核款', text: '请在订单倒计时内完成转账，再点击「我已支付」。已扣款但状态异常时，请联系店主核对，避免重复付款。' },
  { title: '保存查单凭证', text: '游客请在数字订单页点击「保存游客查单凭证」，复制订单号和查询凭证。换设备后可凭这两项查询。已登录买家可在「我的数字订单」查看。' },
  { title: '使用与质保', text: '购买前请查看所选规格的发货内容、使用说明和质保期限。若商品要求首登录屏或修改安全设置，请按详情页说明操作。' },
  { title: '联系店主或平台', text: '订单问题可通过店铺「在线客服」或订单页的客服联系方式咨询。平台客服微信 Micc0316。请提供订单号，截图时遮住密码、验证码、卡密和查询凭证。' },
]

const hour = 3_600_000
const day = 24 * hour

// 北京时间为 UTC+8。按同一个时区计算时段和下一次切换时间。
function beijingTimeOfDay(now: Date) {
  return (now.getTime() + 8 * hour) % day
}

export function isNightReviewTime(now = new Date()) {
  return beijingTimeOfDay(now) < 9 * hour
}

export function useNightReviewTime() {
  const night = shallowRef(isNightReviewTime())
  let timer: number
  function update() {
    window.clearTimeout(timer)
    const now = new Date()
    night.value = isNightReviewTime(now)
    const boundary = night.value ? 9 * hour : day
    timer = window.setTimeout(update, boundary - beijingTimeOfDay(now))
  }
  onMounted(() => {
    update()
    window.addEventListener('focus', update)
    document.addEventListener('visibilitychange', update)
  })
  onUnmounted(() => {
    window.clearTimeout(timer)
    window.removeEventListener('focus', update)
    document.removeEventListener('visibilitychange', update)
  })
  return night
}
