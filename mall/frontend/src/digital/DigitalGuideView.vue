<script setup lang="ts">
import { computed, onUnmounted, shallowRef, useId } from 'vue'
import { copyText } from '../copy-text'
import type { DigitalGuideV1 } from './digital-guide'

const props = withDefaults(defineProps<{
  guide: DigitalGuideV1
  supportHref?: string
  stickyNav?: boolean
  compact?: boolean
}>(), { stickyNav: true, compact: false })

const prefix = useId()
const sections = computed(() => props.guide.sections.map((section, index) => ({
  ...section, anchor: `guide-section-${prefix}-${index + 1}`,
})))
const overview = computed(() => {
  if (!props.guide.overview) return
  const anchorsById = new Map<string, string[]>()
  for (const section of sections.value) {
    const anchors = anchorsById.get(section.id) ?? []
    anchors.push(section.anchor)
    anchorsById.set(section.id, anchors)
  }
  const occurrences = new Map<string, number>()
  const items = props.guide.overview.items.map(item => {
    const occurrence = occurrences.get(item.anchor) ?? 0
    occurrences.set(item.anchor, occurrence + 1)
    // Repeated overview references follow sections in document order.
    const anchors = anchorsById.get(item.anchor)
    return { ...item, target: anchors?.[occurrence] ?? anchors?.[0] }
  })
  return { title: props.guide.overview.title, items }
})
const safeSupportHref = computed(() => {
  const href = props.supportHref?.trim()
  if (!href || /[\\\u0000-\u001f\u007f]/.test(href)) return
  if (href.startsWith('/') && !href.startsWith('//')) return href
  if (!/^https?:\/\//i.test(href)) return
  try {
    return new URL(href).href
  } catch { return undefined }
})

const copiedKey = shallowRef<string>()
let copyTimer: ReturnType<typeof setTimeout> | undefined
onUnmounted(() => clearTimeout(copyTimer))

const iconGlyph: Record<'check' | 'cross' | 'warn' | 'info', string> = {
  check: '✅',
  cross: '❌',
  warn: '⏳',
  info: '📌',
}

function jumpTo(anchor?: string) {
  if (!anchor) return
  const el = document.getElementById(anchor)
  const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  el?.scrollIntoView({ behavior: reducedMotion ? 'auto' : 'smooth', block: 'start' })
}

async function copyTemplate(key: string, text: string) {
  const ok = await copyText(text)
  if (!ok) return
  copiedKey.value = key
  if (copyTimer) clearTimeout(copyTimer)
  copyTimer = setTimeout(() => { copiedKey.value = undefined }, 2000)
}
</script>

<template>
  <div class="dg-root" :class="{ 'dg-compact': compact }">
    <nav v-if="stickyNav && sections.length > 1" class="dg-sticky-nav" aria-label="商品详情导航">
      <button
        v-for="section in sections"
        :key="section.anchor"
        type="button"
        class="dg-nav-pill"
        :class="`tone-${section.tone || 'blue'}`"
        @click="jumpTo(section.anchor)"
      >
        <span v-if="section.badge" class="dg-nav-badge">{{ section.badge }}</span>
        <span>{{ section.title }}</span>
      </button>
    </nav>

    <section v-if="overview" class="dg-overview">
      <h3 class="dg-overview-title">{{ overview.title }}</h3>
      <ul class="dg-overview-list">
        <li v-for="(item, index) in overview.items" :key="index">
          <component :is="item.target ? 'button' : 'div'" :type="item.target ? 'button' : undefined"
            class="dg-overview-btn" @click="jumpTo(item.target)">
            <span class="dg-overview-badge" :class="`tone-${item.tone || 'neutral'}`">{{ item.badge }} {{ item.label }}</span>
            <span class="dg-overview-summary">{{ item.summary }}</span>
          </component>
        </li>
      </ul>
    </section>

    <div v-if="guide.alerts?.length" class="dg-alerts">
      <aside
        v-for="(alert, index) in guide.alerts"
        :key="index"
        class="dg-alert"
        :class="`alert-${alert.tone || 'warning'}`"
      >
        <h3 class="dg-alert-title">{{ alert.title }}</h3>
        <p v-if="alert.body" class="dg-alert-body">{{ alert.body }}</p>
        <ul v-if="alert.bullets?.length" class="dg-bullets">
          <li v-for="(bullet, bIdx) in alert.bullets" :key="bIdx">{{ bullet }}</li>
        </ul>
      </aside>
    </div>

    <section
      v-for="section in sections"
      :id="section.anchor"
      :key="section.anchor"
      class="dg-section"
    >
      <header class="dg-banner" :class="`tone-${section.tone || 'blue'}`">
        <div class="dg-banner-heading">
          <span v-if="section.badge" class="dg-banner-badge">{{ section.badge }}</span>
          <h3>{{ section.title }}</h3>
        </div>
        <p v-if="section.subtitle" class="dg-banner-sub">{{ section.subtitle }}</p>
      </header>

      <div class="dg-blocks">
        <template v-for="(block, bIndex) in section.blocks" :key="bIndex">
          <div v-if="block.type === 'summary_list'" class="dg-card" :class="`card-${block.tone || 'neutral'}`">
            <h4 v-if="block.title" class="dg-card-title">{{ block.title }}</h4>
            <ul class="dg-summary-list">
              <li v-for="(item, iIdx) in block.items" :key="iIdx" class="dg-summary-item">
                <span class="dg-summary-icon" aria-hidden="true">{{ iconGlyph[item.icon] }}</span>
                <span>{{ item.text }}</span>
              </li>
            </ul>
          </div>

          <div v-else-if="block.type === 'callout'" class="dg-card" :class="`card-${block.tone || 'neutral'}`">
            <h4 class="dg-card-title">{{ block.title }}</h4>
            <p v-for="(p, pIdx) in block.paragraphs" :key="pIdx" class="dg-card-text">{{ p }}</p>
            <ul v-if="block.bullets?.length" class="dg-bullets">
              <li v-for="(bullet, lIdx) in block.bullets" :key="lIdx">{{ bullet }}</li>
            </ul>
          </div>

          <div v-else-if="block.type === 'delivery_format'" class="dg-card card-neutral">
            <h4 class="dg-card-title">{{ block.title }}</h4>
            <div class="dg-format-box">
              <code>{{ block.template }}</code>
              <button
                type="button"
                class="dg-copy-btn"
                @click="copyTemplate(`${section.anchor}-${bIndex}`, block.template)"
              >
                {{ copiedKey === `${section.anchor}-${bIndex}` ? '已复制' : '复制格式' }}
              </button>
            </div>
            <ul v-if="block.notes?.length" class="dg-bullets">
              <li v-for="(note, nIdx) in block.notes" :key="nIdx">{{ note }}</li>
            </ul>
          </div>

          <div v-else-if="block.type === 'steps'" class="dg-card card-neutral">
            <h4 v-if="block.title" class="dg-card-title">{{ block.title }}</h4>
            <ol class="dg-steps">
              <li v-for="(step, sIdx) in block.items" :key="sIdx" class="dg-step">
                <span class="dg-step-num">{{ step.step }}</span>
                <div class="dg-step-body">
                  <strong>{{ step.title }}</strong>
                  <p>{{ step.detail }}</p>
                </div>
              </li>
            </ol>
          </div>

          <div v-else-if="block.type === 'table'" class="dg-card" :class="`card-${block.tone || 'neutral'}`">
            <h4 v-if="block.title" class="dg-card-title">{{ block.title }}</h4>
            <div class="dg-table-wrap">
              <table class="dg-table">
                <thead>
                  <tr>
                    <th v-for="(col, cIdx) in block.columns" :key="cIdx" scope="col">{{ col }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(row, rIdx) in block.rows" :key="rIdx">
                    <td v-for="(cell, cellIdx) in row" :key="cellIdx">{{ cell }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div v-else-if="block.type === 'accordion'" class="dg-card card-neutral">
            <h4 v-if="block.title" class="dg-card-title">{{ block.title }}</h4>
            <div class="dg-accordion-list">
              <details
                v-for="(item, aIdx) in block.items"
                :key="aIdx"
                class="dg-accordion-item"
                :open="aIdx < (block.defaultOpenCount ?? 0)"
              >
                <summary>{{ item.question }}</summary>
                <p>{{ item.answer }}</p>
              </details>
            </div>
          </div>
        </template>
      </div>
    </section>

    <footer v-if="safeSupportHref" class="dg-support-footer">
      <span>仍有疑问或需要协助？</span>
      <a class="button secondary" :href="safeSupportHref">联系本店客服</a>
    </footer>
  </div>
</template>

<style scoped>
.dg-root { display: grid; gap: 1.25rem; min-width: 0; max-width: 100%; color: #162746; }
.dg-compact { gap: .85rem; overflow-wrap: anywhere; }
.dg-compact :is(.dg-overview, .dg-banner, .dg-card, .dg-alert) { padding: .7rem .8rem; }
.dg-compact .dg-section { scroll-margin-top: 1rem; }

.dg-sticky-nav {
  position: sticky;
  top: .5rem;
  z-index: 2;
  display: flex;
  flex-wrap: wrap;
  gap: .5rem;
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  padding: .6rem .75rem;
  border: 1px solid #d9e3f0;
  border-radius: .75rem;
  background: rgba(255, 255, 255, .94);
  backdrop-filter: blur(8px);
  box-shadow: 0 4px 14px rgba(18, 37, 69, .06);
}
.dg-nav-pill {
  display: inline-flex;
  align-items: center;
  gap: .4rem;
  padding: .38rem .75rem;
  border: 1px solid #d9e3f0;
  border-radius: 999px;
  background: #f5f8fd;
  color: #162746;
  font: inherit;
  font-size: .875rem;
  font-weight: 620;
  cursor: pointer;
}
.dg-nav-pill:hover { border-color: #95aedf; background: #edf3ff; }
.dg-nav-pill.tone-blue { border-color: #bfd4f7; color: #1553b7; background: #eff5ff; }
.dg-nav-pill.tone-green { border-color: #b7dfc4; color: #1d6b39; background: #effaf3; }
.dg-nav-pill.tone-red { border-color: #f3c1c1; color: #b42318; background: #fff3f3; }

.dg-overview {
  padding: 1rem 1.15rem;
  border: 1px solid #cfd9e6;
  border-left: 4px solid #455a64;
  border-radius: .75rem;
  background: #f5f7fa;
}
.dg-overview-title { margin: 0 0 .65rem; font-size: 1rem; font-weight: 700; }
.dg-overview-list { list-style: none; margin: 0; padding: 0; display: grid; gap: .45rem; }
.dg-overview-btn {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: .4rem .7rem;
  width: 100%;
  padding: .4rem .5rem;
  border: 0;
  border-radius: .5rem;
  background: transparent;
  text-align: left;
  font: inherit;
  cursor: pointer;
}
button.dg-overview-btn:hover { background: #e9eff7; }
div.dg-overview-btn { cursor: default; }
.dg-overview-badge {
  display: inline-flex;
  align-items: center;
  padding: .2rem .55rem;
  border-radius: .4rem;
  font-size: .84rem;
  font-weight: 700;
  white-space: nowrap;
}
.dg-overview-badge.tone-blue { background: #dbeafe; color: #1e40af; }
.dg-overview-badge.tone-green { background: #dcfce7; color: #166534; }
.dg-overview-badge.tone-red { background: #fee2e2; color: #991b1b; }
.dg-overview-badge.tone-neutral { background: #e2e8f0; color: #334155; }
.dg-overview-summary { color: #3d4f6a; font-size: .94rem; }

.dg-alerts { display: grid; gap: .75rem; }
.dg-alert { padding: .95rem 1.1rem; border-radius: .75rem; border: 1px solid; }
.dg-alert.alert-warning { border-color: #f59e0b; background: #fff8eb; color: #78350f; }
.dg-alert.alert-danger { border-color: #ef4444; background: #fef2f2; color: #7f1d1d; }
.dg-alert.alert-info { border-color: #3b82f6; background: #eff6ff; color: #1e3a8a; }
.dg-alert-title { margin: 0 0 .35rem; font-size: .98rem; font-weight: 700; }
.dg-alert-body { margin: 0; font-size: .93rem; line-height: 1.6; }

.dg-section { display: grid; gap: .85rem; min-width: 0; max-width: 100%; scroll-margin-top: 4.5rem; }
.dg-banner {
  padding: .9rem 1.15rem;
  border-radius: .75rem;
  color: #fff;
}
.dg-banner.tone-blue { background: linear-gradient(135deg, #1565c0, #1e40af); }
.dg-banner.tone-green { background: linear-gradient(135deg, #2e7d32, #166534); }
.dg-banner.tone-red { background: linear-gradient(135deg, #c62828, #991b1b); }
.dg-banner.tone-neutral { background: linear-gradient(135deg, #334155, #1e293b); }
.dg-banner-heading { display: flex; align-items: center; gap: .5rem; }
.dg-banner-badge { font-size: 1.15rem; }
.dg-banner h3 { margin: 0; font-size: 1.12rem; font-weight: 720; }
.dg-banner-sub { margin: .25rem 0 0; opacity: .92; font-size: .9rem; }

.dg-blocks { display: grid; gap: .85rem; min-width: 0; max-width: 100%; }
.dg-card {
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  padding: 1rem 1.1rem;
  border: 1px solid #d9e3f0;
  border-radius: .75rem;
  background: #fff;
}
.dg-card.card-red { border-color: #fca5a5; background: #fff9f9; }
.dg-card.card-green { border-color: #86efac; background: #f8fdf9; }
.dg-card.card-blue { border-color: #93c5fd; background: #f7faff; }
.dg-card.card-warning { border-color: #fcd34d; background: #fffdf5; }
.dg-card-title { margin: 0 0 .6rem; font-size: 1rem; font-weight: 700; color: #162746; }
.dg-card-text { margin: 0 0 .5rem; color: #3b4d68; font-size: .94rem; line-height: 1.65; }
.dg-card-text:last-child { margin-bottom: 0; }

.dg-bullets { margin: .4rem 0 0; padding-left: 1.25rem; display: grid; gap: .35rem; font-size: .93rem; line-height: 1.6; color: #364761; }

.dg-summary-list { list-style: none; margin: 0; padding: 0; display: grid; gap: .55rem; }
.dg-summary-item { display: flex; align-items: flex-start; gap: .55rem; font-size: .95rem; line-height: 1.6; color: #263854; }
.dg-summary-icon { flex: 0 0 auto; line-height: 1.5; }

.dg-format-box {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: .65rem;
  padding: .75rem .9rem;
  border: 1.5px dashed #64748b;
  border-radius: .55rem;
  background: #f8fafc;
}
.dg-format-box code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: .95rem;
  font-weight: 650;
  color: #0f172a;
  overflow-wrap: anywhere;
}
.dg-copy-btn {
  padding: .35rem .7rem;
  border: 1px solid #cbd5e1;
  border-radius: .4rem;
  background: #fff;
  color: #1e40af;
  font: inherit;
  font-size: .84rem;
  font-weight: 600;
  cursor: pointer;
}
.dg-copy-btn:hover { background: #eff6ff; border-color: #93c5fd; }

.dg-steps { list-style: none; margin: 0; padding: 0; display: grid; gap: .75rem; }
.dg-step { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: .75rem; align-items: start; }
.dg-step-num {
  display: grid;
  place-items: center;
  min-width: 1.75rem;
  height: 1.75rem;
  padding-inline: .35rem;
  border-radius: 999px;
  background: #e8f0fe;
  color: #1e40af;
  font-size: .85rem;
  font-weight: 700;
}
.dg-step-body strong { display: block; margin-bottom: .2rem; font-size: .96rem; color: #162746; }
.dg-step-body p { margin: 0; font-size: .92rem; line-height: 1.6; color: #435570; }

.dg-table-wrap { min-width: 0; max-width: 100%; overflow-x: auto; -webkit-overflow-scrolling: touch; }
.dg-table { width: 100%; border-collapse: collapse; font-size: .9rem; min-width: 24rem; }
.dg-table th, .dg-table td {
  padding: .6rem .75rem;
  border-bottom: 1px solid #e2e8f0;
  text-align: left;
  vertical-align: top;
  line-height: 1.55;
}
.dg-table th { background: #f5f8fd; font-weight: 700; color: #1e293b; white-space: nowrap; }
.dg-table tbody tr:last-child td { border-bottom: 0; }

.dg-accordion-list { display: grid; gap: .5rem; }
.dg-accordion-item {
  border: 1px solid #e2e8f0;
  border-radius: .55rem;
  background: #fafcff;
  padding: .65rem .85rem;
}
.dg-accordion-item summary {
  cursor: pointer;
  font-weight: 640;
  font-size: .94rem;
  color: #1e293b;
  line-height: 1.5;
}
.dg-accordion-item p {
  margin: .55rem 0 0;
  padding-top: .5rem;
  border-top: 1px dashed #e2e8f0;
  font-size: .9rem;
  line-height: 1.6;
  color: #475569;
}

.dg-support-footer {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: .75rem;
  padding: .95rem 1.1rem;
  border: 1px solid #d9e3f0;
  border-radius: .75rem;
  background: #f5f8fd;
  font-size: .95rem;
  color: #364761;
}
</style>
