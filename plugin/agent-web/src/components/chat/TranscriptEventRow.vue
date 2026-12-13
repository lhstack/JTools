<script setup>
import { computed } from 'vue'
import { useI18n } from '../../composables/useI18n.js'
import { ArrowRight, MagicStick, Monitor, Document, EditPen, Search, Tools, Loading, WarningFilled, ChatDotRound, Collection, InfoFilled } from '@element-plus/icons-vue'
import TranscriptDisclosure from './TranscriptDisclosure.vue'
import RuntimeEventCard from './RuntimeEventCard.vue'
import QuestionHistoryCard from './QuestionHistoryCard.vue'
import MarkdownContent from './MarkdownContent.vue'
import { contextOf, messageText, thinkingText, toolPresentation, backgroundPresentation, diagnosticPresentation, isFinishedBackground, valueText, isActivity } from './transcriptModel.js'
const { t } = useI18n()
const props = defineProps({ event: { type: Object, required: true }, ui: { type: Object, required: true }, live: Boolean, progress: Boolean })
const id = computed(() => String(props.event.id))
const type = computed(() => props.event.event_type)
const context = computed(() => contextOf(props.event))
const tool = computed(() => type.value === 'tool_call' ? toolPresentation(props.event) : null)
const background = computed(() => isFinishedBackground(props.event) ? backgroundPresentation(props.event) : null)
const visibleToolBlocks = computed(() => {
  if (!tool.value) return []
  return tool.value.kind === 'run' ? tool.value.blocks.filter((block) => block.tone !== 'command') : tool.value.blocks
})
const reasoning = computed(() => type.value === 'model_reasoning' ? thinkingText(props.event) : '')
const title = computed(() => type.value === 'background_task' ? background.value?.title : ({ model_reasoning: '思考', subagent: context.value.agent_name || context.value.agent?.name || '子代理', auto_compaction: '压缩上下文' })[type.value] || tool.value?.label)
const description = computed(() => type.value === 'subagent' ? context.value.title || context.value.task || props.event.summary : tool.value?.summary)
const reasonExcerpt = computed(() => {
  const characters = Array.from(reasoning.value.replace(/\s+/g, ' ').trim())
  return characters.length > 100 ? `${characters.slice(0, 100).join('').trimEnd()}…` : characters.join('')
})
const state = computed(() => tool.value?.state || props.event.status)
const icon = computed(() => type.value === 'background_task' ? Monitor : ({ model_reasoning: MagicStick, subagent: ChatDotRound, auto_compaction: Collection })[type.value] || ({ run: Monitor, read: Document, write: EditPen, edit: EditPen, search: Search })[tool.value?.kind] || Tools)
const diagnostic = computed(() => diagnosticPresentation(props.event))
const diagnosticBlocked = computed(() => diagnostic.value && !props.ui.canDeleteDiagnostic(props.event))
const open = computed(() => props.ui.isOpen(id.value, props.live && type.value === 'model_reasoning'))
function toggle(event) { props.ui.toggle(id.value, open.value, event) }
</script>

