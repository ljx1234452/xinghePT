import type { BuyerOrder, PublicOrderLookupView } from '../src/digital/api'

export const firstNumber = '00000000-0000-4000-8000-000000000001'
export const secondNumber = '00000000-0000-4000-8000-000000000002'
export const testPhone = '13800138000'
export const testToken = 'A'.repeat(43)
const createdAt = '2026-12-04T02:00:00Z'

export const guideJson = JSON.stringify({
  kind: 'digital_guide_v1',
  overview: {
    title: '合成导览',
    items: [
      { anchor: 'same', label: '第一节入口', summary: '第一节提示' },
      { anchor: 'same', label: '第二节入口', summary: '第二节提示' },
    ],
  },
  sections: [
    { id: 'same', title: '第一节', blocks: [{ type: 'callout', title: '提示', paragraphs: ['<img src=x onerror=alert(1)>'] }] },
    { id: 'same', title: '第二节', blocks: [{ type: 'delivery_format', title: '格式', template: '测试账号 / 测试密码' }] },
  ],
})

export function buyerOrder(overrides: Partial<BuyerOrder> = {}): BuyerOrder {
  return {
    number: firstNumber, shopId: 'b', shopName: '合成店铺 B', productId: 'test-product', itemName: '合成数字商品',
    variantName: '测试款式', quantity: 2, totalCents: 1290, status: 'delivered', paymentChannel: 'wechat_qr',
    deliveryKind: 'card_secret', qrUrl: null, paymentNotice: null, contactWechat: null, deliverySecret: 'synthetic-secret',
    deliveryNote: null, usageGuide: guideJson, maskedRecipient: null, createdAt, buyerMarkedPaidAt: createdAt,
    confirmedPaidAt: createdAt, deliveredAt: createdAt, paymentQrId: null, paymentReviewRequired: false,
    paymentExpiresAt: '2026-12-04T02:30:00Z', merchantViewedAt: null, closedAt: null, closeKind: null, cancelReason: null,
    ...overrides,
  }
}

export function progressOrder(overrides: Partial<PublicOrderLookupView> = {}): PublicOrderLookupView {
  return {
    orderNumber: firstNumber, productTitle: '合成数字商品', status: 'delivered', variantName: '测试款式',
    quantity: 2, totalCents: 1290, createdAt, paidReportedAt: createdAt, confirmedAt: createdAt,
    deliveredAt: createdAt, canViewSecretWithGuestToken: true, ...overrides,
  }
}

export function reply(value: unknown, status = 200) {
  return new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json' } })
}

export function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(complete => { resolve = complete })
  return { promise, resolve }
}
