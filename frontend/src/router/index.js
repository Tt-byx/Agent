import { createRouter, createWebHistory } from 'vue-router'

/**
 * 2026-12-09 · 游客端改成移动端单壳（底部四个 Tab）。
 *
 * 结构变化：
 *   - `/` 直接 redirect 到 `/chat`：打开即对话，不再经过首页 hero；
 *   - 对话 / 订单 / 景区 / 我的 四个页面共用 MobileLayout，底部 Tab 承载导航；
 *   - **桌面游客端整体移除**：原来挂在 VisitorLayout 下的 Home 首页已删除，
 *     桌面只保留 `/admin` 管理端；游客端在宽屏上就是限宽 480 居中的移动应用。
 *   - `/login` 保留给管理端（桌面全页登录），游客的登录/注册走 AuthSheet 弹层，
 *     不占用路由，因为弹层能在下单、支付被打断的原地继续，跳页会丢上下文。
 */
const routes = [
  { path: '/', redirect: '/chat' },
  { path: '/map', redirect: {path:'/spot', query:{map:'2-3'}} },
  {
    path: '/',
    component: () => import('@/components/layout/MobileLayout.vue'),
    children: [
      {
        path: 'chat',
        name: 'Chat',
        component: () => import('@/views/visitor/ChatView.vue'),
      },
      {
        path: 'orders',
        name: 'Orders',
        component: () => import('@/views/visitor/OrdersView.vue'),
      },
      {
        path: 'spot',
        name: 'Spot',
        component: () => import('@/views/visitor/SpotView.vue'),
      },
      {
        path: 'mine',
        name: 'Mine',
        component: () => import('@/views/visitor/MineView.vue'),
      },
    ],
  },
  {
    path: '/login',
    name: 'Login',
    component: () => import('@/views/visitor/LoginView.vue'),
  },
  // ========== 管理后台 ==========
  {
    path: '/admin',
    component: () => import('@/components/layout/AdminLayout.vue'),
    redirect: '/admin/dashboard',
    meta: { requiresAdmin: true },
    children: [
      {
        path: 'dashboard',
        name: 'AdminDashboard',
        component: () => import('@/views/admin/DashboardView.vue'),
      },
      {
        path: 'knowledge',
        name: 'AdminKnowledge',
        component: () => import('@/views/admin/KnowledgeView.vue'),
      },
      {
        path: 'conversations',
        name: 'AdminConversations',
        component: () => import('@/views/admin/ConversationsView.vue'),
      },
      {
        path: 'analytics',
        name: 'AdminAnalytics',
        component: () => import('@/views/admin/AnalyticsView.vue'),
      },
      {
        path: 'visitor-profiles',
        name: 'AdminVisitorProfiles',
        component: () => import('@/views/admin/VisitorProfilesView.vue'),
      },
      {
        path: 'system',
        name: 'AdminSystem',
        component: () => import('@/views/admin/SystemConfigView.vue'),
      },
      {
        path: 'ai-assistant',
        name: 'AdminAIAssistant',
        component: () => import('@/views/admin/AdminAIView.vue'),
      },
      {
        path: 'marketing-report',
        name: 'AdminMarketingReport',
        component: () => import('@/views/admin/MarketingReportView.vue'),
      },
      {
        path: 'ops',
        name: 'AdminOps',
        component: () => import('@/views/admin/OpsView.vue'),
      },
      {
        path: 'rag-console',
        name: 'AdminRagConsole',
        component: () => import('@/views/admin/RagConsoleView.vue'),
      },
    ],
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
})

// 路由守卫
router.beforeEach((to, from, next) => {
  const token = localStorage.getItem('token')
  const user = JSON.parse(localStorage.getItem('user') || 'null')

  // 需要管理员权限（检查当前路由及其父级）
  const needsAdmin = to.matched.some(r => r.meta.requiresAdmin)
  if (needsAdmin) {
    if (!token) return next('/login')
    if (user?.role !== 'admin') {
      return next('/') // 非管理员跳回首页
    }
  }

  next()
})

export default router
