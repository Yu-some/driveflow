<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  publish, planVersions, publishPlan, retirePlan, rule, rateHistory,
  type PlanVersion, type RateVersion, type Rule, type Tier,
} from '../../../api/pricing'
import { vehicleError } from '../../../api/vehicle'
import PromotionAdmin from '../../../components/PromotionAdmin.vue'

const sections = ['租金规则', '版本对比', '保障方案', '优惠活动']
const section = ref(0)
const current = ref<Rule>()
const weekendRate = ref(1.2)
const tiers = ref<Tier[]>([])
const hourRate = ref(20)
const overdueHourRate = ref(20)
const graceMinutes = ref(30)
const prepMinutes = ref(30)
const prepFee = ref(20)
const versions = ref<PlanVersion[]>([])
const rates = ref<RateVersion[]>([])
const beforeVersion = ref<number>()
const afterVersion = ref<number>()
const ratesToCompare = computed(() => [beforeVersion.value, afterVersion.value]
  .map(number => rates.value.find(item => item.versionNo === number))
  .filter((version): version is RateVersion => !!version))
const rateFields: [keyof Omit<RateVersion, 'tiers' | 'versionNo'>, string, string][] = [
  ['weekendRate', '周末系数', ''], ['hourRate', '尾段小时费', ' 元'],
  ['overdueHourRate', '超时小时费', ' 元'], ['graceMinutes', '超时宽限', ' 分钟'],
  ['prepMinutes', '整备时长', ' 分钟'], ['prepFee', '整备费', ' 元'],
]
const plan = ref({ code: 'BASIC', name: '基础保障', dailyFee: 30, deductible: 2000, terms: '' })
const error = ref('')
const notice = ref('')
const busy = ref(false)

const percent = computed(() => Math.round(Number(weekendRate.value) * 100))
const folds = (rate: number) => Number((Number(rate) * 10).toFixed(2))
const active = computed(() => versions.value.filter(item => item.status === 'ACTIVE'))

async function loadRates() {
  rates.value = await rateHistory()
  beforeVersion.value = rates.value[1]?.versionNo ?? rates.value[0]?.versionNo
  afterVersion.value = rates.value[0]?.versionNo
}

async function load() {
  busy.value = true
  error.value = ''
  try {
    const data = await rule()
    current.value = data
    weekendRate.value = data.weekendRate
    tiers.value = data.tiers.map(tier => ({ ...tier }))
    hourRate.value = data.hourRate
    overdueHourRate.value = data.overdueHourRate
    graceMinutes.value = data.graceMinutes
    prepMinutes.value = data.prepMinutes
    prepFee.value = data.prepFee
    await Promise.all([planVersions().then(data => { versions.value = data }), loadRates()])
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
      hourRate: Number(hourRate.value),
      overdueHourRate: Number(overdueHourRate.value),
      graceMinutes: Number(graceMinutes.value),
      prepMinutes: Number(prepMinutes.value),
      prepFee: Number(prepFee.value),
    })
    current.value = data
    tiers.value = data.tiers.map(tier => ({ ...tier }))
    await loadRates()
    notice.value = '已发布第 ' + data.versionNo + ' 版规则。新试算与新订单按此版本计价，已下单订单沿用原快照。'
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}

async function savePlan() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const saved = await publishPlan({
      code: plan.value.code,
      name: plan.value.name,
      dailyFee: Number(plan.value.dailyFee),
      deductible: Number(plan.value.deductible),
      terms: plan.value.terms,
    })
    versions.value = await planVersions()
    current.value = await rule()
    notice.value = '已发布 ' + saved.name + ' V' + saved.versionNo + '，同编码旧版本自动停用，历史订单仍按成交版本。'
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}

async function retire(id: string) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    await retirePlan(id)
    versions.value = await planVersions()
    current.value = await rule()
    notice.value = '方案版本已停用，新报价不再展示该版本。'
  } catch (e) { error.value = vehicleError(e) }
  finally { busy.value = false }
}
</script>

