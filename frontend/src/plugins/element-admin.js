/**
 * Element Plus 的**管理端专用**组件与图标，延后到进入 /admin 时才注册。
 *
 * <p><b>为什么要拆这一个文件：</b>按需引入之后首屏 index chunk 还有 214 kB(gzip)，
 * 卡点很具体 —— {@code ElDatePicker}（含日期/时间面板）与 {@code ElTable} 系两个家族
 * 就占了大部分，而它们**只被管理端用**。它们在 `main.js` 里同步注册，
 * 就等于让每一个打开 H5 对话页的游客先下载一份管理后台的表格组件。
 *
 * <p>做法：把这些组件从 `main.js` 挪到这里，由 {@code AdminLayout} 在 setup 时注册。
 * 管理端本来就是懒加载路由（自己的 chunk），游客路径因此不再为它们付费；
 * 代价只是管理端首次进入时多一点解压/执行时间 —— 那是内部用户，不是被半径外的游客。
 *
 * <p><b>为什么注册放在 AdminLayout 而不是路由守卫里：</b>守卫里拿不到 app 实例
 * （只能通过 router.app，但那属于内部字段）；而 AdminLayout 是**所有** admin 路由的父组件，
 * 它的 setup 一定先于子路由组件渲染 —— 位置最自然，也不会漏。
 *
 * <p><b>顺序仍然要紧：</b>Element Plus 的组件样式必须在 {@code tokens.css} 之前生效，
 * 但这里已经是运行时异步注册，样式由各自 chunk 携带，而 tokens 里的
 * CSS 变量是 `:root` 级覆盖 —— 变量覆盖与「谁先加载」无关，所以不受影响。
 */
import {
  ElAlert,
  ElAside,
  ElBreadcrumb,
  ElBreadcrumbItem,
  ElButton,
  ElCard,
  ElCol,
  ElContainer,
  ElDatePicker,
  ElDescriptions,
  ElDescriptionsItem,
  ElDialog,
  ElEmpty,
  ElForm,
  ElFormItem,
  ElHeader,
  ElInput,
  ElInputNumber,
  ElLoading,
  ElMain,
  ElMenu,
  ElMenuItem,
  ElOption,
  ElPagination,
  ElProgress,
  ElRow,
  ElSelect,
  ElTabPane,
  ElTable,
  ElTableColumn,
  ElTabs,
  ElTag,
  ElUpload,
} from 'element-plus'

import 'element-plus/es/components/alert/style/css'
import 'element-plus/es/components/aside/style/css'
import 'element-plus/es/components/breadcrumb/style/css'
import 'element-plus/es/components/breadcrumb-item/style/css'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/card/style/css'
import 'element-plus/es/components/col/style/css'
import 'element-plus/es/components/container/style/css'
import 'element-plus/es/components/date-picker/style/css'
import 'element-plus/es/components/descriptions/style/css'
import 'element-plus/es/components/descriptions-item/style/css'
import 'element-plus/es/components/dialog/style/css'
import 'element-plus/es/components/empty/style/css'
import 'element-plus/es/components/form/style/css'
import 'element-plus/es/components/form-item/style/css'
import 'element-plus/es/components/header/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/input-number/style/css'
import 'element-plus/es/components/loading/style/css'
import 'element-plus/es/components/main/style/css'
import 'element-plus/es/components/menu/style/css'
import 'element-plus/es/components/menu-item/style/css'
import 'element-plus/es/components/option/style/css'
import 'element-plus/es/components/pagination/style/css'
import 'element-plus/es/components/progress/style/css'
import 'element-plus/es/components/row/style/css'
import 'element-plus/es/components/select/style/css'
import 'element-plus/es/components/tab-pane/style/css'
import 'element-plus/es/components/table/style/css'
import 'element-plus/es/components/table-column/style/css'
import 'element-plus/es/components/tabs/style/css'
import 'element-plus/es/components/tag/style/css'
import 'element-plus/es/components/upload/style/css'

// 管理端图标（游客路径只用到 User 一个，留在 main.js）
import {
  ArrowDown,
  Calendar,
  ChatDotRound,
  ChatLineRound,
  ChatLineSquare,
  Check,
  CircleCheckFilled,
  CircleCloseFilled,
  Clock,
  Collection,
  Comment,
  DataAnalysis,
  DataLine,
  Delete,
  Document,
  Edit,
  Expand,
  Fold,
  FolderOpened,
  MagicStick,
  Money,
  Monitor,
  Promotion,
  Refresh,
  RefreshRight,
  Search,
  Setting,
  ShoppingCart,
  Tickets,
  Timer,
  TrendCharts,
  Trophy,
  Upload,
  UploadFilled,
  UserFilled,
  VideoPlay,
  WarningFilled,
} from '@element-plus/icons-vue'

const COMPONENTS = [
  ElAlert, ElAside, ElBreadcrumb, ElBreadcrumbItem, ElButton, ElCard, ElCol, ElContainer,
  ElDatePicker, ElDescriptions, ElDescriptionsItem, ElDialog, ElEmpty, ElForm, ElFormItem,
  ElHeader, ElInput, ElInputNumber, ElMain, ElMenu, ElMenuItem, ElOption, ElPagination,
  ElProgress, ElRow, ElSelect, ElTabPane, ElTable, ElTableColumn, ElTabs, ElTag, ElUpload,
]

const ICONS = {
  ArrowDown, Calendar, ChatDotRound, ChatLineRound, ChatLineSquare, Check, CircleCheckFilled,
  CircleCloseFilled, Clock, Collection, Comment, DataAnalysis, DataLine, Delete, Document, Edit,
  Expand, Fold, FolderOpened, MagicStick, Money, Monitor, Promotion, Refresh, RefreshRight, Search,
  Setting, ShoppingCart, Tickets, Timer, TrendCharts, Trophy, Upload, UploadFilled, UserFilled,
  VideoPlay, WarningFilled,
}

let registered = false

/** 幂等：管理端来回切换路由时会被多次调用，重复注册只会覆盖同名组件（无害），但没必要 */
export function registerAdminElement(app) {
  if (registered || !app) return
  registered = true
  for (const component of COMPONENTS) {
    app.component(component.name, component)
  }
  for (const [name, icon] of Object.entries(ICONS)) {
    app.component(name, icon)
  }
  // v-loading 只在管理端用（表格/图表加载态），跟着一起延后
  app.directive('loading', ElLoading.directive)
}