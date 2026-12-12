<script setup>
import { computed, useId } from 'vue'
const props = defineProps({ open: Boolean, disabled: Boolean, label: String })
const emit = defineEmits(['toggle'])
const id = useId()
const expanded = computed(() => props.open && !props.disabled)
</script>

<template>
  <div class="pi-disclosure" :class="{ 'is-open': expanded }">
    <button type="button" class="pi-row" :aria-expanded="disabled ? undefined : expanded" :aria-controls="disabled ? undefined : id" :aria-label="label" :disabled="disabled" @click="emit('toggle', $event)">
      <slot name="head" />
    </button>
    <div v-if="!disabled" v-show="expanded" :id="id" class="pi-disclosure-body">
      <button v-if="expanded" type="button" class="pi-collapse-rail" :aria-label="label ? `收起：${label}` : '收起详情'" @click="emit('toggle', $event)" />
      <slot v-if="expanded" />
    </div>
  </div>
</template>
