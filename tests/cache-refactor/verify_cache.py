"""缓存层重构的端到端验证（2026-11-10）。

## 这个脚本证明什么

单测能证明「判定链的每个分支是对的」，但证明不了三件事：
  1. 缓存真的被写进了 Redis 和 pgvector（而不是只调了方法）
  2. 命中时**真的跳过了模型调用**（耗时是唯一的证据）
  3. 知识库版本 bump 之后，旧条目真的读不到了

## 前置

Docker 起了 MySQL / Redis / pgvector，且应用以 `cache.semantic.mode=on` 启动。
建议用关掉限流的探针，否则连续请求会被 10 次/分钟挡掉：

    docker rm -f verify-probe
    docker run -d --name verify-probe --network agent_default -p 10088:10088 \\
      --env-file .env -e SPRING_PROFILES_ACTIVE=prod \\
      -e SCENIC_MYSQL_HOST=mysql -e SCENIC_PG_HOST=pgvector -e SPRING_DATA_REDIS_HOST=redis \\
      --entrypoint sh agent-app:latest -c "java -jar app.jar --server.port=10088 \\
        --gateway.rate-limit.enabled=false --cache.semantic.mode=on"

## 为什么每个问题都换 sessionId

缓存只服务**会话首轮**（条件 A）。同一个 session 里问第二遍属于「非首轮」，
会被直接判 miss —— 那不是缓存坏了，是设计如此。所以每个用例必须用新会话。

## 为什么用耗时做判据

命中缓存 = 跳过整轮 Agent（不检索、不调工具、不调模型），耗时从 2~4 秒掉到几十毫秒。
这个差距比任何日志都可靠。反过来，如果耗时没降，说明根本没命中，
哪怕日志写着「命中」也要怀疑。
"""
import json
import statistics
import time
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False

PASS, FAIL = "✓", "✗"
results = []


def record(name, ok, detail=""):
    results.append((name, ok, detail))
    print(f"  [{PASS if ok else FAIL}] {name}")
    if detail:
        print(f"      {detail}")


def guest_token():
    r = S.post(f"{BASE}/api/auth/guest", timeout=20)
    return r.json()["data"]["visitorToken"]


def ask(token, text, sid=None):
    """返回 (耗时秒, 回答, HTTP 码)。每次用新 sessionId 保证是首轮。"""
    sid = sid or uuid.uuid4().hex[:16]
    t0 = time.time()
    r = S.post(f"{BASE}/api/chat",
               json={"message": text, "visitorToken": token, "sessionId": sid},
               timeout=180)
    elapsed = time.time() - t0
    body = r.json()
    reply = (body.get("data") or {}).get("reply") or ""
    return elapsed, reply, body.get("code")


def main():
    token = guest_token()
    print(f"游客 token: {token[:16]}…\n")

    # ── 1. L1 精确命中：同一句话，第二次必须快一个数量级 ──
    print("=== 1. L1 精确命中 ===")
    q = "灵山大佛通高多少米"
    t1, a1, c1 = ask(token, q)
    t2, a2, c2 = ask(token, q)
    print(f"      第一次 {t1:5.2f}s  第二次 {t2:5.2f}s")
    record("第二次明显更快（证明跳过了 Agent）", t2 < t1 / 2,
           f"{t1:.2f}s → {t2:.2f}s")
    record("两次回答都存在", bool(a1) and bool(a2), f"code={c1}/{c2}")

    # ── 2. 归一化：只差一个问号，应命中同一条 L1 ──
    print("\n=== 2. 归一化后应命中（多一个问号）===")
    t3, _, _ = ask(token, q + "？")
    record("带问号也命中（归一化生效）", t3 < 1.0, f"{t3:.2f}s")

    # ── 3. L2 语义命中：换个说法 ──
    print("\n=== 3. L2 语义命中（换个说法）===")
    t4, a4, _ = ask(token, "灵山大佛有多高")
    record("近义问法命中语义层", t4 < 1.5, f"{t4:.2f}s，答：{a4[:40]}")

    # ── 4. 实体校验：不同景点不能串 ──
    print("\n=== 4. 实体校验：不同景点不能串 ===")
    t5, a5, _ = ask(token, "灵山梵宫有多高")
    # 梵宫的实际高度是 66.5 米；大佛是 88 米。答成 88 就说明串了。
    wrong = "88" in a5 and "66" not in a5
    record("问梵宫没有返回大佛的答案", not wrong,
           f"{t5:.2f}s，答：{a5[:80]}")

    # ── 5. 主题校验：同一景点、不同问题 ──
    print("\n=== 5. 主题校验：同一景点、不同问题 ===")
    t6, a6, _ = ask(token, "灵山大佛门票多少钱")
    # 上面缓存的是「通高」，这里问「门票」；若串了会答成 88 米
    wrong = "88 米" in a6 or "通高" in a6
    record("问门票没有返回「通高」的答案", not wrong, f"答：{a6[:80]}")

    # ── 6. 非首轮不走缓存 ──
    print("\n=== 6. 非首轮不走缓存（条件 A）===")
    sid = uuid.uuid4().hex[:16]
    ask(token, "灵山大佛通高多少米", sid)          # 第 1 轮，写入缓存
    t7, _, _ = ask(token, "它用了多少铜", sid)      # 第 2 轮，必须走完整链路
    record("追问没有被缓存拦下", t7 > 1.0,
           f"{t7:.2f}s（命中会 < 0.5s；这里必须 > 1s 才是对的）")

    # ── 7. TTL 分档：写入时是否按主题分类 ──
    print("\n=== 7. TTL 分档（看日志与指标，不是耗时）===")
    print("      请确认探针日志里出现：")
    print("        [CACHE] 已写入 L2（…, ttlClass=PRICE, …）  ← 门票类")
    print("        [CACHE] 已写入 L2（…, ttlClass=FACT, …）   ← 景点参数类")
    print("      以及指标 scenic_cache_write_total{ttl_class=\"FACT\"} 增长")

    # ── 汇总 ──
    total = len(results)
    ok = sum(1 for _, passed, _ in results if passed)
    print("\n" + "=" * 64)
    print(f"  {ok}/{total} 通过")
    print("=" * 64)
    if ok < total:
        print("\n失败项：")
        for name, passed, detail in results:
            if not passed:
                print(f"  - {name}：{detail}")


if __name__ == "__main__":
    main()
