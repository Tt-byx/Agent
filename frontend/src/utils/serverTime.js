import request from '@/api/request'

/**
 * 服务端时间基准（方案 §8.3 #5）。
 *
 * <p><b>要解决的问题</b>：支付倒计时、订单过期提示全靠「现在几点」。
 * 原先前端一律用 `Date.now()`，也就是**手机时钟** —— 而手机时钟可能是错的：
 * 模拟器刚拉起时是宿主机时间、旅行中断网几天没校时、用户手动改过。
 * 时钟一歪，游客看到的「还剩 14:32」就是假的：
 * 手机慢 8 分钟，他会对着一个服务端早就关掉的窗口干等。
 *
 * <p><b>做法</b>：启动后拉一次 `GET /api/time`，算出「本机时钟与服务端的偏差」，
 * 之后所有倒计时都走 {@link serverNow()}。请求往返的延迟按一半补偿 ——
 * 宁可差几十毫秒，也不要让倒计时看起来「卡一秒跳一次」。
 *
 * <p>**降级**：拿不到服务端时间就退回本机时钟（{@code skewMs} 保持 0），
 * 倒计时仍然能走，只是回到改造前的精度。这层优化不该成为新的失败点。
 */
let skewMs = 0
let synced = false
let inflight = null

/** 拉取一次服务端时间并算出偏差；重复调用复用同一个 Promise */
export function syncServerTime() {
  if (inflight) return inflight
  const sentAt = Date.now()
  inflight = request
    .get('/api/time')
    .then((data) => {
      const epoch = Number(data?.epochMs)
      if (Number.isFinite(epoch) && epoch > 0) {
        const rtt = Date.now() - sentAt
        skewMs = epoch + Math.round(rtt / 2) - Date.now()
        synced = true
      }
      return skewMs
    })
    .catch(() => skewMs)
    .finally(() => {
      inflight = null
    })
  return inflight
}

/** 服务端视角的「现在」（epoch 毫秒） */
export function serverNow() {
  return Date.now() + skewMs
}

/** 是否已经和服务端对过一次时间（界面上可以据此决定要不要显示「已校准」） */
export function isServerTimeSynced() {
  return synced
}

/**
 * 从业务对象里取「截止时刻」的 epoch 毫秒。
 *
 * <p>优先用后端下发的 `expireAtMs`（绝对时刻，与时区、本机时钟都无关）；
 * 只有它缺失时才退回解析 `expireAt` 墙上时间 —— 那条路径会把本机时区混进来，
 * 是降级路径，不是常规路径。
 */
export function expireAtOf(item) {
  if (!item) return null
  const ms = Number(item.expireAtMs)
  if (Number.isFinite(ms) && ms > 0) return ms
  const raw = item.expireAt
  if (!raw) return null
  const parsed = new Date(String(raw).replace(' ', 'T')).getTime()
  return Number.isFinite(parsed) ? parsed : null
}

/** 「还剩 mm:ss」；已经过期返回 '00:00' */
export function remainText(expireAtMs) {
  if (!Number.isFinite(expireAtMs)) return ''
  const left = Math.max(0, expireAtMs - serverNow())
  const total = Math.floor(left / 1000)
  const mm = String(Math.floor(total / 60)).padStart(2, '0')
  const ss = String(total % 60).padStart(2, '0')
  return `${mm}:${ss}`
}

/** 是否已过期（服务端口径） */
export function isExpired(expireAtMs) {
  return Number.isFinite(expireAtMs) && expireAtMs <= serverNow()
}