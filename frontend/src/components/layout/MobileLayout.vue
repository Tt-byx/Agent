<script setup>
import { defineAsyncComponent, computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useOrdersStore } from '@/stores/orders'
import { useUserStore } from '@/stores/user'
import PaySheet from '@/components/pay/PaySheet.vue'
import AuthSheet from '@/components/auth/AuthSheet.vue'
import { syncServerTime } from '@/utils/serverTime'
import { goTo } from '@/utils/nav'

/**
 * 移动端外壳：底部四个 Tab + 全局唯一的支付面板与登录面板。
 *
 * 2026-12-09 变更：
 *   - 增加「我的」Tab —— 登录/注册必须有一个固定的家。
 *     之前为了「打开即问」把登录入口整个摘掉，结果游客能下单、能聊天，
 *     但订单与记忆都挂在一个浏览器本地凭证上，换设备就全丢。
 *   - 订单只在已登录时预加载：游客态没有属于自己的订单，拉回来只会是空列表或别人的单。
 *
 * max-width:480px 不是为了照顾桌面，而是防止在宽屏上布局散架。
 */
const route = useRoute()
const ParkMap = defineAsyncComponent(() => import('@/views/visitor/ParkMap.vue'))
const router = useRouter()
const orders = useOrdersStore()
const userStore = useUserStore()

const tabs = [
  // 2026-12-10：Tab 叫「导游」而不是「对话」。
  // 景区游客的心智是「找一个导游」，不是「进入对话功能」——
  // 「对话」是产品术语，而且产品名本身就叫「AI 导游」，Tab 与之对齐。路由名保持 Chat 不动。
  { name: 'Chat', path: '/chat', label: '导游', icon: 'chat' },
  { name: 'Spot', path: '/spot', label: '探索', icon: 'spot' },
  { name: 'Orders', path: '/orders', label: '行程', icon: 'orders' },
  { name: 'Mine', path: '/mine', label: '我的', icon: 'mine' },
]

const activeName = computed(() => route.name)

function go(tab) {
  // Tab 之间是平级切换，用 replace 不留历史记录：
  // 否则来回点几次之后，系统/微信的返回键要按很多下才退得出去（见 utils/nav.js）
  if (route.name !== tab.name) goTo(router, tab.path)
}

/* ── 键盘：外壳高度跟随「可视视口」，而不是布局视口 ────────────────────
 *
 * <p><b>要解决的问题（2026-12-11）：</b>点输入框弹键盘时，输入框被顶起来了，
 * 但底部那条（当时的演示提示 + Tab 栏）**也跟着被顶到键盘上方**。
 * 原因是安卓 Chrome 键盘只压缩 visualViewport，`100dvh` 撑满全高，
 * 底部 Tab 就被键盘盖住；浏览器为了露出输入框，又把整页往上推 ——
 * 于是「本该被键盘盖住的 Tab」反而升到了键盘上面，还白占了半屏。
 *
 * <p><b>做法：</b>外壳改成固定定位，高度直接等于 `visualViewport.height`，
 * 位置等于 `visualViewport.offsetTop` —— 外壳永远精确等于「肉眼看得见的那块」，
 * 浏览器没有理由再推页面。键盘一开，再顺手把 Tab 栏收起（`kb-open`）：
 * 这是原生 App 的标准行为，输入法上方不该再有一条导航。
 *
 * <p><b>判据为什么不是 `innerHeight - vv.height`：</b>安卓 Chrome 的地址栏
 * 本身就让两者差 ~56px（MuMu 上甚至 ~150px），拿差值当键盘高度会把正常状态
 * 误判成「键盘开着」，Tab 栏平时就没了。这里用「比见过的最大高度矮 120px」。
 */
const kbOpen = ref(false)
const appH = ref('')
const appTop = ref(0)
let maxSeenVH = 0
let viewport = null

