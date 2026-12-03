<script setup lang="ts">
import { onMounted, shallowRef, useTemplateRef } from 'vue'
import { markNoticeDismissed, nightReviewMessage, noticeRules, shouldAutoOpenNotice, useNightReviewTime } from './platform-notice'

const dialog = useTemplateRef<HTMLDialogElement>('dialog')
const night = useNightReviewTime()
const openedFromKeyboard = shallowRef(false)
function open(event?: MouseEvent) {
  openedFromKeyboard.value = event?.detail === 0
  if (!dialog.value?.open) dialog.value?.showModal()
}
onMounted(() => { if (shouldAutoOpenNotice()) open() })
</script>

<template>
  <button type="button" class="platform-notice-link" aria-haspopup="dialog" @click="open">
    <strong>平台公告</strong>
    <span class="notice-summary">数字订单夜间核款安排与购前须知</span>
    <span class="notice-mobile-summary">00:00–09:00 夜间核款须知</span>
    <span class="notice-action">查看</span>
  </button>
  <dialog ref="dialog" class="buyer-notice-dialog" aria-labelledby="notice-title" @close="markNoticeDismissed"
    @click.self="dialog?.close()">
    <div class="buyer-notice-body">
      <h2 id="notice-title" :class="{ 'keyboard-open': openedFromKeyboard }" tabindex="-1" autofocus>星河商城购前须知</h2>
      <div class="night-review-note">
        <strong>{{ night ? '当前为夜间时段' : '夜间核款安排' }} · 00:00–09:00</strong>
        <p>{{ nightReviewMessage }}</p>
      </div>
      <dl>
        <template v-for="rule in noticeRules" :key="rule.title">
          <dt>{{ rule.title }}</dt><dd>{{ rule.text }}</dd>
        </template>
      </dl>
      <button type="button" class="button primary" @click="dialog?.close()">我知道了</button>
    </div>
  </dialog>
</template>

<style scoped>
.platform-notice-link {
  display: flex; align-items: center; gap: .65rem; width: 100%; max-width: 1200px;
  margin: 0 auto 12px; padding: .6rem .85rem; border: 1px solid #d6e2f3;
  border-radius: 12px; background: #f4f8ff; color: #27436e; text-align: start;
}
.platform-notice-link strong, .notice-action { flex: none; }
.notice-summary { font-size: .85rem; }
.notice-action { margin-inline-start: auto; color: #244f97; font-size: .85rem; }
.buyer-notice-body dl { margin: 1rem 0; }
.buyer-notice-body dt { margin-top: .75rem; font-weight: 700; }
.buyer-notice-body dd { margin: .15rem 0 0; color: #40526b; }
.notice-mobile-summary { display: none; }
#notice-title:not(.keyboard-open):focus { outline: none; }
@media (max-width: 640px) {
  .platform-notice-link { gap: .5rem; padding: .45rem .7rem; margin-bottom: 8px; }
  .platform-notice-link strong { font-size: .85rem; }
  .notice-summary { display: none; }
  .notice-mobile-summary { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: .82rem; }
  .buyer-notice-body > .button { width: 100%; }
}
</style>
