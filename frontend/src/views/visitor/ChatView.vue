<script setup>
import { serverNow } from '@/utils/serverTime'
import { provide, computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useChatStore } from '@/stores/chat'
import { useOrdersStore } from '@/stores/orders'
import { useUserStore } from '@/stores/user'
import { confirmDemoPreview, cancelDemoOrder } from '@/api/demo'
import { recognizeSpot } from '@/api/vision'
import {
  getConversationMessages,
  listConversations,
  deleteConversation as deleteConversationApi,
} from '@/api/conversations'
import { getStoredVisitorToken } from '@/utils/identity'
import ChatMessage from '@/components/chat/ChatMessage.vue'
import { familyTrip } from '@/utils/places'
import GuideHome from '@/components/chat/GuideHome.vue'
import ChatInput from '@/components/chat/ChatInput.vue'
import HistoryDrawer from '@/components/chat/HistoryDrawer.vue'

/**
 * 对话页（移动端唯一主入口）。
 *
 * 和改造前的区别，不是「把桌面版塞进小屏幕」，而是换了结构：
 *   - 去掉左侧会话栏：免登录、不留历史会话，这一栏没有内容可放；
 *   - 去掉顶部工具条：订单入口下沉到底部 Tab，顶部只留一条 34px 的品牌带；
 *   - 输入区贴底：拇指可达；键盘弹起由外壳按可视视口处理（见 MobileLayout）。
 *
 * 演示时观众看到的第一屏就是「能直接说话」，没有启动页、没有欢迎弹窗。
 */
const chatStore = useChatStore()
const orders = useOrdersStore()
const userStore = useUserStore()

/**
 * 硬登录门槛（默认关闭）。
 *
 * 关着的时候：问路、问演出、问价格都不用登录，只有「办理事务」才拦；
 * 打开的时候：未登录连对话都进不去。开关在 stores/user.js 的 REQUIRE_LOGIN。
 */
const loginWall = computed(() => userStore.REQUIRE_LOGIN && !userStore.isLoggedIn())

const scroller = ref(null)
/** 消息内容的包裹层：ResizeObserver 监听它，卡片/图片异步撑高时才能重新贴底 */
const scrollContent = ref(null)

/**
 * 滚动跟随（2026-12-11 重做）。
 *
 * <p><b>要解决的问题：</b> 从「订单 / 景区 / 我的」切回「导游」时，聊天页是**重新挂载**的，
 * 滚动容器回到 top —— 游客看到的是第一条消息，而不是刚聊到的最后一句。
 * 历史消息、卡片高度还是异步量出来的（图片、卡片、Markdown 渲染），
 * 挂载时算一次 scrollHeight 不够。
 *
 * <p><b>做法：</b>
 *   1. 挂载后立刻 `scrollToBottom({ smooth: false })`；
 *   2. 内容高度一变（ResizeObserver）就重新贴底；
 *   3. 只在「用户本来就在底部附近」（距底 < 120px）时自动跟随 ——
 *      用户往上翻历史的时候被强行拽回底部，比停在顶部更让人恼火。
 *
 * <p>不用 setTimeout 猜时机：卡片高度取决于字体、图片、订单状态，猜不准。
 */
const STICK_THRESHOLD = 120
let stickToBottom = true
let resizeObserver = null
let mounted = false

function scrollToBottom({ smooth = false } = {}) {
  const el = scroller.value
  if (!el || !chatStore.messages.length) return
  el.scrollTo({ top: el.scrollHeight, behavior: smooth ? 'smooth' : 'auto' })
}

function distanceToBottom() {
  const el = scroller.value
  if (!el) return 0
  return el.scrollHeight - el.scrollTop - el.clientHeight
}

/** 用户滚动时更新「要不要跟随」：离开底部超过 120px 就不再拽人 */
function onScroll() {
  stickToBottom = distanceToBottom() < STICK_THRESHOLD
}

function onContentClick(event) {
  // 展开过往卡片时保持阅读位置，下一次发送后恢复跟随。
  if (event.target.closest('summary')) stickToBottom = false
}

function followToBottom() {
  if (stickToBottom) scrollToBottom({ smooth: false })
}

/* ── 历史会话抽屉 ── */
const drawerOpen = ref(false)
const historyItems = ref([])
const historyLoading = ref(false)
const historyNeedLogin = ref(false)
/** 回放历史后给一行轻提示：卡片没有落库，别让游客以为少了东西 */
const historyHint = ref(false)

