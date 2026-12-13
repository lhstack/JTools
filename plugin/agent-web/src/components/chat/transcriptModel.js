export const contextOf = (event) => event?.context ?? {}
const payloadOf = (event) => contextOf(event).message ?? contextOf(event)
export const valueText = (value) => value == null ? '' : typeof value === 'string' ? value : JSON.stringify(value, null, 2)
const text = (...values) => values.find((value) => typeof value === 'string') ?? ''
const textParts = (value) => Array.isArray(value) ? value.join('') : value
export function messageText(event) {
  const p = payloadOf(event)
  return text(textParts(p.response ?? p.content ?? p.text), event?.summary)
}
export function thinkingText(event) {
  const p = payloadOf(event)
  return text(textParts(p.reasoning ?? p.reasoning_content ?? p.thinking ?? p.text), event?.summary)
}
export function attachmentsOf(event) {
  const c = contextOf(event), p = payloadOf(event)
  const items = p.attachment_items ?? c.attachment_items ?? p.attachments ?? c.attachments
  return Array.isArray(items) ? items.filter((item) => item?.id) : []
}
export const isPrompt = (event) => ['user_message', 'append_message'].includes(event.event_type)
export const isQuestionReply = (event) => isPrompt(event) && (contextOf(event).question_id || Array.isArray(contextOf(event).question_answers))
const isReply = (event) => event.event_type === 'model_reply'
export const isVisibleReply = (event) => isReply(event) && Boolean(messageText(event).trim())
const activityTypes = new Set(['model_reasoning', 'tool_call', 'subagent', 'auto_compaction'])
const backgroundStatusLabels = { completed: '已完成', failed: '失败', cancelled: '已取消' }
export const isFinishedBackground = (event) => event.event_type === 'background_task' && Object.hasOwn(backgroundStatusLabels, event.status)
export const isActivity = (event) => activityTypes.has(event.event_type) || isFinishedBackground(event)
const isVisibleEvent = (event) => !isReply(event) || isVisibleReply(event)
const diagnosticTypes = new Set(['model_retry', 'task_failed'])

function numberedAttempts(error) {
  // 旧版客户端将每次失败拼成文本；HTTP 响应体本身也可能有换行。
  const markers = [...error.matchAll(/^第\s*(\d+)\s*次重试判定[，,]\s*异常[:：][ \t]*/gm)]
  return markers.map((marker, index) => ({
    attempt: Number(marker[1]),
    error: error.slice(marker.index + marker[0].length, markers[index + 1]?.index).trim(),
  }))
}

export function diagnosticPresentation(event) {
  if (!diagnosticTypes.has(event.event_type)) return null
  const context = contextOf(event)
  const retry = event.event_type === 'model_retry'
  const error = valueText(context.error || context.message || (!retry ? event.summary : '')).trim()
  const legacy = numberedAttempts(error)
  const recorded = (Array.isArray(context.recent_attempts) ? context.recent_attempts : [])
    .filter(item => Number.isSafeInteger(item?.attempt) && item.attempt > 0 && typeof item.error === 'string')
  const reportedCount = Math.max(Number(context.retry_count) || 0, Number(context.failed_attempt) || 0)
  const attempts = recorded.length ? recorded : legacy.length ? legacy : error ? [{ attempt: reportedCount || 1, error }] : []
  const total = Math.max(1, reportedCount, attempts.at(-1)?.attempt ?? 0)
  const latest = attempts.at(-1)?.error ?? ''
  const status = latest.match(/\b(?:model API returned|HTTP)\s+([45]\d{2})\b/i)?.[1]
  const errorCode = latest.match(/"code"\s*:\s*"([\w.-]{1,80})"/)?.[1]
    ?? latest.match(/"type"\s*:\s*"(?!error")([\w.-]{1,80})"/)?.[1]
  const reason = [status, errorCode].filter(Boolean).join(' ') || Array.from(latest.split(/\r?\n/, 1)[0]).slice(0, 100).join('')
  return {
    title: retry || legacy.length || status ? '模型请求失败' : '任务失败',
    reason,
    total,
    attempts: attempts.slice(-3),
  }
}

