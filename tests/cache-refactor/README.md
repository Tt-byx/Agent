# 缓存层重构的端到端验证

## 为什么单独一个目录

单测（`AnswerCacheFacadeTest` 等 5 个类，共 82 个用例）覆盖的是**判定链的每个分支**。
但有三件事只有真环境能证明：

1. 缓存真的写进了 Redis 和 pgvector，而不是「调了方法但没落盘」
2. 命中时**真的跳过了模型调用** —— 耗时是唯一可靠证据
3. 知识库版本 bump 之后，旧条目真的读不到了

这三件事恰好是这套方案的核心承诺，所以必须单独验。

## 前置

Docker 需要跑着 MySQL / Redis / pgvector。起一个**关掉限流**的探针，
否则连续请求会被 10 次/分钟挡掉：

```bash
docker rm -f verify-probe
docker run -d --name verify-probe --network agent_default -p 10088:10088 \
  --env-file .env -e SPRING_PROFILES_ACTIVE=prod \
  -e SCENIC_MYSQL_HOST=mysql -e SCENIC_PG_HOST=pgvector \
  -e SPRING_DATA_REDIS_HOST=redis \
  --entrypoint sh agent-app:latest -c "java -jar app.jar --server.port=10088 \
    --gateway.rate-limit.enabled=false --cache.semantic.mode=on"
```

等 30 秒后 `curl http://localhost:10088/api/system/health` 返回 200 即可。

## 跑

```bash
cd tests/cache-refactor
PYTHONIOENCODING=utf-8 python verify_cache.py
```

约 60 秒，7 个用例。

## 三个容易误判的点

**① 每个问题都必须换 sessionId。**
缓存只服务**会话首轮**（条件 A）。同一个 session 里问第二遍属于「非首轮」，
会被直接判 miss。这不是缓存坏了，是设计如此 —— 追问的含义依赖上文，不能跨会话复用。

**② 用耗时判断是否命中，不要只看日志。**
命中 = 跳过整轮 Agent（不检索、不调工具、不调模型），2~4 秒会掉到几十毫秒。
如果耗时没降，说明根本没命中，哪怕日志写着「命中」也要怀疑。

**③ 对抗用例要断言「没串」，不是断言「答对了」。**
「问梵宫没有返回大佛的答案」比「梵宫的答案正确」更重要 ——
缓存的失效模式是**自信地给出错误答案**，而不是报错。

## 各阶段期望

| 用例 | 期望 | 判据 |
|---|---|---|
| L1 精确命中 | 第二次快一个数量级 | 耗时比 < 0.5 |
| 归一化 | 多一个问号仍命中 | 耗时 < 1s |
| L2 语义命中 | 换个说法也命中 | 耗时 < 1.5s |
| 实体校验 | 问梵宫不返回大佛的答案 | 回答不含「88」或含「66」 |
| 主题校验 | 问门票不返回「通高」的答案 | 回答不含「88 米」/「通高」 |
| 条件 A | 追问不走缓存 | 耗时 > 1s |
| TTL 分档 | 日志里 PRICE / FACT 各出现 | 看日志与指标 |

## 排查单条 query

不想跑脚本、只想看「为什么这条没命中」时：

```bash
# 需要 admin token
curl -X POST "http://localhost:10086/api/admin-ai/cache/verify?query=灵山大佛有多高" \
  -H "Authorization: Bearer $ADMIN_TOKEN"
```

返回归一化结果、索引版本、四类实体、命中了哪一层、命中的是哪条缓存问题、
以及「没命中的最可能原因」。
