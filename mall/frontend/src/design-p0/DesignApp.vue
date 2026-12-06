<script setup lang="ts">
/**
 * B 端商家工作台与 C 端公开店铺统一宿主应用（DesignApp）：
 * - 路由与视图编排：在同一 SPA 内按 Hash 切换 B 端（商品管理/新建/编辑/预览、订单、售后、人工客服、智能客服配置）与 C 端店铺橱窗（`#shop/:shopId/:productId`）；
 * - 会话与首登改密门禁：管理商家登录态、首次登录强制修改临时密码拦截、会话过期时挂起并在同租户重登后无损恢复未保存的商品编辑器（`suspendedEditorShop`）；
 * - 商品写操作闭环：统一协调新建/编辑保存（409 乐观锁冲突保留草稿）、单品上下架、每批 50 条分片提交的批量上下架与全店缺货下架；
 * - C 端浏览体验：记录每个店铺目录页的筛选 Hash 与纵向滚动位置（`catalogPositions`），从商品详情返回店铺列表时精准还原滚动高度。
 */
import { computed, nextTick, onMounted, onUnmounted, shallowRef, useTemplateRef, watch } from 'vue'
import MerchantPasswordChange from '../MerchantPasswordChange.vue'
import ProductEditor from './ProductEditor.vue'
import MerchantOrders from './MerchantOrders.vue'
import MerchantDigitalWorkspace from '../digital/MerchantDigitalWorkspace.vue'
import MerchantMonitorCenter from '../digital/MerchantMonitorCenter.vue'
import { orderHref as guestOrderHref, shopPaymentInfo } from '../digital/api'
import MerchantAfterSales from './MerchantAfterSales.vue'
import MerchantAssistant from './MerchantAssistant.vue'
import MerchantNavIcon from './MerchantNavIcon.vue'
import SupportWorkspace from '../order-design/SupportWorkspace.vue'
import CustomerHeader from '../order-design/CustomerHeader.vue'
import { shopAssistantHref } from '../order-design/support'
import ProductList from './ProductList.vue'
import ProductPreview from './ProductPreview.vue'
import PublicShop from './PublicShop.vue'
import StorefrontFooter from './StorefrontFooter.vue'
import StorefrontSupportWidget from './StorefrontSupportWidget.vue'
import PlatformNoticeModal from '../digital/PlatformNoticeModal.vue'
import xingheLogo from '../assets/brand/xinghe-logo.jpg'
import * as api from './live-api'
import { getCustomerSession, OrderRequestError } from '../order-design/live-api'
import { defaultQuery, matchesQuery, type ListQuery, type Product, type ProductInput, type ProductPage, type PublicationItem, type PublicationResult } from './model'
import * as prototypeCatalog from './prototype-catalog'
import type { ShopId } from './prototype-catalog'
import { afterSalesHref, ordersHref, readRoute, readShopFilters, routeHref, shopHref, type ProductRoute, type ShopFilters } from './routes'

const live = import.meta.env.MODE !== 'prototype'
const previewCatalog = (import.meta.env.MODE === 'prototype' ? prototypeCatalog : undefined)!
const sessionKey = 'xinghe-p0-design-session-v1'
function readSession(): ShopId | null {
  try {
    const saved = sessionStorage.getItem(sessionKey)
    if (saved === 'signed-out') return null
    if (saved === 'b') return 'b'
  } catch { /* The offline demo can run with browser storage disabled. */ }
  return 'a'
}

function setDemoSession(shop: ShopId | null) {
  demoSession.value = shop
  try { sessionStorage.setItem(sessionKey, shop ?? 'signed-out') }
  catch { /* Keep the current-session selection in memory. */ }
}

const hash = shallowRef(window.location.hash || '#products')
const locationState = computed(() => readRoute(hash.value))
const route = computed(() => locationState.value.route)
const query = computed(() => locationState.value.query)
const lastProductQuery = shallowRef(defaultQuery)
const orderSection = computed(() => route.value.kind === 'orders')
const digitalSection = computed(() => route.value.kind === 'digital')
const monitorSection = computed(() => route.value.kind === 'monitor')
const afterSaleSection = computed(() => route.value.kind === 'after-sales')
const assistantSection = computed(() => route.value.kind === 'assistant')
const supportSection = computed(() => route.value.kind === 'support')
const afterSaleId = computed(() => route.value.kind === 'after-sales' ? route.value.id : undefined)
const orderNumber = computed(() => route.value.kind === 'orders' ? route.value.number : undefined)
const listHref = computed(() => routeHref({ kind: 'list' }, orderSection.value || digitalSection.value || monitorSection.value || afterSaleSection.value || supportSection.value || assistantSection.value ? lastProductQuery.value : query.value))
const demoSession = shallowRef<ShopId | null>(live ? null : readSession())
const liveSession = shallowRef<api.MerchantSession>()
const passwordRequired = computed(() => liveSession.value?.mustChangePassword === true)
const session = computed(() => live ? (passwordRequired.value ? null : liveSession.value?.tenantId ?? null) : demoSession.value)
const checkingSession = shallowRef(live)
const checkingError = shallowRef('')
const loggingIn = shallowRef(false)
const loggingOut = shallowRef(false)
const lastShop = shallowRef<ShopId>(demoSession.value ?? 'a')
const shopName = computed(() => live ? liveSession.value?.shopName ?? '' : previewCatalog.shops[demoSession.value ?? lastShop.value].name)
const shopMark = computed(() => live ? Array.from(shopName.value)[0] : previewCatalog.shops[demoSession.value ?? lastShop.value].mark)
const publicShop = computed(() => route.value.kind === 'shop' ? route.value.shop : undefined)
const customerPages = computed(() => '/orders.html' + (publicShop.value ? '?shop=' + encodeURIComponent(publicShop.value) : ''))
const isPublic = computed(() => route.value.kind === 'shop')
const customerSignedIn = shallowRef(false)
const accountHref = computed(() => {
  if (customerSignedIn.value) return customerPages.value + '#orders'
  const params = new URLSearchParams({ shop: publicShop.value ?? '', returnTo: hash.value })
  return '/orders.html?' + params + '#orders'
})

watch(isPublic, (publicPage, _, onCleanup) => {
  customerSignedIn.value = false
  if (!live || !publicPage) return
  let request: AbortController | undefined
  async function refreshCustomer() {
    request?.abort()
    const controller = new AbortController()
    request = controller
    try {
      const viewer = await getCustomerSession(controller.signal)
      if (!controller.signal.aborted) customerSignedIn.value = !!viewer
    } catch {
      if (!controller.signal.aborted) customerSignedIn.value = false
    }
  }
  void refreshCustomer()
  function onVisible() { if (document.visibilityState === 'visible') void refreshCustomer() }
  document.addEventListener('visibilitychange', onVisible)
  function restored(event: PageTransitionEvent) { if (event.persisted) void refreshCustomer() }
  window.addEventListener('pageshow', restored)
  onCleanup(() => {
    request?.abort()
    document.removeEventListener('visibilitychange', onVisible)
    window.removeEventListener('pageshow', restored)
  })
}, { immediate: true })
const isEditor = computed(() => route.value.kind === 'new' || route.value.kind === 'edit')
const publicProducts = shallowRef<Product[]>([])
const digitalStorefront = computed(() => activeProduct.value?.productType === 'digital'
  || (publicProducts.value.length > 0 && publicProducts.value.every(product => product.productType === 'digital')))
