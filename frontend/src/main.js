import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { ElAvatar, ElIcon } from 'element-plus'

// 2026-12-11 · Element Plus 从「全量引入」改为「按游客首屏真正需要的组件引入」。
//
// 改动前：`import ElementPlus from 'element-plus'` + `app.use(ElementPlus)` +
//   `import 'element-plus/dist/index.css'` + 全量注册 2000 个图标。
//   首屏 index chunk 1,180 kB(raw) / 373 kB(gzip)，CSS 358 kB / 49 kB(gzip)。
//
// 改动后只剩两件事在这里做：
//   ① 游客 H5 真正用到的两个组件 —— ElAvatar / ElIcon（对话里「导游」头像）；
//   ② ElMessage / ElMessageBox 的样式（这两个是**函数式**调用，
//      业务代码里是 `import { ElMessage } from 'element-plus'`，不需要注册组件，但要引样式）。
//
// 管理端要用的那 30 多个组件（表格、日期选择、上传、弹窗…）在
// `src/plugins/element-admin.js`，由 AdminLayout 进入 /admin 时才注册 ——
// 游客路径不该为管理后台的表格组件付费。
import 'element-plus/es/components/avatar/style/css'
import 'element-plus/es/components/icon/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'

// 图标：游客路径只用到 User（ChatMessage 里的头像图标）
import { User } from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'
// tokens 必须在 element-plus 的样式之后引入，才能覆盖它的主题变量
import './assets/styles/tokens.css'
import './assets/styles/global.css'

const app = createApp(App)

app.component(ElAvatar.name, ElAvatar)
app.component(ElIcon.name, ElIcon)
app.component('User', User)

app.use(createPinia())
app.use(router)
app.mount('#app')