"""分层分流的端到端验证（2026-11-14）。

## 这个脚本证明什么

单测能证明「每条规则判得对」，但证明不了四件事：
  1. 快路径**真的跳过了模型**（耗时才可信）
  2. 三条快路径真的能产出像样的答案（而不是把工具的原始报错丢给用户）
  3. 该走 Agent 的边界问题（梵宫几点开门 / 天气适合去吗）没有被规则误吞
  4. 分流指标真的打了点、滑窗真的写了

## 前置

Docker 起了 MySQL / Redis / pgvector，且探针关掉限流与答案缓存：

    docker rm -f verify-dispatch
    docker run -d --name verify-dispatch --network agent_default -p 10088:10088 \\
      --env-file .env -e SPRING_PROFILES_ACTIVE=prod \\
      -e SCENIC_MYSQL_HOST=mysql -e SCENIC_PG_HOST=pgvector -e SPRING_DATA_REDIS_HOST=redis \\
      --entrypoint sh agent-app:latest -c "java -jar app.jar --server.port=10088 \\
        --gateway.rate-limit.enabled=false --cache.semantic.mode=off"

**为什么关掉答案缓存**：延迟对比要量的是「快路径 vs 整轮 Agent」。
缓存开着的话，第二次问同一个问题会命中缓存（几十毫秒），
把 AGENT 的基准拉到和快路径一样低，对比就失效了。

## 为什么用耗时做判据

快路径 = 不检索、不调模型，DIRECT 只做一次字符串匹配。
3 秒 vs 0.05 秒的差距比任何日志都可靠；反过来，如果耗时没降，
说明根本没进快路径 —— 哪怕日志写着命中也该怀疑。
"""
import statistics
import time
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False

PASS, FAIL = "✓", "✗"
results = []

# 快路径理应低于这个值；整轮 Agent 在这台机器上通常 2~5 秒
FAST_LIMIT = 1.5
AGENT_FLOOR = 1.5


def record(name, ok, detail=""):
    results.append((name, ok, detail))
    print(f"  [{PASS if ok else FAIL}] {name}")
    if detail:
        print(f"      {detail}")


def guest_token():
    r = S.post(f"{BASE}/api/auth/guest", timeout=20)
    return r.json()["data"]["visitorToken"]


def ask(token, text, sid=None):
    """返回 (耗时秒, 回答, HTTP 码)。默认新 sessionId —— 每轮都是首轮。"""
    sid = sid or uuid.uuid4().hex[:16]
    t0 = time.time()
    r = S.post(f"{BASE}/api/chat",
               json={"message": text, "visitorToken": token, "sessionId": sid},
               timeout=180)
    elapsed = time.time() - t0
    body = r.json()
    reply = (body.get("data") or {}).get("reply") or ""
    return elapsed, reply, body.get("code")


def metrics():
    r = S.get(f"{BASE}/actuator/prometheus", timeout=20)
    return r.text


