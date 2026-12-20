import { defineStore } from 'pinia'
import { ref } from 'vue'
import { login, register, getMe } from '@/api/auth'
import { useItinerary } from '@/stores/itinerary'
import { useOrdersStore } from '@/stores/orders'
import { useChatStore } from '@/stores/chat'
import { clearVisitorToken } from '@/utils/identity'

export const useUserStore = defineStore('user', () => {
  /**
   * 本地存的 token 是否已过期（只解 payload 看 exp，不校验签名）。
   *
   * <p>为什么要在客户端先判一次：演示机上的登录态是前一天留下的，
   * token 24 小时就过期。如果不管它，页面一打开先发一个 /api/auth/me，
   * 后端回 401 → 全局拦截器弹「登录已过期，请重新登录」——
   * 观众看到的第一屏就是一条错误提示，而用户其实只是「没登录」而已。
   * 过期的凭证当没有处理，静默退回游客态，最自然。
   */
  function isTokenExpired(token) {
    try {
      const payload = token.split('.')[1]
      if (!payload) return true
      const json = atob(payload.replace(/-/g, '+').replace(/_/g, '/'))
      const exp = JSON.parse(json).exp
      return !exp || exp * 1000 <= Date.now()
    } catch {
      return true
    }
  }

  const storedToken = localStorage.getItem('token') || ''
  const expired = !!storedToken && isTokenExpired(storedToken)
  if (expired) {
    localStorage.removeItem('token')
    localStorage.removeItem('user')
  }

  const user = ref(expired ? null : JSON.parse(localStorage.getItem('user') || 'null'))
  const token = ref(expired ? '' : storedToken)

  /**
   * 登录门槛的全局开关（2026-12-09）。
   *
   * 产品判断：景区导览是「扫个码先问两句」的场景，一进来就竖一道登录墙，
   * 大多数游客会直接退出。所以默认允许**先问、后登录**：
   *   - 问路、问演出、问价格 → 不需要身份；
   *   - 下单、支付、取消、看订单、跨设备记忆 → 必须登录。
   * 把这里改成 true 就变成硬门槛：未登录连对话页都进不去。
   */
  const REQUIRE_LOGIN = ref(false)

  /** 登录/注册弹层的全局状态：任何地方都能唤起，由 MobileLayout 统一渲染 */
  const authSheetOpen = ref(false)
  const authReason = ref('')

  /**
   * 被登录拦下来的那个动作。
   *
   * 光弹登录不够：用户登录完回来，还得自己再点一次「确认预订」，
   * 这是最容易被骂「怎么又让我点」的地方。所以把动作暂存下来，登录成功后直接续上。
   */
  let pendingAction = null

  function requireLogin(reason = '', action = null) {
    authReason.value = reason
    pendingAction = typeof action === 'function' ? action : null
    authSheetOpen.value = true
  }

  function closeAuthSheet() {
    authSheetOpen.value = false
    authReason.value = ''
    pendingAction = null
  }

  /** 取走待续动作（取完即清，避免一次登录触发两次） */
  function consumePending() {
    const action = pendingAction
    pendingAction = null
    return action
  }

  /**
   * 账号切换时必须重置对话上下文。
   *
   * 原因：sessionId 是「会话归属」的凭据。A 账号退出、B 账号登录后，
   * 若内存里仍留着 A 的 sessionId，B 发消息会被后端判为
   * 「该会话不属于当前账号」而拒绝。与其等报错，不如在登录/登出瞬间就清掉。
   */
  function resetChatContext() {
    try {
      // 只丢 sessionId，不丢屏幕上的消息 —— 登录成功后卡片还要原地变成「出票成功」
      useChatStore().resetSession()
    } catch {
      /* store 尚未初始化时忽略 */
    }
  }

  function setAuth(data) {
    token.value = data.token
    user.value = data.user
    localStorage.setItem('token', data.token)
    localStorage.setItem('user', JSON.stringify(data.user))
    // 2026-11-03：登录后丢弃游客凭证。后端虽然优先用 user:{id}，
    // 但留着这张票，等用户登出后又会被当成原游客，把旧偏好带回来。
    clearVisitorToken()
    resetChatContext()
  }

  async function loginUser(username, password) {
    const data = await login(username, password)
    setAuth(data)
    return data
  }

  async function registerUser(username, password, nickname) {
    const data = await register(username, password, nickname)
    setAuth(data)
    return data
  }

  async function fetchMe() {
    if (!token.value) return null
    try {
      const data = await getMe()
      user.value = data
      localStorage.setItem('user', JSON.stringify(data))
      return data
    } catch {
      if (!localStorage.getItem('token')) logout()
      return null
    }
  }

  function logout() {
    token.value = ''
    user.value = null
    localStorage.removeItem('token')
    localStorage.removeItem('user')
    // 登出即回到游客态：清掉旧凭证，下次进对话页会重新领一张新身份，
    // 不会继承上一个账号/上一个游客的记忆。
    clearVisitorToken()
    useOrdersStore().clearOrders()
    useItinerary().items = []
    useItinerary().saved = null
    useChatStore().stopGenerating()
    useChatStore().clearMessages()
  }

  const isLoggedIn = () => !!token.value
  const isAdmin = () => user.value?.role === 'admin'
  /** 展示名：昵称 → 用户名 → 游客 */
  const displayName = () => user.value?.nickname || user.value?.username || '游客'

  return {
    user,
    token,
    authSheetOpen,
    authReason,
    REQUIRE_LOGIN,
    loginUser,
    registerUser,
    fetchMe,
    logout,
    isLoggedIn,
    isAdmin,
    displayName,
    requireLogin,
    closeAuthSheet,
    consumePending,
    setAuth,
  }
})