export function backgroundPresentation(event) {
  const { title, kind, result = {} } = contextOf(event)
  const blocks = []
  if (result.output) blocks.push({ label: result.truncated ? '任务输出 · 已截断' : '任务输出', body: result.output })
  if (result.interrupted) blocks.push({ label: '执行状态', body: '已中断' })
  if (result.error) blocks.push({ label: '错误', body: valueText(result.error), tone: 'error' })
  if (result.exit_code != null) blocks.push({ label: '退出码', body: String(result.exit_code) })
  for (const [stream, file] of Object.entries(result.files ?? {})) {
    if (file?.path) blocks.push({ label: `${stream} · 输出文件`, body: file.path })
  }
  return { title: title || event.summary || '后台任务', kind, status: backgroundStatusLabels[event.status], exitCode: result.exit_code, blocks }
}
const toolName = (event) => {
  const c = contextOf(event)
  return c.name || c.tool_name || event.summary?.replace(/\s+(running|completed|failed|cancelled)$/i, '') || 'Tool'
}
const shellNames = new Set(['bash', 'shell', 'exec', 'run_background'])
const readNames = new Set(['read', 'read_file', 'read_project_files', 'skills_view'])
const editNames = new Set(['edit', 'replace_project_text', 'apply_patch'])
const writeNames = new Set(['write', 'write_file', 'write_project_files'])
export function toolKind(event) {
  const name = toolName(event).toLowerCase()
  if (shellNames.has(name)) return 'run'
  if (readNames.has(name)) return 'read'
  if (editNames.has(name)) return 'edit'
  if (writeNames.has(name)) return 'write'
  if (/^(find|search|grep|glob)(_|$)/.test(name)) return 'search'
  return 'generic'
}
const values = (items) => Array.isArray(items) ? items : []
const filesFrom = (args) => values(args.files ?? args.edits ?? (args.path ? [args] : []))
const pathsOf = (files) => [...new Set(files.map((file) => file?.path).filter(Boolean))]
const pathSummary = (paths) => paths.length > 1 ? `${paths[0]} +${paths.length - 1}` : paths[0] ?? ''
const resourceNames = new Set(['view_image', 'view_audio', 'view_video', 'view_files'])
function toolSummary(name, kind, args, paths) {
  if (kind === 'run') return text(args.command, args.cmd, args.description)
  if (name === 'search_project_text') return [text(args.text), text(args.file_name_glob)].filter(Boolean).join(' · ')
  if (name === 'ask_user') return text(args.question)
  if (name === 'skills_view') return [text(args.name), text(args.scope), text(args.path)].filter(Boolean).join(' · ')
  if (name === 'skills_list') return text(args.scope)
  if (name === 'cli') return text(args.command)
  if (resourceNames.has(name)) return pathSummary(pathsOf(values(args.resources))) || pathSummary(paths)
  return pathSummary(paths) || text(args.query, args.pattern, args.url, args.title, args.task) || values(args.queries).join('、')
}
const block = (label, body, tone = '') => ({ label, body, tone })
function lineOutput(file) {
  if (!Array.isArray(file.lines)) return text(file.content, file.text)
  return file.lines.map((line) => typeof line === 'string' ? line : `${line.line ?? line.line_number ?? ''}\t${line.text ?? line.content ?? ''}`).join('\n')
}
function diffLines(value, sign) {
  return value ? value.split('\n').map((line) => `${sign} ${line}`).join('\n') : ''
}
export function toolPresentation(event) {
  const c = contextOf(event), name = toolName(event), kind = toolKind(event)
  const args = c.arguments ?? c.args ?? c.input ?? {}
  const result = c.result ?? c.output
  const data = result && typeof result === 'object' ? result : {}
  const requested = filesFrom(args), returned = filesFrom(data)
  const paths = pathsOf(requested.length ? requested : returned)
  const state = event.status === 'cancelled' || data.cancelled ? 'cancelled'
    : event.status === 'failed' || data.success === false || data.timed_out ? 'failed' : event.status
  const label = ({ run: name === 'run_background' ? '后台运行' : '运行', read: '读取', edit: '编辑', write: '写入', search: '搜索' })[kind] || (name === 'ask_user' ? '询问' : name)
  const summary = toolSummary(name, kind, args, paths)
  const blocks = []
  if (kind === 'run') {
    if (summary) blocks.push(block('命令', summary, 'command'))
    if (data.stdout) blocks.push(block('标准输出', valueText(data.stdout)))
    if (data.stderr) blocks.push(block('标准错误', valueText(data.stderr), 'error'))
    if (typeof result === 'string' && result !== c.error) blocks.push(block('输出', result))
    for (const [stream, file] of Object.entries(data.files ?? {})) {
      if (file?.path) blocks.push(block(`${stream} · 输出文件`, file.path))
    }
    if (data.task_id) blocks.push(block('后台任务', String(data.task_id)))
    if (data.summary) blocks.push(block('说明', valueText(data.summary)))
  } else if (kind === 'read') {
    for (const file of returned) blocks.push(block(`${file.path}${file.truncated ? ' · 已截断' : ''}`, lineOutput(file), 'file'))
    if (!returned.length && typeof result === 'string') blocks.push(block(paths[0] || '文件内容', result, 'file'))
  } else if (kind === 'edit') {
    if (typeof args.patch === 'string') blocks.push(block('请求补丁', args.patch, 'file'))
    for (const item of requested) {
      const before = text(item.old_text, item.oldText), after = text(item.new_text, item.newText)
      const count = returned.find((file) => file.path === item.path)?.replacements
      const heading = `${item.path}${Number.isInteger(count) ? ` · ${count} 处替换` : ' · 请求变更'}`
      if (before || after) blocks.push({ label: heading, removed: diffLines(before, '−'), added: diffLines(after, '+') })
    }
  } else if (kind === 'write') {
    for (const item of requested) {
      const saved = returned.find((file) => file.path === item.path)
      blocks.push(block(`${item.path} · ${saved ? (saved.created ? '已创建' : '已写入') : '请求内容'}`, text(item.content), 'file'))
    }
  } else if (typeof result === 'string' && result !== c.error) {
    blocks.push(block('输出', result))
  }
  const fallback = data.timed_out ? '执行超时' : state === 'cancelled' ? '执行已取消' : ''
  const error = valueText(c.error || data.error) || fallback
  if (error) blocks.push(block(state === 'cancelled' ? '取消' : '错误', error, 'error'))
  return { name, kind, label, summary, blocks, state, exitCode: data.exit_code, args, result }
}

