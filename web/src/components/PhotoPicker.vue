<script setup lang="ts">
defineProps<{ count: number, uploading: boolean, disabled: boolean }>()
const emit = defineEmits<{ pick: [event: Event] }>()
</script>

<template>
  <span class="picker">
    <span class="choose" :class="{ inactive: disabled || uploading }">
      {{ count ? '继续添加' : '选择照片' }}
      <input type="file" accept="image/jpeg,image/png" multiple :disabled="disabled || uploading"
        @change="emit('pick', $event)">
    </span>
    <span role="status" :class="{ success: count > 0 }">
      <template v-if="count">已上传 {{ count }} 张</template>
      <template v-if="uploading">{{ count ? ' · ' : '' }}上传中…</template>
      <template v-else-if="!count">尚未上传</template>
    </span>
  </span>
</template>

<style scoped>
.picker { display:flex; align-items:center; gap:12px; flex-wrap:wrap; padding:6px 8px;
  border:1px solid #dbe3ed; border-radius:9px; color:var(--muted); background:white; font-size:13px }
.choose { position:relative; overflow:hidden; border-radius:6px; padding:6px 12px;
  background:var(--soft); color:#075ecc; font-weight:600 }
.choose:focus-within { outline:2px solid var(--blue); outline-offset:2px }
.choose input { position:absolute; inset:0; width:100%; height:100%; min-height:0; margin:0; padding:0; opacity:0; cursor:pointer }
.choose.inactive { opacity:.55 }
.success { color:#087444; font-weight:600 }
</style>
