<script setup>
import { useId } from 'vue'
import { ArrowRight, ChatDotRound, Monitor } from '@element-plus/icons-vue'

defineProps({ kind: { type: String, required: true }, title: { type: String, required: true }, count: { type: Number, required: true }, expanded: Boolean })
defineEmits(['toggle'])
const listId = useId()
</script>

<template>
  <section class="runtime-drawer" :data-kind="kind" :aria-label="title">
    <button type="button" class="drawer-toggle" :class="`${kind}-dock-toggle`" :aria-expanded="expanded" :aria-controls="listId" @click="$emit('toggle')">
      <span class="drawer-glyph" aria-hidden="true"><el-icon><component :is="kind === 'question' ? ChatDotRound : Monitor" /></el-icon></span>
      <span class="drawer-title">{{ title }}</span>
      <span class="drawer-count">{{ count }} {{ kind === 'question' ? '待答复' : '运行中' }}</span>
      <el-icon class="drawer-caret" aria-hidden="true"><ArrowRight /></el-icon>
    </button>
    <Transition name="dock-reveal" :css="true">
      <div v-show="expanded" :id="listId" class="drawer-list" :class="[`${kind}-dock-list`, { 'is-multiple': kind === 'background' && count > 1 }]" role="region" :aria-label="`${title}列表`" :tabindex="kind === 'background' && count > 1 ? 0 : undefined">
        <slot />
      </div>
    </Transition>
  </section>
</template>

<style scoped>
.runtime-drawer { min-width: 0; --tone: var(--chat-running); --dock-gap: 8px; }
.runtime-drawer[data-kind='question'] { --tone: var(--jb-accent); border: 1px solid var(--soft-border); border-radius: 8px; background: var(--jb-panel); }
.runtime-drawer[data-kind='question'] .drawer-toggle { min-height: 28px; border: 0; background: transparent; }
.runtime-drawer[data-kind='question'] .drawer-toggle:hover { background: var(--soft-hover); }
.runtime-drawer[data-kind='question'] .drawer-glyph { background: none; color: var(--jb-muted); }
.runtime-drawer[data-kind='question'] .drawer-count { color: var(--jb-muted); }
.question-dock-list { margin-block-start: 0; border-block-start: 1px solid var(--soft-border); }
.drawer-toggle { display: flex; align-items: center; width: 100%; gap: 7px; min-height: 32px; padding: 4px 8px; border: 1px solid var(--soft-border); border-radius: 8px; background: color-mix(in srgb, var(--tone) 6%, var(--jb-panel)); color: var(--jb-text); text-align: left; cursor: pointer; }
.drawer-toggle:hover, .drawer-toggle[aria-expanded='true'] { border-color: color-mix(in srgb, var(--tone) 36%, var(--jb-border)); background: color-mix(in srgb, var(--tone) 10%, var(--jb-panel)); }
.drawer-toggle:focus-visible, .drawer-list:focus-visible { outline: 2px solid var(--tone); outline-offset: -2px; }
.drawer-glyph { display: grid; place-items: center; width: 21px; height: 21px; border-radius: 5px; background: color-mix(in srgb, var(--tone) 14%, var(--jb-panel)); color: var(--tone); }
.drawer-title { font-size: 12px; font-weight: 650; }
.drawer-count { margin-inline-start: auto; color: var(--tone); font-size: 11px; white-space: nowrap; }
.drawer-caret { color: var(--jb-muted); }
.drawer-toggle[aria-expanded='true'] .drawer-caret { transform: rotate(90deg); }
.drawer-list { display: grid; gap: var(--dock-gap); margin-block-start: 5px; }
.drawer-list.is-multiple {
  max-block-size: min(45vh, 360px);
  overflow-y: auto;
  overscroll-behavior-y: contain;
  scrollbar-gutter: stable;
}
.drawer-list.background-dock-list.is-multiple { max-block-size: min(30vh, 240px); }
@media (prefers-reduced-motion: no-preference) {
  .drawer-toggle, .drawer-caret { transition: background-color .15s, border-color .15s, transform .15s; }
  .dock-reveal-enter-active { transition: opacity .17s ease-out, transform .17s ease-out; }
  .dock-reveal-enter-from { opacity: 0; transform: translateY(4px); }
}
</style>
