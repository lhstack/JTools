<script setup>
import { computed, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowRight, ChatDotRound, CircleCheck, Collection, Connection, InfoFilled, Loading, MagicStick, MoreFilled, Paperclip, RefreshRight, Tools, WarningFilled } from '@element-plus/icons-vue'
import RuntimeEventCard from './RuntimeEventCard.vue'
import QuestionHistoryCard from './QuestionHistoryCard.vue'
import TranscriptEventRow from './TranscriptEventRow.vue'
import TranscriptDisclosure from './TranscriptDisclosure.vue'
import ImagePreview from './ImagePreview.vue'
import MarkdownContent from './MarkdownContent.vue'
import { projectTranscript, projectAssistant, isPrompt, attachmentsOf, messageText, thinkingText, toolPresentation } from './transcriptModel.js'
import { useI18n } from '../../composables/useI18n.js'
import { attachmentUrl as defaultAttachmentUrl, invokeErrorMessage, isDesktopApp, isImageAttachment, attachmentImageSource, loadAttachmentPreview, openDesktopAttachment } from './attachmentUtils.js'

const { t } = useI18n()

const props = defineProps({
  events: { type: Array, default: () => [] },
  sessionId: { type: [Number, String], required: true },
  messageTasks: { type: Array, default: () => [] },
  attachmentUrl: { type: Function, default: null },
  attachmentKind: { type: String, default: 'chat' },
  loadEventDetail: { type: Function, default: null },
  deleteDiagnosticEvent: { type: Function, required: true },
  dockRuntime: Boolean
})
const emit = defineEmits(['delete-turn', 'preview-attachment', 'event-loaded', 'layout-changed'])

const rawMessageDialogVisible = ref(false)
const rawMessageTitle = ref('')
const rawMessageContent = ref('')
const rawContentPre = ref(null)
const copyRawLabel = ref('')
const attachmentPreviewVisible = ref(false)
const attachmentPreview = ref(null)
const previewUrls = reactive({})
const runtimeStatus = { running: '进行中', completed: '已完成', failed: '失败', cancelled: '已取消' }

const expandedMessageEventIds = ref(new Set())
const loadingMessageEventIds = ref(new Set())
const messageEventLoadErrors = ref({})
const messageEventScrollAnchors = new Map()
const transcript = computed(() => projectTranscript(props.events || []))
const projectedParts = computed(() => new Map(transcript.value.turns.map(turn => [turn.turnId,
  turn.parts.map(part => ({ ...part, projection: projectAssistant(part.events, props.dockRuntime) })),
])))
const openProcessIds = ref(new Set())
const openTurnProcessIds = ref(new Set())
const openAnswerProgressIds = ref(new Set())
const deletingDiagnosticIds = reactive(new Set())
const activeTurnIds = computed(() => new Set(props.messageTasks
  .filter(task => task.status === 'pending' || task.status === 'processing')
  .map(task => String(task.turn_id))))
const stableId = (...parts) => parts.map((part) => String(part ?? '').replace(/[^\p{L}\p{N}_.-]/gu, '_')).join(':')
const turnProcessId = (turnId, partIndex) => stableId('turn-process', turnId, partIndex)

const transcriptUi = {
  copyReply(event) { return copyModelReply(event) },
  openRawReply(event) { openRawMessage(event) },
  isOpen(id, defaultOpen = false) {
    const set = openProcessIds.value
    return set.has(id) || (!set.has(`!${id}`) && defaultOpen)
  },
  toggle(id, defaultOpen, event) {
    const next = new Set(openProcessIds.value)
    if (next.has(id) || (!next.has(`!${id}`) && defaultOpen)) { next.delete(id); next.add(`!${id}`) }
    else { next.delete(`!${id}`); next.add(id) }
    openProcessIds.value = next
    emit('layout-changed', captureMessageEventAnchor(id, event?.target))
  },
  isTurnOpen(id) {
    const set = openTurnProcessIds.value
    return set.has(id)
  },
  toggleTurn(id, event) {
    const next = new Set(openTurnProcessIds.value)
    if (next.has(id)) { next.delete(id); next.add(`!${id}`) }
    else { next.delete(`!${id}`); next.add(id) }
    openTurnProcessIds.value = next
    emit('layout-changed', captureMessageEventAnchor(id, event?.target))
  },
  isProgressOpen(id) { return openAnswerProgressIds.value.has(id) },
  toggleProgress(id, event) {
    const next = new Set(openAnswerProgressIds.value)
    next.has(id) ? next.delete(id) : next.add(id)
    openAnswerProgressIds.value = next
    emit('layout-changed', captureMessageEventAnchor(id, event?.target))
  },
  isLoading(id) { return loadingMessageEventIds.value.has(String(id)) },
  loadError(id) { return messageEventLoadErrors.value[String(id)] || '' },
  sessionId() { return props.sessionId },
  children(id) { return transcript.value.children.get(String(id)) || [] },
  canDeleteDiagnostic(event) {
    return !activeTurnIds.value.has(String(event.turn_id)) && !this.children(event.id).length
  },
  isDeletingDiagnostic(id) { return deletingDiagnosticIds.has(id) },
  async deleteDiagnostic(event) {
    const id = String(event.id)
    if (!this.canDeleteDiagnostic(event) || deletingDiagnosticIds.has(id)) return
    deletingDiagnosticIds.add(id)
    try {
      await props.deleteDiagnosticEvent(id)
    } catch (error) {
      ElMessage.error(error?.message || String(error))
    } finally {
      deletingDiagnosticIds.delete(id)
    }
  },
  async load(id) {
    const key = String(id)
    if (!props.loadEventDetail || loadingMessageEventIds.value.has(key)) return
    messageEventLoadErrors.value = { ...messageEventLoadErrors.value, [key]: '' }
    loadingMessageEventIds.value = new Set([...loadingMessageEventIds.value, key])
    try {
      const detail = await props.loadEventDetail(key)
      if (!detail) throw new Error('事件详情为空')
      emit('event-loaded', detail)
    } catch (error) {
      messageEventLoadErrors.value = { ...messageEventLoadErrors.value, [key]: error?.message || String(error) }
    } finally {
      const next = new Set(loadingMessageEventIds.value)
      next.delete(key)
      loadingMessageEventIds.value = next
      emit('layout-changed', captureMessageEventAnchor(key, document.querySelector(`[data-event-id="${CSS.escape(key)}"]`)))
    }
  }
}

