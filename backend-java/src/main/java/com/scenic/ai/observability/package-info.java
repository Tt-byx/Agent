/**
 * 可观测性：指标定义与打点的唯一出口。
 *
 * <h2>管什么</h2>
 * <ul>
 *   <li>{@link com.scenic.ai.observability.AgentMetrics} —— 全项目所有 Micrometer
 *       counter / timer / gauge 都从这里打，不散落在各个业务类里。
 *       指标名、标签集合、描述文本集中一处，才能保证同名指标的标签<b>始终一致</b>
 *       （标签集合不一致会让 Prometheus 查询静默丢数据）</li>
 * </ul>
 *
 * <h2>不管什么</h2>
 * <ul>
 *   <li><b>不管指标怎么暴露</b> —— {@code /actuator/prometheus} 由 Spring Boot Actuator
 *       与 {@code management.endpoints} 配置决定；熔断器指标的绑定在
 *       {@code com.scenic.ai.config.LangChain4jConfig}（它需要 {@code CircuitBreakerRegistry}）</li>
 *   <li><b>不管日志</b> —— 各包用 slf4j 自己打。日志是<b>事件</b>（这一刻发生了什么），
 *       指标是<b>聚合</b>（一段时间内发生了多少次），两者的生命周期和使用方式都不同，
 *       不要往这里加日志工具类</li>
 *   <li><b>不管链路追踪</b> —— traceId 的注入在 {@code com.scenic.ai.web.TraceIdFilter}，
 *       它属于 Web 层</li>
 *   <li><b>不管告警规则</b> —— 阈值配在 Prometheus / Grafana 侧</li>
 * </ul>
 *
 * <h2>为什么是顶层包，而不是 common.metrics</h2>
 * <p>因为依赖方向是「<b>所有层 → observability</b>」：agent、rag、gateway、web、config
 * 都会 import 它，而它<b>不 import 任何业务包</b>。
 * 这是一个干净的单向扇入关系。
 *
 * <p>如果放进 {@code common.metrics}，{@code common} 就会开始吸纳各种「不好归类」的东西，
 * 最终变成一个谁都能往里扔的杂物间 —— 那时候「common 里有什么」这个问题就没有答案了。
 * 一个只有一类东西的包，名字就该说清那一类是什么。
 */
package com.scenic.ai.observability;
