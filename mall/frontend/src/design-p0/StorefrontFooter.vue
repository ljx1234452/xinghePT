<script setup lang="ts">
/**
 * C 端正规品牌页脚：
 * - 展示「拓行 · 星河商城」品牌标识、100% 真实服务背书及可点开阅读的协议弹窗；
 * - 严禁虚构主体、假备案号或未兑现承诺。
 */
import { nextTick, shallowRef, useTemplateRef } from 'vue'
import xingheLogo from '../assets/brand/xinghe-logo.jpg'

defineProps<{
  shopName?: string
}>()

type PolicyKey = 'terms' | 'privacy' | 'after-sales'

interface PolicyDoc {
  key: PolicyKey
  label: string
  title: string
  sections: { heading: string; body: string }[]
}

const policies: PolicyDoc[] = [
  {
    key: 'terms',
    label: '服务协议',
    title: '星河商城服务协议',
    sections: [
      {
        heading: '1. 平台运营说明',
        body: '星河商城由拓行独立运营，为买家提供数字商品自助下单、订单进度查询与交付凭证管理服务。',
      },
      {
        heading: '2. 下单与价格确认',
        body: '商品规格、实付金额与发货方式均以商品详情页及下单结算页实时展示为准。提交订单前请仔细核对所选规格、联系电话及直充目标账号。',
      },
      {
        heading: '3. 合规使用',
        body: '请通过正规个人场景使用所购数字商品，遵守对应服务方的用户协议，勿将卡密或账号用于违法违规用途。',
      },
    ],
  },
  {
    key: 'privacy',
    label: '隐私政策',
    title: '星河商城隐私政策',
    sections: [
      {
        heading: '1. 信息收集最小化',
        body: '本商城仅在完成下单、进度查询与售后核验所必需的范围内收集信息，包括下单手机号、邮箱（仅在您主动使用邮箱登录时）及直充商品所需的目标账号信息。',
      },
      {
        heading: '2. 传输与本地凭证安全',
        body: '全站采用 HTTPS 加密传输。游客下单生成的查询凭证仅保存在当前浏览器本地存储，您可随时在查单页一键清除，建议妥善备份订单号与查单凭证。',
      },
      {
        heading: '3. 信息保护',
        body: '我们不会向无关第三方出售或非法共享您的订单与联系方式，仅在必要履约与售后核验场景下使用。',
      },
    ],
  },
  {
    key: 'after-sales',
    label: '售后与发货说明',
    title: '售后与发货说明',
    sections: [
      {
        heading: '1. 发货方式与时效',
        body: '标明「自动发货」的数字商品在核款确认后由系统自动处理（本地库存充足时优先本地发货，不足时由上游渠道自动履约）；标明「人工发货」或夜间核款时段的订单按页面提示时效处理。',
      },
      {
        heading: '2. 订单查询与找回',
        body: '您可随时进入「订单查询」页，通过「订单号 + 下单手机号」查看公开进度，或凭「游客查询凭证」查看完整交付内容；登录邮箱账号后也可将游客订单认领至个人名下长期保存。',
      },
      {
        heading: '3. 异常订单处理',
        body: '如付款后长时间未到账、收款码异常或对交付内容有疑问，请保留付款记录并通过页面右下角「在线客服 / 查单售后」联系店铺客服核验处理。',
      },
    ],
  },
]

const activePolicy = shallowRef<PolicyDoc>()
const policyDialog = useTemplateRef<HTMLDialogElement>('policyDialog')

async function openPolicy(doc: PolicyDoc) {
  activePolicy.value = doc
  await nextTick()
  if (policyDialog.value && !policyDialog.value.open) {
    if (typeof policyDialog.value.showModal === 'function') policyDialog.value.showModal()
    else policyDialog.value.setAttribute('open', '')
  }
}

function closePolicy() {
  if (!policyDialog.value) return
  if (typeof policyDialog.value.close === 'function' && policyDialog.value.open) policyDialog.value.close()
  else policyDialog.value.removeAttribute('open')
}
</script>

