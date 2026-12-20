<script setup>
import { computed, ref, inject } from 'vue'
import { serverNow } from '@/utils/serverTime'
import { submitFeedback } from '@/api/analytics'
import { ElMessage } from 'element-plus'
import ExecutionDetails from './ExecutionDetails.vue'
import ToolCard from './ToolCard.vue'
import PhotoCard from './PhotoCard.vue'
import { renderMarkdown } from '@/utils/lightMarkdown'

const props = defineProps({
  message: {
    type: Object,
    required: true,
  },
  /**
   * 是否允许「换个说法 / 再详细点」（2026-12-11）。
   *
   * <p><b>只有最新那一条回答为 true。</b>原因是「重答」的实现方式：它把
   * 「上一轮提问 + 一句修饰语」当成新提问重发，而模型的上下文是会话滑窗
   * （最近若干轮）。点老消息上的重答时，滑窗里最新的一轮仍是别的题目 ——
   * 模型会顺着最新那轮去讲，答的和用户点的那条没关系。
   *
   * <p>要真正「点哪条答哪条」，后端得按消息 id 把上下文截到那一条之前，
   * 属于另一套改造；在那之前，把入口收在最新一条上是诚实的做法
   * （ChatGPT 也只对最后一条提供 regenerate）。
   */
  canRegenerate: { type: Boolean, default: false },
})

const emit = defineEmits(['card-action', 'regenerate', 'photo-guide'])

const feedbackGiven = ref(null)
const stepsOpen = ref(false)

async function giveFeedback(type) {
  const msgId = props.message.id || Date.now()
  feedbackGiven.value = type
  ElMessage.success(type === 'like' ? '已收到反馈' : '感谢反馈')
  try {
    await submitFeedback(msgId, type)
  } catch {
    // ignore
  }
}

function formatTime(timestamp) {
  if (!timestamp) return ''
  const date = new Date(timestamp)
  const now = new Date()
  const diff = (now - date) / 1000

  if (diff < 60) return '刚刚'
  if (diff < 3600) return `${Math.floor(diff / 60)}分钟前`
  if (diff < 86400) return `${Math.floor(diff / 3600)}小时前`
  return date.toLocaleDateString()
}

/** 正文：AI 消息走轻量 Markdown，用户消息保持纯文本（保留换行） */
const html = computed(() => (props.message.role === 'assistant'
  ? renderMarkdown(props.message.content)
  : ''))

/**
 * 进度摘要：把各步调过的工具压成一行。
 *
 * 依据：Studio Maydit《Show AI Reasoning UX》—— 展示**整理过的摘要**，
 * 而不是原始 ReAct transcript。原始过程里会有「等等，是不是错了」这种句子，
 * 用户会读成「产品自己也不确定」。
 */
const stepLabels = computed(() => {
  const out = []
  for (const step of props.message.steps || []) {
    for (const label of step.labels || []) {
      if (!out.includes(label)) out.push(label)
    }
  }
  return out
})

const stepsSummary = computed(() => (stepLabels.value.length
  ? `已处理 ${stepLabels.value.length} 项：${stepLabels.value.join(' · ')}`
  : ''))

/** 展开后每行 ≤ 16 字、最多 4 行 —— 再多就不该给游客看了 */
const stepLines = computed(() => stepLabels.value.slice(0, 8))

/** 卡片上方的引导语：先给结果，再给解释 */
const clock = inject('previewClock', () => ref(serverNow()), true)
function expiredPreview(c) {
  return c.type?.endsWith('_preview') && c.data?.expireAtMs && c.data.expireAtMs<=clock.value
}
const cardsLead = computed(() => {
  const cards = props.message.cards || []
  const pending = cards.filter(c => !expiredPreview(c) && (c.type?.endsWith('_preview') || c.data?.status === 'PREVIEW')).length
  const issues = cards.filter(c=>c.type==='booking_issue' || expiredPreview(c)).length
  if (issues) return [pending && pending+' 项待确认', issues+' 项需要调整'].filter(Boolean).join(' · ')
  return pending ? '有 ' + pending + ' 项预订待确认' : '共 ' + cards.length + ' 项结果'
})

