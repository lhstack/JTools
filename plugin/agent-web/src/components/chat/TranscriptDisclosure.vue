<script setup>
import { computed, useId } from 'vue'
const props = defineProps({ open: Boolean, disabled: Boolean, label: String })
const emit = defineEmits(['toggle'])
const id = useId()
const expanded = computed(() => props.open && !props.disabled)
</script>

<template>
  <div class="pi-disclosure" :class="{ 'is-open': expanded, 'has-action': $slots.action }">
    <button type="button" class="pi-row" :aria-expanded="disabled ? undefined : expanded" :aria-controls="disabled ? undefined : id" :aria-label="label" :disabled="disabled" @click="emit('toggle', $event)">
      <slot name="head" />
    </button>
    <slot name="action" />
    <div v-if="!disabled" v-show="expanded" :id="id" class="pi-disclosure-body">
      <button v-if="expanded" type="button" class="pi-collapse-rail" :aria-label="label ? `收起：${label}` : '收起详情'" @click="emit('toggle', $event)" />
      <slot v-if="expanded" />
    </div>
  </div>
</template>

<style scoped>
.has-action { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 0 8px; }
.has-action > .pi-disclosure-body { grid-column: 1 / -1; }
</style>
