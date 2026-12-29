<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ApiError } from '../api/client'
import { adminPromotions, saveCoupon, savePackage, type PromotionCatalog } from '../api/pricing'

const catalog = ref<PromotionCatalog>({ packages: [], coupons: [] })
const error = ref('')
const notice = ref('')
const busy = ref(false)
const packageForm = reactive({
  code: 'WEEK', name: '周租套餐', minDays: 7, discountRate: 0.98, stackOrder: 10, active: true,
})
const couponForm = reactive({
  code: 'NEW100', name: '新客立减 100 元', kind: 'AMOUNT' as 'AMOUNT' | 'RATE', value: 100,
  minSpend: 500, maxDiscount: null as number | string | null, stackOrder: 30, active: true,
  validFrom: null as string | null, validUntil: null as string | null,
})

async function load() {
  error.value = ''
  try { catalog.value = await adminPromotions() } catch { error.value = '优惠规则加载失败，请刷新重试。' }
}
onMounted(load)
const numberOrNull = (v: number | string | null) => v === null || v === '' ? null : Number(v)
const fold = (rate: number) => (Number(rate) * 10).toFixed(2).replace(/\.?0+$/, '')

async function submitPackage() {
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await savePackage({ ...packageForm, minDays: Number(packageForm.minDays),
      discountRate: Number(packageForm.discountRate), stackOrder: Number(packageForm.stackOrder) })
    notice.value = '套餐规则已保存。新报价按新规则计算，历史订单快照不变。'
    await load()
  } catch (e) { error.value = e instanceof ApiError ? e.message : '套餐规则保存失败。' }
  finally { busy.value = false }
}
async function submitCoupon() {
  busy.value = true; error.value = ''; notice.value = ''
  try {
    await saveCoupon({ ...couponForm, value: Number(couponForm.value), minSpend: Number(couponForm.minSpend),
      maxDiscount: numberOrNull(couponForm.maxDiscount), stackOrder: Number(couponForm.stackOrder),
      validFrom: couponForm.validFrom || null, validUntil: couponForm.validUntil || null })
    notice.value = '优惠券规则已保存；券的发放、资格与核销仍由 C/A 负责。'
    await load()
  } catch (e) { error.value = e instanceof ApiError ? e.message : '优惠券规则保存失败。' }
  finally { busy.value = false }
}
function editPackage(p: PromotionCatalog['packages'][number]) {
  Object.assign(packageForm, { code: p.code, name: p.name, minDays: p.minDays, discountRate: Number(p.discountRate),
    stackOrder: p.stackOrder, active: p.active })
}
function editCoupon(c: PromotionCatalog['coupons'][number]) {
  Object.assign(couponForm, { code: c.code, name: c.name, kind: c.kind, value: Number(c.value),
    minSpend: Number(c.minSpend), maxDiscount: c.maxDiscount ?? null, stackOrder: c.stackOrder, active: c.active,
    validFrom: c.validFrom ? String(c.validFrom).slice(0, 16) : null,
    validUntil: c.validUntil ? String(c.validUntil).slice(0, 16) : null })
}
</script>