function syncViewport() {
  if (!viewport) return
  const height = Math.round(viewport.height)
  const top = Math.round(viewport.offsetTop)
  appH.value = height + 'px'
  appTop.value = top
  if (height > maxSeenVH) maxSeenVH = height
  kbOpen.value = maxSeenVH - height > 120
}

/** 老 WebView 没有 visualViewport：退化成「聚焦输入框 = 键盘弹起」 */
function onFocusIn(event) {
  if (!viewport && event.target?.matches?.('input, textarea')) kbOpen.value = true
}

function onFocusOut(event) {
  if (!viewport && event.target?.matches?.('input, textarea')) kbOpen.value = false
}

/** 横竖屏切换：高度基准作废，重新学一遍「最大可视高度」 */
function onOrientationChange() {
  maxSeenVH = 0
  syncViewport()
}

const shellStyle = computed(() => (appH.value
  ? { '--app-h': appH.value, '--app-top': appTop.value + 'px' }
  : {}))

/**
 * token 过期时，移动端不整页跳转，改为弹登录面板。
 *
 * request.js 的全局拦截器原本是 `window.location.href = '/login'` ——
 * 在 H5 里那是一次整页刷新，当前对话、正在看的卡片全没了。
 * 这里注册一个标记，让拦截器知道「有人能就地处理」，只派发事件。
 */
function onUnauthorized() {
  userStore.logout()
  orders.reset()
  userStore.requireLogin('登录已过期，请重新登录')
  ElMessage.warning('登录已过期，请重新登录')
}

onMounted(() => {
  window.__scenicAuthListenerActive = true
  window.addEventListener('scenic:unauthorized', onUnauthorized)

  // 外壳贴住可视视口（键盘/地址栏/横竖屏都在这里收口）
  viewport = window.visualViewport || null
  if (viewport) {
    viewport.addEventListener('resize', syncViewport)
    viewport.addEventListener('scroll', syncViewport)
    syncViewport()
  }
  document.addEventListener('focusin', onFocusIn)
  document.addEventListener('focusout', onFocusOut)
  window.addEventListener('orientationchange', onOrientationChange)

  // 2026-12-11（方案 §8.3 #5）：进站先校准一次服务端时间。
  // 支付倒计时、订单过期提示都以它为准 —— 模拟器/手机时钟不准时，
  // 先校时再渲染，游客就不会看到「一开始就剩 7:00」的倒计时。
  syncServerTime()

  // 用本地 token 换一次最新的用户信息：token 失效会走上面的 401 处理
  if (userStore.isLoggedIn()) userStore.fetchMe()
  if (userStore.isLoggedIn()) orders.load()
})

onUnmounted(() => {
  window.__scenicAuthListenerActive = false
  window.removeEventListener('scenic:unauthorized', onUnauthorized)
  if (viewport) {
    viewport.removeEventListener('resize', syncViewport)
    viewport.removeEventListener('scroll', syncViewport)
  }
  document.removeEventListener('focusin', onFocusIn)
  document.removeEventListener('focusout', onFocusOut)
  window.removeEventListener('orientationchange', onOrientationChange)
})
</script>

