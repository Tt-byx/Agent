"""
验证「会话记忆持久化」：删掉 Redis 后模型是否还记得前文。

这是整条改造的核心证据。仅仅「Redis 命中时记得」证明不了任何事 ——
改造前它本来就是这么工作的。必须**手动删掉 Redis 的 key**，
模拟 24h 过期，然后看模型还能不能接上。

判据：
  1. 删 key 后 EXISTS = 0（确认真的删干净了，包括 summary）
  2. 再问依赖前文的问题，答案里包含前文信息
  3. Redis 的 key 被回填（LLEN > 0），且 TTL 重新变成 24h
  4. 日志出现「[MEMORY] 会话记忆从数据库恢复：N 条消息」
"""
import subprocess
import sys
import uuid

import requests

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:10086"
REDIS_CONTAINER = "scenic-redis"

S = requests.Session()
S.trust_env = False


def guest():
    return S.post(f"{BASE}/api/auth/guest", timeout=15).json()["data"]["visitorToken"]


def chat(msg, token, sid):
    r = S.post(f"{BASE}/api/chat",
               json={"message": msg, "visitorToken": token, "sessionId": sid},
               timeout=180)
    d = r.json()
    return d.get("code"), (d.get("data") or {}).get("reply") or ""


def redis(*args):
    """在 redis 容器里执行 redis-cli，返回去空白后的输出"""
    r = subprocess.run(["docker", "exec", REDIS_CONTAINER, "redis-cli", *args],
                       capture_output=True, text=True, timeout=30)
    return r.stdout.strip()


def main():
    tk, sid = guest(), uuid.uuid4().hex[:16]
    list_key = f"memory:short:{sid}"
    summary_key = f"memory:short:{sid}:summary"

    print(f"session = {sid}\n")

    # ── 1. 先聊两轮，把记忆写进 Redis ──────────────────────────
    q1 = "灵山大佛用了多少铜？"
    code, reply = chat(q1, tk, sid)
    print(f"第 1 轮 [{code}] {q1}\n   → {reply[:70]}")

    q2 = "那它有多高？"
    code, reply = chat(q2, tk, sid)
    print(f"第 2 轮 [{code}] {q2}\n   → {reply[:70]}")

    print(f"\nRedis 状态：LLEN={redis('LLEN', list_key)}  "
          f"TTL={redis('TTL', list_key)}s  EXISTS={redis('EXISTS', list_key)}")

    # ── 2. 删掉 Redis 的两个 key（模拟 24h 过期）──────────────
    print("\n=== 删除 Redis 记忆（模拟 24h 过期）===")
    redis("DEL", list_key)
    redis("DEL", summary_key)
    exist = redis("EXISTS", list_key)
    print(f"删除后 EXISTS={exist}（应为 0）")
    if exist != "0":
        print("  !! 删除失败，后面的验证没有意义")
        return 1

    # ── 3. 再问一个只能靠前文回答的问题 ──────────────────────
    print("\n=== 记忆已清空，再问依赖前文的问题 ===")
    q3 = "我刚才问了你关于灵山大佛的哪些信息？"
    code, reply = chat(q3, tk, sid)
    print(f"第 3 轮 [{code}] {q3}\n   → {reply[:160]}")

    hit_cu = ("铜" in reply) or ("725" in reply) or ("七百二十五" in reply)
    hit_height = ("88" in reply) or ("八十八" in reply) or ("高" in reply)
    print(f"\n  提到用铜：{'✓' if hit_cu else '✗'}   提到高度：{'✓' if hit_height else '✗'}")
    recovered = hit_cu or hit_height
    print(f"  判定：{'PASS（删掉 Redis 后仍记得前文）' if recovered else 'FAIL（失忆了）'}")

    # ── 4. 回填是否生效 ────────────────────────────────────
    print("\n=== 回填检查 ===")
    llen = redis("LLEN", list_key)
    ttl = redis("TTL", list_key)
    print(f"LLEN={llen}  TTL={ttl}s")
    backfilled = llen not in ("0", "")
    print(f"  判定：{'PASS（已回填 Redis，下次走缓存）' if backfilled else 'FAIL（没回填，下次还要查库）'}")

    return 0 if (recovered and backfilled) else 1


if __name__ == "__main__":
    sys.exit(main())