/** 历史列表可能要等一小会儿，同一时刻只发一个请求 */
let historyRequest = 0

async function refreshHistory() {
  const seq = ++historyRequest
  historyLoading.value = true
  try {
    const data = await listConversations()
    // 早于本次的响应直接丢掉：连续两次刷新时旧结果不能覆盖新结果
    if (seq !== historyRequest) return
    historyNeedLogin.value = !!data?.needLogin
    historyItems.value = Array.isArray(data?.items) ? data.items : []
  } catch {
    if (seq !== historyRequest) return
    // 失败不清空已有列表；游客态回落到登录引导，不要弹工程性错误
    historyNeedLogin.value = !userStore.isLoggedIn()
  } finally {
    if (seq === historyRequest) historyLoading.value = false
  }
}

function openDrawer() {
  drawerOpen.value = true
  refreshHistory()
}

function closeDrawer() {
  drawerOpen.value = false
}

/** 抽屉里的登录引导：先关抽屉再弹登录；登录成功后把抽屉打开，接着看历史 */
function loginFromDrawer() {
  drawerOpen.value = false
  userStore.requireLogin('登录后查看历史会话', () => {
    // 用户点这颗按钮的意图是「看历史」，不是「登录」——登录完原地续上，
    // 别让他再点一次 ≡（和「确认预订被拦下后自动续上」是同一个约定）
    drawerOpen.value = true
    refreshHistory()
  })
}

/** 回放一条历史会话：文字替换当前对话，sessionId 一起切过去 */
async function selectConversation(item) {
  if (!item?.id) return
  if (chatStore.loading) {
    ElMessage.warning('导游还在回复，请稍等一下')
    return
  }
  try {
    const data = await getConversationMessages(item.id)
    chatStore.loadSession(data?.sessionId || item.sessionId, data?.messages || [])
    // 回放的是一个「完整会话」，之前「查看更早的 N 条」的分页要归位
    visibleLimit.value = PAGE
    historyHint.value = true
    drawerOpen.value = false
    stickToBottom = true
    await nextTick()
    scrollToBottom({ smooth: false })
  } catch (e) {
    ElMessage.error(e?.message || '这段对话没打开，请稍后再试')
  }
}

/**
 * 删除一条历史会话（2026-12-11）。
 *
 * <p><b>先删本地再刷新：</b>行内确认按下去之后必须**立刻**从列表消失，
 * 等后端往返再消失会让人以为没点中。请求失败时把列表重新拉回来兜底。
 *
 * <p><b>删掉的正好是当前这段：</b>sessionId 还指着一条已删除的会话，
 * 再说话就会往「看不见的会话」里追加 —— 游客会觉得自己的消息丢了。
 * 这里直接清空对话、sessionId 归零，下一句自动开一条新的。
 */
async function removeConversation(item) {
  if (!item?.id) return
  const wasCurrent = !!item.sessionId && item.sessionId === chatStore.sessionId
  const before = historyItems.value
  historyItems.value = historyItems.value.filter((it) => it.id !== item.id)
  try {
    await deleteConversationApi(item.id)
    if (wasCurrent) {
      chatStore.clearMessages()
      visibleLimit.value = PAGE
      historyHint.value = false
      stickToBottom = true
    }
    ElMessage.success('已删除这段对话')
  } catch (e) {
    historyItems.value = before
    ElMessage.error(e?.message || '没删掉，请稍后再试')
  }
}

/** 新建对话：清空消息并丢掉 sessionId，下一次说话会开新会话 */
function startNewChat() {
  if (chatStore.loading) {
    ElMessage.warning('导游还在回复，请稍等一下')
    return
  }
  chatStore.clearMessages()
  visibleLimit.value = PAGE
  historyHint.value = false
  drawerOpen.value = false
  stickToBottom = true
}

const composer = ref(null)
const previewClock = ref(serverNow())
provide('previewClock',previewClock)
let previewTimer
onMounted(() => { previewTimer=setInterval(()=>{previewClock.value=serverNow()}, 3000) })
onBeforeUnmount(() => clearInterval(previewTimer))
const hasMessages = computed(() => chatStore.messages.length > 0)

