<script setup>
import { Tickets, CollectionTag, Service, Clock } from '@element-plus/icons-vue'
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { goTo } from '@/utils/nav'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useUserStore } from '@/stores/user'
import { useOrdersStore } from '@/stores/orders'
import { getPreferences, deletePreference } from '@/api/memory'

/**
 * 「我的」页。
 *
 * 这一页的存在理由只有一个：给登录/注册一个固定的家。
 * 之前为了「打开即问」把登录入口整个摘掉了，结果是游客能下单、能聊天，
 * 但订单和记忆都挂在一个浏览器本地凭证上 —— 换设备、清缓存就全丢，
 * 对一个要记行程的产品来说这是硬伤。
 *
 * 2026-12-10：把「导游记住的偏好」从死路改成真列表。
 * 原来点它只会弹登录面板，登录成功后什么都不显示 ——
 * 跨会话记忆是这个产品最有说服力的能力，看不见就等于不存在。
 */
const router = useRouter()
const userStore = useUserStore()
const ordersStore = useOrdersStore()

const loggedIn = computed(() => userStore.isLoggedIn())
const displayName = computed(() => userStore.displayName())
const avatarChar = computed(() => {
  const name = displayName.value || '游'
  return name.slice(0, 1).toUpperCase()
})
const roleText = computed(() => (userStore.isAdmin() ? '管理员' : '游客'))

const stats = computed(() => [
  { label: '门票订单', value: ordersStore.tickets.length },
  { label: '待支付', value: ordersStore.unpaidCount, warn: ordersStore.unpaidCount > 0 },
  { label: '餐厅预约', value: ordersStore.reservations.length },
  // 2026-12-11：园内通票与门票分开数，因为它们的「待办」不是一回事
  // （门票是等入园，通票是还没核销）；放在这里也是「三处显示一致」的一环：
  // 这个数字和订单页的分组数量来自同一个 store，不会对不上。
  { label: '园内通票', value: ordersStore.passes.length },
  { label: '服务单', value: ordersStore.support.length },
])

/* ── 偏好列表 ── */
const prefsOpen = ref(false)
const prefs = ref([])
const prefsLoading = ref(false)

async function loadPrefs() {
  if (!loggedIn.value) {
    prefs.value = []
    return
  }
  prefsLoading.value = true
  try {
    const data = await getPreferences()
    prefs.value = Array.isArray(data) ? data : (data?.preferences || [])
  } catch {
    prefs.value = []
  } finally {
    prefsLoading.value = false
  }
}

async function togglePrefs() {
  if (!loggedIn.value) {
    userStore.requireLogin('登录后导游会记住你的口味与偏好', async () => {
      prefsOpen.value = true
      await loadPrefs()
    })
    return
  }
  prefsOpen.value = !prefsOpen.value
  if (prefsOpen.value) await loadPrefs()
}

async function removePref(item) {
  try {
    await deletePreference(item.id)
    prefs.value = prefs.value.filter((p) => p.id !== item.id)
    ElMessage.success('已忘记这条偏好')
  } catch {
    ElMessage.error('没删掉，请稍后再试')
  }
}

/* ── 服务单（投诉 / 失物，方案 §6.4）──
 * 游客提交后要能在这里查到单号和承诺回复时间 —— 只有对话里一张卡片，
 * 关掉页面就再也找不到「我投诉的那单号是多少」，等于没有受理。 */
const supportOpen = ref(false)

function toggleSupport() {
  if (!loggedIn.value) {
    userStore.requireLogin('登录后查看你的服务单', async () => {
      supportOpen.value = true
      await ordersStore.load()
    })
    return
  }
  supportOpen.value = !supportOpen.value
}

watch(loggedIn, (v) => {
  if (v) loadPrefs()
  else {
    prefs.value = []
    prefsOpen.value = false
  }
})

onMounted(() => {
  if (loggedIn.value) {
    loadPrefs()
    // 「我的」页的数字必须和订单页一致：三处（对话卡片 / 订单页 / 我的）共用同一个 store，
    // 谁先打开谁负责把数据拉下来，其余各页读同一份（方案 §8.3 #3）。
    ordersStore.load()
  }
})

function openAuth() {
  userStore.requireLogin('登录后行程和偏好跟着你走')
}

async function goOrders() {
  if (!loggedIn.value) {
    userStore.requireLogin('登录后才能查看自己的订单', () => goTo(router, '/orders'))
    return
  }
  goTo(router, '/orders')
}

async function handleLogout() {
  try {
    await ElMessageBox.confirm(
      '退出后会回到游客身份，将清空本页行程草稿，临时体验身份无法找回。',
      '退出登录？',
      { confirmButtonText: '退出', cancelButtonText: '再想想', type: 'warning' }
    )
  } catch {
    return
  }
  userStore.logout()
  ElMessage.success('已退出登录')
}
</script>

