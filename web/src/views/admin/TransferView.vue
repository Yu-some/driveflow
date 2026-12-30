<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useSession } from '../../stores/session'
import { useStores } from '../../api/stores'
import {
  approveTransferRequest, createTransferRequest, dispatchTransfer, listTransferCandidates,
  listTransferRequests, receiveTransfer, inboundTransfer, rejectTransferRequest, transferError,
  transferItemStatusLabels, transferRequestStatusLabels,
  type TransferBoard, type TransferCandidate, type TransferInboundInput, type TransferItem,
  type TransferRequest, type TransferRequestInput,
} from '../../api/transfer'

const session = useSession()
const branch = computed(() => session.user?.storeId ?? null)
const isHeadquarters = computed(() => branch.value === null)
const { name, storeError } = useStores()

const board = ref<TransferBoard>({ requests: [], models: [] })
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const notice = ref('')
const candidates = reactive<Record<number, TransferCandidate[]>>({})
const selected = reactive<Record<number, number[]>>({})
const candidateOpen = reactive<Record<number, boolean>>({})
const candidateLoading = reactive<Record<number, boolean>>({})
const inspectionOpen = reactive<Record<number, boolean>>({})
const inspectionStatus = reactive<Record<number, string>>({})
const inspectionNote = reactive<Record<number, string>>({})

const steps = ['门店申请', '总部匹配批准', '调出店确认发车', '调入店确认到店', '到店检查入库']
const inboundStatuses: [string, string][] = [
  ['LISTED', '已上架（可租）'], ['MAINTENANCE', '维保中'], ['OFFLINE', '已下架'],
]
const inboundStatusLabels: Record<string, string> = Object.fromEntries(inboundStatuses)

