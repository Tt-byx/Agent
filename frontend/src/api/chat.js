import { getVisitorId, getStoredVisitorToken, setStoredVisitorToken } from '@/utils/identity'
import { getGuestToken } from './auth'

let pendingGuestToken = null

/**
 * 2026-11-03 · 确保本地有一张**后端签发的**游客凭证，返回 token。
 *
 * 为什么要有它：
 *   `getVisitorId()` 只是前端自己生成的 UUID，用来做限流分组。
 *   但后端的 `IdentityResolver` 只认 JWT —— 拿不到 visitorToken 时，
 *   长期记忆的归属键会退化成 sessionId，**跨会话记忆对游客直接失效**。
 *
 * 行为约定：
 *   - 已登录用户返回 null（后端优先用 user:{id}，不需要游客身份）
 *   - 未登录时：本地有就用本地的，没有就现签一张
 *   - 并发调用只发一次请求（pendingGuestToken 去重）
 *   - 签发失败返回 null 而不是抛异常：**对话必须能继续**，
 *     最坏结果只是记忆退化为会话级，不该因此让用户无法提问
 */
export async function ensureVisitorToken() {
  try {
    if (localStorage.getItem('token')) return null
    const cached = getStoredVisitorToken()
    if (cached) return cached
    if (!pendingGuestToken) {
      pendingGuestToken = getGuestToken()
        .then((data) => {
          const token = data?.visitorToken
          setStoredVisitorToken(token)
          return token || null
        })
        .catch(() => null)
        .finally(() => { pendingGuestToken = null })
    }
    return await pendingGuestToken
  } catch {
    return null
  }
}

/**
 * 流式对话（SSE · Wave 5）。
 *
 * 为什么不用 axios：SSE 需要「边收边读」，axios 默认等响应体收完才 resolve，
 * 拿不到增量。这里用 fetch + ReadableStream，逐事件解析。
 *
 * 服务端事件协议（见后端 ChatController）：
 *   meta    {traceId}                     首个事件，便于报障反查
 *   session {sessionId}                   会话标识（首次对话由服务端生成，必须存下来复用）
 *   step    {step, phase, usedTools?}     步骤边界（ReAct 每步 start/end）
 *   tool_result {step, tool, card}       工具产出的结构化卡片（订单/预约/导航图）
 *   token   <纯文本>                      正式回答的增量
 *   discard {step}                        撤销该步已显示的文本（该步其实在调工具）
 *   done    <完整答案>                    最终完整答案（可据此校验拼接结果）
 *   error   <提示文本>                    失败（此后不会再有 done）
 *
 * @param {string} message
 * @param {string} sessionId
 * @param {string} requestId
 * @param {object} handlers - { onMeta, onSession, onStep, onToolResult, onToken, onDiscard, onDone, onError, onInterrupted, onSessionReset }
 * @param {AbortSignal} [signal] - 用于「停止生成」
 * @param {object} [opts]
 *   @param {boolean} [opts.allowSessionReset=true] - 会话归属失效时是否允许「丢弃旧会话 + 自动以新会话重发」
 */