/**
 * 对话里最后一条消息，且它必须是回答（2026-12-11）。
 *
 * <p>只有它允许「换个说法 / 再详细点」。因为重答是把「上一轮提问 + 修饰语」
 * 当成新提问重发，模型上下文是会话滑窗 —— 点老消息时滑窗最新一轮还是别的题目，
 * 答案就会跑到最新那个话题上（用户实测反馈过这个 bug）。
 *
 * <p>用「最后一条消息必须是助手回答」而不是「最后一条助手回答」：
 * 若回答后面又插了系统提示（待支付提醒等），重答会把新答案生成在那条提示之后，
 * 位置错乱 —— 这种情形直接不给重答入口。
 */
const lastAssistant = computed(() => {
  const list = chatStore.messages
  const last = list[list.length - 1]
  return last && last.role === 'assistant' ? last : null
})

/**
 * 长对话只渲染最近 100 条，更早的折叠成一行「查看更早的 N 条」。
 *
 * 为什么不是直接全部渲染：一条消息可能带多个卡片 + SVG 路线图，
 * 几百条之后 DOM 会明显拖慢滚动，而游客在景区用的多是中低端机。
 * 也不做虚拟滚动 —— 100~500 条量级下，分页式加载的收益远低于它的复杂度。
 */
const PAGE = 100
const visibleLimit = ref(PAGE)
const hiddenCount = computed(() => Math.max(0, chatStore.messages.length - visibleLimit.value))
const visibleMessages = computed(() => (
  hiddenCount.value > 0 ? chatStore.messages.slice(-visibleLimit.value) : chatStore.messages
))

function showEarlier() {
  visibleLimit.value += PAGE
}

/** 消息或流式内容变化时贴底；卡片数量也要算进来，
 *  否则卡片晚于文字渲染时，最后一张卡的操作按钮会被挤到可视区外。 */
const scrollSignal = computed(() => {
  const last = chatStore.messages[chatStore.messages.length - 1]
  return `${chatStore.messages.length}:${last?.content?.length || 0}:${last?.cards?.length || 0}:${last?.photo?.status || ''}`
})

/**
 * 消息数量 / 流式文本 / 卡片数量变化 → 下一帧贴底。
 *
 * 必须等 nextTick（DOM 已更新）再等一帧 requestAnimationFrame（布局已算完）：
 * 流式 token 每来一段就触发一次，直接在 watch 里读 scrollHeight 拿到的可能还是**上一帧**的高度，
 * 贴底会贴在半路。跟随判断在 followToBottom 里，用户翻历史时不会被拽回来。
 */
watch(scrollSignal, () => {
  if (!mounted) return
  nextTick(() => requestAnimationFrame(followToBottom))
})

/* 登录成功后抽屉列表要立刻有内容（游客态看到的是登录引导） */
watch(() => userStore.isLoggedIn(), (logged) => {
  if (logged) refreshHistory()
})

/**
 * 回答结束（loading true → false）后刷新一次会话列表。
 *
 * <p>新会话是**第一句话发出去之后**才在服务端建出来的，所以打开抽屉那一刻
 * 它还不存在。只有等这一轮回答收尾再刷，列表里才会立刻出现「刚聊的那条」。
 */
watch(() => chatStore.loading, (now, was) => {
  if (was && !now && userStore.isLoggedIn()) refreshHistory()
})

onMounted(async () => {
  mounted = true
  await nextTick()
  // 切 Tab 回来是重新挂载：先无条件贴到底部，别让游客停在第一条消息上
  stickToBottom = true
  scrollToBottom({ smooth: false })
  requestAnimationFrame(() => {
    scrollToBottom({ smooth: false })
    // 历史消息/卡片的高度是异步量出来的，只滚一次不够
    observeContent()
  })
})

onBeforeUnmount(() => {
  mounted = false
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
})

/** 监听内容高度变化：图片、卡片、Markdown 撑高之后重新贴底 */
function observeContent() {
  if (resizeObserver || typeof ResizeObserver === 'undefined') return
  const el = scrollContent.value
  if (!el) return
  resizeObserver = new ResizeObserver(() => {
    // 高度变化发生在布局之后，下一帧再滚，避免滚到旧高度
    requestAnimationFrame(followToBottom)
  })
  resizeObserver.observe(el)
  // 容器本身也在变：键盘弹起/Tab 栏收起时可视区矮了一截，
  // 内容没变但「底部」变了 —— 不重新贴底，最后一条会被挡在键盘后面
  if (scroller.value) resizeObserver.observe(scroller.value)
}

