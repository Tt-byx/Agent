/**
 * 站内跳转的唯一入口（2026-12-11）。
 *
 * <p><b>要解决的问题：</b>底部四个 Tab 原来用 `router.push` 切换，每点一次就往
 * 浏览器历史里压一条记录。游客在「导游 / 订单 / 景区 / 我的」之间来回点几遍之后，
 * 历史栈里已经堆了一长串 —— 这时按系统返回键（或微信左上角的返回），
 * 要一路把它们走完才退得出去，看起来就像「返回键失灵了」。
 *
 * <p><b>为什么 Tab 用 replace：</b>四个 Tab 是**平级**的，不是「进入下一层」。
 * 平级切换不该在历史里留下走过的路（美团、大众点评的 H5 都是一个返回就离开页面）。
 * replace 之后无论点过多少次，历史里始终只有一条，一次返回就回到微信里的原页面。
 *
 * <p><b>为什么保留 push 作为默认：</b>真正有层级的跳转（比如 /chat → /login、
 * 管理端的列表 → 详情）返回时应该回到上一页，而不是退出站点。所以这里按
 * 「目标是不是 Tab」分流，而不是一刀切全改成 replace。
 */

/** 移动端四个平级 Tab（与 MobileLayout 的 tabs 保持一致） */
const TAB_PATHS = new Set(['/chat', '/orders', '/spot', '/mine'])

export function isTabPath(path) {
  return TAB_PATHS.has(String(path || '').split('?')[0])
}

/**
 * 跳转：目标是 Tab 用 replace（不新增历史），否则 push（保留层级）。
 *
 * @param {import('vue-router').Router} router vue-router 实例（组件里传 `router` 或 `$router`）
 * @param {string} path 目标路径
 */
export function goTo(router, path) {
  if (!router || !path) return
  return isTabPath(path) ? router.replace(path) : router.push(path)
}