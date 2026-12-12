import assert from 'node:assert/strict'
import test from 'node:test'
import { toolPresentation } from '../src/components/chat/transcriptModel.js'

function toolRow(name, args, status = 'running', result) {
  const context = { name, arguments: args, ...(status === 'running' ? {} : { result }) }
  const event = { event_type: 'tool_call', status, context }
  // 历史记录从 JSON 恢复，和实时事件走同一展示函数。
  return toolPresentation(status === 'running' ? event : JSON.parse(JSON.stringify(event)))
}

test('project text search shows the search text and optional file glob', () => {
  const args = { text: 'message_stop', file_name_glob: '**/*.kt' }
  const live = toolRow('search_project_text', args)
  const history = toolRow('search_project_text', args, 'completed', '匹配：1 条')
  assert.equal(live.label, '搜索')
  assert.equal(live.summary, 'message_stop · **/*.kt')
  assert.equal(history.summary, live.summary)
  assert.equal(history.blocks[0].body, '匹配：1 条')
  assert.equal(toolRow('search_project_text', { text: 'message_stop' }).summary, 'message_stop')
})

test('ask_user shows the question without including options or changing raw details', () => {
  const args = { question: '要先检查哪个模块？\n可以跳过。', options: ['前端', '后端'] }
  const result = { status: 'waiting_for_user', question: args.question }
  const live = toolRow('ask_user', args)
  const history = toolRow('ask_user', args, 'completed', result)
  assert.equal(live.label, '询问')
  assert.equal(live.summary, args.question)
  assert.equal(history.summary, live.summary)
  assert.deepEqual(history.args, args)
  assert.deepEqual(history.result, result)
})

test('skills show the requested name, scope and optional file', () => {
  assert.equal(toolRow('skills_view', { name: 'demo', scope: 'project', path: 'notes.md' }).summary, 'demo · project · notes.md')
  assert.equal(toolRow('skills_view', { name: 'demo', scope: 'global' }).summary, 'demo · global')
  assert.equal(toolRow('skills_list', { scope: 'project' }).summary, 'project')
  assert.equal(toolRow('skills_list', {}).summary, '')
})

test('native resource readers show the first distinct path and additional count', () => {
  const resources = [{ path: 'first' }, { path: 'first' }, { path: 'second' }]
  for (const name of ['view_image', 'view_audio', 'view_video', 'view_files']) {
    assert.equal(toolRow(name, { resources }).summary, 'first +1', name)
  }
})

test('CLI shows only the command and unknown tools do not dump arguments into the summary', () => {
  const args = { command: 'skill.read', arguments: { name: 'demo' } }
  assert.equal(toolRow('cli', args).summary, 'skill.read')
  assert.equal(toolRow('custom_tool', { data: { text: 'only in raw details' } }).summary, '')
})

test('existing file, name search and shell previews are unchanged', () => {
  assert.equal(toolRow('find_project_files', { queries: ['Client', 'Parser'] }).summary, 'Client、Parser')
  assert.equal(toolRow('read_project_files', { files: [{ path: 'src/one.kt' }, { path: 'src/two.kt' }] }).summary, 'src/one.kt +1')
  const command = 'printf one\nprintf two'
  const shell = toolRow('bash', { command })
  assert.equal(shell.summary, command)
  assert.deepEqual(shell.blocks[0], { label: '命令', body: command, tone: 'command' })
})