function send(text) {
  if (!text || !text.trim()) return
  // 自己发消息 = 明确想看最新一句，即使刚才在翻历史也贴回底部
  stickToBottom = true
  chatStore.sendTextMessage(text)
}

const PHOTO_FAIL_TEXT = '这张照片我没认出来，靠近一点或者换个角度再拍一张？'

/**
 * 拍照识景：先把照片立刻放进对话（用户马上能看到自己拍的东西），
 * 再异步补上识别结果。照片和结果都留在 chatStore.messages 里，
 * 切到订单页再回来仍然能在历史消息里回看。
 */
function handlePhoto(file) {
  if (!file) return

  stickToBottom = true
  const imageUrl = URL.createObjectURL(file)
  chatStore.pushMessage({ role: 'user', content: '拍照识景' })
  chatStore.pushMessage({
    role: 'assistant',
    content: '',
    photo: { imageUrl, status: 'loading' },
  })

  const target = chatStore.messages[chatStore.messages.length - 1]
  if (!target) return
  recognizePhoto(file, target, imageUrl)
}

async function recognizePhoto(file, message, imageUrl) {
  try {
    const data = await recognizeSpot(file, {
      visitorToken: getStoredVisitorToken() || undefined,
    })

    if (!data || data.recognized === false) {
      message.content = PHOTO_FAIL_TEXT
      message.photo = {
        imageUrl,
        recognized: false,
      }
      return
    }

    message.photo = {
      imageUrl,
      spotName: data.spotName || '',
      area: data.area || '',
      confidence: data.confidence,
      source: data.source || '',
      tags: Array.isArray(data.tags) ? data.tags : [],
      summary: data.summary || '',
      highlights: Array.isArray(data.highlights) ? data.highlights : [],
      tip: data.tip || '',
      recognized: true,
    }
    message.content = data.guideText || data.summary || ''
  } catch {
    // 网络/5xx 的提示由 request.js 统一处理，这里只把卡片从「正在识别」落到可再试的状态
    message.content = '照片没传上去，换张照片或者稍后再试一次吧。'
    message.photo = {
      imageUrl,
      recognized: false,
    }
  }
}

/** 「让导游讲讲这里」：把识别到的景点名转成一句游客口吻的请求 */
function handlePhotoGuide(spotName) {
  if (!spotName) return
  if (chatStore.loading) {
    ElMessage.warning('导游还在回复，请稍等一下')
    return
  }
  send('我拍到的是' + spotName + '，带我看看它有什么讲究')
}

/**
 * 卡片按钮的四种语义：
 *   - type === 'pay'：直接调 REST 唤起支付面板，不走模型；
 *   - direct === 'confirm' / 'cancel'：确认/取消**直连后端**（2026-12-10 新增）。
 *     原来点「确认预订」是把「确认预订」当成一句话发给模型，触发一次完整推理
 *     （实测 5~10 秒）；但确认这一步根本不需要模型 —— 日期、票种、人数、总价
 *     预览单里都已经算好了。支付面板早就是 REST 直连，这里与它保持一致。
 *   - requiresLogin：下单/取消这类「办理事务」，必须先有账号；
 *   - 其它（换一家、再想想这种需要模型重新决策的）：替游客「说一句话」，交给 Agent。
 *
 * 注意：模型那条路**保留**——游客直接打字说「确认」时照常走 Agent，两条路都要通。
 */
async function handleCardAction(action, retried = false) {
  if (!action) return

  const needsAccount = action.type === 'pay' || action.requiresLogin
    || action.direct === 'confirm' || action.direct === 'cancel'
  if (needsAccount && !userStore.isLoggedIn()) {
    // 把动作存进待续队列：登录成功后原地继续，不用让用户再点一次
    userStore.requireLogin(
      action.type === 'pay' ? '登录后才能支付订单' : '登录后才能下单或取消',
      () => handleCardAction(action, true)
    )
    return
  }

  if (action.type === 'pay' && action.orderId) {
    orders.startPay(action.orderId)
    return
  }
  if (action.direct === 'confirm' && action.previewId) {
    await runDirectConfirm(action)
    return
  }
  if (action.direct === 'cancel' && action.orderId) {
    await runDirectCancel(action)
    return
  }
  if (!action.message) return
  if (chatStore.loading) {
    ElMessage.warning('导游还在回复，请稍等一下')
    return
  }
  send(action.message)
}

