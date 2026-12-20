<script setup>
import { startTrial } from '@/api/auth'
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { useOrdersStore } from '@/stores/orders'

/**
 * 登录 / 注册弹层。
 *
 * 为什么不做成一个独立路由页：
 *   下单、支付、看订单都可能在中途被拦下来。跳页再跳回来会丢掉当时的上下文
 *   （正在看的卡片、正在等的回答）。做成底部弹层，登录完原地继续，用户不用重来。
 *
 * 这个弹层挂在 MobileLayout 上，全局只有一份 —— 否则不同页面各弹一个，
 * 会出现「登录成功了但另一个页面的状态没变」。
 */
const userStore = useUserStore()
const ordersStore = useOrdersStore()

const mode = ref('login')
const loading = ref(false)
const error = ref('')
const form = ref({ username: '', password: '', nickname: '' })

const title = computed(() => (mode.value === 'login' ? '登录' : '注册'))
const submitText = computed(() => {
  if (loading.value) return '处理中…'
  return mode.value === 'login' ? '登录' : '注册并登录'
})

watch(
  () => userStore.authSheetOpen,
  (open) => {
    if (open) {
      error.value = ''
      form.value = { username: '', password: '', nickname: '' }
    }
  }
)

function switchMode(next) {
  if (mode.value === next) return
  mode.value = next
  error.value = ''
}

function validate() {
  if (!form.value.username.trim()) return '请填写用户名'
  if (form.value.password.length < 6) return '密码至少 6 位'
  return ''
}

async function demoLogin() {
  if (loading.value) return
  loading.value = true
  error.value = ''
  try {
    userStore.setAuth(await startTrial())
    finishLogin()
  } catch (e) {
    error.value = e?.message || '登录失败，请稍后再试'
  } finally {
    loading.value = false
  }
}

/** 登录成功后的统一收尾：刷订单、关弹层、续上被拦下的动作 */
function finishLogin() {
  ordersStore.load()
  const pending = userStore.consumePending()
  userStore.closeAuthSheet()
  if (pending) {
    setTimeout(() => pending(), 220)
  }
}

