<script setup>
import ParkRoutePreview from './ParkRoutePreview.vue'
import { parkId } from '@/utils/park'
import DayPlan from './DayPlan.vue'
import BookingIssue from './BookingIssue.vue'
import { Bowl, Wallet, Location, Document, Ticket, Service } from '@element-plus/icons-vue'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useOrdersStore } from '@/stores/orders'
import { expireAtOf, serverNow } from '@/utils/serverTime'

const props = defineProps({
  card: { type: Object, required: true },
})

const emit = defineEmits(['action'])

const type = computed(() => props.card?.type || '')

const ordersStore = useOrdersStore()

/**
 * 代表「一笔真实订单」的卡片类型：只有它们能和订单接口对账。
 *
 * <p>预览卡（ticket_preview / dining_preview / secondary_preview）不在其中 ——
 * 预览单还没变成订单，订单接口里本来就没有它。
 */
const LIVE_TYPES = ['ticket_order', 'dining_reservation', 'secondary_pass']

/**
 * 卡片显示的是「生成那一刻的快照」，订单页显示的是「现在的真相」。
 *
 * <p>两边不一致的典型场景：游客在对话里看到「待支付」，然后去订单页点了取消，
 * 再切回对话 —— 卡片上仍是「待支付，还剩 12:00」，点支付才发现订单已经没了。
 * 这就是方案 §8.3 #3 说的「三处显示不一致」。
 *
 * <p>修法不是"让卡片也去请求一次"，而是**卡片向订单 store 取同一份真相**：
 * 对话页、订单页、「我的」页读的是同一个 store（同一个 `/api/demo/orders` 响应），
 * 谁先刷新都行，其余各处跟着变。卡片上原有的字段（票种、人数、单价）保留，
 * 只有订单侧的实时字段（status / payStatus / expireAt…）被覆盖。
 */
function liveStateOf(base) {
  if (!LIVE_TYPES.includes(props.card?.type)) return null
  const id = base.orderId || base.reservationId || base.passId
  if (!id) return null
  return ordersStore.byId[id] || null
}

const data = computed(() => {
  const base = props.card?.data || {}
  const live = liveStateOf(base)
  return live ? { ...base, ...live } : base
})

/**
 * 每张卡一个实例级 id：同一个页面里出现两张导航卡时，
 * 写死的 `id="mapBg"` 会让第二张卡的 `fill="url(#mapBg)"` 命中第一张的渐变。
 * 现在两卡渐变相同所以看不出来，换配色就会串色。
 */
const uid = Math.random().toString(36).slice(2, 8)
const mapBgId = computed(() => `mapBg-${uid}`)

const statusMeta = computed(() => {
  const s = data.value.status
  const pay = data.value.payStatus
  if (s === 'CANCELLED') return { text: '已取消', cls: 'muted' }
  if (pay === 'PAID') return { text: '已支付', cls: 'ok' }
  if (pay === 'REFUNDED') return { text: '已退款', cls: 'muted' }
  if (pay === 'FREE') return { text: '免票', cls: 'ok' }
  if (pay === 'CLOSED') return { text: '已关闭', cls: 'muted' }
  if (pay === 'UNPAID') return { text: '待支付', cls: 'pending' }
  if (s === 'PREVIEW') return { text: '待确认', cls: 'pending' }
  if (s === 'CONFIRMED') {
    if (type.value.startsWith('ticket')) return { text: '已出票', cls: 'ok' }
    if (type.value === 'secondary_pass') return { text: '待核销', cls: 'ok' }
    return { text: '已预约', cls: 'ok' }
  }
  return null
})

const isUnpaid = computed(() => data.value.payStatus === 'UNPAID')

const orderTitle = computed(() => {
  if (data.value.status === 'CANCELLED') return '门票已退'
  if (data.value.payStatus === 'PAID') return '支付完成'
  if (isUnpaid.value) return '门票待支付'
  return '门票订单'
})

/**
 * 把 0~1000 × 0~600 的示意坐标映射到 320×180 的 SVG 画布。
 *
 * 关键：按**本条路线的包围盒**拉伸，而不是按整张景区图。
 * 否则 51 米的短路线在 320px 宽的地图里只有几个像素，观众看不清。
 * 长路线也走同一套逻辑，只是压缩比例小一些 —— 示意图不追求地理精确，
 * 追求「一眼看出从哪到哪、怎么拐」。
 */
