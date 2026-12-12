<script setup>
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { CircleCheck, Connection, Monitor } from '@element-plus/icons-vue'
import { api } from '../../bridge/jcefBridge'

const props = defineProps({ event: { type: Object, required: true }, sessionId: [Number, String], interactive: Boolean })
const emit = defineEmits(['layout-changed'])
const context = computed(() => props.event.context || {})
const labels = { running: '进行中', completed: '已完成', failed: '失败', cancelled: '已取消' }
const busy = ref(false)

async function cancel() {
  if (busy.value || !props.interactive || props.event.status !== 'running') return
  busy.value = true
  try {
    await api('background.cancel', { id: String(props.event.id), sessionId: props.sessionId })
  } catch (error) {
    ElMessage.error(error.message || String(error))
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="runtime-card" :data-state="event.status">
    <header class="runtime-header">
      <span class="runtime-glyph" aria-hidden="true"><el-icon><Connection v-if="context.kind === 'subagent'" /><Monitor v-else /></el-icon></span>
      <strong :title="context.title || event.summary" dir="auto">{{ context.title || event.summary }}</strong>
      <span class="runtime-kind">{{ context.kind === 'subagent' ? 'SubAgent' : 'Bash' }}</span>
      <span class="runtime-status" :data-state="event.status"><i aria-hidden="true" />{{ event.status === 'cancelled' ? labels.cancelled : context.result?.interrupted ? '已中断' : labels[event.status] }}</span>
      <el-button v-if="interactive" size="small" text type="danger" :aria-label="'取消后台任务'" title="取消后台任务" :disabled="busy" @click="cancel">取消</el-button>
    </header>
    <details v-if="context.result" class="runtime-result" @toggle="emit('layout-changed')">
      <summary>任务输出<span v-if="context.result.truncated"> · 已截断</span></summary>
      <pre>{{ context.result.output ?? JSON.stringify(context.result, null, 2) }}</pre>
      <div v-if="context.result.exit_code != null" class="runtime-exit-code">退出码 {{ context.result.exit_code }}</div>
    </details>
    <span v-if="context.delivery_status === 'acknowledged'" class="runtime-receipt"><el-icon><CircleCheck /></el-icon>结果已送达</span>
  </section>
</template>

<style scoped>
.runtime-card { --tone: var(--jb-muted); min-width: 0; padding: 4px 7px; border: 1px solid var(--soft-border); border-radius: 7px; background: color-mix(in srgb, var(--tone) 5%, var(--jb-panel)); color: var(--jb-text); }
.runtime-card[data-state='running'] { --tone: var(--chat-running); }
.runtime-card[data-state='completed'] { --tone: var(--chat-success); }
.runtime-card[data-state='failed'] { --tone: var(--chat-failed); }
.runtime-header { display: flex; align-items: center; flex-wrap: nowrap; gap: 6px; min-width: 0; min-height: 25px; font-size: 12px; }
.runtime-header strong { flex: 1 1 0%; min-width: 24px; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.runtime-glyph { display: grid; flex: 0 0 19px; place-items: center; width: 19px; height: 19px; border-radius: 5px; background: color-mix(in srgb, var(--tone) 13%, var(--jb-panel)); color: var(--tone); }
.runtime-kind { color: var(--jb-muted); font-size: 10px; white-space: nowrap; }
.runtime-status, .runtime-receipt { display: inline-flex; align-items: center; gap: 4px; flex: 0 0 auto; font-size: 10px; white-space: nowrap; }
.runtime-status { padding: 2px 5px; border-radius: 20px; color: var(--tone); background: color-mix(in srgb, var(--tone) 10%, var(--jb-panel)); }
.runtime-status i { width: 5px; height: 5px; border-radius: 50%; background: currentColor; }
.runtime-header :deep(.el-button) { flex: 0 0 auto; height: 23px; margin: 0; padding: 3px 5px; font-size: 11px; }
.runtime-receipt { color: var(--chat-success); }
.runtime-result { margin-top: 3px; border-top: 1px solid var(--soft-border); font-size: 12px; }
.runtime-result summary { padding-top: 4px; cursor: pointer; color: var(--jb-muted); }
.runtime-result pre { max-height: 180px; overflow: auto; margin: 0; padding: 6px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.runtime-exit-code { padding: 5px 0 0; color: var(--jb-muted); font-size: 11px; }
@media (max-width: 480px) { .runtime-kind { display: none; } }
@media (prefers-reduced-motion: no-preference) {
  .runtime-card[data-state='running'] .runtime-status i { animation: status-pulse 1.55s ease-in-out infinite; }
  @keyframes status-pulse { 50% { opacity: .42; } }
}
</style>
