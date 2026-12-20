/**
 * 工具名 → 游客看得懂的动作。
 *
 * 为什么不直接把工具名摊给用户：
 *   `previewTicketOrder` 这种内部标识出现在游客界面上，等于把实现细节漏出来了。
 *   而只写「已调用工具」又等于什么都没说 —— 观众看不出 Agent 在干什么，
 *   感知上就是「卡住了」。这张表是「说人话」的翻译层。
 *
 * 依据：Studio Maydit《Show AI Reasoning UX》—— 展示**整理过的摘要**，
 * 而不是原始 transcript；原始过程里有「等等，是不是错了」，会被读成产品不确定。
 */
export const TOOL_LABELS = {
  searchKnowledgeBase: '检索景区资料',
  calculateTicketPrice: '算门票价格',
  calculateOptimalTicketPlan: '对比票型组合',
  queryWeather: '查天气',
  getNextShowTime: '查演出场次',
  recommendRoute: '推荐游玩路线',
  checkSpotStatus: '看景点排队情况',
  listRestaurants: '查餐厅',
  previewTicketOrder: '查询门票价格',
  planDay: '计算游览时间和返程',
  previewRestaurantReservation: '查询餐厅余位',
  confirmTicketOrder: '出票',
  confirmRestaurantReservation: '确认餐厅预约',
  cancelTicketOrder: '取消订单',
  cancelRestaurantReservation: '取消订位',
  listMyOrders: '查我的订单',
  listUnpaidOrders: '查待支付订单',
  payOrder: '调起支付',
  findNearestFacility: '定位最近设施',
  planRoute: '规划步行路线',
  rememberVisitorPreference: '记住你的偏好',
  /* 2026-12-11 新增的四组工具：二消合单一码通、投诉/失物、一码通查询 */
  listSecondaryItems: '查园内项目价格',
  previewSecondaryOrder: '合计园内项目',
  confirmSecondaryOrder: '生成一码通',
  listMyPasses: '查园内通票',
  submitComplaint: '受理投诉',
  reportLostItem: '登记失物',
  listMySupportRequests: '查服务单进度',
  delegateToSpecialist: '转交专家处理',
}

export function toolLabel(name) {
  return TOOL_LABELS[name] || '处理一项事务'
}

/** 把一次 ReAct 步骤里调过的工具，压成一行可读摘要文案 */
export function summarizeTools(names) {
  const labels = []
  for (const n of names || []) {
    const label = toolLabel(n)
    if (!labels.includes(label)) labels.push(label)
  }
  return labels
}