const mapPoints = computed(() => {
  const pts = data.value.points || []
  if (!pts.length) return []
  const xs = pts.map((p) => Number(p.x))
  const ys = pts.map((p) => Number(p.y))
  const minX = Math.min(...xs)
  const maxX = Math.max(...xs)
  const minY = Math.min(...ys)
  const maxY = Math.max(...ys)
  const spanX = Math.max(1, maxX - minX)
  const spanY = Math.max(1, maxY - minY)
  return pts.map((p) => ({
    ...p,
    sx: 34 + ((Number(p.x) - minX) / spanX) * 252,
    sy: 32 + ((Number(p.y) - minY) / spanY) * 112,
  }))
})

const pathD = computed(() => {
  return mapPoints.value
    .map((p, i) => `${i === 0 ? 'M' : 'L'}${p.sx.toFixed(1)},${p.sy.toFixed(1)}`)
    .join(' ')
})

const startPoint = computed(() => mapPoints.value[0])
const endPoint = computed(() => mapPoints.value[mapPoints.value.length - 1])

/**
 * @param {boolean} requiresLogin 是否为「办理事务」——下单/取消这类动作必须有账号，
 *        否则订单会挂在一个换设备就消失的游客身份上。纯咨询类按钮不需要登录。
 * @param {object}  [extra] 直连语义：{ direct: 'confirm'|'cancel', previewId, orderId, kind }
 */
function act(label, message, requiresLogin = false, extra = null) {
  emit('action', { label, message, requiresLogin, ...(extra || {}) })
}

/**
 * 确认/取消直接调 REST，不再走一遍模型。
 *
 * <p>原来点「确认预订」会往对话里塞一句「确认预订」，触发一次完整 LLM 推理
 * （实测 5~10 秒）。但确认这一步根本不需要模型：预览单的日期、票种、人数、总价
 * 都已经生成好了。支付面板早就是 REST 直连，这里和它保持一致。
 *
 * <p>`message` 仍然保留 —— 游客用文字说「确认」时走 Agent 的那条路要照常可用。
 */
function confirmPreview() {
  act('确认预订', '确认预订', true, {
    direct: 'confirm',
    previewId: data.value.previewId,
  })
}

function pay(orderId) {
  emit('action', { type: 'pay', orderId, label: '去支付' })
}

function cancelTicket() {
  act('取消订单', `帮我取消门票订单 ${data.value.orderId}`, true, {
    direct: 'cancel',
    kind: 'ticket',
    orderId: data.value.orderId,
  })
}

function cancelReservation() {
  act('取消预约', `帮我取消餐厅预约 ${data.value.reservationId}`, true, {
    direct: 'cancel',
    kind: 'dining',
    orderId: data.value.reservationId,
  })
}

/** 超时关单后的出口：没有这个按钮，游客只能自己重新说一遍「帮我订票」 */
function rebook() {
  act('重新预订', '刚才那张票超时了，帮我重新订一张和上次一样的', true)
}

/** 园内通票取消：和门票一样走 REST（先关支付窗口再作废核销码），不绕模型 */
function cancelPass() {
  act('取消通票', `帮我取消园内通票 ${data.value.passId}`, true, {
    direct: 'cancel',
    kind: 'pass',
    orderId: data.value.passId,
  })
}

/** 已出码但还没付款：直接弹支付面板，orderId 传 passId（后端两类可付对象统一处理） */
function payPass() {
  pay(data.value.passId)
}

/* ── 待支付倒计时 ──
 * 基准是**服务端时间**（方案 §8.3 #5）：截止时刻用后端下发的 `expireAtMs`（绝对时刻），
 * 「现在」用 serverNow（已按 /api/time 校正过本机时钟偏差）。
 * 改前用的是本机 Date.now()：演示机时钟快 8 分钟，游客一看到卡片就是「还剩 7:00」；
 * 慢 8 分钟则会在服务端已经关单之后还显示「还剩 6:30」，点支付才被告知窗口关闭。 */
const now = ref(serverNow())
let timer = null

onMounted(() => {
  if (data.value.expireAt || data.value.expireAtMs) {
    timer = setInterval(() => { now.value = serverNow() }, 1000)
  }
})

onBeforeUnmount(() => {
  if (timer) clearInterval(timer)
})

const expireAtMs = computed(() => expireAtOf(data.value))

const remainSeconds = computed(() => {
  if (!expireAtMs.value) return null
  return Math.max(0, Math.floor((expireAtMs.value - now.value) / 1000))
})