<template>
  <section class="promo">
    <h3>套餐与优惠规则</h3>
    <p class="sub">叠加次序：长租档位折扣 → 套餐折扣（作用于长租折扣后的完整日租金）→ 优惠券抵扣（作用于折后租金与尾段小时费）。所有减免逐项写入报价 items 并参与报价指纹。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <div class="two">
      <div>
        <h4>套餐</h4>
        <table>
          <thead><tr><th>编码</th><th>名称</th><th>完整日门槛</th><th>折后租金再乘</th><th>次序</th><th>状态</th><th></th></tr></thead>
          <tbody>
            <tr v-for="p in catalog.packages" :key="p.code">
              <td>{{ p.code }}</td><td>{{ p.name }}</td><td>{{ p.minDays }} 天</td><td>{{ fold(Number(p.discountRate)) }} 折</td>
              <td>{{ p.stackOrder }}</td><td>{{ p.active ? '启用' : '停用' }}</td>
              <td><button type="button" class="soft" @click="editPackage(p)">编辑</button></td>
            </tr>
          </tbody>
        </table>
        <form class="cols" @submit.prevent="submitPackage">
          <label>编码<input v-model.trim="packageForm.code" required maxlength="24" pattern="[A-Z0-9_]{2,24}"></label>
          <label>名称<input v-model.trim="packageForm.name" required maxlength="60"></label>
          <label>完整日门槛<input v-model.number="packageForm.minDays" type="number" min="1" max="90" required></label>
          <label>折后系数<input v-model.number="packageForm.discountRate" type="number" min="0.0001" max="1" step="0.0001" required></label>
          <label>叠加次序<input v-model.number="packageForm.stackOrder" type="number" min="0" max="1000" required></label>
          <label class="inline"><input v-model="packageForm.active" type="checkbox"> 启用</label>
          <button class="go" :disabled="busy">保存套餐</button>
        </form>
      </div>
      <div>
        <h4>优惠券规则</h4>
        <table>
          <thead><tr><th>编码</th><th>名称</th><th>类型/面值</th><th>门槛</th><th>封顶</th><th>状态</th><th></th></tr></thead>
          <tbody>
            <tr v-for="c in catalog.coupons" :key="c.code">
              <td>{{ c.code }}</td><td>{{ c.name }}</td>
              <td>{{ c.kind === 'AMOUNT' ? '立减 ¥' + c.value : fold(Number(c.value)) + ' 折' }}</td>
              <td>¥{{ c.minSpend }}</td><td>{{ c.maxDiscount ? '¥' + c.maxDiscount : '—' }}</td>
              <td>{{ c.active ? '启用' : '停用' }}</td>
              <td><button type="button" class="soft" @click="editCoupon(c)">编辑</button></td>
            </tr>
          </tbody>
        </table>
        <form class="cols" @submit.prevent="submitCoupon">
          <label>编码<input v-model.trim="couponForm.code" required maxlength="32" pattern="[A-Z0-9_]{2,32}"></label>
          <label>名称<input v-model.trim="couponForm.name" required maxlength="60"></label>
          <label>类型<select v-model="couponForm.kind"><option value="AMOUNT">立减金额</option><option value="RATE">租金折扣率</option></select></label>
          <label>{{ couponForm.kind === 'AMOUNT' ? '立减金额（元）' : '折扣系数（如 0.95）' }}<input v-model.number="couponForm.value" type="number" min="0.0001" step="0.0001" required></label>
          <label>租金门槛（元）<input v-model.number="couponForm.minSpend" type="number" min="0" step="0.01" required></label>
          <label>最大减免（元，可空）<input v-model.number="couponForm.maxDiscount" type="number" min="0" step="0.01"></label>
          <label>叠加次序<input v-model.number="couponForm.stackOrder" type="number" min="0" max="1000" required></label>
          <label>生效起（可空）<input v-model="couponForm.validFrom" type="datetime-local"></label>
          <label>生效止（可空）<input v-model="couponForm.validUntil" type="datetime-local"></label>
          <label class="inline"><input v-model="couponForm.active" type="checkbox"> 启用</label>
          <button class="go" :disabled="busy">保存优惠券规则</button>
        </form>
      </div>
    </div>
    <p class="note">本页只维护规则与可复算金额。用户持券资格由 C 的券包提供，A 提交订单时在同一事务内校验资格、占用并核销；并发重复核销与取消返还由 A/C 的入口保证。</p>
  </section>
</template>

<style scoped>
.promo { margin-top: 18px; }
.promo h4 { margin: 10px 0 6px; }
.promo table { width: 100%; border-collapse: collapse; margin-bottom: 8px; }
.promo th, .promo td { text-align: left; padding: 5px 6px; border-bottom: 1px solid #eef2f7; font-size: 13px; }
.inline { display: inline-flex; align-items: center; gap: 4px; }
</style>
