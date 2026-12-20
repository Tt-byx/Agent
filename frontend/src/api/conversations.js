import request from './request'
import { getStoredVisitorToken } from '@/utils/identity'

/**
 * 历史会话（H5 侧边栏）。
 *
 * 两个接口的归属都由后端判定：
 *   - 登录用户：按 JWT 认人，visitorToken 带不带都一样；
 *   - 游客：`/api/conversations` 返回 `{ needLogin: true, items: [] }`，
 *     用这个布尔表达「你没有历史」，而不是抛 401 让前端误判成登录过期。
 *
 * visitorToken 仍然顺手带上：游客将来若有「本机未登录的临时会话」，
 * 后端能靠它识别；现在不带也不影响，但带了不花任何额外请求。
 */

function visitorParams() {
  const visitorToken = getStoredVisitorToken()
  return visitorToken ? { visitorToken } : {}
}

/** 最近 50 条会话，按最后活跃时间倒序 */
export function listConversations() {
  return request.get('/api/conversations', { params: visitorParams() })
}

/**
 * 某个会话的全部消息（只有文字，卡片没有落库）。
 * 游客调用会拿到 401 —— 前端只在登录态的列表里点，不会走到这条路径。
 */
export function getConversationMessages(id) {
  if (!id) return Promise.reject(new Error('会话标识缺失'))
  return request.get(`/api/conversations/${id}/messages`, { params: visitorParams() })
}

/**
 * 删除一条历史会话（软删除，消息仍留在库里做质检，游客侧不再可见）。
 *
 * <p>权限在后端判：会话归属不是自己 → 403。前端只在登录态调用，
 * 所以这里不额外拦；失败时把后端的 message 原样交给调用方去翻译。
 */
export function deleteConversation(id) {
  if (!id) return Promise.reject(new Error('会话标识缺失'))
  return request.delete(`/api/conversations/${id}`)
}