const publicDirectory = shallowRef<api.PublicShopSummary[]>()
const currentPublicShop = computed(() => publicDirectory.value?.find(store => store.id === publicShop.value))
const publicShopContactWechat = shallowRef('')
watch(publicShop, (shop, _, onCleanup) => {
  publicShopContactWechat.value = ''
  if (!live || !shop) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  void shopPaymentInfo(shop, controller.signal)
    .then(info => {
      if (!controller.signal.aborted) publicShopContactWechat.value = info.contactWechat?.trim() ?? ''
    })
    .catch(() => {
      if (!controller.signal.aborted) publicShopContactWechat.value = ''
    })
}, { immediate: true })
const publicFilters = computed(() => readShopFilters(hash.value))
const missingShop = shallowRef(false)
const merchantReturnHref = shallowRef('')
const catalogPositions = new Map<string, { href: string; top: number }>()
let scrollOnReturn: { href: string; top: number } | undefined
const listResult = shallowRef<ProductPage>()
const activeProduct = shallowRef<Product>()
const defaultPageTitle = document.title
watch([route, activeProduct, currentPublicShop], () => {
  if (route.value.kind !== 'shop') {
    document.title = defaultPageTitle
    return
  }
  const title = route.value.id && activeProduct.value?.id === route.value.id ? activeProduct.value.name : currentPublicShop.value?.name
  document.title = title || '星河商城'
}, { immediate: true })
const loading = shallowRef(true)
const readError = shallowRef('')
const missing = shallowRef(false)
const editorReady = shallowRef(false)
const editorDirty = shallowRef(false)
const pendingImage = shallowRef(false)
const editorKey = shallowRef(0)
const suspendedEditorShop = shallowRef<string>()
const saving = shallowRef(false)
const saveError = shallowRef('')
const saveFieldErrors = shallowRef<api.FieldErrors>()
const conflict = shallowRef(false)
const writingId = shallowRef<string>()
const rowFeedback = shallowRef<{ id: string; message: string }>()
const selectedIds = shallowRef<ReadonlySet<string>>(new Set())
const batchBusy = shallowRef(false)
type BatchMode = 'selected' | 'outOfStock'
const batchTarget = shallowRef<{ mode: BatchMode; products: PublicationItem[]; published: boolean; skipped: number; outOfStock: number }>()
const findingOutOfStock = shallowRef(false)
const batchResult = shallowRef<{
  mode: BatchMode; published: boolean; saved: number; skipped: number; failures: { id: string; name: string; reason: string }[]
}>()
const batchRetryAvailable = computed(() => batchResult.value?.mode === 'selected'
  && batchResult.value.failures.some(failure => selectedIds.value.has(failure.id)))
const notice = shallowRef<{ text: string; href?: string; link?: string; reset?: boolean; queued?: boolean }>()
const scenarioOpen = shallowRef(false)
const scenarioMenu = shallowRef<HTMLElement>()
const scenarioToggle = shallowRef<HTMLButtonElement>()
const accountSelect = shallowRef<HTMLSelectElement>()
const nextFailure = shallowRef<'read' | 'save' | 'publication' | 'batchPublication'>()
const authMessage = shallowRef('')
const passwordChanged = shallowRef(false)
const passwordDialogOpen = shallowRef(false)
const merchantLoginUsername = useTemplateRef<HTMLInputElement>('merchantLoginUsername')
const publicationDialog = shallowRef<HTMLDialogElement>()
const publicationTarget = shallowRef<Product>()
const mainRegion = shallowRef<HTMLElement>()
let readSequence = 0
let resumeEditor = false
let checkedLiveSession = false

const delay = (milliseconds: number) => new Promise<void>(resolve => window.setTimeout(resolve, milliseconds))

function takeFailure(kind: NonNullable<typeof nextFailure.value>) {
  if (live || nextFailure.value !== kind) return false
  nextFailure.value = undefined
  if (notice.value?.queued) notice.value = undefined
  return true
}

function productHref(kind: ProductRoute, id?: string) {
  return routeHref(kind === 'new' || !id ? { kind: 'new' } : { kind, id }, query.value)
}

function publicHref(shop: string, id?: string) {
  return shopHref(shop, id)
}

function publicDetailHref(id: string) {
  return shopHref(publicShop.value ?? '', id)
}

const returnToShop = computed(() => {
  const current = route.value
  if (current.kind !== 'shop') return ''
  if (!current.id) return shopHref(current.shop)
  return catalogPositions.get(current.shop)?.href ?? shopHref(current.shop)
})

function publicShareHref(shop: string, id: string) {
  const link = new URL(window.location.href)
  link.search = ''
  link.hash = shopHref(shop, id)
  return link.href
}

function changePublicFilters(patch: Partial<ShopFilters>) {
  const current = route.value
  if (current.kind !== 'shop' || current.id) return
  const target = shopHref(current.shop, undefined, { ...publicFilters.value, ...patch })
  if (target !== hash.value) commitHash(target, true)
}

/** 页面切换前置处理：记忆 B 端最后一次商品列表查询参数、记录 C 端店铺目录滚动位置及从 B 端进入店铺预览时的返回锚点 */
function preparePageChange(target: string) {
  const current = route.value
  const next = readRoute(target).route
  if (current.kind !== 'shop' && current.kind !== 'orders' && current.kind !== 'digital' && current.kind !== 'monitor' && current.kind !== 'after-sales' && current.kind !== 'support' && current.kind !== 'assistant') lastProductQuery.value = query.value
  if (current.kind === 'shop' && !current.id) {
    catalogPositions.set(current.shop, { href: hash.value, top: window.scrollY })
  }
  const position = next.kind === 'shop' && !next.id ? catalogPositions.get(next.shop) : undefined
  scrollOnReturn = position?.href === target ? position : undefined
  if (current.kind !== 'shop' && next.kind === 'shop') merchantReturnHref.value = hash.value
  if (next.kind !== 'shop') merchantReturnHref.value = ''
}

function clearEditor() {
  editorReady.value = false
  editorDirty.value = false
  pendingImage.value = false
  saveError.value = ''
  saveFieldErrors.value = undefined
  conflict.value = false
  suspendedEditorShop.value = undefined
  activeProduct.value = undefined
  editorKey.value++
}

/** 离开当前页面或切换账号前的脏状态守卫：保存进行中禁止离开，有未保存修改或读取中图片时弹窗确认 */
function canLeave(message = '有未保存的商品修改。确定要离开吗？') {
  if (saving.value) return false
  return !(editorDirty.value || pendingImage.value) || window.confirm(message)
}

function commitHash(target: string, replace = false) {
  if (replace) window.history.replaceState(null, '', target)
  else window.history.pushState(null, '', target)
  hash.value = target
}

function navigate(target: string, options: { replace?: boolean; keepNotice?: boolean; focus?: boolean } = {}) {
  if (target === hash.value) return
  if (!canLeave()) return
  preparePageChange(target)
  clearEditor()
  closeScenarios()
  rowFeedback.value = undefined
  batchResult.value = undefined
  if (!options.keepNotice) notice.value = undefined
  commitHash(target, options.replace)
  if (options.focus) focusPage()
}

