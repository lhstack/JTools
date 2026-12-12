<script setup>
import { computed } from 'vue'
import { ChatDotRound, CircleCheck, CircleClose, Loading, Minus } from '@element-plus/icons-vue'

const props = defineProps({ event: { type: Object, required: true } })
const context = computed(() => props.event.context || {})
const outcome = computed(() => context.value.outcome || (props.event.status === 'running' ? 'waiting' : props.event.status))
const state = computed(() => ({ waiting: '待答复', answered: '已答复', skipped: '已跳过', cancelled: '已取消' })[outcome.value] || outcome.value)
</script>

<template>
  <section class="question-history" :data-state="outcome">
    <header><el-icon aria-hidden="true"><ChatDotRound /></el-icon><strong>提问</strong>
      <span class="history-state"><el-icon v-if="outcome === 'answered'"><CircleCheck /></el-icon><el-icon v-else-if="outcome === 'skipped'"><Minus /></el-icon><el-icon v-else-if="outcome === 'cancelled'"><CircleClose /></el-icon><el-icon v-else-if="outcome === 'waiting'" class="is-loading"><Loading /></el-icon>{{ state }}</span>
    </header>
    <p dir="auto">{{ context.question || event.summary }}</p>
    <div v-if="outcome === 'answered' && context.answer" class="history-answer"><span>你的答复</span><div dir="auto">{{ context.answer }}</div></div>
  </section>
</template>

<style scoped>
.question-history { --tone: var(--chat-waiting); display: grid; gap: 5px; min-width: 0; padding: 7px 9px; border-inline-start: 2px solid var(--tone); border-radius: 0 7px 7px 0; background: color-mix(in srgb, var(--tone) 6%, transparent); color: var(--jb-text); }
.question-history[data-state='answered'] { --tone: var(--chat-success); }
.question-history[data-state='skipped'], .question-history[data-state='cancelled'] { --tone: var(--jb-muted); }
.question-history header, .history-state { display: flex; align-items: center; gap: 5px; }
.question-history header { font-size: 11px; color: var(--tone); }
.question-history header > strong { font-weight: 650; }
.history-state { margin-inline-start: auto; font-size: 10px; }
.question-history p { margin: 0; white-space: pre-wrap; line-height: 1.55; overflow-wrap: anywhere; }
.history-answer { display: grid; gap: 2px; padding-block-start: 4px; border-block-start: 1px solid color-mix(in srgb, var(--tone) 22%, transparent); }
.history-answer > span { font-size: 10px; color: var(--jb-muted); }
.history-answer > div { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
