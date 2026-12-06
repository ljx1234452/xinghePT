<script setup lang="ts">
/**
 * C 端常驻悬浮「在线客服 / 查单售后」入口与弹窗：
 * - 展示店铺真实配置的客服微信号（支持一键复制）、在线客服跳转入口与直达 `/digital.html` 的查单售后入口；
 * - 手机端在存在底部吸底购买栏时自动上移，避免遮挡主购买按钮。
 */
import { nextTick, onUnmounted, shallowRef, useTemplateRef } from 'vue'
import { copyText } from '../copy-text'

const props = defineProps<{
  shopName?: string
  contactWechat?: string
  contactHref?: string
  orderQueryHref: string
  hasStickyBuyBar?: boolean
}>()

const dialog = useTemplateRef<HTMLDialogElement>('supportDialog')
const copyStatus = shallowRef<'idle' | 'copied' | 'manual'>('idle')
let copyTimer: number | undefined

function openDrawer() {
  copyStatus.value = 'idle'
  if (dialog.value && !dialog.value.open) {
    if (typeof dialog.value.showModal === 'function') dialog.value.showModal()
    else dialog.value.setAttribute('open', '')
  }
}

function closeDrawer() {
  if (!dialog.value) return
  if (typeof dialog.value.close === 'function' && dialog.value.open) dialog.value.close()
  else dialog.value.removeAttribute('open')
}

async function copyWechat() {
  const wechat = props.contactWechat?.trim()
  if (!wechat) return
  window.clearTimeout(copyTimer)
  const ok = await copyText(wechat)
  copyStatus.value = ok ? 'copied' : 'manual'
  await nextTick()
  copyTimer = window.setTimeout(() => { copyStatus.value = 'idle' }, 3500)
}

onUnmounted(() => {
  window.clearTimeout(copyTimer)
})
</script>

