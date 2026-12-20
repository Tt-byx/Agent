import request from './request'
import { getStoredVisitorToken } from '@/utils/identity'

/**
 * 登录 / 注册时把游客凭证一并带上。
 *
 * 为什么：游客态生成的预览单归属键是 `guest-xxx`，登录后变成 `user:{id}`，
 * 后端会按归属校验拒绝确认 —— 表现为「点确认 → 登录 → 回来还是说无权操作」。
 * 把 visitorToken 交给后端，它能在登录成功时把该游客名下的**未确认预览单**
 * 迁移到新账号，用户不用再点第二次。
 */
export function login(username, password) {
  return request.post('/api/auth/login', {
    username,
    password,
    visitorToken: getStoredVisitorToken(),
  })
}

export function register(username, password, nickname) {
  return request.post('/api/auth/register', {
    username,
    password,
    nickname,
    visitorToken: getStoredVisitorToken(),
  })
}

/**
 * 2026-11-03 · 游客凭证。
 *
 * 这是「游客免登录对话」的关键一环，之前前端完全没有实现 ——
 * 只有游客标识（`getVisitorId()` 生成的前端 UUID），没有后端签发的 JWT。
 *
 * 后果是：后端 `IdentityResolver` 拿不到 visitorToken 时，
 * 长期记忆的归属键会退化成 sessionId（见 `Identity.memoryKey`），
 * 于是**跨会话记忆对游客失效** —— 而这是项目的核心能力之一。
 */
export function getGuestToken() {
  return request.post('/api/auth/guest', {}, { timeout: 5000 })
}

export function startTrial() {
  return request.post('/api/auth/trial', { visitorToken: getStoredVisitorToken() })
}

export function getMe() {
  return request.get('/api/auth/me')
}

export function getConversations() {
  return request.get('/api/conversations')
}
