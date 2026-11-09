"""
长对话验证：历史是否真的在累积、预算是否触发裁剪。

两个观察点：
  1. 第 N 轮能否引用第 1 轮的内容（证明历史没丢）
  2. Prometheus 的 scenic_llm_tokens_input_total 累计增长 ——
     每轮 prompt token 应当随轮次线性上升，这是「历史真的发出去了」的硬证据
     （答案对不对可能是猜的，token 数不会骗人）
"""
import time
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False


def guest():
    return S.post(f"{BASE}/api/auth/guest", timeout=15).json()["data"]["visitorToken"]


def chat(msg, token, sid):
    t = time.perf_counter()
    r = S.post(f"{BASE}/api/chat",
               json={"message": msg, "visitorToken": token, "sessionId": sid},
               timeout=180)
    cost = time.perf_counter() - t
    d = r.json()
    return d.get("code"), (d.get("data") or {}).get("reply") or "", cost


def tokens_input():
    """累计输入 token（Prometheus 计数器）"""
    try:
        txt = S.get(f"{BASE}/actuator/prometheus", timeout=20).text
    except Exception:
        return None
    for line in txt.splitlines():
        if line.startswith("scenic_llm_tokens_input_total"):
            try:
                return float(line.rsplit(" ", 1)[1])
            except Exception:
                return None
    return None


def main():
    tk, sid = guest(), uuid.uuid4().hex[:16]

    # 每轮问不同景点的一个属性，避免落到缓存上（这一组问题以前没问过）
    rounds = [
        "灵山大佛的莲花座有几片花瓣", "梵宫的穹顶有多高", "九龙灌浴的太子佛有多重",
        "祥符禅寺建于哪个朝代", "五智门有几座门", "阿育王柱有多高",
        "菩提大道有多长", "灵山照壁上写了什么", "百子戏弥勒在哪里",
        "景区里有多少个洗手间", "灵山精舍是做什么的", "香花券是什么",
        "九龙灌浴的喷泉有多高", "梵宫里有几座塔", "灵山大佛的手印叫什么",
        "从无锡站到灵山要多久", "景区年卡怎么办理", "斋饭在哪里吃",
        "春天去灵山看什么", "灵山胜境的总面积是多少",
    ]

    before = tokens_input()
    print(f"起始累计输入 token：{before}")
    print(f"{'轮':>3}  {'耗时':>6}  {'累计token':>10}  {'本轮净增':>8}  回答摘要")

    prev = before
    for i, q in enumerate(rounds, 1):
        code, reply, cost = chat(q, tk, sid)
        cur = tokens_input()
        delta = int(cur - prev) if (cur is not None and prev is not None) else -1
        prev = cur
        print(f"{i:>3}  {cost:5.1f}s  {int(cur) if cur else '-':>10}  {delta:>8}  "
              f"{reply[:44].replace(chr(10), ' ')}")
        if code != 200:
            print(f"     !! biz={code}")
        time.sleep(0.2)

    # 关键：第 1 轮问的「莲花座花瓣」，现在还能答吗
    print("\n=== 回溯验证：第 1 轮问过什么 ===")
    code, reply, cost = chat("我最开始问的是灵山大佛的哪个部位？", tk, sid)
    print(f"[{code}] {cost:.1f}s 答：{reply[:140]}")
    ok = "莲花" in reply or "花瓣" in reply
    print(f"判定：{'PASS' if ok else 'FAIL'}（期望提到「莲花座/花瓣」）")

    # 再看系统层面：这一轮 prompt 是否明显比第 1 轮大
    print("\n提示：单轮基线约 = 人设(2000) + 本轮问题(20)，"
          "净增 token 若随轮次上升，说明历史在累积。")


if __name__ == "__main__":
    main()
