<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { serverNow } from '@/utils/serverTime'

/**
 * 历史会话抽屉（H5 侧边栏）。
 *
 * <p><b>为什么是自绘抽屉，不用 el-drawer：</b> Element Plus 在游客端是**按需注册**的
 * （见 main.js），只注册了头像/图标两个组件。用未注册的组件会在控制台报
 * `Failed to resolve component`，整块不渲染 —— 那比没有这个功能更糟。
 * 这里用一个普通 div + transform 做滑入，视觉上和原生抽屉没有区别。
 *
 * <p><b>为什么列表数据由父级传进来：</b> 这个组件只负责「长什么样、点了哪个」，
 * 拉取时机（首次打开、回答结束、登录成功）属于页面的事，放在 ChatView 里更清楚。
 *
 * <p><b>关于卡片：</b> 历史接口只存了对话文字，订单/一码通/导航图这些卡片没有落库。
 * 抽屉里明确写出来，游客不会以为是丢了，而不是假装历史里有。
 */
const props = defineProps({
  open: { type: Boolean, default: false },
  items: { type: Array, default: () => [] },
  loading: { type: Boolean, default: false },
  needLogin: { type: Boolean, default: false },
  currentSessionId: { type: String, default: '' },
})

const emit = defineEmits(['close', 'select', 'new-chat', 'login', 'delete'])

/**
 * 删除确认就地展开（2026-12-11）。
 *
 * <p><b>为什么不用二次弹层确认：</b>抽屉本身已经是一个浮层，再叠一个对话框，
 * 手机上会出现「浮层上的浮层」，误点遮罩就退成了两层全关。行内直接把这一行
 * 换成「删除这条对话？ 取消 / 删除」，范围更明确，也更容易反悔。
 *
 * <p><b>为什么用 id 而不是整条数据：</b>确认框只需要知道「是哪一行」，
 * 列表刷新后 id 不变，整条对象会被换掉。
 */
const confirmId = ref(null)

/** 抽屉关掉就把确认态清掉：下次打开是一张干净的列表 */
watch(
  () => props.open,
  (open) => { if (!open) confirmId.value = null }
)

function askDelete(item) {
  confirmId.value = item?.id ?? null
}

function cancelDelete() {
  confirmId.value = null
}

function doDelete(item) {
  confirmId.value = null
  emit('delete', item)
}

/** 打开时锁背景滚动；关闭时还原**打开前**的值，不和支付面板互相踩 */
let overflowBackup = ''

watch(
  () => props.open,
  (open) => {
    if (open) {
      overflowBackup = document.body.style.overflow
      document.body.style.overflow = 'hidden'
      document.addEventListener('keydown', onKeydown)
    } else {
      document.body.style.overflow = overflowBackup || ''
      document.removeEventListener('keydown', onKeydown)
    }
  }
)

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onKeydown)
  if (props.open) document.body.style.overflow = overflowBackup || ''
})

function onKeydown(event) {
  if (event.key === 'Escape') {
    event.stopPropagation()
    emit('close')
  }
}

/**
 * 相对时间：刚刚 / N 分钟前 / 今天 16:20 / 昨天 16:20 / 12月11日。
 *
 * <p>「现在」用 serverNow() 而不是 Date.now()：模拟机与手机时钟都可能不准，
 * 而会话的 updatedAt 是服务端时间 —— 拿本机时间减它，会把「3 分钟前」显示成
 * 「8 小时前」甚至「明天」。serverTime 没校准成功时会自动退回本机时钟。
 */
function parseTime(raw) {
  if (!raw) return NaN
  const parsed = new Date(String(raw).replace(' ', 'T')).getTime()
  return Number.isFinite(parsed) ? parsed : NaN
}

function pad2(n) {
  return String(n).padStart(2, '0')
}

function clockOf(date) {
  return `${pad2(date.getHours())}:${pad2(date.getMinutes())}`
}

