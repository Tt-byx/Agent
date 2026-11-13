/**
 * 答案缓存：决定「这个问题能不能复用以前的答案，复用到什么程度」。
 *
 * <h2>管什么</h2>
 * <ul>
 *   <li><b>判定入口</b> —— {@link com.scenic.ai.gateway.cache.AnswerCacheFacade}
 *       是唯一对外入口。它把「开关 → 条件 A/B → L1 → L2 → 实体校验」收成一条链，
 *       让每个判断只有一处实现</li>
 *   <li><b>两层存储</b> —— L1 {@link com.scenic.ai.gateway.cache.ExactAnswerCache}
 *       （Redis 精确匹配，&lt; 5ms）与 L2 {@link com.scenic.ai.gateway.cache.SemanticCache}
 *       （pgvector 语义匹配，付一次 embedding 的钱）</li>
 *   <li><b>误命中防线</b> —— {@link com.scenic.ai.gateway.cache.CacheNormalizer}（归一化）、
 *       {@link com.scenic.ai.gateway.cache.EntityExtractor}（抽景点/主题/数量/人群）、
 *       {@link com.scenic.ai.gateway.cache.EntityVerifier}（四道一致性判定）。
 *       三者合起来回答「这两个问题问的是不是同一件事」</li>
 *   <li><b>活多久</b> —— {@link com.scenic.ai.gateway.cache.CachePolicy}
 *       按 FACT / PRICE / ROUTE 分档 TTL，抖动系数由 key 的 hash 决定而非随机数</li>
 *   <li><b>什么时候集体失效</b> —— {@link com.scenic.ai.gateway.cache.RagIndexVersion}。
 *       知识库变了就 bump 版本，旧条目靠 key 里的版本号自然读不到，不用扫表删</li>
 *   <li><b>存的是什么</b> —— {@link com.scenic.ai.gateway.cache.CachedAnswer}</li>
 * </ul>
 *
 * <h2>不管什么</h2>
 * <ul>
 *   <li><b>不管答案怎么生成</b> —— 缓存只负责「存下来」和「取出去」</li>
 *   <li><b>不管这一轮该不该问缓存</b> —— 是否本轮首轮、注入了多少条长期偏好，
 *       由 {@code AgentLoop} 算好后通过 {@code CacheContext} 传进来。
 *       本包不读会话状态，只读传进来的事实</li>
 *   <li><b>不管模型调用</b> —— 见 {@link com.scenic.ai.gateway.route}</li>
 * </ul>
 *
 * <h2>为什么 L1/L2 必须在同一个包里</h2>
 * <p>两层的 TTL 必须一致（各算一遍是这类代码最容易埋的分叉），
 * 且 L2 的候选要交给实体校验后才决定用不用 —— 这三件事是同一个流程的三段，
 * 分开就会退回到「判定散在三处、靠人工同步」的老问题。
 */
package com.scenic.ai.gateway.cache;