async function submit() {
  const problem = validate()
  if (problem) {
    error.value = problem
    return
  }
  loading.value = true
  error.value = ''
  try {
    if (mode.value === 'login') {
      await userStore.loginUser(form.value.username.trim(), form.value.password)
      ElMessage.success('登录成功')
    } else {
      const nickname = form.value.nickname.trim() || form.value.username.trim()
      await userStore.registerUser(form.value.username.trim(), form.value.password, nickname)
      ElMessage.success('注册成功，已自动登录')
    }
    finishLogin()
  } catch (e) {
    error.value = e?.message || '操作失败，请稍后重试'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div v-if="userStore.authSheetOpen" class="auth-layer">
    <div class="auth-backdrop" @click="userStore.closeAuthSheet()"></div>

    <section class="auth-sheet" role="dialog" aria-modal="true" aria-label="登录或注册">
      <div class="sheet-grip" aria-hidden="true"></div>

      <header class="sheet-head">
        <div>
          <p class="eyebrow">{{ userStore.authReason || '账号' }}</p>
          <h2 class="sheet-title">{{ title }}</h2>
        </div>
        <button class="sheet-close" type="button" aria-label="关闭"
                @click="userStore.closeAuthSheet()">✕</button>
      </header>

      <div class="segmented" role="tablist">
        <button class="seg" :class="{ active: mode === 'login' }" type="button"
                role="tab" :aria-selected="mode === 'login'"
                @click="switchMode('login')">登录</button>
        <button class="seg" :class="{ active: mode === 'register' }" type="button"
                role="tab" :aria-selected="mode === 'register'"
                @click="switchMode('register')">注册</button>
      </div>

      <form class="form" @submit.prevent="submit">
        <label class="field">
          <input v-model="form.username" type="text" placeholder="用户名"
                 autocomplete="username" @keyup.enter="submit" />
        </label>
        <label class="field">
          <input v-model="form.password" type="password" placeholder="密码（至少 6 位）"
                 autocomplete="current-password" @keyup.enter="submit" />
        </label>
        <label v-if="mode === 'register'" class="field">
          <input v-model="form.nickname" type="text" placeholder="昵称（可选）"
                 @keyup.enter="submit" />
        </label>

        <p v-if="error" class="err">{{ error }}</p>

        <button class="submit" type="submit" :disabled="loading">{{ submitText }}</button>
      </form>

      <button class="demo-login" type="button" :disabled="loading" @click="demoLogin">
        一键体验 · 免注册
      </button>

      <p class="note">
        体验身份最长有效 24 小时，退出后无法找回。预订和支付仅供演示，请勿填写真实个人信息。
      </p>
      <button class="guest-link" type="button" @click="userStore.closeAuthSheet()">
        先以游客身份继续看看
      </button>
    </section>
  </div>
</template>

<style scoped>
/* 贴住外壳的可视区域（见 MobileLayout 的 --app-h）：
   登录面板里有输入框，键盘弹起时面板必须整体落在键盘上方 */
.auth-layer {
  position: fixed;
  top: var(--app-top, 0px);
  left: 0;
  right: 0;
  height: var(--app-h, 100dvh);
  z-index: 70;
  display: flex;
  align-items: flex-end;
  justify-content: center;
}

.auth-backdrop {
  position: absolute;
  inset: 0;
  background: rgba(20, 34, 28, 0.42);
  animation: fade-in 160ms ease-out;
}

.auth-sheet {
  position: relative;
  width: 100%;
  max-width: 480px;
  padding: 10px 20px calc(18px + env(safe-area-inset-bottom));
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

.eyebrow {
  margin: 0;
  font-size: 11px;
  letter-spacing: 0.06em;
  color: var(--color-accent);
}

.sheet-title {
  margin: 4px 0 0;
  font-family: var(--font-display);
  font-size: 22px;
  font-weight: 600;
  color: var(--color-ink);
}

.sheet-close {
  flex-shrink: 0;
  width: 30px;
  height: 30px;
  border: none;
  border-radius: 50%;
  background: var(--color-bg-tint);
  color: var(--color-muted-text);
  font-size: 14px;
  cursor: pointer;
}

.segmented {
  display: flex;
  gap: 4px;
  margin: 16px 0 14px;
  padding: 4px;
  border-radius: 999px;
  background: var(--color-bg-tint);
}

.seg {
  flex: 1;
  height: 34px;
  border: none;
  border-radius: 999px;
  background: transparent;
  color: var(--color-muted-text);
  font-family: var(--font-body);
  font-size: 13px;
  cursor: pointer;
  transition: all 180ms ease-out;
}

.seg.active {
  background: var(--color-surface);
  color: var(--color-brand);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(20, 34, 28, 0.12);
}

.form {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.field {
  display: flex;
  align-items: center;
  height: 46px;
  padding: 0 14px;
  border: 1px solid transparent;
  border-radius: 12px;
  background: var(--color-bg-tint);
  transition: border-color 160ms ease-out, background 160ms ease-out;
}

.field:focus-within {
  border-color: var(--color-brand);
  background: var(--color-surface);
}

.field input {
  width: 100%;
  height: 100%;
  border: none;
  background: transparent;
  font-family: var(--font-body);
  font-size: 16px;
  color: var(--color-ink);
  outline: none;
}

.field input::placeholder {
  color: var(--color-muted-text);
}

.err {
  margin: 2px 0 0;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--color-danger-soft);
  color: var(--color-danger);
  font-size: 12px;
}

.submit {
  height: 46px;
  margin-top: 6px;
  border: none;
  border-radius: 12px;
  background: var(--color-brand);
  color: #fff;
  font-family: var(--font-body);
  font-size: 15px;
  letter-spacing: 0.04em;
  cursor: pointer;
}

.submit:disabled {
  background: var(--color-line-strong);
  color: var(--color-muted-text);
  cursor: not-allowed;
}

/* 演示账号：虚线框，视觉上明确是「临时入口」，不和真正的登录按钮抢 */
.demo-login {
  width: 100%;
  height: 42px;
  margin-top: 10px;
  border: 1px dashed var(--color-line-strong);
  border-radius: 12px;
  background: var(--color-bg-tint);
  color: var(--color-ink-soft);
  font-family: var(--font-body);
  font-size: 13px;
  cursor: pointer;
}

.demo-login:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.note {
  margin: 14px 0 0;
  font-size: 11.5px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

.guest-link {
  display: block;
  width: 100%;
  margin: 10px 0 0;
  padding: 6px 0;
  border: none;
  background: none;
  font-family: var(--font-body);
  font-size: 12px;
  color: var(--color-muted-text);
  text-decoration: underline;
  text-underline-offset: 3px;
  cursor: pointer;
}

@keyframes sheet-up {
  from { transform: translateY(100%); }
  to { transform: translateY(0); }
}

@keyframes fade-in {
  from { opacity: 0; }
  to { opacity: 1; }
}
</style>