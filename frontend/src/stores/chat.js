import { defineStore } from 'pinia'
import { ref } from 'vue'
import { streamChatMessage } from '@/api/chat'
import { newRequestId } from '@/utils/identity'
import { summarizeTools } from '@/utils/toolLabels'

/**
 * 对话状态（SSE 真流式 + 断流自愈）。
 *
 * 保留的能力：逐字输出、Agent 执行步骤、工具卡片、停止生成、错误兜底。
 *
 * 2026-12-09 新增「断流自愈」，因为移动端和桌面端的网络环境不是一回事：
 *   桌面连着 WiFi，断流基本见不到；手机在景区里切后台、进隧道、信号抖动，
 *   SSE 断掉是常态。原来的实现断流后只是把 loading 置 false，
 *   表现为「AI 说到一半就不说了，也没有任何提示」——用户只会觉得卡死。
 *
 * 自愈分两档，依据是「有没有已经显示出来的内容」：
 *   - 一个字都没收到 → 静默自动重连，最多 2 次（没有内容，重连不会重复显示）；
 *   - 已经显示了一部分 → 不自动重连（会把已显示内容刷成重复），
 *     改为标记「已中断」并让用户点一下「继续」。
 */
export const useChatStore = defineStore('chat', () => {
  const messages = ref([])
  const sessionId = ref(null)
  const loading = ref(false)
  /** 最后一条回答是否因断流被中断，供界面显示「继续」入口 */
  const interrupted = ref(false)

  /** 当前正在进行的请求，用于「停止生成」 */
  let currentAbort = null
  /** 当前助手消息在 messages 中的下标 */
  let currentAssistantIndex = -1
  /** 本次发送的幂等键（重试时复用；新发送则重建） */
  let currentRequestId = null
  /** 最近一次用户输入，供「继续」重发 */
  let lastContent = ''
  let lastRequestId = ''

  /**
   * 流式过程中的一行进度提示（如「已处理 2 项：查询门票价格 · 定位最近设施」）。
   *
   * 原来这里是一组「第 N 步：已调用工具」的药丸 —— 没有任何信息量，
   * 观众看不出 Agent 在干什么。现在改成一句可读摘要，折叠态常驻在答案上方。
   */
  const liveHint = ref('')
  /** 本轮已经发生过的工具动作（去重后的中文标签） */
  let currentToolLabels = []
  /** 单步的工具标签集合，写入当前助手消息，供历史里回看 */
  let currentStepLabels = []

  /** 运行时指标（traceId 等，可用于调试展示） */
  const lastTrace = ref(null)

  function _pushAssistantSkeleton() {
    currentAssistantIndex = messages.value.length
    messages.value.push({
      role: 'assistant',
      content: '',
      timestamp: Date.now(),
      streaming: true,
      steps: [],
    })
  }

  function _appendToAssistant(text) {
    if (currentAssistantIndex === -1) _pushAssistantSkeleton()
    messages.value[currentAssistantIndex].content += text
  }

  /**
   * 把工具卡片挂到当前助手消息上。
   *
   * 同一条业务单据会产生两张卡：预览卡（ticket_preview）和确认后的正式卡（ticket_order）。
   * 用 previewId / orderId / reservationId 做去重键，后者替换前者，避免「一张票卡两个状态」
   * 同时挂在页面上。取消时同理，用 orderId 找到原卡替换成 CANCELLED。
   */
  // 只替换用户点击的失败项，其他预览、订单及其到期时间不变。
  function recoverCard(original, next) {
    for (const message of messages.value) {
      const index = message.cards?.indexOf(original) ?? -1
      if (index < 0) continue
      message.cards.splice(index, 1, next)
      message.recovered = next.type !== 'booking_issue'
      return
    }
  }

  function _upsertCard(card) {
    if (!card || !card.type) return
    if (currentAssistantIndex === -1) _pushAssistantSkeleton()
    const msg = messages.value[currentAssistantIndex]
    if (!msg) return
    if (!Array.isArray(msg.cards)) msg.cards = []
    const data = card.data || {}
    const key = data.previewId || data.orderId || data.reservationId || data.holdId
    if (key) {
      const idx = msg.cards.findIndex((c) => {
        const d = c?.data || {}
        return d.previewId === key || d.orderId === key
          || d.reservationId === key || d.holdId === key
      })
      if (idx >= 0) {
        msg.cards.splice(idx, 1, card)
        return
      }
    }
    msg.cards.push(card)
  }

  /**
   * 支付成功后把历史卡片上的支付状态就地改掉。
   *
   * 为什么不重新请求后端：卡片是历史消息的一部分，重新拉取会把整段对话刷掉；
   * 而且支付这件事的真相在订单接口里，卡片只需要跟着变一个标签。
   */
  function patchCardByOrder(orderId, patch) {
    if (!orderId) return
    for (const msg of messages.value) {
      if (!Array.isArray(msg.cards)) continue
      for (const card of msg.cards) {
        if (card?.data?.orderId === orderId) {
          Object.assign(card.data, patch)
        }
      }
    }
  }

  /**
   * 按业务键（订单号 / 预约号 / 预览号 / holdId）就地改卡片。
   *
   * <p>取消订单后必须能立刻把卡片标成「已取消」，否则游客会看到
   * 「对话里还是生效状态、订单页却已经没了」这种自相矛盾。
   */
  function patchCardByKey(key, patch) {
    if (!key || !patch) return
    for (const msg of messages.value) {
      if (!Array.isArray(msg.cards)) continue
      for (const card of msg.cards) {
        const d = card?.data || {}
        if (d.orderId === key || d.reservationId === key || d.previewId === key || d.holdId === key) {
          Object.assign(d, patch)
        }
      }
    }
  }

  /**
   * 用「确认/取消」直连接口返回的新卡，替换掉原来那张预览卡。
   *
   * <p>为什么要替换而不是新增：预览卡和正式卡是同一张业务单据的两个状态，
   * 两张都挂着会让游客以为下了两单。替换键取 previewId / orderId / reservationId / holdId。
   *
   * @returns {boolean} 是否找到并替换（找不到时调用方可以退化成追加）
   */
  function replaceCardByPreview(previewId, nextCard) {
    if (!previewId || !nextCard) return false
    for (const msg of messages.value) {
      if (!Array.isArray(msg.cards)) continue
      for (let i = 0; i < msg.cards.length; i++) {
        const d = msg.cards[i]?.data || {}
        if (d.previewId === previewId || d.orderId === previewId
          || d.reservationId === previewId || d.holdId === previewId) {
          msg.cards.splice(i, 1, nextCard)
          return true
        }
      }
    }
    return false
  }

  /**
   * 往对话流里插一条系统提示（如「订单已创建，请在 14:32 前完成支付」+ 去支付按钮）。
   *
   * <p>为什么需要：待支付提醒原来只有底部 Tab 的数字角标一条通道，
   * 游客切走再回来很容易忘了自己还有一单没付。对话流是用户一定会看的地方。
   */
  function pushNotice(text, action = null) {
    messages.value.push({
      role: 'system',
      content: text,
      action,
      timestamp: Date.now(),
    })
  }

  /**
   * 支付成功后，就把那条「请在 xx 前完成支付 + 去支付」的系统提示改成成功态。
   *
   * <p>为什么是**就地改**而不是删掉：游客可能正盯着这条提示看，凭空消失会以为
   * 支付没成功；而留着旧文案 + 一个还能点的「去支付」更糟 —— 点下去后端只会回
   * 「该订单已经支付完成」。改成「支付成功，已出票」既解释了状态变化，也留下了
   * 一条可追溯的记录（这条提示本身还在原来的位置）。
   *
   * <p>一码通（`secondary_pass`）的 orderId 传的是 passId，走的是同一套键，
   * 所以不需要区分类型：谁发起的支付，谁传进来的业务键就会命中对应的那条提示。
   *
   * @param {string} orderId 业务键（订单号，或一码通的 passId）
   * @param {string} text    成功提示文案
   * @returns {boolean} 是否命中并更新（没命中说明这条提示不在当前对话里）
   */
  function resolvePayNotice(orderId, text) {
    if (!orderId) return false
    let hit = false
    for (const msg of messages.value) {
      if (msg.role !== 'system' || msg.action?.type !== 'pay') continue
      if (msg.action.orderId !== orderId) continue
      msg.content = text || '支付成功，已出票'
      // 去掉「去支付」按钮：这张单已经付过了，留着按钮只会诱导重复支付
      msg.action = null
      msg.noticeKind = 'paid'
      hit = true
    }
    return hit
  }

  /**
   * 回放一条历史会话：用后端存的对话文字替换当前对话，并把 sessionId 切过去。
   *
   * <p>为什么要切 sessionId：历史回放之后继续说话，后端应该把新消息追加到
   * **同一条会话**，而不是新建一条。sessionId 不切的话，列表里会出现两条
   * 内容几乎一样的会话，游客下次翻开也不知道该点哪条。
   *
   * <p>为什么只保留 role / content：历史接口本来就只有文字 —— 卡片（订单、
   * 一码通、导航图）是工具产出的结构化数据，没有落库。这里**不补空 cards/steps**，
   * 让「没有就是没有」这件事在界面层显式表达（回放时另给一行轻提示）。
   *
   * @param {string} sessionKey 该会话的 sessionId
   * @param {Array<{role:string, content:string, createdAt?:string}>} historyMessages
   */
  function loadSession(sessionKey, historyMessages) {
    // 回放前先把正在跑的那条流停掉：否则旧回答会继续往新消息数组里写
    if (loading.value) stopGenerating()

    const list = Array.isArray(historyMessages) ? historyMessages : []
    messages.value = list
      .filter((m) => m && (m.role === 'user' || m.role === 'assistant')
        && typeof m.content === 'string' && m.content)
      .map((m) => {
        const parsed = m.createdAt ? new Date(String(m.createdAt).replace(' ', 'T')).getTime() : NaN
        return {
          role: m.role,
          content: m.content,
          timestamp: Number.isFinite(parsed) ? parsed : Date.now(),
          fromHistory: true,
        }
      })

    sessionId.value = sessionKey || null
    currentAssistantIndex = -1
    currentAbort = null
    loading.value = false
    interrupted.value = false
    liveHint.value = ''
    currentRequestId = null
    lastContent = ''
    lastRequestId = ''
  }

  /**
   * 往对话流里插一条**非模型产出**的消息（拍照识景的识别结果、工程性提示等）。
   *
   * <p>为什么从这里统一入口而不是让组件直接 push：消息的形状（role / cards / timestamp）
   * 是这个 store 的约定，散在各组件里手拼，迟早出现「有的消息没有 timestamp、
   * 渲染时挤成一团」这种问题。识别结果也必须是**历史消息的一部分** ——
   * 游客切到订单页再回来，那张照片和结论要还在。
   *
   * @param {object} message 至少含 role / content
   */
  function pushMessage(message) {
    if (!message || !message.role) return
    messages.value.push({ timestamp: Date.now(), ...message })
  }

  /**
   * 发送一条消息（SSE 流式）。
   * @param {string} content
   * @param {object} [opts]
   * @param {boolean} [opts.retry] - 是否为「重试上一条」：复用同一 requestId 以触发后端幂等
   */
  function sendTextMessage(content, opts = {}) {
    if (!content || !content.trim() || loading.value) return

    // 非重试 → 新意图，生成新幂等键；重试 → 复用旧键（后端会直接返回首次结果）
    currentRequestId = opts.retry && currentRequestId ? currentRequestId : newRequestId()

    messages.value.push({
      role: 'user',
      content,
      timestamp: Date.now(),
    })

    _run(content, currentRequestId, 0)
  }

  /** 真正跑一次流式请求；attempt 只用于「一个字都没收到」时的静默重连计数 */
  function _run(content, requestId, attempt, opts = {}) {
    lastContent = content
    lastRequestId = requestId
    loading.value = true
    interrupted.value = false
    liveHint.value = '正在理解你的问题…'
    currentToolLabels = []
    currentStepLabels = []
    currentAssistantIndex = -1
    _pushAssistantSkeleton()
    const reply = messages.value[currentAssistantIndex]
    const started = performance.now()
    reply.execution = []

    currentAbort = new AbortController()

    const autoRetry = () => {
      if (attempt >= 2) return false
      // 把空骨架扔掉，延迟后重连；没有内容，重复风险为零
      if (currentAssistantIndex !== -1) messages.value.splice(currentAssistantIndex, 1)
      currentAssistantIndex = -1
      const pending = currentAbort
      setTimeout(() => pending === currentAbort && !pending.signal.aborted && _run(content, requestId, attempt + 1), 400 * (attempt + 1))
      return true
    }

    streamChatMessage(
      content,
      sessionId.value,
      requestId,
      {
        onExecution: event => reply.execution.push(event),
        onMeta: (meta) => {
          lastTrace.value = { traceId: meta.traceId }
        },
        onSession: (payload) => {
          // 服务端下发会话标识：存起来供后续消息复用，
          // 否则每条消息都会被后端当成新会话（历史列表里会出现一堆单条会话）。
          if (payload?.sessionId) sessionId.value = payload.sessionId
        },
        onSessionReset: () => {
          // 旧 sessionId 已被后端判定为不属于当前账号（如切换过账号后残留）：
          // 立刻清掉，避免后续消息继续踩同一个坑。重发由 api 层自动完成。
          sessionId.value = null
        },
        onStep: (step) => {
          if (step.phase === 'start') {
            liveHint.value = currentToolLabels.length
              ? `已处理 ${currentToolLabels.length} 项，正在整理答案…`
              : '正在理解你的问题…'
            currentStepLabels = []
          } else if (step.phase === 'end') {
            // 2026-12-10：后端 step 事件现在带 tools，可以翻成具体动作
            const labels = summarizeTools(step.tools)
            currentStepLabels = labels
            for (const label of labels) {
              if (!currentToolLabels.includes(label)) currentToolLabels.push(label)
            }
            if (labels.length) {
              liveHint.value = `已处理 ${currentToolLabels.length} 项：${currentToolLabels.join(' · ')}`
              const msg = currentAssistantIndex !== -1 ? messages.value[currentAssistantIndex] : null
              if (msg) {
                if (!Array.isArray(msg.steps)) msg.steps = []
                msg.steps.push({ step: step.step, labels })
              }
            } else if (currentToolLabels.length) {
              liveHint.value = '正在整理答案…'
            }
          }
        },
        onToolResult: (payload) => {
          // 工具卡片：订单/预约/导航图。与正文独立，模型看不到它，也不会把它念出来。
          if (payload?.card?.type === 'knowledge_sources') {
            reply.execution.push({ kind: 'rag', ...payload.card.data })
            return
          }
          _upsertCard(payload?.card)
        },
        onDiscard: () => {
          // 该步其实是工具调用步，撤销已显示的文本（真流式下会先显示一部分再撤回）
          if (currentAssistantIndex !== -1) {
            messages.value[currentAssistantIndex].content = ''
          }
        },
        onToken: (token) => {
          _appendToAssistant(token)
        },
        onDone: (answer, full) => {
          reply.elapsed = Math.round(performance.now() - started)
          if (currentAssistantIndex !== -1) {
            // 用 done 的完整答案兜底校正（防止丢包导致拼接不一致）
            if (answer && messages.value[currentAssistantIndex].content !== answer) {
              messages.value[currentAssistantIndex].content = answer || full
            }
            messages.value[currentAssistantIndex].streaming = false
          }
          loading.value = false
          interrupted.value = false
          liveHint.value = ''
          currentAbort = null
        },
        onInterrupted: () => {
          const cur = currentAssistantIndex !== -1 ? messages.value[currentAssistantIndex] : null
          if (cur?.cards?.length) {
            cur.content += '\n\n连接中断，已返回的结果仍可使用。请只补充未完成的需求。'
            cur.streaming = false
            cur.isError = true
            loading.value = false
            currentAbort = null
            liveHint.value = ''
            return
          }
          const hasContent = !!cur?.content
          if (!hasContent && autoRetry()) {
            return
          }
          if (cur) {
            cur.streaming = false
            cur.interrupted = true
          }
          loading.value = false
          currentAbort = null
          interrupted.value = true
          liveHint.value = ''
        },
        onError: (msg) => {
          if (currentAssistantIndex !== -1) {
            const cur = messages.value[currentAssistantIndex]
            // 后端错误文案本身可能已经以「抱歉」开头（MODEL_ERROR 的兜底话术），
            // 再拼一次就成了「抱歉，抱歉，AI 服务暂时不可用」。
            const text = msg || '暂时无法回答，请稍后再试。'
            const prefix = text.startsWith('抱歉') ? '' : '抱歉，'
            if (!cur.content) {
              cur.content = prefix + text
              cur.isError = true
            } else {
              cur.content += `\n\n[错误: ${text}]`
              cur.isError = true
            }
            cur.retryable = !cur.cards?.length
            if (!cur.retryable) cur.content += '\n已返回的结果已保留，请只补充未完成的需求。'
            cur.streaming = false
          }
          loading.value = false
          currentAbort = null
          liveHint.value = ''
        },
      },
      currentAbort.signal
    )
  }

  /**
   * 断流后继续。
   *
   * 复用同一个 requestId：后端按 requestId 幂等，不会真的把同一句话执行两次。
   * 先把被打断的助手气泡丢掉，避免出现「前半段 + 重新生成的前半段」两截内容。
   */
  function retryLast() {
    if (loading.value || !lastContent) return
    const last = messages.value[messages.value.length - 1]
    if (last?.role === 'assistant' && (last.isError || last.interrupted || last.streaming || !last.content)) {
      messages.value.pop()
    }
    _run(lastContent, lastRequestId, 0)
  }

  /**
   * 「换个说法 / 再详细点」：只重答**最后一条**回答。
   *
   * <p>为什么要做这个：Thesys《Generative UI Report 2025》里 92% 的人不会重读
   * 一条不满意的回复，而是直接离开；被问最看重什么时 73% 选「易懂」。
   * 重答的成本极低，但能把这两件事都往回拉一点。
   *
   * <p><b>2026-12-11 收紧成「只对最后一条」：</b>后端的上下文是会话滑窗
   * （最近若干轮），重答只是把「上一轮提问 + 修饰语」当成新提问重发，
   * 并不会把上下文拨回被点的那一条。所以点老消息时，滑窗里最新一轮仍是别的题目，
   * 模型会顺着最新那轮回答 —— 答的和用户点的那条没关系。
   * 界面上老消息已经不显示这两个按钮（见 ChatMessage 的 canRegenerate），
   * 这里再兜一层：最后一条不是回答就直接返回，不做任何删除与请求。
   *
   * <p>不新增用户气泡 —— 用户点的是「重答」，不是「又说了一遍」。
   */
  function regenerate(mode = 'rewrite') {
    if (loading.value) return
    const list = messages.value
    const last = list[list.length - 1]
    if (!last || last.role !== 'assistant') return
    // 提问取「这条回答之前最近的一个用户气泡」
    const question = [...list.slice(0, -1)].reverse().find((m) => m.role === 'user')
    if (!question) return
    list.pop()
    const suffix = mode === 'detail'
      ? '\n\n（请把这件事再讲详细一点，最多 6 句）'
      : '\n\n（请换个说法重讲一遍，不要重复刚才的措辞）'
    _run(question.content + suffix, newRequestId(), 0)
  }

  /** 停止生成 */
  function stopGenerating() {
    if (currentAbort) {
      currentAbort.abort()
      currentAbort = null
    }
    if (currentAssistantIndex !== -1) {
      const cur = messages.value[currentAssistantIndex]
      if (cur && cur.streaming) {
        cur.content += '\n\n（已停止生成）'
        cur.streaming = false
      }
    }
    loading.value = false
    liveHint.value = ''
  }

  /**
   * 只重置会话归属，**保留已显示的消息**。
   *
   * <p>为什么需要这个和 {@link clearMessages} 分开：
   * 登录/登出时必须丢掉旧 sessionId（否则后端会判「该会话不属于当前账号」，
   * 甚至可能读到上一个账号的内容），但**不能顺手把屏幕清空** ——
   * 游客点「确认预订」被拦住 → 登录 → 后端已经把预览单迁移到新账号并出票了，
   * 如果此时清屏，那张卡就再也不会变成「出票成功」，用户看到的是「登录完什么都没发生」。
   * 所以这里只把 sessionId 置空，下一次发送自然开新会话。
   */
  function resetSession() {
    sessionId.value = null
    currentAssistantIndex = -1
  }

  function clearMessages() {
    for (const msg of messages.value) {
      if (msg.photo?.imageUrl?.startsWith('blob:')) URL.revokeObjectURL(msg.photo.imageUrl)
    }
    messages.value = []
    sessionId.value = null
    currentAssistantIndex = -1
    liveHint.value = ''
    currentRequestId = null
    lastContent = ''
    lastRequestId = ''
    interrupted.value = false
  }

  function destroy() {
    stopGenerating()
  }

  return {
    messages,
    sessionId,
    loading,
    interrupted,
    liveHint,
    lastTrace,
    sendTextMessage,
    recoverCard,
    retryLast,
    regenerate,
    pushMessage,
    patchCardByOrder,
    patchCardByKey,
    replaceCardByPreview,
    pushNotice,
    resolvePayNotice,
    loadSession,
    stopGenerating,
    clearMessages,
    resetSession,
    destroy,
  }
})