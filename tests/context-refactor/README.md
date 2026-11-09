# 上下文改造的端到端验证

验证「近期对话从 system 文本搬回消息数组」+「token 预算」这套改动。

## 为什么要单独一组脚本

单测（`AgentContextWindowTest`）只能证明裁剪逻辑正确，证明不了
**历史真的作为消息发出去了**。而且这类改动最容易出现「看起来在工作、
实际模型没看见」的假绿 —— 必须让真实模型答出「只有上下文才知道」的信息。

## 前置：起一个关掉限流的探针

主服务（10086）是 prod，限流 10 次/分钟，跑不完这些用例。

```bash
cd <项目根>
docker compose up -d --build app                       # 先部署最新代码
docker rm -f verify-probe 2>/dev/null
docker run -d --name verify-probe --network agent_default -p 10088:10088 \
  --env-file .env -e SPRING_PROFILES_ACTIVE=prod \
  -e SCENIC_MYSQL_HOST=mysql -e SCENIC_PG_HOST=pgvector -e SPRING_DATA_REDIS_HOST=redis \
  --entrypoint sh agent-app:latest -c \
  "java -jar app.jar --server.port=10088 --gateway.rate-limit.enabled=false"
sleep 28 && curl -s http://localhost:10088/api/system/health
```

跑完清理：`docker rm -f verify-probe`

## 脚本一览

| 脚本 | 验证什么 | 耗时 |
|---|---|---|
| `verify_e2e.py core` | 上下文记忆、指代消解（同步+流式）、实体切换、匿名、异常输入 | ~60s |
| `verify_long.py` | 20 轮对话：token 是否线性累积、第 20 轮能否回溯第 1 轮 | ~120s |
| `verify_trim.py` | 预算不够时裁剪是否生效（需要压低预算，见下） | ~40s |
| `verify_cache_drain.py` | 缓存命中的轮次是否也触发 drain + 摘要（两阶段） | ~60s |
| `verify_memory_recovery.py` | **删掉 Redis 后记忆是否从 MySQL 恢复**（记忆持久化的核心证据） | ~30s |
| `verify_summary_persist.py` | **摘要是否落库**（跑 11 轮触发 drain，对比 Redis 与 MySQL） | ~60s |
| `verify_tool_pool.py` | **工具池满时是否快速拒绝**（缺陷 9，需要压小池，见下） | ~40s |

`verify_memory_recovery.py` 的做法：聊两轮 → 手动 `DEL memory:short:{sid}`
和它的 summary key → 确认 `EXISTS=0` → 再问「我刚才问了你什么」。
**不删 Redis 的话，测的还是「缓存命中时记得」，那是改造前本来就能做的事。**

`verify_summary_persist.py` 的做法：新会话跑 11 轮（第 11 轮触发 drain）→
等异步摘要 → 对比 `GET memory:short:{sid}:summary` 和
`SELECT summary FROM conversation_summary`。两处一致 = 双写生效。

`verify_cache_drain.py` 两个阶段：
1. 同一问题连问 12 次（1 次真调 + 11 次命中），日志应出现「会话摘要已更新」
2. 换会话：第 1 轮问 A，之后重复问 B 把 A 挤出滑窗，最后回溯「最开始问的是什么」——
   只看得到摘要。答对 A 才说明摘要真的留住了内容。

## 工具超时（缺陷 8~13）：必须单独起探针

这四条缺陷有个共同点 —— **正常路径永远测不出来**。工具都很快、池子都很空时，
代码看起来完全正常。必须把超时压到 2 秒、把池压到 1 个槽，问题才会现形。

### 阶段 A · 超时后线程还在跑（缺陷 8）

```
--agent.debug-tools.enabled=true
--agent.tool.timeout-ms=2000
--agent.tool.orphan-watch-ms=15000
--agent.tool.pool.debug-core-size=1 --agent.tool.pool.debug-max-size=1
```

问：「帮我做一次设备深度巡检，耗时 8 秒，必须等它跑完，不允许中途取消。」

期望日志（`slowQuery` 的 `interruptible=false` 会吞掉中断，模拟 JDBC socket read）：

```
[TOOL] slowQuery 执行超时（>2000ms，剩余预算 118881ms），已请求中断
[TOOL] slowQuery 超时不重试（agent.tool.retry-on-timeout=false）…
[TOOL][DEBUG] slowQuery 结束，实际耗时 8009ms
[TOOL] slowQuery 超时后线程又运行了 8017ms 才结束（这段时间池内槽位仍被占用）
```

指标 `scenic_agent_tool_orphan_threads_sum{tool="slowQuery"} 8017` ——
**这就是「调用方已经放弃，线程还在占池」的直接证据**。修复前这一层完全没有观测。

