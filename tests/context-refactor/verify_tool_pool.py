"""缺陷 9 端到端验证：工具池满时是否快速拒绝（AbortPolicy），而不是让调用线程同步跑完。

复现前提（探针参数）：
  --agent.debug-tools.enabled=true
  --agent.tool.pool.debug-core-size=1 --agent.tool.pool.debug-max-size=1
  --agent.tool.pool.debug-queue-capacity=1        # 容量 = 1 跑 + 1 排队 = 2
  --agent.tool.timeout-ms=2000
  --agent.tool.orphan-watch-ms=15000

判断依据（按重要程度）：
  1. 日志出现「被快速拒绝」——说明走的是 AbortPolicy
  2. 该请求的耗时与其他请求相当（没被同步拖住）
  3. 指标 scenic_agent_tool_rejected_total 增长

修复前的样子：CallerRunsPolicy 会让 submit() 在 AgentLoop 线程上同步跑完整个工具，
调用方直接等 8 秒（或工具自身的超时），get(2s) 的超时一次都不触发，
日志里不会有「被快速拒绝」，只会有「执行超时」。
"""
import json
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

import requests

BASE = "http://localhost:10088"
S = requests.Session()
S.trust_env = False


def guest_token():
    r = S.post(f"{BASE}/api/auth/guest", timeout=20)
    return r.json()["data"]["visitorToken"]


def ask(token, text, sid):
    t0 = time.time()
    try:
        r = S.post(f"{BASE}/api/chat",
                   json={"message": text, "visitorToken": token, "sessionId": sid},
                   timeout=180)
        body = r.json()
        reply = (body.get("data") or {}).get("reply") or ""
        return time.time() - t0, reply, body.get("code")
    except Exception as e:
        return time.time() - t0, f"<异常 {e}>", None


def main():
    token = guest_token()
    print(f"游客 token: {token[:16]}…\n")

    # 三个措辞不同的问题，避免语义缓存把后两个挡掉（缓存命中就不会调工具）
    questions = [
        "帮我做一次设备深度巡检，耗时 8 秒，必须等它跑完，不允许中途取消。",
        "现在对景区设备做一轮深度巡检，这次要跑 8 秒，中途不要取消。",
        "麻烦安排一次设备深度巡检，需要完整跑满 8 秒，不要提前中断。",
    ]

    print("并发发起 3 个请求（debug 池容量 = 2）…")
    with ThreadPoolExecutor(max_workers=3) as pool:
        futures = [
            pool.submit(ask, token, q, uuid.uuid4().hex[:16])
            for q in questions
        ]
        results = [f.result() for f in futures]

    print()
    for i, (elapsed, reply, code) in enumerate(results, 1):
        print(f"请求 {i}: {elapsed:6.2f}s  code={code}  {reply[:60]}")

    print("\n请到探针日志确认是否出现：")
    print("  [TOOL] slowQuery 被快速拒绝：工具池已满（队列也满），不再排队")
    print("  以及指标 scenic_agent_tool_rejected_total 增长")
    print("\n若三个请求都是「执行超时」而没有「被快速拒绝」，说明拒绝策略仍然是 CallerRuns。")


if __name__ == "__main__":
    main()
