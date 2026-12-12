<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowDown, ArrowUp, Delete, EditPen, Plus } from '@element-plus/icons-vue'
import { api } from '../../bridge/jcefBridge'

const visible = defineModel({ type: Boolean, default: false })
const entries = ref([])
const pendingAction = ref('')
const busy = computed(() => pendingAction.value !== '')
const picking = computed(() => ['add', 'edit'].includes(pendingAction.value))
const errorText = ref('')

async function update(action = 'list', payload = {}) {
  if (busy.value) return
  pendingAction.value = action
  errorText.value = ''
  try {
    const next = await api(`promptFiles.${action}`, payload)
    if (next != null) entries.value = next
  } catch (error) {
    errorText.value = error.message || String(error)
    if (action !== 'list') ElMessage.error(errorText.value)
  } finally {
    pendingAction.value = ''
  }
}
watch(visible, open => { if (open) void update() })
</script>

<template>
  <el-dialog v-model="visible" title="提示词附件" width="min(640px, 94vw)" :close-on-press-escape="!picking">
    <p class="prompt-files-hint">仅作用于当前项目，按列表顺序附加启用的文件。不存在的文件会跳过。</p>
    <el-alert v-if="errorText" :title="errorText" type="error" :closable="false" />
    <ol v-loading="pendingAction === 'list' && !entries.length" class="prompt-files-list" :aria-busy="busy">
      <li v-for="(file, index) in entries" :key="file.id">
        <span class="prompt-file-index">{{ index + 1 }}</span>
        <div class="prompt-file-info">
          <strong>{{ file.label }}</strong>
          <span v-if="!file.exists" class="prompt-file-missing">文件不存在</span>
          <code :title="file.path">{{ file.path }}</code>
        </div>
        <div class="prompt-file-actions">
          <el-switch :model-value="file.enabled" :disabled="busy" :aria-label="`启用 ${file.label}`"
            @change="enabled => update('toggle', { id: file.id, enabled })" />
          <el-tooltip content="上移" placement="top"><el-button :icon="ArrowUp" text size="small" aria-label="上移" :disabled="busy || index === 0" @click="update('move', { id: file.id, direction: 'up' })" /></el-tooltip>
          <el-tooltip content="下移" placement="top"><el-button :icon="ArrowDown" text size="small" aria-label="下移" :disabled="busy || index === entries.length - 1" @click="update('move', { id: file.id, direction: 'down' })" /></el-tooltip>
          <template v-if="!file.builtIn">
            <el-tooltip content="更换文件" placement="top"><el-button :icon="EditPen" text size="small" aria-label="更换文件" :disabled="busy" @click="update('edit', { id: file.id })" /></el-tooltip>
            <el-tooltip content="删除附件" placement="top"><el-button :icon="Delete" text size="small" aria-label="删除附件" :disabled="busy" @click="update('remove', { id: file.id })" /></el-tooltip>
          </template>
        </div>
      </li>
    </ol>
    <template #footer>
      <el-button v-if="errorText" :disabled="busy" @click="update()">重试</el-button>
      <el-button :icon="Plus" type="primary" :disabled="busy || !entries.length" @click="update('add')">添加文件</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.prompt-files-hint { margin: 0 0 16px; color: var(--el-text-color-secondary); line-height: 1.55; }
.prompt-files-list { display: grid; gap: 10px; padding: 0; margin: 14px 0 0; list-style: none; max-height: 55vh; overflow: auto; }
.prompt-files-list li { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; padding: 10px 12px; border: 1px solid var(--el-border-color-light); border-radius: 8px; }
.prompt-file-index { display: grid; place-items: center; width: 24px; height: 24px; border-radius: 6px; background: var(--el-fill-color); }
.prompt-file-info { flex: 1 1 160px; min-width: 0; }
.prompt-file-info code { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--el-text-color-secondary); }
.prompt-file-missing { margin-inline-start: 8px; color: var(--el-color-warning-dark-2); font-size: 12px; }
.prompt-file-actions { display: flex; align-items: center; gap: 4px; }
.prompt-file-actions :deep(.el-button) { margin-left: 0; padding-inline: 5px; }
</style>