function isSameDay(a, b) {
  return a.getFullYear() === b.getFullYear()
    && a.getMonth() === b.getMonth()
    && a.getDate() === b.getDate()
}

function relativeTime(raw) {
  const ms = parseTime(raw)
  if (!Number.isFinite(ms)) return ''
  const nowMs = serverNow()
  const diff = nowMs - ms
  if (diff < 60 * 1000) return '刚刚'
  if (diff < 60 * 60 * 1000) return `${Math.max(1, Math.floor(diff / 60000))} 分钟前`

  const then = new Date(ms)
  const now = new Date(nowMs)
  if (isSameDay(then, now)) return `今天 ${clockOf(then)}`

  const yesterday = new Date(nowMs)
  yesterday.setDate(yesterday.getDate() - 1)
  if (isSameDay(then, yesterday)) return `昨天 ${clockOf(then)}`

  if (then.getFullYear() === now.getFullYear()) {
    return `${then.getMonth() + 1}月${then.getDate()}日`
  }
  return `${then.getFullYear()}年${then.getMonth() + 1}月${then.getDate()}日`
}

const titleOf = (item) => (item?.title || '').trim() || '没起标题的对话'

const metaOf = (item) => {
  const time = relativeTime(item?.updatedAt)
  const count = Number(item?.messageCount) || 0
  return count > 0 ? `${time} · ${count} 条` : time
}

const isActive = (item) => !!props.currentSessionId && item?.sessionId === props.currentSessionId

/** 空态文案：游客给登录引导，登录了但没历史给「问一句就有」 */
const emptyText = computed(() => (props.needLogin
  ? '登录后可以查看历史对话'
  : '还没有历史会话，问一句就会有一条'))
</script>

<template>
  <div class="history-layer" :class="{ open }" :aria-hidden="!open">
    <div class="history-backdrop" @click="emit('close')"></div>

    <aside
      class="history-drawer"
      role="dialog"
      aria-modal="true"
      aria-label="历史会话"
      :aria-hidden="!open"
    >
      <header class="drawer-head">
        <h2 class="drawer-title">历史会话</h2>
        <button class="new-btn" type="button" @click="emit('new-chat')">
          <svg viewBox="0 0 24 24" width="14" height="14" fill="none" aria-hidden="true">
            <path d="M12 5v14M5 12h14" stroke="currentColor" stroke-width="1.8"
                  stroke-linecap="round" />
          </svg>
          新建对话
        </button>
      </header>

      <!-- 卡片没有落库这件事必须直说，不能让游客以为历史回放丢了东西 -->
      <p class="drawer-hint">
        这里只保留对话文字；当时的卡片（订单 / 一码通）去「订单」里看
      </p>

      <div class="drawer-body">
        <div v-if="needLogin" class="drawer-empty">
          <p class="empty-text">{{ emptyText }}</p>
          <button class="drawer-cta" type="button" @click="emit('login')">登录 / 注册</button>
          <p class="empty-sub">登录之后，每问一句都会留在这里</p>
        </div>

        <div v-else-if="loading && !items.length" class="drawer-empty">
          <span class="loading-dot" aria-hidden="true"></span>
          <p class="empty-text">正在取历史对话…</p>
        </div>

        <div v-else-if="!items.length" class="drawer-empty">
          <p class="empty-text">{{ emptyText }}</p>
          <p class="empty-sub">问路、订票、找吃的，说一句就行</p>
        </div>

        <ul v-else class="conv-list">
          <li v-for="item in items" :key="item.id" class="conv-row">
            <!-- 删除确认：就地替换这一行，避免浮层上再叠浮层 -->
            <div v-if="confirmId === item.id" class="conv-confirm">
              <span class="confirm-text">删除这条对话？</span>
              <button class="confirm-btn danger" type="button" @click="doDelete(item)">删除</button>
              <button class="confirm-btn" type="button" @click="cancelDelete">取消</button>
            </div>

            <template v-else>
              <button
                class="conv-item"
                :class="{ active: isActive(item) }"
                type="button"
                @click="emit('select', item)"
              >
                <span class="conv-title">{{ titleOf(item) }}</span>
                <span class="conv-meta">{{ metaOf(item) }}</span>
              </button>

              <!-- 删除入口：视觉 26px、常显但克制（列表行点击是「打开」，
                   删除必须有独立热区，不能指望长按 —— 长按在 H5 里没有可发现性） -->
              <button
                class="conv-del"
                type="button"
                :aria-label="`删除对话：${titleOf(item)}`"
                @click="askDelete(item)"
              >
                <svg viewBox="0 0 24 24" width="14" height="14" fill="none" aria-hidden="true">
                  <path d="M5.5 7.5h13M9.5 7.5V5.6h5v1.9M7 7.5l.8 11a1.5 1.5 0 0 0 1.5 1.4h5.4a1.5 1.5 0 0 0 1.5-1.4l.8-11"
                        stroke="currentColor" stroke-width="1.5" stroke-linecap="round"
                        stroke-linejoin="round" />
                </svg>
              </button>
            </template>
          </li>
        </ul>
      </div>

      <footer class="drawer-foot">
        <span>最近 50 条 · 按最后聊过的时间排</span>
      </footer>
    </aside>
  </div>