function formatEventTime(value) {
  if (!value) return ''
  const date = new Date(String(value).replace(' ', 'T'))
  if (Number.isNaN(date.getTime())) return String(value)
  const pad = (item) => String(item).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function isUserFacingEvent(event) {
  return event?.event_type === 'user_message' || event?.event_type === 'append_message'
}

const conversationTurns = computed(() => {
  const turns = new Map()
  for (const event of props.events || []) {
    if (event.event_type === 'model_reply' && event.event_id === 'final') continue
    if (!turns.has(event.turn_id)) turns.set(event.turn_id, { turnId: event.turn_id, events: [] })
    const turn = turns.get(event.turn_id)
    if (event.parent_event_id) continue
    turn.events.push(event)
  }
  return [...turns.values()]
    .map((turn) => {
      const events = [...turn.events].sort((left, right) => Number(left.id) - Number(right.id))
      const items = []
      for (const event of events) {
        if (isUserFacingEvent(event)) {
          items.push({ kind: 'user', event })
          continue
        }
        const last = items[items.length - 1]
        if (last?.kind === 'timeline') last.events.push(event)
        else items.push({ kind: 'timeline', events: [event] })
      }
      return { turnId: turn.turnId, items }
    })
    .sort((left, right) => {
      const leftId = Math.min(...left.items.flatMap((item) => item.kind === 'user' ? [Number(item.event.id)] : item.events.map((event) => Number(event.id))))
      const rightId = Math.min(...right.items.flatMap((item) => item.kind === 'user' ? [Number(item.event.id)] : item.events.map((event) => Number(event.id))))
      return leftId - rightId
    })
})

function captureMessageEventAnchor(eventId, source) {
  const key = String(eventId ?? '')
  if (!key) return null
  const row = source?.closest?.('[data-event-id]')
  if (!row) return null
  const top = row.getBoundingClientRect().top
  return Number.isFinite(top) ? { eventId: key, top } : null
}

function rememberMessageEventPosition(event) {
  const target = event?.target
  if (!(target instanceof Element)) return
  const summary = target.closest('summary')
  const row = summary?.closest('[data-event-id]')
  const anchor = captureMessageEventAnchor(row?.getAttribute('data-event-id'), row)
  if (anchor) messageEventScrollAnchors.set(anchor.eventId, anchor)
}

function toggleMessageEvent(eventId) {
  const next = new Set(expandedMessageEventIds.value)
  if (next.has(eventId)) next.delete(eventId)
  else next.add(eventId)
  expandedMessageEventIds.value = next
}

function isMessageEventExpanded(eventId) {
  return expandedMessageEventIds.value.has(eventId)
}

function setMessageEventExpanded(eventId, expanded, toggleEvent) {
  const key = String(eventId ?? '')
  const anchor = messageEventScrollAnchors.get(key) || captureMessageEventAnchor(key, toggleEvent?.target)
  messageEventScrollAnchors.delete(key)
  const next = new Set(expandedMessageEventIds.value)
  if (expanded) next.add(eventId)
  else next.delete(eventId)
  expandedMessageEventIds.value = next
  emit('layout-changed', anchor)
  if (!expanded) return
  const current = (props.events || []).find((item) => String(item.id) === key)
  if (!current?.context) transcriptUi.load(key)
}

function eventContext(event) {
  return event?.context && typeof event.context === 'object' ? event.context : {}
}

function eventPayload(event) {
  const context = eventContext(event)
  return context.message && typeof context.message === 'object' ? context.message : context
}

function systemDeliveryType(event) {
  const concreteType = [
    'schedule_delivery',
    'workflow_delivery',
    'workflow_node_delivery',
    'distillation_notice',
    'compaction_notice',
    'cli_agent_delivery',
    'cli_chat_delivery',
    'wechat_authorization'
  ].includes(event?.event_type)
    ? event.event_type
    : null
  if (concreteType) return concreteType

  const extra = eventContext(event)?.extra
  if (!extra || typeof extra !== 'object' || extra.delivery_receiver !== 'user') return null
  return [
    'schedule_delivery',
    'workflow_delivery',
    'workflow_node_delivery',
    'distillation',
    'distillation_notice',
    'compaction_notice',
    'context_compaction',
    'cli_agent_delivery',
    'cli_chat_delivery',
    'wechat_authorization'
  ].includes(extra.type)
    ? extra.type
    : null
}

function isSystemDeliveryEvent(event) {
  return Boolean(systemDeliveryType(event))
}

function systemDeliveryLabel(event) {
  if (systemDeliveryFailed(event) && ['compaction_notice', 'context_compaction'].includes(systemDeliveryType(event))) {
    return '上下文压缩失败'
  }
  const labels = {
    schedule_delivery: t('chat.timeline.schedule'),
    workflow_delivery: t('chat.timeline.workflow'),
    workflow_node_delivery: t('chat.timeline.workflowNode'),
    distillation: t('chat.timeline.distill'),
    distillation_notice: t('chat.timeline.distill'),
    compaction_notice: t('chat.timeline.compact'),
    context_compaction: t('chat.timeline.compact'),
    cli_agent_delivery: t('chat.timeline.cliAgent'),
    cli_chat_delivery: t('chat.timeline.cliChat'),
    wechat_authorization: t('chat.timeline.wechatAuth')
  }
  return labels[systemDeliveryType(event)] || t('chat.timeline.notice')
}

function systemDeliveryFailed(event) {
  const extra = eventContext(event)?.extra
  return extra?.result === 'failed' || event?.status === 'failed'
}

function systemDeliveryText(event) {
  const payload = eventPayload(event)
  const extra = eventContext(event)?.extra
  const value = payload.content || payload.summary || payload.error || extra?.error || event?.summary || ''
  return String(value)
}

function eventText(event) {
  const payload = eventPayload(event)
  const values = [
    payload.content,
    payload.text,
    payload.response,
    payload.reasoning,
    payload.reasoning_content,
    payload.thinking,
    event?.summary
  ]
  const value = values.find((item) => typeof item === 'string' && item.trim())
  if (value) return value
  const list = values.find((item) => Array.isArray(item) && item.length)
  if (list) return list.join('')
  return t('chat.timeline.empty')
}

function eventLabel(event) {
  const labels = {
    user_message: t('chat.timeline.user'),
    append_message: t('chat.timeline.append'),
    model_reasoning: t('chat.timeline.reasoning'),
    model_reply: t('chat.timeline.reply'),
    tool_call: t('chat.timeline.tool'),
    model_reply_cancelled: t('chat.timeline.cancelled'),
    task_failed: t('chat.timeline.failed'),
    model_retry: t('chat.timeline.retry'),
    subagent: t('chat.timeline.subagent'),
    cli_agent_delivery: t('chat.timeline.cliAgent'),
    cli_chat_delivery: t('chat.timeline.cliChat'),
    wechat_authorization: t('chat.timeline.wechatAuth')
  }
  return labels[event?.event_type] || event?.event_type || t('chat.timeline.event')
}

function retryCount(event) {
  const count = Number(eventContext(event).retry_count)
  if (Number.isFinite(count) && count > 0) return count
  const summary = String(event?.summary || '')
  const matched = summary.match(/×(\d+)/)
  return matched ? Number(matched[1]) : 1
}

function retrySummary(event) {
  return `${t('chat.timeline.retry')} ×${retryCount(event)}`
}

function childEvents(parentId) {
  return (props.events || [])
    .filter((event) => Number(event.parent_event_id) === Number(parentId))
    .sort((left, right) => Number(left.id) - Number(right.id))
}

function compactTitle(value, fallback = '') {
  const text = String(value || '').replace(/\s+/g, ' ').trim()
  if (!text) return fallback
  return [...text].length > 48 ? `${[...text].slice(0, 48).join('')}…` : text
}

function subagentTitle(event) {
  const context = eventContext(event)
  return compactTitle(context.title || context.task || event?.summary)
}

function subagentName(event) {
  const context = eventContext(event)
  const name = context.agent_name || context.agent?.name || 'subagent'
  const title = subagentTitle(event)
  return title ? `${name} · ${title}` : name
}

function toolSummaryName(event) {
  const summary = typeof event?.summary === 'string' ? event.summary.trim() : ''
  if (!summary) return ''
  return summary.replace(/\s+(?:running|completed|failed|cancelled)$/i, '').trim() || summary
}

function toolName(event) {
  const context = eventContext(event)
  const name = context.name || context.tool_name || toolSummaryName(event) || 'tool'
  if (name !== 'subagent_run') return name
  const result = context.result && typeof context.result === 'object' ? context.result : {}
  const agent = result.agent?.name || result.agent_name
  const title = compactTitle(result.title || result.task || context.arguments?.title || context.arguments?.task)
  const labeled = agent ? `${name} · ${agent}` : name
  return title ? `${labeled} · ${title}` : labeled
}

function toolStatus(event) {
  return event?.status
}

function eventSummary(event) {
  if (event?.event_type === 'model_retry') return retrySummary(event)
  if (event?.event_type === 'tool_call') return toolName(event)
  if (event?.event_type === 'subagent') return subagentName(event)
  const text = eventText(event)
  if (text === t('chat.timeline.empty')) return event?.summary || text
  const chars = [...text]
  return chars.length > 160 ? chars.slice(-160).join('') : text
}

function retryError(event) {
  const context = eventContext(event)
  return context.error || context.message || eventSummary(event)
}

function eventAttachments(event) {
  const context = eventContext(event)
  const payload = eventPayload(event)
  const items = payload.attachment_items || context.attachment_items || payload.attachments || context.attachments || []
  return Array.isArray(items) ? items.filter((item) => item && typeof item === 'object' && item.id) : []
}

function eventAttachmentUrl(event, attachment) {
  const sessionId = props.sessionId || event?.session_id
  if (!sessionId || !attachment?.id) return ''
  return props.attachmentUrl
    ? props.attachmentUrl(attachment, sessionId)
    : defaultAttachmentUrl(attachment, sessionId)
}

function previewKey(attachment) {
  return String(attachment?.id || attachment?.path || '')
}

function previewSrc(attachment, event) {
  const key = previewKey(attachment)
  if (!key) return ''
  if (Object.prototype.hasOwnProperty.call(previewUrls, key)) return previewUrls[key]
  const existing = eventAttachmentUrl(event, attachment)
  if (existing) {
    previewUrls[key] = existing
    return existing
  }
  previewUrls[key] = ''
  const sessionId = props.sessionId || event?.session_id
  loadAttachmentPreview(attachment, sessionId).then((url) => {
    previewUrls[key] = url || ''
  }).catch(() => {
    previewUrls[key] = ''
  })
  return ''
}

function desktopAttachmentKind(event) {
  return event?.event_type === 'attachment' ? 'chat' : props.attachmentKind
}

async function previewEventAttachment(event, attachment) {
  if (!isImageAttachment(attachment)) return
  const url = previewSrc(attachment, event) || await loadAttachmentPreview(attachment, props.sessionId || event?.session_id)
  if (!url) return
  attachmentPreview.value = { url, source: attachmentImageSource(attachment, props.sessionId || event?.session_id) }
  attachmentPreviewVisible.value = true
  emit('preview-attachment', { event, attachment, url })
}

async function openEventAttachment(event, attachment, clickEvent) {
  if (isImageAttachment(attachment)) {
    await previewEventAttachment(event, attachment)
    return
  }
  if (!isDesktopApp()) return
  clickEvent?.preventDefault()
  try {
    await openDesktopAttachment(
      desktopAttachmentKind(event),
      props.sessionId || event?.session_id,
      attachment.id
    )
  } catch (error) {
    ElMessage.error(invokeErrorMessage(error))
  }
}

function eventUsage(event) {
  const context = eventContext(event)
  const payload = eventPayload(event)
  return payload.usage || context.usage || null
}

function usageRows(usage, prefix = '') {
  if (!usage || typeof usage !== 'object') return []
  return Object.entries(usage).flatMap(([key, value]) => {
    if (key === 'attribution') return []
    const path = prefix ? `${prefix}.${key}` : key
    if (value === null || value === undefined) return []
    if (Array.isArray(value)) return value.flatMap((item, index) => usageRows({ [index]: item }, path))
    if (typeof value === 'object') return usageRows(value, path)
    return [{ key: path, value: typeof value === 'number' && Number.isInteger(value) ? value : String(value) }]
  })
}

function numericUsage(usage, ...keys) {
  for (const key of keys) {
    const value = Number(usage?.[key])
    if (Number.isFinite(value) && value > 0) return value
  }
  return 0
}

function mergeUsage(target, source) {
  for (const [key, value] of Object.entries(source || {})) {
    if (key === 'attribution') continue
    if (typeof value === 'number' && Number.isFinite(value)) target[key] = (Number(target[key]) || 0) + value
    else if (value && typeof value === 'object' && !Array.isArray(value)) {
      if (!target[key] || typeof target[key] !== 'object') target[key] = {}
      mergeUsage(target[key], value)
    } else if (target[key] === undefined) target[key] = value
  }
}

function totalTokenUsage(usage) {
  const explicit = numericUsage(usage, 'total_tokens')
  if (explicit) return explicit
  return numericUsage(usage, 'input_tokens', 'prompt_tokens')
    + numericUsage(usage, 'output_tokens', 'completion_tokens')
    + numericUsage(usage, 'cached_input_tokens', 'cache_read_input_tokens')
    + numericUsage(usage, 'cache_creation_input_tokens')
    + numericUsage(usage, 'estimated_tokens')
}

function formatTokenUsage(value) {
  const number = Number(value)
  if (!Number.isFinite(number) || number <= 0) return '0 tokens'
  const unit = number >= 1_000_000 ? { divisor: 1_000_000, suffix: 'm' }
    : number >= 1_000 ? { divisor: 1_000, suffix: 'k' }
      : null
  if (!unit) return `${Math.round(number)} tokens`
  const scaled = number / unit.divisor
  return `${(scaled >= 10 ? scaled.toFixed(0) : scaled.toFixed(1)).replace(/\.0$/, '')}${unit.suffix}`
}

function compactionTrigger(event) {
  return eventContext(event).trigger === 'provider_context_limit'
    ? '服务商拒绝了超出上下文限制的请求'
    : '预计输入达到上下文预算的压缩阈值'
}

function turnEvents(turn) {
  return (turn?.items || []).flatMap((item) => item.kind === 'user' ? [item.event] : item.events)
}

function turnTimelineEvents(turn) {
  return (turn?.items || []).flatMap((item) => item.kind === 'timeline' ? item.events : [])
}

function turnLastEvent(turn) {
  const events = turnEvents(turn)
  return events[events.length - 1] || null
}

function turnTask(turn) {
  return (props.messageTasks || []).find((task) => task.turn_id === turn?.turnId) || null
}

function turnStatus(turn) {
  const task = turnTask(turn)
  const events = turnTimelineEvents(turn)
  if (task?.status === 'failed' || events.some((event) => event.event_type === 'task_failed')) return 'failed'
  if (task?.status === 'processing' || task?.status === 'pending') return 'running'
  if (task?.status === 'cancelled' || events.some((event) => event.event_type === 'model_reply_cancelled')) return 'cancelled'
  return 'completed'
}

function turnStatusSymbol(turn) {
  const status = turnStatus(turn)
  if (status === 'running') return '↻'
  if (status === 'completed') return '✓'
  return '×'
}

function countsTowardTokenBudget(event) {
  return !['model_retry', 'task_failed', 'auto_compaction'].includes(event?.event_type)
}

function turnUsage(turn) {
  const events = (turnTimelineEvents(turn)).filter(countsTowardTokenBudget)
  const usageEvents = events
    .map((event) => eventUsage(event))
    .filter((usage) => usage && typeof usage === 'object' && usageRows(usage).length)
  if (usageEvents.length) {
    const usage = {}
    for (const source of usageEvents) mergeUsage(usage, source)
    return usage
  }
  const estimated = events.reduce((total, event) => {
    const context = eventContext(event)
    const stored = Number(context.estimated_tokens)
    if (Number.isFinite(stored) && stored > 0) return total + stored
    return total + [...eventText(event)].length * 2
  }, 0)
  return { estimated_tokens: estimated, estimated: true }
}

async function copyModelReply(event) {
  const text = modelReplyText(event)
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
    } else {
      const textarea = document.createElement('textarea')
      textarea.value = text
      textarea.style.position = 'fixed'
      textarea.style.opacity = '0'
      document.body.appendChild(textarea)
      textarea.select()
      if (!document.execCommand('copy')) throw new Error('浏览器拒绝复制操作')
      textarea.remove()
    }
    ElMessage.success(t('chat.copiedReply'))
  } catch (err) {
    ElMessage.error(t('common.copyFailed', { reason: err.message || err }))
  }
}

