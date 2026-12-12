<script setup>
import { computed, nextTick, reactive, ref, useId, watch } from 'vue'
import { Check, EditPen } from '@element-plus/icons-vue'
import { api } from '../../bridge/jcefBridge'

const props = defineProps({
  questions: { type: Array, required: true },
  sessionId: { type: [Number, String], required: true },
  collecting: Boolean,
})
const id = useId()
const step = ref(0)
const drafts = reactive({})
const draftField = ref(null)
const titleField = ref(null)
const busy = ref(false)
const error = ref('')
const event = computed(() => props.questions[step.value])
const context = computed(() => event.value?.context || {})
const options = computed(() => context.value.options || [])
const draft = computed(() => drafts[event.value?.id])
const showText = computed(() => !options.value.length || draft.value?.selected === 'custom')
const answer = computed(() => showText.value ? draft.value?.text.trim() : options.value[draft.value?.selected])
const last = computed(() => step.value === props.questions.length - 1)
const blocked = computed(() => busy.value || (last.value && props.collecting))

watch(() => props.questions.map(item => item.id), ids => {
  for (const id of ids) drafts[id] ??= { selected: null, text: '', skipped: false }
  step.value = Math.min(step.value, Math.max(0, ids.length - 1))
}, { immediate: true })

async function focusCustom() {
  draft.value.selected = 'custom'
  await nextTick()
  draftField.value?.focus()
}

async function goTo(index) {
  step.value = index
  error.value = ''
  await nextTick()
  titleField.value?.focus()
}

async function advance(skip) {
  if (blocked.value || (!skip && !answer.value)) return
  draft.value.skipped = skip
  if (!last.value) {
    await goTo(step.value + 1)
    return
  }
  const answers = props.questions.map(item => {
    const state = drafts[item.id]
    const choices = item.context?.options || []
    return state.skipped ? { id: String(item.id), skip: true } : {
      id: String(item.id),
      text: !choices.length || state.selected === 'custom' ? state.text.trim() : choices[state.selected],
    }
  })
  const incomplete = answers.findIndex(item => !item.skip && !item.text)
  if (incomplete !== -1) {
    await goTo(incomplete)
    return
  }
  error.value = ''
  busy.value = true
  try {
    await api('question.submit', { sessionId: props.sessionId, turnId: event.value.turn_id, answers })
  } catch (failure) {
    error.value = failure.message || String(failure)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section v-if="event && draft" class="runtime-question" :aria-labelledby="`${id}-question`" :aria-busy="busy">
    <div :key="event.id" class="question-body">
      <div class="question-head">
        <p :id="`${id}-question`" ref="titleField" class="question-title" tabindex="-1" dir="auto">{{ context.question || event.summary }}</p>
        <span v-if="questions.length > 1" class="question-progress" aria-live="polite">{{ step + 1 }} / {{ questions.length }}</span>
      </div>
      <div v-if="options.length" class="question-choices" role="radiogroup" :aria-labelledby="`${id}-question`">
        <label v-for="(option, index) in options" :key="index" class="question-option" :class="{ selected: draft.selected === index }">
          <input v-model="draft.selected" type="radio" :name="id" :value="index" :disabled="busy" />
          <span class="option-mark" aria-hidden="true"><el-icon v-if="draft.selected === index"><Check /></el-icon><template v-else>{{ index + 1 }}</template></span>
          <span dir="auto">{{ option }}</span>
        </label>
        <label class="question-option" :class="{ selected: draft.selected === 'custom' }" @click="!busy && focusCustom()">
          <input v-model="draft.selected" type="radio" :name="id" value="custom" :disabled="busy" />
          <span class="option-mark" aria-hidden="true"><el-icon><EditPen /></el-icon></span>
          <span>自定义答复</span>
        </label>
      </div>
      <textarea v-if="showText" ref="draftField" v-model="draft.text" class="question-input" rows="2" maxlength="8000"
        aria-label="自定义答复" placeholder="输入你的答复…" :disabled="busy"
        @keydown.meta.enter.prevent="!$event.isComposing && advance(false)"
        @keydown.ctrl.enter.prevent="!$event.isComposing && advance(false)" />
    </div>
    <div v-if="error" class="question-error" role="alert">{{ error }}</div>
    <footer class="question-actions">
      <button v-if="step > 0" type="button" class="question-back" :disabled="busy" @click="goTo(step - 1)">上一题</button>
      <button type="button" class="question-skip" :disabled="blocked" @click="advance(true)">{{ last ? '跳过并提交' : '跳过' }}</button>
      <button type="button" class="question-submit" :disabled="blocked || !answer" @click="advance(false)">
        {{ busy ? '正在提交…' : last && collecting ? '正在生成提问…' : last ? '提交答复' : '下一题' }}
      </button>
    </footer>
  </section>
</template>

<style scoped>
.runtime-question { display: grid; grid-template-rows: minmax(0, 1fr) auto auto; gap: 6px; min-width: 0; max-height: min(242px, 40vh); padding: 8px; }
.question-body { min-width: 0; overflow: auto; padding: 1px; overscroll-behavior: contain; }
.question-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; margin-bottom: 5px; }
.question-title { margin: 0; color: var(--jb-text); font-weight: 650; line-height: 1.5; white-space: pre-wrap; overflow-wrap: anywhere; }
.question-progress { flex: none; color: var(--jb-muted); font-size: 11px; font-variant-numeric: tabular-nums; }
.question-choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 125px), 1fr)); gap: 4px; }
.question-option { position: relative; display: flex; align-items: center; gap: 6px; min-height: 24px; padding: 3px 6px; min-width: 0; border: 1px solid var(--soft-border); border-radius: 5px; background: var(--jb-panel); cursor: pointer; overflow-wrap: anywhere; }
.question-option:hover, .question-option:focus-within { border-color: var(--jb-accent); }
.question-option.selected { border-color: var(--jb-accent); background: color-mix(in srgb, var(--jb-accent) 11%, var(--jb-panel)); }
.question-option input { position: absolute; width: 1px; height: 1px; opacity: 0; }
.option-mark { flex: 0 0 17px; display: grid; height: 17px; place-items: center; border-radius: 4px; background: var(--soft-fill); color: var(--jb-muted); font-size: 10px; }
.selected .option-mark { color: var(--jb-accent); }
.question-input { display: block; width: 100%; min-height: 36px; margin-top: 5px; padding: 5px 7px; resize: vertical; background: var(--jb-input); color: var(--jb-text); border: 1px solid var(--jb-border); border-radius: 5px; }
.question-title:focus-visible, .question-input:focus-visible, .question-actions button:focus-visible { outline: 2px solid var(--jb-accent); outline-offset: -2px; }
.question-error { grid-row: 2; color: var(--el-color-danger); font-size: 12px; overflow-wrap: anywhere; }
.question-actions { grid-row: 3; display: flex; flex-wrap: wrap; justify-content: flex-end; align-items: center; gap: 5px; }
.question-actions button { min-height: 23px; padding: 2px 7px; border: 1px solid transparent; border-radius: 5px; background: transparent; color: var(--jb-muted); font-size: 11px; cursor: pointer; }
.question-actions button:hover:not(:disabled) { border-color: var(--soft-border); background: var(--soft-hover); color: var(--jb-text); }
.question-actions .question-back { margin-inline-end: auto; }
.question-actions .question-submit { border-color: var(--soft-border); background: var(--soft-fill); color: var(--jb-text); font-weight: 650; }
.question-actions button:disabled { opacity: .55; cursor: default; }
</style>