<template>
  <div class="mobile-shell" :class="{ 'kb-open': kbOpen }" :style="shellStyle">
    <div class="shell-body" :inert="route.query.map != null">
      <router-view />
    </div>

    <ParkMap v-if="route.query.map != null" :key="route.fullPath" />
    <nav v-show="!kbOpen && route.query.map == null" class="tabbar" aria-label="主导航">
      <button
        v-for="tab in tabs"
        :key="tab.name"
        class="tab"
        :class="{ active: activeName === tab.name }"
        type="button"
        @click="go(tab)"
      >
        <span class="tab-icon" aria-hidden="true">
          <svg v-if="tab.icon === 'chat'" viewBox="0 0 24 24" width="22" height="22" fill="none">
            <path d="M4.5 6.5a2 2 0 0 1 2-2h11a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H10l-4 3.2v-3.2h-.5a1 1 0 0 1-1-1v-9Z"
                  stroke="currentColor" stroke-width="1.6" stroke-linejoin="round" />
            <path d="M8.5 9.5h7M8.5 12.5h4.5" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" />
          </svg>
          <svg v-else-if="tab.icon === 'orders'" viewBox="0 0 24 24" width="22" height="22" fill="none">
            <path d="M5.5 4.5h13v15l-2.2-1.4-2.3 1.4-2.3-1.4-2.3 1.4-2.9-1.4v-13Z"
                  stroke="currentColor" stroke-width="1.6" stroke-linejoin="round" />
            <path d="M9 9h6M9 12.5h4" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" />
          </svg>
          <svg v-else-if="tab.icon === 'spot'" viewBox="0 0 24 24" width="22" height="22" fill="none">
            <circle cx="12" cy="12" r="8.2" stroke="currentColor" stroke-width="1.6" />
            <path d="M16 8l-2.5 5.5L8 16l2.5-5.5Z" stroke="currentColor" stroke-width="1.6"
                  stroke-linecap="round" stroke-linejoin="round" />
          </svg>
          <svg v-else viewBox="0 0 24 24" width="22" height="22" fill="none">
            <circle cx="12" cy="8.2" r="3.6" stroke="currentColor" stroke-width="1.6" />
            <path d="M4.8 19.5c.6-3.6 3.6-5.6 7.2-5.6s6.6 2 7.2 5.6"
                  stroke="currentColor" stroke-width="1.6" stroke-linecap="round" />
          </svg>
          <span v-if="tab.icon === 'orders' && orders.unpaidCount" class="tab-badge">
            {{ orders.unpaidCount }}
          </span>
        </span>
        <span class="tab-label">{{ tab.label }}</span>
      </button>
    </nav>

    <PaySheet />
    <AuthSheet />
  </div>
</template>

<style scoped>
/* 外壳：固定定位 + 高度取可视视口（见 script 里的 syncViewport）。
   max-width:480px 不是为了照顾桌面，而是防止在宽屏上布局散架。 */
.mobile-shell {
  position: fixed;
  top: var(--app-top, 0px);
  left: 0;
  right: 0;
  display: flex;
  flex-direction: column;
  width: 100%;
  max-width: 480px;
  height: var(--app-h, 100dvh);
  margin: 0 auto;
  background: var(--color-bg);
  overflow: hidden;
  /* 底部安全区做成变量：键盘弹起时归零（键盘上面不存在「Home 指示条」），
     输入区据此收紧，不会在键盘上方留一截空白 */
  --safe-bottom: env(safe-area-inset-bottom, 0px);
}

.mobile-shell.kb-open {
  --safe-bottom: 0px;
}

.shell-body {
  position: relative;
  flex: 1;
  min-height: 0;
}

.tabbar {
  display: flex;
  flex-shrink: 0;
  min-height: 56px;
  /* 国产安卓的 env(safe-area-inset-bottom) 常返回 0，这里给一个下限，
     否则全面屏机器的 Tab 会被系统手势条压住一半。 */
  padding-bottom: max(env(safe-area-inset-bottom), 6px);
  border-top: 1px solid var(--color-line);
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(12px);
}

.tab {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 3px;
  border: none;
  background: transparent;
  color: var(--color-muted);
  font-family: var(--font-body);
  cursor: pointer;
  transition: color 160ms ease-out;
  -webkit-tap-highlight-color: transparent;
}

.tab.active {
  color: var(--color-brand);
}

.tab-icon {
  position: relative;
  display: grid;
  place-items: center;
  height: 24px;
}

.tab-label {
  font-size: 11px;
  letter-spacing: 0.04em;
}

.tab-badge {
  position: absolute;
  top: -3px;
  right: -9px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: 8px;
  background: var(--color-danger);
  color: #fff;
  font-size: 10px;
  line-height: 16px;
  text-align: center;
}
</style>