</template>

<style scoped>
.history-layer {
  position: fixed;
  top: var(--app-top, 0px);
  left: 0;
  right: 0;
  height: var(--app-h, 100dvh);
  z-index: 55;                 /* 低于支付面板(60)与登录面板(70)，点登录时能盖住抽屉 */
  visibility: hidden;
  pointer-events: none;
}

.history-layer.open {
  visibility: visible;
  pointer-events: auto;
}

.history-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(20, 34, 28, 0.38);
  opacity: 0;
  transition: opacity var(--dur-base, 320ms) ease-out;
}

.history-layer.open .history-backdrop {
  opacity: 1;
}

/* 抽屉本体：宽 min(78vw, 320px)、全高、白底、右侧圆角 + 阴影。
   桌面宽屏上贴着 480px 应用壳的左边缘滑出，而不是贴屏幕最左边 ——
   否则抽屉和内容各在一边，看起来像两个不相干的东西。 */
.history-drawer {
  position: absolute;
  top: 0;
  bottom: 0;
  left: max(0px, calc(50vw - 240px));
  display: flex;
  flex-direction: column;
  width: min(78vw, 320px);
  padding: calc(14px + env(safe-area-inset-top)) 0 calc(10px + env(safe-area-inset-bottom));
  border-radius: 0 18px 18px 0;
  background: var(--color-surface);
  box-shadow: 12px 0 40px rgba(20, 34, 28, 0.16);
  transform: translateX(-102%);
  transition: transform 280ms cubic-bezier(0.22, 0.61, 0.36, 1);
}

.history-layer.open .history-drawer {
  transform: translateX(0);
}

.drawer-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 14px 12px;
}

.drawer-title {
  margin: 0;
  font-family: var(--font-display);
  font-size: 19px;
  font-weight: 600;
  letter-spacing: 0.02em;
  color: var(--color-ink);
}

.new-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 32px;
  margin-left: auto;
  padding: 0 12px;
  border: 1px solid var(--color-line-strong);
  border-radius: var(--radius-full);
  background: var(--color-bg-tint);
  color: var(--color-ink-soft);
  font-family: var(--font-body);
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

.new-btn:active {
  border-color: var(--color-brand);
  color: var(--color-brand);
}

/* 32px 的视觉高度不变，命中区补到 44px（拇指在景区边走路边点） */
.new-btn::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 100%;
  height: 44px;
  min-width: 44px;
  transform: translate(-50%, -50%);
}