function defaultArrival() {
  const date = new Date()
  date.setDate(date.getDate() + 1)
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T10:00`
}

const form = reactive<TransferRequestInput>({
  model: '', quantity: 1, expectedArrivalAt: defaultArrival(), reason: '',
})

function formatTime(value?: string | null) {
  return value ? value.replace('T', ' ').slice(0, 16) : '—'
}
function selectedCount(requestId: number) {
  return selected[requestId]?.length ?? 0
}
function toggleVehicle(requestId: number, vehicleId: number, limit: number) {
  const current = selected[requestId] ?? (selected[requestId] = [])
  const index = current.indexOf(vehicleId)
  if (index >= 0) {
    current.splice(index, 1)
    return
  }
  if (current.length >= limit) {
    notice.value = `本次调入申请只能选择 ${limit} 辆车，请先取消已选车辆。`
    return
  }
  current.push(vehicleId)
}
function stepClass(req: TransferRequest, index: number) {
  if (req.status === 'REJECTED') return index === 0 ? 'done' : ''
  if (req.status === 'PENDING') return index === 0 ? 'done' : index === 1 ? 'current' : ''
  if (req.status === 'COMPLETED') return 'done'
  if (req.status === 'APPROVED') {
    const allDispatched = req.items.length > 0 && req.items.every(item => ['DISPATCHED', 'ARRIVED', 'COMPLETED'].includes(item.status))
    const allArrived = req.items.length > 0 && req.items.every(item => ['ARRIVED', 'COMPLETED'].includes(item.status))
    if (index <= 1) return 'done'
    if (!allDispatched) return index === 2 ? 'current' : ''
    if (index === 2) return 'done'
    if (!allArrived) return index === 3 ? 'current' : ''
    if (index === 3) return 'done'
    return index === 4 ? 'current' : ''
  }
  return ''
}
function requestStatusClass(status: string) {
  return 'transfer-status status-' + status.toLowerCase()
}
function itemStatusClass(status: string) {
  return 'transfer-status status-' + status.toLowerCase()
}

async function load() {
  error.value = ''
  loading.value = true
  try {
    const data = await listTransferRequests()
    board.value = data
    for (const request of data.requests) {
      if (!selected[request.id]) selected[request.id] = []
      if (request.status !== 'PENDING') {
        delete candidates[request.id]
        delete candidateOpen[request.id]
      }
    }
  } catch (e) {
    error.value = transferError(e)
  } finally {
    loading.value = false
  }
}

async function refresh() {
  notice.value = ''
  await load()
}

async function submitRequest() {
  if (busy.value) return
  error.value = ''
  notice.value = ''
  const arrival = form.expectedArrivalAt.length === 16
    ? form.expectedArrivalAt + ':00'
    : form.expectedArrivalAt
  busy.value = true
  try {
    await createTransferRequest({
      model: form.model.trim(),
      quantity: Number(form.quantity),
      expectedArrivalAt: arrival,
      reason: form.reason.trim(),
    })
    notice.value = '调入申请已提交，等待总部匹配车辆并批准。'
    form.model = ''
    form.quantity = 1
    form.reason = ''
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

async function loadCandidates(req: TransferRequest) {
  if (candidateLoading[req.id]) return
  error.value = ''
  notice.value = ''
  candidateLoading[req.id] = true
  try {
    candidates[req.id] = await listTransferCandidates(req.id)
    selected[req.id] = []
    candidateOpen[req.id] = true
  } catch (e) {
    error.value = transferError(e)
  } finally {
    candidateLoading[req.id] = false
  }
}

async function approve(req: TransferRequest) {
  if (busy.value) return
  const ids = selected[req.id] ?? []
  if (ids.length !== req.quantity) {
    error.value = `本次申请需要匹配 ${req.quantity} 辆车，当前已选 ${ids.length} 辆。`
    return
  }
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await approveTransferRequest(req.id, [...ids])
    notice.value = `申请 #${req.id} 已批准并匹配 ${req.quantity} 辆车，车辆已标记为“待入库”，等待调出店确认发车。`
    delete candidates[req.id]
    delete candidateOpen[req.id]
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

async function reject(req: TransferRequest) {
  if (busy.value) return
  const reason = prompt('请输入驳回原因')?.trim()
  if (!reason) return
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await rejectTransferRequest(req.id, reason)
    notice.value = `申请 #${req.id} 已驳回。`
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

async function dispatchItem(req: TransferRequest, item: TransferItem) {
  if (busy.value) return
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await dispatchTransfer(req.id, item.id)
    notice.value = `${item.plateNo} 已确认发车，车辆保持“待入库”，等待调入店确认到店。`
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

async function arriveItem(req: TransferRequest, item: TransferItem) {
  if (busy.value) return
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await receiveTransfer(req.id, item.id)
    notice.value = `${item.plateNo} 已确认到店，车辆仍为“待入库”，等待检查并记录车辆状态后入库。`
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

function openInspection(item: TransferItem) {
  inspectionOpen[item.id] = true
  if (!inspectionStatus[item.id]) inspectionStatus[item.id] = 'LISTED'
}

async function completeInbound(req: TransferRequest, item: TransferItem) {
  if (busy.value) return
  const input: TransferInboundInput = {
    status: inspectionStatus[item.id] || 'LISTED',
    note: (inspectionNote[item.id] || '').trim(),
  }
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await inboundTransfer(req.id, item.id, input)
    notice.value = `${item.plateNo} 已检查并入库，车辆状态：${inboundStatusLabels[input.status] || input.status}。`
    inspectionOpen[item.id] = false
    await load()
  } catch (e) {
    error.value = transferError(e)
  } finally {
    busy.value = false
  }
}

onMounted(() => { void load() })
</script>

<template>
  <div class="wrap transfer-page">
    <div class="split title">
      <div>
        <h2>车辆调拨</h2>
        <p class="sub">缺车门店发起调入申请 → 总部匹配车辆并批准（车辆待入库）→ 调出店确认发车 → 调入店确认到店 → 到店检查并入库</p>
      </div>
      <button class="soft" :disabled="loading" @click="refresh">{{ loading ? '加载中…' : '刷新' }}</button>
    </div>

    <div class="flow-steps" aria-label="车辆调拨流程">
      <template v-for="(step, index) in steps" :key="step">
        <span class="flow-step"><b>{{ index + 1 }}</b>{{ step }}</span>
        <span v-if="index < steps.length - 1" class="flow-arrow">→</span>
      </template>
    </div>

    <p v-if="error || storeError" class="error" role="alert">{{ error || storeError }}</p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>

    <section v-if="branch" class="box request-create">
      <h3>发起调入申请</h3>
      <p class="sub">当前门店：{{ name(branch) }}。提交后由总部匹配车辆，调出店确认发车后，调入店先确认到店，再检查并记录车辆状态，确认后才正式入库。</p>
      <form @submit.prevent="submitRequest">
        <div class="grid">
          <label>车型（车辆型号）
            <input v-model="form.model" list="transfer-models" maxlength="60" required placeholder="选择或输入车型">
            <datalist id="transfer-models">
              <option v-for="model in board.models" :key="model" :value="model" />
            </datalist>
          </label>
          <label>数量
            <input v-model.number="form.quantity" type="number" min="1" max="100" required>
          </label>
          <label>期望到店时间
            <input v-model="form.expectedArrivalAt" type="datetime-local" required>
          </label>
        </div>
        <label>原因
          <textarea v-model="form.reason" maxlength="300" rows="2" required
            placeholder="例如：周末订单增加，本店缺少该车型"></textarea>
        </label>
        <button class="go" :disabled="busy">{{ busy ? '正在提交…' : '提交调入申请' }}</button>
      </form>
    </section>

    <section class="box">
      <div class="split">
        <h3>调拨申请列表</h3>
        <span class="sub">共 {{ board.requests.length }} 条；{{ isHeadquarters ? '总部可查看全部并匹配车辆' : '仅显示与本店相关的申请' }}</span>
      </div>
      <p v-if="!loading && !board.requests.length" class="empty">暂无调拨申请</p>

      <article v-for="req in board.requests" :key="req.id" class="request-card">
        <div class="request-head">
          <div class="request-title">
            <b>#{{ req.id }}　{{ name(req.requestingStoreId) }} 申请调入</b>
            <span :class="requestStatusClass(req.status)">{{ transferRequestStatusLabels[req.status] || req.status }}</span>
          </div>
          <div class="request-meta">
            <span>车型：{{ req.model }}</span>
            <span>数量：{{ req.quantity }} 辆</span>
            <span>期望到店：{{ formatTime(req.expectedArrivalAt) }}</span>
          </div>
        </div>

        <div class="flow-progress" aria-label="申请进度">
          <span v-for="(step, index) in steps" :key="step" :class="stepClass(req, index)">
            {{ index + 1 }} {{ step }}
          </span>
        </div>

        <p class="request-reason"><b>原因：</b>{{ req.reason }}</p>
        <p class="sub">
          申请人：{{ req.createdByName || ('用户 ' + req.createdBy) }}
          · 提交：{{ formatTime(req.createdAt) }}
          <template v-if="req.reviewedAt"> · 审批：{{ req.reviewedByName || ('用户 ' + req.reviewedBy) }} {{ formatTime(req.reviewedAt) }}</template>
        </p>
        <p v-if="req.reviewNote" class="error"><b>审批备注：</b>{{ req.reviewNote }}</p>
        <p v-if="req.status === 'APPROVED'" class="sub approved-tip">车辆已标记为“待入库”。调出店发车后，需调入店先确认到店，再检查并记录车辆状态后才会正式入库并恢复可租。</p>

        <div v-if="req.items.length" class="transfer-items">
          <div v-for="item in req.items" :key="item.id" class="transfer-item">
            <div class="item-main">
              <b>{{ item.plateNo }}</b>
              <span>{{ item.model }} · {{ item.category }}</span>
            </div>
            <div class="item-route">{{ name(item.fromStoreId) }} → {{ name(item.toStoreId) }}</div>
            <span :class="itemStatusClass(item.status)">{{ transferItemStatusLabels[item.status] || item.status }}</span>
            <div class="item-actions">
              <button v-if="item.status === 'MATCHED' && item.fromStoreId === branch" class="go"
                :disabled="busy" @click="dispatchItem(req, item)">确认发车</button>
              <button v-if="item.status === 'DISPATCHED' && item.toStoreId === branch" class="go"
                :disabled="busy" @click="arriveItem(req, item)">确认到店</button>
              <button v-if="item.status === 'ARRIVED' && item.toStoreId === branch" class="go"
                :disabled="busy" @click="openInspection(item)">检查并入库</button>
            </div>
            <p v-if="item.dispatchedAt || item.arrivedAt || item.receivedAt" class="sub item-times">
              <template v-if="item.dispatchedAt">发车：{{ item.dispatchedByName || ('用户 ' + item.dispatchedBy) }} {{ formatTime(item.dispatchedAt) }}　</template>
              <template v-if="item.arrivedAt">到店：{{ item.arrivedByName || ('用户 ' + item.arrivedBy) }} {{ formatTime(item.arrivedAt) }}　</template>
              <template v-if="item.receivedAt">入库：{{ item.receivedByName || ('用户 ' + item.receivedBy) }} {{ formatTime(item.receivedAt) }}</template>
            </p>
            <p v-if="item.inboundStatus" class="sub item-times">
              入库状态：{{ inboundStatusLabels[item.inboundStatus] || item.inboundStatus }}
              <template v-if="item.inspectionNote">　检查记录：{{ item.inspectionNote }}</template>
            </p>
            <div v-if="item.status === 'ARRIVED' && item.toStoreId === branch && inspectionOpen[item.id]" class="inspection-box">
              <p class="sub">请核对车辆后选择入库后的实际车辆状态；提交前车辆保持“待入库”，不会恢复可租。</p>
              <div class="grid">
                <label>入库后车辆状态
                  <select v-model="inspectionStatus[item.id]">
                    <option v-for="[value, label] in inboundStatuses" :key="value" :value="value">{{ label }}</option>
                  </select>
                </label>
                <label>检查记录（选填）
                  <input v-model="inspectionNote[item.id]" maxlength="300"
                    placeholder="例如：外观正常，里程和随车物品已核对">
                </label>
              </div>
              <div class="row">
                <button type="button" class="go" :disabled="busy" @click="completeInbound(req, item)">确认入库</button>
                <button type="button" class="soft" :disabled="busy" @click="inspectionOpen[item.id] = false">取消</button>
              </div>
            </div>
          </div>
        </div>
        <p v-else-if="req.status === 'PENDING'" class="sub">等待总部匹配车辆并批准；批准后这里会出现具体车辆及发车、到店、入库状态。</p>
        <p v-else-if="req.status === 'REJECTED'" class="sub">申请已驳回，没有匹配车辆。</p>

        <div v-if="isHeadquarters && req.status === 'PENDING'" class="hq-match">
          <div class="row">
            <button class="soft" :disabled="candidateLoading[req.id]" @click="loadCandidates(req)">
              {{ candidateLoading[req.id] ? '正在查找…' : candidateOpen[req.id] ? '重新加载候选车辆' : '选择车辆并匹配' }}
            </button>
            <button class="soft" :disabled="busy" @click="reject(req)">驳回申请</button>
          </div>
          <div v-if="candidateOpen[req.id]" class="candidate-box">
            <p v-if="!candidateLoading[req.id] && !candidates[req.id]?.length" class="empty">没有可调拨的同车型车辆。</p>
            <template v-else>
              <p class="sub">
                已选 {{ selectedCount(req.id) }} / {{ req.quantity }} 辆。请恰好选择 {{ req.quantity }} 辆；
                候选车辆均为在售、无有效订单、未被其他调拨占用且不属于申请门店的同车型车辆。
              </p>
              <label v-for="candidate in candidates[req.id] || []" :key="candidate.vehicleId" class="candidate">
                <input type="checkbox" :checked="selected[req.id]?.includes(candidate.vehicleId)"
                  @change="toggleVehicle(req.id, candidate.vehicleId, req.quantity)">
                <span><b>{{ candidate.plateNo }}</b> · {{ candidate.model }} · {{ candidate.category }} · 当前在 {{ name(candidate.currentStoreId) }}</span>
              </label>
              <button class="go" :disabled="busy || selectedCount(req.id) !== req.quantity" @click="approve(req)">
                批准并匹配 {{ req.quantity }} 辆车
              </button>
            </template>
          </div>
        </div>
      </article>
    </section>
  </div>
</template>

<style scoped>
.transfer-page .sub { margin-top: 4px; }
.flow-steps { display:flex; flex-wrap:wrap; align-items:center; gap:10px; margin:16px 0 20px; padding:14px 18px;
  border:1px solid var(--line); border-radius:14px; background:#f7fbff; }
.flow-step { display:inline-flex; align-items:center; gap:8px; font-weight:600; color:#1e3a5f; }
.flow-step b { display:inline-grid; place-items:center; width:24px; height:24px; border-radius:50%;
  background:#1677ff; color:white; font-size:13px; }
.flow-arrow { color:#8aa4c2; font-weight:700; }
.request-card { border-top:1px solid var(--line); padding:20px 0; }
.request-head { display:flex; justify-content:space-between; gap:16px; flex-wrap:wrap; }
.request-title { display:flex; gap:12px; align-items:center; flex-wrap:wrap; }
.request-meta { display:flex; gap:16px; flex-wrap:wrap; color:#52657a; }
.transfer-status { display:inline-block; padding:3px 10px; border-radius:999px; font-size:12px; font-weight:700;
  background:#edf3fb; color:#385678; white-space:nowrap; }
.status-pending { background:#fff5df; color:#966000; }
.status-approved, .status-matched { background:#e8f3ff; color:#1763b8; }
.status-dispatched { background:#eeeaff; color:#5740a4; }
.status-arrived { background:#fff1e3; color:#a35a00; }
.status-completed { background:#e5f8ef; color:#0b7949; }
.status-rejected { background:#fff0ee; color:#b93c2a; }
.flow-progress { display:flex; flex-wrap:wrap; gap:8px; margin:14px 0; }
.flow-progress span { padding:5px 10px; border-radius:8px; background:#f1f4f8; color:#7b8ca0; font-size:12px; }
.flow-progress span.done { background:#e5f8ef; color:#0b7949; }
.flow-progress span.current { background:#e8f3ff; color:#1763b8; font-weight:700; }
.request-reason { margin:8px 0; }
.approved-tip { color:#1763b8; }
.transfer-items { margin-top:12px; border:1px solid var(--line); border-radius:12px; overflow:hidden; }
.transfer-item { display:grid; grid-template-columns:minmax(180px,1.2fr) minmax(180px,1.2fr) auto auto; align-items:center;
  gap:10px 16px; padding:12px 14px; border-top:1px solid var(--line); }
.transfer-item:first-child { border-top:0; }
.item-main { display:flex; flex-direction:column; gap:3px; }
.item-main span { color:#65768b; font-size:13px; }
.item-route { color:#42566c; }
.item-actions { display:flex; justify-content:flex-end; }
.item-times { grid-column:1/-1; margin:0; }
.inspection-box { grid-column:1/-1; padding:12px; border:1px solid #cfe0f5; border-radius:10px; background:#f7fbff; }
.inspection-box .grid { display:grid; grid-template-columns:minmax(190px,.8fr) minmax(260px,1.4fr); gap:12px; margin:10px 0; }
.inspection-box label { display:flex; flex-direction:column; gap:6px; font-weight:600; }
.inspection-box .row { display:flex; gap:10px; flex-wrap:wrap; align-items:center; margin:0; }
.hq-match { margin-top:14px; padding-top:14px; border-top:1px dashed var(--line); }
.hq-match .row { display:flex; flex-wrap:wrap; gap:10px; margin:0 0 10px; align-items:center; }
.candidate-box { display:flex; flex-direction:column; gap:8px; padding:12px; background:#f8fbff; border-radius:10px; }
.candidate { display:flex; gap:9px; align-items:flex-start; font-weight:500; cursor:pointer; }
.candidate input[type="checkbox"] { width:18px; height:18px; min-height:0; padding:0; margin-top:4px; flex:0 0 auto; }
.request-create textarea { width:100%; resize:vertical; }
.request-create label { display:flex; flex-direction:column; gap:6px; }
@media(max-width:900px) {
  .transfer-item { grid-template-columns:1fr; }
  .item-actions { justify-content:flex-start; }
  .inspection-box .grid { grid-template-columns:1fr; }
}
</style>
