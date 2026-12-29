<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { samples } from '../api/vehicle'
import DriveIcon from './DriveIcon.vue'
import { publicFileUrl } from '../api/file'
const props = defineProps<{ model: string, card?: boolean, imageId?: string }>()
const index = computed(() => samples[props.model]?.[0])
const failed = ref(false)
const uploaded = computed(() => props.imageId && !failed.value ? publicFileUrl(props.imageId) : '')
watch(() => props.imageId, () => { failed.value = false })
</script>
<template>
  <component :is="card ? 'button' : 'div'" class="photo" :class="{ missing: index == null && !uploaded, uploaded }"
    :aria-label="card ? '查看' + model + '详情' : model" :role="card ? undefined : 'img'"
    :style="{ '--x': (index % 2) * 100 + '%', '--y': Math.floor(index / 2) * 50 + '%' }">
    <img v-if="uploaded" :src="uploaded" :alt="model" loading="lazy" @error="failed = true">
    <span v-else-if="index == null">{{ model }}</span>
    <span v-if="card" class="badge"><DriveIcon name="check" />可租</span>
  </component>
</template>
<style scoped>
.missing:before { background: none; }
.uploaded:before { display: none; }
.uploaded img { width: 100%; height: 100%; position: absolute; inset: 0; object-fit: contain; }
.missing { display: grid; place-items: center; }
</style>
