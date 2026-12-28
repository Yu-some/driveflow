<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { publish, rule, type Rule, type Tier } from '../../../api/pricing'
import { vehicleError } from '../../../api/vehicle'

const current = ref<Rule>()
const weekendRate = ref(1.2)
const tiers = ref<Tier[]>([])
const error = ref('')
const notice = ref('')
const busy = ref(false)

const percent = computed(() => Math.round(Number(weekendRate.value) * 100))
const folds = (rate: number) => Number((Number(rate) * 10).toFixed(2))

async function load() {
  busy.value = true
  error.value = ''
  try {
    const data = await rule()
    current.value = data
    weekendRate.value = data.weekendRate
    tiers.value = data.tiers.map(tier => ({ ...tier }))
  } catch (e) {
    current.value = undefined
    error.value = vehicleError(e)
  } finally { busy.value = false }
}
onMounted(load)

function addTier() {
  const last = tiers.value[tiers.value.length - 1]
  tiers.value.push({ minDays: last ? last.minDays + 7 : 7, rate: 0.9 })
}
function removeTier(index: number) {
  tiers.value.splice(index, 1)
}

async function save() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const data = await publish({
      weekendRate: Number(weekendRate.value),
      tiers: tiers.value.map(tier => ({ minDays: Number(tier.minDays), rate: Number(tier.rate) })),
    })
    current.value = data
    tiers.value = data.tiers.map(tier => ({ ...tier }))
    notice.value = '已发布第 ' + data.versionNo + ' 版规则。新试算与新订单按此版本计价，已下单订单沿用原快照。'
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="wrap">
    <div class="split title">
      <h2>计价规则</h2>
      <button class="soft" :disabled="busy" @click="load">重新读取</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <div class="two">
      <form class="box" @submit.prevent="save">
        <h3>发布新版本</h3>
        <div class="cols">
          <label>周末系数（周六、日）
            <input v-model.number="weekendRate" type="number" step="0.01" min="0.01" max="9.9999" required>
            <small class="sub">1.20 表示周末按基础日租的 {{ percent }}% 计费</small>
          </label>
        </div>
        <div>
          <label>阶梯折扣（整段租期只取满足条件的最高天数一档，不叠加）</label>
          <div v-for="(tier, index) in tiers" :key="index" class="row">
            <label>满 <input v-model.number="tier.minDays" type="number" min="1" step="1" required class="short"> 天</label>
            <label>系数 <input v-model.number="tier.rate" type="number" min="0.01" max="1" step="0.01" required class="short"></label>
            <span class="sub">{{ folds(tier.rate) }} 折</span>
            <button type="button" class="danger" @click="removeTier(index)">删除</button>
          </div>
          <p v-if="!tiers.length" class="sub">暂无档位，整段租期按原价。</p>
          <button type="button" class="soft" @click="addTier">增加档位</button>
        </div>
        <p class="note">门槛为互不相同的正整数，系数取值在 0 与 1 之间。发布只追加版本，历史版本与订单快照不被覆盖。</p>
        <button class="go full" :disabled="busy">{{ busy ? '提交中…' : '发布新版本' }}</button>
      </form>
      <section class="box">
        <h3>现行规则</h3>
        <template v-if="current">
          <p>版本号　<strong>{{ current.versionNo }}</strong></p>
          <p>周末系数　<strong>{{ current.weekendRate }}</strong>（{{ Math.round(Number(current.weekendRate) * 100) }}%）</p>
          <table>
            <thead><tr><th>起租天数</th><th>折扣系数</th><th>折数</th></tr></thead>
            <tbody>
              <tr v-for="tier in current.tiers" :key="tier.minDays">
                <td>{{ tier.minDays }} 天</td><td>{{ tier.rate }}</td><td>{{ folds(tier.rate) }}</td>
              </tr>
              <tr v-if="!current.tiers.length"><td colspan="3">无折扣档位</td></tr>
            </tbody>
          </table>
        </template>
        <p v-else>尚未发布计价规则，试算与预约暂不可用。</p>
      </section>
    </div>
  </section>
</template>

<style scoped>
.short { width: 96px; }
</style>
