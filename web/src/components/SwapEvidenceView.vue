<script setup lang="ts">
export interface SwapInspection { mileageKm: number; condition: string; photoIds: string[] }
export interface SwapEvidence { original: SwapInspection; replacement: SwapInspection }
defineProps<{ evidence: SwapEvidence; photos: Record<string, string> }>()
</script>

<template>
  <div class="inspections">
    <div v-for="[side, inspection] in [['原车', evidence.original], ['替代车', evidence.replacement]] as const" :key="side">
      <strong>{{ side }} · {{ inspection.mileageKm }} km</strong>
      <p>{{ inspection.condition }}</p>
      <div class="photos">
        <a v-for="id in inspection.photoIds.filter(id => !!photos[id])" :key="id" :href="photos[id]" target="_blank" rel="noopener">
          <img :src="photos[id]" :alt="side + '车况照片'">
        </a>
      </div>
    </div>
  </div>
</template>

<style scoped>
.inspections { display: grid; grid-template-columns: repeat(auto-fit, minmax(160px, 1fr)); gap: 12px; }
.photos { display: flex; gap: 8px; flex-wrap: wrap; }
.photos img { width: 72px; height: 72px; object-fit: cover; border-radius: 6px; }
</style>