<template>
  <div class="page">
    <header class="page-head">
      <div>
        <p class="eyebrow">灵山胜境 · 我的行程</p>
        <h1 class="title">我的</h1>
      </div>
    </header>

    <div class="page-scroll">
      <!-- 身份卡 -->
      <section class="profile" :class="{ guest: !loggedIn }">
        <div class="avatar" aria-hidden="true">{{ avatarChar }}</div>
        <div class="profile-text">
          <template v-if="loggedIn">
            <strong class="name">{{ displayName }}</strong>
            <p class="meta">@{{ userStore.user?.username }} · {{ roleText }}</p>
          </template>
          <template v-else>
            <strong class="name">未登录</strong>
            <p class="meta">当前是浏览器本地游客身份，换设备就找不回来了</p>
          </template>
        </div>
      </section>

      <button v-if="!loggedIn" class="btn primary wide" type="button" @click="openAuth">
        登录 / 注册
      </button>
      <p v-if="!loggedIn" class="guest-note">
        可一键体验模拟预订，也可注册账号保存订单和偏好。
      </p>

      <!-- 数据 -->
      <section class="stats">
        <button v-for="s in stats" :key="s.label" class="stat" type="button" @click="goOrders">
          <strong :class="{ warn: s.warn }">{{ s.value }}</strong>
          <span>{{ s.label }}</span>
        </button>
      </section>

      <!-- 菜单 -->
      <section class="menu">
        <button class="menu-item" type="button" @click="goOrders">
          <span class="menu-label">
            <span class="menu-icon" aria-hidden="true"><Tickets/></span>
            我的订单
          </span>
          <span class="chev" aria-hidden="true">›</span>
        </button>

        <button class="menu-item" type="button" @click="togglePrefs">
          <span class="menu-label">
            <span class="menu-icon" aria-hidden="true"><CollectionTag/></span>
            导游记住的偏好
          </span>
          <span class="menu-hint">
            {{ loggedIn ? (prefs.length ? `${prefs.length} 条` : (prefsOpen ? '展开' : '查看')) : '登录后可用' }}
          </span>
        </button>

        <!-- 偏好列表：能看见，能删掉。看不删 == 不可控，游客不会相信「它记得你」 -->
        <div v-if="prefsOpen && loggedIn" class="pref-box">
          <p v-if="prefsLoading" class="pref-empty">正在读取…</p>
          <p v-else-if="!prefs.length" class="pref-empty">
            还没有记住什么。跟导游说「我带小孩来」「我对历史典故感兴趣」就会记下来。
          </p>
          <ul v-else class="pref-list">
            <li v-for="p in prefs" :key="p.id" class="pref-item">
              <span class="pref-text">{{ p.fact }}</span>
              <button class="pref-del" type="button" aria-label="忘记这条" @click="removePref(p)">忘记</button>
            </li>
          </ul>
        </div>

        <!-- 服务单：投诉与失物（方案 §6.4）。单号是游客唯一的追问凭据，
             放进「我的」比留在对话流里可靠 —— 对话会被新消息顶走，这里不会。 -->
        <button class="menu-item" type="button" @click="toggleSupport">
          <span class="menu-label">
            <span class="menu-icon" aria-hidden="true"><Service/></span>
            我的服务单
          </span>
          <span class="menu-hint">
            {{ loggedIn ? (ordersStore.support.length ? `${ordersStore.support.length} 条` : (supportOpen ? '暂无' : '查看')) : '登录后可用' }}
          </span>
        </button>

        <div v-if="supportOpen && loggedIn" class="pref-box">
          <p v-if="!ordersStore.support.length" class="pref-empty">
            还没有投诉或失物登记。遇到排队太久、服务问题、东西丢了，直接跟导游说，我帮你登记。
          </p>
          <ul v-else class="pref-list">
            <li v-for="t in ordersStore.support" :key="t.ticketId" class="pref-item">
              <span class="pref-text">
                {{ t.typeLabel }}｜{{ t.title }}
                <em class="pref-sub">{{ t.ticketId }} · {{ t.statusLabel }}<template v-if="t.dueAt"> · 承诺 {{ String(t.dueAt).slice(5, 16) }} 前回复</template></em>
              </span>
            </li>
          </ul>
        </div>

        <button class="menu-item" type="button" @click="goTo(router, '/spot')">
          <span class="menu-label">
            <span class="menu-icon" aria-hidden="true"><Clock/></span>
            景区开放与演出时间
          </span>
          <span class="chev" aria-hidden="true">›</span>
        </button>
      </section>

      <details class="menu about">
        <summary>关于灵山随行</summary>
        <p>灵山胜境导览演示项目。可查询资料、规划行程，或在回答中展开执行详情。预订、支付与识景为模拟服务，场次以景区当天公告为准。</p>
        <p>体验身份最长有效 24 小时，退出后无法找回，请勿提交真实个人信息。</p>
      </details>
      <section v-if="loggedIn" class="menu">
        <button class="menu-item danger" type="button" @click="handleLogout">
          <span class="menu-label">退出登录</span>
        </button>
      </section>
    </div>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--color-bg);
}

