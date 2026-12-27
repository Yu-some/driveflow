<script setup lang="ts">
import { computed } from 'vue'
import { samples } from '../api/vehicle'
import DriveIcon from './DriveIcon.vue'
const props = defineProps<{ model: string, card?: boolean }>()
const index = computed(() => samples[props.model]?.[0])
</script>
<template>
  <component :is="card ? 'button' : 'div'" class="photo" :class="{ missing: index == null }"
    :aria-label="card ? '查看' + model + '详情' : model" :role="card ? undefined : 'img'"
    :style="{ '--x': (index % 2) * 100 + '%', '--y': Math.floor(index / 2) * 50 + '%' }">
    <span v-if="index == null">{{ model }}</span>
    <span v-if="card" class="badge"><DriveIcon name="check" />可租</span>
  </component>
</template>
<style scoped>
.missing:before { background: none; }
.missing { display: grid; place-items: center; }
</style>
