import request from './request'

/**
 * 跨会话偏好（长期记忆）。
 *
 * 这是整个产品最有说服力的能力 ——「它记得你」——
 * 但原来只能写、不能看，于是等于不存在：游客不知道导游记住了什么，也不会相信它记住了。
 */
export function getPreferences() {
  return request.get('/api/memory/preferences')
}

export function deletePreference(id) {
  return request.delete(`/api/memory/preferences/${encodeURIComponent(id)}`)
}