/** 确认：直连 REST，卡片原地替换成正式订单卡，并补一条待支付提醒 */
async function runDirectConfirm(action) {
  try {
    const res = await confirmDemoPreview(action.previewId)
    // 后端返回的 card 与 SSE tool_result 里的 card 完全同构：{ type, data }
    const card = res?.card
    const cardData = card?.data || {}
    if (card?.type) {
      const replaced = chatStore.replaceCardByPreview(action.previewId, card)
      if (!replaced) chatStore.pushNotice(res.message || '已经办好了')
    }
    if (res?.message) ElMessage.success(res.message)
    orders.load()
    // 2026-12-11：出票/出码后补一条待支付提醒。
    // 一码通（secondary_pass）和门票同样是「先出单、后付款」，两类都要提醒 ——
    // 只认 ticket_order 会让「园内通票已出」这件事停在卡片上，游客以为已经付过了。
    const payableType = card?.type === 'ticket_order' ? 'ticket_order'
      : (card?.type === 'secondary_pass' ? 'secondary_pass' : null)
    if (payableType && cardData.payStatus === 'UNPAID' && cardData.expireAt) {
      const clock = String(cardData.expireAt).slice(11, 16)
      const refId = payableType === 'ticket_order' ? cardData.orderId : cardData.passId
      chatStore.pushNotice(
        `${payableType === 'ticket_order' ? '订单已创建' : '一码通已出'}，请在 ${clock} 前完成支付`,
        { type: 'pay', orderId: refId, label: '去支付' }
      )
    }
  } catch (e) {
    ElMessage.error(e?.message || '没办成功，请再试一次')
  }
}

/** 取消：直连已有订单接口，成功后就地把卡片标成已取消 */
async function runDirectCancel(action) {
  try {
    await cancelDemoOrder(action.orderId)
    chatStore.patchCardByKey(action.orderId, { status: 'CANCELLED' })
    ElMessage.success('已取消，票额已退回')
    orders.load()
  } catch (e) {
    ElMessage.error(e?.message || '取消失败，请稍后再试')
  }
}

function resetChat() {
  startNewChat()
}

/*
 * 关于键盘：本页**不做** JS 抬升，交给外壳（MobileLayout 的 syncViewport）。
 *
 * 早先试过在这里用 `innerHeight - visualViewport.height` 算键盘高度，
 * 失败的原因是安卓 Chrome 的地址栏本身就占一截（MuMu 上 ~150px），
 * 差值当键盘高度 → 输入区下方永远空一大块。现在外壳固定高度等于可视视口，
 * 键盘一开外壳就矮下来，输入框天然贴在键盘上沿；Tab 栏由 kb-open 收起。
 */
</script>