<template>
  <section class="wrap pricing">
    <div class="split title">
      <h2>计价规则</h2>
      <button class="soft" :disabled="busy" @click="load">重新读取</button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="notice" class="note">{{ notice }}</p>
    <nav aria-label="计价规则分类">
      <button v-for="(name,i) in sections" :key="name" type="button" :aria-pressed="section === i"
        @click="section = i">{{ name }}</button>
    </nav>
    <section v-show="section === 1" class="box">
      <p v-if="!rates.length" class="note">暂无可对比的计价版本。</p>
      <template v-else>
      <h3>历史计价规则对比</h3>
      <div class="two">
        <label>对比版本<select v-model="beforeVersion"><option v-for="rate in rates" :key="rate.versionNo" :value="rate.versionNo">V{{ rate.versionNo }}</option></select></label>
        <label>目标版本<select v-model="afterVersion"><option v-for="rate in rates" :key="rate.versionNo" :value="rate.versionNo">V{{ rate.versionNo }}</option></select></label>
      </div>
      <table>
        <thead><tr><th>计价项</th><th v-for="(rate, i) in ratesToCompare" :key="i">V{{ rate.versionNo }}</th></tr></thead>
        <tbody>
          <tr v-for="[field, label, unit] in rateFields" :key="field">
            <th scope="row">{{ label }}</th>
            <td v-for="(rate, i) in ratesToCompare" :key="i">{{ rate[field] }}{{ unit }}</td>
          </tr>
          <tr><th scope="row">长租档位</th><td v-for="(rate, i) in ratesToCompare" :key="i">
            {{ rate.tiers.map(tier => `满 ${tier.minDays} 天 ${folds(tier.rate)} 折`).join('、') || '无' }}
          </td></tr>
        </tbody>
      </table>
      </template>
    </section>
    <div v-show="section === 0" class="two editor">
      <form class="box" @submit.prevent="save">
        <h3>发布新版本</h3>
        <div class="cols">
          <label>周末系数（周六、日）
            <input v-model.number="weekendRate" type="number" step="0.01" min="0.01" max="9.9999" required>
            <small class="sub">周末按基础日租的 {{ percent }}% 计费</small>
          </label>
        </div>
        <div>
          <label>阶梯折扣（整段租期只取满足条件的最高天数一档，不叠加）</label>
          <div v-for="(tier, index) in tiers" :key="index" class="row tier">
            <label>满 <input v-model.number="tier.minDays" type="number" min="1" step="1" required class="short"> 天</label>
            <label>系数 <input v-model.number="tier.rate" type="number" min="0.01" max="1" step="0.01" required class="short"></label>
            <span class="sub">{{ folds(tier.rate) }} 折</span>
            <button type="button" class="danger" @click="removeTier(index)">删除</button>
          </div>
          <p v-if="!tiers.length" class="sub">暂无档位，整段租期按原价。</p>
          <button type="button" class="soft" @click="addTier">增加档位</button>
        </div>
        <div class="cols">
          <label>尾段小时费率（元/开始小时）
            <input v-model.number="hourRate" type="number" min="0.01" step="0.01" required>
            <small class="sub">不足 24 小时的尾段按此计价，最高不超过该段日租</small>
          </label>
          <label>超时小时费率（元/开始小时）
            <input v-model.number="overdueHourRate" type="number" min="0.01" step="0.01" required>
          </label>
          <label>还车宽限（分钟）
            <input v-model.number="graceMinutes" type="number" min="0" max="1440" step="1" required>
          </label>
          <label>整备时长（分钟）
            <input v-model.number="prepMinutes" type="number" min="0" max="1440" step="1" required>
          </label>
          <label>每单整备费（元）
            <input v-model.number="prepFee" type="number" min="0" step="0.01" required>
          </label>
        </div>
        <p class="note">门槛为互不相同的正整数，系数取值在 0 与 1 之间。发布只追加版本，历史版本与订单快照不被覆盖。时分参数随本版本生效。</p>
        <button class="go full" :disabled="busy">{{ busy ? '提交中…' : '发布新版本' }}</button>
      </form>
      <section class="box current">
        <h3>现行规则</h3>
        <template v-if="current">
          <p>版本号　<strong>{{ current.versionNo }}</strong></p>
          <p>周末系数　<strong>{{ current.weekendRate }}</strong>（{{ Math.round(Number(current.weekendRate) * 100) }}%）</p>
          <p>尾段 / 超时　<strong>¥{{ current.hourRate }}</strong> / <strong>¥{{ current.overdueHourRate }}</strong> 每小时</p>
          <p>宽限 / 整备　<strong>{{ current.graceMinutes }}</strong> 分钟 / <strong>{{ current.prepMinutes }}</strong> 分钟，整备费 ¥{{ current.prepFee }}</p>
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

    <section v-show="section === 2" class="box plans">
      <h3>保障方案</h3>
      <p class="sub">同一编码同时只有一个生效版本。发布新版本会自动停用旧版本；已成交订单仍按原方案与单价读取。</p>
      <table>
        <thead><tr><th>编码</th><th>名称</th><th>版本</th><th>每日</th><th>免赔额</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="item in versions" :key="item.id">
            <td>{{ item.code }}</td><td>{{ item.name }}</td><td>V{{ item.versionNo }}</td>
            <td>¥{{ item.dailyFee }}</td><td>¥{{ item.deductible }}</td>
            <td><span class="tag">{{ item.status === 'ACTIVE' ? '生效中' : '已停用' }}</span></td>
            <td><button v-if="item.status === 'ACTIVE'" class="danger" :disabled="busy" @click="retire(item.id)">停用</button></td>
          </tr>
          <tr v-if="!versions.length"><td colspan="7">尚未发布保障方案。</td></tr>
        </tbody>
      </table>
      <p class="sub">生效方案：{{ active.map(item => item.name + ' ¥' + item.dailyFee + '/天').join('、') || '无' }}</p>
      <form class="cols" @submit.prevent="savePlan">
        <label>方案<select v-model="plan.code">
          <option value="BASIC">基础保障（BASIC）</option>
          <option value="PREMIUM">优享保障（PREMIUM）</option>
        </select></label>
        <label>名称<input v-model="plan.name" required maxlength="40"></label>
        <label>每日保障费<input v-model.number="plan.dailyFee" type="number" min="0.01" step="0.01" required></label>
        <label>免赔额<input v-model.number="plan.deductible" type="number" min="0" step="0.01" required></label>
        <label>条款摘要<input v-model="plan.terms" required maxlength="300" placeholder="如：车损免赔 2,000 元，不含轮胎与内饰"></label>
        <button class="go" :disabled="busy">发布方案版本</button>
      </form>
    </section>
    <div v-show="section === 3"><PromotionAdmin /></div>
  </section>
