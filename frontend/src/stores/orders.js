import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import {
  cancelDemoOrder,
  confirmOrderPayment,
  getDemoOrders,
  prepareOrderPayment,
} from '@/api/demo'
import { useChatStore } from './chat'
import { syncServerTime } from '@/utils/serverTime'

/**
 * 支付失败把「后端在说什么」翻译成游客能听懂的话。
 *
 * <p><b>为什么这层必须有：</b> 支付失败原本只有一个泛化的「支付失败，请稍后重试」，
 * 而真正的原因（这单已经付过了 / 支付窗口关了 / 不是这个账号的单）后端是**说清楚了的**。
 * 前端把这句话丢掉，游客看到的就是「点了一下，什么都没发生」。
 *
 * <p>只翻译已知的几条；未知 message 原样展示 —— 截图报障时原文案比
 * 「发生未知错误」有用得多，也避免把工程词放大成一句看得懂却没用的话。
 */
const PAY_ERROR_TEXTS = {
  '该订单已经支付完成，不需要重复支付': '这单已经付过了，不用再付一次',
  '支付窗口已结束，订单已关闭，请重新下单': '这单的支付时间已经过了，订单已关闭，重新下一单就行',
  '无权操作该支付单（归属不匹配）': '这单不属于当前账号，请先登录原来的账号',
  '该订单的支付窗口已关闭，请重新下单': '支付时间已过，请重新下单',
}

/**
 * 取出后端真正说的那句话。
 *
 * <p>两种失败形状都要覆盖（见 `api/request.js`）：
 *   ① 业务错误 `code != 200` → `Promise.reject(new Error(data.message))`，消息在 `e.message`；
 *   ② HTTP 400 → 拦截器原样抛出 axios 错误，消息在 `e.response.data.message`。
 * 只读其中一种，就会在另一条路径上退回泛化文案。
 */
export function backendMessageOf(error) {
  return error?.response?.data?.message || error?.message || ''
}

/**
 * 把任意支付错误（原始 message 或已经翻译过的话术）收敛成展示文案。
 * 对已翻译的字符串是幂等的 —— 支付面板再调一次也不会变。
 */
export function friendlyPayError(raw, fallback = '') {
  const text = String(raw || '').trim()
  if (!text) return fallback
  if (PAY_ERROR_TEXTS[text]) return PAY_ERROR_TEXTS[text]
  // 「请求失败」是拦截器在没有 message 时的兜底，它什么也没告诉游客
  if (text === '请求失败') return fallback || '这次没能发起支付，请稍后再试一次'
  return text
}

/**
 * 订单与支付状态。
 *
 * 为什么支付面板是全局的：它既可能从对话里的订单卡片唤起，也可能从订单 Tab 唤起。
 * 如果每个页面各放一个面板，就会出现「支付成功后聊天里的卡片仍然是待支付」这种不一致。
 * 所以面板状态放这里，由 MobileLayout 统一渲染一份。
 */
