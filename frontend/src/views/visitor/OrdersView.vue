<script setup>
import { openMap } from '@/utils/park'
import DayPlan from '@/components/chat/DayPlan.vue'
import { useItinerary } from '@/stores/itinerary'
import { useChatStore } from '@/stores/chat'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { goTo } from '@/utils/nav'
import { ElMessageBox } from 'element-plus'
import { useOrdersStore } from '@/stores/orders'
import { useUserStore } from '@/stores/user'
import {
  expireAtOf,
  isExpired as isExpiredServer,
  remainText as remainTextServer,
  serverNow,
  syncServerTime,
} from '@/utils/serverTime'

/**
 * 订单 Tab。
 *
 * 排序不是按时间倒序，而是按「用户此刻该做什么」排：待支付永远在最上面。
 * 演示时这一点很关键 —— 观众一眼就能看到「有 1 笔还没付」。
 */
const store = useOrdersStore()
const userStore = useUserStore()
const router = useRouter()
const trip = useItinerary()
const plannerOpen = ref(false)
const chat = useChatStore()
function plan() {
  if (chat.loading || !trip.items.length) return
  chat.sendTextMessage('我想去这些地方或看演出：'+trip.items.join('、')+'。请按场次时间规划游览路线，提醒我时间冲突，不要下单。')
  goTo(router, '/chat')
}

/**
 * 订单页必须登录。
 *
 * 订单的归属键是 customerKey：登录后是 user:{id}，游客态是浏览器本地凭证。
 * 让游客看到订单，等于承诺了一个换设备就消失的「订单本」——
 * 对一个真正要办行程的产品来说，这比直接要求登录更糟。
 */
const loggedIn = computed(() => userStore.isLoggedIn())

function openAuth() {
  userStore.requireLogin('登录后查看订单', () => goTo(router, '/orders'))
}

/**
 * 倒计时基准是**服务端时间**（方案 §8.3 #5）。
 *
 * <p>改前用 `Date.now()`：演示机（模拟器）时钟和宿主机不同步时，
 * 订单页会显示「剩余 12:40」而服务端其实只剩 3 分钟，游客点支付才发现窗口已关。
 * 现在「现在几点」来自 {@code serverNow()}（已按 /api/time 校正），
 * 截止时刻来自后端下发的 `expireAtMs` —— 两个都是绝对时刻，与本机时钟无关。
 */
const now = ref(serverNow())
let timer = null
/** 倒计时归零后只自动刷新一次，避免每秒都打接口 */
let autoRefreshed = false

onMounted(() => {
  syncServerTime().then(() => { now.value = serverNow() })
  if (loggedIn.value) store.load()
  timer = setInterval(() => {
    now.value = serverNow()
    // 待支付订单刚过期：后端会在 30 秒内扫描关单，这里先刷一次让用户立刻看到「已关闭」
    if (!autoRefreshed) {
      const expired = unpaid.value.some((o) => isExpiredServer(expireAtOf(o)))
      if (expired) {
        autoRefreshed = true
        store.load()
      }
    }
  }, 1000)
})
onUnmounted(() => { if (timer) clearInterval(timer) })

const unpaid = computed(() => store.tickets.filter((t) => t.payStatus === 'UNPAID'))
const paidTickets = computed(() => store.tickets.filter((t) => t.payStatus !== 'UNPAID'))
const isEmpty = computed(() => !store.tickets.length && !store.reservations.length
  && !store.passes.length)

function remainTextOf(item) {
  return remainTextServer(expireAtOf(item))
}

function isUrgentOf(item) {
  const end = expireAtOf(item)
  if (!end) return false
  return end - serverNow() < 120000 && end > serverNow()
}

async function askCancel(item) {
  const isTicket = item.type === 'ticket'
  const isPass = item.type === 'pass'
  const label = isTicket ? `门票订单 ${item.orderId}`
    : isPass ? `园内通票 ${item.code}` : `餐厅预约 ${item.reservationId}`
  try {
    await ElMessageBox.confirm(
      isTicket
        ? '取消后票额退回，这笔订单的支付窗口会同时关闭。'
        : isPass
          ? '取消后这张核销码作废，园内各处都不能再核销了。'
          : '取消后座位会释放给其他游客。',
      `取消${label}？`,
      { confirmButtonText: '确认取消', cancelButtonText: '先不取消', type: 'warning' }
    )
  } catch {
    return
  }
  await store.cancelOrder(isTicket ? item.orderId : (isPass ? item.passId : item.reservationId))
}
</script>