</template>

<style scoped>
nav { display:flex; gap:6px; flex-wrap:wrap; margin:14px 0; padding:5px; background:#e7eef9; border-radius:12px; width:fit-content }
nav button { padding:9px 16px; color:#465b78; background:transparent; border-radius:9px }
nav button[aria-pressed=true] { color:#0960ce; background:white; box-shadow:0 2px 6px #153e7514 }
.pricing .box { padding:clamp(14px,1.6vw,24px); overflow-x:auto }
.editor { gap:16px }
.editor form, .current, .plans { display:grid; gap:16px }
.current { border-top:3px solid var(--blue); gap:12px }
.current p { padding-bottom:10px; border-bottom:1px solid var(--line) }
.current strong,.tier span { color:#095abe; font-variant-numeric:tabular-nums }
.pricing label { display:grid; gap:6px; align-content:start; min-width:0 }
.pricing input,.pricing select { min-height:38px; padding:8px 10px }
.tier { margin:9px 0; padding:10px; background:#f5f8fc; border-radius:10px; flex-wrap:wrap }
.tier label { display:flex; gap:6px; align-items:center }
.short { width:82px }
.tier button { margin-left:auto; padding:6px 10px }
.plans form { padding-top:16px; border-top:1px solid var(--line); align-items:end }
@media(max-width:1050px){ .editor { grid-template-columns:1fr } .current { grid-row:1 } }
@media(max-width:620px){ .pricing .cols { grid-template-columns:1fr } nav button { padding:8px } }
</style>