<template>
  <div class="chat-page">
    <header v-if="!loginWall" class="brand-head">灵山随行</header>
    <!-- 历史会话入口（≡）：视觉 34px、命中区 44×44。
         2026-12-11 新增：以前聊天页没有任何历史入口，后端一直在存会话却看不到。 -->
    <button
      v-if="!loginWall"
      class="float-history"
      type="button"
      aria-label="历史会话"
      @click="openDrawer"
    >
      <svg viewBox="0 0 24 24" width="16" height="16" fill="none" aria-hidden="true">
        <path d="M4 6.5h16M4 12h16M4 17.5h11" stroke="currentColor" stroke-width="1.8"
              stroke-linecap="round" />
      </svg>
    </button>

    <!-- 2026-12-09：去掉自绘顶部导航栏。
         它只有 36px，却让「打开即对话」变成「打开先看到一条横幅」，
         而且和浏览器/微信自带的顶栏叠成两层。现在只留一个悬浮的新对话按钮。 -->
    <button
      v-if="hasMessages"
      class="float-reset"
      type="button"
      aria-label="开始新对话"
      @click="resetChat"
    >
      <svg viewBox="0 0 24 24" width="16" height="16" fill="none">
        <path d="M12 5v14M5 12h14" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" />
      </svg>
    </button>

    <!-- 硬登录门槛：只有把 stores/user.js 的 REQUIRE_LOGIN 打开时才会出现 -->
    <div v-if="loginWall" class="login-wall">
      <div class="wall-mark" aria-hidden="true">
        <svg viewBox="0 0 32 32" width="42" height="42" fill="none">
          <path d="M16 4 6 26h20L16 4Z" stroke="currentColor" stroke-width="1.3" stroke-linejoin="round" opacity="0.35" />
          <path d="M16 9.5 9.5 24.5h13L16 9.5Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
        </svg>
      </div>
      <h1 class="wall-title">登录后开始导览</h1>
      <p class="wall-sub">行程、订单，还有导游记住的偏好，都要一个账号才留得住</p>
      <button class="wall-btn" type="button" @click="userStore.requireLogin('登录后开始导览')">
        登录 / 注册
      </button>
    </div>

    <div v-else ref="scroller" class="chat-scroll" @scroll.passive="onScroll">
      <!-- 内容包裹层：ResizeObserver 监听它的高度，卡片/图片异步撑高后重新贴底 -->
      <div ref="scrollContent" class="scroll-inner" @click.capture="onContentClick">
      <GuideHome v-if="!hasMessages" @ask="send" @photo="handlePhoto" @camera="composer.openPhotoPicker()" />

      <!-- 消息流 -->
      <template v-else>
        <!-- 回放历史后的一句轻提示：卡片没有落库，别让游客以为少了东西 -->
        <div v-if="historyHint" class="history-note">
          <span>历史只保留对话文字，当时的卡片（订单 / 一码通）去「行程」里看</span>
          <button class="history-note-close" type="button" aria-label="关闭提示"
                  @click="historyHint = false">✕</button>
        </div>

        <button v-if="hiddenCount" class="earlier-btn" type="button" @click="showEarlier">
          查看更早的 {{ hiddenCount }} 条
        </button>

        <ChatMessage
          v-for="(msg, i) in visibleMessages"
          :key="i"
          :message="msg"
          :can-regenerate="msg === lastAssistant && !chatStore.loading"
          @card-action="handleCardAction"
          @photo-guide="handlePhotoGuide"
          @regenerate="(mode) => chatStore.regenerate(mode)"
        />

        <button v-if="lastAssistant && !chatStore.loading && !lastAssistant.isError && chatStore.messages.at(-2)?.content === familyTrip"
          class="interrupt-btn" @click="send('如果下雨呢？')">如果下雨呢？</button>
        <!-- 流式进度：把「第 N 步：已调用工具」换成游客看得懂的动作摘要 -->
        <div v-if="chatStore.loading && chatStore.liveHint" class="live-hint">
          <span class="live-dot" aria-hidden="true"></span>
          {{ chatStore.liveHint }}
        </div>

        <div v-if="!chatStore.loading && chatStore.messages.at(-1)?.retryable" class="interrupt-bar">
          <button class="interrupt-btn" type="button" @click="chatStore.retryLast()">重新发送</button>
          <button class="interrupt-btn" type="button" @click="$router.replace('/spot')">查看演出时间</button>
          <details class="example">
            <summary>查看示例行程</summary>
            <p>半日游示例 · 由入口前往九龙灌浴，沿中轴线参观灵山大佛，最后到梵宫。请按当天场次调整顺序。</p>
          </details>
        </div>
        <div v-else-if="chatStore.interrupted" class="interrupt-bar">
          <span>连接中断了，回答没有说完</span>
          <button class="interrupt-btn" type="button" @click="chatStore.retryLast()">继续</button>
        </div>
      </template>
      </div>
    </div>

    <div v-if="!loginWall" class="composer-dock">
      <ChatInput ref="composer"
        :loading="chatStore.loading"
        :streaming="chatStore.loading"
        @send-text="send"
        @photo="handlePhoto"
        @stop="chatStore.stopGenerating()"
      />
    </div>

    <HistoryDrawer
      :open="drawerOpen"
      :items="historyItems"
      :loading="historyLoading"
      :need-login="historyNeedLogin"
      :current-session-id="chatStore.sessionId || ''"
      @close="closeDrawer"
      @select="selectConversation"
      @new-chat="startNewChat"
      @login="loginFromDrawer"
      @delete="removeConversation"
    />
  </div>
</template>

<style scoped>
.chat-page {
  position: relative;
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--color-bg);
}

/* 历史会话入口（≡）：视觉 34px、命中区 44×44，固定在左上角 */
.float-history {
  position: absolute;
  top: calc(8px + env(safe-area-inset-top));
  left: 10px;
  z-index: 5;
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border: 1px solid var(--color-line);
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.88);
  backdrop-filter: blur(6px);
  color: var(--color-ink-soft);
  cursor: pointer;
  transition: color 160ms ease-out, border-color 160ms ease-out;
  -webkit-tap-highlight-color: transparent;
}

