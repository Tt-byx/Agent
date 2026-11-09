"""验证摘要写入落库：跑够 11 轮触发 drain，看 conversation_summary 有没有新记录。"""
import subprocess
import time
import uuid

import requests

BASE = "http://localhost:10086"
S = requests.Session()
S.trust_env = False

QUESTIONS = [
    "灵山胜境的大门是什么样子", "梵宫里的琉璃墙有多长", "九龙灌浴的莲花瓣有几片",
    "祥符禅寺的大雄宝殿供奉的是谁", "五智门前的石狮子有几对", "菩提大道的菩提树从哪里引进的",
    "灵山大佛的基座有多高", "景区里有几个观景平台", "梵宫的穹顶用了多少块琉璃",
    "九龙灌浴的音乐叫什么名字", "灵山胜境的地图在哪里拿",
]


def guest():
    return S.post(f"{BASE}/api/auth/guest", timeout=15).json()["data"]["visitorToken"]


def chat(msg, token, sid):
    t = time.perf_counter()
    r = S.post(f"{BASE}/api/chat",
               json={"message": msg, "visitorToken": token, "sessionId": sid},
               timeout=180)
    d = r.json()
    return d.get("code"), (d.get("data") or {}).get("reply") or "", time.perf_counter() - t


def redis(*args):
    r = subprocess.run(["docker", "exec", "scenic-redis", "redis-cli", *args],
                       capture_output=True, text=True, timeout=30)
    return r.stdout.strip()


def mysql(sql):
    r = subprocess.run(
        ["docker", "exec", "scenic-mysql", "mysql", "--default-character-set=utf8mb4",
         "-uroot", "-p123456", "-D", "scenic_ai", "-N", "-e", sql],
        capture_output=True, text=True, timeout=30)
    return r.stdout.strip()


def main():
    tk, sid = guest(), uuid.uuid4().hex[:16]
    list_key = f"memory:short:{sid}"
    print(f"session = {sid}\n")

    for i, q in enumerate(QUESTIONS, 1):
        code, reply, cost = chat(q, tk, sid)
        tag = "缓存" if cost < 1.0 else "真调"
        llen = redis("LLEN", list_key)
        print(f"  {i:>2}. [{code}] {cost:4.1f}s {tag}  LLEN={llen:<3} {reply[:28]}")

    time.sleep(8)   # 等异步摘要

    print("\n=== Redis 摘要 ===")
    summary = redis("GET", f"{list_key}:summary")
    print(f"  {summary[:120] if summary else '（无）'}")

    print("\n=== MySQL 里的摘要（关键：这行就是持久化生效的证据）===")
    row = mysql(f"SELECT LEFT(summary,120) FROM conversation_summary WHERE session_id='{sid}';")
    print(f"  {row if row else '（没有记录 —— 摘要没落库）'}")

    ok = bool(row) and "没有记录" not in row
    print(f"\n  判定：{'PASS（摘要已落库）' if ok else 'FAIL（摘要只存在 Redis）'}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