export const useOrdersStore = defineStore('orders', () => {
  const tickets = ref([])
  const reservations = ref([])
  /** 园内二消通票（一码通）：和门票同属「我的订单」，只是核销方式不同 */
  const passes = ref([])
  /** 投诉 / 失物受理单（§6.4）：属于「我交过的服务单」，不进订单数 */
  const support = ref([])
  const unpaidCount = ref(0)
  const loading = ref(false)
  const loadedAt = ref(0)
  /** 服务端下发的时间戳：判断本地这份数据有多旧（也可当"数据版本"用） */
  const serverTime = ref(0)

  /** 支付面板 */
  const payOpen = ref(false)
  /** idle → paying → done / failed */
  const payPhase = ref('idle')
  const payError = ref('')
  const payment = ref(null)

  const hasOrders = computed(() => tickets.value.length + reservations.value.length > 0)

  /**
   * 业务键 → 订单视图的索引（方案 §8.3 #3「三处显示一致」的落点）。
   *
   * <p>对话卡片、订单页、「我的」页都要显示同一笔单子的状态。以前它们各自持有
   * 一份快照：卡片是生成那一刻的、订单页是接口返回那一刻的、我的页是数字统计。
   * 只要有一处刷新了，其余两处就开始说不同的话。
   *
   * <p>现在这三处都读这个索引 —— 它只有一份数据来源（`/api/demo/orders`），
   * 谁先把数据拉下来，另外两处立刻看到同一结果。
   */
  const byId = computed(() => {
    const map = {}
    for (const t of tickets.value) if (t.orderId) map[t.orderId] = t
    for (const r of reservations.value) if (r.reservationId) map[r.reservationId] = r
    for (const p of passes.value) if (p.passId) map[p.passId] = p
    return map
  })

  const unpaidTickets = computed(() => tickets.value.filter((t) => t.payStatus === 'UNPAID'))

  let generation = 0
  const loadError = ref(false)
  function clearOrders() {
    generation++
    tickets.value = []
    reservations.value = []
    passes.value = []
    support.value = []
    unpaidCount.value = loadedAt.value = serverTime.value = 0
    loading.value = loadError.value = false
    reset()
  }
  async function load() {
    const current = ++generation
    loadError.value = false
    loading.value = true
    try {
      const data = await getDemoOrders()
      if (current !== generation) return
      tickets.value = data?.tickets || []
      reservations.value = data?.reservations || []
      passes.value = data?.passes || []
      support.value = data?.support || []
      unpaidCount.value = data?.unpaidCount || 0
      serverTime.value = Number(data?.serverTime) || 0
      loadedAt.value = Date.now()
      // 顺手校准一次服务端时钟：订单页/卡片倒计时都依赖它。
      // 已经校准过时 syncServerTime 内部会复用上一次结果，不会重复打接口。
      syncServerTime()
    } catch {
      if (current === generation) loadError.value = true
    } finally {
      if (current === generation) loading.value = false
    }
  }

  /**
   * 唤起支付面板。
   *
   * 不直接用订单里带回来的 paymentId：那张单可能已经被关闭（超时/取消支付过），
   * 统一走 prepare 让后端决定「复用旧的 PENDING」还是「新建一张」，前端不猜。
   */
  async function startPay(orderId) {
    if (!orderId) return
    payError.value = ''
    payPhase.value = 'paying'
    payOpen.value = true
    payment.value = null
    try {
      const data = await prepareOrderPayment(orderId)
      payment.value = data
      payPhase.value = 'idle'
    } catch (e) {
      payPhase.value = 'failed'
      // 后端 message 原样交给游客话术层：这单已付/窗口已关/不是本账号的单，
      // 三种都能说清楚，不能让游客对着一个泛泛的「请求失败」猜
      payError.value = friendlyPayError(backendMessageOf(e), '无法发起支付，请稍后重试')
    }
  }

  async function submitPay(result = 'success') {
    if (!payment.value?.paymentId || payPhase.value === 'paying') return
    payError.value = ''
    payPhase.value = 'paying'
    try {
      // 「重新支付」必须换一张新支付单：
      // 上一张已经是 FAILED / CANCELLED 终态，后端对终态是幂等的 ——
      // 直接复用同一个 paymentId 再发 success，只会原样返回 FAILED，
      // 表现为「点了重新支付没反应」。这是实测踩到的坑。
      if (result === 'success' && payment.value.status !== 'PENDING') {
        const fresh = await prepareOrderPayment(payment.value.orderId)
        payment.value = fresh
      }
      const res = await confirmOrderPayment(payment.value.paymentId, result)
      payment.value = { ...payment.value, status: res?.status || payment.value.status }
      if (result === 'success' && res?.status === 'SUCCESS') {
        payPhase.value = 'done'
        const chat = useChatStore()
        const paidKey = payment.value.orderId
        chat.patchCardByOrder(paidKey, {
          payStatus: 'PAID',
          payStatusLabel: '已支付',
        })
        // 对话里那条「请在 xx 前完成支付 + 去支付」必须跟着变成功态 ——
        // 否则支付完还挂着一个能点的「去支付」，看起来像根本没付。
        // 一码通的业务键是 passId，这里的 paidKey 就是它，无需分支。
        chat.resolvePayNotice(paidKey, `支付成功，已出票（订单 ${paidKey}）`)
        await load()
        // 让「支付成功」的勾停留一下，再关闭面板，否则一闪而过像没成功
        setTimeout(() => reset(), 900)
        return
      }
      if (result === 'cancel') {
        reset()
        return
      }
      payPhase.value = 'failed'
      payError.value = friendlyPayError(
        res?.failReason,
        result === 'fail' ? '这次支付没成功，可以重新发起一次' : '支付未生效，请重新发起'
      )
    } catch (e) {
      payPhase.value = 'failed'
      // 400（已支付 / 窗口关闭 / 归属不匹配）要原样翻译，不能退化成泛化失败
      payError.value = friendlyPayError(backendMessageOf(e), '支付失败，请稍后重试')
    }
  }

  async function cancelOrder(orderId, reason = '游客主动取消') {
    try {
      await cancelDemoOrder(orderId, reason)
      useChatStore().patchCardByOrder(orderId, {
        status: 'CANCELLED',
        payStatus: 'CLOSED',
        payStatusLabel: '已关闭',
      })
      await load()
      ElMessage.success('订单已取消')
    } catch (e) {
      ElMessage.error(e?.message || '取消失败')
    }
  }

  function reset() {
    payOpen.value = false
    payPhase.value = 'idle'
    payError.value = ''
    payment.value = null
  }

  return {
    clearOrders, loadError,
    tickets,
    reservations,
    passes,
    support,
    unpaidCount,
    loading,
    loadedAt,
    serverTime,
    hasOrders,
    byId,
    unpaidTickets,
    payOpen,
    payPhase,
    payError,
    payment,
    load,
    startPay,
    submitPay,
    cancelOrder,
    reset,
  }
})