const remainText = computed(() => {
  if (remainSeconds.value === null) return ''
  const m = Math.floor(remainSeconds.value / 60)
  const s = remainSeconds.value % 60
  return `${m}:${String(s).padStart(2, '0')}`
})

/**
 * 截止时刻的钟点（17:36）。
 *
 * <p>直接截服务端下发的墙上时间，而不是 `new Date()` 再格式化 ——
 * 后者会把**本机时区**和本机时钟一起混进来，跨时区或时钟不准时显示的钟点就是错的。
 */
const expireClock = computed(() => {
  const raw = data.value.expireAt
  return raw && String(raw).length >= 16 ? String(raw).slice(11, 16) : ''
})

const expired = computed(() => remainSeconds.value !== null && remainSeconds.value <= 0)
</script>

<template>
  <DayPlan v-if="type === 'trip_plan'" :initial="data.plan" />
  <BookingIssue v-else-if="type === 'booking_issue' || (expired && ['ticket_preview','dining_preview'].includes(type))" :card="card" />
  <div v-else-if="type === 'ticket_preview'" class="tool-card ticket">
    <div class="card-head">
      <img class="ticket-thumb" src="/scenery/buddha.jpg" alt="" />
      <div class="head-text">
        <strong>门票预订</strong>
        <span class="sub">灵山胜境 · {{ data.visitDate }}</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.visitorType }} × {{ data.count }}</span>
        <span class="price">¥{{ data.totalPrice }}</span>
      </div>


      <div v-if="data.stockNote" class="row">
        <span class="label">当天余票</span>
        <span class="stock-note">{{ data.stockNote }}</span>
      </div>
      <details v-if="data.priceBasis || data.unitPrice" class="basis"><summary>票价说明</summary>{{ data.priceBasis || (data.unitPrice + " 元 / 人") }}</details>
    </div>
    <div class="card-actions">
      <button class="btn primary" type="button" @click="confirmPreview">确认预订</button>
      <button class="btn ghost" type="button" @click="act('再想想', '这个先不订了，帮我取消预览')">再想想</button>
    </div>
  </div>

  <!-- 门票订单 -->
  <div v-else-if="type === 'ticket_order'" class="tool-card ticket">
    <div class="card-head">
      <img class="ticket-thumb" src="/scenery/buddha.jpg" alt="" />
      <div class="head-text">
        <strong>{{ orderTitle }}</strong>
        <span class="sub">订单号 {{ data.orderId }}</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.visitorType }} × {{ data.count }}</span>
        <span class="price">¥{{ data.totalPrice }}</span>
      </div>
      <div class="row"><span class="label">游玩日期</span><span>{{ data.visitDate }}</span></div>
      <div v-if="data.createdAt" class="row"><span class="label">下单时间</span><span>{{ data.createdAt }}</span></div>
      <div class="row">
        <span class="label">支付状态</span>
        <span :class="{ warn: isUnpaid }">{{ data.payStatusLabel || statusMeta?.text || '—' }}</span>
      </div>
    </div>
    <p v-if="isUnpaid && !expired" class="pay-hint">
      请在 <strong>{{ expireClock }}</strong> 前完成支付
      <span v-if="remainText">· 还剩 {{ remainText }}</span>
    </p>
    <p v-else-if="isUnpaid && expired" class="pay-hint expired">
      订单已超时取消，票额已退回。想要的话可以再订一次。
    </p>
    <div v-if="data.status === 'CONFIRMED'" class="card-actions">
      <button v-if="isUnpaid && !expired" class="btn primary grow" type="button" @click="pay(data.orderId)">
        去支付 ¥{{ data.totalPrice }}
      </button>
      <button v-else-if="expired" class="btn primary grow" type="button" @click="rebook">
        重新预订
      </button>
      <button class="btn ghost danger" type="button" @click="cancelTicket">取消订单</button>
    </div>
  </div>

  <!-- Agent 发起的支付（payOrder 工具）：面板由前端弹出，这里只给一个入口兜底 -->
  <div v-else-if="type === 'pay_order'" class="tool-card pay-order">
    <div class="card-head">
      <span class="card-icon"><Wallet /></span>
      <div class="head-text">
        <strong>待支付的订单</strong>
        <span class="sub">订单号 {{ data.orderId }}</span>
      </div>
      <span class="badge pending">待支付</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.subject || '门票订单' }}</span>
        <span class="price">¥{{ data.amount }}</span>
      </div>
    </div>
    <div class="card-actions">
      <button class="btn primary grow" type="button" @click="pay(data.orderId)">
        打开支付面板
      </button>
    </div>
  </div>

  <!-- 待支付列表（listUnpaidOrders 工具） -->
  <div v-else-if="type === 'unpaid_list'" class="tool-card unpaid-list">
    <div class="card-head">
      <span class="card-icon"><Wallet /></span>
      <div class="head-text">
        <strong>待支付订单</strong>
        <span class="sub">共 {{ data.count || data.orders?.length || 0 }} 笔</span>
      </div>
    </div>
    <div v-if="!data.orders?.length" class="empty-orders">
      没有待支付的订单，都可以放心入园。
    </div>
    <div v-for="o in data.orders" :key="o.orderId" class="order-row">
      <div>
        <strong>{{ o.title }}</strong>
        <p>{{ o.visitDate }} · ¥{{ o.amount }} · {{ o.orderId }}</p>
      </div>
      <button class="btn mini" type="button" @click="pay(o.orderId)">去支付</button>
    </div>
  </div>

  <!-- 餐厅预览 -->
  <div v-else-if="type === 'dining_preview'" class="tool-card dining">
    <div class="card-head">
      <span class="card-icon"><Bowl /></span>
      <div class="head-text">
        <strong>餐厅预约</strong>
        <span class="sub">{{ data.restaurantName }}</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.date }} {{ data.time }}</span>
        <span class="price">{{ data.partySize }} 位</span>
      </div>
      <div class="row"><span class="label">位置</span><span>{{ data.area }}</span></div>
      <div class="row"><span class="label">菜系</span><span>{{ data.cuisine }} · 人均 ¥{{ data.avgPrice }}</span></div>
    </div>
    <div class="card-actions">
      <button class="btn primary" type="button" @click="confirmPreview">确认预约</button>
      <button class="btn ghost" type="button" @click="act('换一家', '这家先不约了，帮我看看别的餐厅')">换一家</button>
    </div>
  </div>

  <!-- 餐厅预约单 -->
  <div v-else-if="type === 'dining_reservation'" class="tool-card dining">
    <div class="card-head">
      <span class="card-icon"><Bowl /></span>
      <div class="head-text">
        <strong>{{ data.status === 'CANCELLED' ? '预约已取消' : '预约成功' }}</strong>
        <span class="sub">预约号 {{ data.reservationId }}</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.restaurantName }}</span>
        <span class="price">{{ data.partySize }} 位</span>
      </div>
      <div class="row"><span class="label">时间</span><span>{{ data.date }} {{ data.time }}</span></div>
      <div class="row"><span class="label">下单时间</span><span>{{ data.createdAt }}</span></div>
    </div>
    <div v-if="data.status === 'CONFIRMED'" class="card-actions">
      <button class="btn ghost danger" type="button" @click="cancelReservation">取消预约</button>
    </div>
  </div>

  <!-- 导航卡片 -->
  <div v-else-if="type === 'navigation'" class="tool-card navigation">
    <div class="card-head">
      <span class="card-icon"><Location /></span>
      <div class="head-text">
        <strong>{{ data.facilityType ? '最近' + data.facilityType : '路线导航' }}</strong>
        <span class="sub">{{ data.from }} → {{ data.to }}</span>
      </div>
      <span class="badge route">约 {{ data.distanceMeters }} 米 · {{ data.walkMinutes }} 分钟</span>
    </div>

    <ParkRoutePreview v-if="parkId(data.from)>=0 && parkId(data.to)>=0" :from="data.from" :to="data.to"/>
    <div v-else class="map-wrap">
      <small>园内示意路线 · 仅供参考</small>
      <svg viewBox="0 0 320 180" class="mini-map" role="img" :aria-label="`${data.from} 到 ${data.to} 的路线图`">
        <defs>
          <linearGradient :id="mapBgId" x1="0" y1="0" x2="1" y2="1">
            <stop offset="0%" stop-color="#f4f5f6" />
            <stop offset="100%" stop-color="#f4f5f6" />
          </linearGradient>
        </defs>
        <rect x="0" y="0" width="320" height="180" rx="12" :fill="`url(#${mapBgId})`" />
        <g stroke="#dedfe3" stroke-width="1">
          <path d="M0 48 H320 M0 96 H320 M0 144 H320 M80 0 V180 M160 0 V180 M240 0 V180" />
        </g>
        <path v-if="pathD" :d="pathD" fill="none" stroke="#191A1C" stroke-width="4"
              stroke-linecap="round" stroke-linejoin="round" opacity="0.18" />
        <path v-if="pathD" :d="pathD" fill="none" stroke="#191A1C" stroke-width="2.2"
              stroke-linecap="round" stroke-linejoin="round" stroke-dasharray="6 4" />
        <circle v-if="startPoint" :cx="startPoint.sx" :cy="startPoint.sy" r="5" fill="#FFFFFF"
                stroke="#191A1C" stroke-width="2" />
        <circle v-if="endPoint" :cx="endPoint.sx" :cy="endPoint.sy" r="6" fill="#191A1C" />
        <circle v-if="endPoint" :cx="endPoint.sx" :cy="endPoint.sy" r="11" fill="none"
                stroke="#191A1C" stroke-width="1" opacity="0.35" />
        <text v-if="startPoint" :x="startPoint.sx + 8" :y="startPoint.sy - 8"
              font-size="9" fill="#3D4F47" stroke="#f4f5f6" stroke-width="3"
              paint-order="stroke">{{ startPoint.name }}</text>
        <text v-if="endPoint" :x="endPoint.sx - 8" :y="endPoint.sy - 10"
              font-size="9" fill="#191A1C" stroke="#f4f5f6" stroke-width="3"
              paint-order="stroke" text-anchor="end">{{ endPoint.name }}</text>
      </svg>
    </div>


    <ol class="route-steps">
      <li v-for="(s, i) in data.steps" :key="i">{{ s }}</li>
    </ol>
  </div>

  <!-- 餐厅列表 -->
  <div v-else-if="type === 'restaurant_list'" class="tool-card restaurant-list">
    <div class="card-head">
      <span class="card-icon"><Bowl /></span>
      <div class="head-text">
        <strong>景区餐厅</strong>
        <span class="sub">共 {{ data.restaurants?.length || 0 }} 家</span>
      </div>
    </div>
    <div class="restaurant-grid">
      <div v-for="r in data.restaurants" :key="r.id" class="restaurant-item">
        <div class="restaurant-top">
          <strong>{{ r.name }}</strong>
          <span class="rating">★ {{ r.rating }}</span>
        </div>
        <p class="restaurant-meta">{{ r.area }} · {{ r.cuisine }} · 人均 ¥{{ r.avgPrice }}</p>
        <p class="restaurant-feature">{{ r.feature }}</p>
        <button class="btn mini" type="button"
                @click="act('预约这家', `帮我预约${r.name}，明天中午12点，2位`, true)">预约这家</button>
      </div>
    </div>
  </div>

  <!-- 我的订单 -->
  <div v-else-if="type === 'order_list'" class="tool-card order-list">
    <div class="card-head">
      <span class="card-icon"><Document /></span>
      <div class="head-text">
        <strong>我的订单</strong>
        <span class="sub">门票 {{ data.tickets?.length || 0 }} · 预约 {{ data.reservations?.length || 0 }}</span>
      </div>
    </div>
    <div v-if="!data.tickets?.length && !data.reservations?.length" class="empty-orders">
      还没有订单，试试对导游说「帮我订两张明天的成人票」。
    </div>
    <div v-for="o in data.tickets" :key="o.orderId" class="order-row">
      <div>
        <strong>🎫 {{ o.visitorType }} × {{ o.count }}</strong>
        <p>{{ o.visitDate }} · ¥{{ o.totalPrice ?? o.amount }} · {{ o.orderId }}</p>
      </div>
      <span class="badge" :class="o.status === 'CANCELLED' ? 'muted' : (o.payStatus === 'UNPAID' ? 'pending' : 'ok')">
        {{ o.status === 'CANCELLED' ? '已取消' : (o.payStatusLabel || '已出票') }}
      </span>
    </div>
    <div v-for="r in data.reservations" :key="r.reservationId" class="order-row">
      <div>
        <strong>🍵 {{ r.restaurantName }}</strong>
        <p>{{ r.date }} {{ r.time }} · {{ r.partySize }} 位 · {{ r.reservationId }}</p>
      </div>
      <span class="badge" :class="r.status === 'CONFIRMED' ? 'ok' : 'muted'">
        {{ r.status === 'CONFIRMED' ? '已预约' : '已取消' }}
      </span>
    </div>
  </div>

  <!-- 园内二消合单预览（S-01）：多个小项目合成一单，出单后共用一个核销码 -->
  <div v-else-if="type === 'secondary_preview'" class="tool-card secondary">
    <div class="card-head">
      <span class="card-icon"><Ticket /></span>
      <div class="head-text">
        <strong>园内项目合单</strong>
        <span class="sub">共 {{ data.lines?.length || 0 }} 项 · 待确认</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div class="card-body">
      <div v-for="(line, i) in data.lines" :key="i" class="row">
        <span class="label">{{ line.name }} × {{ line.qty }}</span>
        <span>¥{{ line.subtotal }}</span>
      </div>
      <div class="row main-row">
        <span class="label">合计 · 一次付清</span>
        <span class="price">¥{{ data.totalPrice }}</span>
      </div>
    </div>
    <p class="one-code-hint">
      出单后这 {{ data.lines?.length || 0 }} 项共用<strong>一个核销码</strong>，观光车、讲解器、素斋各处出示同一个码就行。
    </p>
    <div class="card-actions">
      <button class="btn primary" type="button" @click="confirmPreview">确认下单</button>
      <button class="btn ghost" type="button" @click="act('换个组合', '这些先不买，帮我看看还有别的园内项目')">换个组合</button>
    </div>
  </div>

  <!-- 一码通凭证（已出码）：一个码核销多个项目 -->
  <div v-else-if="type === 'secondary_pass'" class="tool-card secondary">
    <div class="card-head">
      <span class="card-icon"><Ticket /></span>
      <div class="head-text">
        <strong>园内一码通</strong>
        <span class="sub">通票号 {{ data.passId }}</span>
      </div>
      <span v-if="statusMeta" class="badge" :class="statusMeta.cls">{{ statusMeta.text }}</span>
    </div>
    <div v-if="!isUnpaid && data.status === 'CONFIRMED'" class="code-box">
      <span class="code-label">核销码 · 园内通用</span>
      <strong class="code-value">{{ data.code }}</strong>
    </div>
    <div class="card-body">
      <div v-for="(line, i) in data.lines" :key="i" class="row">
        <span class="label">{{ line.name }} × {{ line.qty }}</span>
        <span>¥{{ line.subtotal }}</span>
      </div>
      <div class="row main-row">
        <span class="label">合计</span>
        <span class="price">¥{{ data.totalPrice }}</span>
      </div>
      <div class="row">
        <span class="label">支付状态</span>
        <span :class="{ warn: isUnpaid }">{{ data.payStatusLabel || statusMeta?.text || '—' }}</span>
      </div>
      <div v-if="data.validUntil" class="row muted-line">
        <span class="label">有效期</span>
        <span>今天 {{ String(data.validUntil).slice(11, 16) }} 前有效</span>
      </div>
    </div>
    <p v-if="isUnpaid && !expired" class="pay-hint">
      请在 <strong>{{ expireClock }}</strong> 前完成支付
      <span v-if="remainText">· 还剩 {{ remainText }}</span>
    </p>
    <p v-else-if="isUnpaid && expired" class="pay-hint expired">
      支付超时，这张通票已作废。想要的话让我重新出一张。
    </p>
    <div v-if="data.status === 'CONFIRMED'" class="card-actions">
      <button v-if="isUnpaid && !expired" class="btn primary grow" type="button" @click="payPass">
        去支付 ¥{{ data.totalPrice }}
      </button>
      <button class="btn ghost danger" type="button" @click="cancelPass">取消通票</button>
    </div>
  </div>

  <!-- 投诉 / 失物受理单（§6.4）：只承诺「受理到哪一步」，不替景区下结论 -->
  <div v-else-if="type === 'support_ticket'" class="tool-card support">
    <div class="card-head">
      <span class="card-icon"><Service /></span>
      <div class="head-text">
        <strong>{{ data.typeLabel || (data.type === 'LOST' ? '失物登记' : '投诉受理') }}</strong>
        <span class="sub">单号 {{ data.ticketId }}</span>
      </div>
      <span v-if="data.statusLabel" class="badge ok">{{ data.statusLabel }}</span>
    </div>
    <div class="card-body">
      <div class="row main-row">
        <span class="label">{{ data.title }}</span>
      </div>
      <div v-if="data.place" class="row"><span class="label">地点</span><span>{{ data.place }}</span></div>
      <div v-if="data.dueAt" class="row"><span class="label">承诺回复</span><span>{{ data.dueAt }}</span></div>
    </div>
    <ol v-if="data.steps?.length" class="support-steps">
      <li v-for="(s, i) in data.steps" :key="i">{{ s }}</li>
    </ol>
    <div class="card-actions">
      <button class="btn ghost" type="button" @click="act('查进度', '我的投诉和失物登记现在是什么状态？')">
        查进度
      </button>
    </div>
  </div>

  <!-- 票型组合（S-05）：按同行人分档算「怎么买最划算」 -->
  <div v-else-if="type === 'ticket_plan'" class="tool-card plan">
    <div class="card-head">
      <span class="card-icon"><Ticket /></span>
      <div class="head-text">
        <strong>最优购票方案</strong>
        <span class="sub">合计 ¥{{ data.total }}</span>
      </div>
      <span v-if="data.saving > 0" class="badge ok">省 ¥{{ data.saving }}</span>
    </div>
    <div class="card-body">
      <div v-for="(line, i) in data.lines" :key="i" class="row">
        <span class="label">{{ line.label }} × {{ line.count }}</span>
        <span>{{ line.subtotal > 0 ? '¥' + line.subtotal : '免票' }}</span>
      </div>
      <div v-if="data.baselineTotal" class="row muted-line">
        <span class="label">如果全买成人票</span>
        <span>¥{{ data.baselineTotal }}</span>
      </div>
    </div>
    <ul v-if="data.notes?.length" class="plan-notes">
      <li v-for="(note, i) in data.notes" :key="i">{{ note }}</li>
    </ul>
    <div class="card-actions">
      <button class="btn primary" type="button" @click="act('按这个方案订', '就按你算的这个方案帮我订票', true)">
        按这个方案订
      </button>
    </div>
  </div>
