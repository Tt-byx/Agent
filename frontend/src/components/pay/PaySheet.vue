<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useOrdersStore, friendlyPayError } from '@/stores/orders'
import { expireAtOf, serverNow, syncServerTime } from '@/utils/serverTime'

/**
 * 支付面板（底部弹层）。
 *
 * 三个状态必须是真的：处理中 / 成功 / 失败 —— 异常分支不靠前端假装。
 * 明示模拟交易范围。
 * 想演示失败分支时用 `?debug=1` 打开，入口自然出现。
 */
const store = useOrdersStore()

/** 调试开关：只有带 ?debug=1 打开才出现「试一次失败」的入口 */
const debugMode = typeof window !== 'undefined'
  && new URLSearchParams(window.location.search).has('debug')

const now = ref(serverNow())
let timer = null

watch(
  () => store.payOpen,
  (open) => {
    if (open) {
      // 打开面板时校准一次服务端时间：这一步最值得花钱，
      // 因为游客正在看的就是「还剩几分钟能付」（方案 §8.3 #5）
      syncServerTime().then(() => { now.value = serverNow() })
      now.value = serverNow()
      timer = setInterval(() => { now.value = serverNow() }, 1000)
      // 面板打开时锁住背景滚动：否则手指一滑，后面的对话跟着滚，
      // 弹层看起来像「浮在会动的纸上」。关闭时还原，不能直接写死 overflow。
      document.body.style.overflow = 'hidden'
    } else {
      if (timer) {
        clearInterval(timer)
        timer = null
      }
      document.body.style.overflow = ''
    }
  }
)

onBeforeUnmount(() => {
  document.body.style.overflow = ''
})

/**
 * 支付截止时刻。
 *
 * <p>优先用后端下发的 `expireAtMs`（绝对时刻）；只有它缺失时才退回解析墙上时间 ——
 * 那条路径会把本机时区与时钟偏差带进来，是降级路径。
 */
const expireAtMs = computed(() => expireAtOf(store.payment))

const remainMs = computed(() =>
  expireAtMs.value == null ? null : Math.max(0, expireAtMs.value - now.value)
)

const remainText = computed(() => {
  if (remainMs.value == null) return ''
  const total = Math.floor(remainMs.value / 1000)
  const m = String(Math.floor(total / 60)).padStart(2, '0')
  const s = String(total % 60).padStart(2, '0')
  return `${m}:${s}`
})

const expired = computed(() => remainMs.value === 0)
const busy = computed(() => store.payPhase === 'paying')
const done = computed(() => store.payPhase === 'done')
const failed = computed(() => store.payPhase === 'failed')
const canPay = computed(() => !!store.payment?.paymentId && !expired.value && !busy.value && !done.value)

/**
 * 面板上给游客看的那句话。
 *
 * <p>store 里存的是「后端说了什么」（或已经翻译过的），这里再过一层映射，
 * 保证无论是 prepare 失败、confirm 失败还是后端 failReason，落到眼睛里的都是
 * 人话：比如「这单已经付过了，不用再付一次」，而不是「请求失败」。
 * 映射对已翻译的文本幂等，不会重复加工。
 */
const payErrorText = computed(() => (store.payError ? friendlyPayError(store.payError) : ''))

const amountText = computed(() => {
  const n = store.payment?.amount
  return n == null ? '—' : `¥${n}`
})
</script>

<template>
  <div v-if="store.payOpen" class="pay-layer">
    <div class="pay-backdrop" @click="store.reset()"></div>

    <section class="pay-sheet" role="dialog" aria-modal="true" aria-label="订单支付">
      <div class="sheet-grip" aria-hidden="true"></div>

      <!-- 成功：盖住整张面板，避免一闪而过看不清 -->
      <div v-if="done" class="pay-success">
        <div class="success-mark">
          <svg viewBox="0 0 24 24" width="30" height="30" fill="none">
            <path d="m6 12.5 4 4 8-8.5" stroke="currentColor" stroke-width="2.2"
                  stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </div>
        <strong>支付成功</strong>
        <p>{{ amountText }} 已支付</p>
      </div>

      <template v-else>
        <header class="sheet-head">
          <div>
            <p class="sheet-eyebrow">模拟支付</p>
            <h2 class="sheet-title">{{ store.payment?.subject || '门票订单' }}</h2>
          </div>
          <button v-if="!busy" class="sheet-close" type="button" aria-label="关闭"
                  @click="store.reset()">✕</button>
        </header>

        <div class="amount-row">
          <span class="amount">{{ amountText }}</span>
          <span v-if="remainText" class="countdown" :class="{ urgent: remainMs < 120000 }">
            {{ expired ? '支付窗口已结束' : `剩余 ${remainText}` }}
          </span>
        </div>

        <div class="pay-method">
          <span class="method-icon" aria-hidden="true">◎</span>
          <div class="method-text">
            <strong>仅供体验，不会真实下单或扣款</strong>
          </div>
          <span class="method-check" aria-hidden="true">✓</span>
        </div>

        <p v-if="failed && payErrorText" class="pay-error">{{ payErrorText }}</p>
        <p v-else-if="expired" class="pay-error">
          超过 15 分钟未支付，这单会被自动关闭，票额退回。请回到对话重新下单。
        </p>

        <div class="pay-actions">
          <button class="pay-btn primary" type="button" :disabled="!canPay"
                  @click="store.submitPay('success')">
            <span v-if="busy" class="spinner" aria-hidden="true"></span>
            {{ busy ? '支付处理中…' : (failed ? '重新支付' : `确认模拟支付 ${amountText}`) }}
          </button>
          <button class="pay-btn ghost" type="button" :disabled="busy"
                  @click="store.submitPay('cancel')">取消</button>
        </div>

        <!-- 异常分支的入口：只在 ?debug=1 时出现。
             正常游客看到的是一张干净的收银台，不该有一个「模拟失败」按钮。 -->
        <button v-if="debugMode && !busy" class="sim-link" type="button"
                @click="store.submitPay('fail')">
          试一次支付失败
        </button>
      </template>
    </section>
  </div>