export function projectTranscript(events) {
  const turns = new Map(), children = new Map()
  for (const event of [...events].sort((a, b) => Number(a.id) - Number(b.id))) {
    const map = event.parent_event_id ? children : turns
    const key = String(event.parent_event_id || event.turn_id)
    if (!map.has(key)) map.set(key, [])
    map.get(key).push(event)
  }
  const withoutDuplicate = (list) => list.some((e) => isReply(e) && e.event_id !== 'final')
    ? list.filter((e) => !isReply(e) || e.event_id !== 'final') : list
  for (const [key, list] of children) children.set(key, withoutDuplicate(list).filter(isVisibleEvent))
  return {
    children,
    turns: [...turns].map(([turnId, list]) => {
      const events = withoutDuplicate(list).filter(event => !isQuestionReply(event))
      const parts = []
      for (const event of events) {
        if (isPrompt(event)) parts.push({ prompt: event, events: [] })
        else {
          if (!parts.length) parts.push({ events: [] })
          parts.at(-1).events.push(event)
        }
      }
      return { turnId, events, parts }
    }).filter(turn => turn.parts.length),
  }
}

export function projectAssistant(events, dockRuntime = false) {
  const visible = events.filter(isVisibleEvent).filter((event) => !(dockRuntime && event.status === 'running' && ['user_question', 'background_task'].includes(event.event_type)))
  const lastReplyIndex = visible.reduce((last, event, index) => isReply(event) ? index : last, -1)
  const process = [], output = []
  visible.forEach((event, index) => {
    if (isActivity(event) || (isReply(event) && index !== lastReplyIndex)) process.push(event)
    else output.push(event)
  })
  const groups = []
  for (const event of process) {
    const run = event.event_type === 'tool_call' && toolKind(event) === 'run'
    const progress = isReply(event)
    const prior = groups.at(-1)
    if (!run && !progress && prior?.kind === 'activity') prior.events.push(event)
    else groups.push({ kind: run ? 'run' : progress ? 'progress' : 'activity', events: [event] })
  }
  return { groups, output, process }
}

export function groupSummary(events) {
  const labels = events.map((event) => {
    if (event.event_type === 'model_reasoning') return '思考'
    if (event.event_type === 'tool_call') return toolPresentation(event).label
    return { subagent: '委派', background_task: '后台任务', model_retry: '重试', auto_compaction: '压缩上下文' }[event.event_type]
  })
  const unique = [...new Set(labels.filter(Boolean))]
  return unique.slice(0, 3).join('、') + (unique.length > 3 ? '等' : '')
}
