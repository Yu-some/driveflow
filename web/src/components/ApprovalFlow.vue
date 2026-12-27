<script setup lang="ts">
import { computed } from 'vue'
import type { Process } from '../api/workflow'

const props = defineProps<{ flow: Process }>()
const actions: Record<string,string> = {
  SUBMIT:'提交预约', APPROVE:'审批通过', REJECT:'审批拒绝', CANCEL:'取消预约', EXPIRE:'预约过期',
}
const last = computed(() => props.flow.history.at(-1))
const stopped = computed(() => ['CANCEL','EXPIRE'].includes(last.value?.node ?? ''))
const title = computed(() => props.flow.currentNode ? '等待管理员审批' : actions[last.value?.node ?? ''] ?? '已结束')
function state(id:string) {
  if (props.flow.currentNode === id) return 'current'
  if (props.flow.completedNodes?.includes(id)) return 'done'
  if (id === 'review' && stopped.value) return 'stopped'
  return 'future'
}
const ends = [
  { id:'approve', y:32, label:'通过' },
  { id:'reject', y:112, label:'拒绝' },
]
</script>

<template>
  <section class="approval">
    <div class="split">
      <h3>审批流程</h3>
      <strong :class="state(stopped ? 'review' : flow.currentNode || 'decision')">{{ title }}</strong>
    </div>
    <div class="graph">
      <svg viewBox="0 0 468 144" role="img" :aria-label="'提交预约，管理员审批，选择通过或拒绝。' + title">
        <g :class="state('submit')">
          <circle cx="42" cy="72" r="17" />
          <path d="M34 72l6 6 11-13" />
          <text x="42" y="115">提交预约</text>
        </g>
        <g :class="state('review')">
          <path d="M59 72H99m-7-6 7 6-7 6" />
          <rect x="100" y="46" width="128" height="52" rx="10" />
          <text x="164" y="78">管理员审批</text>
          <text v-if="stopped || flow.currentNode" x="164" y="122">{{ stopped ? '已终止' : '当前节点' }}</text>
        </g>
        <g :class="state('decision')">
          <path d="M228 72H266m-7-6 7 6-7 6" />
          <polygon points="267,72 293,46 319,72 293,98" />
          <path d="M286 65l14 14m0-14-14 14" />
          <path d="M319 72H343" />
          <text x="293" y="122">审批结果</text>
        </g>
        <g v-for="end in ends" :key="end.id" :class="state(end.id)" :data-node="end.id">
          <path :d="'M343 72V' + end.y + 'H380m-7-6 7 6-7 6'" />
          <circle cx="398" :cy="end.y" r="16" stroke-width="4" />
          <circle v-if="state(end.id)==='done'" class="point" cx="398" :cy="end.y" r="6" />
          <text x="439" :y="end.y+6">{{ end.label }}</text>
        </g>
      </svg>
      <div class="legend">
        <span class="done">已完成</span>
        <span v-if="stopped" class="stopped">已终止</span>
        <span v-else class="current">当前</span>
        <span class="future">未执行</span>
      </div>
    </div>
    <div v-for="step in flow.history" :key="step.node" class="step">
      <b>{{ actions[step.node] }}</b>
      <span>{{ step.handledBy || '系统' }}</span>
      <time :datetime="step.completedAt">{{ new Date(step.completedAt).toLocaleString('zh-CN', { timeZone:'Asia/Shanghai' }) }}</time>
      <p v-if="step.reason">{{ step.node === 'APPROVE' ? '审批意见' : '原因' }}　{{ step.reason }}</p>
    </div>
    <small class="sub">流程实例 {{ flow.instanceId }}</small>
  </section>
</template>

<style scoped>
.approval{overflow-wrap:anywhere;font-size:14px}
.graph{background:#f7faff;border:1px solid var(--line);border-radius:12px;margin:12px 0;padding:10px 4px 12px}
svg{display:block;width:100%;max-width:540px;margin:auto;font-size:16px;font-weight:600;text-anchor:middle}
.done{color:#087e5c;--tint:#e4f8ef}
.current{color:#0966ec;--tint:#e5f0ff}
.stopped{color:#a55b0a;--tint:#fff3df}
.future{color:#687992;--tint:#f0f3f8}
g{fill:var(--tint);stroke:currentColor;stroke-width:2;stroke-linejoin:round;stroke-linecap:round}
path{fill:none}
text,.point{fill:currentColor;stroke:none}
.legend{display:flex;justify-content:center;gap:20px;font-size:12px}
.legend span:before{content:'';display:inline-block;width:8px;height:8px;margin-right:5px;background:currentColor;border-radius:50%}
.step{display:flex;align-items:center;flex-wrap:wrap;gap:4px 12px;margin:10px 0}
.step time{margin-left:auto;font-size:13px;color:var(--muted)}
.step p{width:100%}
</style>