function openRawMessage(event) {
  rawMessageTitle.value = eventLabel(event)
  rawMessageContent.value = modelReplyText(event)
  rawMessageDialogVisible.value = true
  copyRawLabel.value = t('common.copy')
}

async function copyRawContent() {
  try {
    await navigator.clipboard.writeText(rawMessageContent.value)
    copyRawLabel.value = t('common.copied')
  } catch (err) {
    ElMessage.error(t('common.copyFailed', { reason: err.message || err }))
  }
}

function handleRawDialogKeydown(event) {
  if (!(event.metaKey || event.ctrlKey) || String(event.key).toLowerCase() !== 'a') return
  event.preventDefault()
  const pre = rawContentPre.value
  if (!pre) return
  const range = document.createRange()
  range.selectNodeContents(pre)
  const selection = window.getSelection()
  selection.removeAllRanges()
  selection.addRange(range)
}

function deleteTurn(turn) {
  emit('delete-turn', turn)
}

function eventDetail(event) {
  if (event?.context) return JSON.stringify(event.context, null, 2)
  return t('chat.timeline.detailPending')
}

function eventTextValue(event) {
  return eventText(event) === t('chat.timeline.empty') ? '' : eventText(event)
}

function eventValueText(value) {
  if (value == null) return t('chat.timeline.noResult')
  if (typeof value === 'string') return value
  return JSON.stringify(value, null, 2)
}

function reasoningText(event) {
  const payload = eventPayload(event)
  const value = payload.reasoning
    ?? payload.reasoning_content
    ?? payload.thinking
    ?? payload.text
  if (Array.isArray(value)) return value.join('')
  return typeof value === 'string' ? value : eventTextValue(event)
}

function modelReplyText(event) {
  const payload = eventPayload(event)
  const value = payload.response ?? payload.text ?? payload.content
  if (Array.isArray(value)) return value.join('')
  return typeof value === 'string' ? value : eventTextValue(event)
}

function toolArguments(event) {
  const context = eventContext(event)
  return context.arguments ?? context.args ?? context.input ?? {}
}

function toolResult(event) {
  const context = eventContext(event)
  return context.result ?? context.output ?? null
}
</script>