function summary(card) {
  const d = card.data || {}
  switch (card.type) {
    case 'ticket_preview':
    case 'ticket_order': return [d.visitDate, d.visitorType, d.count && '× '+d.count, d.totalPrice != null && '¥'+d.totalPrice].filter(Boolean).join(' ')
    case 'dining_preview':
    case 'dining_reservation': return [d.time, d.restaurantName, d.partySize && d.partySize+' 位'].filter(Boolean).join(' ')
    case 'navigation': return [d.to, d.walkMinutes && '步行 '+d.walkMinutes+' 分钟'].filter(Boolean).join(' · ')
    default: return ''
  }
}

const canFeedback = computed(() => props.message.role === 'assistant'
  && !props.message.isError && props.message.content && !props.message.streaming)
</script>

<template>
  <div class="chat-message" :class="[message.role, { error: message.isError }]">
    <!-- 系统提示：待支付提醒、订单变更这类「系统说的话」。
         支付成功后同一条提示就地变成成功态（noticeKind === 'paid'），
         不删不换位置，游客能对上「就是刚才那条」。 -->
    <div
      v-if="message.role === 'system'"
      class="system-notice"
      :class="{ paid: message.noticeKind === 'paid' }"
    >
      <span class="notice-text">{{ message.content }}</span>
      <button
        v-if="message.action"
        class="notice-btn"
        type="button"
        @click="emit('card-action', message.action)"
      >{{ message.action.label || '去支付' }}</button>
    </div>

    <template v-else>
      <div v-if="message.role === 'user'" class="avatar">
        <el-avatar :size="30" class="user-avatar">
          <el-icon><User /></el-icon>
        </el-avatar>
      </div>
      <div class="content-wrapper">
        <!-- ① 进度摘要：折叠态常驻在答案上方 -->
        <ExecutionDetails v-if="message.execution?.length" :message="message" />
        <div v-else-if="stepsSummary" class="steps">
          <button
            class="steps-toggle"
            type="button"
            :aria-expanded="stepsOpen"
            @click="stepsOpen = !stepsOpen"
          >
            <span class="caret" :class="{ open: stepsOpen }">▸</span>
            {{ stepsSummary }}
          </button>
          <ul v-if="stepsOpen" class="steps-detail">
            <li v-for="(line, i) in stepLines" :key="i">{{ line }}</li>
          </ul>
        </div>

        <!-- ② 卡片在前：先给结果，再给解释（原来卡片排在正文后面像孤儿） -->
        <div v-if="message.cards?.length" class="tool-cards">
          <p class="cards-lead">{{ cardsLead }}</p>
          <template v-for="(card, i) in message.cards" :key="card?.data?.previewId || card?.data?.orderId || card?.data?.reservationId || i">
            <details v-if="message.cards.length > 1 && summary(card)" class="stop">
              <summary>{{ summary(card) }}
                <small>{{ expiredPreview(card) ? '已过期' : card.type.endsWith('_preview') ? '待确认' : '详情' }}</small>
              </summary>
              <ToolCard :card="card" @action="emit('card-action', $event)" />
            </details>
            <ToolCard v-else :card="card" @action="emit('card-action', $event)" />
          </template>
        </div>

        <!-- ③ 拍照识景结果：照片与讲解卡放在正文之前 -->
        <PhotoCard
          v-if="message.photo"
          :photo="message.photo"
          @guide="emit('photo-guide', $event)"
        />

        <p v-if="message.recovered" class="cards-lead">已更新上方卡片，以下为调整前的回复。</p>
        <!-- ④ 正文 -->
        <div class="bubble" :class="message.role">
          <span v-if="message.streaming && !message.content" class="typing" aria-label="正在思考">
            <i></i><i></i><i></i>
          </span>
          <div
            v-else-if="message.role === 'assistant'"
            class="text md"
            v-html="html"
          ></div>
          <span v-else class="text">{{ message.content }}</span>
          <span v-if="message.streaming && message.content" class="cursor">▍</span>
        </div>

        <div v-if="message.content" class="meta-row">
          <span class="time">{{ formatTime(message.timestamp) }}</span>
        </div>

        <!-- ⑤ 反馈（每条回答都有）+ 重答（只给最新一条，见 canRegenerate 的说明） -->
        <div v-if="canFeedback" class="feedback-bar">
          <button
            class="fb-btn"
            :class="{ active: feedbackGiven === 'like' }"
            @click="giveFeedback('like')"
            title="有帮助"
          >有用</button>
          <button
            class="fb-btn"
            :class="{ active: feedbackGiven === 'dislike' }"
            @click="giveFeedback('dislike')"
            title="没帮助"
          >没用</button>
          <template v-if="canRegenerate && !message.photo && !message.cards?.length">
            <button class="fb-btn text-btn" @click="emit('regenerate', 'rewrite')">换个说法</button>
            <button class="fb-btn text-btn" @click="emit('regenerate', 'detail')">再详细点</button>
          </template>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.chat-message {
  display: flex;
  gap: 10px;
  margin-bottom: 22px;
  max-width: 82%;
}

