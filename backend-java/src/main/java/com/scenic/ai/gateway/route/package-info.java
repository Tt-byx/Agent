/**
 * 模型路由：决定「这一次 LLM 调用发给谁，失败了怎么办」。
 *
 * <h2>管什么</h2>
 * <ul>
 *   <li><b>选哪个候选</b> —— {@link com.scenic.ai.gateway.route.SemanticRouter}
 *       按问题复杂度挑模型（简单问题走便宜的，复杂问题走强的）</li>
 *   <li><b>怎么执行</b> —— {@link com.scenic.ai.gateway.route.RouteExecutor}
 *       是候选遍历的<b>唯一实现</b>：熔断跳过 → 分级重试 → 主备切换 → 全失败兜底</li>
 *   <li><b>什么错该重试</b> —— {@link com.scenic.ai.gateway.route.RetryPolicy}</li>
 *   <li><b>候选是什么</b> —— {@link com.scenic.ai.gateway.route.ModelRoute}
 *       （名字 + 模型实例 + 熔断器，三者绑定在一起）</li>
 *   <li><b>两个入口的适配</b> —— {@link com.scenic.ai.gateway.route.RoutedChatModel}（同步）
 *       与 {@link com.scenic.ai.gateway.route.RoutedStreamingChatModel}（流式）。
 *       这两个类<b>只做协议转换</b>，路由逻辑一律委托给 RouteExecutor</li>
 * </ul>
 *
 * <h2>不管什么</h2>
 * <ul>
 *   <li><b>不管缓存</b> —— 缓存命中在更前面就返回了，根本进不到这里。
 *       见 {@link com.scenic.ai.gateway.cache}</li>
 *   <li><b>不管限流与幂等</b> —— 那是请求还没进业务逻辑时的事，
 *       见 {@link com.scenic.ai.gateway.resilience}</li>
 *   <li><b>不管 prompt 怎么拼</b> —— 消息数组由
 *       {@code com.scenic.ai.agent.core.AgentLoop} 组装好再传进来</li>
 *   <li><b>不管熔断器的参数怎么配</b> —— 那是
 *       {@code com.scenic.ai.config.LangChain4jConfig} 的事。
 *       本包只<b>使用</b> {@code CircuitBreaker}（读状态、抢许可、上报结果），
 *       不决定窗口多大、阈值多少</li>
 * </ul>
 *
 * <h2>为什么熔断不放在 resilience 包</h2>
 * <p>熔断状态参与的是「这次调用该不该打这个候选」这个<b>路由决策</b>，
 * 和「失败了重试几次、要不要切下一个」是同一个决策链，且共用同一份候选遍历代码。
 * 硬拆到 resilience 会让 RouteExecutor 反向依赖 resilience、
 * 并把「跳过一个候选」这个动作拆到两个包里去 —— 得不偿失。
 */
package com.scenic.ai.gateway.route;
