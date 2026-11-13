/**
 * 请求准入：在业务逻辑开始之前，决定「这个请求要不要接、接了要不要重复做」。
 *
 * <h2>管什么</h2>
 * <ul>
 *   <li><b>限流</b> —— {@link com.scenic.ai.gateway.resilience.RateLimiter}
 *       按游客身份做固定窗口计数（Redis，分钟级）。
 *       Redis 不可用时<b>直接放行</b> —— 限流是保护措施，不能反过来把服务打死</li>
 *   <li><b>幂等</b> —— {@link com.scenic.ai.gateway.resilience.IdempotencyStore}
 *       用 {@code requestId} + 身份做键：首次处理完写入结果，命中直接返回；
 *       处理期间的短锁让并发重复提交拿到 409，而不是各自跑一遍完整 Agent 循环</li>
 * </ul>
 *
 * <h2>两个类的共同点</h2>
 * <p>都在<b>模型被调用之前</b>生效，都是为了「别让上游的重复/过量请求变成下游的实际消耗」。
 * 一个管<b>太多次</b>，一个管<b>同一件事做多次</b>。
 *
 * <h2>不管什么</h2>
 * <ul>
 *   <li><b>不管熔断</b> —— 熔断状态是路由决策的一部分（它会改变「打哪个候选」），
 *       和重试/切换共用同一份候选遍历代码，所以留在
 *       {@link com.scenic.ai.gateway.route}。理由见那个包的说明</li>
 *   <li><b>不管降级话术</b> —— 全候选不可用时抛 {@code AllRoutesUnavailableException}，
 *       转成什么文案由 {@code AgentLoop} 决定</li>
 *   <li><b>不管业务规则</b> —— 这里只回答「接不接」，不回答「接了怎么答」</li>
 * </ul>
 */
package com.scenic.ai.gateway.resilience;
