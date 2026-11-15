# 分层分流 · 端到端验证

验证 `QueryDispatcher` 的三条快路径在真实环境里是否按预期工作。

## 前置：起一个关掉限流与缓存的探针

```bash
# 在仓库根目录，确保 MySQL / Redis / pgvector 已起
docker compose up -d mysql redis pgvector

# 打包（若还没打）
cd backend-java && mvn -o -q clean package -DskipTests && cd ..

# 起探针：关限流（否则连发会被 429）、关答案缓存（否则延迟对比失真）
docker rm -f verify-dispatch
docker run -d --name verify-dispatch --network agent_default -p 10088:10088 \
  --env-file .env -e SPRING_PROFILES_ACTIVE=prod \
  -e SCENIC_MYSQL_HOST=mysql -e SCENIC_PG_HOST=pgvector -e SPRING_DATA_REDIS_HOST=redis \
  --entrypoint sh agent-app:latest -c "java -jar app.jar --server.port=10088 \
    --gateway.rate-limit.enabled=false --cache.semantic.mode=off"

# 等健康检查通过
curl -s --noproxy '*' http://localhost:10088/api/system/health
```

## 跑

```bash
cd tests/dispatch-verify
PYTHONIOENCODING=utf-8 python verify_dispatch.py
```

约 40 秒，10 组断言。输出 `合计 N/N 通过`，退出码 0 表示全绿。

## 这 10 组断言分别防什么

| # | 组 | 断什么 | 为什么值得单独测 |
|---|---|---|---|
| 1 | DIRECT | 耗时 < 1.5s、返回导览话术 | 寒暄走完整 Agent 是纯粹的浪费 |
| 2 | FIXED_WEATHER | 返回真实天气数据 | 验证参数抽取（城市）没抽错 |
| 3 | FIXED_SHOW_TIME | 返回场次与时间 | 验证演出名抽取没抽错 |
| 4 | AGENT 对照 | 知识型问题仍走完整链路 | 防止「分流把一切都吞了」 |
| 5 | 错判 A | 梵宫几点开门 → AGENT | 梵宫**没有**演出排期，规则若把它算作演出实体，会答「没有找到演出信息」 |
| 6 | 错判 B | 天气适合去吗 → AGENT | 「天气」能答，「适不适合」要判断 |
| 7 | 错判 C | 演出几点 + 门票多少钱 → AGENT | 快路径只会答一半，另一半被静默丢掉 |
| 8 | 滑窗 | 快路径 → 同会话 Agent 不断裂 | 快路径不写滑窗的话，「那场演出」无处可解 |
| 9 | 指标 | 四种 decision 都有计数 | 没有这个数就说不清「分流到底占比多少」 |
| 10 | 延迟 | 快路径 P50 比 Agent 低 ≥ 50% | 这是唯一能证明「真的跳过了模型」的证据 |

## 两个容易踩的坑

**限流**：主服务是 10 次/分钟。这个脚本连发 15+ 次，必须用探针并把
`gateway.rate-limit.enabled=false`。打到主服务会在第 11 个请求收到 429，
表现为「快路径莫名其妙变慢」——其实是脚本被挡了。

**答案缓存**：`cache.semantic.mode=on` 时第二次问同一问题会命中缓存（几十毫秒），
把 AGENT 的基准拉到和快路径一样低，第 10 组对比就失效了。所以探针用 `mode=off`。

## 如果第 5/6/7 组挂了

说明规则太宽，也就是「错判」。这是这套设计里唯一不可接受的失败模式：
漏判只多花一次模型调用，用户无感；错判是「问了复杂问题，收到一句你好」。

去看 `QueryDispatcher` 里对应的常量（`SHOW_ENTITY` / `WEATHER_JUDGE` / `MULTI_INTENT`），
把它们收窄，然后补一条样本到 `QueryDispatcherTest.samples()` 里锁住。

## 有一条这里验不了：快路径失败后回落 Agent

`execute` 返回 `Optional`，失败（工具抛异常 / 返回空答案）时给 `empty`，
由 `ChatServiceImpl` 回落到 Agent。这条路径**没法在这个脚本里构造**：

- `queryWeather` 内部已经 try/catch 了整个 HTTP 调用，失败返回文本而不是抛；
- `getNextShowTime` 只查常量表，不会抛；
- 想人为制造失败只能改代码或断网，那验的就不是生产行为了。

它由单测覆盖（`QueryDispatcherTest.toolFailureReturnsEmpty` /
`blankAnswerReturnsEmpty` / `failureIsMeasured`），并且做过证伪：
把 catch 收窄成只捕 `IllegalArgumentException`，这两个用例立刻变红。

线上观察它靠这一个指标：

```
scenic_degrade_total{type="dispatch_fast_path"}
```

长期为 0 是好事；一旦有峰值，说明工具侧不稳定或规则抽错了参数
（例如抽到一个不存在的演出名）。

