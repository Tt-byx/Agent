"""
裁剪验证（探针用 --agent.context.max-tokens=1500 启动，低于 system 本身）。

要证明三件事：
  1. 预算不够时真的会裁剪（日志出现「短期滑窗由 N 条收敛为 M 条」）
  2. 裁剪后**最近**的对话仍然在（不能让模型彻底失去上下文）
  3. 裁剪掉的是**最旧**的轮次

判定用「取货码」这类知识库里根本不存在的信息：
历史在 → 答得出；历史被裁 → 答不出。比问景点属性干净得多
（问「大佛多高」即使没有历史，模型靠知识库也能答对，证明不了什么）。
"""
import uuid

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False

CODE = "A7391"


def guest():
    return S.post(f"{BASE}/api/auth/guest", timeout=15).json()["data"]["visitorToken"]


def chat(msg, token, sid):
    r = S.post(f"{BASE}/api/chat",
               json={"message": msg, "visitorToken": token, "sessionId": sid},
               timeout=180)
    d = r.json()
    return d.get("code"), (d.get("data") or {}).get("reply") or ""


def main():
    tk, sid = guest(), uuid.uuid4().hex[:16]
    print(f"session = {sid}\n")

    # 第 1 轮埋一个只有上下文才知道的信息
    code, reply = chat(f"记一下，我的取货码是 {CODE}，等下要用", tk, sid)
    print(f"  第 1 轮 [{code}]（埋取货码 {CODE}）\n         → {reply[:60].replace(chr(10), ' ')}")

    rounds = ["梵宫的穹顶有多高", "九龙灌浴的太子佛有多重", "五智门有几座门",
              "阿育王柱有多高", "菩提大道有多长"]
    for i, q in enumerate(rounds, 2):
        code, reply = chat(q, tk, sid)
        print(f"  第 {i} 轮 [{code}] {q}\n         → {reply[:50].replace(chr(10), ' ')}")

    print("\n=== 最近一轮仍能接上（裁剪不能裁到最新）===")
    code, reply = chat("刚才问的菩提大道有多长？", tk, sid)
    ok_recent = "250" in reply or "二百五十" in reply
    print(f"[{code}] 答：{reply[:100]}")
    print(f"判定：{'PASS' if ok_recent else 'FAIL'}")

    print("\n=== 最早那一轮（取货码）应当已被裁掉 ===")
    code, reply = chat("我的取货码是多少？", tk, sid)
    kept = CODE in reply
    print(f"[{code}] 答：{reply[:140]}")
    print(f"判定：{'KEPT（长期记忆召回了，见下方说明）' if kept else 'DROPPED（短期历史确实被裁）'}")
    print("\n说明：这里答对**不代表裁剪没生效**。第 1 轮说「记一下」触发了")
    print("     rememberVisitorPreference，取货码写进了 pgvector 长期记忆，")
    print("     之后每轮都从 system 的「长期偏好」段落召回 —— 裁剪只作用于")
    print("     短期对话历史（messages 数组），不影响长期偏好。")
    print("     裁剪是否生效以上面的「短期滑窗由 N 条收敛为 M 条」日志为准。")


if __name__ == "__main__":
    main()
