import axios from 'axios'
import { ElMessage } from 'element-plus'

const request = axios.create({
  baseURL: '',
  timeout: 60000,
})

// 请求拦截器：注入 token
request.interceptors.request.use(
  (config) => {
    const token = localStorage.getItem('token')
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
    return config
  },
  (error) => Promise.reject(error)
)

/**
 * 401 处理：清掉本地登录态，再按「当前在哪个壳里」决定怎么提示。
 *
 * 为什么要集中处理：后端所有需要鉴权的接口在 token 过期/缺失时统一返回 401
 * （见后端 SecurityConfig 的 authenticationEntryPoint）。
 * 如果每个调用点各写一遍，必然有遗漏 —— 用户会看到一堆"请求失败"却不知道要重新登录。
 *
 * 用 isRedirecting 做防抖：一个页面并发 5 个请求同时 401，只跳一次、只弹一次提示。
 */
let isRedirecting = false
function handleUnauthorized() {
  if (isRedirecting) return

  // 2026-11-03 修复：**未登录状态下的 401 不跳转**。
  //
  // 原来只要收到 401 就清 token + 跳登录页。但游客本来就没有 token，
  // 这时跳转毫无意义（本来就没登录），只会把人从对话页硬生生弹走 ——
  // 而且弹的还是「登录已过期」，游客根本没登录过，文案也是错的。
  //
  // 真正需要跳转的场景只有一个：**已经登录，但 token 失效**。
  // 游客访问到登录专属接口，应该在页面层判断（如 ChatView 的 isLoggedIn 守卫），
  // 而不是靠全局拦截器兜底。
  if (!localStorage.getItem('token')) return

  isRedirecting = true
  localStorage.removeItem('token')
  localStorage.removeItem('user')

  // 移动端外壳（MobileLayout）会注册这个标记：它能就地弹登录面板，
  // 比整页跳 /login 好得多 —— 跳页会把当前对话、正在看的卡片全刷掉。
  if (window.__scenicAuthListenerActive) {
    window.dispatchEvent(new CustomEvent('scenic:unauthorized'))
    setTimeout(() => { isRedirecting = false }, 800)
    return
  }

  ElMessage.warning('登录已过期，请重新登录')
  const redirect = encodeURIComponent(window.location.pathname + window.location.search)
  setTimeout(() => {
    window.location.href = `/login?redirect=${redirect}`
    isRedirecting = false
  }, 600)
}

// 响应拦截器：统一处理返回格式
request.interceptors.response.use(
  (response) => {
    const { data } = response
    if (data.code === 200) {
      return data.data
    }
    // 业务层用 code 表达错误（HTTP 200 但 code != 200）
    if (data.code === 401) {
      handleUnauthorized()
    } else if (data.code === 429) {
      ElMessage.warning(data.message || '操作太频繁，请稍后再试')
    }
    return Promise.reject(new Error(data.message || '请求失败'))
  },
  (error) => {
    const status = error.response?.status
    const message = error.response?.data?.message

    if (status === 401) {
      handleUnauthorized()
    } else if (status === 403) {
      ElMessage.error(message || '当前账号无权访问该资源')
    } else if (status === 429) {
      ElMessage.warning(message || '操作太频繁，请稍后再试')
    } else if (!error.response) {
      error.message = error.code === 'ECONNABORTED' ? '连接超时，请稍后重试' : '连接不稳定，请稍后重试'
      if (location.pathname.startsWith('/admin')) ElMessage.error(error.message)
    }
    return Promise.reject(error)
  }
)

export default request