<template>
  <div class="page">
    <header class="page-head">
      <div class="head-text">
        <p class="eyebrow">灵山胜境 · 游园计划</p>
        <h1 class="title">我的行程</h1>
      </div>
      <button v-if="loggedIn" class="icon-btn" type="button" aria-label="刷新订单" @click="store.load()">
        <svg viewBox="0 0 24 24" width="18" height="18" fill="none">
          <path d="M20 12a8 8 0 1 1-2.4-5.7M20 4.5V9h-4.5" stroke="currentColor" stroke-width="1.7"
                stroke-linecap="round" stroke-linejoin="round" />
        </svg>
      </button>
    </header>

    <div class="page-scroll">
      <section class="draft">
        <img src="/scenery/avenue.jpg" alt="林间远眺灵山大佛"/>
        <header>游园清单<button @click="goTo(router,'/spot')">＋ 添加景点或演出</button></header>
        <p v-if="!trip.items.length">先选想去的地方，再让导游安排路线。</p>
        <div class="waypoint" v-for="(item,i) in trip.items" :key="item">
          <span>{{ i+1 }}　{{ item }}</span>
          <button v-if="i" @click="trip.moveUp(i)">上移</button>
          <button @click="trip.toggle(item)">移除</button>
        </div>
        <button v-if="trip.items.length" class="route" @click="openMap(router,['游客中心', ...trip.items, '游客中心'])">地图预览清单</button>
        <button class="route" @click="plannerOpen=!plannerOpen">{{ plannerOpen ? '收起条件' : '按时间规划行程' }}</button>
        <button v-if="trip.items.length" class="route" :disabled="chat.loading" @click="plan">{{ chat.loading ? '导游正在回复…' : '请导游规划路线' }}</button>
        <p>清单仅保存在当前标签页，不代表预约成功。</p>
      </section>
      <DayPlan v-if="plannerOpen" :key="trip.items.join('|')" :items="trip.items"/>
      <template v-else-if="trip.saved">
        <h2 class="group-title">已保存的计划</h2>
        <DayPlan :initial="trip.saved" :items="trip.items"/>
      </template>
      <h2 class="group-title">预订与订单</h2>
      <p v-if="loggedIn && store.loadError" class="hint-line">订单暂时无法更新，请点右上角刷新。</p>
      <div v-if="!loggedIn" class="gate">

        <p class="gate-title">查看门票与预约</p>
        <p class="gate-sub">可使用临时身份体验预订和模拟支付</p>
        <button class="btn primary wide" type="button" @click="openAuth">登录或一键体验</button>
      </div>

      <template v-else>
        <p v-if="store.loading && isEmpty" class="hint-line">正在读取订单…</p>

      <!-- 待支付：永远置顶 -->
      <section v-if="unpaid.length" class="group">
        <h2 class="group-title">
          待支付
          <span class="pill">{{ unpaid.length }}</span>
        </h2>

        <article v-for="o in unpaid" :key="o.orderId" class="order-card pending">
          <div class="card-top">
            <div class="card-text">
              <strong>{{ o.title }}</strong>
              <p>{{ o.visitDate }} · 订单 {{ o.orderId }}</p>
            </div>
            <span class="amount">¥{{ o.amount }}</span>
          </div>
          <div class="pending-row">
            <span class="countdown" :class="{ urgent: isUrgentOf(o) }">
              剩余 {{ remainTextOf(o) }}，超时自动关单
            </span>
            <div class="pending-actions">
              <button class="btn ghost" type="button" @click="askCancel(o)">取消</button>
              <button class="btn primary" type="button" @click="store.startPay(o.orderId)">去支付</button>
            </div>
          </div>
        </article>
      </section>

      <!-- 门票 -->
      <section v-if="paidTickets.length" class="group">
        <h2 class="group-title">门票</h2>
        <article v-for="o in paidTickets" :key="o.orderId" class="order-card">
          <div class="card-top">
            <div class="card-text">
              <strong>{{ o.title }}</strong>
              <p>{{ o.visitDate }} · ¥{{ o.amount }}</p>
              <p class="mono">{{ o.orderId }}</p>
            </div>
            <span class="status" :class="o.status === 'CONFIRMED' ? 'ok' : 'muted'">
              {{ o.status === 'CANCELLED' ? '已取消' : (o.payStatusLabel || '已确认') }}
            </span>
          </div>
          <div v-if="o.status === 'CONFIRMED'" class="card-actions">
            <button class="btn ghost danger" type="button" @click="askCancel(o)">取消订单</button>
          </div>
        </article>
      </section>

      <!-- 餐厅预约 -->
      <section v-if="store.reservations.length" class="group">
        <h2 class="group-title">餐厅预约</h2>
        <article v-for="r in store.reservations" :key="r.reservationId" class="order-card">
          <div class="card-top">
            <div class="card-text">
              <strong>{{ r.restaurantName }}</strong>
              <p>{{ r.date }} {{ r.time }} · {{ r.partySize }} 位</p>
              <p class="mono">{{ r.reservationId }}</p>
            </div>
            <span class="status" :class="r.status === 'CONFIRMED' ? 'ok' : 'muted'">
              {{ r.status === 'CONFIRMED' ? '已预约' : '已取消' }}
            </span>
          </div>
          <div v-if="r.status === 'CONFIRMED'" class="card-actions">
            <button class="btn ghost danger" type="button" @click="askCancel(r)">取消预约</button>
          </div>
        </article>
      </section>

      <!-- 园内二消通票（S-01）：和门票同属「我的订单」，核销码要在这里也看得到 ——
             游客走到观光车站掏手机，打开的是订单页而不是聊天记录 -->
      <section v-if="store.passes.length" class="group">
        <h2 class="group-title">
          园内通票
          <span class="pill">{{ store.passes.length }}</span>
        </h2>
        <article v-for="p in store.passes" :key="p.passId" class="order-card"
                 :class="{ pending: p.payStatus === 'UNPAID' }">
          <div class="card-top">
            <div class="card-text">
              <strong>{{ p.title }}</strong>
              <p>{{ p.lineText }}</p>
              <p class="mono">{{ p.passId }}</p>
            </div>
            <span class="status"
                  :class="p.status === 'CANCELLED' ? 'muted' : (p.payStatus === 'UNPAID' ? 'pending' : 'ok')">
              {{ p.status === 'CANCELLED' ? '已取消' : (p.payStatus === 'UNPAID' ? '待支付' : '待核销') }}
            </span>
          </div>
          <div v-if="p.payStatus !== 'UNPAID' && p.status === 'CONFIRMED'" class="code-row">
            <span class="code-label">核销码</span>
            <strong class="code-value">{{ p.code }}</strong>
            <span v-if="p.validUntil && p.status !== 'CANCELLED'" class="code-valid">
              今天 {{ String(p.validUntil).slice(11, 16) }} 前有效
            </span>
          </div>
          <div v-if="p.payStatus === 'UNPAID' && p.status === 'CONFIRMED'" class="pending-row">
            <span class="countdown" :class="{ urgent: isUrgentOf(p) }">
              剩余 {{ remainTextOf(p) }}，超时作废
            </span>
            <div class="pending-actions">
              <button class="btn ghost" type="button" @click="askCancel(p)">取消</button>
              <button class="btn primary" type="button" @click="store.startPay(p.passId)">去支付</button>
            </div>
          </div>
          <div v-else-if="p.status === 'CONFIRMED'" class="card-actions">
            <button class="btn ghost danger" type="button" @click="askCancel(p)">取消通票</button>
          </div>
        </article>
      </section>

      <div v-if="isEmpty && !store.loading && !store.loadError" class="empty">
        <p class="empty-title">还没有订单</p>
        <p class="empty-hint">回到「导游」里说一句「帮我订两张明天的成人票」，订单会出现在这里。</p>
        <button class="btn primary wide" type="button" @click="goTo(router, '/chat')">去问导游</button>
      </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--color-bg);
}

