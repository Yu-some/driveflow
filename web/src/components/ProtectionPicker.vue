<script setup lang="ts">
import type { Plan } from '../api/pricing'
defineProps<{ plans: Plan[], modelValue: number | null }>()
const emit = defineEmits<{ 'update:modelValue': [number | null] }>()
</script>
<template>
  <fieldset class="protection">
    <legend>保障方案</legend>
    <label class="option" :class="{ on: !modelValue }">
      <input type="radio" :checked="!modelValue" @change="emit('update:modelValue', null)">
      <span><b>不投保</b><small>车损按门店验车结果与成交快照处理</small></span>
    </label>
    <label v-for="plan in plans" :key="plan.id" class="option" :class="{ on: modelValue === plan.id }">
      <input type="radio" :checked="modelValue === plan.id" @change="emit('update:modelValue', plan.id)">
      <span><b>{{ plan.name }}</b><small>¥{{ plan.dailyFee }} / 天 · 免赔 ¥{{ plan.deductible }}</small><small>{{ plan.terms }}</small></span>
    </label>
    <p v-if="!plans.length" class="note">当前没有可选保障方案，只能按不投保试算。</p>
    <p class="note">保障按每开始 24 小时计一天，续租段沿用原方案与单价单独计天，不参与长租折扣。</p>
  </fieldset>
</template>
<style scoped>
.protection { border: 0; padding: 0; margin: 14px 0 0; }
.protection legend { font-weight: 600; margin-bottom: 8px; }
.option { display: flex; align-items: flex-start; gap: 10px; padding: 10px 12px; border: 1px solid #dbe3ef;
  border-radius: 10px; margin-bottom: 8px; cursor: pointer; }
.option.on { border-color: #1f6feb; background: #f2f7ff; }
.option span { display: flex; flex-direction: column; gap: 2px; }
.option small { color: #6b7a90; font-weight: 400; }
</style>