function focusPage() {
  void nextTick(() => {
    if (!scrollOnReturn) window.scrollTo(0, 0)
    mainRegion.value?.focus({ preventScroll: true })
  })
}

function onLinkClick(event: MouseEvent) {
  const target = event.target
  if (!(target instanceof Element)) return
  if (scenarioOpen.value && !target.closest('.scenario')) closeScenarios()
  if (event.defaultPrevented || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
  const link = target.closest<HTMLAnchorElement>('a[href^="#"]')
  if (!link || link.target || link.hasAttribute('download')) return
  event.preventDefault()
  navigate(link.getAttribute('href')!, { focus: true })
}

function onHashChange() {
  const requested = window.location.hash || '#products'
  if (requested === hash.value) return
  if (passwordDialogOpen.value || !canLeave()) {
    window.history.replaceState(null, '', hash.value)
    return
  }
  preparePageChange(requested)
  clearEditor()
  notice.value = undefined
  rowFeedback.value = undefined
  batchResult.value = undefined
  hash.value = requested
  focusPage()
}

function onBeforeUnload(event: BeforeUnloadEvent) {
  event.preventDefault()
  event.returnValue = ''
}

watch(() => editorDirty.value || pendingImage.value || saving.value, pending => {
  if (pending) window.addEventListener('beforeunload', onBeforeUnload)
  else window.removeEventListener('beforeunload', onBeforeUnload)
})

function changeQuery(patch: Partial<ListQuery>) {
  const keys = Object.keys(patch)
  const pageOnly = keys.length === 1 && 'page' in patch
  const next = { ...query.value, ...patch, page: pageOnly ? patch.page! : 1 }
  if (patch.keyword !== undefined) next.keyword = patch.keyword.trim()
  const typing = keys.every(key => key === 'keyword' || key === 'page') && !pageOnly
  navigate(routeHref({ kind: 'list' }, next), { replace: typing, keepNotice: Boolean(notice.value?.queued) })
}

function resetQuery() {
  navigate(routeHref({ kind: 'list' }))
}

/** 按当前路由异步加载商品列表、单品详情或公开店铺数据，通过 `readSequence` 丢弃过期并发请求并在完成后还原店铺滚动位置 */
async function loadCurrent() {
  const sequence = ++readSequence
  const current = route.value
  const currentQuery = query.value
  const shop = session.value
  const demoShop = demoSession.value
  missing.value = false
  missingShop.value = false
  readError.value = ''

  if (current.kind === 'orders' || current.kind === 'digital' || current.kind === 'monitor' || current.kind === 'after-sales' || current.kind === 'support' || current.kind === 'assistant' || (current.kind !== 'shop' && !shop)) {
    loading.value = false
    return
  }
  if (resumeEditor) {
    resumeEditor = false
    loading.value = false
    return
  }
  loading.value = true
  const fail = current.kind !== 'shop' && current.kind !== 'new' && takeFailure('read')
  if (!live) await delay(150)

  try {
    if (sequence !== readSequence) return
    if (fail) throw new Error('商品加载失败，请重试。')
    switch (current.kind) {
      case 'list': {
        const page = live ? await api.loadPage(shop!, currentQuery) : previewCatalog.getPage(demoShop!, currentQuery)
        if (sequence !== readSequence) return
        listResult.value = page
        if (selectedIds.value.size) {
          selectedIds.value = new Set(page.items.filter(product => selectedIds.value.has(product.id)).map(product => product.id))
        }
        if (page.page !== currentQuery.page) {
          commitHash(routeHref(current, { ...currentQuery, page: page.page }), true)
        }
        break
      }
      case 'new':
        editorReady.value = true
        break
      case 'edit':
      case 'preview': {
        const product = live ? await api.loadMerchantProduct(shop!, current.id) : previewCatalog.getProduct(demoShop!, current.id)
        if (sequence !== readSequence) return
        activeProduct.value = product
        missing.value = !product
        editorReady.value = current.kind === 'edit' && !missing.value
        break
      }
      case 'shop': {
        activeProduct.value = undefined
        publicProducts.value = []
        const directory = live ? await api.loadPublicShops() : previewCatalog.shopIds.map(id => ({ id, name: previewCatalog.shops[id].name }))
        if (sequence !== readSequence) return
        publicDirectory.value = directory
        if (!directory.some(store => store.id === current.shop)) {
          missingShop.value = true
          break
        }
        if (current.id) {
          const product = live ? await api.loadPublicProduct(current.shop, current.id)
            : previewCatalog.getPublicProducts(current.shop as ShopId).find(item => item.id === current.id)
          if (sequence !== readSequence) return
          activeProduct.value = product
          missing.value = !product
        } else {
          const products = live ? await api.loadPublicCatalog(current.shop) : previewCatalog.getPublicProducts(current.shop as ShopId)
          if (sequence !== readSequence) return
          if (products) publicProducts.value = products
          else missingShop.value = true
        }
        break
      }
    }
  } catch (error) {
    if (sequence !== readSequence) return
    if (current.kind !== 'shop' && await handleSessionError(error)) return
    if (sequence === readSequence) readError.value = requestMessage(error, '商品加载失败，请重试。')
  } finally {
    if (sequence === readSequence) {
      loading.value = false
      const position = scrollOnReturn
      scrollOnReturn = undefined
      if (position && !readError.value) void nextTick(() => {
        if (hash.value === position.href && readSequence === sequence) window.scrollTo(0, position.top)
      })
    }
  }
}

// C 端店铺目录页仅变更关键词或库存复选框（shop 与 id 均未变）时，由前端直接过滤内存列表，避免重复拉取目录接口
watch([hash, session], (_current, previous) => {
  const past = previous?.[0] ? readRoute(previous[0]).route : undefined
  const current = route.value
  if (current.kind === 'shop' && past?.kind === 'shop' && current.shop === past.shop && current.id === past.id) return
  clearSelection()
  if (publicationDialog.value?.open) publicationDialog.value.close()
  void loadCurrent()
}, { immediate: true })

function login(shop: ShopId) {
  if (suspendedEditorShop.value && suspendedEditorShop.value !== shop && !canLeave()) return
  resumeEditor = suspendedEditorShop.value === shop && isEditor.value && editorReady.value
  if (!resumeEditor) clearEditor()
  suspendedEditorShop.value = undefined
  authMessage.value = ''
  lastShop.value = shop
  setDemoSession(shop)
  if (!isPublic.value) focusPage()
}

function requestMessage(error: unknown, fallback: string) {
  return error instanceof api.LiveRequestError ? error.message : fallback
}

function applyLiveSession(value: api.MerchantSession) {
  resumeEditor = !value.mustChangePassword && suspendedEditorShop.value === value.tenantId && isEditor.value && editorReady.value
  if (!resumeEditor) clearEditor()
  suspendedEditorShop.value = undefined
  authMessage.value = ''
  passwordChanged.value = false
  liveSession.value = value
  if (!isPublic.value) focusPage()
}

async function checkLiveSession() {
  checkingSession.value = true
  checkingError.value = ''
  try {
    const result = await api.getMerchantSession()
    if (result) applyLiveSession(result)
  } catch {
    checkingError.value = '暂时无法检查登录状态，请重试。'
  } finally {
    checkingSession.value = false
  }
}

async function loginLive(event: SubmitEvent) {
  if (loggingIn.value || checkingSession.value) return
  const fields = new FormData(event.currentTarget as HTMLFormElement)
  loggingIn.value = true
  authMessage.value = ''
  passwordChanged.value = false
  try {
    applyLiveSession(await api.signIn(String(fields.get('username')).trim(), String(fields.get('password'))))
  } catch (error) {
    authMessage.value = error instanceof api.MerchantSignInError
      ? error.message : '登录失败，请检查连接后重试。'
  } finally {
    loggingIn.value = false
  }
}

function changeShop(event: Event) {
  const shop = (event.target as HTMLSelectElement).value as ShopId
  if (!canLeave()) {
    if (accountSelect.value && session.value) accountSelect.value.value = session.value
    return
  }
  clearEditor()
  listResult.value = undefined
  notice.value = undefined
  rowFeedback.value = undefined
  batchResult.value = undefined
  lastShop.value = shop
  setDemoSession(shop)
  focusPage()
}

/** 本地清理登录态：若因会话超时被动退出且正处于商品编辑器，则挂起编辑器实例以便同店铺重登后继续保存 */
function logoutLocally(expired = false) {
  const shop = session.value
  if (!shop && !liveSession.value) return
  closeScenarios()
  if (demoSession.value) lastShop.value = demoSession.value
  if (expired && shop && isEditor.value && editorReady.value) suspendedEditorShop.value = shop
  else clearEditor()
  notice.value = undefined
  batchResult.value = undefined
  listResult.value = undefined
  passwordDialogOpen.value = false
  liveSession.value = undefined
  authMessage.value = expired ? '登录已失效，请重新登录以继续操作。' : ''
  if (!live) setDemoSession(null)
  focusPage()
}

function onPasswordChanged() {
  logoutLocally()
  passwordChanged.value = true
  void nextTick(() => merchantLoginUsername.value?.focus())
}

function confirmPasswordChange() {
  return canLeave('修改密码后需要重新登录，未保存的商品修改将丢失。确定要继续吗？')
}

async function logout() {
  if ((!session.value && !liveSession.value) || loggingOut.value || !canLeave()) return
  if (live) {
    if (!liveSession.value) return
    loggingOut.value = true
    const tenant = liveSession.value.tenantId
    try {
      const current = await api.getMerchantSession()
      if (current?.tenantId === tenant) await api.signOut(current)
    }
    catch {
      try {
        if ((await api.getMerchantSession())?.tenantId === tenant) {
          notice.value = { text: '退出失败，请重试。' }
          return
        }
      } catch {
        notice.value = { text: '退出失败，请重试。' }
        return
      }
    } finally { loggingOut.value = false }
  }
  logoutLocally()
}

/** 统一处理 B 端接口 401/403 异常：401 直接转重新登录；403 时刷新会话核对是否仅 CSRF 过期，若租户已变更或失效则安全登出 */
async function handleSessionError(error: unknown) {
  if (!(error instanceof api.LiveRequestError || error instanceof OrderRequestError) || !liveSession.value) return false
  if (error.status === 401) {
    logoutLocally(true)
    return true
  }
  if (error.status !== 403) return false
  try {
    const current = await api.getMerchantSession()
    if (current && current.tenantId === liveSession.value?.tenantId) {
      liveSession.value = current
      return false
    }
    logoutLocally(true)
    return true
  } catch { return false }
}

function openMerchantOrder(number?: string) {
  navigate(ordersHref(number), { focus: true })
}

/** 保存新建或编辑后的商品：捕获 409 版本冲突与服务端字段错误；保存成功后若新状态不匹配当前筛选条件则提供一键重置筛选提示 */
async function save(input: ProductInput) {
  const shop = session.value
  if (!shop || saving.value || conflict.value) return
  const existing = activeProduct.value
  const credentials = liveSession.value
  if (live && !credentials) return
  saving.value = true
  saveError.value = ''
  saveFieldErrors.value = undefined

  let saved: Product
  try {
    if (credentials) saved = await api.saveProduct(credentials, input, existing)
    else if (demoSession.value) {
      const demoShop = demoSession.value
      await delay(240)
      if (takeFailure('save')) throw new Error('模拟保存失败')
      if (existing) {
        const result = previewCatalog.updateProduct(demoShop, existing.id, existing.revision, input)
        if (result.state === 'conflict') throw new api.LiveRequestError(409, '')
        if (result.state !== 'saved') throw new api.LiveRequestError(404, '无法访问该商品。请返回列表后重试。')
        saved = result.product
      } else saved = previewCatalog.createProduct(demoShop, input)
    } else return
  } catch (error) {
    if (await handleSessionError(error)) return
    conflict.value = error instanceof api.LiveRequestError && error.status === 409
    saveFieldErrors.value = error instanceof api.LiveRequestError ? error.fieldErrors : undefined
    saveError.value = conflict.value
      ? '商品已在另一会话更新。你的输入仍保留，请刷新并核对最新库存与上架状态。'
      : requestMessage(error, '保存失败，当前输入和封面已保留。请再次点击保存重试。')
    return
  } finally {
    saving.value = false
  }

  const visibilityChanged = saved.published !== existing?.published
  notice.value = !existing && !saved.published
    ? { text: '草稿已保存。', href: productHref('preview', saved.id), link: '商家预览', reset: !matchesQuery(saved, query.value) }
    : { text: visibilityChanged && saved.published ? '商品已保存并上架。' : '商品修改已保存。', reset: !matchesQuery(saved, query.value) }
  editorDirty.value = false
  pendingImage.value = false
  navigate(listHref.value, { keepNotice: true, focus: true })
}

function reloadEditor() {
  if ((editorDirty.value || pendingImage.value) && !window.confirm('刷新会加载最新商品，并清除当前未保存的修改。确定刷新？')) return
  clearEditor()
  void loadCurrent()
}

async function confirmPublication(product: Product) {
  if (writesUnavailable()) return
  batchTarget.value = undefined
  publicationTarget.value = product
  await nextTick()
  publicationDialog.value?.showModal()
}

async function publish() {
  const product = publicationTarget.value
  const shop = session.value
  const credentials = liveSession.value
  publicationDialog.value?.close()
  if (!shop || !product || writesUnavailable() || (live && !credentials)) return
  notice.value = undefined
  batchResult.value = undefined
  writingId.value = product.id
  rowFeedback.value = undefined
  try {
    const updated = { ...product, published: !product.published }
    if (credentials) await api.publishProduct(credentials, product)
    else if (demoSession.value) {
      const demoShop = demoSession.value
      await delay(240)
      if (shop !== session.value) return
      if (takeFailure('publication')) throw new Error('模拟上下架失败')
      const result = previewCatalog.updateProduct(demoShop, product.id, product.revision, { published: updated.published })
      if (result.state !== 'saved') throw new api.LiveRequestError(409, '商品状态已变化，请核对后重试。')
    } else return
    if (shop !== session.value) return
    if (route.value.kind === 'list') {
      notice.value = {
        text: updated.published ? '商品已上架，顾客可以查看。' : '商品已下架，顾客已无法查看。',
        reset: !matchesQuery(updated, { ...query.value, minPriceCents: undefined, maxPriceCents: undefined }),
      }
      await loadCurrent()
    }
  } catch (error) {
    if (shop !== session.value || await handleSessionError(error) || route.value.kind !== 'list') return
    rowFeedback.value = { id: product.id, message: requestMessage(error, '操作失败，请重试。') }
    if (error instanceof api.LiveRequestError && (error.status === 409 || error.status === 404)) await loadCurrent()
  } finally {
    writingId.value = undefined
  }
}

function writesUnavailable() {
  return !session.value || route.value.kind !== 'list' || loading.value || Boolean(readError.value || writingId.value)
    || batchBusy.value || findingOutOfStock.value || loggingOut.value
}

function clearSelection() {
  selectedIds.value = new Set()
}

async function saveSortAndReload(credentials: api.MerchantSession, productIds: string[]) {
  await api.saveProductSortOrder(credentials, productIds)
  notice.value = { text: '已保存店铺商品排序，C 端店铺首页已立即生效。', reset: false }
  await loadCurrent()
}

function toggleSelection(id: string, checked: boolean) {
  if (writesUnavailable() || !listResult.value?.items.some(product => product.id === id)) return
  const selection = new Set(selectedIds.value)
  if (checked) selection.add(id)
  else selection.delete(id)
  selectedIds.value = selection
}

function togglePageSelection(checked: boolean) {
  if (writesUnavailable()) return
  selectedIds.value = new Set(checked ? listResult.value?.items.map(product => product.id) : [])
}

async function confirmBatch(published: boolean) {
  if (writesUnavailable() || !listResult.value) return
  const selected = listResult.value.items.filter(product => selectedIds.value.has(product.id))
  const products = selected.filter(product => product.published !== published)
  if (!products.length) return
  publicationTarget.value = undefined
  batchTarget.value = {
    mode: 'selected', products, published, skipped: selected.length - products.length,
    outOfStock: published ? products.filter(product => product.stock === 0).length : 0,
  }
  await nextTick()
  publicationDialog.value?.showModal()
}

async function confirmOutOfStock() {
  const shop = session.value
  if (!shop || writesUnavailable()) return
  const origin = hash.value
  let products: PublicationItem[]
  findingOutOfStock.value = true
  try {
    products = live ? await api.loadOutOfStock(shop) : previewCatalog.getOutOfStockPublications(demoSession.value!)
  } catch (error) {
    if (shop === session.value && !await handleSessionError(error) && hash.value === origin) {
      notice.value = { text: requestMessage(error, '暂时无法查询缺货商品，请重试。') }
    }
    return
  } finally {
    findingOutOfStock.value = false
  }
  if (shop !== session.value || hash.value !== origin) return
  if (!products.length) {
    batchResult.value = undefined
    notice.value = { text: `「${shopName.value}」暂无已上架且库存为 0 的商品。` }
    return
  }
  publicationTarget.value = undefined
  batchTarget.value = { mode: 'outOfStock', products, published: false, skipped: 0, outOfStock: 0 }
  await nextTick()
  publicationDialog.value?.showModal()
}

/** 将大批量上下架目标按每批 50 件分片串行提交，中途若遇网络或服务异常则明确区分“结果未知”与“尚未提交”的剩余分片 */
async function liveBatchOutcomes(credentials: api.MerchantSession, products: PublicationItem[], published: boolean, outOfStockOnly: boolean) {
  const outcomes: (PublicationResult & { reason?: string })[] = []
  const pageSize = 50
  for (let offset = 0; offset < products.length; offset += pageSize) {
    if (session.value !== credentials.tenantId) break
    try {
      outcomes.push(...await api.publishBatch(credentials, products.slice(offset, offset + pageSize), published, outOfStockOnly))
    } catch (error) {
      const signedOut = await handleSessionError(error)
      if (!signedOut) {
        const unknown = products.slice(offset, offset + pageSize)
        const remaining = products.slice(offset + pageSize)
        outcomes.push(...unknown.map(({ id }) => ({ id, state: 'failed' as const, reason: '未能确认处理结果，请重新检查。' })))
        outcomes.push(...remaining.map(({ id }) => ({ id, state: 'failed' as const, reason: '本次未提交，请重试。' })))
      }
      break
    }
  }
  return outcomes
}

/** 执行批量上下架或全店缺货下架：汇总成功/跳过/失败明细，并在本页多选模式下自动保留失败项勾选以便一键重试 */
async function publishBatch() {
  const target = batchTarget.value
  const shop = session.value
  const credentials = liveSession.value
  const sourceHash = hash.value
  publicationDialog.value?.close()
  if (!target || !shop || writesUnavailable() || (live && !credentials)) return
  const { mode, products, published } = target
  notice.value = undefined
  batchResult.value = undefined
  rowFeedback.value = undefined
  batchBusy.value = true

  try {
    if (!live) await delay(280)
    if (session.value !== shop) return
    const simulatedFailure = takeFailure('batchPublication') ? products[0] : undefined
    const targets = simulatedFailure ? products.slice(1) : products
    const outcomes = credentials
      ? await liveBatchOutcomes(credentials, targets, published, mode === 'outOfStock')
      : previewCatalog.updatePublications(demoSession.value!, targets, published, { onlyOutOfStock: mode === 'outOfStock' })
    const names = new Map(products.map(product => [product.id, product.name]))
    const failures = simulatedFailure
      ? [{ id: simulatedFailure.id, name: simulatedFailure.name, reason: '模拟写入失败，可重试。' }]
      : []
    let saved = 0
    let skipped = target.skipped
    for (const outcome of outcomes) {
      const { id, state } = outcome
      if (state === 'saved') saved++
      else if (state === 'skipped') skipped++
      else failures.push({
        id, name: names.get(id) ?? id,
        reason: 'reason' in outcome && typeof outcome.reason === 'string' ? outcome.reason : {
          conflict: '商品已更新，请核对后重试。', missing: '商品不可访问。', failed: '保存失败，请重试。',
        }[state],
      })
    }

    if (session.value === shop && route.value.kind === 'list') {
      batchResult.value = { mode, published, saved, skipped, failures }
      if (mode === 'selected' && sourceHash === hash.value) selectedIds.value = new Set(failures.map(failure => failure.id))
      await loadCurrent()
    }
  } finally {
    batchBusy.value = false
  }
}

function closeScenarios(restoreFocus = false) {
  scenarioOpen.value = false
  if (restoreFocus) scenarioToggle.value?.focus()
}

function toggleScenarios() {
  scenarioOpen.value = !scenarioOpen.value
  if (scenarioOpen.value) void nextTick(() => scenarioMenu.value?.querySelector('button')?.focus())
}

function queueFailure(kind: NonNullable<typeof nextFailure.value>) {
  nextFailure.value = kind
  closeScenarios(true)
  notice.value = { queued: true, text: {
    read: '下次商品查询将模拟失败。', save: '下次商品保存将模拟失败。',
    publication: '下次上下架操作将模拟失败。', batchPublication: '下次批量上下架将模拟一件商品写入失败。',
  }[kind] }
}

function simulateConcurrentEdit() {
  const shop = demoSession.value
  const product = activeProduct.value
  if (!shop || route.value.kind !== 'edit' || !product) return
  const latest = previewCatalog.getProduct(shop, product.id)
  if (!latest) return
  const stock = latest.stock < 2_147_483_647 ? latest.stock + 1 : latest.stock - 1
  previewCatalog.updateProduct(shop, product.id, latest.revision, { stock })
  closeScenarios(true)
  notice.value = { text: `另一会话已将库存更新为 ${stock} 件。现在保存可查看冲突提示。` }
}

function changeFixture(action: 'empty' | 'reset') {
  const shop = demoSession.value
  if (!shop || batchBusy.value || !canLeave()) return
  if (action === 'empty') previewCatalog.emptyShop(shop)
  else previewCatalog.resetCatalog()
  clearEditor()
  nextFailure.value = undefined
  notice.value = undefined
  rowFeedback.value = undefined
  batchResult.value = undefined
  clearSelection()
  closeScenarios(true)
  if (hash.value !== '#products') commitHash('#products')
  else void loadCurrent()
}

function refreshPublicPage() {
  if (live && isPublic.value && document.visibilityState === 'visible') void loadCurrent()
}

onMounted(() => {
  if (!window.location.hash) window.history.replaceState(null, '', hash.value)
  window.addEventListener('hashchange', onHashChange)
  document.addEventListener('visibilitychange', refreshPublicPage)
  watch(isPublic, publicPage => {
    if (!live || publicPage || checkedLiveSession) return
    checkedLiveSession = true
    void checkLiveSession()
  }, { immediate: true })
})
onUnmounted(() => {
  readSequence++
  window.removeEventListener('hashchange', onHashChange)
  window.removeEventListener('beforeunload', onBeforeUnload)
  document.removeEventListener('visibilitychange', refreshPublicPage)
})
</script>

<template>
  <div class="app" :class="{ 'public-app': isPublic }" @click="onLinkClick">
    <aside v-if="!isPublic" class="sidebar" aria-label="商家导航">
      <a class="brand" :href="listHref">
        <img class="brand-mark" :src="xingheLogo" alt="" width="38" height="38" decoding="async" />
        <span>星河商城 <small>商家工作台</small></span>
      </a>
      <nav v-if="session" class="nav-links" :class="{ 'nav-links-live': live }">
        <a :href="listHref" :aria-current="!orderSection && !afterSaleSection && !digitalSection && !monitorSection && !supportSection && !assistantSection ? 'page' : undefined">
          <MerchantNavIcon name="products" /><span>商品管理</span>
        </a>
        <a v-if="live" :href="ordersHref()" :aria-current="orderSection ? 'page' : undefined">
          <MerchantNavIcon name="orders" /><span>订单管理</span>
        </a>
        <a v-if="live" :href="afterSalesHref()" :aria-current="afterSaleSection ? 'page' : undefined">
          <MerchantNavIcon name="after-sales" /><span>售后管理</span>
        </a>
        <a v-if="live" href="#digital/orders" :aria-current="digitalSection ? 'page' : undefined">
          <MerchantNavIcon name="orders" /><span>数字发货</span>
        </a>
        <a v-if="live" href="#monitor" :aria-current="monitorSection ? 'page' : undefined">
          <MerchantNavIcon name="monitor" /><span>监控中台</span>
        </a>
        <a v-if="live" href="#support" :aria-current="supportSection ? 'page' : undefined">
          <MerchantNavIcon name="support" /><span>客服</span>
        </a>
        <a v-if="live" href="#assistant" :aria-current="assistantSection ? 'page' : undefined">
          <MerchantNavIcon name="assistant" /><span>智能客服</span>
        </a>
        <a :href="publicHref(session)" aria-label="预览 C 端店铺">
          <MerchantNavIcon name="storefront" />
          <span class="preview-link-full">预览 C 端店铺</span>
          <span class="preview-link-short" aria-hidden="true">预览店铺</span>
        </a>
      </nav>
      <div v-if="session" class="account">
        <span class="shop-mark" aria-hidden="true">{{ shopMark }}</span>
        <div v-if="live" class="account-switch">当前店铺 <strong>{{ shopName }}</strong></div>
        <label v-else class="account-switch">演示店铺
          <select ref="accountSelect" :value="session" aria-label="切换演示店铺" @change="changeShop">
            <option v-for="shop in previewCatalog.shopIds" :key="shop" :value="shop">{{ previewCatalog.shops[shop].name }}</option>
          </select>
        </label>
      </div>
    </aside>

    <div class="main-column">
      <header v-if="!isPublic" class="topbar">
        <div class="breadcrumb" aria-label="当前位置">
          <span>商家后台</span><span aria-hidden="true">/</span>
          <template v-if="session && orderSection">
            <a v-if="orderNumber" :href="ordersHref()">订单管理</a>
            <strong v-else>订单管理</strong>
            <template v-if="orderNumber"><span aria-hidden="true">/</span><strong>订单详情</strong></template>
          </template>
          <template v-else-if="session && afterSaleSection">
            <a v-if="afterSaleId" :href="afterSalesHref()">售后管理</a>
            <strong v-else>售后管理</strong>
            <template v-if="afterSaleId"><span aria-hidden="true">/</span><strong>工单详情</strong></template>
          </template>
          <strong v-else-if="session && assistantSection">智能客服</strong>
          <strong v-else-if="session && supportSection">客服工作台</strong>
          <strong v-else-if="session && monitorSection">监控中台</strong>
          <strong v-else-if="session && digitalSection">数字发货</strong>
          <template v-else>
            <a v-if="session && route.kind !== 'list'" :href="listHref">商品管理</a>
            <strong v-else>{{ session ? '商品管理' : passwordRequired ? '修改临时密码' : '登录' }}</strong>
            <template v-if="session && route.kind !== 'list'">
              <span aria-hidden="true">/</span><strong>{{ { new: '新增商品', edit: '编辑商品', preview: '商家预览' }[route.kind as ProductRoute] }}</strong>
            </template>
          </template>
        </div>
        <div v-if="session || passwordRequired" class="top-actions">
          <div v-if="!live" class="scenario" @keydown.esc.stop="closeScenarios(true)">
            <button ref="scenarioToggle" type="button" class="button secondary compact" :aria-expanded="scenarioOpen" aria-controls="scenario-options" @click="toggleScenarios">
              场景模拟 <span class="chevron" aria-hidden="true"></span>
            </button>
            <div v-if="scenarioOpen" id="scenario-options" ref="scenarioMenu" class="scenario-popover" aria-label="原型演示场景">
              <p>原型演示场景</p>
              <button type="button" @click="queueFailure('read')">下次查询失败</button>
              <button type="button" @click="queueFailure('save')">下次保存失败</button>
              <button type="button" @click="queueFailure('publication')">下次上下架失败</button>
              <button v-if="route.kind === 'list'" type="button" :disabled="batchBusy" @click="queueFailure('batchPublication')">下次批量上下架部分失败</button>
              <button v-if="route.kind === 'edit' && activeProduct" type="button" @click="simulateConcurrentEdit">模拟另一会话更新</button>
              <button type="button" :disabled="saving" @click="logoutLocally(true)">会话失效</button>
              <hr />
              <button type="button" @click="changeFixture('empty')">模拟空店铺</button>
              <button type="button" @click="changeFixture('reset')">恢复演示数据</button>
            </div>
          </div>
          <button v-if="live && session" type="button" class="button ghost compact" aria-haspopup="dialog"
            :disabled="loggingOut || saving || batchBusy || findingOutOfStock || Boolean(writingId)" @click="passwordDialogOpen = true">修改密码</button>
          <button type="button" class="button ghost compact logout" :disabled="loggingOut || saving || batchBusy" @click="logout">{{ loggingOut ? '正在退出…' : '退出' }}</button>
        </div>
      </header>

      <CustomerHeader v-else :store-href="currentPublicShop ? returnToShop : shopHref(publicDirectory?.[0]?.id ?? 'a')"
        :customer-pages="live ? customerPages : undefined" :order-query-href="guestOrderHref(undefined, publicShop)"
        :digital-only="digitalStorefront" :messages-enabled="customerSignedIn"
        :current="route.kind === 'shop' && !route.id ? 'store' : undefined">
        <a v-if="live" class="customer-account" :href="accountHref">{{ customerSignedIn ? '已登录' : '登录 / 注册' }}</a>
        <a v-if="session && merchantReturnHref" :href="merchantReturnHref">返回商家工作台</a>
      </CustomerHeader>

      <main ref="mainRegion" class="workspace" :class="{ 'customer-page': isPublic }" tabindex="-1">
        <div v-if="notice && session && !isPublic" class="notice" role="status">
          <span>{{ notice.text }}</span>
          <a v-if="notice.href" :href="notice.href">{{ notice.link }}</a>
          <button v-if="notice.reset" type="button" @click="resetQuery">重置筛选</button>
          <button type="button" class="notice-dismiss" aria-label="关闭提示" @click="notice = undefined">×</button>
        </div>
        <section v-if="batchResult && session && route.kind === 'list'" class="notice batch-result" :class="{ 'has-failures': batchResult.failures.length }" aria-label="批量操作结果">
          <div class="batch-result-header">
            <p role="status"><strong>{{ batchResult.mode === 'outOfStock' ? '缺货下架完成' : batchResult.published ? '批量上架完成' : '批量下架完成' }}</strong>
              <span>成功 {{ batchResult.saved }} 件</span>
              <span>跳过 {{ batchResult.skipped }} 件</span>
              <span>失败 {{ batchResult.failures.length }} 件</span>
            </p>
            <button type="button" class="notice-dismiss" aria-label="关闭批量操作结果" @click="batchResult = undefined">×</button>
          </div>
          <ul v-if="batchResult.failures.length" class="batch-errors">
            <li v-for="failure in batchResult.failures" :key="failure.id"><strong>{{ failure.name }}</strong> · {{ failure.reason }}</li>
          </ul>
          <p v-if="batchRetryAvailable">本页失败商品已重新勾选，可再次提交批量操作。</p>
          <p v-if="batchResult.mode === 'outOfStock' && batchResult.skipped">已跳过库存恢复或已经下架的商品。</p>
          <p v-if="batchResult.mode === 'outOfStock' && batchResult.failures.length">再次点击「缺货下架」可重新检查待处理商品。</p>
        </section>

        <MerchantPasswordChange v-if="!isPublic && liveSession && passwordRequired" class="login-panel" :session="liveSession"
          @changed="onPasswordChanged" @expired="logoutLocally(true)" />

        <section v-else-if="!isPublic && !session && (checkingSession || checkingError)" class="state-panel" :role="checkingError ? 'alert' : 'status'">
          <h1>{{ checkingError ? '暂时无法连接商城' : '正在检查登录状态' }}</h1>
          <p v-if="checkingError">{{ checkingError }}</p>
          <button v-if="checkingError" type="button" class="button secondary" @click="checkLiveSession">重试</button>
        </section>
        <section v-else-if="!isPublic && !session" class="login-panel">
          <img class="brand-mark" :src="xingheLogo" alt="" width="38" height="38" decoding="async" />
          <h1>商家登录</h1>
          <p v-if="passwordChanged" role="status">密码已更新，请使用新密码登录。</p>
          <p v-if="authMessage" class="auth-message" role="alert">{{ authMessage }}</p>
          <form v-if="live" class="live-login-form" :aria-busy="loggingIn" @submit.prevent="loginLive">
            <label>账号 <input ref="merchantLoginUsername" name="username" autocomplete="username" required :disabled="loggingIn" /></label>
            <label>密码 <input type="password" name="password" autocomplete="current-password" required :disabled="loggingIn" /></label>
            <button type="submit" class="button primary" :disabled="loggingIn">{{ loggingIn ? '正在登录…' : '登录' }}</button>
          </form>
          <p v-if="!live && !authMessage">选择一家演示店铺进入商品管理。</p>
          <div v-if="!live" class="login-options">
            <button v-for="shop in previewCatalog.shopIds" :key="shop" type="button" :class="['button', shop === lastShop ? 'primary' : 'secondary']" @click="login(shop)">
              以{{ previewCatalog.shops[shop].name }}登录
            </button>
          </div>
        </section>

        <MerchantOrders v-if="live && session && liveSession && !isPublic" v-show="orderSection" :key="session"
          :active="orderSection" :number="orderNumber" :session="liveSession" :handle-session-error="handleSessionError"
          @navigate="openMerchantOrder" />
        <MerchantDigitalWorkspace v-if="live && liveSession && session && route.kind === 'digital'" :key="session"
          :session="liveSession" :tab="route.tab" :number="route.number" />
        <MerchantMonitorCenter v-if="live && liveSession && session && monitorSection" :key="session"
          :session="liveSession" />
        <MerchantAfterSales v-if="live && liveSession && afterSaleSection" :id="afterSaleId" :session="liveSession" :handle-session-error="handleSessionError" />
        <MerchantAssistant v-if="live && session && liveSession && assistantSection" :key="session" :session="liveSession" :handle-session-error="handleSessionError" />
        <SupportWorkspace v-if="live && session && liveSession && supportSection" :key="session" role="merchant" :session="liveSession" :handle-session-error="handleSessionError" />

        <ProductList v-if="route.kind === 'list' && session" :query="query" :result="listResult" :loading="loading" :error="readError"
          :writing-id="writingId" :feedback="rowFeedback" :href="productHref" :selected-ids="selectedIds"
          :batch-busy="batchBusy || findingOutOfStock || loggingOut"
          :load-sort-products="live ? () => api.loadAllMerchantProducts(session!) : undefined"
          :save-sort-order="live && liveSession ? (ids) => saveSortAndReload(liveSession!, ids) : undefined"
          @change="changeQuery" @reset="resetQuery" @retry="loadCurrent" @publication="confirmPublication"
          @toggle-selection="toggleSelection" @toggle-page-selection="togglePageSelection" @clear-selection="clearSelection"
          @batch-publication="confirmBatch" @unpublish-out-of-stock="confirmOutOfStock" />

        <section v-else-if="session && !isPublic && !orderSection && !digitalSection && !monitorSection && !afterSaleSection && !supportSection && !assistantSection && route.kind !== 'list' && (readError || loading || missing) && !editorReady" class="state-panel"
          :role="readError || missing ? 'alert' : 'status'">
          <div class="state-symbol" aria-hidden="true">{{ loading ? '…' : '!' }}</div>
          <h1>{{ loading ? '正在加载商品' : missing ? '无法访问该商品' : '商品加载失败' }}</h1>
          <p v-if="missing">请返回列表查看本店商品。</p>
          <p v-else-if="readError">请重试加载当前商品。</p>
          <button v-if="readError" type="button" class="button primary" @click="loadCurrent">重试</button>
          <a v-if="!loading" class="button secondary" :href="listHref">返回商品列表</a>
        </section>

        <ProductEditor v-if="editorReady && isEditor" v-show="session" :key="editorKey" :product="activeProduct" :busy="saving" :error="saveError"
          :session="liveSession ?? undefined"
          :conflict="conflict" :field-errors="saveFieldErrors" @save="save" @cancel="navigate(listHref, { focus: true })"
          @reload="reloadEditor" @dirty="editorDirty = $event" @pending-image="pendingImage = $event" />

        <ProductPreview v-if="route.kind === 'preview' && session && !loading && !readError && activeProduct" :product="activeProduct" :shop-name="shopName" merchant
          :list-href="listHref" :edit-href="productHref('edit', activeProduct.id)" :public-href="activeProduct.published ? publicHref(session, activeProduct.id) : undefined" />

        <template v-if="route.kind === 'shop'">
          <PlatformNoticeModal v-if="currentPublicShop && !missingShop" />
          <PublicShop v-if="currentPublicShop && !route.id && !missingShop" :shop-name="currentPublicShop.name"
            :contact-href="live ? shopAssistantHref(route.shop) : undefined"
            :products="publicProducts" :keyword="publicFilters.keyword" :in-stock="publicFilters.inStock" :category="publicFilters.category"
            :loading="loading" :error="readError" :detail-href="publicDetailHref"
            @search="keyword => changePublicFilters({ keyword })" @stock="inStock => changePublicFilters({ inStock })"
            @category="category => changePublicFilters({ category })" @retry="loadCurrent" />
          <ProductPreview v-else-if="currentPublicShop && activeProduct && route.id && !loading && !readError"
            :product="activeProduct" :shop-name="currentPublicShop.name" :merchant="false" :list-href="returnToShop"
            :share-href="publicShareHref(route.shop, route.id)" :purchase-shop="live ? route.shop : undefined" />
          <section v-else class="state-panel public-state" :role="loading ? 'status' : 'alert'">
            <p v-if="loading" class="public-state-loading">正在加载{{ route.id ? '商品' : '店铺' }}…</p>
            <template v-else-if="missingShop">
              <h1>店铺暂不可用</h1>
              <p v-if="publicDirectory?.length">请选择一家店铺继续浏览。</p>
              <div class="public-state-links">
                <a v-for="store in publicDirectory" :key="store.id" class="button secondary" :href="shopHref(store.id)">{{ store.name }}</a>
              </div>
            </template>
            <template v-else-if="readError">
              <h1>商品加载失败</h1>
              <p>请重试加载{{ route.id ? '这件商品' : '店铺' }}。</p>
              <button type="button" class="button primary" @click="loadCurrent">重试</button>
              <a v-if="route.id && currentPublicShop" class="button secondary" :href="returnToShop">返回店铺</a>
            </template>
            <template v-else>
              <h1>商品暂不可用</h1>
              <p>可返回店铺查看其他在售商品。</p>
              <a class="button primary" :href="returnToShop">返回店铺</a>
            </template>
          </section>
        </template>
      </main>
      <StorefrontFooter v-if="isPublic && currentPublicShop && !missingShop" :shop-name="currentPublicShop.name" />
      <StorefrontSupportWidget
        v-if="isPublic && currentPublicShop && !missingShop && route.kind === 'shop'"
        :shop-name="currentPublicShop.name"
        :contact-wechat="publicShopContactWechat"
        :contact-href="live ? (route.id ? shopAssistantHref(route.shop, 'product', route.id) : shopAssistantHref(route.shop)) : undefined"
        :order-query-href="guestOrderHref(undefined, route.shop)"
        :has-sticky-buy-bar="Boolean(route.id && activeProduct?.productType === 'digital')"
      />
    </div>

    <MerchantPasswordChange v-if="passwordDialogOpen && session && liveSession && !isPublic" :session="liveSession" dialog
      :before-save="confirmPasswordChange" @closed="passwordDialogOpen = false" @changed="onPasswordChanged" @expired="logoutLocally(true)" />

    <dialog ref="publicationDialog" class="publication-dialog" aria-labelledby="publication-title" aria-describedby="publication-copy">
      <template v-if="publicationTarget">
        <div class="dialog-header">
          <span :class="['dialog-mark', { down: publicationTarget.published }]" aria-hidden="true">{{ publicationTarget.published ? '↓' : '↑' }}</span>
          <h2 id="publication-title">{{ publicationTarget.published ? '确认下架商品？' : '确认上架商品？' }}</h2>
        </div>
        <p class="dialog-product">{{ publicationTarget.name }}</p>
        <p id="publication-copy">{{ publicationTarget.published ? '下架后顾客无法查看，商品仍可在后台编辑。' : '上架后顾客可见。' }}</p>
        <p v-if="!publicationTarget.published && publicationTarget.stock === 0" class="stock-warning">当前库存为 0，顾客将看到缺货提示。</p>
        <div class="dialog-actions">
          <button type="button" class="button secondary" autofocus @click="publicationDialog?.close()">取消</button>
          <button type="button" :class="['button', publicationTarget.published ? 'danger' : 'primary']" @click="publish">
            {{ publicationTarget.published ? '确认下架' : '确认上架' }}
          </button>
        </div>
      </template>
      <template v-else-if="batchTarget">
        <div class="dialog-header">
          <span :class="['dialog-mark', { down: !batchTarget.published }]" aria-hidden="true">{{ batchTarget.published ? '↑' : '↓' }}</span>
          <h2 id="publication-title">{{ batchTarget.mode === 'outOfStock' ? `下架 ${batchTarget.products.length} 件缺货商品？` : `${batchTarget.published ? '批量上架' : '批量下架'} ${batchTarget.products.length} 件商品？` }}</h2>
        </div>
        <p v-if="batchTarget.mode === 'outOfStock'" class="dialog-product">{{ shopName }} · 全店范围</p>
        <p v-if="batchTarget.mode === 'outOfStock'" class="batch-skip">将处理已上架且库存为 0 的商品，范围包含其他页和筛选范围之外的商品。</p>
        <p id="publication-copy">{{ batchTarget.published ? '上架后顾客可见。' : '下架后顾客无法查看，商品仍可在后台编辑。' }}</p>
        <p v-if="batchTarget.skipped > 0" class="batch-skip">{{ batchTarget.skipped }} 件商品已{{ batchTarget.published ? '上架' : '下架' }}，将跳过。</p>
        <p v-if="batchTarget.outOfStock > 0" class="stock-warning">{{ batchTarget.outOfStock }} 件商品当前库存为 0，顾客将看到缺货提示。</p>
        <div class="dialog-actions">
          <button type="button" class="button secondary" autofocus @click="publicationDialog?.close()">取消</button>
          <button type="button" :class="['button', batchTarget.published ? 'primary' : 'danger']" @click="publishBatch">
            {{ batchTarget.mode === 'outOfStock' ? '确认缺货下架' : batchTarget.published ? '确认批量上架' : '确认批量下架' }}
          </button>
        </div>
      </template>
    </dialog>
  </div>
</template>