.page-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-shrink: 0;
  padding: calc(10px + env(safe-area-inset-top)) 16px 10px;
  border-bottom: 1px solid var(--color-line);
  background: var(--color-surface);
}

.eyebrow,
.head-text p {
  margin: 0;
  font-size: 10px;
  letter-spacing: 0.08em;
  color: var(--color-muted-text);
}

.title {
  margin: 2px 0 0;
  font-size: 19px;
  font-weight: 600;
  color: var(--color-ink);
}

.icon-btn {
  position: relative;
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border: 1px solid var(--color-line);
  border-radius: 50%;
  background: var(--color-surface);
  color: var(--color-ink-soft);
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

/* 34px 的视觉尺寸不变，命中区 44×44 */
.icon-btn::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.page-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 14px 24px;
}

.hint-line {
  margin: 0 0 12px;
  font-size: 11px;
  color: var(--color-muted-text);
}

.group {
  margin-bottom: 20px;
}

.group-title {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 10px;
  font-size: 13px;
  font-weight: 600;
  color: var(--color-ink);
}

.pill {
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: var(--color-accent-soft);
  color: var(--color-accent);
  font-size: 11px;
  line-height: 18px;
  text-align: center;
}

.order-card {
  padding: 13px 14px;
  margin-bottom: 10px;
  border: 1px solid var(--color-line);
  border-radius: 14px;
  background: var(--color-surface);
}