/* AI 回答占满内容宽度，读起来更顺（气泡框会把长文本挤窄） */
.chat-message.assistant {
  max-width: 100%;
}

.chat-message.user {
  flex-direction: row-reverse;
  margin-left: auto;
}

.chat-message.assistant {
  margin-right: auto;
}

.user-avatar {
  background: var(--color-bg-tint);
  color: var(--color-ink-soft);
}

.chat-message.error .bubble.assistant {
  color: var(--color-ink-soft);
  background: transparent;
}

.content-wrapper {
  display: flex;
  flex-direction: column;
  min-width: 0;
  width: 100%;
}

.chat-message.user .content-wrapper {
  align-items: flex-end;
  width: auto;
}

.bubble {
  padding: 10px 14px;
  border-radius: 12px;
  font-size: 14px;
  line-height: 1.6;
  word-break: break-word;
  white-space: pre-wrap;
  max-width: 100%;
}

.bubble.user {
  background: var(--color-bg-tint);
  color: var(--color-ink);          /* 浅灰底必须配深字，白字会看不见 */
  border-top-right-radius: 4px;
}

/* AI：完全没有气泡 —— 去掉边框、底色、内边距和圆角，
   让回答直接落在页面上，长文本读起来不会被框挤窄 */
.bubble.assistant {
  background: transparent;
  color: var(--color-ink);
  border: none;
  padding: 0;
  border-radius: 0;
  font-size: var(--text-base);
  line-height: 1.75;
}

/* 轻量 Markdown 渲染出来的块：段间距收紧，避免一整段墙字 */
.bubble.assistant .md :deep(p) {
  margin: 0 0 8px;
}

.bubble.assistant .md :deep(p:last-child) {
  margin-bottom: 0;
}

.bubble.assistant .md :deep(.md-h) {
  font-weight: 600;
  color: var(--color-ink);
}

.bubble.assistant .md :deep(ul) {
  margin: 4px 0 8px;
  padding-left: 18px;
}

.bubble.assistant .md :deep(li) {
  margin: 2px 0;
}

.bubble.assistant .md :deep(strong) {
  font-weight: 600;
  color: var(--color-brand);
}

.bubble.assistant .md :deep(code) {
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--color-bg-tint);
  font-size: 0.92em;
}

/* ── 进度摘要 ── */
.steps {
  margin-bottom: 10px;
}