.float-history {background:none;border:none}
.float-history:active {
  color: var(--color-brand);
  border-color: var(--color-brand);
}

.float-history::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

/* 回放历史后的一句轻提示：卡片没有落库这件事必须写出来 */
.history-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 0 0 14px;
  padding: 8px 10px 8px 12px;
  border: 1px solid var(--color-line);
  border-radius: 10px;
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
  font-size: 11.5px;
  line-height: 1.65;
}

.history-note span {
  flex: 1;
}

.history-note-close {
  flex-shrink: 0;
  width: 22px;
  height: 22px;
  border: none;
  background: transparent;
  color: var(--color-muted-text);
  font-size: 12px;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

/* 悬浮的新对话按钮：只在有对话时出现，不占布局、不做成一条栏 */
.float-reset {
  position: absolute;
  top: calc(10px + env(safe-area-inset-top));
  right: 12px;
  z-index: 5;
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border: 1px solid var(--color-line);
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.88);
  backdrop-filter: blur(6px);
  color: var(--color-muted-text);
  cursor: pointer;
  transition: color 160ms ease-out, border-color 160ms ease-out;
  -webkit-tap-highlight-color: transparent;
}

.float-reset:active {
  color: var(--color-brand);
  border-color: var(--color-brand);
}

/* 30×30 的视觉尺寸不变，命中区扩到 44×44：拇指在景区边走边点，30px 常常点空 */
.float-reset::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.chat-scroll {
  position: relative;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding:8px 16px;
}

.brand-head {flex:none;padding-top:env(safe-area-inset-top);font:600 18px/50px var(--font-display);text-align:center;letter-spacing:1px}
.live-hint {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 2px 0 14px;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--color-bg-tint);
  color: var(--color-ink-soft);
  font-size: 12px;
  line-height: 1.6;
}

.live-dot {
  width: 6px;
  height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: var(--color-brand);
  animation: live-pulse 1.2s ease-in-out infinite;
}

@keyframes live-pulse {
  0%, 100% { opacity: 0.35; transform: scale(0.85); }
  50% { opacity: 1; transform: scale(1.1); }
}

/* ── 更早的消息 ── */
.earlier-btn {
  display: block;
  width: 100%;
  margin: 0 0 16px;
  padding: 8px 0;
  border: none;
  background: transparent;
  color: var(--color-muted-text);
  font-family: var(--font-body);
  font-size: 12px;
  cursor: pointer;
}

/* ── 断流提示 ── */
.example {width:100%;line-height:1.8}
.example summary {cursor:pointer;padding:10px 0}
.interrupt-bar {
  display:flex;
  flex-wrap:wrap;
  align-items:center;
  gap:10px;
  margin:6px 0 16px;
  color:var(--color-muted-text);
  font-size:13px;
}
.interrupt-btn {
  min-height:44px;
  padding:8px 14px;
  border:none;
  border-radius:10px;
  background:var(--color-brand-soft);
  color:var(--color-brand);
  font:14px var(--font-body);
  cursor:pointer;
}

/* ── 输入区 ── */
.composer-dock {
  flex-shrink: 0;
  /* 底部安全区用外壳给的变量（MobileLayout）：键盘弹起时它变成 0，
     输入区就不会在键盘上方多留一截空白 */
  padding: 8px 12px calc(10px + var(--safe-bottom, env(safe-area-inset-bottom, 0px)));
  border-top: 1px solid var(--color-line);
  background: rgba(255, 255, 255, 0.96);
  backdrop-filter: blur(10px);
}

/* ── 硬登录门槛 ── */
.login-wall {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 0 28px 40px;
  text-align: center;
}

.wall-mark {
  color: var(--color-brand);
}

.wall-title {
  margin: 14px 0 0;
  font-size: 22px;
  font-weight: 600;
  color: var(--color-ink);
}

.wall-sub {
  margin: 10px 0 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

.wall-btn {
  margin-top: 26px;
  height: 46px;
  padding: 0 42px;
  border: none;
  border-radius: 12px;
  background: var(--color-brand);
  color: #fff;
  font-family: var(--font-body);
  font-size: 15px;
  cursor: pointer;
}
</style>