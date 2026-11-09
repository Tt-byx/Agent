"""
验证「缓存命中路径也会 drain + 摘要」（2026-11-09 修）。

修复前：缓存命中只调 recordTurn（只写 Redis，不检查窗口），
        于是反复命中缓存时，滑窗外的内容既不在 recent() 里、也没进摘要，彻底消失。
修复后：缓存命中改走 rememberTurn，超过 max-turns 窗口就 drain + 异步摘要。

判据：
  1. 前几轮真调模型（慢），后面全是缓存命中（快）—— 说明缓存生效
  2. 第 11 轮左右日志出现「会话摘要已更新」—— 说明缓存命中也会触发摘要
  3. 缓存命中的耗时仍然很低 —— 说明摘要没把快路径拖慢
"""
import time
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False

QUESTION = "灵山大佛有多高？"
ROUNDS = 12


def guest():
    return S.post(f"{BASE}/api/auth/guest", timeout=15).json()["data"]["visitorToken"]


def chat(msg, token, sid):
    t = time.perf_counter()
    r = S.post(f"{BASE}/api/chat",
               json={"message": msg, "visitorToken": token, "sessionId": sid},
               timeout=180)
    d = r.json()
    return d.get("code"), (d.get("data") or {}).get("reply") or "", time.perf_counter() - t


def main():
    tk, sid = guest(), uuid.uuid4().hex[:16]
    print(f"session = {sid}\n")
    print(f"{'轮':>3}  {'耗时':>7}  回答")

    fast = 0
    for i in range(1, ROUNDS + 1):
        code, reply, cost = chat(QUESTION, tk, sid)
        if cost < 1.0:
            fast += 1        # 缓存命中的特征：60~300ms
        print(f"{i:>3}  {cost:6.2f}s  [{code}] {reply[:36].replace(chr(10), ' ')}")

    print(f"\n缓存命中（<1s）的轮次：{fast}/{ROUNDS}")
    print("等待异步摘要完成（约 10s）…")
    time.sleep(10)

    print("\n请检查探针日志中是否出现：")
    print("  [MEMORY] 会话摘要已更新（N 条旧消息被摘要化，线程=scenic-summary-…）")
    print("  —— 有 = 缓存命中路径确实触发了 drain + 摘要")

    # ── 阶段 2：摘要是否真的留住了早期内容 ─────────────────────
    # 阶段 1 只能证明「摘要被调用了」，证明不了「摘要把内容记住了」。
    # 这里换一个会话：第 1 轮问 A，之后反复命中另一个问题 B，
    # 把 A 挤出滑窗，最后问「最开始问的是什么」——只看得到摘要。
    print("\n" + "=" * 60)
    print("阶段 2：摘要是否留住早期内容")
    print("=" * 60)

    tk2, sid2 = guest(), uuid.uuid4().hex[:16]
    q_a = "灵山大佛用了多少铜？"
    q_b = "灵山梵宫有多高？"

    code, reply, cost = chat(q_a, tk2, sid2)
    print(f"  第 1 轮（埋点 A）{cost:.1f}s [{code}]：{reply[:50]}")

    for i in range(2, 13):
        code, reply, cost = chat(q_b, tk2, sid2)
        if i in (2, 11, 12):
            print(f"  第 {i} 轮（B 重复）{cost:.2f}s")

    time.sleep(8)
    code, reply, cost = chat("我最开始问的是哪个景点？", tk2, sid2)
    kept = ("铜" in reply) or ("725" in reply) or ("大佛" in reply)
    confused = "梵宫" in reply and not kept
    print(f"\n  回溯 [{code}] {cost:.1f}s：{reply[:130]}")
    if kept:
        print("  判定：PASS（摘要留住了第 1 轮的内容）")
    elif confused:
        print("  判定：FAIL（把最近重复的问题当成了最开始的那个）")
    else:
        print("  判定：不确定（既没提到大佛铜量，也没说成梵宫，看上面原文）")


if __name__ == "__main__":
    main()