<template>
<section class="conversation-timeline pi-conversation-timeline" @click="rememberMessageEventPosition">
  <article v-for="turn in transcript.turns" :key="turn.turnId" class="conversation-turn pi-turn">
    <template v-for="(part, partIndex) in projectedParts.get(turn.turnId)" :key="`${turn.turnId}:${partIndex}`">
      <div v-if="part.prompt" :data-event-id="part.prompt.id" class="pi-user-row">
        <div class="pi-user-message"><div v-if="eventTextValue(part.prompt)" class="pi-user-text">{{ eventTextValue(part.prompt) }}</div>
          <div v-if="attachmentsOf(part.prompt).length" class="pi-user-attachments">
            <template v-for="attachment in attachmentsOf(part.prompt)" :key="attachment.id">
              <button v-if="isImageAttachment(attachment)" type="button" class="user-attachment" @click="previewEventAttachment(part.prompt, attachment)"><img v-if="previewSrc(attachment, part.prompt)" :src="previewSrc(attachment, part.prompt)" :alt="attachment.file_name" loading="lazy" /><span v-else class="user-attachment-placeholder">{{ attachment.file_name || '图片' }}</span></button>
              <a v-else class="pi-file-chip" :href="previewSrc(attachment, part.prompt)" :title="attachment.file_name" @click="openEventAttachment(part.prompt, attachment, $event)"><el-icon><Paperclip /></el-icon>{{ attachment.file_name }}</a>
            </template>
          </div>
        </div>
      </div>
      <div v-if="part.projection.process.length || part.projection.output.length" class="pi-assistant-turn" :data-turn-id="turn.turnId">
        <div class="pi-turn-content"><template v-for="segment in ['process', 'output']" :key="segment">
          <section v-if="segment === 'process' && part.projection.process.length" class="pi-turn-process" :class="{ 'is-open': transcriptUi.isTurnOpen(turnProcessId(turn.turnId, partIndex)) }">
            <button type="button" class="pi-process-header" :aria-expanded="transcriptUi.isTurnOpen(turnProcessId(turn.turnId, partIndex))" @click="transcriptUi.toggleTurn(turnProcessId(turn.turnId, partIndex), $event)">
              <el-icon class="pi-icon"><MagicStick /></el-icon><span class="pi-process-label">{{ turnTask(turn)?.status === 'processing' || turnTask(turn)?.status === 'pending' ? '正在执行' : '执行过程' }}</span><i v-if="turnTask(turn)?.status === 'processing' || turnTask(turn)?.status === 'pending'" class="pi-live-marker" aria-hidden="true" /><template v-if="part.projection.process.filter(event => event.event_type === 'tool_call').length"><span class="pi-process-separator" aria-hidden="true">·</span><span class="pi-process-count">{{ part.projection.process.filter(event => event.event_type === 'tool_call').length }} 个工具调用</span></template>
            </button>
            <div v-if="transcriptUi.isTurnOpen(turnProcessId(turn.turnId, partIndex))" class="pi-process-body">
              <template v-for="(group, groupIndex) in part.projection.groups" :key="`${turn.turnId}:${partIndex}:${groupIndex}`">
                <TranscriptEventRow v-for="event in group.events" :key="event.id" :event="event" :ui="transcriptUi" :live="event.status === 'running'" :progress="group.kind === 'progress'" />
              </template>
            </div>
          </section>
          <template v-else-if="segment === 'output'">
            <TranscriptEventRow v-for="event in part.projection.output" :key="event.id" :event="event" :ui="transcriptUi" :live="event.status === 'running'" />
          </template>
        </template></div>
      </div>
    </template>
    <div v-if="turn.events.length" class="pi-turn-actions">
      <el-dropdown trigger="click" placement="bottom-end" @command="command => command === 'delete-turn' && deleteTurn(turn)">
        <el-button text size="small" :icon="MoreFilled" aria-label="本轮操作" title="本轮操作" />
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="delete-turn">删除整轮对话</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
  </article>
  <article v-for="turn in conversationTurns" :key="`legacy-${turn.turnId}`" v-if="false" class="conversation-turn">
    <template v-for="(item, itemIndex) in turn.items" :key="item.kind === 'user' ? item.event.id : `timeline-${itemIndex}`">
    <div v-if="item.kind === 'user'" :data-event-id="item.event.id" class="user-event-row">
      <div class="user-message">
        <div v-if="eventTextValue(item.event)" class="user-message-text">{{ eventTextValue(item.event) }}</div>
        <div v-if="eventAttachments(item.event).length" class="user-event-attachments">
          <template v-for="attachment in eventAttachments(item.event)" :key="attachment.id">
            <button
                v-if="isImageAttachment(attachment)"
                type="button"
                class="user-attachment"
                @click="previewEventAttachment(item.event, attachment)"
            >
              <img
                  v-if="previewSrc(attachment, item.event)"
                  :src="previewSrc(attachment, item.event)"
                  :alt="attachment.file_name"
                  loading="lazy"
              />
              <span v-else class="user-attachment-placeholder">{{ attachment.file_name || '图片' }}</span>
            </button>
            <a
                v-else
                class="user-attachment user-attachment-link"
                :href="previewSrc(attachment, item.event)"
                target="_blank"
                rel="noopener noreferrer"
                :title="attachment.file_name"
                @click="openEventAttachment(item.event, attachment, $event)"
            >
              <span>{{ attachment.file_name }}</span>
            </a>
          </template>
        </div>
      </div>
      <time class="user-time">{{ formatEventTime(item.event.updated_at || item.event.created_at) }}</time>
    </div>

    <div v-else class="assistant-timeline">
      <div class="timeline-track">
        <div v-for="event in item.events" v-show="!dockRuntime || event.status !== 'running' || !['user_question', 'background_task'].includes(event.event_type)" :key="event.id" :data-event-id="event.id" class="timeline-event-row" :class="`event-kind-${event.event_type}`">

          <template v-if="event.event_type === 'user_question' || event.event_type === 'background_task'">
            <QuestionHistoryCard v-if="event.event_type === 'user_question'" :event="event" />
            <RuntimeEventCard v-else-if="event.event_type === 'background_task'" :event="event" />
          </template>

          <div v-else-if="event.event_type === 'runtime_delivery'" class="runtime-notice">
            <InfoFilled />
            <span>后台结果通知<span v-if="eventContext(event).title"> · {{ eventContext(event).title }}</span></span>
            <span v-if="eventContext(event).status" class="runtime-status" :data-state="eventContext(event).status">{{ runtimeStatus[eventContext(event).status] }}</span>
          </div>

          <details
              v-else-if="event.event_type === 'model_reasoning'"
              class="reasoning-event"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon reasoning" aria-hidden="true"><el-icon><MagicStick /></el-icon></span>
              <span class="activity-title">{{ eventSummary(event) }}</span>
              <span v-if="reasoningText(event)" class="activity-preview" dir="auto">{{ reasoningText(event) }}</span>
              <el-icon class="activity-caret" aria-hidden="true"><ArrowRight /></el-icon>
            </summary>
            <div class="reasoning-detail">{{ reasoningText(event) }}</div>
          </details>

          <details
              v-else-if="event.event_type === 'tool_call'"
              class="tool-event"
              :class="`status-${toolStatus(event)}`"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon tool" :class="`status-${toolStatus(event)}`" aria-hidden="true"><el-icon><Tools /></el-icon></span>
              <span class="activity-title">{{ eventSummary(event) }}</span>
              <el-icon v-if="toolStatus(event) === 'running'" class="is-loading activity-state" aria-hidden="true"><Loading /></el-icon>
              <el-icon v-else-if="toolStatus(event) === 'failed'" class="activity-state is-failed" aria-hidden="true"><WarningFilled /></el-icon>
              <el-icon class="activity-caret" aria-hidden="true"><ArrowRight /></el-icon>
            </summary>
            <div class="tool-event-detail">
              <div class="tool-value-pane">
                <strong>{{ t('chat.toolArgs') }}</strong>
                <pre>{{ eventValueText(toolArguments(event)) }}</pre>
              </div>
              <div class="tool-value-pane">
                <strong>{{ t('chat.toolResult') }}</strong>
                <pre>{{ eventValueText(toolResult(event)) }}</pre>
              </div>
            </div>
          </details>

          <details
              v-else-if="event.event_type === 'subagent'"
              class="subagent-event"
              :class="`status-${event.status}`"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon subagent" aria-hidden="true"><el-icon><ChatDotRound /></el-icon></span>
              <span>{{ eventSummary(event) }}</span>
            </summary>
            <div class="nested-timeline">
              <div
                  v-for="child in childEvents(event.id)"
                  :key="child.id"
                  :data-event-id="child.id"
                  class="timeline-event-row nested-event-row"
                  :class="`event-kind-${child.event_type}`"
              >
                <details
                    v-if="child.event_type === 'model_reasoning'"
                    class="reasoning-event"
                    :open="isMessageEventExpanded(child.id)"
                    @toggle="setMessageEventExpanded(child.id, $event.target.open, $event)"
                >
                  <summary>
                    <span class="timeline-icon reasoning" aria-hidden="true"><el-icon><MagicStick /></el-icon></span>
                    <span class="activity-title">{{ eventSummary(child) }}</span>
                    <span v-if="reasoningText(child)" class="activity-preview" dir="auto">{{ reasoningText(child) }}</span>
                    <el-icon class="activity-caret" aria-hidden="true"><ArrowRight /></el-icon>
                  </summary>
                  <div class="reasoning-detail">{{ reasoningText(child) }}</div>
                </details>
                <details
                    v-else-if="child.event_type === 'tool_call'"
                    class="tool-event"
                    :class="`status-${toolStatus(child)}`"
                    :open="isMessageEventExpanded(child.id)"
                    @toggle="setMessageEventExpanded(child.id, $event.target.open, $event)"
                >
                  <summary>
                    <span class="timeline-icon tool" :class="`status-${toolStatus(child)}`" aria-hidden="true"><el-icon><Tools /></el-icon></span>
                    <span class="activity-title">{{ eventSummary(child) }}</span>
                    <el-icon v-if="toolStatus(child) === 'running'" class="is-loading activity-state" aria-hidden="true"><Loading /></el-icon>
                    <el-icon v-else-if="toolStatus(child) === 'failed'" class="activity-state is-failed" aria-hidden="true"><WarningFilled /></el-icon>
                    <el-icon class="activity-caret" aria-hidden="true"><ArrowRight /></el-icon>
                  </summary>
                  <div class="tool-event-detail">
                    <div class="tool-value-pane">
                      <strong>{{ t('chat.toolArgs') }}</strong>
                      <pre>{{ eventValueText(toolArguments(child)) }}</pre>
                    </div>
                    <div class="tool-value-pane">
                      <strong>{{ t('chat.toolResult') }}</strong>
                      <pre>{{ eventValueText(toolResult(child)) }}</pre>
                    </div>
                  </div>
                </details>
                <details
                    v-else-if="child.event_type === 'model_retry'"
                    class="retry-event"
                    :open="isMessageEventExpanded(child.id)"
                    @toggle="setMessageEventExpanded(child.id, $event.target.open, $event)"
                >
                  <summary>
                    <span class="timeline-icon retry" aria-hidden="true"><el-icon><RefreshRight /></el-icon></span>
                    <span>{{ eventSummary(child) }}</span>
                  </summary>
                  <pre class="retry-error-detail">{{ retryError(child) }}</pre>
                </details>
                <div v-else-if="child.event_type === 'model_reply'" class="model-reply-event">
                  <div class="markdown-event-row">
                    <span class="markdown-timeline-marker" aria-hidden="true"><el-icon><ChatDotRound /></el-icon></span>
                    <div class="model-reply-body">
                      <MarkdownContent :session-id="sessionId" :content="modelReplyText(child)" />
                    </div>
                  </div>
                </div>
                <details
                    v-else
                    class="system-event"
                    :class="{ failed: child.status === 'failed', cancelled: child.status === 'cancelled' }"
                    :open="isMessageEventExpanded(child.id)"
                    @toggle="setMessageEventExpanded(child.id, $event.target.open, $event)"
                >
                  <summary>
                    <span class="timeline-icon system" aria-hidden="true"><el-icon><WarningFilled /></el-icon></span>
                    <span>{{ eventSummary(child) }}</span>
                  </summary>
                  <pre class="event-detail-inline">{{ eventDetail(child) }}</pre>
                </details>
              </div>
            </div>
          </details>

          <details
              v-else-if="event.event_type === 'model_retry'"
              class="retry-event"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon retry" aria-hidden="true"><el-icon><RefreshRight /></el-icon></span>
              <span>{{ eventSummary(event) }}</span>
            </summary>
            <pre class="retry-error-detail">{{ retryError(event) }}</pre>
          </details>

          <details
              v-else-if="event.event_type === 'attachment'"
              class="attachment-delivery-event"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="attachment-delivery-marker"><el-icon><Paperclip /></el-icon></span>
              <span>{{ eventAttachments(event).map((item) => item.file_name).join('、') || t('chat.attachmentMessage') }}</span>
            </summary>
            <div class="attachment-delivery-list">
              <template v-for="attachment in eventAttachments(event)" :key="attachment.id">
                <button
                    v-if="isImageAttachment(attachment)"
                    type="button"
                    class="attachment-delivery-item"
                    @click="previewEventAttachment(event, attachment)"
                >
                  <img
                      v-if="previewSrc(attachment, event)"
                      :src="previewSrc(attachment, event)"
                      :alt="attachment.file_name"
                      loading="lazy"
                  />
                  <span v-else class="user-attachment-placeholder">{{ attachment.file_name || '图片' }}</span>
                </button>
                <a
                    v-else
                    class="attachment-delivery-item attachment-delivery-link"
                    :href="previewSrc(attachment, event)"
                    target="_blank"
                    rel="noopener noreferrer"
                    :title="attachment.file_name"
                    @click="openEventAttachment(event, attachment, $event)"
                >
                  <span>{{ attachment.file_name }}</span>
                </a>
              </template>
            </div>
          </details>

          <details
              v-else-if="event.event_type === 'auto_compaction'"
              class="compaction-event"
              :class="`status-${event.status}`"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon compaction" aria-hidden="true">
                <el-icon v-if="event.status === 'running'" class="is-loading"><Loading /></el-icon>
                <el-icon v-else-if="event.status === 'failed'"><WarningFilled /></el-icon>
                <el-icon v-else><Collection /></el-icon>
              </span>
              <span role="status">{{ event.summary }}</span>
              <span v-if="event.status === 'completed'" class="compaction-budget">
                预计输入 {{ formatTokenUsage(eventContext(event).estimated_tokens_before) }} → {{ formatTokenUsage(eventContext(event).estimated_tokens_after) }}
              </span>
            </summary>
            <div class="compaction-detail">
              <div class="compaction-trigger">触发原因：{{ compactionTrigger(event) }}</div>
              <div v-if="eventContext(event).detail" class="compaction-error">{{ eventContext(event).detail }}</div>
              <MarkdownContent v-if="event.status === 'completed'" :session-id="sessionId" :content="eventContext(event).summary" />
            </div>
          </details>

          <div v-else-if="isSystemDeliveryEvent(event)" class="system-delivery-event" :class="[`system-delivery-${systemDeliveryType(event)}`, { failed: event.status === 'failed' || systemDeliveryFailed(event) }]">
            <div class="system-delivery-marker" aria-hidden="true"><el-icon><InfoFilled /></el-icon></div>
            <div class="system-delivery-content">
              <div class="system-delivery-label">{{ systemDeliveryLabel(event) }}</div>
              <div class="system-delivery-body">{{ systemDeliveryText(event) }}</div>
            </div>
          </div>

          <div v-else-if="event.event_type === 'model_reply'" class="model-reply-event">
            <div class="markdown-event-row">
              <span class="markdown-timeline-marker" aria-hidden="true"><el-icon><ChatDotRound /></el-icon></span>
              <div class="model-reply-body">
                <MarkdownContent :session-id="sessionId" :content="modelReplyText(event)" />
                <div class="model-reply-actions">
                  <span class="model-reply-action-right">
                    <el-button link size="small" @click="openRawMessage(event)">{{ t('chat.raw') }}</el-button>
                    <el-button link size="small" @click="copyModelReply(event)">{{ t('common.copy') }}</el-button>
                  </span>
                </div>
              </div>
            </div>
          </div>

          <div v-else-if="event.event_type === 'task_failed'" class="task-failure" role="alert">
            <span class="timeline-icon system" aria-hidden="true"><el-icon><WarningFilled /></el-icon></span>
            <div class="task-failure-body">
              <strong>{{ event.summary }}</strong>
              <div v-if="eventContext(event).error" class="task-failure-reason">{{ eventContext(event).error }}</div>
            </div>
          </div>

          <details
              v-else
              class="system-event"
              :class="{ failed: event.status === 'failed', cancelled: event.status === 'cancelled' }"
              :open="isMessageEventExpanded(event.id)"
              @toggle="setMessageEventExpanded(event.id, $event.target.open, $event)"
          >
            <summary>
              <span class="timeline-icon system" aria-hidden="true"><el-icon><WarningFilled /></el-icon></span>
              <span>{{ eventSummary(event) }}</span>
            </summary>
            <pre class="event-detail-inline">{{ eventDetail(event) }}</pre>
          </details>
          <time class="event-time">{{ formatEventTime(event.updated_at || event.created_at) }}</time>
        </div>
      </div>
    </div>
    </template>
    <div v-if="turnTimelineEvents(turn).length" class="turn-actions">
      <span class="turn-action-left">
        <span class="reply-status-mark" :class="`status-${turnStatus(turn)}`">{{ turnStatusSymbol(turn) }}</span>
        <time>{{ formatEventTime(turnLastEvent(turn)?.updated_at || turnLastEvent(turn)?.created_at) }}</time>
        <el-popover
            placement="top"
            width="360"
            trigger="hover"
            popper-class="usage-popover"
        >
          <template #reference>
            <span class="usage-pill">{{ formatTokenUsage(totalTokenUsage(turnUsage(turn))) }}</span>
          </template>
          <div class="usage-detail">
            <div class="usage-detail-title">Token usage{{ turnUsage(turn)?.estimated ? t('chat.timeline.estimated') : '' }}</div>
            <div v-for="row in usageRows(turnUsage(turn))" :key="row.key" class="usage-detail-row">
              <span>{{ row.key }}</span>
              <strong>{{ row.value }}</strong>
            </div>
          </div>
        </el-popover>
      </span>
      <el-button link size="small" type="danger" @click="deleteTurn(turn)">{{ t('common.delete') }}</el-button>
    </div>
  </article>