.drawer-hint {
  margin: 0 14px 10px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
  font-size: 11.5px;
  line-height: 1.65;
}

.drawer-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 2px 8px 8px;
}

.conv-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

/* 一行 = 主按钮（打开）+ 删除热区，两者互不吞点击 */
.conv-row {
  display: flex;
  align-items: center;
  gap: 2px;
}

.conv-item {
  display: flex;
  flex: 1;
  min-width: 0;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  width: 100%;
  padding: 10px 10px;
  border: none;
  border-radius: 10px;
  background: transparent;
  color: var(--color-ink);
  font-family: var(--font-body);
  text-align: left;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
  transition: background var(--dur-fast, 160ms) ease-out;
}

/* 删除：常显、克制，点中才变红。命中区仍是 44×44。 */
.conv-del {
  position: relative;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  margin-right: 2px;
  padding: 0;
  border: none;
  border-radius: 8px;
  background: transparent;
  color: var(--color-muted-text);
  cursor: pointer;
  opacity: 0.65;
  transition: color 140ms ease-out, opacity 140ms ease-out;
  -webkit-tap-highlight-color: transparent;
}

.conv-del::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.conv-del:active {
  color: var(--color-danger);
  opacity: 1;
}

@media (hover: hover) {
  .conv-del:hover {
    color: var(--color-danger);
    opacity: 1;
  }

  .conv-item:hover:not(.active) {
    background: var(--color-bg-tint);
  }
}

/* 行内确认：整行换成「删除这条对话？ 删除 / 取消」 */
.conv-confirm {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 9px 10px;
  border-radius: 10px;
  background: var(--color-danger-soft, #FBEAE8);
}

.confirm-text {
  flex: 1;
  min-width: 0;
  font-size: 12.5px;
  color: var(--color-danger);
}

.confirm-btn {
  flex-shrink: 0;
  height: 28px;
  padding: 0 12px;
  border: 1px solid var(--color-line-strong);
  border-radius: var(--radius-full);
  background: var(--color-surface);
  color: var(--color-ink-soft);
  font-family: var(--font-body);
  font-size: 12px;
  cursor: pointer;
  -webkit-tap-highlight-color: transparent;
}

.confirm-btn.danger {
  border-color: var(--color-danger);
  background: var(--color-danger);
  color: #fff;
}

.conv-item:active {
  background: var(--color-bg-tint);
}

.conv-item.active {
  background: var(--color-brand-soft);
}

.conv-title {
  max-width: 100%;
  overflow: hidden;
  font-size: 13.5px;
  line-height: 1.5;
  color: inherit;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.conv-item.active .conv-title {
  color: var(--color-brand);
  font-weight: 600;
}

.conv-meta {
  font-size: 11px;
  color: var(--color-muted-text);
  font-variant-numeric: tabular-nums;
}

.drawer-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 34px 14px;
  text-align: center;
}

.empty-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--color-ink-soft);
}

.empty-sub {
  margin: 0;
  font-size: 11.5px;
  color: var(--color-muted-text);
}

.drawer-cta {
  height: 40px;
  padding: 0 26px;
  border: none;
  border-radius: 12px;
  background: var(--color-brand);
  color: #fff;
  font-family: var(--font-body);
  font-size: 13px;
  cursor: pointer;
}

.loading-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--color-brand);
  animation: drawer-pulse 1.1s ease-in-out infinite;
}

@keyframes drawer-pulse {
  0%, 100% { opacity: 0.3; transform: scale(0.85); }
  50% { opacity: 1; transform: scale(1.1); }
}

.drawer-foot {
  flex-shrink: 0;
  padding: 10px 14px 0;
  border-top: 1px solid var(--color-line);
  color: var(--color-muted-text);
  font-size: 10.5px;
}

@media (prefers-reduced-motion: reduce) {
  .history-drawer,
  .history-backdrop {
    transition: none;
  }
}
</style>