export async function streamChatMessage(message, sessionId, requestId, handlers = {}, signal, opts = {}) {
  const { onMeta, onSession, onStep, onToolResult, onToken, onDiscard, onDone, onError, onInterrupted } = handlers
  const allowReset = opts.allowSessionReset !== false

  // 未登录时先确保有游客凭证：它决定后端把长期记忆记在谁名下。
  // 放在 fetch 之前 await，失败也不会抛（见 ensureVisitorToken 的约定）。
  const visitorToken = await ensureVisitorToken()

  const timeout = AbortSignal.timeout?.(90000)
  const streamSignal = timeout && AbortSignal.any ? AbortSignal.any([signal, timeout].filter(Boolean)) : signal
  let resp
  try {
    resp = await fetch('/api/chat/stream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        ...(localStorage.getItem('token')
          ? { Authorization: `Bearer ${localStorage.getItem('token')}` }
          : {}),
      },
      body: JSON.stringify({
        message,
        sessionId,
        requestId,
        visitorId: getVisitorId(),
        visitorToken,
      }),
      signal: streamSignal,
    })
  } catch (e) {
    if (signal?.aborted) return
    if (timeout?.aborted) return onError?.('等待时间有点长，请稍后重试。')
    onError?.('暂时连不上导游，你的问题已保留。')
    return
  }

  if (!resp.ok || !resp.body) {
    onError?.(resp.status === 429 ? '提问有点频繁，请稍后再试～' : '导游暂时无法响应，请稍后重试。')
    return
  }

  const reader = resp.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let buffer = ''
  let full = ''
  /**
   * 本轮是否正常收尾（收到 done 或 error）。
   *
   * 2026-12-09：加这个标记是为了区分「服务器主动结束了这次回答」和
   * 「连接断了但 HTTP 流也结束了」—— 后者在弱网 / 切后台时非常常见，
   * 症状是回答停在一半、界面上没有任何提示，用户以为 AI 卡死。
   */
  let settled = false

  // 会话归属失效：本地残留的 sessionId 可能属于上一次登录的账号（或游客会话），
  // 后端会回 error「该会话不属于当前账号」。这不是用户该理解的错误 ——
  // 丢弃旧会话、以新会话自动重发一次，用户无感。
  let pendingSessionReset = false

  const handleEvent = (name, data) => {
    switch (name) {
      case 'meta':
        try { onMeta?.(JSON.parse(data)) } catch { /* 忽略格式异常 */ }
        break
      case 'session':
        try { onSession?.(JSON.parse(data)) } catch { /* 忽略 */ }
        break
      case 'execution':
        try { handlers.onExecution?.(JSON.parse(data)) } catch { /* 可选统计 */ }
        break
      case 'step':
        try { onStep?.(JSON.parse(data)) } catch { /* 忽略 */ }
        break
      case 'tool_result':
        try { onToolResult?.(JSON.parse(data)) } catch { /* 忽略格式异常，不影响正文 */ }
        break
      case 'discard':
        try { onDiscard?.(JSON.parse(data)) } catch { /* 忽略 */ }
        break
      case 'token':
        full += data
        onToken?.(data)
        break
      case 'done':
        settled = true
        onDone?.(data, full)
        break
      case 'error': {
        settled = true
        const isOwnershipError =
          typeof data === 'string' &&
          (data.includes('不属于当前账号') || data.includes('无权访问'))
        if (isOwnershipError && sessionId && allowReset) {
          pendingSessionReset = true
          return // 不向上层报错，改为静默自愈
        }
        onError?.(data)
        break
      }
      default:
        break
    }
  }

  // SSE 以「空行」分隔事件；逐块读取后按行解析，未闭合的行留在 buffer 里。
  //
  // 2026-12-08 修复：eventName / dataLine 必须**跨 chunk 保持**。
  // 原实现把它们定义在 flushLines 内部，每读一块就重置一次 —— 如果
  // 「event:tool_result\n」和「data:{...}\n\n」恰好落在两个 chunk 里，
  // eventName 在第二块已经被清空，事件就被静默丢弃。
  // 卡片 JSON 比 token 长得多，最容易踩到跨块边界，表现就是「后端发了、前端没这张卡」。
  let eventName = null
  let dataLine = ''

  const flushLines = (text) => {
    const lines = text.split('\n')
    const rest = lines.pop() // 最后一行可能不完整，留到下轮
    for (const raw of lines) {
      const line = raw.replace(/\r$/, '')
      if (line === '') {
        if (eventName) handleEvent(eventName, dataLine)
        eventName = null
        dataLine = ''
        continue
      }
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        dataLine += line.slice(5).replace(/^ /, '')
      }
    }
    return rest
  }

  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      buffer = flushLines(buffer)
    }
    if (buffer.trim()) flushLines(buffer + '\n')
  } catch (e) {
    if (signal?.aborted) return
    if (timeout?.aborted) return onError?.('等待时间有点长，请稍后重试。')
    // 读流过程中断开：交给上层决定「自动重连」还是「让用户点继续」
    onInterrupted?.()
    return
  }

  // 流正常结束却没收到 done —— 服务器中途断开也会走这里（HTTP 层看起来是正常 EOF）
  if (!settled && !signal?.aborted) {
    onInterrupted?.()
    return
  }

  // 会话失效自愈：清掉上层持有的旧 sessionId，以全新会话重发（只自愈一次）
  if (pendingSessionReset) {
    handlers.onSessionReset?.()
    await streamChatMessage(message, null, requestId, handlers, signal, {
      allowSessionReset: false,
    })
  }
}