.steps-toggle {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 5px 11px;
  border: 1px solid var(--color-line);
  border-radius: var(--radius-full);
  background: var(--color-bg-tint);
  color: var(--color-ink-soft);
  font-family: var(--font-body);
  font-size: 12px;
  line-height: 1.5;
  text-align: left;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

.caret {
  display: inline-block;
  font-size: 10px;
  color: var(--color-muted);
  transition: transform 160ms ease-out;
}

.caret.open {
  transform: rotate(90deg);
}

.steps-detail {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

/* ── 卡片区 ── */
.tool-cards {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-bottom: 12px;
}

.cards-lead {
  margin: 0;
  font-size: 12px;
  color: var(--color-muted-text);
}

/* ── 时间 ── */
.time {
  font-size: 12px;
  color: var(--color-muted-text);
  margin-top: 4px;
}

.meta-row {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 4px;
}

/* ── 流式光标 / 打字动画 ── */
.cursor {
  display: inline-block;
  margin-left: 1px;
  color: var(--color-brand);
  animation: blink 1s step-end infinite;
}

.typing {
  display: inline-flex;
  gap: 4px;
  align-items: center;
  height: 1.4em;
}

.typing i {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--color-brand);
  opacity: 0.25;
  animation: typing-bounce 1.1s ease-in-out infinite;
}

.typing i:nth-child(2) { animation-delay: 0.15s; }
.typing i:nth-child(3) { animation-delay: 0.3s; }

@keyframes typing-bounce {
  0%, 100% { opacity: 0.2; transform: translateY(0); }
  50% { opacity: 0.85; transform: translateY(-3px); }
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0; }
}

/* ── 反馈 / 重答 ── */
.feedback-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.fb-btn {
  min-height:34px;
  position: relative;
  background: none;
  border: 1px solid var(--color-line);
  border-radius: 8px;
  padding: 2px 7px;
  cursor: pointer;
  font-family: var(--font-body);
  font-size: 13px;
  line-height: 1.6;
  color: var(--color-ink-soft);
  transition: all 0.15s;
  -webkit-tap-highlight-color: transparent;
}

/* 视觉尺寸不变，命中区扩到 44×44（iOS HIG / WCAG 2.2） */
.fb-btn::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.fb-btn.text-btn {
  font-size: 12px;
  color: var(--color-muted-text);
}

.fb-btn:hover {
  background: var(--color-bg-tint);
  border-color: var(--color-line-strong);
}

.fb-btn.active {
  background: var(--color-brand-soft);
  border-color: var(--color-brand);
}

/* ── 系统提示 ── */
.system-notice {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  margin: 0 auto;
  padding: 9px 13px;
  border: 1px dashed var(--color-accent);
  border-radius: 12px;
  background: var(--color-accent-soft);
  color: var(--color-accent);
  font-size: 12px;
  line-height: 1.6;
}

.notice-text {
  flex: 1;
}

/* 成功态：实线 + 品牌绿，和「还在等你去支付」的虚线暖金一眼能分开 */
.system-notice.paid {
  border-style: solid;
  border-color: var(--color-success);
  background: rgba(46, 125, 91, 0.08);
  color: var(--color-success);
}

.system-notice.paid .notice-text::before {
  content: '✓ ';
}

.notice-btn {
  flex-shrink: 0;
  padding: 5px 13px;
  border: none;
  border-radius: var(--radius-full);
  background: var(--color-accent);
  color: #fff;
  font-family: var(--font-body);
  font-size: 12px;
  cursor: pointer;
}

/* 436px 的手机屏上，省掉头像给正文和卡片让宽度 */
@media (max-width: 480px) {
  .chat-message {
    max-width: 100%;
    margin-bottom: 18px;
  }

  .chat-message.user {
    max-width: 88%;
  }

  .chat-message .avatar {
    display: none;
  }

  .bubble {
    font-size: 15px;
  }

  .tool-cards {
    gap: 10px;
  }
}
.stop {border-left:2px solid var(--color-brand-soft);padding:0 0 4px 12px;margin-left:5px}
.stop summary {cursor:pointer;padding:13px 0;font-size:14px;color:var(--color-brand);line-height:1.6}
.stop small {float:right;margin-left:4px;color:var(--color-muted-text)}
.stop[open] summary {padding-bottom:0}
</style>