.page-head {
  flex-shrink: 0;
  padding: calc(10px + env(safe-area-inset-top)) 16px 10px;
  border-bottom: 1px solid var(--color-line);
  background: var(--color-surface);
}

.eyebrow {
  margin: 0;
  font-size: 10px;
  letter-spacing: 0.08em;
  color: var(--color-muted-text);
}

.title {
  margin: 2px 0 0;
  font-size: 19px;
  font-weight: 600;
  color: var(--color-ink);
}

.page-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 14px 24px;
}

.profile {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 18px 16px;
  border: 1px solid var(--color-line);
  border-radius: 16px;
  background: linear-gradient(135deg, #F3F8F4, var(--color-surface));
}

.avatar {
  display: grid;
  place-items: center;
  width: 52px;
  height: 52px;
  border-radius: 50%;
  background: var(--color-brand);
  color: #fff;
  font-size: 20px;
  font-weight: 600;
  flex-shrink: 0;
}

.profile.guest .avatar {
  background: var(--color-bg-tint);
  color: var(--color-muted);
}

.profile-text {
  min-width: 0;
}

.name {
  display: block;
  font-size: 17px;
  color: var(--color-ink);
}

.meta {
  margin: 4px 0 0;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--color-muted-text);
}

.btn {
  border: 1px solid transparent;
  border-radius: 12px;
  font-family: var(--font-body);
  cursor: pointer;
  transition: all 160ms ease-out;
}

.btn.primary {
  background: var(--color-brand);
  color: #fff;
  font-size: 15px;
}

.btn.primary:hover { background: var(--color-brand-hover); }

.btn.primary.wide {
  width: 100%;
  height: 46px;
  margin-top: 14px;
}

.guest-note {
  margin: 12px 2px 0;
  font-size: 11.5px;
  line-height: 1.75;
  color: var(--color-muted-text);
}

.stats {
  display: grid;
  /* 5 项一排：480px 宽下每格约 86px，4 个字（门票订单/园内通票）在 11px 字号下正好放得下 */
  grid-template-columns: repeat(5, 1fr);
  gap: 8px;
  margin-top: 18px;
}

.stat {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  padding: 12px 2px;
  border: 1px solid var(--color-line);
  border-radius: 12px;
  background: var(--color-surface);
  font-family: var(--font-body);
  cursor: pointer;
}

.stat strong {
  font-size: 19px;
  color: var(--color-ink);
  font-variant-numeric: tabular-nums;
}

.stat strong.warn { color: var(--color-accent); }

.stat span {
  font-size: 11px;
  color: var(--color-muted-text);
}

.menu {
  margin-top: 16px;
  border: 1px solid var(--color-line);
  border-radius: 14px;
  background: var(--color-surface);
  overflow: hidden;
}

.menu-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  width: 100%;
  padding: 14px 15px;
  border: none;
  border-bottom: 1px solid var(--color-line);
  background: transparent;
  font-family: var(--font-body);
  font-size: 14px;
  color: var(--color-ink);
  text-align: left;
  cursor: pointer;
}

.menu-item:last-child { border-bottom: none; }

.menu-item.danger { color: var(--color-danger); }

.menu-label {
  display: flex;
  align-items: center;
  gap: 9px;
}

.menu-icon { display:flex;width:19px;color:var(--color-brand) }

.menu-hint,
.chev {
  font-size: 12px;
  color: var(--color-muted-text);
}

.chev { font-size: 18px; line-height: 1; }

/* ── 偏好列表 ── */
.pref-box {
  padding: 12px 15px 14px;
  border-bottom: 1px solid var(--color-line);
  background: #FCFDFC;
}

.pref-empty {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--color-muted-text);
}

.pref-list {
  margin: 0;
  padding: 0;
  list-style: none;
}

.pref-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
  border-bottom: 1px dashed var(--color-line);
  font-size: 13px;
  color: var(--color-ink-soft);
}

.pref-item:last-child { border-bottom: none; }

.pref-text { flex: 1; }

/* 服务单的副行：单号 / 状态 / 承诺时限。字号再小一档，主次才分得开 */
.pref-sub {
  display: block;
  margin-top: 3px;
  font-size: 10.5px;
  font-style: normal;
  color: var(--color-muted-text);
}

.pref-del {
  position: relative;
  flex-shrink: 0;
  padding: 3px 10px;
  border: 1px solid var(--color-line-strong);
  border-radius: var(--radius-full);
  background: transparent;
  color: var(--color-muted-text);
  font-family: var(--font-body);
  font-size: 11px;
  cursor: pointer;
}

/* 视觉尺寸不变，命中区 44×44 */
.pref-del::after {
  content: '';
  position: absolute;
  inset: 50% auto auto 50%;
  width: 44px;
  height: 44px;
  transform: translate(-50%, -50%);
}

.pref-del:active {
  color: var(--color-danger);
  border-color: var(--color-danger);
}
.about {padding:16px;font-size:14px;line-height:1.7}
.about p {color:var(--color-muted-text)}
</style>