.order-card.pending {
  border-color: var(--color-accent);
  background: linear-gradient(180deg, #FFFCF4, var(--color-surface));
}

.card-top {
  display: flex;
  gap: 12px;
  justify-content: space-between;
}

.card-text {
  min-width: 0;
}

.card-text strong {
  font-size: 14px;
  color: var(--color-ink);
}

.card-text p {
  margin: 4px 0 0;
  font-size: 11.5px;
  color: var(--color-muted-text);
}

.mono {
  font-family: var(--font-mono);
}

.amount {
  flex-shrink: 0;
  font-size: 18px;
  font-weight: 650;
  color: var(--color-brand);
  font-variant-numeric: tabular-nums;
}

.status {
  flex-shrink: 0;
  height: fit-content;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
}

.status.ok {
  background: var(--color-brand-soft);
  color: var(--color-brand);
}

.status.muted {
  background: var(--color-line);
  color: var(--color-muted);
}

.pending-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 12px;
  padding-top: 11px;
  border-top: 1px dashed var(--color-line-strong);
}

.countdown {
  font-size: 11.5px;
  color: var(--color-muted-text);
  font-variant-numeric: tabular-nums;
}

.countdown.urgent {
  color: var(--color-danger);
}

.pending-actions {
  display: flex;
  gap: 8px;
}

.card-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 11px;
  padding-top: 10px;
  border-top: 1px solid var(--color-line);
}

.btn {
  border: 1px solid transparent;
  border-radius: 999px;
  font-family: var(--font-body);
  cursor: pointer;
  transition: all 160ms ease-out;
}

.btn.primary {
  height: 34px;
  padding: 0 18px;
  background: var(--color-brand);
  color: #fff;
  font-size: 13px;
}

.btn.primary:hover {
  background: var(--color-brand-hover);
}

.btn.primary.wide {
  width: 100%;
  height: 42px;
  margin-top: 16px;
  font-size: 14px;
}

.btn.ghost {
  height: 34px;
  padding: 0 14px;
  border-color: var(--color-line-strong);
  background: transparent;
  color: var(--color-ink-soft);
  font-size: 13px;
}

.btn.ghost.danger {
  color: var(--color-danger);
}

/* 一码通核销码（S-01）：订单页也要能直接出示，游客在观光车站掏手机看的就是这里 */
.code-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin: 0 14px 12px;
  padding: 10px 12px;
  border: 1px dashed var(--color-brand);
  border-radius: 10px;
  background: var(--color-brand-soft);
}

.code-label {
  font-size: 10px;
  letter-spacing: 0.06em;
  color: var(--color-muted-text);
}

.code-value {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 15px;
  letter-spacing: 0.08em;
  color: var(--color-brand);
  font-variant-numeric: tabular-nums;
}

.code-valid {
  margin-left: auto;
  font-size: 10.5px;
  color: var(--color-muted-text);
}

.empty {
  padding: 48px 20px 20px;
  text-align: center;
}

.empty-title {
  margin: 0;
  font-size: 16px;
  color: var(--color-ink);
}

.empty-hint {
  margin: 8px 0 0;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

/* ── 未登录的门槛 ── */
.gate {
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 12px 24px 20px;
  text-align: center;
}

.gate-mark {
  font-size: 34px;
  opacity: 0.55;
}

.gate-title {
  margin: 14px 0 0;
  font-size: 17px;
  color: var(--color-ink);
}

.gate-sub {
  margin: 8px 0 0;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--color-muted-text);
}
.draft {border:1px solid var(--color-line);margin:0 0 24px;background:white;border-radius:14px;overflow:hidden;padding-bottom:12px}
.draft img{width:100%;height:135px;object-fit:cover;object-position:center 20%}
.draft header,.waypoint{display:flex;align-items:center;justify-content:space-between;padding:0 12px 0 16px}
.draft header{font-weight:600;font-size:17px}
.draft button{border:0;background:transparent;min-height:44px;cursor:pointer;color:var(--color-brand);font-size:13px}
.waypoint {border-top:1px solid var(--color-line);font-size:14px}
.waypoint span{flex:1}
.waypoint button {min-width:44px}
.draft .route+.route{background:var(--color-bg-tint);color:var(--color-brand)}
.draft .route{background:var(--color-brand);color:white;width:calc(100% - 32px);margin:8px 16px;border-radius:10px;font-size:15px}
.draft p{color:var(--color-muted-text);font-size:12px;margin:5px 16px}
</style>