<template>
  <div class="support-widget" :class="{ 'has-sticky-buybar': hasStickyBuyBar }">
    <button
      type="button"
      class="floating-support-btn"
      aria-haspopup="dialog"
      @click="openDrawer"
    >
      <svg class="support-icon" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M4 13v-1a8 8 0 0 1 16 0v1" />
        <rect x="2" y="13" width="4" height="6" rx="2" />
        <rect x="18" y="13" width="4" height="6" rx="2" />
        <path d="M20 19v1a2 2 0 0 1-2 2h-4" />
      </svg>
      <span class="support-label-full">在线客服 / 查单售后</span>
      <span class="support-label-short" aria-hidden="true">在线客服</span>
    </button>

    <dialog
      ref="supportDialog"
      class="support-dialog"
      aria-labelledby="support-dialog-title"
      @click.self="closeDrawer"
    >
      <div class="support-dialog-card">
        <header class="support-dialog-head">
          <div>
            <h2 id="support-dialog-title">在线客服与查单售后</h2>
            <p v-if="shopName" class="support-shop-sub">{{ shopName }}</p>
          </div>
          <button type="button" class="support-close" aria-label="关闭客服窗口" @click="closeDrawer">×</button>
        </header>

        <div class="support-dialog-body">
          <section class="support-block support-block-primary">
            <div class="support-block-copy">
              <strong>自助查单与售后进度</strong>
              <p>支持下单手机号查进度、游客凭证查卡密，或登录后认领历史订单。</p>
            </div>
            <a class="support-action-primary" :href="orderQueryHref">前往查单 / 售后中心</a>
          </section>

          <section v-if="contactWechat?.trim()" class="support-block">
            <div class="support-block-copy">
              <strong>店铺客服微信</strong>
              <p class="support-wechat-value">{{ contactWechat.trim() }}</p>
            </div>
            <div class="support-copy-row">
              <button type="button" class="support-action-secondary" @click="copyWechat">复制微信号</button>
              <span v-if="copyStatus === 'copied'" class="support-copy-feedback" role="status">已复制</span>
              <span v-else-if="copyStatus === 'manual'" class="support-copy-feedback" role="status">请手动选中微信号复制</span>
            </div>
          </section>

          <section v-if="contactHref" class="support-block">
            <div class="support-block-copy">
              <strong>在线咨询</strong>
              <p>商品规格或使用疑问，可直接联系店铺在线客服。</p>
            </div>
            <a class="support-action-secondary" :href="contactHref">进入在线客服</a>
          </section>

          <p v-if="!contactWechat?.trim() && !contactHref" class="support-empty-note">
            如遇订单异常，请先前往查单中心核对最新处理状态。
          </p>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.floating-support-btn {
  position: fixed;
  z-index: 8;
  right: max(16px, env(safe-area-inset-right));
  bottom: max(18px, env(safe-area-inset-bottom));
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 46px;
  padding: 0 18px;
  border: 1px solid rgba(255, 255, 255, 0.14);
  border-radius: 999px;
  background: #141923;
  box-shadow: 0 10px 26px rgba(15, 23, 42, 0.24);
  color: #fff;
  font-size: 0.9rem;
  font-weight: 650;
  line-height: 1;
  cursor: pointer;
}
.floating-support-btn:hover { background: #1e2636; }
.floating-support-btn:focus-visible { outline: 2px solid #4876d3; outline-offset: 3px; }
.support-icon { flex: 0 0 auto; }
.support-label-short { display: none; }

.support-dialog {
  box-sizing: border-box;
  width: min(26rem, calc(100% - 24px));
  max-height: calc(100dvh - 32px);
  margin: auto;
  padding: 0;
  border: 1px solid #dbe4f0;
  border-radius: 18px;
  background: #fff;
  color: #142540;
  box-shadow: 0 20px 50px rgba(15, 23, 42, 0.22);
  overflow: auto;
}
.support-dialog::backdrop { background: rgba(15, 23, 42, 0.48); }
.support-dialog-card { display: grid; }
.support-dialog-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 20px 14px;
  border-bottom: 1px solid #eef2f7;
}
.support-dialog-head h2 { margin: 0; font-size: 1.08rem; font-weight: 720; color: #111827; }
.support-shop-sub { margin: 2px 0 0; font-size: 0.84rem; color: #5b6b82; }
.support-close {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  flex: 0 0 auto;
  border: 1px solid #e2e8f0;
  border-radius: 999px;
  background: #f8fafc;
  color: #334155;
  font-size: 1.25rem;
  line-height: 1;
}
.support-close:hover { background: #eef2f7; }

.support-dialog-body { display: grid; gap: 12px; padding: 16px 20px 20px; }
.support-block {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid #e5ebf4;
  border-radius: 12px;
  background: #f8fafc;
}
.support-block-primary { border-color: #cfe0fb; background: #f3f7ff; }
.support-block-copy strong { display: block; font-size: 0.94rem; color: #111827; }
.support-block-copy p { margin: 4px 0 0; font-size: 0.85rem; line-height: 1.5; color: #475569; }
.support-wechat-value {
  font-family: var(--font-numeric, inherit);
  font-size: 0.96rem !important;
  font-weight: 700;
  color: #142540 !important;
  user-select: text;
  overflow-wrap: anywhere;
}
.support-copy-row { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.support-copy-feedback { font-size: 0.84rem; font-weight: 600; color: #166534; }
.support-action-primary,
.support-action-secondary {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-height: 40px;
  padding: 0 14px;
  border-radius: 10px;
  font-size: 0.88rem;
  font-weight: 650;
  text-decoration: none;
  cursor: pointer;
}
.support-action-primary {
  border: 1px solid #1e459f;
  background: #2250b8;
  color: #fff;
}
.support-action-primary:hover { background: #1a4096; }
.support-action-secondary {
  border: 1px solid #cbd5e1;
  background: #fff;
  color: #1e293b;
}
.support-action-secondary:hover { border-color: #94a3b8; background: #f8fafc; }
.support-empty-note { margin: 0; font-size: 0.85rem; color: #5b6b82; text-align: center; }

@media (max-width: 640px) {
  .floating-support-btn {
    min-height: 42px;
    padding: 0 14px;
    font-size: 0.84rem;
  }
  .support-widget.has-sticky-buybar .floating-support-btn {
    bottom: calc(66px + env(safe-area-inset-bottom));
  }
}
@media (max-width: 420px) {
  .support-label-full { display: none; }
  .support-label-short { display: inline; }
}
</style>
