<script setup lang="ts">
defineProps<{
  mode: string, busy: boolean, photoBusy: boolean, photoError: string,
  previews: { id: string, url: string }[],
}>()
const emit = defineEmits<{ pick: [event: Event], remove: [id: string] }>()
const mileageKm = defineModel<number | undefined>('mileageKm')
const energyLevel = defineModel<string>('energyLevel', { default: '' })
const reason = defineModel<string>('reason')
const maintenance = defineModel<boolean>('maintenance', { default: false })
</script>

<template>
  <label>里程表读数（km）
    <input v-model.number="mileageKm" type="number" min="0" :disabled="busy" required />
  </label>
  <label v-if="mode !== 'SWAP'">油量 / 电量读数
    <input v-model="energyLevel" type="text" maxlength="4" placeholder="如 65%" :disabled="busy" />
  </label>
  <label v-if="mode === 'RETURN'">验车结果
    <select v-model="maintenance"><option :value="false">正常，可重新出租</option><option :value="true">异常，转入维保</option></select>
  </label>
  <label>车况说明
    <textarea v-model="reason" rows="3" maxlength="500" :disabled="busy" required />
  </label>
  <label>车况照片（{{ mode === 'SWAP' ? '必填' : '可选' }}，PNG / JPEG，不超过 5 MiB）
    <input type="file" accept="image/jpeg,image/png" multiple :disabled="busy || photoBusy" @change="emit('pick', $event)" />
  </label>
  <div v-if="previews.length" class="thumbs">
    <span v-for="p in previews" :key="p.id" class="thumb">
      <img :src="p.url" alt="交接凭证" />
      <button type="button" aria-label="删除照片" @click="emit('remove', p.id)">×</button>
    </span>
  </div>
  <p v-if="photoError" role="alert" class="error">{{ photoError }}</p>
</template>

<style scoped>
.thumbs { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.thumb { position: relative; display: inline-block; }
.thumb img { width: 72px; height: 72px; object-fit: cover; border-radius: 8px; }
.thumb button { position: absolute; top: -6px; right: -6px; width: 22px; height: 22px; padding: 0; border-radius: 50%; }
</style>