</template>

<style scoped>
.tool-card {
  margin-top: 12px;
  width: 100%;
  border: 1px solid var(--color-line);
  border-radius: 14px;
  background: var(--color-surface);
  box-shadow: none;
  overflow: hidden;
  animation: card-in var(--dur-base) var(--ease-out);
}

@keyframes card-in {
  from { opacity: 0; transform: translateY(6px) scale(0.985); }
  to   { opacity: 1; transform: translateY(0) scale(1); }
}

.card-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 13px 15px;
  background:var(--color-bg-tint);
  border-bottom: 1px solid var(--color-line);
}

.card-icon svg {width:20px;color:var(--color-brand)}
.ticket-thumb {width:58px;height:50px;object-fit:cover;border-radius:8px}
.basis {font-size:13px;color:var(--color-muted-text);padding:5px 0}
.ticket .card-actions {border-top:1px dashed var(--color-line-strong)}
.card-actions {flex-wrap:wrap}
.card-actions .btn {border-radius:10px;min-height:40px;padding:8px 14px}
.card-icon {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: var(--color-brand-soft);
  font-size: 18px;
}

.head-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.head-text strong {
  font-size: var(--text-sm);
  color: var(--color-ink);
  font-weight: 600;
}

.sub {
  font-size: var(--text-xs);
  color: var(--color-muted-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.badge {
  margin-left: auto;
  flex-shrink: 0;
  padding: 3px 9px;
  border-radius: var(--radius-full);
  font-size: 11px;
  line-height: 1.5;
}

.badge.pending { background: var(--color-accent-soft); color: var(--color-accent); }
.badge.ok      { background: var(--color-brand-soft); color: var(--color-brand); }
.badge.muted   { background: var(--color-bg-tint); color: var(--color-muted-text); }
.badge.route   { background: var(--color-brand); color: #fff; }

.card-body {
  padding: 12px 15px 6px;
}

.row {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  padding: 4px 0;
  font-size: var(--text-sm);
  color: var(--color-ink-soft);
}

.row .label { color: var(--color-muted-text); flex-shrink: 0; }

.main-row {
  align-items: baseline;
  padding-bottom: 6px;
}

.main-row .label {
  font-size: var(--text-base);
  color: var(--color-ink);
  font-weight: 600;
}

.price {
  font-size: 19px;
  font-weight: 650;
  color: var(--color-brand);
  font-variant-numeric: tabular-nums;
}

.muted-line {
  font-size: var(--text-xs);
  color: var(--color-muted-text);
}

.card-actions {
  display: flex;
  gap: 8px;
  padding: 10px 15px 15px;
}

.btn {
  position: relative;
  border: 1px solid transparent;
  border-radius: var(--radius-full);
  padding: 8px 18px;
  font-family: var(--font-body);
  font-size: var(--text-sm);
  cursor: pointer;
  transition: all var(--dur-fast) ease-out;
}

/* 视觉尺寸不变，命中区扩到 44×44：卡片按钮实测只有 26~34px 高，
   游客在景区边走边点很容易点空（iOS HIG / WCAG 2.2 都要求 44）。 */
.btn::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 100%;
  height: 44px;
  min-width: 44px;
  transform: translate(-50%, -50%);
}

.btn.primary {
  background: var(--color-brand);
  color: #fff;
}

.btn.primary:hover { background: var(--color-brand-hover); transform: translateY(-1px); }

.btn.ghost {
  background: transparent;
  border-color: var(--color-line-strong);
  color: var(--color-ink-soft);
}

.btn.ghost:hover { border-color: var(--color-ink-soft); }

.btn.ghost.danger { color: var(--color-danger); }
.btn.ghost.danger:hover { border-color: var(--color-danger); background: var(--color-danger-soft); }

.btn.primary.grow { flex: 1; }

/* 待支付提示：用强调色，但不用红色 —— 这不是错误，只是还差一步 */
.pay-hint {
  margin: 0 15px 6px;
  padding: 8px 11px;
  border-radius: 10px;
  background: var(--color-accent-soft);
  color: var(--color-accent);
  font-size: 11px;
  line-height: 1.6;
}

.row .warn { color: var(--color-accent); font-weight: 600; }

.pay-hint.expired {
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
}

/* 票型组合卡：说明行用小字，别和金额抢注意力 */
.plan-notes {
  margin: 0;
  padding: 0 18px 12px 30px;
  font-size: var(--text-xs);
  color: var(--color-muted-text);
  line-height: 1.7;
}

.plan-notes li {
  margin: 2px 0;
}

.order-row .btn.mini {
  flex-shrink: 0;
  margin-top: 0;
}

.map-wrap {
  padding: 10px 12px 2px;
}

.mini-map {
  width: 100%;
  height: auto;
  display: block;
  border-radius: 12px;
}

.route-steps {
  margin: 6px 0 0;
  padding: 0 18px 15px 30px;
  font-size: var(--text-xs);
  color: var(--color-ink-soft);
  line-height: 1.7;
}

.route-steps li { margin: 2px 0; }

.restaurant-grid {
  display: grid;
  gap: 10px;
  padding: 12px 15px 15px;
}

.restaurant-item {
  padding: 10px 12px;
  border: 1px solid var(--color-line);
  border-radius: 10px;
  background: #FCFDFC;
}

.restaurant-top {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: var(--text-sm);
  color: var(--color-ink);
}

.rating { color: var(--color-accent); font-size: var(--text-xs); }

.restaurant-meta, .restaurant-feature {
  margin: 4px 0 0;
  font-size: var(--text-xs);
  color: var(--color-muted-text);
  line-height: 1.6;
}

.btn.mini {
  margin-top: 8px;
  padding: 5px 12px;
  font-size: var(--text-xs);
  background: var(--color-brand-soft);
  color: var(--color-brand);
}

.btn.mini:hover { background: var(--color-brand); color: #fff; }

.order-list { padding-bottom: 6px; }

.empty-orders {
  padding: 14px 15px 18px;
  font-size: var(--text-xs);
  color: var(--color-muted-text);
}

.order-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 10px 15px;
  border-top: 1px solid var(--color-line);
}

.order-row strong { font-size: var(--text-sm); color: var(--color-ink); }

.order-row p {
  margin: 3px 0 0;
  font-size: var(--text-xs);
  color: var(--color-muted-text);
}

/* ── 余票（§8.3 #4）：只在余票紧张时出现，所以用告警色而不是普通灰 ── */
.stock-note {
  color: var(--color-accent);
}

/* ── 一码通（S-01）── */
.one-code-hint {
  margin: 0;
  padding: 0 15px 4px;
  font-size: var(--text-xs);
  line-height: 1.65;
  color: var(--color-muted-text);
}

.one-code-hint strong { color: var(--color-ink); }

.code-box {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 12px 15px 4px;
  padding: 12px 14px;
  border: 1px dashed var(--color-brand);
  border-radius: 12px;
  background: var(--color-brand-soft);
  text-align: center;
}

.code-label {
  font-size: 10px;
  letter-spacing: 0.08em;
  color: var(--color-muted-text);
}

/* 核销码要能被人对着念、对着扫：等宽 + 拉开字距，别用花哨字体 */
.code-value {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 19px;
  letter-spacing: 0.12em;
  color: var(--color-brand);
  font-variant-numeric: tabular-nums;
}

/* ── 投诉 / 失物受理单（§6.4）── */
.support-steps {
  margin: 0;
  padding: 0 15px 8px 32px;
  font-size: var(--text-xs);
  line-height: 1.75;
  color: var(--color-muted-text);
}
</style>
