import request from './request'
import { ensureVisitorToken } from './chat'

/**
 * 演示订单与支付接口。
 *
 * 身份优先用登录 token；游客则用后端签发的 visitorToken，
 * 保证「我的订单」只显示当前游客自己的单子。
 */
async function withToken(config = {}) {
  const visitorToken = await ensureVisitorToken()
  return visitorToken ? { ...config, visitorToken } : config
}

export async function getDemoOrders() {
  const params = await withToken()
  return request.get('/api/demo/orders', { params: params.visitorToken ? params : {} })
}

export async function cancelDemoOrder(orderId, reason = '') {
  const payload = await withToken({ orderId, reason })
  return request.post('/api/demo/orders/cancel', payload)
}

/** 发起一次支付：后端返回支付单，前端据此弹支付面板 */
export async function prepareOrderPayment(orderId) {
  const payload = await withToken({ orderId })
  return request.post('/api/demo/pay/prepare', payload)
}

/**
 * 支付结果回调。
 * @param {string} paymentId
 * @param {'success'|'fail'|'cancel'} result
 */
export async function confirmOrderPayment(paymentId, result) {
  const payload = await withToken({ paymentId, result })
  return request.post('/api/demo/pay/confirm', payload)
}

/**
 * 确认预览单（出票 / 落位），**不经过模型**。
 *
 * 卡片上「确认预订」按钮走这里：预览单的日期、票种、人数、总价后端都已经有了，
 * 走一遍 LLM 只是为了把这句话翻译成一次工具调用 —— 那是 5~10 秒的纯损耗。
 */
export async function confirmDemoPreview(previewId) {
  return request.post(`/api/demo/previews/${previewId}/confirm`, {})
}