### 阶段 B · 池满快速拒绝（缺陷 9）

在上面的基础上加 `--agent.tool.pool.debug-queue-capacity=1`（容量 = 1 跑 + 1 排队），
然后跑 `verify_tool_pool.py`（3 个并发请求）。

期望日志与指标：

```
[TOOL] slowQuery 被快速拒绝：工具池已满（队列也满），不再排队…
scenic_agent_tool_rejected_total{tool="slowQuery"} 4.0
```

**修复前不会有这一条** —— CallerRunsPolicy 会让 `submit()` 在 AgentLoop 线程上
同步跑完整个工具，日志里只会有「执行超时」。

### 阶段 C · deadline 拦住单步内串行工具（缺陷 10）

```
--agent.debug-tools.enabled=true
--agent.timeout-seconds=6
--agent.tool.timeout-ms=30000     # 故意让单次配额远大于 deadline
```

问：「请连续做三次设备深度巡检，每次都要跑满 10 秒。」

期望：

```
[TOOL] slowQuery 执行超时（>3240ms，剩余预算 3240ms）   ← 30 秒配额被 deadline 压到 3.2 秒
[TOOL] slowQuery 未执行：本轮时间预算已用尽（deadline 已过）
[TOOL] slowQuery 未执行：本轮时间预算已用尽（deadline 已过）
Agent 整体超时（6s），已执行 1 步，降级返回
```

修复前：3 个工具各自跑满 30 秒配额，总耗时 90 秒才被步首的 deadline 发现。

### ⚠️ 一个坑：模型会拒绝调用「测试工具」

第一版 `slowQuery` 的描述是「仅用于验证工具超时与线程泄漏，生产环境不存在」，
模型读完**拒绝调用**，还劝「别在面向游客的导览会话里触发」。
它的谨慎是对的，但故障注入从此失效 —— 描述改成中性的
「查询景区设备的深度巡检结果」才调得动。
**调试工具的描述不该向模型暴露「这是测试工具」。**

### 顺带：分层超时的层间校验

启动日志会打一行自检，并在配置颠倒时 WARN：

```
超时分三层：IO [HTTP 8000 / JDBC 10000 / 连接池 3000(MySQL) 5000ms(pgvector)]
            < 工具 15000ms（且不超过剩余 deadline）< 整轮 120000ms
```

验证它真的会告警：`--mybatis-plus.configuration.default-statement-timeout=20`（> 15 秒），
应出现：

```
[TIMEOUT] JDBC statement-timeout 20000ms ≥ 工具超时 15000ms ——
          工具放弃后 SQL 仍在库里执行，连接与线程被白占。
```

## 裁剪测试要压低预算

10000 token 能装 50 轮左右，正常跑十几轮触发不了。启动探针时加：

```
--agent.context.max-tokens=1500
```

1500 低于 system 本身（约 1340 token），剩余预算只剩一百多，
第二轮开始就会裁剪。日志里应当出现：

```
上下文预算 161 token：短期滑窗由 12 条收敛为最近 2 条
```

## 两个容易误判的点

**1. 「取货码」这类用例答对了，不代表裁剪没生效**

第 1 轮说「记一下，我的取货码是 A7391」会触发 `rememberVisitorPreference`，
写进 pgvector 长期记忆。之后每轮都从 system 的「长期偏好」段落召回 ——
**裁剪只作用于短期对话历史（messages 数组），不影响长期偏好**。

裁剪是否生效以日志为准，不以模型答对为准。

**2. 问景点属性证明不了历史在生效**

「大佛有多高」即使没有历史，模型靠知识库也能答对。
所以核心用例用的是「我最喜欢的颜色」「取货码」这类**知识库里不存在**的信息。

## 实测结论（2026-11-09）

- 核心用例 9/9 通过
- 20 轮后单轮 prompt token 从 3795 涨到 7965，回溯源问题准确
- 裁剪日志确认：12 条 → 2 条
- 全程 0 异常

## 顺带发现并修复的缺陷

`SemanticCache` 的 `PERSONAL_MARKERS` 只认「你的偏好」这类固定说法，
「您最喜欢的颜色是蓝色」穿过了检查，被写进全局缓存并返回给了另一个身份的游客
（隐私泄漏）。修复方式：在 **query 侧**判断第一人称，见
`SemanticCache#looksIdentityDependent`。

## 长对话验证前必须清缓存

`TRUNCATE semantic_cache;`（pgvector 里）。

不清的话 20 轮里可能有 19 轮是 0.2s 的缓存命中，token 累计划不动，
回溯还会答成最近重复的那一轮 —— 看起来像「历史丢了」，其实是没测到历史。