</section>
    <ImagePreview v-if="attachmentPreviewVisible && attachmentPreview" :image="attachmentPreview" @close="attachmentPreviewVisible=false" />
    <el-dialog v-model="rawMessageDialogVisible" width="720px" append-to-body @keydown="handleRawDialogKeydown" :lock-scroll="false">
      <template #header>
        <div class="raw-dialog-header">
          <span class="raw-dialog-title">{{ rawMessageTitle }}</span>
          <span class="raw-dialog-hint">{{ t('chat.selectAllHint', { selectShortcut: 'Command/Ctrl+A', copyShortcut: 'Command/Ctrl+C' }) }}</span>
        </div>
      </template>
      <pre ref="rawContentPre" class="raw-message-view" tabindex="0">{{ rawMessageContent }}</pre>
      <template #footer>
        <el-button @click="copyRawContent">{{ copyRawLabel }}</el-button>
        <el-button @click="rawMessageDialogVisible = false">{{ t('common.cancel') }}</el-button>
      </template>
    </el-dialog>
</template>

<style scoped>
.pi-transcript-turn { display: flex; flex-direction: column; gap: 14px; }
.pi-turn { gap: 15px; }
.pi-assistant-turn { min-width: 0; padding: 0 9px; }
.pi-turn-content { display: grid; gap: 13px; min-width: 0; }
.pi-user-row { display: flex; flex-direction: column; align-items: flex-end; gap: 4px; padding: 0 9px; }
.pi-user-row > time { color: var(--el-text-color-placeholder); font-size: 11px; }
.pi-user-message { width: fit-content; max-width: min(82%, 760px); min-width: 36px; padding: 10px 14px; border: 1px solid color-mix(in srgb, var(--jb-accent) 28%, var(--jb-border)); border-radius: 14px 14px 4px 14px; background: color-mix(in srgb, var(--jb-accent) 9%, var(--jb-panel)); color: var(--jb-text); overflow-wrap: anywhere; }
.pi-user-text { white-space: pre-wrap; line-height: 1.65; }
:deep(.pi-stopped) { display: flex; align-items: center; gap: 6px; color: var(--jb-muted); font-size: 11px; line-height: 1.5; }
:deep(.pi-stopped > span) { inline-size: 7px; block-size: 7px; border: 1px solid currentColor; border-radius: 1px; }
:deep(.pi-reply-actions) { display: flex; justify-content: flex-end; gap: 8px; margin-top: 6px; padding-top: 0; }
:deep(.pi-reply-actions .el-button) { height: 23px; margin: 0; color: var(--jb-muted); }
:deep(.pi-reply-actions .el-button:hover) { color: var(--jb-text); background: transparent; }
.pi-user-attachments { display: flex; flex-wrap: wrap; gap: 7px; margin-top: 8px; }
.pi-file-chip { display: inline-flex; align-items: center; gap: 5px; max-width: 240px; padding: 5px 8px; border: 1px solid var(--el-border-color-lighter); border-radius: 7px; color: var(--el-text-color-regular); font-size: 12px; text-decoration: none; }
.pi-file-chip > :last-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pi-answer { min-width: 0; color: var(--el-text-color-primary); line-height: 1.7; }
.pi-progress { padding: 5px 9px; border-inline-start: 2px solid var(--el-border-color); color: var(--el-text-color-secondary); font-size: 12px; }
.pi-progress :deep(.markdown-body) { font-size: 12px; }
.pi-turn-process { min-width: 0; }
.pi-process-header, :deep(.pi-row) { display: flex; align-items: center; gap: 4px; width: 100%; min-width: 0; min-height: 24px; padding: 2px 4px; border: 0; border-radius: 4px; background: transparent; color: var(--jb-muted); text-align: left; cursor: pointer; }
.pi-process-header { min-height: 24px; padding: 2px 0; border: 0; border-radius: 4px; }
:deep(.pi-row) { width: calc(100% + 8px); margin-inline: -4px; }
.pi-process-header .pi-icon { color: var(--jb-muted); }
.pi-process-header[aria-expanded='true'], .pi-process-header:hover { background: transparent; color: var(--el-text-color-primary); }
:deep(.pi-row:hover) { background: transparent; color: var(--el-text-color-primary); }
.pi-process-header:focus-visible, :deep(.pi-row:focus-visible) { outline: 2px solid color-mix(in srgb, var(--jb-accent) 48%, transparent); outline-offset: 1px; }
.pi-process-header > .pi-process-label, :deep(.pi-row-label) { flex: 0 0 auto; min-width: 0; color: var(--el-text-color-regular); font-size: 12px; font-weight: 500; white-space: nowrap; }
:deep(.pi-row:hover .pi-row-label) { color: var(--el-text-color-primary); }
.pi-process-count, :deep(.pi-summary) { flex: 1 1 0%; min-width: 0; max-width: 100%; overflow: hidden; color: var(--jb-muted); font-size: 11px; font-weight: 400; line-height: 1.45; text-overflow: ellipsis; white-space: nowrap; }
.pi-process-count { flex: 0 0 auto; }
.pi-process-separator { flex: 0 0 auto; color: var(--jb-muted); }
.pi-live-marker { flex: 0 0 6px; width: 6px; height: 6px; border-radius: 50%; background: var(--chat-running); }
.pi-process-header .pi-icon, :deep(.pi-icon) { flex: 0 0 auto; color: var(--jb-muted); }
.pi-process-body {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  align-content: start;
  gap: 6px;
  max-height: 320px;
  overflow-x: hidden;
  overflow-y: auto;
  margin: 4px 0 5px;
  padding-inline: 12px 6px;
}
:deep(.pi-disclosure) { min-width: 0; }
:deep(.pi-disclosure-body) { position: relative; margin: 4px 0 6px 24px; padding: 4px 0 8px 12px; border-inline-start: 0; }
:deep(.event-kind-tool_call > .pi-disclosure > .pi-disclosure-body) { margin-inline-start: 12px; padding-inline-start: 0; border-inline-start: 0; }
:deep(.pi-collapse-rail) { position: absolute; top: 0; bottom: 0; left: -16px; width: 12px; padding: 0; border: 0; background: transparent; cursor: pointer; }
:deep(.pi-collapse-rail::before) { position: absolute; top: 0; bottom: 0; left: 6px; width: 1px; background: transparent; content: ''; }
:deep(.pi-collapse-rail:hover::before), :deep(.pi-collapse-rail:focus-visible::before) { background: color-mix(in srgb, var(--jb-muted) 55%, transparent); }
.pi-event { min-width: 0; }
:deep(.pi-row-label) { color: var(--el-text-color-regular); }
:deep(.pi-live-label::after) { display: inline-block; width: 5px; height: 5px; margin-inline-start: 6px; border-radius: 50%; background: var(--el-color-primary); content: ''; animation: pi-pulse 1.2s ease-in-out infinite; }
@keyframes pi-pulse { 50% { opacity: .35; } }
:deep(.pi-event-status-running:not(.event-kind-model_reasoning) > .pi-disclosure > .pi-row .pi-icon) { color: var(--chat-running); }
:deep(.pi-event-status-failed > .pi-disclosure > .pi-row .pi-icon) { color: var(--chat-failed); }
:deep(.pi-event-status-cancelled > .pi-disclosure > .pi-row .pi-icon) { color: var(--jb-muted); }
:deep(.pi-event-status-completed:not(.event-kind-model_reasoning) > .pi-disclosure > .pi-row .pi-icon) { color: var(--jb-muted); }
:deep(.event-kind-model_reasoning > .pi-disclosure > .pi-row .pi-icon) { color: var(--jb-muted); }
:deep(.pi-event-status-failed > .pi-disclosure > .pi-row-state) { color: var(--chat-failed); }
@media (prefers-reduced-motion: no-preference) {
  .pi-live-marker { animation: pi-pulse 1.2s ease-in-out infinite; }
  .pi-process-header, :deep(.pi-row) { transition: color .15s ease, background-color .15s ease; }
  .pi-process-body, :deep(.pi-disclosure-body) { animation: process-reveal .2s ease-out both; }
  .pi-user-row { animation: message-arrive .24s ease-out both; }
  @keyframes process-reveal { from { opacity: 0; transform: translateY(-3px); } to { opacity: 1; transform: translateY(0); } }
  @keyframes message-arrive { from { opacity: 0; transform: translateY(5px); } to { opacity: 1; transform: translateY(0); } }
}
@media (prefers-reduced-motion: reduce) { :deep(.pi-live-label::after), .pi-live-marker { animation: none; } }
:deep(.pi-summary) { flex: 1 1 0%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
:deep(.pi-thinking-excerpt) { max-width: 100%; display: block; margin: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; line-height: inherit; }
:deep(.pi-row-state) { display: inline-flex; align-items: center; flex: 0 0 auto; gap: 3px; margin-inline-start: auto; color: var(--jb-muted); font-size: 11px; }
:deep(.pi-error), :deep(.pi-output-error) { color: var(--el-color-danger); }
:deep(.pi-tool-blocks) { display: grid; gap: 6px; }
:deep(.pi-tool-block) { min-width: 0; overflow: hidden; border: 1px solid color-mix(in srgb, var(--jb-muted) 22%, transparent); border-radius: 5px; background: var(--jb-panel); }
:deep(.event-tool-run .pi-tool-blocks) { gap: 8px; }
:deep(.event-tool-run .pi-tool-block) { overflow: visible; border: 0; border-radius: 0; background: transparent; }
:deep(.event-tool-run .pi-tool-block > header) { padding: 0 2px 3px; border: 0; background: transparent; }
:deep(.event-tool-run .pi-tool-block > pre) { max-height: 260px; padding: 0; background: transparent; color: color-mix(in srgb, var(--jb-text) 88%, var(--jb-muted)); font: 12px/1.55 ui-monospace, SFMono-Regular, Menlo, monospace; }
:deep(.event-tool-run .pi-tool-block > .pi-output-error) { color: var(--el-color-danger); background: transparent; }
:deep(.pi-tool-block > header), :deep(.pi-raw-tool > summary) { padding: 5px 8px; border-bottom: 1px solid color-mix(in srgb, var(--jb-muted) 18%, transparent); color: var(--jb-muted); font-size: 11px; }
:deep(.pi-tool-block > pre), :deep(.pi-raw-tool .pi-tool-block pre) { max-height: 340px; overflow: auto; margin: 0; padding: 7px 9px; background: color-mix(in srgb, var(--jb-text) 4%, var(--jb-panel)); color: var(--jb-text); font: 12px/1.55 ui-monospace, SFMono-Regular, Menlo, monospace; white-space: pre-wrap; overflow-wrap: anywhere; }
:deep(.pi-output-command) { color: var(--jb-text) !important; background: color-mix(in srgb, var(--jb-text) 4%, var(--jb-panel)); }
:deep(.pi-output-file) { max-height: 440px !important; }
:deep(.pi-tool-block > .pi-output-error) { background: var(--el-color-danger-light-9); }
:deep(.pi-diff pre) { max-height: 340px; overflow: auto; margin: 0; padding: 8px 10px; font: 12px/1.55 ui-monospace, SFMono-Regular, Menlo, monospace; white-space: pre-wrap; overflow-wrap: anywhere; }
:deep(.pi-removed) { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
:deep(.pi-added) { color: var(--el-color-success-dark-2); background: var(--el-color-success-light-9); }
:deep(.pi-raw-tool) { margin-top: 8px; border-top: 1px solid var(--el-border-color-lighter); }
:deep(.pi-raw-tool > summary) { padding: 7px 2px; cursor: pointer; color: var(--jb-muted); font-size: 11px; }
:deep(.pi-note) { margin: 5px 2px; color: var(--el-text-color-secondary); font-size: 12px; white-space: pre-wrap; overflow-wrap: anywhere; }
:deep(.pi-action) { padding: 0; border: 0; background: none; color: var(--el-color-primary); cursor: pointer; }
:deep(.pi-thinking) { color: color-mix(in srgb, var(--jb-text) 76%, var(--jb-muted)); }
:deep(.pi-thinking .markdown-body) { color: color-mix(in srgb, var(--jb-text) 76%, var(--jb-muted)); }
.pi-turn-actions { display: flex; justify-content: flex-end; margin-top: 2px; padding-inline: 9px; }
@media (max-width: 520px) { .pi-user-message { max-width: 96%; } :deep(.pi-row) { gap: 4px; padding-inline: 4px; } .pi-process-count { font-size: 10px; } }
.runtime-card {
  display: grid;
  gap: 12px;
  min-width: 0;
  padding: 14px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 10px;
  background: var(--jb-panel);
  color: var(--jb-text);
}
.runtime-card--question { border-inline-start: 3px solid var(--el-color-primary); }
.runtime-header, .runtime-notice { display: flex; align-items: center; gap: 10px; min-width: 0; }
.runtime-icon {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  flex: 0 0 auto;
  border-radius: 9px;
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.runtime-icon svg { width: 17px; height: 17px; }
.runtime-heading { display: grid; gap: 2px; min-width: 0; }
.runtime-heading small, .runtime-meta, .runtime-answer small { color: var(--el-text-color-secondary); }
.runtime-title, .runtime-notice span { overflow-wrap: anywhere; }
.runtime-title { font-size: 14px; color: var(--el-text-color-primary); }
.runtime-status, .runtime-receipt {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}
.runtime-status {
  flex: 0 0 auto;
  margin-inline-start: auto;
  padding: 3px 8px;
  border-radius: 999px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color);
}
.runtime-status[data-state='waiting'], .runtime-status[data-state='running'] {
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}
.runtime-status[data-state='completed'], .runtime-status[data-state='answered'], .runtime-receipt { color: var(--el-color-success-dark-2); }
.runtime-status[data-state='completed'], .runtime-status[data-state='answered'] { background: var(--el-color-success-light-9); }
.runtime-status[data-state='failed'] { color: var(--el-color-danger-dark-2); background: var(--el-color-danger-light-9); }
.runtime-status svg, .runtime-receipt svg, .runtime-notice svg { width: 13px; height: 13px; flex: 0 0 auto; }
.runtime-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; min-width: 0; }
.runtime-actions :deep(.el-button) { margin: 0; max-width: 100%; min-height: 26px; height: auto; }
.runtime-actions :deep(.el-button > span) { white-space: normal; overflow-wrap: anywhere; min-width: 0; }
.runtime-actions .runtime-secondary { margin-inline-start: auto; }
.runtime-footer { padding-top: 9px; border-top: 1px solid var(--el-border-color-lighter); }
.runtime-text, .runtime-output { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.runtime-answer, .runtime-result { border-radius: 7px; background: var(--el-fill-color-light); }
.runtime-answer { display: grid; gap: 4px; padding: 9px 11px; }
.runtime-result summary { padding: 8px 10px; cursor: pointer; font-size: 12px; }
.runtime-output { max-height: 300px; overflow: auto; padding: 9px 10px; border-top: 1px solid var(--el-border-color-lighter); font-size: 12px; }
.runtime-id { max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--el-text-color-secondary); font-size: 11px; }
.runtime-notice { padding: 5px 0; color: var(--el-text-color-secondary); font-size: 12px; }
.conversation-timeline {
  display: flex;
  flex-direction: column;
  gap: 28px;
  box-sizing: border-box;
  width: 100%;
  min-height: 100%;
  min-width: 0;
  max-width: 100%;
  padding: 4px 8px 24px;
  color: var(--jb-text);
}
.conversation-turn {
  display: flex;
  flex-direction: column;
  gap: 18px;
  box-sizing: border-box;
  width: 100%;
  max-width: 100%;
  min-width: 0;
}
.user-event-row {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  margin-bottom: 2px;
}
.user-message {
  box-sizing: border-box;
  width: max-content;
  max-width: min(86%, 580px);
  border-radius: 14px 14px 4px 14px;
  background: color-mix(in srgb, var(--jb-text) 8%, transparent);
  padding: 10px 14px;
  color: var(--jb-text);
  font-size: 14px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.user-message-text {
  max-width: 100%;
  min-width: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.user-time {
  display: block;
  margin: 3px 2px 0;
  color: var(--jb-muted);
  font-size: 11px;
  line-height: 1.3;
}
.assistant-timeline { box-sizing: border-box; width: 100%; min-width: 0; }
.timeline-track { display: grid; gap: 5px; min-width: 0; }
.timeline-event-row {
  position: relative;
  max-width: 100%;
  min-width: 0;
  padding: 0 0 4px 24px;
  color: var(--jb-text);
}
.timeline-event-row:is(.event-kind-model_reply, .event-kind-model_reasoning, .event-kind-tool_call) { padding-inline-start: 0; }
.event-kind-model_reply .markdown-timeline-marker { display: none; }
.timeline-append-event {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  width: 100%;
  margin: 10px 0;
}
.timeline-append-event .user-message {
  max-width: 86%;
}
.timeline-append-event .event-time {
  margin-right: 2px;
  text-align: right;
}

.conversation-turn,
.assistant-timeline,
.timeline-track,
.timeline-event-row,
.reasoning-event,
.tool-event,
.retry-event,
.system-event,
.model-reply-event {
  max-width: 100%;
  min-width: 0;
}
.reasoning-event,
.tool-event,
.retry-event,
.system-event,
.subagent-event {
  position: static;
}
.reasoning-event,
.tool-event {
  margin: 0;
  border: 0;
  background: transparent;
}
.reasoning-event summary,
.tool-event summary,
.retry-event summary,
.system-event summary,
.subagent-event summary,
.attachment-delivery-event summary,
.system-delivery-label {
  display: flex;
  min-width: 0;
  min-height: 18px;
  align-items: center;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
  color: var(--jb-muted);
  font-size: 13px;
  line-height: 18px;
}
.reasoning-event summary,
.tool-event summary,
.retry-event summary,
.system-event summary,
.subagent-event summary,
.attachment-delivery-event summary {
  cursor: pointer;
}
.reasoning-event summary::-webkit-details-marker,
.tool-event summary::-webkit-details-marker,
.retry-event summary::-webkit-details-marker,
.system-event summary::-webkit-details-marker,
.subagent-event summary::-webkit-details-marker { display: none; }
.reasoning-event summary > span:last-child,
.tool-event summary > span:last-child,
.retry-event summary > span:last-child,
.system-event summary > span:last-child,
.subagent-event summary > span:last-child,
.attachment-delivery-event summary > span:last-child {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  line-height: 18px;
}
.timeline-icon,
.markdown-timeline-marker,
.system-delivery-marker,
.attachment-delivery-marker {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 1;
  display: inline-flex;
  width: 18px;
  height: 18px;
  flex: 0 0 18px;
  align-items: center;
  justify-content: center;
  margin: 0;
  border-radius: 50%;
  background: var(--jb-panel);
  color: var(--jb-text);
  box-shadow: 0 0 0 1px var(--soft-border);
}
.timeline-icon .el-icon,
.markdown-timeline-marker .el-icon,
.system-delivery-marker .el-icon,
.attachment-delivery-marker .el-icon {
  font-size: 12px;
  color: inherit;
}
.timeline-icon.reasoning { color: var(--jb-text); }
.timeline-icon.tool { color: var(--jb-text); }
.timeline-icon.subagent { color: var(--jb-accent); }
.timeline-icon.retry,
.timeline-icon.system,
.system-delivery-marker { color: #d29922; }
.markdown-timeline-marker { color: var(--jb-accent); }
.attachment-delivery-marker { color: var(--jb-accent); }
.timeline-icon.tool.status-completed { color: #16a34a; }
.timeline-icon.tool.status-failed { color: #dc2626; }
.timeline-icon.tool.status-running { color: #d97706; }
.timeline-icon.tool.status-cancelled { color: var(--jb-muted); }
.reasoning-detail {
  max-width: 100%;
  max-height: 220px;
  overflow: auto;
  overflow-x: hidden;
  margin: 7px 0 4px;
  border-left: 2px solid var(--soft-fill);
  padding: 8px 12px;
  color: var(--jb-text);
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
  user-select: text;
  -webkit-user-select: text;
}
.tool-event > summary, .reasoning-event > summary {
  width: fit-content;
  max-width: 100%;
  box-sizing: border-box;
  min-height: 25px;
  padding: 3px 6px;
  border-radius: 5px;
}
:is(.tool-event, .reasoning-event) > summary .timeline-icon {
  position: static;
  width: 15px;
  height: 15px;
  flex: 0 0 15px;
  box-shadow: none;
  background: transparent;
}
.activity-title, .activity-preview { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.activity-title { color: var(--jb-text); }
.activity-preview { opacity: .8; font-size: 12px; }
.reasoning-event[open] .activity-preview { display: none; }
.activity-caret, .activity-state { flex: none; }
.activity-state.is-failed { color: var(--el-color-danger); }
:is(.tool-event, .reasoning-event)[open] > summary .activity-caret { transform: rotate(90deg); }
:is(.tool-event, .reasoning-event) > summary:hover,
:is(.tool-event, .reasoning-event) > summary:focus-visible { background: var(--el-fill-color-light); color: var(--jb-text); }
.tool-event.status-running summary { color: var(--jb-muted); }
.tool-event.status-completed summary { color: var(--jb-muted); }
.tool-event.status-failed summary { color: #dc2626; }
.tool-event.status-cancelled summary { color: var(--jb-muted); }
.tool-event-detail {
  display: grid;
  grid-template-columns: 1fr;
  gap: 12px;
  margin: 8px 0 6px;
  padding-left: 1px;
}
.subagent-event > summary {
  list-style: none;
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
}

.nested-timeline {
  margin: 6px 0 2px 10px;
  border-left: 1px dashed var(--soft-border);
  padding-left: 12px;
}
.nested-event-row {
  margin-left: 0;
}
.nested-timeline .timeline-icon,
.nested-timeline .markdown-timeline-marker {
  left: 0;
}
.tool-value-pane { min-width: 0; overflow: hidden; }
.tool-value-pane strong {
  display: block;
  margin-bottom: 6px;
  color: var(--jb-muted);
  font-size: 12px;
  font-weight: 600;
}
.tool-value-pane pre {
  max-width: 100%;
  min-width: 0;
  max-height: 180px;
  overflow: auto;
  margin: 0;
  background: transparent;
  padding: 0 0 0 10px;
  color: var(--jb-muted);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
  font: 12px/1.55 Consolas, monospace;
  user-select: text;
  -webkit-user-select: text;
}
.retry-event,
.task-failure { display: flex; align-items: flex-start; gap: 6px; color: var(--el-color-danger); }
.task-failure-body { min-width: 0; }
.task-failure-reason { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 12em; overflow-y: auto; }
.compaction-event summary {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 2px 8px;
  min-height: 18px;
  cursor: pointer;
  list-style: none;
  color: var(--jb-text);
  font-size: 13px;
  line-height: 18px;
}
.compaction-event summary::-webkit-details-marker { display: none; }
.compaction-event summary::after { content: '›'; color: var(--jb-muted); }
.compaction-event[open] summary::after { transform: rotate(90deg); }
.timeline-icon.compaction, .compaction-event.status-running summary { color: var(--jb-accent); }
.compaction-event.status-failed summary, .compaction-event.status-failed .timeline-icon { color: var(--el-color-danger); }
.compaction-event.status-cancelled summary, .compaction-budget, .compaction-trigger { color: var(--jb-muted); }
.compaction-budget, .compaction-trigger { font-size: 12px; }
.compaction-detail { margin: 6px 0 2px; padding: 4px 10px; border-left: 2px solid var(--soft-border); }
.compaction-trigger { margin-bottom: 5px; }
.compaction-error { white-space: pre-wrap; overflow-wrap: anywhere; }
.system-event { margin: 0; padding: 0; color: #d29922; }
.retry-event summary { color: #b45309; }
.retry-error-detail,
.event-detail-inline {
  max-width: 100%;
  max-height: 220px;
  overflow: auto;
  margin: 4px 0 0;
  border: 0;
  border-left: 2px solid currentColor;
  background: transparent;
  padding: 8px 10px;
  color: #7c2d12;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
  font: 12px/1.6 Consolas, monospace;
  user-select: text;
  -webkit-user-select: text;
}
.system-event.failed,
.system-event.failed summary { color: #f85149; }
.system-event.cancelled,
.system-event.cancelled summary { color: #b45309; }
.markdown-event-row {
  display: block;
  min-width: 0;
  max-width: 100%;
  margin: 0;
}
.attachment-delivery-event {
 display: block;
 min-width: 0;
 margin: 0;
 color: var(--jb-accent);
}
.attachment-delivery-event summary {
  cursor: pointer;
}
.attachment-delivery-event summary::-webkit-details-marker { display: none; }
.attachment-delivery-list {
 display: flex;
 flex-wrap: wrap;
 gap: 6px;
 margin: 7px 0 4px 28px;
}
.attachment-delivery-item {
 display: flex;
 width: 112px;
 height: 84px;
 align-items: center;
 justify-content: center;
 overflow: hidden;
 border: 1px solid color-mix(in srgb, var(--jb-accent) 28%, var(--soft-border));
 border-radius: 6px;
 padding: 0;
 color: #0369a1;
 background: color-mix(in srgb, var(--jb-accent) 10%, var(--jb-panel));
 cursor: pointer;
}
.attachment-delivery-link {
 text-decoration: none;
 padding: 8px;
 text-align: center;
}
.attachment-delivery-link span {
 overflow: hidden;
 display: -webkit-box;
 -webkit-box-orient: vertical;
 -webkit-line-clamp: 3;
 word-break: break-all;
}
.attachment-delivery-item img { display: block; width: 100%; height: 100%; object-fit: cover; }
.system-delivery-event {
  box-sizing: border-box;
  width: 100%;
  min-width: 0;
  margin: 0;
  color: var(--jb-text);
}
.system-delivery-content {
  min-width: 0;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.system-delivery-label {
  margin-bottom: 6px;
  font-weight: 600;
  white-space: normal;
}
.system-delivery-body {
  min-width: 0;
  color: var(--jb-text);
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.system-delivery-event.failed .system-delivery-label {
  color: #f85149;
}
.model-reply-event {
  min-width: 0;
}
.model-reply-body { min-width: 0; max-width: 100%; color: var(--jb-text); font-size: 14px; line-height: 1.65; }
.model-reply-body .markdown-body { margin: 0; }
.model-reply-body .markdown-body > :first-child { margin-top: 0; }
.markdown-event-row { min-height: 18px; }

.model-reply-actions { display: flex; justify-content: flex-start; margin-top: 5px; }
.model-reply-action-right { display: inline-flex; gap: 4px; }
.event-time {
  display: block;
  margin: 4px 0 0;
  color: var(--jb-muted);
  font-size: 11px;
  line-height: 1.3;
}
.message-event-detail pre { max-height: 60vh; overflow: auto; white-space: pre-wrap; word-break: break-word; }

.user-event-attachments {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.user-attachment {
  display: block;
  max-width: 180px;
  overflow: hidden;
  border: 1px solid var(--soft-border);
  border-radius: 6px;
  background: var(--jb-panel);
  padding: 3px;
  color: var(--jb-muted);
  cursor: pointer;
  font-size: 10px;
  text-align: left;
}
.user-attachment-placeholder {
  display: flex;
  min-width: 72px;
  min-height: 48px;
  align-items: center;
  justify-content: center;
  padding: 8px;
  color: var(--jb-muted);
  font-size: 10px;
}
.user-attachment img {
  display: block;
  width: auto;
  max-width: 100%;
  height: auto;
  max-height: 220px;
  object-fit: contain;
  border-radius: 4px;
}
.user-attachment span {
  display: block;
  overflow: hidden;
  padding: 5px;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.user-attachment-link {
  color: var(--jb-accent);
  text-decoration: none;
}
.user-attachment-link:hover {
  text-decoration: underline;
}
.turn-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  box-sizing: border-box;
  width: 100%;
  margin-top: 8px;
  border-top: 1px solid var(--soft-border);
  padding: 8px 0 0;
}
.turn-action-left {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  color: var(--jb-muted);
  font-size: 11px;
}
.reply-status-mark {
  display: inline-flex;
  width: 16px;
  height: 16px;
  align-items: center;
  justify-content: center;
  flex: 0 0 auto;
  border-radius: 50%;
  background: var(--jb-muted);
  color: var(--jb-panel);
  font-size: 10px;
  font-weight: 700;
}
.reply-status-mark.status-completed { background: #22c55e; }
.reply-status-mark.status-running { background: #3b82f6; animation: reply-status-spin 1s linear infinite; }
@keyframes reply-status-spin { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }
.reply-status-mark.status-failed { background: #ef4444; }
.reply-status-mark.status-cancelled { background: #f59e0b; }
.usage-pill {
  display: inline-flex;
  align-items: center;
  border: 1px solid var(--soft-border);
  border-radius: 999px;
  background: color-mix(in srgb, var(--jb-accent) 12%, var(--jb-panel));
  padding: 1px 7px;
  color: var(--jb-accent);
  font-size: 11px;
  line-height: 1.5;
  white-space: nowrap;
}
.usage-detail { display: grid; gap: 6px; }
.usage-detail-title { color: var(--jb-text); font-size: 12px; font-weight: 700; }
.usage-detail-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) max-content;
  align-items: start;
  gap: 12px;
  color: var(--jb-muted);
  font-family: "JetBrains Mono", Consolas, monospace;
  font-size: 12px;
  line-height: 1.45;
}
.usage-detail-row span { min-width: 0; overflow-wrap: anywhere; word-break: break-word; }
.usage-detail-row strong { justify-self: end; color: var(--jb-text); text-align: right; white-space: nowrap; }
.reasoning-detail, .tool-value-pane pre, .event-detail-inline { user-select: text; -webkit-user-select: text; cursor: text; }

:deep(.usage-popover) { padding: 12px 14px; }
.raw-message-view {
  height: 460px;
  min-height: 0;
  max-height: 60vh;
  border: 1px solid var(--soft-border);
  border-radius: 8px;
  background: var(--jb-input);
  padding: 12px;
  overflow-y: auto;
  overflow-x: hidden;
  white-space: pre-wrap;
  word-break: break-word;
}

.raw-dialog-header {
  display: grid;
  gap: 2px;
}

.raw-dialog-title {
  font-size: 16px;
  font-weight: 700;
  color: var(--jb-text);
}

.raw-dialog-hint {
  font-size: 12px;
  color: var(--jb-muted);
}
</style>