<template>
  <footer class="storefront-footer" aria-label="品牌与服务说明">
    <div class="storefront-footer-inner">
      <div class="footer-brand-row">
        <img class="footer-brand-mark" :src="xingheLogo" alt="" width="40" height="40" decoding="async" />
        <div class="footer-brand-copy">
          <div class="footer-brand-title">
            <strong>拓行 · 星河商城</strong>
            <span v-if="shopName" class="footer-shop-pill">{{ shopName }}</span>
          </div>
          <p class="footer-brand-desc">
            专注数字商品与官方会员服务，支持自助下单、自动发货与全流程订单进度追踪。
          </p>
        </div>
      </div>

      <p class="footer-trust-bar">
        <svg class="footer-trust-icon" viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M10 2.5 16 5v4.5c0 3.7-2.5 6.8-6 8-3.5-1.2-6-4.3-6-8V5l6-2.5Z" />
          <path d="m7.3 10.1 1.8 1.8 3.6-3.7" />
        </svg>
        <span>拓行独立运营 · 全站 HTTPS 加密 · 7×24 自动发货 · 邮箱与凭证查单找回</span>
      </p>

      <nav class="footer-policy-links" aria-label="协议与说明">
        <button
          v-for="doc in policies"
          :key="doc.key"
          type="button"
          class="footer-policy-btn"
          @click="openPolicy(doc)"
        >
          {{ doc.label }}
        </button>
      </nav>
    </div>

    <dialog
      ref="policyDialog"
      class="policy-dialog"
      aria-labelledby="policy-dialog-title"
      @click.self="closePolicy"
    >
      <div v-if="activePolicy" class="policy-dialog-card">
        <header class="policy-dialog-head">
          <h2 id="policy-dialog-title">{{ activePolicy.title }}</h2>
          <button type="button" class="policy-close" aria-label="关闭说明" @click="closePolicy">×</button>
        </header>
        <div class="policy-dialog-body">
          <section v-for="item in activePolicy.sections" :key="item.heading" class="policy-section">
            <h3>{{ item.heading }}</h3>
            <p>{{ item.body }}</p>
          </section>
        </div>
        <footer class="policy-dialog-foot">
          <button type="button" class="policy-confirm-btn" @click="closePolicy">我知道了</button>
        </footer>
      </div>
    </dialog>
  </footer>
</template>

<style scoped>
.storefront-footer {
  margin-top: clamp(28px, 4vw, 48px);
  border-top: 1px solid #e2e8f0;
  background: #fff;
  color: #334155;
}
.storefront-footer-inner {
  display: grid;
  gap: 14px;
  max-width: 1200px;
  margin-inline: auto;
  padding: clamp(22px, 3vw, 32px) clamp(16px, 3vw, 30px) calc(84px + env(safe-area-inset-bottom));
}
.footer-brand-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}
.footer-brand-mark {
  display: block;
  flex: 0 0 auto;
  width: 40px;
  height: 40px;
  border: 1px solid rgba(148, 184, 255, 0.24);
  border-radius: 10px;
  background: #0d1633;
  box-shadow: 0 4px 12px rgba(15, 23, 42, 0.14);
  object-fit: cover;
}
.footer-brand-copy { min-width: 0; }
.footer-brand-title {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.footer-brand-title strong {
  font-size: 1rem;
  font-weight: 730;
  color: #111827;
}
.footer-shop-pill {
  padding: 2px 8px;
  border: 1px solid #e2e8f0;
  border-radius: 999px;
  background: #f8fafc;
  color: #475569;
  font-size: 0.76rem;
  font-weight: 600;
}
.footer-brand-desc {
  margin: 4px 0 0;
  max-width: 62ch;
  color: #5b6b82;
  font-size: 0.875rem;
  line-height: 1.55;
}
.footer-trust-bar {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  margin: 0;
  padding: 8px 12px;
  width: fit-content;
  max-width: 100%;
  border: 1px solid #e2eaf6;
  border-radius: 10px;
  background: #f6f9fe;
  color: #1e3a6d;
  font-size: 0.82rem;
  font-weight: 620;
  line-height: 1.45;
}
.footer-trust-icon { flex: 0 0 auto; color: #2250b8; }
.footer-policy-links {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 18px;
  padding-top: 2px;
}
.footer-policy-btn {
  padding: 4px 0;
  border: 0;
  background: transparent;
  color: #5b6b82;
  font-size: 0.84rem;
  font-weight: 550;
  cursor: pointer;
}
.footer-policy-btn:hover { color: #1e459f; text-decoration: underline; text-underline-offset: 3px; }

.policy-dialog {
  box-sizing: border-box;
  width: min(32rem, calc(100% - 24px));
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
.policy-dialog::backdrop { background: rgba(15, 23, 42, 0.48); }
.policy-dialog-card { display: grid; }
.policy-dialog-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px;
  border-bottom: 1px solid #eef2f7;
}
.policy-dialog-head h2 { margin: 0; font-size: 1.06rem; font-weight: 720; color: #111827; }
.policy-close {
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
.policy-close:hover { background: #eef2f7; }
.policy-dialog-body { display: grid; gap: 14px; padding: 18px 20px; }
.policy-section h3 { margin: 0 0 4px; font-size: 0.92rem; font-weight: 700; color: #142540; }
.policy-section p { margin: 0; font-size: 0.875rem; line-height: 1.65; color: #475569; }
.policy-dialog-foot {
  display: flex;
  justify-content: flex-end;
  padding: 12px 20px 18px;
  border-top: 1px solid #eef2f7;
}
.policy-confirm-btn {
  min-height: 38px;
  padding: 0 18px;
  border: 1px solid #1e459f;
  border-radius: 10px;
  background: #2250b8;
  color: #fff;
  font-size: 0.88rem;
  font-weight: 650;
  cursor: pointer;
}
.policy-confirm-btn:hover { background: #1a4096; }
</style>