<template>
  <div class="pi-event" :class="[`event-kind-${type}`, `event-status-${event.status}`, { 'event-tool-run': tool?.kind === 'run' }]" :data-event-id="id">
    <div v-if="type === 'model_reply'" :class="progress ? 'pi-progress' : 'pi-answer'" :data-streaming="event.status === 'running'">
      <MarkdownContent :content="messageText(event)" :session-id="ui.sessionId()" />
      <footer v-if="!progress" class="pi-reply-actions">
        <el-button link size="small" @click="ui.openRawReply(event)">{{ t('chat.raw') }}</el-button>
        <el-button link size="small" @click="ui.copyReply(event)">{{ t('common.copy') }}</el-button>
      </footer>
    </div>
    <TranscriptDisclosure v-else-if="diagnostic" class="pi-diagnostic" :open="open"
      :label="[diagnostic.title, diagnostic.reason, `共失败 ${diagnostic.total} 次`].filter(Boolean).join(' · ')" @toggle="toggle">
      <template #head>
        <el-icon class="pi-icon pi-diagnostic-chevron" :class="{ 'is-open': open }" aria-hidden="true"><ArrowRight /></el-icon>
        <el-icon class="pi-icon pi-error" aria-hidden="true"><WarningFilled /></el-icon>
        <span class="pi-row-label">{{ diagnostic.title }}</span>
        <span v-if="diagnostic.reason" class="pi-summary pi-diagnostic-reason" :title="diagnostic.reason">· {{ diagnostic.reason }}</span>
        <span class="pi-row-state pi-diagnostic-count">· 共失败 {{ diagnostic.total }} 次</span>
      </template>
      <template #action>
        <el-button link size="small" type="danger" class="pi-diagnostic-delete"
          :disabled="diagnosticBlocked || ui.isDeletingDiagnostic(id)"
          :title="diagnosticBlocked ? '任务结束后可删除' : '仅删除此提示'"
          @click.stop="ui.deleteDiagnostic(event)">删除此提示</el-button>
      </template>
      <p v-if="diagnostic.attempts.length < diagnostic.total" class="pi-note">
        共失败 {{ diagnostic.total }} 次<span v-if="diagnostic.attempts.length">，显示最近记录的 {{ diagnostic.attempts.length }} 次</span>
      </p>
      <ol v-if="diagnostic.attempts.length" class="pi-diagnostic-attempts">
        <li v-for="attempt in diagnostic.attempts" :key="attempt.attempt" :value="attempt.attempt" class="pi-tool-block">
          <header>第 {{ attempt.attempt }} 次失败</header>
          <pre>{{ attempt.error }}</pre>
        </li>
      </ol>
      <p v-else class="pi-note">没有记录错误详情</p>
    </TranscriptDisclosure>
    <TranscriptDisclosure v-else-if="title" :open="open" :label="`${title}${description ? `：${description}` : ''}`" @toggle="toggle">
      <template #head>
        <el-icon class="pi-icon" aria-hidden="true"><component :is="icon" /></el-icon>
        <span class="pi-row-label" :class="{ 'pi-live-label': live && type === 'model_reasoning' }">{{ title }}</span>
        <span v-if="type === 'model_reasoning' && reasonExcerpt && !open" class="pi-summary pi-thinking-excerpt" dir="auto">{{ reasonExcerpt }}</span>
        <code v-else-if="tool && description" class="pi-summary" :title="description" dir="auto">{{ description }}</code>
        <span v-else-if="description" class="pi-summary" :title="description">{{ description }}</span>
        <el-icon v-if="state === 'running' && type !== 'model_reasoning'" class="is-loading pi-row-state" aria-label="运行中"><Loading /></el-icon>
        <span v-else-if="state === 'failed' || state === 'cancelled'" class="pi-row-state" :class="{ 'pi-error': state === 'failed' }">
          <el-icon aria-hidden="true"><WarningFilled /></el-icon>{{ state === 'failed' ? '失败' : '已取消' }}<template v-if="tool?.exitCode != null || background?.exitCode != null"> · {{ tool?.exitCode ?? background?.exitCode }}</template>
        </span>
        <span v-else-if="background" class="pi-row-state">{{ background.status }}<template v-if="background.exitCode != null"> · 退出 {{ background.exitCode }}</template></span>
        <span v-else-if="tool?.exitCode != null" class="pi-row-state">退出 {{ tool.exitCode }}</span>
      </template>
      <div v-if="ui.isLoading(id)" class="pi-note" role="status">正在加载详情…</div>
      <div v-else-if="ui.loadError(id)" class="pi-note pi-error">{{ ui.loadError(id) }} <button type="button" class="pi-action" @click="ui.load(id)">重试</button></div>
      <div v-else-if="type === 'model_reasoning'" class="pi-thinking"><MarkdownContent :content="reasoning" :session-id="ui.sessionId()" /></div>
      <template v-else-if="tool">
        <div v-if="visibleToolBlocks.length" class="pi-tool-blocks">
          <section v-for="(part, index) in visibleToolBlocks" :key="index" class="pi-tool-block">
            <header v-if="tool.kind !== 'run' || !['标准输出', '输出'].includes(part.label)">{{ part.label }}</header>
            <pre v-if="part.body != null" :class="`pi-output-${part.tone}`">{{ part.body || '（空）' }}</pre>
            <div v-else class="pi-diff">
              <pre v-if="part.removed" class="pi-removed">{{ part.removed }}</pre>
              <pre v-if="part.added" class="pi-added">{{ part.added }}</pre>
            </div>
          </section>
        </div>
        <p v-else-if="state === 'running'" class="pi-note" role="status">等待工具输出…</p>
        <details v-if="event.context && tool.kind !== 'run'" class="pi-raw-tool" :open="!tool.blocks.length && state !== 'running'">
          <summary>原始调用</summary>
          <div class="pi-tool-block"><header>输入</header><pre>{{ valueText(tool.args) || '（空）' }}</pre></div>
          <div v-if="tool.result != null" class="pi-tool-block"><header>结果</header><pre>{{ valueText(tool.result) }}</pre></div>
        </details>
        <p v-else-if="state !== 'running' && !event.context" class="pi-note">没有记录工具详情</p>
      </template>
      <template v-else-if="background">
        <section v-for="(part, index) in background.blocks" :key="index" class="pi-tool-block">
          <header>{{ part.label }}</header><pre :class="part.tone === 'error' ? 'pi-output-error' : undefined">{{ part.body || '（空）' }}</pre>
        </section>
        <p v-if="!background.blocks.length" class="pi-note">没有记录任务输出</p>
      </template>
      <template v-else-if="type === 'subagent'">
        <div v-if="context.error" class="pi-note pi-error">{{ valueText(context.error) }}</div>
        <slot name="child">
          <div v-if="ui.children(id).length" class="pi-subagent-children">
            <TranscriptEventRow v-for="child in ui.children(id)" :key="child.id" :event="child" :ui="ui" :live="child.status === 'running'" />
          </div>
        </slot>
      </template>
      <template v-else-if="type === 'auto_compaction'">
        <div class="pi-note" :class="{ 'pi-error': state === 'failed' }">{{ context.detail || event.summary }}</div>
        <div v-if="context.estimated_tokens_before != null" class="pi-note">预计输入 {{ context.estimated_tokens_before }} → {{ context.estimated_tokens_after }} tokens</div>
        <MarkdownContent v-if="context.summary" :content="context.summary" :session-id="ui.sessionId()" />
      </template>
      <pre v-else class="pi-note pi-error">{{ valueText(context.error || context.message || event.summary) }}</pre>
    </TranscriptDisclosure>
    <QuestionHistoryCard v-if="type === 'user_question'" :event="event" />
    <RuntimeEventCard v-else-if="type === 'background_task' && !background" :event="event" :session-id="ui.sessionId()" />
    <div v-else-if="type === 'runtime_delivery'" class="pi-system-notice pi-runtime-delivery"><el-icon><InfoFilled /></el-icon><span>后台结果 · {{ context.title || event.summary || '任务' }}</span></div>
    <div v-else-if="type === 'model_reply_cancelled'" class="pi-stopped" role="status"><span aria-hidden="true" />已停止</div>
    <div v-else-if="!diagnostic && !isActivity(event) && type !== 'model_reply'" class="pi-system-notice"><el-icon><InfoFilled /></el-icon><span>{{ event.summary || type }}</span><pre v-if="context.error">{{ valueText(context.error) }}</pre></div>
    <div v-else-if="isActivity(event) && !title" class="pi-event" :class="`event-kind-${type}`" :data-event-id="id"><span class="pi-note">{{ event.summary || type }}</span></div>
  </div>
</template>

<style scoped>
.pi-runtime-delivery { color: var(--jb-muted); font-size: 11px; }
.pi-runtime-delivery :deep(.el-icon) { color: var(--jb-muted); }
.pi-diagnostic :deep(.pi-row) { min-width: 0; }
.pi-diagnostic :deep(.pi-row .pi-icon.pi-error) { color: var(--el-color-danger); }
.pi-diagnostic :deep(.pi-summary.pi-diagnostic-reason) { flex: 0 1 auto; }
.pi-diagnostic :deep(.pi-row-state.pi-diagnostic-count) { margin-inline-start: 0; }
.pi-diagnostic-chevron.is-open { transform: rotate(90deg); }
.pi-diagnostic-attempts { display: grid; gap: 6px; margin: 0; padding: 0; list-style: none; }
</style>
