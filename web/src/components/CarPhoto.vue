<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { samples, catalogModels } from '../api/vehicle'
import DriveIcon from './DriveIcon.vue'
import { publicFileUrl } from '../api/file'
const props = defineProps<{ model: string, card?: boolean, imageId?: string }>()
const tile = computed(() => catalogModels.indexOf(props.model.trim().replace(/\s+/g, ' ')))
const index = computed(() => samples[props.model.trim().replace(/\s+/g, ' ')]?.[0])
const failed = ref(false)
const uploaded = computed(() => props.imageId && !failed.value ? publicFileUrl(props.imageId) : '')
watch(() => props.imageId, () => { failed.value = false })
</script>
<template>
  <component :is="card ? 'button' : 'div'" class="photo" :class="{ missing: index == null && tile < 0 && !uploaded, catalog: tile >= 0 && !uploaded, uploaded }"
    :aria-label="card ? '查看' + model + '详情' : model" :role="card ? undefined : 'img'"
    :style="tile >= 0 ? { '--x': (tile % 4) * 100 / 3 + '%', '--y': Math.floor(tile / 4) * 25 + '%' } : { '--x': (index % 2) * 100 + '%', '--y': Math.floor(index / 2) * 50 + '%' }">
    <img v-if="uploaded" :src="uploaded" :alt="model" loading="lazy" @error="failed = true">
    <span v-else-if="index == null && tile < 0" class="placeholder"><img src="../assets/car.svg" alt="">{{ model }}</span>
    <span v-if="card" class="badge"><DriveIcon name="check" />可租</span>
  </component>
</template>
<style scoped>
.photo.catalog::before { aspect-ratio:1.91; top:50%; transform:translateY(-50%); background:url('../assets/catalog.png') var(--x) var(--y)/400% 510% no-repeat }
.photo.catalog { background:#c7d7e6 }

.placeholder { display:grid; justify-items:center; gap:6px; font-weight:600 }
.placeholder img { width:70px; opacity:.7 }
.missing:before { background: none; }
.uploaded:before { display: none; }
.uploaded img { width: 100%; height: 100%; position: absolute; inset: 0; object-fit: contain; }
.missing { display: grid; place-items: center; }
</style>