def main():
    token = guest_token()
    print(f"游客 token: {token[:16]}…\n")

    # ── 1. DIRECT：寒暄必须快到不像调过模型 ──
    print("=== 1. DIRECT 快路径（寒暄）===")
    t, a, c = ask(token, "你好")
    record("耗时低于快路径阈值", t < FAST_LIMIT, f"{t:.2f}s < {FAST_LIMIT}s")
    record("返回的是导览话术，不是报错", "灵山胜境" in a, f"回答：{a[:60]}")

    # ── 2. FIXED_WEATHER：一次工具调用，不走模型 ──
    print("\n=== 2. FIXED_WEATHER 快路径（天气）===")
    t, a, c = ask(token, "无锡天气")
    record("耗时低于快路径阈值", t < FAST_LIMIT, f"{t:.2f}s < {FAST_LIMIT}s")
    record("返回真实天气数据", ("当前天气" in a) or ("气温" in a), f"回答：{a[:80]}")

    # ── 3. FIXED_SHOW_TIME：一次工具调用，不走模型 ──
    print("\n=== 3. FIXED_SHOW_TIME 快路径（演出时刻）===")
    t, a, c = ask(token, "九龙灌浴几点开始")
    record("耗时低于快路径阈值", t < FAST_LIMIT, f"{t:.2f}s < {FAST_LIMIT}s")
    record("返回场次与时间", ("场" in a) and ("：" in a or ":" in a), f"回答：{a[:80]}")

    # ── 4. AGENT 对照：同一个问题域，但必须走完整链路 ──
    print("\n=== 4. AGENT 对照（知识型问题）===")
    t_agent, a_agent, _ = ask(token, "灵山大佛有多高")
    record("耗时高于快路径（确实走了 Agent）", t_agent > AGENT_FLOOR,
           f"{t_agent:.2f}s > {AGENT_FLOOR}s")
    record("答案含高度信息", "88" in a_agent or "米" in a_agent, f"回答：{a_agent[:80]}")

    # ── 5. 错判防护 A：梵宫没有演出排期，不能被骗进演出查询 ──
    print("\n=== 5. 错判防护：梵宫几点开门（应走 Agent）===")
    t, a, _ = ask(token, "梵宫几点开门")
    record("没有进演出快路径", t > AGENT_FLOOR, f"{t:.2f}s")
    record("没有答成「没有找到演出信息」",
           "没有找到" not in a or "演出" not in a, f"回答：{a[:80]}")

    # ── 6. 错判防护 B：要判断的天气问题必须交给 Agent ──
    print("\n=== 6. 错判防护：天气适合去吗（应走 Agent）===")
    t, a, _ = ask(token, "今天天气适合去灵山吗")
    record("没有进天气快路径", t > AGENT_FLOOR, f"{t:.2f}s")
    record("给出了判断而不只是天气数据", len(a) > 20, f"回答：{a[:80]}")

    # ── 7. 错判防护 C：多诉求问题不能只答一半 ──
    print("\n=== 7. 错判防护：演出几点开始，门票多少钱（应走 Agent）===")
    t, a, _ = ask(token, "九龙灌浴几点开始，门票多少钱")
    record("没有进演出快路径（否则会漏掉票价）", t > AGENT_FLOOR, f"{t:.2f}s")
    record("回答同时涉及时间与票价",
           ("点" in a or "场" in a) and ("元" in a or "票" in a), f"回答：{a[:100]}")

    # ── 8. 滑窗：快路径写的记忆，下一轮 Agent 要用得上 ──
    print("\n=== 8. 滑窗衔接：快路径 → Agent ===")
    sid = uuid.uuid4().hex[:16]
    t1, a1, _ = ask(token, "九龙灌浴几点开始", sid=sid)
    t2, a2, _ = ask(token, "那场演出大概演多久", sid=sid)
    record("同会话第二轮正常返回", bool(a2), f"第一轮 {t1:.2f}s / 第二轮 {t2:.2f}s")
    record("第二轮没有反问「你指的是什么」", "指的是" not in a2 and "哪个" not in a2,
           f"回答：{a2[:100]}")

    # ── 9. 指标：四种决策都要有计数 ──
    print("\n=== 9. 分流指标 ===")
    text = metrics()
    found = {}
    for line in text.splitlines():
        if line.startswith("scenic_dispatch_decisions_total"):
            value = float(line.rsplit(" ", 1)[-1])
            for d in ("DIRECT", "FIXED_SHOW_TIME", "FIXED_WEATHER", "AGENT"):
                if f'decision="{d}"' in line:
                    found[d] = value
    record("四种决策都出现在指标里", len(found) == 4, f"{found}")
    record("快路径确实被命中过",
           found.get("DIRECT", 0) > 0 and found.get("FIXED_WEATHER", 0) > 0,
           f"DIRECT={found.get('DIRECT')} WEATHER={found.get('FIXED_WEATHER')}")

    # ── 10. 延迟收益：快路径 P50 至少比 Agent 低一半 ──
    print("\n=== 10. 延迟收益（各 5 次取样）===")
    fast_samples, agent_samples = [], []
    for _ in range(5):
        fast_samples.append(ask(token, "你好")[0])
    for _ in range(5):
        agent_samples.append(ask(token, "灵山梵宫有什么特色")[0])
    fast_p50 = statistics.median(fast_samples)
    agent_p50 = statistics.median(agent_samples)
    drop = (agent_p50 - fast_p50) / agent_p50 * 100
    print(f"      快路径 P50 {fast_p50:.2f}s / Agent P50 {agent_p50:.2f}s")
    record("快路径 P50 至少降低 50%", drop >= 50, f"降幅 {drop:.0f}%")

    # ── 汇总 ──
    ok = sum(1 for _, o, _ in results if o)
    total = len(results)
    print("\n" + "=" * 56)
    print(f"合计 {ok}/{total} 通过")
    if ok < total:
        print("失败项：")
        for name, o, detail in results:
            if not o:
                print(f"  - {name}  {detail}")
    print("=" * 56)
    return 0 if ok == total else 1


if __name__ == "__main__":
    raise SystemExit(main())