</template>

<style scoped>
/* 浮层贴住「外壳的可视区域」而不是 layout viewport：
   键盘弹起时外壳会变矮，浮层的 bottom 必须跟着变，否则面板被压在键盘后面 */
.pay-layer {
  position: fixed;
  top: var(--app-top, 0px);
  left: 0;
  right: 0;
  height: var(--app-h, 100dvh);
  z-index: 60;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}

.pay-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(20, 34, 28, 0.42);
  animation: fade-in var(--dur-fast, 160ms) ease-out;
}

.pay-sheet {
  position: relative;
  width: 100%;
  max-width: 480px;
  padding: 10px 18px calc(18px + env(safe-area-inset-bottom));
  border-radius: 20px 20px 0 0;
  background: var(--color-surface);
  box-shadow: 0 -12px 40px rgba(20, 34, 28, 0.22);
  animation: sheet-up 220ms cubic-bezier(0.22, 0.61, 0.36, 1);
}

.sheet-grip {
  width: 38px;
  height: 4px;
  margin: 0 auto 12px;
  border-radius: 2px;
  background: var(--color-line-strong);
}

.sheet-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.sheet-eyebrow {
  margin: 0;
  font-size: 11px;
  letter-spacing: 0.08em;
  color: var(--color-muted);
}

.sheet-title {
  margin: 4px 0 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--color-ink);
}

.sheet-close {
  position: relative;
  flex-shrink: 0;
  width: 30px;
  height: 30px;
  border: none;
  border-radius: 50%;
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
  font-size: 14px;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

/* 30px 的视觉尺寸不变，命中区 44×44 */
.sheet-close::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.amount-row {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin: 18px 0 16px;
}

.amount {
  font-size: 34px;
  font-weight: 650;
  color: var(--color-ink);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.01em;
}

.countdown {
  font-size: 12px;
  color: var(--color-muted-text);
  font-variant-numeric: tabular-nums;
}

.countdown.urgent {
  color: var(--color-danger);
}

.pay-method {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--color-line);
  border-radius: 12px;
  background: var(--color-bg-tint);
}

.method-icon {
  font-size: 18px;
}

.method-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.method-text strong {
  font-size: 13px;
  color: var(--color-ink);
}

.method-text span {
  font-size: 11px;
  color: var(--color-muted-text);
}

.method-check {
  margin-left: auto;
  color: var(--color-brand);
  font-size: 15px;
}

.pay-error {
  margin: 12px 0 0;
  padding: 9px 12px;
  border-radius: 10px;
  background: var(--color-danger-soft);
  color: var(--color-danger);
  font-size: 12px;
  line-height: 1.6;
}

.pay-actions {
  margin-top: 18px;
}

/* 故障分支的小字入口：不抢主操作的注意力，但确实是可点的 */
.sim-link {
  display: block;
  width: 100%;
  margin: 12px 0 0;
  padding: 6px 0;
  border: none;
  background: transparent;
  color: var(--color-muted-text);
  font-family: var(--font-body);
  font-size: 11px;
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}

.pay-btn {
  width: 100%;
  border: none;
  border-radius: 12px;
  font-family: var(--font-body);
  font-size: 15px;
  cursor: pointer;
  transition: opacity 160ms ease-out;
}

.pay-btn.primary {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  height: 48px;
  background: var(--color-brand);
  color: #fff;
  font-weight: 600;
}

.pay-btn.primary:disabled {
  background: var(--color-line-strong);
  color: var(--color-muted);
  cursor: not-allowed;
}

.pay-btn.ghost {
  margin-top:8px;
  height: 40px;
  border: 1px solid var(--color-line-strong);
  background: transparent;
  color: var(--color-ink-soft);
  font-size: 13px;
}

.pay-btn.ghost:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.spinner {
  width: 14px;
  height: 14px;
  border: 2px solid rgba(255, 255, 255, 0.4);
  border-top-color: #fff;
  border-radius: 50%;
  animation: spin 0.7s linear infinite;
}

.pay-success {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 26px 0 34px;
  animation: fade-in 200ms ease-out;
}

.success-mark {
  display: grid;
  place-items: center;
  width: 54px;
  height: 54px;
  border-radius: 50%;
  background: var(--color-brand);
  color: #fff;
}

.pay-success strong {
  margin-top: 4px;
  font-size: 17px;
  color: var(--color-ink);
}

.pay-success p {
  margin: 0;
  font-size: 12px;
  color: var(--color-muted);
}

@keyframes sheet-up {
  from { transform: translateY(100%); }
  to { transform: translateY(0); }
}

@keyframes fade-in {
  from { opacity: 0; }
  to { opacity: 1; }
}

@keyframes spin {
  to { transform: rotate(360deg); }
}
</style>